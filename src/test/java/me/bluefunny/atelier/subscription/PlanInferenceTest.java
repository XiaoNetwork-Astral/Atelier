package me.bluefunny.atelier.subscription;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.protocol.AgentLoop;
import me.bluefunny.atelier.protocol.Mailbox;

final class PlanInferenceTest {
    private static final String MODEL = "synthetic-model";
    private static final String REQUEST_ID = "req_synthetic";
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
        String first = ": keepalive\r\n\r\n" + event("response.output_item.done", "\"item\":" + REASONING.strip())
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
        assertTrue(request.toString().contains("Keep this"));
        assertFalse(request.toString().contains("options.image"));
        assertFalse(
                me.bluefunny.atelier.protocol.ToolCatalog.help("survey", false).toString().contains("options.image"));
        assertThrows(IllegalArgumentException.class,
                () -> me.bluefunny.atelier.protocol.ToolCatalog.help("capture", false));
        assertFalse(request.toString().contains("c3ludGhldGlj"));
        var group = record(request.getAsJsonArray("tools"), 0);
        assertTrue(group.getAsJsonArray("tools").asList().stream()
                .noneMatch(tool -> "capture".equals(string(tool.getAsJsonObject(), "name"))));
        assertThrows(PlanInference.Failure.class, () -> read(json, completed(CALL)));
    }

    @Test
    void onlyOffersReasoningLevelsAdvertisedForTheSelectedPlanModel() {
        var choices = ResponsesJson.catalog("""
                {"models":[{"slug":"a","display_name":"Model A","visibility":"list",
                    "supported_reasoning_levels":[{"effort":"low"},{"effort":"high"},{"effort":"high"}],
                    "default_reasoning_level":"low"},
                    {"slug":"b","visibility":"list","default_reasoning_level":"high"}]}
                """);
        assertEquals("Model A", choices.getFirst().name());
        assertEquals(List.of("low", "high"), choices.getFirst().efforts());
        assertEquals("low", choices.getFirst().defaultEffort());
        assertTrue(choices.getLast().efforts().isEmpty());
        assertTrue(choices.getLast().defaultEffort().isEmpty());
    }

    @Test
    void preservesSafeDiagnosticsAndModelOrdering() {
        var unauthorized = assertThrows(PlanInference.Failure.class, () -> PlanInference.checkStatus(401,
                bytes("{\"detail\":\"" + TOKEN + "\"}"), REQUEST_ID));
        assertEquals(401, unauthorized.statusCode());
        assertTrue(unauthorized.requiresSignIn());
        assertEquals(REQUEST_ID, unauthorized.requestId());
        assertEquals("detail", unauthorized.bodyShape());
        assertFalse(unauthorized.toString().contains(TOKEN));

        var unsupported = assertThrows(PlanInference.Failure.class, () -> PlanInference.checkStatus(400, bytes("""
                {"error":{"code":"subscription_sharing_unsupported_capability","param":"tools[0].execution",
                "message":"local-synthetic-credential-123"}}
                """), REQUEST_ID));
        assertEquals("subscription_sharing_unsupported_capability", unsupported.code());
        assertEquals("tools[0].execution", unsupported.parameter());
        assertFalse(unsupported.toString().contains(TOKEN));
        assertEquals(List.of("b", "a"), ResponsesJson.models("""
                {"models":[{"slug":"b","display_name":"B","visibility":"list"},
                 {"slug":"hidden","visibility":"hidden"},{"slug":"a","display_name":"A","visibility":"list"}]}
                """));
    }

    @Test
    void stripsReflectedCredentialBeforeShorteningTheProviderMessage() {
        var body = "{\"error\":{\"code\":\"bad_field\",\"message\":\"" + "ok ".repeat(112) + TOKEN + "\"}}";
        var failure = assertThrows(PlanInference.Failure.class,
                () -> PlanInference.checkStatus(400, bytes(body), REQUEST_ID, TOKEN));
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

    private static JsonObject read(ResponsesJson json, String events) throws IOException {
        return ResponsesEvents.read(bytes(events), json, REQUEST_ID);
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
