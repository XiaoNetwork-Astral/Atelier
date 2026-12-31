package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.bridge.PrivateFile;

class HttpMcpTest {
    private static final HttpMcp.Settings AUTHENTICATED = new HttpMcp.Settings("127.0.0.1", 0, true, "fixture-token");
    private final AtomicInteger calls = new AtomicInteger();
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
            """;

    private HttpMcp open() throws Exception {
        return open(System::nanoTime);
    }

    private HttpMcp open(LongSupplier clock) throws Exception {
        return open(AUTHENTICATED, clock);
    }

    private HttpMcp open(HttpMcp.Settings settings, LongSupplier clock) throws Exception {
        var tools = new JsonArray();
        var tool = new JsonObject();
        tool.addProperty("name", "example");
        tools.add(tool);
        return new HttpMcp(settings, peer -> new McpServer(() -> tools, (name, args, caller) -> {
            assertTrue(peer.isOpen());
            calls.incrementAndGet();
            var result = new JsonObject();
            result.addProperty("threadId", caller.thread());
            result.addProperty("sessionId", caller.session());
            return CompletableFuture.completedFuture(result);
        }, false), peer -> {
        }, clock);
    }

    private static String authorization(HttpMcp endpoint) {
        return endpoint.configuration().getAsJsonObject("headers").get("Authorization").getAsString();
    }

    private static HttpRequest.Builder request(HttpMcp endpoint, String body) {
        return HttpRequest.newBuilder(URI.create(endpoint.url())).timeout(Duration.ofSeconds(5))
                .header("Authorization", authorization(endpoint))
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private static String send(HttpClient client, HttpRequest.Builder request, int status) throws Exception {
        var reply = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, reply.statusCode());
        return reply.body();
    }

    private static String initialize(HttpClient client, HttpMcp endpoint) throws Exception {
        var reply = client.send(request(endpoint, INITIALIZE).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode());
        assertTrue(reply.body().contains("2025-11-25"));
        return reply.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static final String KEY = "Mcp-Session-Id";
    private static final String CALL = """
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"example","_meta":{"threadId":"one"}}}
            """;

    private static HttpRequest.Builder modernCall(HttpMcp endpoint, String thread) {
        String body = """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"example","_meta":{
                "threadId":"%s","sessionId":"instance-1","io.modelcontextprotocol/protocolVersion":"2026-07-28",
                "io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(thread);
        return request(endpoint, body).header("MCP-Protocol-Version", "2026-07-28")
                .header("Mcp-Method", "tools/call").header("Mcp-Name", "example");
    }

    private static JsonObject waiting(HttpClient client, HttpRequest.Builder request) throws Exception {
        var result = JsonParser.parseString(send(client, request, 200)).getAsJsonObject().getAsJsonObject("result");
        assertEquals("waiting_for_binding", result.get("state").getAsString());
        assertTrue(result.get("isError").getAsBoolean());
        assertFalse(result.get("retryable").getAsBoolean());
        return result;
    }

    private static JsonObject problem(HttpClient client, HttpRequest.Builder request, int status) throws Exception {
        return JsonParser.parseString(send(client, request, status)).getAsJsonObject()
                .getAsJsonObject("error").getAsJsonObject("data");
    }

    @Test
    void unprotectedWarningUsesTheSavedAddressNormalizationForDrafts() {
        assertTrue(HttpMcp.Settings.warnUnprotected("0.0.0.0", false));
        assertTrue(HttpMcp.Settings.warnUnprotected("localhost", false));
        assertTrue(HttpMcp.Settings.warnUnprotected(" [::1] ", false));
        assertFalse(HttpMcp.Settings.warnUnprotected("0.0.0.0", true));
        assertFalse(HttpMcp.Settings.warnUnprotected("127.0.0.1", false));
        assertFalse(HttpMcp.Settings.warnUnprotected(" [127.0.0.1] ", false));
    }

    @Test
    void rejectsAnAuthenticatedListenerWithoutABearerToken() {
        var blank = new HttpMcp.Settings("127.0.0.1", 0, true, " \t");
        assertThrows(IllegalArgumentException.class, () -> open(blank, System::nanoTime).close());
    }

    @Test
    void migratesTheManualTokenWithoutChangingTheLegacyFileAndKeepsItAcrossTransportChanges(@TempDir Path root)
            throws IOException {
        var directory = root.resolve("atelier");
        var legacyDirectory = root.resolve("legacy");
        var legacy = legacyDirectory.resolve("mcp-settings.json");
        var original = """
                {"http":true,"settings":{"address":"127.0.0.1","port":8088,"authenticate":true,"token":"manual-fixture"}}
                """;
        PrivateFile.write(legacy, original);

        var expected = new HttpMcp.Settings("127.0.0.1", 8088, true, "manual-fixture");
        assertEquals(new HttpMcp.Profile(true, expected), HttpMcp.Profile.read(directory, legacyDirectory));
        assertTrue(PrivateFile.read(directory.resolve("mcp.toml")).contains("manual-fixture"));
        assertEquals(original, PrivateFile.read(legacy));

        var stdio = new HttpMcp.Profile(false, expected);
        stdio.write(directory);
        var reloaded = HttpMcp.Profile.read(directory, legacyDirectory);
        assertEquals(stdio, reloaded);
        var restored = new HttpMcp.Profile(true, reloaded.settings());
        restored.write(directory);
        assertEquals(new HttpMcp.Profile(true, expected), HttpMcp.Profile.read(directory, legacyDirectory));
        assertEquals(original, PrivateFile.read(legacy));
    }

    @Test
    void legacyAutomaticTokenModeIsEditableButCannotBeSavedWithoutAToken(@TempDir Path root) throws IOException {
        var file = root.resolve("mcp-settings.json");
        var original = """
                {"http":true,"settings":{"address":"127.0.0.1","port":0,"authenticate":true,"token":""}}
                """;
        PrivateFile.write(file, original);
        var profile = HttpMcp.Profile.read(root, root);

        assertEquals(new HttpMcp.Profile(true, HttpMcp.Settings.LOCAL), profile);
        assertThrows(IllegalArgumentException.class, () -> profile.write(root));
        assertNull(PrivateFile.read(root.resolve("mcp.toml")));
        assertEquals(original, PrivateFile.read(file));
    }

    @Test
    void missingOrInvalidAuthenticationSettingsDoNotDisableVerification(@TempDir Path root) throws IOException {
        var file = root.resolve("mcp.toml");
        PrivateFile.write(file, "http = true\n[settings]\nport = 8123\n");
        var profile = HttpMcp.Profile.read(root, root);
        assertEquals(new HttpMcp.Profile(true, new HttpMcp.Settings("127.0.0.1", 8123, true, "")), profile);

        PrivateFile.write(file, "http = true\n[settings]\nauthenticate = \"false\"\n");
        assertThrows(IOException.class, () -> HttpMcp.Profile.read(root, root));
    }

    @Test
    void rejectsMalformedUtf8InCommentsAndStringsWithoutOverwritingTheProfile(@TempDir Path root) throws IOException {
        var file = root.resolve("mcp.toml");
        var original = new HttpMcp.Profile(true, AUTHENTICATED);
        var replacement = new HttpMcp.Profile(true, new HttpMcp.Settings("127.0.0.1", 8123, true, "new-token"));
        original.write(root);
        String valid = Files.readString(file);

        for (String source : List.of("# bad \u00ff byte\n" + valid,
                valid.replace(AUTHENTICATED.token(), "bad-\u00ff-token"))) {
            byte[] malformed = source.getBytes(StandardCharsets.ISO_8859_1);
            Files.write(file, malformed);
            assertThrows(CharacterCodingException.class, () -> HttpMcp.Profile.read(root, root));
            assertThrows(IOException.class, () -> replacement.write(root));
            assertArrayEquals(malformed, Files.readAllBytes(file));
        }

        Files.writeString(file, valid);
        replacement.write(root);
        assertEquals(replacement, HttpMcp.Profile.read(root, root));
    }

    @Test
    void configuredTokenAndOptionalAuthenticationStillCheckTheOrigin() throws Exception {
        var custom = new HttpMcp.Settings("127.0.0.1", 0, true, "fixture-token");
        var disabled = new HttpMcp.Settings("127.0.0.1", 0, false, "unused-token");
        assertFalse(custom.toString().contains("fixture-token"));
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                var first = new HttpMcp(custom, peer -> new McpServer(new JsonArray(),
                        (name, args) -> CompletableFuture.completedFuture(new JsonObject())), peer -> {
                        });

                var second = new HttpMcp(disabled, peer -> new McpServer(new JsonArray(),
                        (name, args) -> CompletableFuture.completedFuture(new JsonObject())), peer -> {
                        })) {
            assertEquals("Bearer fixture-token", authorization(first));
            initialize(client, first);
            send(client, request(first, INITIALIZE).setHeader("Authorization", "Bearer wrong"), 401);
            assertTrue(!second.configuration().has("headers"));
            var request = HttpRequest.newBuilder(URI.create(second.url())).timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE));
            send(client, request, 200);
            send(client, request.header("Origin", "https://untrusted.invalid"), 403);
        }

        assertThrows(IllegalArgumentException.class,
                () -> new HttpMcp.Settings("127.0.0.1", 65536, true, ""));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpMcp.Settings("127.0.0.1", 0, true, "bad\\ntoken"));
    }

    @Test
    void legacyLifecycleUsesOnePostPerMessage() throws Exception {
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(); var endpoint = open()) {
            assertTrue(endpoint.url().startsWith("http://127.0.0.1:"));
            var session = initialize(client, endpoint);
            assertEquals("", send(client, request(endpoint,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").header(KEY, session), 202));
            var list = send(client, request(endpoint, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")
                    .header("MCP-Protocol-Version", "2025-11-25").header(KEY, session), 200);
            assertTrue(list.contains("example"));
            assertTrue(endpoint.pending().isEmpty());
            var call = request(endpoint, CALL).header(KEY, session);
            waiting(client, call);
            assertEquals(0, calls.get());
            var candidate = endpoint.pending().getFirst();
            assertEquals(new McpServer.Caller("one", ""), candidate.caller());
            assertTrue(endpoint.claim(candidate.peer()));
            assertFalse(endpoint.claim(candidate.peer()));
            assertTrue(endpoint.pending().isEmpty());
            var response = send(client, call, 200);
            var result = JsonParser.parseString(response).getAsJsonObject().getAsJsonObject("result");
            assertEquals("one", result.get("threadId").getAsString());
            assertEquals(1, calls.get());
            send(client, request(endpoint, "").GET(), 405);
        }
    }

    @Test
    void isolatesConcurrentClientsAndRevokesOneBinding() throws Exception {
        var ids = new AtomicInteger();
        var closed = new AtomicInteger();
        var schema = JsonParser.parseString("[{\"name\":\"example\"}]").getAsJsonArray();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                var endpoint = new HttpMcp(AUTHENTICATED, peer -> {
                    int id = ids.incrementAndGet();
                    return new McpServer(schema, (op, args) -> {
                        var out = new JsonObject();
                        out.addProperty("owner", id);
                        return CompletableFuture.completedFuture(out);
                    });
                }, p -> closed.incrementAndGet())) {
            String a = initialize(client, endpoint);
            String b = initialize(client, endpoint);
            var one = request(endpoint, CALL).header(KEY, a);
            var two = request(endpoint, CALL.replace("one", "two")).header(KEY, b);
            waiting(client, one);
            waiting(client, two);
            var candidates = endpoint.pending();
            assertEquals(2, candidates.size());
            var secondPeer = candidates.stream().filter(p -> p.caller().thread().equals("two"))
                    .findFirst().orElseThrow().peer();
            assertTrue(endpoint.claim(secondPeer));
            assertTrue(send(client, two, 200).contains("\"owner\":2"));
            waiting(client, one);
            assertTrue(endpoint.claim(endpoint.pending().getFirst().peer()));
            var first = client.sendAsync(one.build(), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(two.build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(first.join().body().contains("\"owner\":1"));
            assertTrue(second.join().body().contains("\"owner\":2"));
            send(client, request(endpoint, CALL), 400);
            send(client, request(endpoint, CALL.replace("one", "other")).header(KEY, a), 403);
            send(client, request(endpoint, "").header(KEY, a).DELETE(), 204);
            send(client, one, 404);
            assertTrue(send(client, two, 200).contains("\"owner\":2"));
            assertEquals(1, closed.get());
        }

        assertEquals(2, closed.get());
    }

    @Test
    void rejectsUntrustedOrMalformedRequests() throws Exception {
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(); var endpoint = open()) {
            send(client, request(endpoint, INITIALIZE).header("Origin", "https://example.org"), 403);
            send(client, request(endpoint, INITIALIZE).setHeader("Authorization", "Bearer invalid"), 401);
            send(client, request(endpoint, INITIALIZE).setHeader("Content-Type", "text/plain"), 415);
            send(client, request(endpoint, INITIALIZE).uri(URI.create(endpoint.url() + "other")), 404);
            send(client, request(endpoint, "[]"), 400);
            send(client, request(endpoint, "{"), 400);
            var tooLarge = problem(client, request(endpoint, " ".repeat(4 * 1024 * 1024 + 1)), 413);
            assertEquals("request_too_large", tooLarge.get("state").getAsString());
            assertFalse(tooLarge.get("retryable").getAsBoolean());
            assertTrue(send(client, request(endpoint, INITIALIZE).header("MCP-Protocol-Version", "unknown"), 400)
                    .contains("-32022"));
            assertEquals(0, calls.get());
        }
    }

    @Test
    void keepsTheBearerTokenButNotThePreviousSessionWhenRestarted() throws Exception {
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            String previousSession;
            String previousAuthorization;
            try (var first = open()) {
                previousSession = initialize(client, first);
                previousAuthorization = authorization(first);
            }
            try (var restarted = open()) {
                assertEquals(previousAuthorization, authorization(restarted));
                send(client, request(restarted, CALL).setHeader("Authorization", previousAuthorization)
                        .header(KEY, previousSession), 404);
                initialize(client, restarted);
            }
        }
    }

    @Test
    void modernHeadersMustMatchBeforeDispatch() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"example","_meta":{
                "threadId":"test-a","sessionId":"instance-1","io.modelcontextprotocol/protocolVersion":"2026-07-28",
                "io.modelcontextprotocol/clientCapabilities":{}}}}
                """;
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(); var endpoint = open()) {
            var call = request(endpoint, body).header("MCP-Protocol-Version", "2026-07-28");
            send(client, call, 400);
            call.header("Mcp-Method", "tools/call").header("Mcp-Name", "different");
            assertTrue(send(client, call, 400).contains("-32020"));
            assertTrue(endpoint.pending().isEmpty());
            assertEquals(0, calls.get());
            call.setHeader("Mcp-Name", "example");
            assertEquals("complete", waiting(client, call).get("resultType").getAsString());
            assertTrue(endpoint.claim(endpoint.pending().getFirst().peer()));
            var response = send(client, call, 200);
            var result = JsonParser.parseString(response).getAsJsonObject().getAsJsonObject("result");
            assertEquals("complete", result.get("resultType").getAsString());
            assertEquals("test-a", result.get("threadId").getAsString());
            assertEquals("instance-1", result.get("sessionId").getAsString());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void idleUnclaimedSlotsDoNotExhaustCapacityOrEvictTheActiveOwner() throws Exception {
        var clock = new AtomicLong();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                var endpoint = open(clock::get)) {
            var active = modernCall(endpoint, "working");
            waiting(client, active);
            assertTrue(endpoint.claim(endpoint.pending().getFirst().peer()));
            var abandoned = modernCall(endpoint, "abandoned");
            waiting(client, abandoned);
            var expiredPeer = endpoint.pending().getFirst().peer();

            for (int start = 0; start < 126; start += 16) {
                var batch = IntStream.range(start, Math.min(start + 16, 126))
                        .mapToObj(i -> client.sendAsync(request(endpoint, INITIALIZE).build(),
                                HttpResponse.BodyHandlers.discarding()))
                        .toList();
                for (var response : batch) {
                    assertEquals(200, response.get().statusCode());
                }
            }

            var capacity = problem(client, modernCall(endpoint, "new"), 429);
            assertEquals("session_capacity", capacity.get("state").getAsString());
            assertFalse(capacity.get("retryable").getAsBoolean());
            clock.addAndGet(TimeUnit.MINUTES.toNanos(3));
            assertFalse(endpoint.claim(expiredPeer));
            waiting(client, modernCall(endpoint, "new"));
            assertFalse(expiredPeer.isOpen());
            assertTrue(send(client, active, 200).contains("\"threadId\":\"working\""));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void modernRetirementRejectsTheOldGenerationEvenAfterItsIdentityCanWaitAgain() throws Exception {
        var clock = new AtomicLong();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                var endpoint = open(clock::get);
                var other = open(clock::get)) {
            var request = modernCall(endpoint, "same-thread");
            waiting(client, request);
            var previous = endpoint.pending().getFirst().peer();
            assertFalse(other.claim(previous));
            assertTrue(endpoint.claim(previous));

            endpoint.revoke(previous);
            var ended = problem(client, request, 404);
            assertEquals("session_ended", ended.get("state").getAsString());
            assertFalse(ended.get("retryable").getAsBoolean());
            assertTrue(endpoint.pending().isEmpty());

            clock.addAndGet(TimeUnit.MINUTES.toNanos(3));
            waiting(client, request);
            var replacement = endpoint.pending().getFirst().peer();
            assertFalse(endpoint.claim(previous));
            assertFalse(previous.isOpen());
            assertTrue(replacement.isOpen());
            assertEquals(0, calls.get());
            assertTrue(endpoint.claim(replacement));
            assertTrue(send(client, request, 200).contains("\"threadId\":\"same-thread\""));
            assertEquals(1, calls.get());
        }
    }
}
