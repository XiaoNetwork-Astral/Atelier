package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class CodexTranscriptTest {
    @Test
    void resumesAfterTheLastKnownTurnAndFallsBackToServerHistoryWhenItWasReverted() {
        var history = object("""
                {"turns":[{"id":"before","items":[{"id":"1","type":"agentMessage","text":"old"}]},
                          {"id":"after","items":[{"id":"2","type":"agentMessage","text":"new"}]}]}
                """);
        var prior = new CodexTranscript();
        assertTrue(prior.rememberThrough(history, "before"));
        assertEquals(List.of("new"), prior.history(history).stream().map(CodexTranscript.Entry::text).toList());
        assertTrue(prior.history(history).isEmpty());
        var rewound = new CodexTranscript();
        assertFalse(rewound.rememberThrough(history, "removed"));
        assertEquals(2, rewound.history(history).size());
    }

    @Test
    void acceptsOnlyCompletedVisibleMessageItemsAndDeduplicatesByItemId() {
        CodexTranscript transcript = new CodexTranscript();
        JsonObject notification = object("""
                {"method":"item/completed","params":{"threadId":"thread-a","turnId":"turn-a",
                  "completedAtMs":12,"item":{"id":"u1","type":"userMessage","clientId":"atelier-1",
                    "content":[{"type":"text","text":"Build the bridge"}]}}}
                """);
        JsonObject item = notification.getAsJsonObject("params").getAsJsonObject("item");

        CodexTranscript.Entry accepted = transcript.accept(item).orElseThrow();
        assertEquals(new CodexTranscript.Entry("u1", true, "Build the bridge", "atelier-1"), accepted);
        assertTrue(transcript.accept(item).isEmpty());
        assertTrue(transcript.accept(object("""
                {"id":"plan1","type":"plan","text":"internal plan"}
                """)).isEmpty());
        assertTrue(transcript.accept(object("""
                {"id":"a1","type":"agentMessage","text":"hidden", "moderation":{
                  "moderated":true,"display":{"mode":"show","trustedContacts":"skip","version":1}}}
                """)).isEmpty());
        assertTrue(transcript
                .accept(object(
                        """
                                {"id":"a2","type":"agentMessage","text":"hidden", "moderation":{
                                  "moderated":false,"display":{"mode":"hide","replacement":{"kind":"wellbeingPromptHelpline"},"version":1}}}
                                """))
                .isEmpty());

        CodexTranscript.Entry progress = transcript.accept(object("""
                {"id":"a3","type":"agentMessage","phase":"commentary","text":"Bridge: 30% complete"}
                """)).orElseThrow();
        assertEquals(new CodexTranscript.Entry("a3", false, "Bridge: 30% complete", null), progress);
    }

    @Test
    void historyKeepsOnlyTextSegmentsAndVisibleMessagesInProtocolOrder() {
        CodexTranscript transcript = new CodexTranscript();
        JsonObject thread = object("""
                {"id":"thread-a","turns":[
                  {"id":"turn-1","items":[
                    {"id":"u1","type":"userMessage","clientId":"local-9","content":[
                      {"type":"text","text":"Look at this"},
                      {"type":"image","url":"opaque-image"},
                      {"type":"skill","name":"build","path":"opaque-skill"},
                      {"type":"text","text":" and build a bridge."}]},
                    {"id":"reason1","type":"reasoning","content":["private reasoning"]},
                    {"id":"tool1","type":"commandExecution","command":"secret command"},
                    {"id":"a1","type":"agentMessage","phase":"commentary","text":"Starting survey."},
                    {"id":"a2","type":"agentMessage","phase":"final_answer","text":"Done."}
                  ]},
                  {"id":"turn-2","items":[
                    {"id":"u2","type":"userMessage","content":[{"type":"image","url":"only-image"}]},
                    {"id":"a3","type":"agentMessage","text":"not for display","moderation":{
                      "moderated":false,"display":{"mode":"block","reason":{"kind":"cyber"},"version":1}}}
                  ]}
                ]}
                """);

        List<CodexTranscript.Entry> entries = transcript.history(thread);
        assertEquals(List.of(
                new CodexTranscript.Entry("u1", true, "Look at this\n and build a bridge.", "local-9"),
                new CodexTranscript.Entry("a1", false, "Starting survey.", null),
                new CodexTranscript.Entry("a2", false, "Done.", null)), entries);
        assertFalse(entries.stream().anyMatch(entry -> entry.text().contains("secret")
                || entry.text().contains("private") || entry.id().equals("u2")));
    }

    @Test
    void reconnectHistoryReturnsOnlyMessagesNotAlreadySeenLive() {
        CodexTranscript transcript = new CodexTranscript();
        JsonObject live = object("""
                {"id":"a1","type":"agentMessage","phase":"commentary","text":"Working."}
                """);
        assertTrue(transcript.accept(live).isPresent());

        JsonObject thread = object("""
                {"id":"thread-a","turns":[{"id":"turn-1","items":[
                  {"id":"a1","type":"agentMessage","phase":"commentary","text":"Working."},
                  {"id":"a2","type":"agentMessage","phase":"final_answer","text":"Finished."}
                ]}]}
                """);
        assertEquals(List.of(new CodexTranscript.Entry("a2", false, "Finished.", null)),
                transcript.history(thread));
        assertTrue(transcript.history(thread).isEmpty());
    }

    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
