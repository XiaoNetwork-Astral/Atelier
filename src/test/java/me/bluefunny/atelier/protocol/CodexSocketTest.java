package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CodexSocketTest {
    @Test
    void managedPipeHandshakeAndClose(@TempDir Path temp) throws Exception {
        var script = temp.resolve("FakeServer.java");
        Files.writeString(script, """
                class FakeServer {
                    public static void main(String[] args)throws Exception{
                        var in=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                        if(!in.readLine().contains("initialize"))return;
                        System.out.println("{\\"id\\":1,\\"result\\":{}}");
                        if(!in.readLine().contains("initialized"))return;
                        if(!in.readLine().contains("model/list"))return;
                        System.out.println("{\\"id\\":2,\\"result\\":{\\"pid\\":"+ProcessHandle.current().pid()+"}}");
                        while(in.readLine()!=null){}
                    }
                }
                """);
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-XX:ActiveProcessorCount=2", script.toString());
        builder.environment().put("CODEX_HOME", temp.toString());
        var closed = new AtomicInteger();
        ProcessHandle handle;
        try (var connection = CodexSocket.launch(builder, event -> {
        }, closed::incrementAndGet)) {
            CodexThreads.initialize(connection).get(15, TimeUnit.SECONDS);
            var result = connection.request("model/list", new JsonObject()).get(5, TimeUnit.SECONDS);
            handle = ProcessHandle.of(result.get("pid").getAsLong()).orElseThrow();
        }

        handle.onExit().get(5, TimeUnit.SECONDS);
        assertEquals(1, closed.get());
    }

    @Test
    void sharedServiceRoutesBeforeBufferingAndRestartsAfterLoss(@TempDir Path temp) throws Exception {
        var script = temp.resolve("FakeShared.java");
        Files.writeString(script, """
                class FakeShared {
                    static void event(String method, String thread) {
                        System.out.println("{\\"method\\":\\"" + method
                                + "\\",\\"params\\":{\\"threadId\\":\\"" + thread + "\\"}}");
                    }

                    static void prompt(String thread, String id) {
                        System.out.println("{\\"method\\":\\"item/tool/requestUserInput\\",\\"id\\":\\"" + id
                                + "\\",\\"params\\":{\\"threadId\\":\\"" + thread + "\\",\\"turnId\\":\\"" + thread
                                + "-turn\\",\\"questions\\":[{\\"id\\":\\"q\\",\\"question\\":\\"Which route?\\","
                                + "\\"options\\":[{\\"label\\":\\"North\\"}]}]}}");
                    }

                    public static void main(String[] args) throws Exception {
                        var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                        if (!in.readLine().contains("initialize")) return;
                        System.out.println("{\\"id\\":1,\\"result\\":{}}");
                        if (!in.readLine().contains("initialized")) return;
                        String response = "";
                        String history = null;
                        for (String line; (line = in.readLine()) != null;) {
                            if (!line.contains("\\"method\\":")) {
                                response = line;
                                continue;
                            }
                            var id = line.substring(line.lastIndexOf(",\\"id\\":") + 6, line.length() - 1);
                            String body = "{}";
                            if (line.contains("thread/start")) {
                                for (int i = 0; i < 300; i++) event("item/completed", "unrelated");
                                event("turn/started", "thread-a");
                                body = "{\\"thread\\":{\\"id\\":\\"thread-a\\"}}";
                            } else if (line.contains("thread/resume")) {
                                String thread = line.contains("thread-b") ? "thread-b" : "thread-c";
                                if (thread.equals("thread-b")) {
                                    prompt(thread, "first");
                                    event("turn/completed", "thread-a");
                                }
                                body = "{\\"thread\\":{\\"id\\":\\"" + thread + "\\"}}";
                            } else if (line.contains("overflow")) {
                                for (int i = 0; i < 257; i++) event("item/completed", "thread-c");
                            } else if (line.contains("oversize-unowned")) {
                                System.out.println("{\\"params\\":{\\"item\\":\\"" + "x".repeat(4 * 1024 * 1024)
                                        + "\\",\\"threadId\\":\\"unrelated\\"},\\"method\\":\\"item/completed\\"}");
                            } else if (line.contains("end-native")) {
                                event("turn/completed", "ended");
                            } else if (line.contains("thread/turns/list")) {
                                history = id;
                                continue;
                            } else if (line.contains("native-prompts")) {
                                event("item/completed", "child");
                                prompt("child", "native");
                                event("turn/started", "unknown");
                                System.out.println("{\\"method\\":\\"turn/started\\",\\"params\\":"
                                        + "{\\"threadId\\":\\"child\\",\\"turn\\":{\\"id\\":\\"child-turn\\"}}}");
                                prompt("unknown", "unowned");
                            } else if (line.contains("native-history")) {
                                System.out.println("{\\"id\\":" + history + ",\\"result\\":{\\"data\\":[]}}");
                            } else if (line.contains("pending-native")) {
                                prompt("child", "withdrawn");
                            } else if (line.contains("late-native")) {
                                event("turn/started", "child");
                                prompt("child", "late");
                            } else if (line.contains("fresh-prompt")) {
                                prompt("thread-b", "fresh");
                            } else if (line.contains("last-response")) {
                                body = response;
                            } else if (line.contains("model/list")) {
                                body = "{\\"pid\\":" + ProcessHandle.current().pid() + "}";
                            }
                            System.out.println("{\\"id\\":" + id + ",\\"result\\":" + body + "}");
                        }
                    }
                }
                """);
        var starts = new AtomicInteger();
        var lost = new CountDownLatch(1);
        var builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-XX:ActiveProcessorCount=2", script.toString());
        builder.environment().put("CODEX_HOME", temp.toString());
        try (var s = new CodexSocket.Service((endpoint, event, disconnect) -> {
            starts.incrementAndGet();

            try {
                return CompletableFuture
                        .completedFuture(CodexSocket.launch(builder, event, disconnect));
            } catch (Exception ex) {
                return CompletableFuture.failedFuture(ex);
            }
        })) {
            List<JsonObject> firstEvents = new CopyOnWriteArrayList<>();
            List<JsonObject> secondEvents = new CopyOnWriteArrayList<>();
            var a = s.attach(CodexSocket.LOCAL, firstEvents::add, () -> {
            });
            var b = s.attach(CodexSocket.LOCAL, secondEvents::add, lost::countDown);

            var first = a.get(15, TimeUnit.SECONDS);
            var second = b.get(15, TimeUnit.SECONDS);
            CodexThreads.initialize(first).get(5, TimeUnit.SECONDS);
            CodexThreads.initialize(second).get(5, TimeUnit.SECONDS);
            long pid = rpc(first, "model/list").get("pid").getAsLong();
            rpc(first, "thread/start");
            first.activate("thread-a", firstEvents::add);
            second.request("thread/resume", parse("{\"threadId\":\"thread-b\"}")).get(5, TimeUnit.SECONDS);
            assertTrue(secondEvents.isEmpty());
            second.activate("thread-b", secondEvents::add);
            assertEquals(List.of("turn/started", "turn/completed"),
                    firstEvents.stream().map(event -> event.get("method").getAsString()).toList());
            assertEquals(List.of("first"), secondEvents.stream().map(event -> event.get("id").getAsString()).toList());

            var overflowed = new CountDownLatch(1);
            var third = s.attach(CodexSocket.LOCAL, event -> {
                throw new AssertionError("Overflowed view delivered a partial replay");
            }, overflowed::countDown).get(5, TimeUnit.SECONDS);
            third.request("thread/resume", parse("{\"threadId\":\"thread-c\"}")).get(5, TimeUnit.SECONDS);
            rpc(first, "overflow");
            assertTrue(overflowed.await(5, TimeUnit.SECONDS));
            assertThrows(IOException.class, () -> third.activate("thread-c", firstEvents::add));
            rpc(first, "oversize-unowned");

            long proof = second.eventCheckpoint();
            rpc(first, "end-native");
            assertThrows(IllegalStateException.class, () -> second.routeNativeThread("ended", List.of(), proof));
            second.routeNativeThread("child", List.of(), proof);
            assertThrows(IllegalStateException.class,
                    () -> first.routeNativeThread("child", List.of(), first.eventCheckpoint()));
            var history = second.request("thread/turns/list", parse("{\"threadId\":\"child\"}"));
            rpc(second, "native-prompts");
            assertEquals(List.of("item/tool/requestUserInput", "item/tool/requestUserInput", "turn/started"),
                    secondEvents.stream().map(event -> event.get("method").getAsString()).toList());
            var childPrompt = secondEvents.get(1);
            assertEquals("native", childPrompt.get("id").getAsString());
            assertEquals("child", childPrompt.getAsJsonObject("params").get("threadId").getAsString());
            var started = secondEvents.getLast().getAsJsonObject("params");
            assertEquals("child", started.get("threadId").getAsString());
            assertEquals("child-turn", started.getAsJsonObject("turn").get("id").getAsString());
            assertEquals(List.of("turn/started", "turn/completed"),
                    firstEvents.stream().map(event -> event.get("method").getAsString()).toList());
            first.respond(childPrompt.get("id"), parse("{\"answers\":{\"q\":{\"answers\":[\"wrong view\"]}}}"));
            assertEquals("unowned", rpc(first, "last-response").get("id").getAsString());

            var shown = new CompletableFuture<CodexRequests.Prompt>();
            var answer = new CompletableFuture<CodexRequests.Answer>();
            var inbox = new CodexRequests(prompt -> {
                shown.complete(prompt);
                return answer;
            }, second::respond);
            inbox.awaitTurn(childPrompt, "child");
            assertFalse(shown.isDone());
            inbox.verifiedTurn(started.getAsJsonObject("turn").get("id").getAsString());
            assertEquals(List.of("North"), shown.get(5, TimeUnit.SECONDS).choices());
            assertFalse(history.isDone());
            answer.complete(new CodexRequests.Answer(0, ""));
            var nativeReply = rpc(second, "last-response");
            assertEquals("native", nativeReply.get("id").getAsString());
            assertEquals("North", nativeReply.getAsJsonObject("result").getAsJsonObject("answers").getAsJsonObject("q")
                    .getAsJsonArray("answers").get(0).getAsString());
            rpc(second, "native-history");
            assertTrue(history.get(5, TimeUnit.SECONDS).getAsJsonArray("data").isEmpty());

            rpc(first, "pending-native");
            var pendingChild = secondEvents.getLast();
            assertEquals("withdrawn", pendingChild.get("id").getAsString());
            second.unrouteNativeThread("child");
            second.respond(pendingChild.get("id"), parse("{\"answers\":{\"q\":{\"answers\":[\"stale\"]}}}"));
            var withdrawn = rpc(first, "last-response");
            assertEquals("withdrawn", withdrawn.get("id").getAsString());
            assertEquals(-32000, withdrawn.getAsJsonObject("error").get("code").getAsInt());
            rpc(first, "late-native");
            var late = rpc(first, "last-response");
            assertEquals("late", late.get("id").getAsString());
            assertEquals(-32000, late.getAsJsonObject("error").get("code").getAsInt());
            assertEquals(4, secondEvents.size());

            s.detach(first);
            rpc(second, "fresh-prompt");
            var question = secondEvents.getLast();
            first.respond(question.get("id"), parse("{\"decision\":\"accept\"}"));
            second.respond(question.get("id"), parse("{\"answers\":{}}"));
            var answered = rpc(second, "last-response");
            assertEquals("fresh", answered.get("id").getAsString());
            assertTrue(answered.getAsJsonObject("result").has("answers"));
            assertEquals(pid, rpc(second, "model/list").get("pid").getAsLong());
            assertEquals(1, starts.get());
            var proc = ProcessHandle.of(pid).orElseThrow();
            proc.destroy();
            proc.onExit().get(10, TimeUnit.SECONDS);
            assertTrue(lost.await(5, TimeUnit.SECONDS));
            var fresh = s.attach(CodexSocket.LOCAL, e -> {
            }, () -> {
            }).get(15, TimeUnit.SECONDS);
            assertEquals(2, starts.get());
            assertThrows(ExecutionException.class, () -> rpc(second, "model/list"));
            var handle = ProcessHandle.of(rpc(fresh, "model/list").get("pid").getAsLong()).orElseThrow();
            s.close();
            handle.onExit().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsNonLoopbackAndCredentialsWithoutConnecting() {
        for (String url : List.of("ws://localhost:1234", "ws://127.0.0.2:1234", "wss://127.0.0.1:1234",
                "ws://user@127.0.0.1:1234", "ws://127.0.0.1:1234/?token=secret",
                "ws://127.0.0.1:1234/path", "ws://127.0.0.1")) {
            assertTrue(CodexSocket.connect(URI.create(url), value -> {
            }, () -> {
            }).isCompletedExceptionally());
        }
    }

    @Test
    void exchangesFragmentedEventsAndConcurrentResponsesAndRejectsServerRequests() throws Exception {
        List<JsonObject> events = new CopyOnWriteArrayList<>();
        AtomicInteger disconnected = new AtomicInteger();
        CountDownLatch disconnectedSignal = new CountDownLatch(1);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CompletableFuture<CodexSocket> connecting = CodexSocket.connect(
                    URI.create("ws://127.0.0.1:" + listener.getLocalPort()), events::add, () -> {
                        disconnected.incrementAndGet();
                        disconnectedSignal.countDown();
                    });

            try (Socket peer = listener.accept()) {
                peer.setSoTimeout(3000);
                handshake(peer);
                try (CodexSocket client = connecting.get(3, TimeUnit.SECONDS)) {
                    CompletableFuture<JsonObject> first = client.request("first", new JsonObject());
                    CompletableFuture<JsonObject> second = client.request("second", new JsonObject());
                    JsonObject firstWire = parse(readFrame(peer));
                    JsonObject secondWire = parse(readFrame(peer));
                    assertFalse(firstWire.has("jsonrpc"));
                    assertEquals("first", firstWire.get("method").getAsString());
                    send(peer, 0x01, "{\"method\":\"item/");
                    send(peer, 0x80, "event\",\"params\":{}}");
                    send(peer, 0x81,
                            "{\"id\":" + secondWire.get("id") + ",\"error\":{\"code\":-32001,\"message\":\"busy\"}}");
                    send(peer, 0x81, "{\"id\":" + firstWire.get("id") + ",\"result\":{\"ok\":true}}");
                    assertTrue(first.get(3, TimeUnit.SECONDS).get("ok").getAsBoolean());
                    ExecutionException failure = assertThrows(ExecutionException.class,
                            () -> second.get(3, TimeUnit.SECONDS));
                    assertEquals(-32001, ((CodexSocket.RpcException) failure.getCause()).code());
                    assertEquals("item/event", events.get(0).get("method").getAsString());

                    var history = client.request("thread/turns/list", new JsonObject());
                    var historyId = parse(readFrame(peer)).get("id");
                    var afterHistory = client.request("model/list", new JsonObject());
                    var nextId = parse(readFrame(peer)).get("id");
                    send(peer, 0x01, "{\"result\":{\"data\":\"" + "x".repeat(2 * 1024 * 1024));
                    send(peer, 0x80, "y".repeat(2 * 1024 * 1024) + "\"},\"id\":" + historyId + "}");
                    send(peer, 0x81, "{\"id\":" + nextId + ",\"result\":{\"ok\":true}}");
                    var oversize = assertThrows(ExecutionException.class, () -> history.get(3, TimeUnit.SECONDS));
                    assertTrue(oversize.getCause() instanceof CodexSocket.OversizedResponse);
                    assertTrue(afterHistory.get(3, TimeUnit.SECONDS).get("ok").getAsBoolean());
                    send(peer, 0x81, "{\"id\":\"approval\",\"method\":\"item/approve\",\"params\":{}}");
                    JsonObject rejected = parse(readFrame(peer));
                    assertEquals("approval", rejected.get("id").getAsString());
                    assertEquals(-32601, rejected.getAsJsonObject("error").get("code").getAsInt());
                    send(peer, 0x81, "{\"id\":\"p1\",\"method\":\"item/fileChange/requestApproval\",\"params\":{}}");

                    for (int i = 0; i < 200 && events.size() < 2; i++) {
                        Thread.sleep(5);
                    }
                    assertEquals("p1", events.get(1).get("id").getAsString());
                    var decision = new JsonObject();
                    decision.addProperty("decision", "decline");
                    client.respond(events.get(1).get("id"), decision);
                    assertEquals(decision, parse(readFrame(peer)).getAsJsonObject("result"));
                    client.notify("initialized", new JsonObject());
                    assertEquals("initialized", parse(readFrame(peer)).get("method").getAsString());
                    CompletableFuture<JsonObject> pending = client.request("pending", new JsonObject());
                    readFrame(peer);
                    peer.close();
                    assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
                }

                assertTrue(disconnectedSignal.await(3, TimeUnit.SECONDS));
                assertEquals(1, disconnected.get());
            }
        }
    }

    private static JsonObject rpc(CodexSocket socket, String method) throws Exception {
        return socket.request(method, new JsonObject()).get(5, TimeUnit.SECONDS);
    }

    private static JsonObject parse(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static void handshake(Socket peer) throws Exception {
        InputStream in = peer.getInputStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IllegalStateException("EOF during handshake");
            }

            bytes.write(b);
            state = switch (state) {
                case 0 -> b == '\r' ? 1 : 0;
                case 1 -> b == '\n' ? 2 : 0;
                case 2 -> b == '\r' ? 3 : 0;
                default -> b == '\n' ? 4 : 0;
            };
        }

        String key = null;
        for (String line : bytes.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                key = line.substring(line.indexOf(':') + 1).trim();
            }
        }

        assertNotNull(key);
        String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        peer.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        peer.getOutputStream().flush();
    }

    private static void send(Socket peer, int opcode, String text) throws Exception {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        OutputStream out = peer.getOutputStream();
        out.write(opcode);
        if (data.length < 126) {
            out.write(data.length);
        } else if (data.length <= 65535) {
            out.write(126);
            out.write(data.length >>> 8);
            out.write(data.length);
        } else {
            out.write(127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                out.write((int) ((long) data.length >>> shift));
            }
        }
        out.write(data);
        out.flush();
    }

    private static String readFrame(Socket peer) throws Exception {
        InputStream in = peer.getInputStream();
        int opcode = in.read();
        int length = in.read();
        assertEquals(1, opcode & 15);
        assertTrue((length & 128) != 0);
        length &= 127;
        if (length == 126) {
            length = (in.read() << 8) | in.read();
        }

        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes(length);
        assertEquals(length, payload.length);
        for (int i = 0; i < length; i++) {
            payload[i] ^= mask[i % 4];
        }

        return new String(payload, StandardCharsets.UTF_8);
    }
}
