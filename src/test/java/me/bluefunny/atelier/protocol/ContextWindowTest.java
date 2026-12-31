package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.protocol.ModelConnection.Purpose;
import me.bluefunny.atelier.subscription.ResponsesJson;

final class ContextWindowTest {
    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static ChatApi provider(ApiOptions.Format format, boolean vision) {
        var options = new ApiOptions(format, "test", vision, false, "", null, null, null, 180);
        return new ChatApi(URI.create("http://127.0.0.1/" + format.path), "", options);
    }

    private static ContextWindow.Plan plan(JsonArray history, long budget, ApiOptions.Format format, boolean vision) {
        try (var provider = provider(format, vision)) {
            return ContextWindow.plan(history, history, budget, budget, provider, Purpose.SUMMARY);
        }
    }

    private static JsonArray summaryHistory() {
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("user", "old ".repeat(180)));
        history.add(AgentLoop.message("user", "recent ".repeat(130)));
        return history;
    }

    private static void comparison(JsonArray history, String name) {
        var call = AgentLoop.message("assistant", "");
        call.add("tool_calls", new JsonArray());
        history.add(call);
        history.add(AgentLoop.message("tool", name));
        for (int i = 1; i <= 2; i++) {
            var image = AgentLoop.message("user", "");
            var content = new JsonArray();
            var block = new JsonObject();
            block.addProperty("type", "image_url");
            block.addProperty("name", name + i);
            content.add(block);
            image.add("content", content);
            history.add(image);
        }
    }

    @Test
    void summariesAllowAbsentOrEmptyToolCallsButCannotRequestAnAction() {
        for (var calls : new String[]{"null", "[]"}) {
            var history = summaryHistory();
            var plan = plan(history, 500, ApiOptions.Format.CHAT, false);
            assertNotNull(plan);
            var reply = AgentLoop.message("assistant", "Progress");
            reply.add("tool_calls", JsonParser.parseString(calls));
            plan.apply(history, reply, false);
            String summary = history.toString();
            assertTrue(summary.contains("Progress"));
            assertFalse(summary.contains("tool_calls"));
        }

        var history = summaryHistory();
        var original = history.deepCopy();
        var plan = plan(history, 500, ApiOptions.Format.CHAT, false);
        assertNotNull(plan);
        var reply = AgentLoop.message("assistant", "Progress");
        reply.add("tool_calls", JsonParser.parseString("[{}]"));
        assertThrows(ServiceError.class, () -> plan.apply(history, reply, false));
        assertEquals(original, history);
    }

    @Test
    void comparisonImagesStayTogetherAndTheLatestPlayerMessageKeepsItsPosition() {
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("user", "old request"));
        comparison(history, "before");
        var correction = AgentLoop.message("user", "corrected request");
        history.add(correction);
        comparison(history, "after");
        assertNull(plan(history, 5000, ApiOptions.Format.CHAT, false));
        var plan = plan(history, 5000, ApiOptions.Format.CHAT, true);
        assertNotNull(plan);
        String earlier = plan.earlier().toString();
        assertTrue(earlier.contains("before1"));
        assertTrue(earlier.contains("before2"));
        assertFalse(earlier.contains("after"));
        plan.apply(history, AgentLoop.message("assistant", "remember the door"), false);
        assertSame(correction, history.get(2));
        String retained = history.toString();
        assertTrue(retained.contains("after1"));
        assertTrue(retained.contains("after2"));
    }

    @Test
    void compactionCanSummarizeAPageWhoseLiveBodyWouldNotFitTheSummaryBudget() {
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(object("""
                {"role":"assistant","content":"","tool_calls":[{"id":"page","function":{"arguments":"{}"}}],
                 "messages_blocks":[{"type":"tool_use","id":"page","name":"atelier_action","input":{}}]}
                """));
        history.add(object("""
                {"role":"tool","tool_call_id":"page","content":"Verification evidence is unavailable."}
                """));
        var correction = AgentLoop.message("user", "Keep the east entrance");
        history.add(correction);

        var available = history.deepCopy();
        var liveCall = available.get(1).getAsJsonObject();
        liveCall.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                .getAsJsonObject("function").addProperty("arguments", "{\"ticket\":\"private-ticket\"}");
        liveCall.getAsJsonArray("messages_blocks").get(0).getAsJsonObject()
                .getAsJsonObject("input").addProperty("ticket", "private-ticket");
        available.get(2).getAsJsonObject().addProperty("content", "private-coordinates ".repeat(400));
        try (var provider = provider(ApiOptions.Format.MESSAGES, false)) {
            var plan = ContextWindow.plan(history, available, 500, 500, provider, Purpose.SUMMARY);
            assertNotNull(plan);
            var input = plan.request(false);
            assertTrue(ContextWindow.size(input, provider, Purpose.SUMMARY) <= 500);
            assertTrue(input.toString().contains("\"tool_call_id\":\"page\""));
            assertFalse(input.toString().contains("private-"));

            var nativePlan = ContextWindow.plan(history, available, 500, 500, provider, Purpose.COMPACT);
            assertNotNull(nativePlan);
            assertFalse(nativePlan.request(true).toString().contains("private-"));

            plan.apply(history, AgentLoop.message("assistant", "Verification was in progress. ".repeat(10)), false);
        }
        assertSame(correction, history.get(2));
        assertTrue(history.get(1).getAsJsonObject().get("content").getAsString().contains("in progress"));
        assertFalse(history.toString().contains("\"tool_call_id\""));
    }

    @Test
    void nativeCompactionKeepsOnlyThinkingProducedAgainstTheNewPrefix() {
        var summary = MessagesApi.compacted(object("""
                {"type":"message","role":"assistant","stop_reason":"compaction",
                 "content":[{"type":"compaction","content":"retained"}]}
                """));
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("user", "old".repeat(2000)));
        history.add(AgentLoop.message("user", "new request ".repeat(80)));
        var retained = object("""
                {"role":"assistant","content":"text","messages_blocks":[
                  {"type":"thinking","signature":"old-signature"},{"type":"text","text":"text"}]}
                """);
        history.add(retained);
        try (var provider = provider(ApiOptions.Format.MESSAGES, false)) {
            var plan = ContextWindow.plan(history, history, 2040, 2040, provider, Purpose.COMPACT);
            assertNotNull(plan);
            plan.apply(history, summary, true);
        }
        history.add(AgentLoop.message("user", "follow-up"));
        history.add(object("""
                {"role":"assistant","content":"ok","messages_blocks":[
                  {"type":"thinking","signature":"new-signature"},{"type":"text","text":"ok"}]}
                """));
        String replay = MessagesApi.request(history, new JsonArray()).toString();
        assertFalse(replay.contains("old-signature"));
        assertTrue(replay.contains("new-signature"));
        assertTrue(replay.contains("retained"));
        assertThrows(UnsupportedOperationException.class, () -> MessagesApi.compacted(object("""
                {"type":"message","role":"assistant","stop_reason":"end_turn",
                 "content":[{"type":"compaction","content":"retained"}]}
                """)));
        assertThrows(IllegalArgumentException.class, () -> MessagesApi.compacted(object("""
                {"type":"message","role":"assistant","stop_reason":"compaction",
                 "content":[{"type":"compaction","content":""}]}
                """)));
    }

    @Test
    void liveEvidenceInfluencesTheBudgetButNeverGoesIntoTheSummary() {
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("user", "earlier redacted evidence"));
        history.add(AgentLoop.message("user", "current instructions"));
        var live = history.deepCopy();
        live.get(1).getAsJsonObject().addProperty("content", "live evidence ".repeat(300));
        try (var provider = provider(ApiOptions.Format.CHAT, false)) {
            assertNull(ContextWindow.plan(history, history, 500, 500, provider, Purpose.SUMMARY));
            var plan = ContextWindow.plan(history, live, 500, 500, provider, Purpose.SUMMARY);
            assertNotNull(plan);
            assertTrue(plan.request(false).toString().contains("earlier redacted evidence"));
            assertFalse(plan.request(false).toString().contains("live evidence"));
        }
    }

    @Test
    void summaryRecoveryFitsThePromptWithoutLoweringTheTurnBudget() {
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("assistant", "Earlier work ".repeat(90)));
        history.add(AgentLoop.message("assistant", "Short note."));
        history.add(AgentLoop.message("user", "Keep this current instruction. ".repeat(60)));

        try (var provider = provider(ApiOptions.Format.MESSAGES, false)) {
            var rejected = ContextWindow.plan(history, history, 700, 700, provider, Purpose.SUMMARY);
            assertNotNull(rejected);
            assertTrue(rejected.request(false).toString().contains("Earlier work"));

            var smaller = ContextWindow.plan(history, history, 700, 500, provider, Purpose.SUMMARY);
            assertNotNull(smaller);
            var request = smaller.request(false);
            assertTrue(ContextWindow.size(request, provider, Purpose.SUMMARY) <= 500);
            assertTrue(request.toString().contains("Short note."));
            assertFalse(request.toString().contains("Earlier work"));

            var nativePlan = ContextWindow.plan(history, history, 700, 500, provider, Purpose.COMPACT);
            assertNotNull(nativePlan);
            assertTrue(nativePlan.request(true).toString().contains("Earlier work"));
        }
    }

    @Test
    void countsReplayedTextAndCallsOnlyOnce() {
        for (var format : new ApiOptions.Format[]{ApiOptions.Format.RESPONSES, ApiOptions.Format.MESSAGES}) {
            var history = new JsonArray();
            var assistant = AgentLoop.message("assistant", "local view");
            var replay = new JsonArray();
            var block = new JsonObject();
            block.addProperty("text", "completed answer ".repeat(1000));
            if (format == ApiOptions.Format.RESPONSES) {
                block.addProperty("type", "output_text");
                var parts = new JsonArray();
                parts.add(block);
                var message = object("{\"type\":\"message\",\"role\":\"assistant\"}");
                message.add("content", parts);
                replay.add(message);
                assistant.add("responses_output", replay);
            } else {
                block.addProperty("type", "text");
                replay.add(block);
                assistant.add("messages_blocks", replay);
            }
            history.add(assistant);
            try (var provider = provider(format, false)) {
                var purpose = ModelConnection.Purpose.TURN;
                long retained = ContextWindow.size(history, provider, purpose);
                assistant.add("content", block.get("text"));
                assistant.add("tool_calls", JsonParser.parseString("[{\"type\":\"function\"}]"));
                assertEquals(retained, ContextWindow.size(history, provider, purpose));
            }
        }
    }

    @Test
    void capacityAndUnavailableCompactionAreNotConnectionFailures() {
        var capacity = new ServiceError("HTTP 413  provider diagnostic", "");
        assertTrue(ContextWindow.overflow(capacity));
        assertFalse(ContextWindow.unsupported(capacity));
        assertFalse(ContextWindow.overflow(new ServiceError("Response length limit", "max_output_tokens")));
        assertTrue(ContextWindow.unsupported(new ServiceError("HTTP 405  Method not allowed", "")));
        assertTrue(ContextWindow.unsupported(new ServiceError("HTTP 415  Unsupported Media Type", "")));
        assertTrue(ContextWindow.unsupported(new ServiceError("HTTP 422", "Unsupported compaction parameter")));
        assertTrue(ContextWindow.unsupported(new ServiceError("HTTP 400", "Unknown compaction field")));
        assertFalse(ContextWindow.unsupported(new ServiceError("HTTP 404  model_not_found", "")));
        assertFalse(ContextWindow.unsupported(new ServiceError("HTTP 400", "invalid_api_key")));
        assertFalse(ContextWindow.unsupported(new ServiceError("HTTP 422", "input is too long")));
        assertFalse(ContextWindow.unsupported(new ServiceError("HTTP 503", "server_error")));
    }

    @Test
    void responsesReplaysTheOpaqueWindowWithoutExecutingOrModifyingItsItems() {
        var body = object("""
                {"output":[{"type":"message","role":"user","content":"earlier"},
                 {"type":"compaction","encrypted_content":"opaque"}]}
                """);
        var summary = ResponsesJson.compacted(body);
        assertFalse(summary.has("tool_calls"));
        var history = new JsonArray();
        history.add(summary);
        var api = new ResponsesJson(false, false, new JsonArray());
        var input = api.request("model", history).getAsJsonArray("input");
        assertEquals(body.get("output"), input);
        assertFalse(api.compact("model", history).has("tools"));
        body.addProperty("status", "incomplete");
        assertThrows(UnsupportedOperationException.class, () -> ResponsesJson.compacted(body));
        assertThrows(UnsupportedOperationException.class, () -> ResponsesJson.compacted(object("""
                {"output":[{"type":"compaction"}]}
                """)));
        assertThrows(UnsupportedOperationException.class, () -> ResponsesJson.compacted(object("""
                {"output":[{"type":"function_call","name":"atelier_build"}]}
                """)));
    }
}
