package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

final class ChatApiTest {
    private static final String KEY = "synthetic-test-token";

    @Test
    void playerQuestionSchemaAllowsFourChoicesInEitherCatalog() {
        for (var catalog : List.of(ToolCatalog.tools(), ToolCatalog.managedTools(true, true))) {
            boolean found = false;
            for (var item : catalog) {
                var tool = item.getAsJsonObject();
                if ("atelier_team".equals(tool.get("name").getAsString())) {
                    var fields = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
                    Assertions.assertEquals(4, fields.getAsJsonObject("choices").get("maxItems").getAsInt());
                    Assertions.assertTrue(tool.get("description").getAsString().contains("最多 4 项"));
                    found = true;
                }
            }
            Assertions.assertTrue(found);
        }
    }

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
    void preservesDiagnosticFieldsWithoutEchoingSecretsOrResponsePayloads() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = "{\"error\":{\"code\":\"model_not_found\",\"message\":\"Unknown model " + KEY +
                " user@example.org https://example.org/path?token=123 Bearer SECRET\"},\"payload\":\"do not show\"}";
        server.createContext("/failure", exchange -> respond(exchange, 404, body));
        server.start();
        try (var api = new ChatApi(uri(server, "/failure"), "test", KEY, true)) {
            var error = assertThrows(ExecutionException.class,
                    () -> api.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            var detail = ((ModelConnection.Problem) error.getCause()).detail();
            assertTrue(detail.contains("HTTP 404"));
            assertTrue(detail.contains("model_not_found"));
            assertTrue(detail.contains("Unknown model"));

            for (String secret : List.of(KEY, "example.org", "123", "SECRET", "do not show")) {
                assertFalse(detail.contains(secret));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void removesCredentialsBeforeClippingStreamErrors() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var message = "ok ".repeat(112) + KEY;
        var event = "data: {\"type\":\"error\",\"error\":{\"code\":\"bad_field\",\"message\":\"" + message + "\"}}\n\n";
        server.createContext("/stream", exchange -> respond(exchange, 200, event));
        server.start();

        try {
            var history = JsonParser.parseString("[{\"role\":\"user\",\"content\":\"hello\"}]").getAsJsonArray();
            for (var format : ApiOptions.Format.values()) {
                var options = new ApiOptions(format, "test", false, true, "", null, null, null, 30);
                try (var api = new ChatApi(uri(server, "/stream"), KEY, options)) {
                    var failure = assertThrows(ExecutionException.class,
                            () -> api.complete(history).get(5, TimeUnit.SECONDS));
                    var detail = ((ModelConnection.Problem) failure.getCause()).detail();
                    assertTrue(detail.contains("bad_field"), format.name());
                    assertFalse(detail.contains("synthetic"), format.name());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jsonTurnAndNativeCompactionsCanFinishAfterTheStreamWindow() throws Exception {
        var streamWait = Duration.ofMillis(100);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> slowJson(exchange, response("Done"), streamWait, false));
        server.createContext("/messages-wire", exchange -> slowJson(exchange, """
                {"type":"message","role":"assistant","stop_reason":"compaction",
                "content":[{"type":"compaction","content":"retained"}]}
                """, streamWait, true));
        server.createContext("/v1/responses/compact", exchange -> slowJson(exchange, """
                {"output":[{"type":"compaction","encrypted_content":"opaque"}]}
                """, streamWait, true));
        server.start();
        var history = new JsonArray();
        history.add(AgentLoop.message("user", "Keep the earlier context"));
        var messages = new ApiOptions(ApiOptions.Format.MESSAGES, "test", false, true, "", null, null, null, 180);
        var responses = new ApiOptions(ApiOptions.Format.RESPONSES, "test", false, true, "", null, null, null, 180);
        try (var chat = new ChatApi(uri(server, "/chat"), KEY, ApiOptions.defaults("test", false), streamWait);
                var anthropic = new ChatApi(uri(server, "/messages-wire"), KEY, messages, streamWait);
                var openai = new ChatApi(uri(server, "/v1/responses"), KEY, responses, streamWait)) {
            var answer = chat.complete(history).get(5, TimeUnit.SECONDS);
            assertEquals("Done", answer.get("content").getAsString());
            var messagesSummary = anthropic.condense(history, true).get(5, TimeUnit.SECONDS);
            var block = messagesSummary.getAsJsonArray("messages_blocks").get(0).getAsJsonObject();
            assertEquals("retained", block.get("content").getAsString());
            var responsesSummary = openai.condense(history, true).get(5, TimeUnit.SECONDS);
            var item = responsesSummary.getAsJsonArray("responses_output").get(0).getAsJsonObject();
            assertEquals("opaque", item.get("encrypted_content").getAsString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledJsonBodiesUseTheTotalDeadlineAndKeepKnownHttpErrors() throws Exception {
        for (int status : List.of(200, 429)) {
            var bodyStarted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/wire", exchange -> {
                exchange.getResponseHeaders().set("Retry-After", "3");
                holdBody(exchange, status, "{", bodyStarted, release);
            });
            server.start();
            var options = new ApiOptions(ApiOptions.Format.CHAT, "test", false, false, "", null, null, null, 2);
            try (var api = new ChatApi(uri(server, "/wire"), KEY, options, Duration.ofMillis(100))) {
                var history = new JsonArray();
                var reply = status == 200
                        ? ModelRequests.send(Runnable::run, () -> api.complete(history), retry -> {
                        }, delay -> CompletableFuture.failedFuture(new AssertionError("Retried a JSON deadline")))
                        : api.complete(history);
                assertTrue(bodyStarted.await(3, TimeUnit.SECONDS));
                var failure = assertThrows(ExecutionException.class, () -> reply.get(4, TimeUnit.SECONDS));
                var error = Assertions.assertInstanceOf(ServiceError.class, failure.getCause());
                assertFalse(error.transportFailure());
                assertEquals(1, api.calls());
                if (status == 200) {
                    assertEquals("Model request reached its time limit", error.getMessage());
                    assertEquals(-1, api.status());
                    assertFalse(ModelRequests.temporary(error));
                } else {
                    assertEquals("HTTP 429", error.getMessage());
                    assertEquals(429, api.status());
                    assertEquals(Duration.ofSeconds(3), error.retryAfter());
                    assertTrue(ModelRequests.temporary(error));
                }
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    void streamHeartbeatsAndUsefulDeltasHaveDifferentTimeoutsEvenWithJsonMime() throws Exception {
        for (boolean first : List.of(true, false)) {
            var bodyStarted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/wire", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                var fragment = first
                        ? ": heartbeat\n\n"
                        : "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n";
                holdBody(exchange, 200, fragment, bodyStarted, release);
            });
            server.start();
            var options = new ApiOptions(ApiOptions.Format.CHAT, "test", false, true, "", null, null, null, 15);
            try (var api = new ChatApi(uri(server, "/wire"), KEY, options, Duration.ofSeconds(1))) {
                var history = new JsonArray();
                var reply = first ? api.condense(history, false) : api.complete(history);
                assertTrue(bodyStarted.await(3, TimeUnit.SECONDS));
                var failure = assertThrows(ExecutionException.class, () -> reply.get(4, TimeUnit.SECONDS));
                var error = Assertions.assertInstanceOf(ServiceError.class, failure.getCause());
                assertEquals(first ? ModelRequests.FIRST_EVENT_TIMEOUT : ModelRequests.STREAM_IDLE_TIMEOUT,
                        error.getMessage());
                assertTrue(ModelRequests.temporary(error));
            } finally {
                release.countDown();
                server.stop(0);
            }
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
    void retriesDisconnectedInferenceWithoutReissuingCompletedTool() throws Exception {
        AtomicInteger received = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> resumed = new AtomicReference<>();
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int request = received.incrementAndGet();
            if (request == 1) {
                respond(exchange, 200, "{\"choices\":[{\"finish_reason\":\"tool_calls\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":null,"
                        + "\"tool_calls\":[{\"id\":\"build-1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"atelier_build\",\"arguments\":\"{}\"}}]}}]}");
            } else if (request == 2) {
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
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(1, failed.getCount());
            assertEquals(3, received.get());
            assertEquals(1, calls.get());
            assertTrue(resumed.get().contains("synthetic-action"));
            assertTrue(resumed.get().contains("build-1"));
            assertTrue(resumed.get().contains("Build"));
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

    @Test
    void formatsSendOnlyTheirOwnParametersAndHonorVisionConsent() throws Exception {
        for (var format : ApiOptions.Format.values()) {
            var received = new AtomicReference<JsonObject>();
            var auth = new AtomicReference<String>();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/test", exchange -> {
                received.set(JsonParser
                        .parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                        .getAsJsonObject());
                auth.set(exchange.getRequestHeaders()
                        .getFirst(format == ApiOptions.Format.MESSAGES ? "x-api-key" : "Authorization"));
                respond(exchange, 200, switch (format) {
                    case CHAT -> response("ok");
                    case RESPONSES -> """
                            {"status":"completed","output":[{"type":"message","role":"assistant",
                            "content":[{"type":"output_text","text":"ok"}]}]}
                            """;
                    case MESSAGES -> """
                            {"type":"message","role":"assistant","stop_reason":"end_turn",
                            "content":[{"type":"text","text":"ok"}]}
                            """;
                });
            });
            server.start();
            var options = new ApiOptions(format, "test", false, false, "high", 0.3, 0.8, 500, 15);
            try (var api = new ChatApi(uri(server, "/test"), KEY, options)) {
                var history = JsonParser.parseString("""
                        [{"role":"system","content":"build"},{"role":"user","content":[{"type":"text","text":"hello"},
                        {"type":"image_url","image_url":{"url":"data:image/png;base64,privateimage"}}]}]
                        """).getAsJsonArray();
                assertEquals("ok", api.complete(history).get(5, TimeUnit.SECONDS).get("content").getAsString());
                var body = received.get();
                assertEquals(format == ApiOptions.Format.MESSAGES ? KEY : "Bearer " + KEY, auth.get());
                String payload = body.toString();
                assertFalse(payload.contains(KEY));
                assertFalse(payload.contains("privateimage"));
                assertFalse(payload.contains("atelier_capture"));
                assertEquals(0.3, body.get("temperature").getAsDouble());
                assertEquals(0.8, body.get("top_p").getAsDouble());
                assertEquals(500, body.get(switch (format) {
                    case CHAT -> "max_completion_tokens";
                    case RESPONSES -> "max_output_tokens";
                    default -> "max_tokens";
                }).getAsInt());

                switch (format) {
                    case CHAT -> assertEquals("high", body.get("reasoning_effort").getAsString());
                    case RESPONSES -> {
                        assertFalse(body.get("store").getAsBoolean());
                        assertEquals("reasoning.encrypted_content",
                                body.getAsJsonArray("include").get(0).getAsString());
                        assertEquals("high", body.getAsJsonObject("reasoning").get("effort").getAsString());
                        assertEquals("function",
                                body.getAsJsonArray("tools").get(0).getAsJsonObject().get("type").getAsString());
                    }

                    case MESSAGES -> {
                        var tool = body.getAsJsonArray("tools").get(0).getAsJsonObject();
                        assertEquals("atelier_context", tool.get("name").getAsString());
                        assertTrue(tool.getAsJsonObject("input_schema").getAsJsonObject("properties").has("help"));
                        assertFalse(tool.has("function"));
                        assertFalse(tool.has("parameters"));
                        assertEquals("adaptive", body.getAsJsonObject("thinking").get("type").getAsString());
                    }
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void acceptsProjectCallsOnlyAfterDiscoveryAndOnlyForTheLead() throws Exception {
        for (var format : ApiOptions.Format.values()) {
            var advertised = new AtomicReference<List<String>>();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/test", exchange -> {
                var request = readRequest(exchange);
                advertised.set(request.getAsJsonArray("tools").asList().stream().map(item -> {
                    var tool = item.getAsJsonObject();
                    return (format == ApiOptions.Format.CHAT ? tool.getAsJsonObject("function") : tool)
                            .get("name").getAsString();
                }).toList());
                respond(exchange, 200, switch (format) {
                    case CHAT -> """
                            {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant",
                            "tool_calls":[{"id":"project","type":"function",
                            "function":{"name":"atelier_project","arguments":"{\\"op\\":\\"projects\\"}"}}]}}]}
                            """;
                    case RESPONSES -> """
                            {"status":"completed","output":[{"type":"function_call","call_id":"project",
                            "name":"atelier_project","arguments":"{\\"op\\":\\"projects\\"}"}]}
                            """;
                    case MESSAGES ->
                        """
                                {"type":"message","role":"assistant","stop_reason":"tool_use",
                                "content":[{"type":"tool_use","id":"project","name":"atelier_project","input":{"op":"projects"}}]}
                                """;
                });
            });
            server.start();
            var options = new ApiOptions(format, "test", false, false, "", null, null, null, 15);
            try (var api = new ChatApi(uri(server, "/test"), KEY, options)) {
                var history = new JsonArray();
                history.add(AgentLoop.message("user", "List my projects"));
                var undiscovered = assertThrows(ExecutionException.class,
                        () -> api.complete(history).get(5, TimeUnit.SECONDS));
                assertEquals("Invalid provider response", undiscovered.getCause().getMessage());
                assertFalse(advertised.get().contains("atelier_project"));

                var help = ToolCatalog.help("project", false, true, ToolRole.LEAD);
                var receipt = AgentLoop.message("tool", help.toString());
                receipt.addProperty("tool_call_id", "help");
                history.add(receipt);
                var reply = api.complete(history).get(5, TimeUnit.SECONDS);
                assertTrue(advertised.get().contains("atelier_project"));
                assertEquals("atelier_project", reply.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                        .getAsJsonObject("function").get("name").getAsString());

                api.role(ToolRole.BUILDER);
                var denied = assertThrows(ExecutionException.class,
                        () -> api.complete(history).get(5, TimeUnit.SECONDS));
                assertEquals("Invalid provider response", denied.getCause().getMessage());
                assertFalse(advertised.get().contains("atelier_project"));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void streamsOrdinarySummariesWithoutLivePreviewOrTools() throws Exception {
        for (var format : ApiOptions.Format.values()) {
            String chunks = switch (format) {
                case MESSAGES -> """
                        data: {"type":"message_start","message":{"type":"message","role":"assistant","content":[]}}

                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Stone "}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hall"}}

                        data: {"type":"content_block_stop","index":0}

                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":7}}

                        data: {"type":"message_stop"}

                        """;
                case CHAT -> """
                        data: {"choices":[{"delta":{"reasoning_content":"plan","content":"Stone "}}]}

                        data: {"choices":[{"delta":{"content":"hall"},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":7}}

                        data: [DONE]

                        """;
                case RESPONSES -> """
                        data: {"type":"response.output_text.delta","delta":"Stone "}

                        data: {"type":"response.completed","response":%s}

                        """.formatted(responsesReply("Stone hall"));
            };
            var sent = new AtomicReference<JsonObject>();
            var release = new CountDownLatch(1);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/summary", exchange -> {
                sent.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8)).getAsJsonObject());
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                try {
                    if (release.await(5, TimeUnit.SECONDS)) {
                        respond(exchange, 200, chunks);
                    }
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
            var options = new ApiOptions(format, "test", false, true, "", null, null, null, 15);
            try (var api = new ChatApi(uri(server, "/summary"), KEY, options)) {
                var history = JsonParser.parseString("""
                        [{"role":"system","content":"Keep the plan"},{"role":"user","content":"Build a hall"},
                        {"role":"assistant","content":"Use stone"}]
                        """).getAsJsonArray();
                var future = api.condense(history, false);
                assertNull(api.live());
                release.countDown();
                var result = future.get(5, TimeUnit.SECONDS);
                assertEquals("Stone hall", result.get("content").getAsString());
                assertFalse(result.has("tool_calls"));

                var request = sent.get();
                assertTrue(request.get("stream").getAsBoolean());
                assertFalse(request.has("tools"));
                switch (format) {
                    case MESSAGES -> {
                        assertEquals("Keep the plan\n", request.get("system").getAsString());
                        assertEquals(JsonParser.parseString("""
                                [{"role":"user","content":[{"type":"text","text":"Build a hall"}]},
                                {"role":"assistant","content":[{"type":"text","text":"Use stone"}]}]
                                """), request.get("messages"));
                    }
                    case CHAT -> {
                        assertEquals(history, request.get("messages"));
                        assertEquals("plan", result.get("reasoning_content").getAsString());
                    }
                    case RESPONSES -> {
                        assertFalse(request.get("store").getAsBoolean());
                        assertEquals(
                                JsonParser.parseString(
                                        """
                                                [{"role":"developer","content":"Keep the plan"},{"role":"user","content":"Build a hall"},
                                                {"role":"assistant","content":"Use stone"}]
                                                """),
                                request.get("input"));
                    }
                }
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    void fallsBackFromUnsupportedResponsesCompactionAfterAContextError() throws Exception {
        var nativeRequests = new CopyOnWriteArrayList<JsonObject>();
        var requests = new CopyOnWriteArrayList<JsonObject>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/responses/compact", exchange -> {
            nativeRequests.add(readRequest(exchange));
            respond(exchange, 404, "");
        });
        server.createContext("/responses", exchange -> {
            var request = readRequest(exchange);
            requests.add(request);
            if (requests.size() == 1) {
                respond(exchange, 413, """
                        {"error":{"code":"context_length_exceeded","message":"Input is too long"}}
                        """);
            } else {
                respond(exchange, 200, responsesReply(request.has("tools") ? "North entrance kept" : "Earlier plan"));
            }
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.RESPONSES, "test", false, false, "", null, null, null, 15);
        try (var api = new ChatApi(uri(server, "/responses"), KEY, options)) {
            var outcome = new CompletableFuture<String>();
            var loop = new AgentLoop(Runnable::run, api::complete, (name, args) -> {
                throw new AssertionError("Compaction must not run a tool");
            }, outcome::complete, failure -> outcome.completeExceptionally(new AssertionError(failure)));
            loop.context(() -> api, () -> {
            });
            String oldPlan = "old plan ".repeat(400);
            loop.restore(List.of(new ConversationStore.Message("player", oldPlan, true, ""),
                    new ConversationStore.Message("agent", oldPlan, false, "")), List.of());
            loop.submit(List.of(new Mailbox.Message(1, "Keep the north entrance", new JsonObject())));

            assertEquals("North entrance kept", outcome.get(5, TimeUnit.SECONDS));
            assertEquals(1, nativeRequests.size());
            assertEquals(3, requests.size());
            var nativeRequest = nativeRequests.getFirst();
            assertFalse(nativeRequest.has("tools"));
            assertTrue(nativeRequest.getAsJsonArray("input").toString().contains(oldPlan));
            assertTrue(requests.getFirst().has("tools"));
            var summary = requests.get(1);
            assertFalse(summary.has("tools"));
            var summaryInput = summary.getAsJsonArray("input");
            assertEquals(nativeRequest.getAsJsonArray("input").asList(),
                    summaryInput.asList().subList(2, summaryInput.size() - 1));
            assertTrue(summaryInput.asList().getLast().getAsJsonObject().get("content").getAsString()
                    .contains("summary only"));
            var continued = requests.getLast();
            assertTrue(continued.has("tools"));
            String continuedInput = continued.getAsJsonArray("input").toString();
            assertTrue(continuedInput.contains("No authorization: Earlier plan"));
            assertTrue(continuedInput.contains("Keep the north entrance"));
            assertFalse(continuedInput.contains(oldPlan));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void responsesSummariesRejectToolsUnavailableToTheRequest() throws Exception {
        var name = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/summary", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, """
                    {"status":"completed","output":[{"type":"function_call","name":"%s",
                    "call_id":"unexpected","arguments":"{}"}]}
                    """.formatted(name.get()));
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.RESPONSES, "test", false, false, "", null, null, null, 15);
        try (var api = new ChatApi(uri(server, "/summary"), KEY, options)) {
            var history = JsonParser
                    .parseString(
                            """
                                    [{"role":"assistant","content":"","responses_output":[{"type":"function_call",
                                      "name":"atelier_context","call_id":"help","arguments":"{\\"help\\":\\"shape\\"}"}]},
                                     {"role":"tool","tool_call_id":"help","content":"{\\"tool\\":\\"atelier_shape\\",\\"usage\\":\\"shape\\"}"}]
                                    """)
                    .getAsJsonArray();
            for (var unavailable : List.of("atelier_nbt", "atelier_capture", "atelier_context", "atelier_shape")) {
                if (unavailable.equals("atelier_shape")) {
                    api.role(ToolRole.OBSERVER);
                }
                name.set(unavailable);
                var failure = assertThrows(ExecutionException.class,
                        () -> api.condense(history, false).get(5, TimeUnit.SECONDS), unavailable);
                assertEquals("Invalid provider response", failure.getCause().getMessage());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exposesProvisionalTextBeforeResponsesStreamCompletes() throws Exception {
        var finish = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write("""
                        data: {"type":"response.reasoning_summary_text.delta","delta":"count"}

                        data: {"type":"response.output_text.delta","delta":"hello"}

                        """.getBytes(StandardCharsets.UTF_8));
                output.flush();
                if (finish.await(10, TimeUnit.SECONDS)) {
                    output.write(
                            """
                                    data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"hello world"}]}]}}

                                    """
                                    .getBytes(StandardCharsets.UTF_8));
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.RESPONSES, "local", false, true, "low", null, null, null, 15);
        try (var api = new ChatApi(uri(server, "/"), KEY, options)) {
            var future = api.complete(new JsonArray());
            var display = api.live();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

            while (display.text().isEmpty() && !future.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(5, display.thinking());
            assertEquals("hello", display.text());
            assertFalse(future.isDone());
            assertThrows(IllegalStateException.class, () -> api.configure(options));
            finish.countDown();
            assertEquals("hello world", future.get(5, TimeUnit.SECONDS).get("content").getAsString());
        } finally {
            finish.countDown();
            server.stop(0);
        }
    }

    @Test
    void responsesStreamUsesEventsInsteadOfMimeOrACompletedJsonBody() throws Exception {
        String terminal = JsonParser.parseString("""
                {"object":"response","status":"completed","output":[{"type":"configuration_update","id":"update"},
                {"type":"function_call","name":"atelier_context","call_id":"c1","arguments":"{}","status":"completed"}]}
                """).toString();
        String completed = "event: message\ndata: {\"type\":\"response.completed\",\"response\":" + terminal + "}\n\n";
        String mixed = "data: {\"type\":\"error\",\"error\":{\"code\":\"invalid_request_error\"}}\n\n" + completed;
        var response = new AtomicReference<>(terminal);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/wire", exchange -> {
            readRequest(exchange);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            respond(exchange, 200, response.get());
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.RESPONSES, "test", false, true, "", null, null, null, 15);
        try (var api = new ChatApi(uri(server, "/wire"), KEY, options)) {
            var history = new JsonArray();
            history.add(AgentLoop.message("user", "Inspect"));
            for (var invalid : List.of(terminal, "<html>Sign in</html>", mixed)) {
                response.set(invalid);
                var failure = assertThrows(ExecutionException.class,
                        () -> api.complete(history).get(5, TimeUnit.SECONDS));
                assertFalse(ModelRequests.temporary(failure.getCause()));
            }

            response.set(completed);
            var result = api.complete(history).get(5, TimeUnit.SECONDS);
            assertEquals("c1", result.getAsJsonArray("tool_calls").get(0).getAsJsonObject().get("id").getAsString());
            assertFalse(result.getAsJsonArray("responses_output").toString().contains("configuration_update"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void distinguishesSingleDocumentOutputLimitsFromMalformedReplies() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var response = new AtomicReference<String>();
        server.createContext("/wire", exchange -> {
            readRequest(exchange);
            respond(exchange, 200, response.get());
        });
        server.start();
        try {
            for (var format : ApiOptions.Format.values()) {
                var options = new ApiOptions(format, "test", false, false, "", null, null, null, 15);
                try (var api = new ChatApi(uri(server, "/wire"), KEY, options)) {
                    response.set(switch (format) {
                        case CHAT -> """
                                {"choices":[{"finish_reason":"length","message":{"role":"assistant","content":"x"}}]}
                                """;
                        case RESPONSES -> """
                                {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}
                                """;
                        case MESSAGES -> """
                                {"role":"assistant","stop_reason":"max_tokens","content":[{"type":"text","text":"x"}]}
                                """;
                    });
                    var capped = assertThrows(ExecutionException.class,
                            () -> api.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
                    assertEquals("Response length limit", capped.getCause().getMessage());
                    assertFalse(ModelRequests.temporary(capped.getCause()));

                    response.set("<html>Expired</html>");
                    var malformed = assertThrows(ExecutionException.class,
                            () -> api.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
                    assertEquals("Invalid provider response", malformed.getCause().getMessage());
                    assertFalse(ModelRequests.temporary(malformed.getCause()));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void completedChatToolCallsNeedAnExplicitNonRefusedToolBoundary() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var response = new AtomicReference<String>();
        server.createContext("/wire", exchange -> {
            readRequest(exchange);
            respond(exchange, 200, response.get());
        });
        server.start();
        try (var api = new ChatApi(uri(server, "/wire"), "test", KEY, false)) {
            String call = """
                    {"role":"assistant","tool_calls":[{"id":"ctx","type":"function",
                    "function":{"name":"atelier_context","arguments":"{}"}}]}
                    """.strip();
            var history = new JsonArray();
            history.add(AgentLoop.message("user", "Inspect"));
            response.set("{\"choices\":[{\"message\":" + call + "}]}");
            assertThrows(ExecutionException.class, () -> api.complete(history).get(5, TimeUnit.SECONDS));

            String envelope = "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":%s}]}";
            response.set(envelope.formatted(call.replace("\"role\":", "\"refusal\":\"No\",\"role\":")));
            assertThrows(ExecutionException.class, () -> api.complete(history).get(5, TimeUnit.SECONDS));

            response.set(envelope.formatted(call));
            var result = api.complete(history).get(5, TimeUnit.SECONDS);
            assertEquals("ctx", result.getAsJsonArray("tool_calls").get(0).getAsJsonObject().get("id").getAsString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamJoinsToolDeltasOnlyAfterCompletion() throws Exception {
        String chunks = """
                data: {"choices":[{"delta":{"reasoning_content":"hidden","content":"hello "}}]}

                data: {"choices":[{"delta":{"content":"world","tool_calls":[{"index":0,"id":"a","function":{"name":"atelier_context","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                """;
        var display = new LiveReply();
        var interrupted = assertThrows(ServiceError.class,
                () -> new EventStream(display).read(stream(chunks), false));
        assertTrue(ModelRequests.temporary(interrupted));
        assertEquals("hello world", display.text());
        assertEquals(6, display.thinking());
        var result = new EventStream(null).read(stream(chunks + "data: [DONE]\n\n"), false);
        assertEquals("hidden", result.get("reasoning_content").getAsString());
        assertEquals("{}", result.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                .getAsJsonObject("function").get("arguments").getAsString());
    }

    @Test
    void messagesReplaysSignedThinkingAndTools() throws Exception {
        var display = new LiveReply();
        String chunks = """
                data: {"type":"message_start","message":{"type":"message","role":"assistant","content":[]}}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"private"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"signed"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"c1","name":"atelier_context"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{}"}}

                data: {"type":"content_block_stop","index":1}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                data: {"type":"message_stop"}

                """;
        var result = new EventStream(display).read(stream(chunks), true);
        assertEquals("", display.text());
        assertEquals(7, display.thinking());
        var history = new JsonArray();
        history.add(result);
        history.add(JsonParser.parseString("""
                {"role":"tool","tool_call_id":"c1","content":"done"}
                """));
        var request = MessagesApi.request(history, null);
        assertFalse(request.has("tools"));
        String payload = request.toString();
        assertTrue(payload.contains("signed") && payload.contains("tool_result"));
        assertFalse(payload.contains("reasoning_content"));
    }

    @Test
    void messagesNativeCompactionAcceptsOnlyThePausedOpaqueBlock() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var response = new AtomicReference<>("""
                {"type":"message","role":"assistant","stop_reason":"compaction",
                "content":[{"type":"compaction","content":"Retained north entrance"}]}
                """);
        server.createContext("/wire", exchange -> {
            var request = readRequest(exchange);
            var edit = request.getAsJsonObject("context_management").getAsJsonArray("edits").get(0).getAsJsonObject();
            boolean nativeRequest = !request.get("stream").getAsBoolean() && !request.has("tools")
                    && "compact_20260112".equals(edit.get("type").getAsString())
                    && edit.get("pause_after_compaction").getAsBoolean()
                    && "compact-2026-01-12".equals(exchange.getRequestHeaders().getFirst("anthropic-beta"));
            respond(exchange, nativeRequest ? 200 : 400, response.get());
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.MESSAGES, "test", false, true, "", null, null, null, 15);
        try (var api = new ChatApi(uri(server, "/wire"), KEY, options)) {
            var history = new JsonArray();
            history.add(AgentLoop.message("user", "Keep the north entrance"));
            var compacted = api.condense(history, true).get(5, TimeUnit.SECONDS);
            assertTrue(compacted.getAsJsonArray("messages_blocks").toString().contains("Retained north entrance"));
            assertFalse(compacted.has("tool_calls"));

            response.set(response.get().replace("]}", ",{\"type\":\"tool_use\",\"id\":\"c1\"}]}"));
            var invalid = assertThrows(ExecutionException.class,
                    () -> api.condense(history, true).get(5, TimeUnit.SECONDS));
            assertEquals("Invalid provider response", invalid.getCause().getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsInvalidSamplerAndEffort() {
        assertThrows(IllegalArgumentException.class,
                () -> new ApiOptions(ApiOptions.Format.CHAT, "test", false, true, "",
                        Double.NaN, 0.9, null, 10));
        assertThrows(IllegalArgumentException.class,
                () -> new ApiOptions(ApiOptions.Format.CHAT, "test", false, true,
                        "xhigh", null, null, null, 180, false, true));
        var request = new JsonObject();
        new ApiOptions(ApiOptions.Format.CHAT, "example", false, true, "high", null, null, 250, 60, false, true)
                .apply(request);
        assertEquals(250, request.get("max_tokens").getAsInt());
        assertEquals("enabled", request.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals(3, ApiOptions.Format.values().length);
    }

    @Test
    void detectsImageInputByModelAndHonorsForcedText() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new AtomicReference<String>();
        var queries = new AtomicInteger();
        server.createContext("/v1/models", x -> {
            queries.incrementAndGet();
            respond(x, 200,
                    "{\"data\":[{\"id\":\"unknown-name\",\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}}]}");
        });

        server.createContext("/v1/chat/completions", x -> {
            seen.set(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(x, 200, response("ok"));
        });
        server.start();
        var opts = new ApiOptions(ApiOptions.Format.CHAT, "unknown-name", false, false, "", null, null, null, 8, true,
                false);
        try (var api = new ChatApi(uri(server, "/v1/chat/completions"), KEY, opts)) {
            api.complete(new JsonArray()).get();
            assertTrue(seen.get().contains("atelier_capture"));
            api.configure(opts.withModel("second", ""));
            api.complete(new JsonArray()).get();
            assertFalse(seen.get().contains("atelier_capture"));
            api.configure(ApiOptions.defaults("unknown-name", false));
            api.complete(new JsonArray()).get();
            assertFalse(seen.get().contains("atelier_capture"));
            assertEquals(2, queries.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesFailedMetadataWithoutSendingImagesAndPreservesVersionQuery() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var probes = new AtomicInteger();
        String query = "api-version=2025-01-01";
        server.createContext("/v1/models", exchange -> {
            if (!query.equals(exchange.getRequestURI().getRawQuery()) || probes.incrementAndGet() == 1) {
                respond(exchange, 503, "{}");
                return;
            }
            respond(exchange, 200, "{\"data\":[{\"id\":\"test\",\"input_modalities\":[\"text\",\"image\"]}]}");
        });
        server.createContext("/v1/chat/completions", exchange -> {
            boolean hasImage = readRequest(exchange).toString().contains("synthetic-image");
            if (!query.equals(exchange.getRequestURI().getRawQuery())) {
                respond(exchange, 400, "{}");
            } else {
                respond(exchange, 200, response(hasImage ? "image" : "text"));
            }
        });
        server.start();
        var options = new ApiOptions(ApiOptions.Format.CHAT, "test", false, false, "", null, null, null, 15, true,
                false);
        try (var api = new ChatApi(uri(server, "/v1/?" + query), KEY, options)) {
            var history = JsonParser.parseString("""
                    [{"role":"user","content":[{"type":"text","text":"inspect"},
                    {"type":"image_url","image_url":{"url":"data:image/png;base64,synthetic-image"}}]}]
                    """).getAsJsonArray();
            assertEquals("text", api.complete(history).get(5, TimeUnit.SECONDS).get("content").getAsString());
            assertFalse(api.vision());
            assertEquals("image", api.complete(history).get(5, TimeUnit.SECONDS).get("content").getAsString());
            assertTrue(api.vision());
            assertEquals("image", api.complete(history).get(5, TimeUnit.SECONDS).get("content").getAsString());
            assertEquals(2, probes.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void editOptionsFollowToolSpecificFieldPlacement() {
        for (String input : List.of("'preview':true", "'preview':false", "'options':{'preview':false}",
                "'pace':8", "'protect':[],'options':{'protect':[]}")) {
            var args = JsonParser.parseString("{'parts':[{'block':'stone','from':[0,64,0]}]," + input + "}")
                    .getAsJsonObject();
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_build", args), input);
        }

        var build = JsonParser.parseString("""
                {"parts":[{"block":"stone","from":[0,64,0]}],"label":"one",
                 "inside":{"from":[0,64,0],"to":[1,64,1]},"protect":[],"options":{"pace":8}}
                """).getAsJsonObject();
        var expected = build.deepCopy();
        expected.remove("options");
        expected.addProperty("pace", 8);
        ToolCatalog.expandOptions("atelier_build", build);
        assertEquals(expected, build);

        var export = JsonParser.parseString("{'op':'export','name':'pier','from':[0,64,0],'to':[1,64,1],"
                + "'options':{'preview':true}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_structure", export);
        assertTrue(export.get("preview").getAsBoolean());
        assertFalse(export.has("options"));

        var shape = JsonParser.parseString("""
                {"type":"cuboid","block":"stone","center":[0,64,0],"size":[1,1,1],
                 "options":{"label":"two","inside":{"from":[0,64,0],"to":[1,64,1]},"protect":[]}}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_shape", shape);
        assertEquals("two", shape.get("label").getAsString());
        assertEquals(64, shape.getAsJsonObject("inside").getAsJsonArray("to").get(1).getAsInt());
        assertTrue(shape.getAsJsonArray("protect").isEmpty());
        assertFalse(shape.has("options"));
    }

    @Test
    void actionOptionsAreLimitedToTheChosenOperationAndLayer() {
        var list = JsonParser.parseString("{'op':'list','options':{'offset':2,'limit':10}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_action", list);
        assertEquals(JsonParser.parseString("{'op':'list','offset':2,'limit':10}"), list);

        for (var entry : JsonParser.parseString("""
                {"request":"one","area":{"from":[0,64,0],"to":[1,64,1]},"block":"stone","unknown":true}
                """).getAsJsonObject().entrySet()) {
            var args = JsonParser.parseString("{'op':'list','options':{'offset':2}}").getAsJsonObject();
            args.getAsJsonObject("options").add(entry.getKey(), entry.getValue());
            var error = assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_action", args));
            assertTrue(error.getMessage().contains("options." + entry.getKey()));
        }

        for (String input : List.of("{'op':'list','offset':2}", "{'op':'stop','options':{'action':'one'}}",
                "{'op':'claim','regions':[1],'options':{'offset':2}}", "{'op':'list','ticket':'one'}")) {
            var args = JsonParser.parseString(input).getAsJsonObject();
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_action", args),
                    input);
        }
    }

    @Test
    void sectionSourceBelongsAtTheTopLevelUnlikeSurveyAndCapture() {
        var section = JsonParser.parseString("{'from':[0,64,0],'to':[1,64,1],'source':'world','offset':1}")
                .getAsJsonObject();
        ToolCatalog.expandOptions("atelier_section", section);
        assertEquals("world", section.get("source").getAsString());
        assertEquals(1, section.get("offset").getAsInt());

        var survey = JsonParser.parseString("{'mode':'summary','from':[0,64,0],'to':[1,64,1],"
                + "'options':{'source':'world'}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_survey", survey);
        assertEquals("world", survey.get("source").getAsString());
        assertFalse(survey.has("options"));

        var photo = JsonParser
                .parseString("{'camera':'A','region':2,'cameraSource':'group','options':{'source':'world'}}")
                .getAsJsonObject();
        ToolCatalog.expandOptions("atelier_capture", photo);
        assertEquals("world", photo.get("source").getAsString());
        assertFalse(photo.has("options"));

        var sectionWithOptions = JsonParser
                .parseString("{'from':[0,64,0],'to':[1,64,1],'options':{'source':'world'}}").getAsJsonObject();
        assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_section", sectionWithOptions));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_survey", survey));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_capture", photo));
    }

    @Test
    void scratchOwnersCannotPickLeaseDuration() {
        for (String request : List.of(
                "{'op':'read','lease':'a','from':[1,1,1],'to':[3,3,3]}",
                "{'op':'import','lease':'a','from':[1,64,1],'target':[0,0,0],'includeAir':true}",
                "{'op':'import','lease':'a','from':[1,64,1],'target':[0,0,0],'includeAir':false}")) {
            ToolCatalog.expandOptions("atelier_scratch", JsonParser.parseString(request).getAsJsonObject());
        }
        for (String field : List.of("lifetimeMinutes", "queueMinutes", "duration", "ticks", "leaseTicks")) {
            var input = JsonParser.parseString("{'op':'allocate','preset':'small'}").getAsJsonObject();
            input.addProperty(field, 1);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_scratch", input));
        }
    }

    @Test
    void rejectAmbiguousAndUnknownFieldsBeforeDispatch() {
        for (String call : List.of(
                "survey {'mode':'section'}", "survey {'mode':'terrain','options':{'image':true}}",
                "survey {'mode':'summary','options':{'offset':1}}",
                "capture {'region':1}", "capture {'camera':'A','region':0}",
                "capture {'camera':'A','save':'B'}", "capture {'camera':'A','options':{'fov':10}}",
                "build {'parts':[{'from':[0,64,0],'block':'stone'}],'options':{'onyl':'air'}}",
                "agent_reply {'op':'deny','region':1,'request':'one'}",
                "agent_reply {'op':'allow','request':'one','name':'A','task':'inspect','region':1,'worker':1}",
                "structure {'op':'import','name':'pier','at':[0,64,0],'options':{'version':'1.12'}}",
                "scratch {'op':'read','lease':'a','parts':[]}",
                "scratch {'op':'resume','lease':'a','admin':true}",
                "scratch {'op':'renewApprove','lease':'a'}",
                "scratch {'op':'renew','lease':'a','renewVersion':'first'}",
                "scratch {'op':'renew','lease':'a','approved':true}",
                "scratch {'op':'renew','lease':'a','duration':300}",
                "scratch {'op':'stop'}",
                "terrain {'op':'level','from':[0,64,0],'to':[1,64,1],'block':'stone','y':64,'options':{'amplitude':2}}")) {
            var split = call.split(" ", 2);
            var input = JsonParser.parseString(split[1]).getAsJsonObject();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_" + split[0], input), call);
        }

        var approval = JsonParser.parseString("{'op':'allow','request':'one','name':'A','task':'inspect','region':1}")
                .getAsJsonObject();
        ToolCatalog.expandOptions("atelier_agent_reply", approval);
        var delegate = approval.deepCopy();
        delegate.addProperty("op", "delegate");
        var error = assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_team", delegate));
        assertTrue(error.getMessage().contains("field request"));
    }

    @Test
    void modelsCannotStartLiveWorkOrUseUnsupportedApprovalOperations() {
        var start = JsonParser.parseString("{'op':'start'}").getAsJsonObject();
        var error = assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_action", start));
        assertTrue(error.getMessage().contains("Only the player"));

        var unsupported = JsonParser.parseString("{'op':'stop','request':'one'}").getAsJsonObject();
        assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_agent_reply", unsupported));
    }

    @Test
    void misplacedBatchConstraintsNeverDisappearSilently() {
        var args = JsonParser.parseString(
                "{\"protect\":[],\"parts\":[{\"only\":\"stone\"},{}]}").getAsJsonObject();
        ToolCatalog.checkBuildParts(args);
        var part = args.getAsJsonArray("parts").get(1).getAsJsonObject();
        for (String key : List.of("protect", "inside", "select", "depends", "tile")) {
            part.add(key, new JsonArray());
            var problem = Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.checkBuildParts(args));
            assertTrue(problem.getMessage().contains("parts[1]." + key));
            part.remove(key);
        }

        var options = new JsonObject();
        options.add("select", new JsonArray());
        part.add("options", options);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.checkBuildParts(args));
    }

    @Test
    void workersReceiveOnlyAssignableOperations() {
        for (var role : ToolRole.values()) {
            for (var raw : role.scope(ToolCatalog.managedTools(true, true))) {
                var entry = raw.getAsJsonObject();
                var name = entry.get("name").getAsString();
                var fields = entry.getAsJsonObject("inputSchema").getAsJsonObject("properties");
                assertTrue(role.allows(name, null));

                if (fields.has("op")) {
                    for (var op : fields.getAsJsonObject("op").getAsJsonArray("enum")) {
                        assertTrue(role.allows(name, op.getAsString()));
                    }
                }

                if (role == ToolRole.OBSERVER) {
                    assertFalse(fields.has("save"));
                }
            }
        }

        assertFalse(ToolRole.OBSERVER.allows("atelier_scratch", "export"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_build", null));
        assertTrue(ToolRole.BUILDER.allows("atelier_build", null));
        assertFalse(ToolRole.BUILDER.allows("atelier_agent_reply", "allow"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_agent_reply", "deny"));
        assertFalse(ToolCatalog.managedTools(false, true).toString().contains("atelier_agent_reply"));
        assertFalse(ToolRole.BUILDER.allows("atelier_action", "present"));
        assertTrue(ToolRole.BUILDER.allows("atelier_team", "report"));
        assertFalse(ToolRole.BUILDER.allows("atelier_project", null));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.help("project", true, true, ToolRole.BUILDER));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.help("project", true, false, ToolRole.OBSERVER));
    }

    @Test
    void externalOperationsStayWithExternalClients() {
        for (boolean managed : new boolean[]{true, false}) {
            var catalog = managed ? ToolCatalog.managedTools(true, true) : ToolCatalog.tools();
            String schema = catalog.toString();
            assertEquals(managed, schema.contains("\"message_id\""));
            assertEquals(!managed, schema.contains("\"worker\""));
            assertEquals(!managed, schema.contains("atelier_message"));
            assertEquals(managed, schema.contains("atelier_agent_reply"));
            assertEquals(!managed,
                    ToolCatalog.help("team", true, managed, ToolRole.LEAD).toString().contains("report"));

            for (var entry : catalog) {
                var tool = entry.getAsJsonObject();
                var properties = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
                switch (tool.get("name").getAsString()) {
                    case "atelier_team" -> {
                        assertEquals(!managed, properties.has("text"));
                        assertEquals(!managed, properties.toString().contains("\"report\""));
                    }

                    case "atelier_action" -> assertEquals(!managed, properties.toString().contains("\"resume\""));
                    case "atelier_project" -> assertTrue(properties.toString().contains("\"resume\""));
                }
            }
        }
    }

    @Test
    void discoversAndForgetsOnlyOptionalOperations() {
        var history = new JsonArray();
        var initial = ToolCatalog.direct(history, false).toString();
        assertFalse(initial.contains("atelier_shape"));
        assertFalse(initial.contains("\"worker\""));
        assertFalse(initial.contains("\"preview\""));
        var item = new JsonObject();
        item.addProperty("role", "tool");
        item.addProperty("content", ToolCatalog.help("shape", false, true, ToolRole.LEAD).toString());
        history.add(item);
        assertTrue(ToolCatalog.direct(history, false).toString().contains("atelier_shape"));
        assertFalse(ToolCatalog.direct(new JsonArray(), false).toString().contains("atelier_shape"));
        assertTrue(initial.length() < 6000);
    }

    private static InputStream stream(String data) {
        return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
    }

    private static URI uri(HttpServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static String response(String text) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"}}]}";
    }

    private static String responsesReply(String text) {
        return "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"output_text\",\"text\":\"" + text + "\"}]}]}";
    }

    private static JsonObject readRequest(HttpExchange exchange) throws IOException {
        return JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                .getAsJsonObject();
    }

    private static void slowJson(HttpExchange exchange, String value, Duration streamWait, boolean headersFirst)
            throws IOException {
        var request = readRequest(exchange);
        if ((request.has("stream") && request.get("stream").getAsBoolean())
                || !"application/json".equals(exchange.getRequestHeaders().getFirst("Accept"))) {
            respond(exchange, 400, "{}");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        try {
            if (!headersFirst) {
                Thread.sleep(streamWait.multipliedBy(2));
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                if (headersFirst) {
                    output.write(bytes[0]);
                    output.flush();
                    Thread.sleep(streamWait.multipliedBy(2));
                }
                int start = headersFirst ? 1 : 0;
                output.write(bytes, start, bytes.length - start);
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void holdBody(HttpExchange exchange, int status, String fragment, CountDownLatch bodyStarted,
            CountDownLatch release) throws IOException {
        readRequest(exchange);
        exchange.sendResponseHeaders(status, 0);
        try (var output = exchange.getResponseBody()) {
            output.write(fragment.getBytes(StandardCharsets.UTF_8));
            output.flush();
            bodyStarted.countDown();
            release.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
