package me.bluefunny.atelier.subscription;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.protocol.AgentLoop;
import me.bluefunny.atelier.protocol.Mailbox;
import me.bluefunny.atelier.protocol.ModelChoice;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.ToolCatalog;

final class PlanInferenceTest {
    private static final String MODEL = "synthetic-model";
    private static final String TOKEN = "local-synthetic-credential-123";
    private static final String CALL = """
            {"id":"fc_synthetic","type":"function_call","namespace":"atelier","name":"capture",
             "call_id":"call_synthetic","status":"completed","arguments":"{}"}
            """;
    private static final String REASONING = """
            {"id":"rs_synthetic","type":"reasoning","summary":[],"encrypted_content":"synthetic-encrypted"}
            """;
    private static final String COMMENTARY = """
            {"id":"msg_synthetic","type":"message","role":"assistant","status":"completed","phase":"commentary",
             "content":[{"type":"output_text","text":"Inspecting.","annotations":[]}]}
            """;

    @Test
    void replaysReasoningPhaseFunctionOutputAndImagesThroughAgentLoop() {
        var json = new ResponsesJson(true);
        var requests = new ArrayList<JsonObject>();
        var visible = new ArrayList<String>();
        var errors = new ArrayList<String>();
        var invoked = new AtomicInteger();
        String first = ": keepalive\r\n\r\n" + event("response.reasoning_summary_text.delta", "\"delta\":\"private\"")
                + event("response.output_text.delta", "\"delta\":\"provisional\"")
                + event("response.output_item.done", "\"item\":" + REASONING.strip())
                + completed(REASONING.replace("synthetic-encrypted", "partial"), COMMENTARY, CALL);
        String second = completed(COMMENTARY.replace("Inspecting.", "Finished.").replace("commentary", "final_answer"));
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(json.request(MODEL, history));

            try {
                return CompletableFuture.completedFuture(read(json, requests.size() == 1 ? first : second));
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }, (name, args) -> {
            assertEquals("atelier_capture", name);
            assertTrue(args.isEmpty());
            invoked.incrementAndGet();
            return CompletableFuture.completedFuture(ResponsesJson.parse("""
                    {"content":[{"type":"text","text":"Captured"},
                                {"type":"image","mimeType":"image/png","data":"c3ludGhldGlj"}]}
                    """));
        }, visible::add, errors::add);
        loop.submit(List.of(new Mailbox.Message(1, "Capture", new JsonObject())));

        assertTrue(errors.isEmpty());
        assertEquals(List.of("Inspecting.", "Finished."), visible);
        assertEquals(1, invoked.get());
        assertEquals(2, requests.size());
        var request = requests.get(1);
        assertTrue(request.get("stream").getAsBoolean());
        assertFalse(request.get("store").getAsBoolean());
        assertFalse(request.has("previous_response_id"));

        var group = record(request.getAsJsonArray("tools"), 0);
        assertEquals("namespace", string(group, "type"));
        assertEquals("atelier", string(group, "name"));
        assertTrue(group.getAsJsonArray("tools").asList().stream()
                .map(item -> item.getAsJsonObject().get("name").getAsString()).anyMatch("capture"::equals));

