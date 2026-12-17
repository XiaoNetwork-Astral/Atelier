package dev.axiomatelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

final class ChatApiTest {
    private static final String KEY = "synthetic-test-token";

    @Test
    void redirectIsNotFollowedAndServerErrorsDoNotExposeCredentials() throws Exception {
        AtomicInteger targetCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/target", exchange -> {
            targetCalls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/error", exchange -> respond(exchange, 401, "error " + KEY));
        server.createContext("/malformed", exchange -> respond(exchange, 200, "invalid " + KEY));
        server.start();
        try (ChatApi redirected = new ChatApi(uri(server, "/redirect"), "test", KEY, true);
                ChatApi rejected = new ChatApi(uri(server, "/error"), "test", KEY, true);
                ChatApi malformed = new ChatApi(uri(server, "/malformed"), "test", KEY, true)) {
            var redirect = assertThrows(ExecutionException.class,
                    () -> redirected.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            assertEquals("HTTP 302", redirect.getCause().getMessage());
            assertEquals(0, targetCalls.get());
            var error = assertThrows(ExecutionException.class,
                    () -> rejected.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            assertEquals("HTTP 401", error.getCause().getMessage());
            assertFalse(error.toString().contains(KEY));
            var invalid = assertThrows(ExecutionException.class,
                    () -> malformed.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            assertEquals("Invalid provider response", invalid.getCause().getMessage());
            assertFalse(invalid.toString().contains(KEY));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void noVisionOmitsCaptureAndImagePayload() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, response("Done"));
        });
        server.start();
        try (ChatApi api = new ChatApi(uri(server, "/chat"), "test", KEY, false)) {
            JsonArray messages = JsonParser.parseString("[{\"role\":\"user\",\"content\":["
                    + "{\"type\":\"text\",\"text\":\"keep\"},"
                    + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,privateimage\"}}]}]")
                    .getAsJsonArray();
            api.complete(messages).get(5, TimeUnit.SECONDS);
            assertTrue(body.get().contains("keep"));
            assertFalse(body.get().contains("privateimage"));
            assertFalse(body.get().contains("atelier_capture"));
            assertTrue(messages.toString().contains("privateimage"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void disconnectedProviderCanResumeWithoutReissuingCompletedTool() throws Exception {
        AtomicInteger received = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean broken = new AtomicBoolean(true);
        AtomicReference<String> resumed = new AtomicReference<>();
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (received.getAndIncrement() == 0) {
                respond(exchange, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,"
                        + "\"tool_calls\":[{\"id\":\"build-1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"atelier_build\",\"arguments\":\"{}\"}}]}}]}");
            } else if (broken.get()) {
                exchange.close();
            } else {
                resumed.set(body);
                respond(exchange, 200, response("Recovered"));
            }
        });
        server.start();
        try (ChatApi api = new ChatApi(uri(server, "/chat"), "test", KEY, false)) {
            AgentLoop loop = new AgentLoop(Runnable::run, api::complete, (name, args) -> {
                calls.incrementAndGet();
                JsonObject block = new JsonObject();
                block.addProperty("type", "text");
                block.addProperty("text", "action: synthetic-action");
                JsonArray content = new JsonArray();
                content.add(block);
                JsonObject result = new JsonObject();
                result.add("content", content);
                return CompletableFuture.completedFuture(result);
            }, text -> done.countDown(), error -> failed.countDown());
            loop.submit(List.of(new Mailbox.Message(1, "Build", new JsonObject())));
            assertTrue(failed.await(10, TimeUnit.SECONDS));
            broken.set(false);
            loop.submit(List.of(new Mailbox.Message(2, "Continue", new JsonObject())));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
            assertTrue(resumed.get().contains("synthetic-action"));
            assertTrue(resumed.get().contains("build-1"));
            assertTrue(resumed.get().contains("Continue"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesReasoningFieldsAndDoesNotSelectProviderThinkingMode() throws Exception {
        AtomicReference<JsonObject> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            sent.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject());
            respond(exchange, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"Done\",\"reasoning_content\":\"reasoning\"}}]}");
        });
        server.start();
        try (ChatApi api = new ChatApi(uri(server, "/chat"), "test", KEY, false)) {
            JsonArray messages = JsonParser.parseString("[{\"role\":\"assistant\",\"content\":null,"
                    + "\"reasoning_content\":\"prior reasoning\"}]").getAsJsonArray();
            JsonObject reply = api.complete(messages).get(5, TimeUnit.SECONDS);
            assertEquals("reasoning", reply.get("reasoning_content").getAsString());
            assertEquals("prior reasoning", sent.get().getAsJsonArray("messages").get(0).getAsJsonObject()
                    .get("reasoning_content").getAsString());
            assertFalse(sent.get().has("thinking"));
        } finally {
            server.stop(0);
        }
    }

    private static URI uri(HttpServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static String response(String text) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"}}]}";
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
