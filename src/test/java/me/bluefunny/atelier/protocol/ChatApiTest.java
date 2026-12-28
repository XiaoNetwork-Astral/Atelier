package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

final class ChatApiTest {
    private static final String KEY = "synthetic-test-token";

    @Test
    void playerQuestionSchemaAllowsFourChoicesInEitherCatalog() {
        for (var catalog : List.of(ToolCatalog.tools(), ToolCatalog.managedTools(true))) {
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
            } else if (broken.getAndSet(false)) {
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
                            {"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}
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
                assertFalse(body.toString().contains(KEY));
                assertFalse(body.toString().contains("privateimage"));
                assertFalse(body.toString().contains("atelier_capture"));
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
                        assertEquals("high", body.getAsJsonObject("reasoning").get("effort").getAsString());
                        assertEquals("function",
                                body.getAsJsonArray("tools").get(0).getAsJsonObject().get("type").getAsString());
                    }

                    case MESSAGES -> {
                        assertTrue(body.getAsJsonArray("tools").get(0).getAsJsonObject().has("input_schema"));
                        assertEquals("adaptive", body.getAsJsonObject("thinking").get("type").getAsString());
                    }
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void exposesProvisionalTextBeforeResponsesStreamCompletes() throws Exception {
        var finish = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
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
        var result = new EventStream(new LiveReply()).read(stream(chunks + "data: [DONE]\n\n"), false);
        assertEquals("hidden", result.get("reasoning_content").getAsString());
        assertEquals("{}", result.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                .getAsJsonObject("function").get("arguments").getAsString());
    }

    @Test
    void messagesReplaysSignedThinkingAndTools() throws Exception {
        var display = new LiveReply();
        String chunks = """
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
        var history = new JsonArray();
        history.add(result);
        history.add(JsonParser.parseString("""
                {"role":"tool","tool_call_id":"c1","content":"done"}
                """));
        String request = MessagesApi.request(history, new JsonArray()).toString();
        assertTrue(request.contains("signed") && request.contains("tool_result"));
        assertFalse(request.contains("reasoning_content"));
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
    void optionsFollowPublishedFieldPlacement() {
        for (var tool : ToolCatalog.tools(true)) {
            var entry = tool.getAsJsonObject();
            String name = entry.get("name").getAsString();
            var fields = entry.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            for (String key : fields.keySet()) {
                var args = new JsonObject();
                var options = new JsonObject();
                options.addProperty(key, true);
                args.add("options", options);
                Assertions.assertThrows(IllegalArgumentException.class,
                        () -> ToolCatalog.expandOptions(name, args), name + "." + key);
            }
        }

        for (String retired : List.of("{\"preview\":true}", "{\"preview\":false}",
                "{\"options\":{\"preview\":false}}", "{\"pace\":8}", "{\"protect\":[],\"options\":{\"protect\":[]}}")) {
            var args = JsonParser.parseString(retired).getAsJsonObject();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_build", args));
        }

        for (String retired : List.of("area", "block")) {
            var args = new JsonObject();
            var options = new JsonObject();
            options.addProperty(retired, "stone");
            args.add("options", options);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_action", args));
        }

        var valid = JsonParser.parseString(
                "{\"label\":\"one\",\"inside\":{},\"protect\":[],\"options\":{\"pace\":8}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_build", valid);
        assertEquals(8, valid.get("pace").getAsInt());
        assertTrue(valid.has("protect") && valid.has("inside") && valid.has("label") && !valid.has("options"));
        var export = JsonParser.parseString(
                "{\"op\":\"export\",\"options\":{\"preview\":true}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_structure", export);
        assertTrue(export.get("preview").getAsBoolean());
        var shape = JsonParser.parseString(
                "{\"options\":{\"label\":\"two\",\"inside\":{},\"protect\":[]}}").getAsJsonObject();
        ToolCatalog.expandOptions("atelier_shape", shape);
        assertTrue(shape.has("protect") && shape.has("inside") && shape.has("label"));
    }

    @Test
    void scratchOwnersCannotPickLeaseDurationAndLegacyCopyArgumentsStillWork() {
        for (String request : List.of(
                "{'op':'read','lease':'a','to':[3,3,3]}",
                "{'op':'import','lease':'a','includeAir':true}",
                "{'op':'import','lease':'a','includeAir':false}")) {
            ToolCatalog.expandOptions("atelier_scratch", JsonParser.parseString(request).getAsJsonObject());
        }

        for (String field : List.of("lifetimeMinutes", "duration", "ticks", "leaseTicks")) {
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
                "build {'options':{'onyl':'air'}}", "action {'op':'claim','options':{'offset':0}}",
                "agent_reply {'op':'stop','request':'one'}", "agent_reply {'op':'deny','region':1,'request':'one'}",
                "agent_reply {'op':'allow','request':'one','worker':1}", "action {'op':'start'}",
                "structure {'op':'import','options':{'version':'1.12'}}",
                "scratch {'op':'read','lease':'a','parts':[]}", "terrain {'op':'level','options':{'amplitude':2}}")) {
            var split = call.split(" ", 2);
            var input = JsonParser.parseString(split[1]).getAsJsonObject();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_" + split[0], input), call);
        }

        var approval = JsonParser.parseString("{'op':'allow','request':'one'}")
                .getAsJsonObject();
        ToolCatalog.expandOptions("atelier_agent_reply", approval);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_team", approval));
        var photo = JsonParser
                .parseString("{'camera':'A','region':2,'cameraSource':'group','options':{'source':'world'}}")
                .getAsJsonObject();
        ToolCatalog.expandOptions("atelier_capture", photo);
        assertEquals("world", photo.get("source").getAsString());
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
            for (var raw : role.scope(ToolCatalog.managedTools(true))) {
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
        assertFalse(ToolCatalog.managedTools(false).toString().contains("atelier_agent_reply"));
        assertFalse(ToolRole.BUILDER.allows("atelier_action", "present"));
        assertTrue(ToolRole.BUILDER.allows("atelier_team", "report"));
        assertFalse(ToolRole.BUILDER.allows("atelier_project", null));
    }

    @Test
    void externalOperationsStayWithExternalClients() {
        for (boolean managed : new boolean[]{true, false}) {
            var catalog = managed ? ToolCatalog.managedTools(true) : ToolCatalog.tools();
            assertEquals(managed, catalog.toString().contains("\"message_id\""));
            assertEquals(!managed, catalog.toString().contains("\"worker\""));
            assertEquals(!managed, catalog.toString().contains("atelier_message"));
            assertEquals(managed, catalog.toString().contains("atelier_agent_reply"));
            assertEquals(!managed, ToolCatalog.help("team", true, managed).toString().contains("report"));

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
        item.addProperty("content", ToolCatalog.help("shape").toString());
        history.add(item);
        assertTrue(ToolCatalog.direct(history, false).toString().contains("atelier_shape"));
        assertFalse(ToolCatalog.direct(new JsonArray(), false).toString().contains("atelier_shape"));
        assertTrue(initial.length() < 6000);
        System.out.println("Initial direct catalog characters=" + initial.length());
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

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
