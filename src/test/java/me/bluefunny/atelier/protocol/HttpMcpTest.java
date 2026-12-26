package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class HttpMcpTest {
    private final AtomicInteger calls = new AtomicInteger();
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
            """;

    private HttpMcp open() throws Exception {
        var tools = new JsonArray();
        var tool = new JsonObject();
        tool.addProperty("name", "example");
        tools.add(tool);
        return new HttpMcp(peer -> new McpServer(tools, (name, args) -> {
            assertTrue(peer.isOpen());
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new JsonObject());
        }));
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

    @Test
    void configuredTokenAndOptionalAuthenticationStillCheckTheOrigin() throws Exception {
        var custom = new HttpMcp.Settings("127.0.0.1", 0, true, "fixture-token");
        var disabled = new HttpMcp.Settings("127.0.0.1", 0, false, "unused-token");
        assertTrue(new HttpMcp.Settings("0.0.0.0", 0, false, "").warnUnprotected());
        assertTrue(new HttpMcp.Settings("localhost", 0, false, "").warnUnprotected());
        assertTrue(!disabled.warnUnprotected() && !custom.toString().contains("fixture-token"));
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

        Assertions.assertThrows(IllegalArgumentException.class,
                () -> new HttpMcp.Settings("127.0.0.1", 65536, true, ""));
        Assertions.assertThrows(IllegalArgumentException.class,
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
            send(client, request(endpoint, CALL).header(KEY, session), 200);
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
                var endpoint = new HttpMcp(peer -> {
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
            var two = request(endpoint, CALL).header(KEY, b);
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
    void rejectsUntrustedOrMalformedRequestsAndRotatesTheKey() throws Exception {
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(); var endpoint = open()) {
            send(client, request(endpoint, INITIALIZE).header("Origin", "https://example.org"), 403);
            send(client, request(endpoint, INITIALIZE).setHeader("Authorization", "Bearer invalid"), 401);
            send(client, request(endpoint, INITIALIZE).setHeader("Content-Type", "text/plain"), 415);
            send(client, request(endpoint, INITIALIZE).uri(URI.create(endpoint.url() + "other")), 404);
            send(client, request(endpoint, "[]"), 400);
            send(client, request(endpoint, "{"), 400);
            assertTrue(send(client, request(endpoint, INITIALIZE).header("MCP-Protocol-Version", "unknown"), 400)
                    .contains("-32022"));
            assertEquals(0, calls.get());
            try (var other = open()) {
                send(client, request(other, INITIALIZE).setHeader("Authorization", authorization(endpoint)), 401);
            }
        }
    }

    @Test
    void modernHeadersMustMatchBeforeDispatch() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"example","_meta":{
                "threadId":"test-a","sessionId":"instance-1","io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
                """;
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(); var endpoint = open()) {
            var call = request(endpoint, body).header("MCP-Protocol-Version", "2026-07-28");
            send(client, call, 400);
            call.header("Mcp-Method", "tools/call").header("Mcp-Name", "different");
            assertTrue(send(client, call, 400).contains("-32020"));
            assertEquals(0, calls.get());
            var response = send(client, call.setHeader("Mcp-Name", "example"), 200);
            assertEquals("complete", JsonParser.parseString(response).getAsJsonObject().getAsJsonObject("result")
                    .get("resultType").getAsString());
            assertEquals(1, calls.get());
        }
    }
}
