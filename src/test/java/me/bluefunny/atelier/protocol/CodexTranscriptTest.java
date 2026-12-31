package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class CodexTranscriptTest {
    @Test
    void resumesAfterTheLastKnownTurnAndFallsBackToServerHistoryWhenItWasReverted() {
        var history = object(
                """
                        {"turns":[
                          {"id":"first","items":[{"id":"u1","type":"userMessage","content":[{"type":"text","text":"old question"}]}]},
                          {"id":"before","items":[{"id":"a1","type":"agentMessage","text":"old answer"}]},
                          {"id":"after","model":"model-a","items":[
                            {"id":"u1","type":"userMessage","content":[{"type":"text","text":"replayed question"}]},
                            {"id":"u2","type":"userMessage","clientUserMessageId":"local-2","content":[
                              {"type":"text","text":"new question"},{"type":"text","text":"more details"}]},
                            {"id":"a1","type":"agentMessage","text":"replayed answer"},
                            {"id":"a2","type":"agentMessage","text":"new answer"}
                          ]}
                        ]}
                        """);
        var prior = new CodexTranscript();
        assertTrue(prior.rememberThrough(history, "before"));
        var question = new CodexTranscript.Entry("u2", true, "new question\nmore details", "local-2");
        var answer = new CodexTranscript.Entry("a2", false, "new answer", null, "model-a");
        assertEquals(List.of(question, answer), prior.history(history));
        assertTrue(prior.history(history).isEmpty());
        var rewound = new CodexTranscript();
        assertFalse(rewound.rememberThrough(history, "removed"));
        assertEquals(List.of(
                new CodexTranscript.Entry("u1", true, "old question", null),
                new CodexTranscript.Entry("a1", false, "old answer", null),
                question, answer), rewound.history(history));
    }

    @Test
    void terminalCheckpointStillReportsUserIdentityWithoutDisplayingItsHistoryAgain() {
        var transcript = new CodexTranscript();
        var history = object("""
                {"turns":[
                  {"id":"before","status":"interrupted","items":[
                    {"id":"confirmed","type":"userMessage","clientUserMessageId":"local",
                     "content":[{"type":"text","text":"Check here"}]}]},
                  {"id":"after","status":"inProgress","items":[
                    {"id":"other","type":"userMessage","clientId":"external",
                     "content":[{"type":"text","text":"Check here"}]}]}
                ]}
                """);
        var confirmations = new ArrayList<String>();
        assertTrue(transcript.rememberThrough(history, "before", (item, client) -> {
            if ("local".equals(client)) {
                confirmations.add(item);
            }
        }));
        assertEquals(List.of("confirmed"), confirmations);
        assertEquals(List.of(new CodexTranscript.Entry("other", true, "Check here", "external")),
                transcript.history(history));
    }

    @Test
    void acceptsOnlyVisibleMessageItemsAndDeduplicatesByItemId() {
        CodexTranscript transcript = new CodexTranscript();
        JsonObject item = object("""
                {"id":"u1","type":"userMessage","clientId":"atelier-1",
                  "content":[{"type":"text","text":"Build the bridge"}]}
                """);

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

    @Test
    void rereadConfirmsOnlyAnActualReplyAfterTheLastInputAndOnlyOnce() {
        var transcript = new CodexTranscript();
        var answer = object("""
                {"id":"reply","type":"agentMessage","text":"Finished."}
                """);
        assertTrue(transcript.accept(answer).isPresent());
        assertTrue(transcript.accept(object("""
                {"id":"missing","type":"agentMessage","text":""}
                """)).isEmpty());

        var history = object("""
                {"turns":[
                  {"id":"bad","status":"failed","items":[{"id":"progress","type":"agentMessage","text":"Started."}]},
                  {"id":"still-waiting","status":"completed","items":[
                    {"id":"earlier","type":"agentMessage","text":"Initial reply."},
                    {"id":"input","type":"userMessage","content":[{"type":"text","text":"One more detail."}]},
                    {"id":"hidden","type":"agentMessage","text":"Private.","moderation":{"moderated":true}}]},
                  {"id":"reattached","status":"completed","items":[
                    {"id":"reply","type":"agentMessage","text":"Finished."}]},
                  {"id":"recovered","status":"completed","items":[
                    {"id":"missing","type":"agentMessage","text":"Recovered reply."}]},
                  {"id":"active","status":"inProgress","items":[
                    {"id":"live","type":"agentMessage","text":"Still working."}]}
                ]}
                """);
        List<String> seen = new ArrayList<>();
        List<String> answered = new ArrayList<>();
        var active = transcript.history(history, entry -> seen.add(entry.id()),
                (turn, item) -> answered.add(turn + "/" + item), () -> {
                });
        transcript.history(history, entry -> seen.add(entry.id()), (turn, item) -> answered.add(turn + "/" + item),
                () -> {
                });
        assertEquals(new CodexTranscript.Reply("active", "live"), active);
        assertEquals(List.of("progress", "earlier", "input", "missing", "live"), seen);
        assertEquals(List.of("reattached/reply", "recovered/missing"), answered);
        assertTrue(transcript.accept(object("""
                {"id":"hidden","type":"agentMessage","text":"Private."}
                """)).isEmpty());
    }

    @Test
    void activeTurnIsNotAColdCheckpointAndReplayedReceiptsDoNotRestoreCurrentSelection() {
        var transcript = new CodexTranscript();
        var history = object("""
                {"turns":[null,{"id":"running","status":"inProgress","items":[
                  {"id":"sent","type":"userMessage","clientId":"local",
                   "content":[{"type":"text","text":"Inspect this site."}]}
                ]}]}
                """);
        transcript.submit("local", new Mailbox.Message(1, "Inspect this site.", object("{\"site\":\"original\"}")));
        transcript.acceptSubmission("local");
        transcript.clearSelection();
        assertFalse(transcript.rememberThrough(history, "running"));
        for (var entry : transcript.history(history)) {
            transcript.associate(entry, false);
        }
        var current = new JsonObject();
        transcript.addSelections(current, null);
        assertFalse(current.has("submitted"));
        assertEquals("sent", current.getAsJsonArray("submittedMessages").get(0).getAsJsonObject()
                .get("itemId").getAsString());
        var hidden = new JsonObject();
        transcript.addSelections(hidden, "sent", selection -> false);
        assertFalse(hidden.has("submitted"));
    }

    @Test
    void submissionReferencesKeepRecentMessagesAndCutAtCodePointBoundaries() {
        var transcript = new CodexTranscript();
        var excerpt = "\uD83E\uDDF1".repeat(160);
        var paragraph = excerpt + "extra";
        var mailbox = new Mailbox();
        for (int i = 0; i < 65; i++) {
            String id = "entry-" + i;
            transcript.submit(id, mailbox.submit(paragraph, new JsonObject()));
            transcript.acceptSubmission(id);
        }
        var context = new JsonObject();
        transcript.addSelections(context, null);
        var references = context.getAsJsonArray("submittedMessages");
        assertEquals("entry-1", references.get(0).getAsJsonObject().get("clientUserMessageId").getAsString());
        assertEquals("entry-64", references.get(63).getAsJsonObject().get("clientUserMessageId").getAsString());
        assertEquals(excerpt + "…", references.get(0).getAsJsonObject().get("message").getAsString());
    }

    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
