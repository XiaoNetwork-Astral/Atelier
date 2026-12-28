package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.subscription.ResponsesJson;

final class ContextWindowTest {
    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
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
            var history = new JsonArray();
            history.add(AgentLoop.message("user", "long original exchange ".repeat(100)));
            var plan = new ContextWindow.Plan(history.deepCopy(), 0, 1);
            var reply = AgentLoop.message("assistant", "Progress");
            reply.add("tool_calls", JsonParser.parseString(calls));
            plan.apply(history, reply, false);
            assertTrue(history.toString().contains("Progress"));
            assertFalse(history.toString().contains("tool_calls"));
        }

        var history = new JsonArray();
        history.add(AgentLoop.message("user", "long original exchange ".repeat(100)));
        var plan = new ContextWindow.Plan(history.deepCopy(), 0, 1);
        var reply = AgentLoop.message("assistant", "Progress");
        reply.add("tool_calls", JsonParser.parseString("[{}]"));
        assertThrows(ServiceError.class, () -> plan.apply(history, reply, false));
        assertEquals(plan.earlier(), history);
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
        var plan = ContextWindow.plan(history, 5000);
        assertNotNull(plan);
        assertTrue(plan.earlier().toString().contains("before1"));
        assertTrue(plan.earlier().toString().contains("before2"));
        assertFalse(plan.earlier().toString().contains("after"));
        plan.apply(history, AgentLoop.message("assistant", "remember the door"), false);
        assertSame(correction, history.get(2));
        assertTrue(history.toString().contains("after1"));
        assertTrue(history.toString().contains("after2"));
    }

    @Test
    void signedCompactionKeepsOnlyThinkingProducedAgainstTheNewPrefix() {
        var summary = MessagesApi.compacted(object("""
                {"content":[{"type":"compaction","content":"retained","signature":"signed"}]}
                """));
        var history = new JsonArray();
        history.add(AgentLoop.message("system", "rules"));
        history.add(AgentLoop.message("user", "old".repeat(2000)));
        history.add(AgentLoop.message("user", "new"));
        var retained = object("""
                {"role":"assistant","content":"text","messages_blocks":[
                  {"type":"thinking","signature":"old-signature"},{"type":"text","text":"text"}]}
                """);
        history.add(retained);
        var plan = ContextWindow.plan(history, 2050);
        assertNotNull(plan);
        plan.apply(history, summary, true);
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
                {"content":[{"type":"compaction","content":"unsigned"}]}
                """)));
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
