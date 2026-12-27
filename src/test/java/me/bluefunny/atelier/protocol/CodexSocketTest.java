package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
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
    void sharedServiceReusesAndRestartsOnePipe(@TempDir Path temp)
            throws Exception {
        var script = temp.resolve("FakeShared.java");
        Files.writeString(script, """
                class FakeShared{
                public static void main(String[] args)throws Exception{
                var in=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                if(!in.readLine().contains("initialize"))return;
                System.out.println("{\\"id\\":1,\\"result\\":{}}");
                if(!in.readLine().contains("initialized"))return;
                for(int i=2;;i++){
                var line=in.readLine();
                if(line==null||!line.contains("model/list"))return;
                System.out.println("{\\"id\\":"+i+",\\"result\\":{\\"pid\\":"+ProcessHandle.current().pid()+"}}");
                }
                }
                }
                """);
        var starts = new AtomicInteger();
        var lost = new AtomicInteger();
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
            var a = s.attach(CodexSocket.LOCAL, e -> {
            }, () -> {
            });
            var b = s.attach(CodexSocket.LOCAL, e -> {
            }, lost::incrementAndGet);

            var first = a.get(15, TimeUnit.SECONDS);
            var second = b.get(15, TimeUnit.SECONDS);
            CodexThreads.initialize(first).get(5, TimeUnit.SECONDS);
            CodexThreads.initialize(second).get(5, TimeUnit.SECONDS);
            long pid = first.request("model/list", new JsonObject()).get(5, TimeUnit.SECONDS).get("pid").getAsLong();
            s.detach(first);
            assertEquals(pid,
                    second.request("model/list", new JsonObject()).get(5, TimeUnit.SECONDS).get("pid").getAsLong());
            assertEquals(1, starts.get());
            var proc = ProcessHandle.of(pid).orElseThrow();
            proc.destroy();
            proc.onExit().get(10, TimeUnit.SECONDS);

            for (int i = 0; i < 100 && lost.get() == 0; i++) {
                Thread.sleep(20);
            }
            assertEquals(1, lost.get());
            var fresh = s.attach(CodexSocket.LOCAL, e -> {
            }, () -> {
            }).get(15, TimeUnit.SECONDS);
            assertEquals(2, starts.get());
            var handle = ProcessHandle
                    .of(fresh.request("model/list", new JsonObject()).get(5, TimeUnit.SECONDS).get("pid").getAsLong())
                    .orElseThrow();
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
        assertTrue(data.length < 126);
        OutputStream out = peer.getOutputStream();
        out.write(opcode);
        out.write(data.length);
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

        assertTrue(length < 65536);
        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes(length);
        assertEquals(length, payload.length);
        for (int i = 0; i < length; i++) {
            payload[i] ^= mask[i % 4];
        }

        return new String(payload, StandardCharsets.UTF_8);
    }
}
