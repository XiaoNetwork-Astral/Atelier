package me.bluefunny.atelier.bridge;

import static me.bluefunny.atelier.bridge.LocalBridge.NotificationReceipt.FLUSHED;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.AMBIGUOUS_TARGET;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.BRIDGE_AT_CAPACITY;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.CLOSED;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.DISABLED;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.INVALID_FRAME;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.PEER_AT_CAPACITY;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.QUEUED;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.READY;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.TARGET_UNAVAILABLE;
import static me.bluefunny.atelier.bridge.LocalBridge.NotificationStatus.WAITING_FOR_CHANNEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LocalBridgeTest {
    @TempDir
    private static Path temporaryDirectory;

    @Test
    void forwardsUtf8LinesAndCompletesPendingReplyAfterInputEof() throws Exception {
        Path descriptor = temporaryDirectory.resolve("bridge.json");
        CountDownLatch called = new CountDownLatch(1);
        CompletableFuture<String> delayed = new CompletableFuture<>();
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            assertEquals("{\"text\":\"雪だるま ☃\"}", request);
            called.countDown();
            return delayed;
        }); Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("{\"text\":\"雪だるま ☃\"}");
            output.newLine();
            output.flush();
            assertTrue(called.await(2, TimeUnit.SECONDS));
            socket.shutdownOutput();
            delayed.complete("{\"text\":\"réponse 世界\"}");
            assertEquals("{\"text\":\"réponse 世界\"}", input.readLine());
            assertNull(input.readLine());
        }
    }

    @Test
    void supportsConcurrentRequestsAndOutOfOrderAsyncReplies() throws Exception {
        Path descriptor = temporaryDirectory.resolve("parallel.json");
        CompletableFuture<String> first = new CompletableFuture<>();
        CompletableFuture<String> second = new CompletableFuture<>();
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> request.equals("one") ? first : second);
                Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("one\ntwo\n");
            output.flush();
            second.complete("reply-two");
            assertEquals("reply-two", input.readLine());
            first.complete("reply-one");
            assertEquals("reply-one", input.readLine());
        }
    }

    @Test
    void nullHandlerResultIsNotificationAndOtherConnectionsRemainUsable() throws Exception {
        Path descriptor = temporaryDirectory.resolve("notifications.json");
        AtomicInteger calls = new AtomicInteger();
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            calls.incrementAndGet();
            return request.equals("notify") ? null : CompletableFuture.completedFuture("ack");
        }); Socket first = connect(descriptor); Socket second = connect(descriptor)) {
            BufferedReader firstInput = reader(first);
            BufferedWriter firstOutput = writer(first);
            authenticate(descriptor, firstOutput);
            firstOutput.write("notify\n");
            firstOutput.flush();
            first.shutdownOutput();
            assertNull(firstInput.readLine());

            BufferedReader secondInput = reader(second);
            BufferedWriter secondOutput = writer(second);
            authenticate(descriptor, secondOutput);
            secondOutput.write("request\n");
            secondOutput.flush();
            assertEquals("ack", secondInput.readLine());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void rejectsWrongCredentialWithoutInvokingHandler() throws Exception {
        Path descriptor = temporaryDirectory.resolve("auth.json");
        AtomicInteger calls = new AtomicInteger();
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("unexpected");
        }); Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            String actualToken = token(descriptor);
            String wrongToken = (actualToken.charAt(0) == '0' ? "1" : "0") + actualToken.substring(1);
            output.write(wrongToken);
            output.newLine();
            output.write("should-not-run");
            output.newLine();
            output.flush();
            assertNull(input.readLine());
            assertEquals(0, calls.get());
        }

        assertFalse(Files.exists(descriptor));
    }

    @Test
    void eachBridgeHasItsOwnCredentialAndCloseRemovesOnlyItsDescriptor() throws Exception {
        Path firstDescriptor = temporaryDirectory.resolve("first.json");
        Path secondDescriptor = temporaryDirectory.resolve("second.json");
        LocalBridge first = LocalBridge.open(firstDescriptor, request -> CompletableFuture.completedFuture("first"));
        LocalBridge second = LocalBridge.open(secondDescriptor, request -> CompletableFuture.completedFuture("second"));
        String firstToken = token(firstDescriptor);
        String secondToken = token(secondDescriptor);
        assertNotEquals(firstToken, secondToken);
        first.close();
        assertFalse(Files.exists(firstDescriptor));
        assertTrue(Files.exists(secondDescriptor));
        second.close();
    }

    @Test
    void clearsOnlyVerifiedStaleDescriptorsAndPreservesActiveOrInvalidOnes() throws Exception {
        Path descriptor = temporaryDirectory.resolve("stale.json");
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }

        String staleContents = "{\"port\":" + closedPort + ",\"token\":\"" + "b".repeat(64) + "\"}\n";
        Path temporary = Files.createTempFile(temporaryDirectory, ".stale-", ".tmp");
        LocalBridge.restrictToOwner(temporary);
        Files.writeString(temporary, staleContents, StandardCharsets.UTF_8);
        Files.move(temporary, descriptor);

        try (LocalBridge bridge = LocalBridge.open(descriptor,
                request -> CompletableFuture.completedFuture("recovered"))) {
            assertNotEquals(staleContents, Files.readString(descriptor, StandardCharsets.UTF_8));
        }

        Path activeDescriptor = temporaryDirectory.resolve("active.json");
        try (LocalBridge active = LocalBridge.open(activeDescriptor,
                request -> CompletableFuture.completedFuture("active"))) {
            String activeContents = Files.readString(activeDescriptor, StandardCharsets.UTF_8);
            IOException activeFailure = assertThrows(IOException.class,
                    () -> LocalBridge.open(activeDescriptor, request -> CompletableFuture.completedFuture("wrong")));
            assertTrue(activeFailure.getMessage().contains("listener or occupied port"));
            assertEquals(activeContents, Files.readString(activeDescriptor, StandardCharsets.UTF_8));
        }

        Path invalidDescriptor = temporaryDirectory.resolve("invalid.json");
        Path invalidTemporary = Files.createTempFile(temporaryDirectory, ".invalid-", ".tmp");
        LocalBridge.restrictToOwner(invalidTemporary);
        Files.writeString(invalidTemporary, "not a bridge descriptor", StandardCharsets.UTF_8);
        Files.move(invalidTemporary, invalidDescriptor);
        IOException invalidFailure = assertThrows(IOException.class,
                () -> LocalBridge.open(invalidDescriptor, request -> CompletableFuture.completedFuture("wrong")));
        assertTrue(invalidFailure.getMessage().contains("invalid"));
        assertEquals("not a bridge descriptor", Files.readString(invalidDescriptor, StandardCharsets.UTF_8));
    }

    @Test
    void completedRequestsReleaseCapacityOnLongLivedConnections() throws Exception {
        Path descriptor = temporaryDirectory.resolve("long-lived.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor,
                request -> CompletableFuture.completedFuture(request)); Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);

            for (int index = 0; index < 200; index++) {
                output.write("request-" + index);
                output.newLine();
            }
            output.flush();
            for (int index = 0; index < 200; index++) {
                assertEquals("request-" + index, input.readLine());
            }
        }
    }

    @Test
    void capsInFlightRequestsAndKeepsSocketWritesOffTheCompletionThread() throws Exception {
        Path descriptor = temporaryDirectory.resolve("bounded.json");
        List<CompletableFuture<String>> replies = new CopyOnWriteArrayList<>();
        CountDownLatch firstLimitAccepted = new CountDownLatch(64);
        CountDownLatch overflowAccepted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            int call = calls.incrementAndGet();
            CompletableFuture<String> reply = new CompletableFuture<>();
            replies.add(reply);
            if (call <= 64) {
                firstLimitAccepted.countDown();
            } else {
                overflowAccepted.countDown();
            }

            return reply;
        }); Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            for (int index = 0; index < 65; index++) {
                output.write("request-" + index);
                output.newLine();
            }

            output.flush();
            assertTrue(firstLimitAccepted.await(2, TimeUnit.SECONDS));
            assertFalse(overflowAccepted.await(150, TimeUnit.MILLISECONDS));

            String largeReply = "x".repeat(4 * 1024 * 1024);
            CountDownLatch completed = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> {
                for (CompletableFuture<String> reply : replies) {
                    reply.complete(largeReply);
                }

                completed.countDown();
            });
            assertTrue(completed.await(3, TimeUnit.SECONDS), "Future completion must not perform socket writes");
        }
    }

    @Test
    void clientDisconnectRemovesItsConnection() throws Exception {
        Path descriptor = temporaryDirectory.resolve("disconnect.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor,
                request -> CompletableFuture.completedFuture("unused")); Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            awaitConnectionCount(bridge, 1);
            socket.close();
            awaitConnectionCount(bridge, 0);
        }
    }

    @Test
    void clientDisconnectWithPendingReplyReleasesItsConnectionWhenTheTaskCompletes() throws Exception {
        Path descriptor = temporaryDirectory.resolve("pending-disconnect.json");
        CompletableFuture<String> delayed = new CompletableFuture<>();
        CountDownLatch called = new CountDownLatch(1);
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            called.countDown();
            return delayed;
        }); Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("request");
            output.newLine();
            output.flush();
            assertTrue(called.await(2, TimeUnit.SECONDS));
            socket.close();
            delayed.complete("late reply");
            awaitConnectionCount(bridge, 0);
        }
    }

    @Test
    void bridgeCloseCancelsPendingRepliesAndReleasesTheConnection() throws Exception {
        Path descriptor = temporaryDirectory.resolve("close-pending.json");
        CompletableFuture<String> delayed = new CompletableFuture<>();
        CountDownLatch called = new CountDownLatch(1);
        LocalBridge bridge = LocalBridge.open(descriptor, request -> {
            called.countDown();
            return delayed;
        });

        try (Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("request");
            output.newLine();
            output.flush();
            assertTrue(called.await(2, TimeUnit.SECONDS));
            bridge.close();
            awaitConnectionCount(bridge, 0);
            assertTrue(delayed.isCancelled());
        } finally {
            bridge.close();
        }
    }

    @Test
    void closesSocketHandedOffAfterBridgeCloses() throws Exception {
        Path descriptor = temporaryDirectory.resolve("close-before-handoff.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor, request -> CompletableFuture.completedFuture("unused"));
                ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                Socket accepted = listener.accept()) {
            client.setSoTimeout(2000);
            bridge.close();
            bridge.handOffAccepted(accepted);
            assertTrue(accepted.isClosed());
            assertTrue(connections(bridge).isEmpty());
            assertEquals(-1, client.getInputStream().read());
        }
    }

    @Test
    void standaloneBridgeUsesTheGameListenerEvenWithOppositeJvmPreference() throws Exception {
        Path descriptor = temporaryDirectory.resolve("family.json");
        try (var game = LocalBridge.open(descriptor, request -> CompletableFuture.completedFuture("ack:" + request))) {
            var file = read(descriptor);
            var literal = file.get("address").getAsString();
            assertTrue(literal.equals("::1") || literal.equals("127.0.0.1"));
            assertEquals(InetAddress.getLoopbackAddress(), InetAddress.getByName(literal));
            Path java = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            Path classes = Path.of(StdioBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Process child = new ProcessBuilder(java.toString(), "-Xmx96m", "-XX:ActiveProcessorCount=2",
                    "-Djava.net.preferIPv6Addresses=" + literal.equals("127.0.0.1"), "-cp", classes.toString(),
                    StdioBridge.class.getName(), descriptor.toString(), "--resume").start();
            try {
                try (var input = child.getOutputStream()) {
                    input.write("hello\n".getBytes(StandardCharsets.UTF_8));
                }
                assertTrue(child.waitFor(8, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
                assertEquals("ack:hello" + System.lineSeparator(),
                        new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                assertEquals(0, child.getErrorStream().readAllBytes().length);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void invalidBridgeDestinationsAreNeverReplacedOrFollowed() throws Exception {
        for (String host : List.of("localhost", "0.0.0.0", "127.0.0.2", "::", "::ffff:127.0.0.1", "192.0.2.1")) {
            Path file = Files.createTempFile(temporaryDirectory, "invalid-endpoint-", ".json");
            LocalBridge.restrictToOwner(file);
            String contents = "{\"address\":\"" + host + "\",\"port\":1,\"token\":\"" + "b".repeat(64) + "\"}";
            Files.writeString(file, contents, StandardCharsets.UTF_8);
            assertThrows(BridgeDescriptor.Invalid.class, () -> StdioBridge.prompt(file, "probe"));
            assertThrows(IOException.class, () -> LocalBridge.open(file, CompletableFuture::completedFuture));
            assertEquals(contents, Files.readString(file, StandardCharsets.UTF_8));
        }
    }

    @Test
    void stdioExitsWhenRemoteDisconnectsWhileInputRemainsOpen() throws Exception {
        String token = "b".repeat(64);
        Path descriptor = temporaryDirectory.resolve("stdio-disconnect.json");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Files.writeString(descriptor, BridgeDescriptor.format(listener, token), StandardCharsets.UTF_8);
            CompletableFuture<Void> serverExchange = CompletableFuture.runAsync(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    BufferedReader input = reader(socket);
                    BufferedWriter output = writer(socket);
                    assertEquals(token, input.readLine());
                    assertEquals("request", input.readLine());
                    output.write("response\n");
                    output.flush();
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });

            Path java = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            Path classes = Path.of(StdioBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Process process = new ProcessBuilder(java.toString(), "-Xmx96m", "-XX:ActiveProcessorCount=2",
                    "-cp", classes.toString(), StdioBridge.class.getName(), descriptor.toString()).start();
            try {
                process.getOutputStream().write("request\n".getBytes(StandardCharsets.UTF_8));
                process.getOutputStream().flush();
                serverExchange.get(3, TimeUnit.SECONDS);
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "remote EOF should end the bridge with stdin open");
                assertEquals(0, process.exitValue());
                assertEquals("response" + System.lineSeparator(),
                        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                assertEquals("", new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void stdioHalfClosesAfterInputEofAndExitsAfterRemoteEof() throws Exception {
        String token = "a".repeat(64);
        Path descriptor = temporaryDirectory.resolve("stdio.json");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Files.writeString(descriptor, BridgeDescriptor.format(listener, token), StandardCharsets.UTF_8);
            CompletableFuture<Void> serverExchange = CompletableFuture.runAsync(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    BufferedReader input = reader(socket);
                    BufferedWriter output = writer(socket);
                    assertEquals(token, input.readLine());
                    assertEquals("request", input.readLine());
                    assertNull(input.readLine(), "stdin EOF must half-close the socket output");
                    output.write("response");
                    output.newLine();
                    output.flush();
                    socket.shutdownOutput();
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });

            Path java = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            Path classes = Path.of(StdioBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Process process = new ProcessBuilder(java.toString(), "-Xmx96m", "-XX:ActiveProcessorCount=2",
                    "-cp", classes.toString(), StdioBridge.class.getName(), descriptor.toString()).start();
            try {
                try (OutputStream standardInput = process.getOutputStream()) {
                    standardInput.write("request\n".getBytes(StandardCharsets.UTF_8));
                    standardInput.flush();
                }

                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "stdio bridge should exit after remote EOF");
                assertEquals(0, process.exitValue());
                assertEquals("response" + System.lineSeparator(),
                        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                assertEquals("", new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
                serverExchange.get(3, TimeUnit.SECONDS);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }

    @Test
    void classifiesPromptByOriginWithoutSendingPromptText() {
        var event = new JsonObject();
        event.addProperty("hook_event_name", "UserPromptSubmit");
        event.addProperty("session_id", "main-session");
        event.addProperty("turn_id", "turn-1");
        event.addProperty("prompt", "<wall> Leave a one-block opening");
        event.addProperty("is_sidechain", false);
        var plain = PromptHook.signal(event, null, 42);
        assertNull(plain.reason());
        assertEquals("main-session 42", plain.frame());

        assertEquals("UNKNOWN_SOURCE", PromptHook.signal(event, "other-session", 42).reason());
        assertEquals("NO_EXPLICIT_MENTION", PromptHook.signal(event, "main-session", 42).reason());
        event.addProperty("prompt", "@atelier <wall> Leave a one-block opening");
        assertEquals("main-session 42", PromptHook.signal(event, "main-session", 42).frame());

        event.addProperty("is_sidechain", true);
        assertEquals("SUBAGENT", PromptHook.signal(event, "main-session", 42).reason());
        assertNull(PromptHook.signal(event, "main-session", 42).frame());
        event.addProperty("is_sidechain", "false");
        assertEquals("UNKNOWN_SOURCE", PromptHook.signal(event, "main-session", 42).reason());
        event.addProperty("is_sidechain", false);
        event.addProperty("agent_id", "child");
        assertEquals("SUBAGENT", PromptHook.signal(event, "main-session", 42).reason());
        event.remove("agent_id");
        event.remove("turn_id");
        assertEquals("UNKNOWN_SOURCE", PromptHook.signal(event, null, 42).reason());
    }

    @Test
    void onlyDedicatedAuthenticatedPromptConnectionCanSendControlFrame() throws Exception {
        Path descriptor = temporaryDirectory.resolve("prompt.json");
        var requests = new CopyOnWriteArrayList<String>();
        try (LocalBridge bridge = LocalBridge.open(descriptor, line -> {
            requests.add(line);
            return CompletableFuture.completedFuture("OBSERVED");
        }); Socket socket = connect(descriptor)) {
            var output = writer(socket);
            authenticate(descriptor, output);
            output.write("#client main-session\n#prompt main-session 1000000000000\n");
            output.flush();
            assertNull(reader(socket).readLine());
            assertTrue(requests.isEmpty());

            assertEquals("OBSERVED", StdioBridge.prompt(descriptor, "main-session 1000000000000"));
            assertEquals(List.of("#prompt main-session 1000000000000"), requests);
        }
    }

    @Test
    void discoveryAloneDoesNotAuthorizeUnsolicitedChannelEvents() throws Exception {
        Path descriptor = temporaryDirectory.resolve("discovery-only.json");
        String discovery = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{"
                + "\"resultType\":\"complete\",\"supportedVersions\":[\"2026-07-28\"],"
                + "\"capabilities\":{\"experimental\":{\"claude/channel\":{}}}}}";
        try (LocalBridge bridge = LocalBridge.open(descriptor,
                line -> line.contains("server/discover")
                        ? CompletableFuture.completedFuture(discovery)
                        : channelHandler(line),
                true);
                Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server/discover\"}\n");
            output.flush();
            assertEquals(discovery, input.readLine());
            assertEquals(WAITING_FOR_CHANNEL, bridge.notificationStatus(null));
            assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
        }
    }

    @Test
    void failedDiscoveryCanFallBackToLegacyInitialization() throws Exception {
        Path descriptor = temporaryDirectory.resolve("discovery-fallback.json");
        String error = "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
        try (LocalBridge bridge = LocalBridge.open(descriptor,
                line -> line.contains("server/discover")
                        ? CompletableFuture.completedFuture(error)
                        : channelHandler(line),
                true);
                Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            output.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server/discover\"}\n");
            output.flush();
            assertEquals(error, input.readLine());
            assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
            initializeChannel(output, input);
            assertEquals(QUEUED, bridge.offerNotification(null, "event", null));
            assertEquals("event", input.readLine());
        }

        assertTrue(Files.notExists(descriptor, LinkOption.NOFOLLOW_LINKS), "Bridge descriptor remained after close");
    }

    @Test
    void failedLegacyInitializationDoesNotAuthorizeChannel() throws Exception {
        Path descriptor = temporaryDirectory.resolve("failed-initialize.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor, line -> {
            if (line.contains("\"initialize\"")) {
                return CompletableFuture.completedFuture(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602,\"message\":\"invalid\"}}");
            }

            return channelHandler(line);
        }, true); Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            BufferedReader input = reader(socket);
            authenticate(descriptor, output);
            initializeChannel(output, input);
            assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
        }
    }

    @Test
    void channelIsDisabledByDefaultEvenForInitializedConnection() throws Exception {
        Path descriptor = temporaryDirectory.resolve("channel-disabled.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor, LocalBridgeTest::channelHandler);
                Socket socket = connect(descriptor)) {
            BufferedWriter output = writer(socket);
            BufferedReader input = reader(socket);
            authenticate(descriptor, output);
            initializeChannel(output, input);
            assertEquals(DISABLED, bridge.notificationStatus(null));
            assertEquals(DISABLED, bridge.offerNotification(null, "event", null));
        }
    }

    @Test
    void channelRequiresOneInitializedConnectionAndStopsAtEof() throws Exception {
        Path descriptor = temporaryDirectory.resolve("channel.json");
        try (LocalBridge bridge = LocalBridge.open(descriptor, LocalBridgeTest::channelHandler, true)) {
            assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
            try (Socket first = connect(descriptor)) {
                BufferedReader firstInput = reader(first);
                BufferedWriter firstOutput = writer(first);
                assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
                authenticate(descriptor, firstOutput);
                assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "event", null));
                initializeChannel(firstOutput, firstInput);
                LocalBridge.Peer selected = bridge.uniqueChannel();
                assertNotNull(selected);
                assertEquals(READY, bridge.notificationStatus(selected));
                assertEquals(INVALID_FRAME, bridge.offerNotification(selected, "one\ntwo", null));
                assertEquals(QUEUED, bridge.offerNotification(null, "event", null));
                assertEquals("event", firstInput.readLine());
                try (Socket second = connect(descriptor)) {
                    BufferedReader secondInput = reader(second);
                    BufferedWriter secondOutput = writer(second);
                    authenticate(descriptor, secondOutput);
                    initializeChannel(secondOutput, secondInput);
                    assertEquals(AMBIGUOUS_TARGET, bridge.notificationStatus(null));
                    assertEquals(AMBIGUOUS_TARGET, bridge.offerNotification(null, "not broadcast", null));
                    assertNull(bridge.uniqueChannel());
                    assertEquals(QUEUED, bridge.offerNotification(selected, "selected peer only", null));
                    assertEquals("selected peer only", firstInput.readLine());
                    second.shutdownOutput();
                    assertNull(secondInput.readLine());
                }

                awaitConnectionCount(bridge, 1);
                assertEquals(QUEUED, bridge.offerNotification(null, "remaining", null));
                assertEquals("remaining", firstInput.readLine());
                first.shutdownOutput();
                assertNull(firstInput.readLine());
                awaitConnectionCount(bridge, 0);
                assertEquals(TARGET_UNAVAILABLE, bridge.offerNotification(selected, "gone", null));
                assertEquals(WAITING_FOR_CHANNEL, bridge.offerNotification(null, "not connected", null));
                try (Socket replacement = connect(descriptor)) {
                    var output = writer(replacement);
                    var input = reader(replacement);
                    authenticate(descriptor, output);
                    initializeChannel(output, input);
                    var rejected = new CompletableFuture<LocalBridge.NotificationReceipt>();
                    var accepted = new CompletableFuture<LocalBridge.NotificationReceipt>();
                    assertEquals(TARGET_UNAVAILABLE,
                            bridge.offerNotification(selected, "original only", rejected::complete));
                    assertEquals(QUEUED, bridge.offerNotification(null, "replacement only", accepted::complete));
                    assertEquals("replacement only", input.readLine());
                    assertEquals(FLUSHED, accepted.get(2, TimeUnit.SECONDS));
                    assertFalse(rejected.isDone());
                }
            }
            bridge.close();
            assertEquals(CLOSED, bridge.notificationStatus(null));
        }
    }

    @Test
    void reportsSaturatedPeerAndBridgeWithoutQueueing() throws Exception {
        Path descriptor = temporaryDirectory.resolve("channel-capacity.json");
        var filled = new CountDownLatch(256);
        var held = new CompletableFuture<String>();
        var channels = new CopyOnWriteArrayList<LocalBridge.Peer>();
        try (LocalBridge bridge = LocalBridge.open(descriptor, (peer, line) -> {
            if (line.equals("hold")) {
                filled.countDown();
                return held;
            }
            return channelHandler(line);
        }, true, channels::add, peer -> {
        });
                Socket full = connect(descriptor);
                Socket spare = connect(descriptor);
                Socket second = connect(descriptor);
                Socket third = connect(descriptor);
                Socket fourth = connect(descriptor)) {
            for (var socket : List.of(full, spare)) {
                var output = writer(socket);
                authenticate(descriptor, output);
                initializeChannel(output, reader(socket));
            }
            for (var socket : List.of(full, second, third, fourth)) {
                var output = writer(socket);
                if (socket != full) {
                    authenticate(descriptor, output);
                }
                output.write("hold\n".repeat(64));
                output.flush();
            }

            assertTrue(filled.await(2, TimeUnit.SECONDS));
            assertEquals(PEER_AT_CAPACITY, bridge.notificationStatus(channels.get(0)));
            assertEquals(PEER_AT_CAPACITY, bridge.offerNotification(channels.get(0), "peer full", null));
            assertEquals(BRIDGE_AT_CAPACITY, bridge.notificationStatus(channels.get(1)));
            assertEquals(BRIDGE_AT_CAPACITY, bridge.offerNotification(channels.get(1), "bridge full", null));
        }
    }

    @Test
    void channelSharesSerializedWriterWithConcurrentReplies() throws Exception {
        Path descriptor = temporaryDirectory.resolve("channel-parallel.json");
        CompletableFuture<String> delayed = new CompletableFuture<>();
        try (LocalBridge bridge = LocalBridge.open(descriptor,
                line -> line.equals("slow") ? delayed : channelHandler(line), true);
                Socket socket = connect(descriptor)) {
            BufferedReader input = reader(socket);
            BufferedWriter output = writer(socket);
            authenticate(descriptor, output);
            initializeChannel(output, input);
            output.write("slow\n");
            output.flush();
            var receipt = new CompletableFuture<LocalBridge.NotificationReceipt>();
            assertEquals(QUEUED, bridge.offerNotification(null, "notification", receipt::complete));
            delayed.complete("reply");
            assertEquals(Set.of("notification", "reply"), Set.of(input.readLine(), input.readLine()));
            assertEquals(FLUSHED, receipt.get(2, TimeUnit.SECONDS));
        }
    }

    private static CompletableFuture<String> channelHandler(String line) {
        if (line.contains("\"initialize\"")) {
            return CompletableFuture.completedFuture("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}");
        }
        if (line.contains("notifications/initialized")) {
            return CompletableFuture.completedFuture(null);
        }

        return CompletableFuture.completedFuture("ready");
    }

    private static void initializeChannel(BufferedWriter output, BufferedReader input) throws Exception {
        output.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n");
        output.flush();
        assertNotNull(input.readLine());
        output.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
        output.write("ready-check\n");
        output.flush();
        assertEquals("ready", input.readLine());
    }

    private static Socket connect(Path descriptor) throws Exception {
        var file = read(descriptor);
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(file.get("address").getAsString(), file.get("port").getAsInt()), 2000);
        socket.setSoTimeout(2000);
        return socket;
    }

    private static BufferedReader reader(Socket socket) throws Exception {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private static BufferedWriter writer(Socket socket) throws Exception {
        return new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    private static void authenticate(Path descriptor, BufferedWriter output) throws Exception {
        output.write(token(descriptor));
        output.newLine();
        output.flush();
    }

    private static void awaitConnectionCount(LocalBridge bridge, int expected) throws Exception {
        Set<?> sockets = connections(bridge);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (sockets.size() == expected) {
                return;
            }

            Thread.sleep(10);
        }
        assertEquals(expected, sockets.size());
    }

    private static Set<?> connections(LocalBridge bridge) throws ReflectiveOperationException {
        Field connectionsField = LocalBridge.class.getDeclaredField("connections");
        connectionsField.setAccessible(true);
        return (Set<?>) connectionsField.get(bridge);
    }

    private static JsonObject read(Path descriptor) throws IOException {
        return JsonParser.parseString(Files.readString(descriptor, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String token(Path descriptor) throws IOException {
        return read(descriptor).get("token").getAsString();
    }
}