        var input = request.getAsJsonArray("input");
        assertEquals("developer", string(record(input, 0), "role"));
        assertEquals("synthetic-encrypted", string(record(input, 2), "encrypted_content"));
        assertEquals("commentary", string(record(input, 3), "phase"));
        assertEquals("function_call", string(record(input, 4), "type"));
        assertEquals("atelier", string(record(input, 4), "namespace"));
        assertEquals("function_call_output", string(record(input, 5), "type"));
        assertEquals("call_synthetic", string(record(input, 5), "call_id"));
        assertEquals("Captured\n", string(record(input, 5), "output"));
        var image = record(record(input, 6).getAsJsonArray("content"), 0);
        assertEquals("input_image", string(image, "type"));
        assertEquals("data:image/png;base64,c3ludGhldGlj", string(image, "image_url"));
    }

    @Test
    void requiresACompleteTerminalEventBeforeAnyToolCanRun() {
        var json = new ResponsesJson(true);
        String provisional = event("response.output_item.done", "\"item\":" + CALL.strip());
        String incomplete = event("response.incomplete", "\"response\":{\"status\":\"incomplete\"}");
        String rejected = event("response.failed", """
                "response":{"status":"failed","error":{"code":"subscription_sharing_usage_limit_exceeded",
                "message":"local-synthetic-credential-123"}}
                """.strip());

        var truncated = assertThrows(PlanInference.Failure.class, () -> read(json, provisional));
        assertEquals("Responses stream ended before completion", truncated.getMessage());
        var unfinished = assertThrows(PlanInference.Failure.class, () -> read(json, provisional + incomplete));
        assertEquals("Responses stream was incomplete", unfinished.getMessage());
        var missingDelimiter = assertThrows(PlanInference.Failure.class,
                () -> read(json, completed(CALL).stripTrailing()));
        assertEquals("Responses stream ended before completion", missingDelimiter.getMessage());
        var limited = assertThrows(PlanInference.Failure.class, () -> read(json, provisional + rejected));
        assertEquals("subscription_sharing_usage_limit_exceeded", limited.code());
        assertFalse(limited.getMessage().contains(TOKEN));
        assertNull(limited.getCause());

        var invoked = new AtomicInteger();
        var errors = new ArrayList<String>();
        var loop = new AgentLoop(Runnable::run, history -> {
            try {
                return CompletableFuture.completedFuture(read(json, provisional + incomplete));
            } catch (IOException | PlanInference.Failure failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }, (name, args) -> {
            invoked.incrementAndGet();
            return CompletableFuture.completedFuture(new JsonObject());
        }, text -> {
        }, errors::add);
        loop.submit(List.of(new Mailbox.Message(1, "Capture", new JsonObject())));
        assertEquals(0, invoked.get());
        assertEquals(1, errors.size());
    }

    @Test
    void rejectsTheWholeBatchWhenACallIsMalformedUnregisteredOrAmbiguous() {
        var json = new ResponsesJson(true);
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL, CALL)));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL.replace("{}", "{"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL.replace("{}", "{unquoted:1}"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL.replace("atelier", "foreign"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL.replace("capture", "message"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL.replace("completed", "incomplete"))));
    }

    @Test
    void textOnlyOmitsCaptureAndImagesWithoutChangingHistory() {
        var json = new ResponsesJson(false);
        var history = new JsonArray();
        history.add(ResponsesJson.parse("""
                {"role":"user","content":[{"type":"text","text":"Keep this"},
                {"type":"image_url","image_url":{"url":"data:image/png;base64,c3ludGhldGlj"}}]}
                """));
        var request = json.request(MODEL, history);
        assertTrue(history.toString().contains("c3ludGhldGlj"));
        var sent = request.toString();
        assertTrue(sent.contains("Keep this"));
        assertFalse(sent.contains("options.image"));
        assertFalse(
                ToolCatalog.help("survey", false).toString().contains("options.image"));
        assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.help("capture", false));
        assertFalse(sent.contains("c3ludGhldGlj"));
        var group = record(request.getAsJsonArray("tools"), 0);
        assertTrue(group.getAsJsonArray("tools").asList().stream()
                .noneMatch(tool -> "capture".equals(string(tool.getAsJsonObject(), "name"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL)));
    }

    @Test
    void filtersConfigurationOnlyFromNativeCompaction() {
        var response = ResponsesJson.parse("""
                {"output":[{"type":"configuration_update","id":"conf_synthetic"},
                          {"type":"compaction","encrypted_content":"opaque"}]}
                """);
        var output = response.getAsJsonArray("output");
        var history = new JsonArray();
        history.add(ResponsesJson.compacted(response));
        var json = new ResponsesJson(true);

        var compact = json.compact(MODEL, history);
        assertEquals(ResponsesJson.parse("""
                {"model":"synthetic-model","input":[{"type":"compaction","encrypted_content":"opaque"}]}
                """), compact);

        var summary = json.request(MODEL, history, false);
        assertFalse(summary.has("tools"));
        assertFalse(summary.get("store").getAsBoolean());
        assertTrue(summary.get("stream").getAsBoolean());
        assertEquals(output, summary.getAsJsonArray("input"));

        var turn = json.request(MODEL, history);
        assertEquals(output, turn.getAsJsonArray("input"));
    }

    @Test
    void onlyOffersReasoningLevelsAdvertisedForTheSelectedPlanModel() {
        var choices = ResponsesJson.catalog("""
                {"models":[{"slug":"a","display_name":"Model A","visibility":"list",
                    "supported_reasoning_levels":[{"effort":"low"},{"effort":"high"},{"effort":"high"}],
                    "default_reasoning_level":"low"},
                    {"slug":"b","visibility":"list","default_reasoning_level":"high"}]}
                """);
        assertEquals("a", choices.getFirst().display());
        assertEquals(List.of("low", "high"), choices.getFirst().efforts());
        assertEquals("low", choices.getFirst().defaultEffort());
        assertTrue(choices.getLast().efforts().isEmpty());
        assertTrue(choices.getLast().defaultEffort().isEmpty());
    }

    @Test
    void reportsStatusAndKnownCodesWithoutExposingCredentials() {
        var unauthorized = assertThrows(PlanInference.Failure.class, () -> PlanInference.checkStatus(401,
                bytes("{\"detail\":\"" + TOKEN + "\"}"), TOKEN));
        assertEquals("HTTP 401", unauthorized.getMessage());
        assertTrue(unauthorized.detail().contains("HTTP 401"));
        assertFalse(unauthorized.detail().contains(TOKEN));
        assertFalse(unauthorized.toString().contains(TOKEN));

        var unsupported = assertThrows(PlanInference.Failure.class, () -> PlanInference.checkStatus(400, bytes("""
                {"error":{"code":"subscription_sharing_unsupported_capability","param":"tools[0].execution",
                "message":"local-synthetic-credential-123"}}
                """), TOKEN));
        assertEquals("subscription_sharing_unsupported_capability", unsupported.code());
        assertFalse(unsupported.detail().contains(TOKEN));
        assertFalse(unsupported.toString().contains(TOKEN));
    }

    @Test
    void preservesTheOrderOfVisibleModels() {
        var choices = ResponsesJson.catalog("""
                {"models":[{"slug":"b","display_name":"B","visibility":"list"},
                 {"slug":"hidden","visibility":"hidden"},{"slug":"a","display_name":"A","visibility":"list"}]}
                """);
        assertEquals(List.of("b", "a"), choices.stream().map(ModelChoice::id).toList());
    }

    @Test
    void stripsReflectedCredentialBeforeShorteningTheProviderMessage() {
        var body = "{\"error\":{\"code\":\"bad_field\",\"message\":\"" + "ok ".repeat(112) + TOKEN + "\"}}";
        var failure = assertThrows(PlanInference.Failure.class,
                () -> PlanInference.checkStatus(400, bytes(body), TOKEN));
        assertTrue(failure.detail().contains("HTTP 400"));
        assertTrue(failure.detail().contains("bad_field"));
        assertFalse(failure.detail().contains(TOKEN.substring(0, 8)));
    }

    @Test
    void cancelsWhileWaitingForAuthorizationAndRedactsItsFailure() {
        var token = new CompletableFuture<String>();
        var inference = new PlanInference(() -> token, MODEL, false);
        var reply = inference.complete(new JsonArray());
        inference.close();
        assertTrue(reply.isCancelled());
        assertTrue(inference.complete(new JsonArray()).isCancelled());
        assertFalse(token.isCancelled());
        token.completeExceptionally(new IllegalStateException(TOKEN));

        try (var unavailable = new PlanInference(() -> token, MODEL, false)) {
            var failed = assertThrows(CompletionException.class, () -> unavailable.complete(new JsonArray()).join());
            assertFalse(failed.toString().contains(TOKEN));
            assertNull(failed.getCause().getCause());
        }
    }

    @Test
    void readsRealResponsesSseWithMissingOrIncorrectContentType() throws Exception {
        var calls = new AtomicInteger();
        var request = new AtomicReference<JsonObject>();
        var target = new AtomicReference<List<String>>();
        try (var wire = Wire.open(exchange -> {
            target.set(List.of(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Accept")));
            request.set(ResponsesJson.parse(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)));
            String mime = calls.getAndIncrement() == 0 ? null : "text/html; charset=utf-8";
            String events = "\uFEFF: keepalive\r\n\r\n"
                    + completed(COMMENTARY).replace("event: response.completed", "event: message");
            respond(exchange, 200, mime, events);
        }); var inference = wire.inference()) {
            for (int i = 0; i < 2; i++) {
                var reply = inference.complete(new JsonArray()).get(5, TimeUnit.SECONDS);
                assertEquals("Inspecting.", string(reply, "content"));
                assertEquals(List.of("POST", "/v1/responses", "text/event-stream"), target.get());
                assertTrue(request.get().get("stream").getAsBoolean());
                assertFalse(request.get().get("store").getAsBoolean());
            }
        }
    }

    @Test
    void rejectsUnverifiedHttpBodiesEvenWhenTheyClaimToBeEventStreams() throws Exception {
        String provisional = event("response.output_item.done", "\"item\":" + CALL.strip());
        var bodies = List.of(
                "<html><title>Sign in</title><p>" + TOKEN + "</p></html>",
                "{\"status\":\"completed\",\"output\":[" + CALL + "]}",
                provisional + "data: [DONE]\n\n" + completed(CALL),
                provisional + completed(CALL).stripTrailing(),
                completed(CALL).replace("event: response.completed", "event: response.in_progress"),
                event("response.failed", "\"response\":{\"error\":{\"code\":\"invalid_api_key\",\"message\":\""
                        + TOKEN + "\"}}"));
        var errors = List.of(
                "Received HTML instead of an event stream",
                "Received JSON instead of an event stream",
                "Responses stream ended without a completion event",
                "Responses stream ended before completion",
                "Invalid Responses stream",
                "Responses stream failed");
        var next = new AtomicInteger();
        try (var wire = Wire.open(exchange -> respond(exchange, 200, "text/event-stream",
                bodies.get(next.getAndIncrement()))); var inference = wire.inference()) {
            for (String message : errors) {
                var error = assertThrows(ExecutionException.class,
                        () -> inference.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
                var failure = (PlanInference.Failure) error.getCause();
                assertEquals(message, failure.getMessage());
                assertFalse(failure.detail().contains(TOKEN));
                assertNull(failure.getCause());
            }
        }
    }

    @Test
    void preservesServerRetryDelayOnAStreamFailure() throws Exception {
        try (var wire = Wire.open(exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "80");
            respond(exchange, 200, null, event("error", "\"code\":\"server_error\",\"message\":\"" + TOKEN + "\""));
        }); var inference = wire.inference()) {
            var error = assertThrows(ExecutionException.class,
                    () -> inference.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            var failure = (PlanInference.Failure) error.getCause();
            assertEquals("server_error", failure.code());
            assertEquals(Duration.ofSeconds(80), failure.retryAfter());
            assertFalse(failure.detail().contains(TOKEN));
        }
    }

    @Test
    void nativeCompactionStillRequiresJsonAndSummaryCannotReturnTools() throws Exception {
        var request = new AtomicReference<JsonObject>();
        var accept = new AtomicReference<String>();
        try (var wire = Wire.open(exchange -> {
            request.set(ResponsesJson.parse(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)));
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            if (exchange.getRequestURI().getPath().endsWith("/compact")) {
                respond(exchange, 200, "application/json", """
                        {"output":[{"type":"compaction","encrypted_content":"opaque"}]}
                        """);
            } else {
                respond(exchange, 200, null, completed(CALL));
            }
        }); var inference = wire.inference()) {
            var compacted = inference.condense(new JsonArray(), true).get(5, TimeUnit.SECONDS);
            assertEquals("application/json", accept.get());
            assertFalse(request.get().has("stream"));
            assertFalse(compacted.has("tool_calls"));

            var rejected = assertThrows(ExecutionException.class,
                    () -> inference.condense(new JsonArray(), false).get(5, TimeUnit.SECONDS));
            assertEquals("Invalid Responses stream", rejected.getCause().getMessage());
            assertEquals("text/event-stream", accept.get());
            assertTrue(request.get().get("stream").getAsBoolean());
            assertFalse(request.get().has("tools"));
        }
    }

    @Test
    void rejectsOverlongLineBeforeAnyTerminalEvent() throws Exception {
        try (var wire = Wire.open(exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                exchange.sendResponseHeaders(200, 0);
                var body = exchange.getResponseBody();
                body.write(':');
                var chunk = "x".repeat(8192).getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < 1024; i++) {
                    body.write(chunk);
                }
                write(exchange, "\n\n" + completed(CALL));
            }
        }); var inference = wire.inference()) {
            var error = assertThrows(ExecutionException.class,
                    () -> inference.complete(new JsonArray()).get(5, TimeUnit.SECONDS));
            assertEquals("Event stream is too large", error.getCause().getMessage());
        }
    }

    @Test
    void validProgressReplacesTheFirstEventDeadline() throws Exception {
        var release = new CountDownLatch(1);
        try (var wire = Wire.open(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                write(exchange, event("response.output_text.delta", "\"delta\":\"Inspecting.\""));
                awaitRelease(release);
                write(exchange, completed(COMMENTARY));
            }
        }); var inference = wire.inference(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10))) {
            var reply = inference.complete(new JsonArray());
            try {
                assertThrows(TimeoutException.class, () -> reply.get(2250, TimeUnit.MILLISECONDS));
                assertEquals("Inspecting.", inference.live().text());
            } finally {
                release.countDown();
            }
            assertEquals("Inspecting.", string(reply.get(5, TimeUnit.SECONDS), "content"));
        }
    }

    @Test
    void distinguishesFirstEventIdleAndAbsoluteTimeouts() throws Exception {
        var release = new CountDownLatch(1);
        var mode = new AtomicInteger();
        try (var wire = Wire.open(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                if (mode.get() != 0) {
                    write(exchange, event("response.output_item.done", "\"item\":" + CALL.strip()));
                }
                write(exchange, ": keepalive\n\n" + event("response.output_text.delta", "\"delta\":\"\""));
                awaitRelease(release);
            }
        })) {
            var second = Duration.ofSeconds(1);
            var five = Duration.ofSeconds(5);
            assertTimeout(wire, second, five, five, "Timed out waiting for the first stream event", true);
            mode.set(1);
            assertTimeout(wire, five, second, five, "Stream stopped making progress", true);
            assertTimeout(wire, five, five, second, "Stream reached its absolute time limit", false);
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellingAnOpenResponseDoesNotAcceptItsLaterTerminalEvent() throws Exception {
        var emitted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var wire = Wire.open(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                write(exchange, event("response.output_item.done", "\"item\":" + CALL.strip()));
                emitted.countDown();
                awaitRelease(release);
                write(exchange, completed(CALL));
            }
        }); var inference = wire.inference()) {
            var reply = inference.complete(new JsonArray());
            try {
                assertTrue(emitted.await(5, TimeUnit.SECONDS));
                assertTrue(reply.cancel(true));
                assertTrue(reply.isCancelled());
                assertNull(inference.live());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void inferenceRetryCannotReplayAnAcceptedToolCall() throws Exception {
        var requests = new AtomicInteger();
        var continued = new AtomicReference<JsonObject>();
        var calls = new AtomicInteger();
        var finished = new CompletableFuture<String>();
        try (var wire = Wire.open(exchange -> {
            var input = ResponsesJson.parse(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            switch (requests.getAndIncrement()) {
                case 0 -> respond(exchange, 200, null, completed(CALL));
                case 1 -> respond(exchange, 503, "application/json", "{}");
                case 2 -> {
                    continued.set(input);
                    respond(exchange, 200, "text/plain", completed(COMMENTARY));
                }
                default -> respond(exchange, 400, "application/json", "{}");
            }
        }); var inference = wire.inference()) {
            var loop = new AgentLoop(Runnable::run, inference::complete, (name, args) -> {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(ResponsesJson.parse("""
                        {"content":[{"type":"text","text":"Captured"}]}
                        """));
            }, finished::complete, error -> finished.completeExceptionally(new AssertionError(error)));
            loop.submit(List.of(new Mailbox.Message(1, "Capture", new JsonObject())));

            assertEquals("Inspecting.", finished.get(5, TimeUnit.SECONDS));
            assertEquals(3, requests.get());
            assertEquals(1, calls.get());
            var input = continued.get().getAsJsonArray("input");
            var receipts = input.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(item -> "function_call_output".equals(ResponsesJson.string(item, "type"))).toList();
            assertEquals(1, receipts.size());
            assertEquals("call_synthetic", string(receipts.getFirst(), "call_id"));
        }
    }

    private static void assertTimeout(Wire wire, Duration first, Duration idle, Duration absolute,
            String message, boolean temporary) {
        try (var inference = wire.inference(first, idle, absolute)) {
            var failure = assertThrows(ExecutionException.class,
                    () -> inference.complete(new JsonArray()).get(5, TimeUnit.SECONDS)).getCause();
            assertEquals(message, failure.getMessage());
            assertEquals(temporary, ((ModelConnection.Problem) failure).transportFailure());
        }
    }

    private static void respond(HttpExchange exchange, int status, String mime, String body) throws IOException {
        try (exchange) {
            if (mime != null) {
                exchange.getResponseHeaders().set("Content-Type", mime);
            }
            var data = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, data.length);
            exchange.getResponseBody().write(data);
        }
    }

    private static void write(HttpExchange exchange, String data) throws IOException {
        var body = exchange.getResponseBody();
        body.write(data.getBytes(StandardCharsets.UTF_8));
        body.flush();
    }

    private static void awaitRelease(CountDownLatch release) throws IOException {
        try {
            if (!release.await(8, TimeUnit.SECONDS)) {
                throw new IOException("Streaming fixture did not release its response");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private record Wire(HttpServer server) implements AutoCloseable {
        static Wire open(HttpHandler handler) throws IOException {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            // The loopback peer must not compete with the client's stream reader for Java 21 carrier threads.
            server.setExecutor(command -> Thread.ofPlatform().daemon().start(command));
            server.createContext("/v1/responses", handler);
            server.start();
            return new Wire(server);
        }

        PlanInference inference() {
            return inference(Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(10));
        }

        PlanInference inference(Duration first, Duration idle, Duration absolute) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
            return new PlanInference(() -> CompletableFuture.completedFuture(TOKEN), MODEL, true, "",
                    uri, first, idle, absolute);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static JsonObject read(ResponsesJson json, String events) throws IOException {
        return ResponsesEvents.read(bytes(events), json, null);
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String completed(String... items) {
        var output = String.join(",", items);
        return event("response.completed", "\"response\":{\"status\":\"completed\",\"output\":[" + output + "]}");
    }

    private static String event(String type, String fields) {
        return "event: " + type + "\r\ndata: {\"type\":\"" + type + "\",\r\ndata: "
                + fields.replace("\n", "\r\ndata: ") + "}\r\n\r\n";
    }

    private static JsonObject record(JsonArray array, int index) {
        return array.get(index).getAsJsonObject();
    }

    private static String string(JsonObject object, String key) {
        return object.get(key).getAsString();
    }
}
