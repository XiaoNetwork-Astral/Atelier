package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

final class CodexChatTest {
    @Test
    void modelEffortAndTierShareOneRefresh() {
        var models = new CodexModels();
        var directory = new CompletableFuture<JsonObject>();
        var calls = new ArrayList<String>();
        BiFunction<String, JsonObject, CompletableFuture<JsonObject>> rpc = (name, args) -> {
            calls.add(name);
            return directory;
        };
        var one = models.refresh(rpc, Runnable::run);
        var two = models.refresh(rpc, Runnable::run);
        var three = models.refresh(rpc, Runnable::run);
        assertEquals(List.of("model/list"), calls);
        assertTrue(models.loading() && !one.isDone() && !two.isDone() && !three.isDone());
        directory.complete(object("{\"data\":[]}"));
        assertTrue(!models.loading() && one.isDone() && two.isDone() && three.isDone());
        models.refresh((name, args) -> {
            throw new IllegalStateException();
        }, Runnable::run).join();
        assertFalse(models.loading());
    }

    private static final String THREAD = "thread-selected";

    @Test
    void showsCompactionForTheSelectedTurnOnlyAndNeverRunsATool() {
        var h = new Harness();
        var events = new ArrayList<String>();
        h.chat.onCompacted(() -> events.add("compacted"));
        h.chat.event(turnEvent("turn/started", turn("turn-1")));
        var item = object("{\"type\":\"contextCompaction\",\"id\":\"c1\"}");
        var start = itemEvent("item/started", THREAD, item, "turn-1");
        h.chat.event(start);
        assertTrue(h.chat.compacting());
        h.chat.event(itemEvent("other", item));
        h.chat.event(itemEvent(THREAD, item, "old"));
        assertTrue(h.chat.compacting());
        assertTrue(events.isEmpty());
        h.chat.event(itemEvent(THREAD, item));
        h.chat.event(itemEvent(THREAD, item));
        h.chat.event(start);
        assertFalse(h.chat.compacting());
        item.addProperty("id", "c2");
        h.chat.event(itemEvent(THREAD, item));
        assertEquals(List.of("compacted", "compacted"), events);
        assertTrue(h.chat.busy());
        assertTrue(h.requests.isEmpty() && h.displayed.isEmpty());
        h.chat.history(object("""
                {"turns":[{"id":"turn-1","status":"completed","items":[
                {"id":"c1","type":"contextCompaction"},{"id":"c2","type":"contextCompaction"}]}]}
                """));
        assertEquals(2, events.size());
    }

    @Test
    void compactionFailureAndInterruptClearTheActivityWithoutSuccess() {
        var h = new Harness();
        var events = new ArrayList<String>();
        h.chat.onCompacted(() -> events.add("compacted"));
        h.chat.event(turnEvent("turn/started", turn("turn-1")));
        var item = object("{\"type\":\"contextCompaction\",\"id\":\"c1\"}");
        var start = itemEvent("item/started", THREAD, item, "turn-1");
        h.chat.event(start);
        var failure = item.deepCopy();
        failure.addProperty("status", "failed");
        h.chat.event(itemEvent(THREAD, failure));
        assertFalse(h.chat.compacting());
        h.chat.event(start);
        h.chat.interrupt();
        h.chat.event(itemEvent(THREAD, item));
        assertFalse(h.chat.compacting());
        assertTrue(events.isEmpty());
    }

    @Test
    void compactionHistoryRespectsTheStoredWatermarkAndReattachment() {
        var h = new Harness();
        var events = new ArrayList<String>();
        h.chat.onCompacted(() -> events.add("compacted"));
        var history = object("""
                {"turns":[{"id":"1","status":"completed","items":[{"type":"contextCompaction","id":"c1"}]},
                          {"id":"2","status":"completed","items":[{"type":"contextCompaction","id":"c2"}]},
                          {"id":"3","status":"failed","items":[{"type":"contextCompaction","id":"c3"}]}]}
                """);
        assertTrue(h.transcript.rememberThrough(history, "1"));
        h.chat.history(history);
        h.chat.history(history);
        assertEquals(List.of("compacted"), events);
    }

    @Test
    void distinguishesUpstreamFailuresFromAuthenticationWithoutEchoingErrorDetails() {
        for (int status : List.of(401, 429, 503)) {
            var h = new Harness();
            h.chat.event(turnEvent("turn/started", turn("a")));
            var failed = object("""
                    {"id":"a","status":"failed","error":{"message":"private error",
                    "codexErrorInfo":{"responseStreamConnectionFailed":{"httpStatusCode":%d}}}}
                    """.formatted(status));
            h.chat.event(turnEvent("turn/completed", failed));
            assertEquals("failed", h.chat.pollCompletion(true));
            assertEquals("atelier.codex.turn." + (status == 401 ? "auth" : status == 429 ? "limit" : "upstream"),
                    h.chat.failureKey());
            assertTrue(h.displayed.isEmpty());
        }
    }

    @Test
    void forwardsEveryAdvertisedEffortWithoutRewritingIt() {
        var models = new CodexModels();
        var catalog = object("""
                {"data":[{"model":"gpt-6.3-astra","defaultReasoningEffort":"medium",
                "supportedReasoningEfforts":["low","medium","high","xhigh","max","ultra","persistent"]}]}
                """);
        models.refresh((method, params) -> CompletableFuture.completedFuture(catalog), Runnable::run).join();
        for (var effort : List.of("low", "medium", "high", "xhigh", "max", "ultra", "persistent")) {
            models.select(models.catalog().getFirst(), effort);
            var params = new JsonObject();
            models.apply(params);
            assertEquals(effort, params.get("effort").getAsString());
            assertEquals("gpt-6.3-astra", params.get("model").getAsString());
        }
    }

    @Test
    void sendsAnIdleMailboxMessageWithTurnStart() {
        Harness harness = new Harness();
        Mailbox.Message message = harness.mailbox.submit("Build the bridge", null);

        harness.chat.deliver();

        Request request = harness.onlyRequest("turn/start");
        assertEquals(THREAD, request.params().get("threadId").getAsString());
        assertEquals("Build the bridge", inputText(request.params()));
        assertFalse(request.params().has("model") || request.params().has("effort"));
        String clientId = request.params().get("clientUserMessageId").getAsString();
        assertFalse(clientId.isBlank());
        request.reply().complete(turn("turn-1"));

        assertEquals(List.of(new Receipt(message.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
        assertTrue(harness.chat.busy());
    }

    @Test
    void attachesServerDefaultsAndOnlyOverridesNewTurnsWithAdvertisedChoices() {
        Harness harness = new Harness();
        harness.chat.history(object("""
                {"id":"thread-selected","model":"initial","reasoningEffort":"medium","turns":[]}
                """));
        var models = harness.chat.models();
        assertEquals("initial  medium", models.label("default"));
        models.refresh((method, params) -> {
            assertEquals("model/list", method);
            String cursor = params.has("cursor") ? params.get("cursor").getAsString() : "";
            return CompletableFuture.completedFuture(object(switch (cursor) {
                case "" -> """
                        {"data":[{"model":"initial"},{"model":"hidden","hidden":true}],"nextCursor":"filtered"}
                        """;
                case "filtered" -> """
                        {"data":[{"model":"initial"},{"model":"another","hidden":true}],"nextCursor":"more"}
                        """;
                case "more" -> """
                        {"data":[{"model":"next","displayName":"Next","defaultReasoningEffort":"low",
                          "serviceTiers":[{"id":"priority","name":"Fast"}],
                          "supportedReasoningEfforts":[{"reasoningEffort":"low"},{"reasoningEffort":"high"}]}]}
                        """;
                default -> throw new AssertionError("Unexpected model cursor");
            }));
        }, Runnable::run).join();
        assertFalse(models.loading());
        assertEquals(List.of("initial", "next"), models.catalog().stream().map(ModelChoice::id).toList());
        models.refresh((method, params) -> CompletableFuture.completedFuture(object("""
                {"data":[{"model":"incomplete"}],"nextCursor":"loop"}
                """)), Runnable::run).join();
        assertEquals(List.of("initial", "next"), models.catalog().stream().map(ModelChoice::id).toList());
        var next = models.catalog().getLast();
        assertThrows(IllegalArgumentException.class, () -> models.select(next, "unknown"));
        models.select(next, "high");
        assertEquals("next", next.display());
        assertThrows(IllegalArgumentException.class, () -> models.tier("unsupported"));
        assertEquals("fast", models.current().tiers().getLast().display());
        models.tier("default");

        for (int attempt = 0; attempt < 2; attempt++) {
            var standard = new JsonObject();
            models.apply(standard);
            assertEquals("default", standard.get("serviceTierForTurn").getAsString());
            assertFalse(standard.has("serviceTier"));
        }

        models.tier("");
        var inherited = new JsonObject();
        models.apply(inherited);
        assertTrue(inherited.get("serviceTier").isJsonNull());
        assertFalse(inherited.has("serviceTierForTurn"));
        models.tier("priority");
        harness.mailbox.submit("Start", null);
        harness.chat.deliver();
        Request start = harness.onlyRequest("turn/start");
        assertEquals("priority", start.params().get("serviceTier").getAsString());
        assertEquals("next", start.params().get("model").getAsString());
        assertEquals("high", start.params().get("effort").getAsString());
        start.reply().complete(turn("turn-1"));
        harness.mailbox.submit("Adjust", null);
        harness.chat.deliver();
        models.select(models.catalog().getFirst(), "");
        assertEquals("next", harness.chat.speaker(), "Changing the next turn must not rename the active author");

        var steer = harness.requestAt(1, "turn/steer").params();
        assertFalse(steer.has("model") || steer.has("effort") || steer.has("serviceTier"));
    }

    @Test
    void firstMessageWaitsForSavedDefaultsAndSurvivesCatalogFailure() {
        for (boolean failed : List.of(false, true)) {
            var harness = new Harness();
            harness.chat.models().prefer("next", "high");
            harness.chat.refreshModels();
            harness.mailbox.submit("Early", null);
            harness.chat.deliver();
            var catalog = harness.onlyRequest("model/list");
            if (failed) {
                catalog.reply().completeExceptionally(new IllegalStateException("offline"));
            } else {
                catalog.reply().complete(object("""
                        {"data":[{"model":"next","displayName":"Next","defaultReasoningEffort":"high",
                        "supportedReasoningEfforts":[{"reasoningEffort":"high"}]}]}
                        """));
            }
            var start = harness.requestAt(1, "turn/start").params();
            assertEquals(!failed, start.has("model"));
            if (!failed) {
                assertEquals("next", start.get("model").getAsString());
                assertEquals("high", start.get("effort").getAsString());
            }
        }
    }

    @Test
    void tracksChangesFromAnotherClientInTheSameThread() {
        var harness = new Harness();
        var params = new JsonObject();
        params.add("threadSettings", object("""
                {"model":"remote","effort":"high"}
                """));
        var event = event("thread/settings/updated", THREAD, params);
        harness.chat.event(event);
        assertEquals("remote  high", harness.chat.models().label("default"));
        params.addProperty("threadId", "another");
        params.getAsJsonObject("threadSettings").addProperty("model", "other");
        harness.chat.event(event);
        assertEquals("remote", harness.chat.models().model());
    }

    @Test
    void historyUsesReportedModelsBeforeFallingBackToThreadSettings() {
        Harness harness = new Harness();
        harness.chat.history(object("""
                {"model":"default","turns":[
                 {"model":"first","items":[{"id":"a","type":"agentMessage","text":"First"}]},
                 {"id":"second","status":"inProgress","model":"second","items":[
                 {"id":"b","type":"agentMessage","text":"Second","model":"override"}]}]}
                """));
        assertEquals("first", harness.displayed.getFirst().model());
        assertEquals("override", harness.displayed.getLast().model());
        assertEquals("second", harness.chat.speaker());
    }

    @Test
    void seeksTheArchivedBoundaryBeyondFourPagesWithoutLoadingOlderTurns() {
        var turns = CodexThreads.history((method, params) -> {
            assertEquals("thread/turns/list", method);
            assertEquals(THREAD, params.get("threadId").getAsString());
            int page = params.has("cursor") ? params.get("cursor").getAsInt() : 0;
            if (page > 5) {
                throw new AssertionError("The recovery boundary already ended the scan");
            }
            var turn = object("""
                    {"id":"turn-%d","status":"completed","items":[]}
                    """.formatted(page));
            var entries = new JsonArray();
            entries.add(turn);
            if (page == 5) {
                entries.add(object("""
                        {"id":"old","status":"completed","items":[]}
                        """));
            }
            var result = new JsonObject();
            result.add("data", entries);
            result.addProperty("nextCursor", Integer.toString(page + 1));
            return CompletableFuture.completedFuture(result);
        }, THREAD, "turn-5", false).join();
        assertEquals(List.of("turn-5", "turn-4", "turn-3", "turn-2", "turn-1", "turn-0"),
                turns.asList().stream().map(turn -> turn.getAsJsonObject().get("id").getAsString()).toList());
    }

    @Test
    void loadsAnOversizedTurnThroughItemPagesWithoutLosingItsAnswer() {
        var h = new Harness();
        var turns = CodexThreads.history((method, params) -> {
            if ("thread/turns/list".equals(method)) {
                if ("summary".equals(params.get("itemsView").getAsString())) {
                    return CompletableFuture.failedFuture(new CodexSocket.OversizedResponse());
                }
                assertEquals(1, params.get("limit").getAsInt());
                return CompletableFuture.completedFuture(object("""
                        {"data":[{"id":"long","status":"completed","items":[]}]}
                        """));
            }
            assertEquals("thread/items/list", method);
            assertEquals("long", params.get("turnId").getAsString());
            if (params.get("limit").getAsInt() > 1) {
                return CompletableFuture.failedFuture(new CodexSocket.OversizedResponse());
            }
            return CompletableFuture.completedFuture(object(params.has("cursor") ? """
                    {"data":[{"turnId":"long","item":{"type":"agentMessage","id":"reply","text":"Roof complete"}}]}
                    """ : """
                    {"data":[{"turnId":"long","item":{"type":"commandExecution","id":"tool"}}],"nextCursor":"reply"}
                    """));
        }, THREAD, "", false).join();
        var history = new JsonObject();
        history.add("turns", turns);
        h.chat.history(history);

        assertEquals("long", h.chat.checkpoint());
        assertEquals(List.of("Roof complete"), h.displayed.stream().map(CodexTranscript.Entry::text).toList());
    }

    @Test
    void refusesToMergeWhenTheArchivedBoundaryCannotBeVerified() {
        for (String tail : List.of("null", "\"same\"")) {
            var history = CodexThreads.history((method, params) -> CompletableFuture.completedFuture(object("""
                    {"data":[{"id":"different","items":[]}],"nextCursor":%s}
                    """.formatted(tail))), THREAD, "checkpoint", false);
            assertThrows(CompletionException.class, history::join);
        }
    }

    @Test
    void bufferedStartForACompletedTurnDoesNotDisplaceTheRecoveredActiveTurn() {
        var h = new Harness();
        var answered = new ArrayList<String>();
        h.chat.answered((turn, item) -> answered.add(turn + "/" + item));
        h.chat.history(object("""
                {"turns":[{"id":"completed","status":"completed","items":[]},
                          {"id":"working","status":"inProgress","items":[
                           {"id":"reply","type":"agentMessage","text":"The latest answer"}]}]}
                """));
        h.chat.event(turnEvent("turn/started", turn("completed")));
        assertEquals("completed", h.chat.checkpoint());
        assertEquals("", h.chat.throughTurn());
        assertTrue(answered.isEmpty());

        var latest = turn("working");
        latest.addProperty("status", "completed");
        h.chat.event(turnEvent("turn/completed", latest));
        assertEquals("completed", h.chat.pollCompletion(false));
        assertEquals("working", h.chat.checkpoint());
        assertEquals(List.of("working/reply"), answered);
    }

    @Test
    void onlyRevertsCompleteCodexTurnsAndWaitsForServerAcceptance() {
        var h = new Harness();
        h.chat.history(object("""
                {"turns":[{"id":"prior","status":"completed","items":[]}]}
                """));
        var message = h.mailbox.submit("Test", null);
        h.chat.deliver();
        h.onlyRequest("turn/start").reply().complete(object("{\"turn\":{\"id\":\"first\"}}"));
        assertFalse(h.chat.canRewind(message.id()));
        var steer = h.mailbox.submit("Change", null);
        h.chat.deliver();
        h.requestAt(1, "turn/steer").reply().complete(new JsonObject());
        h.chat.event(turnEvent("turn/completed", turn("first")));
        assertTrue(h.chat.canRewind(message.id()));
        assertFalse(h.chat.canRewind(steer.id()));

        var result = h.chat.rewind(message.id());
        var revert = h.requestAt(2, "thread/revert");
        assertEquals("first", revert.params().get("beforeTurnId").getAsString());
        assertFalse(result.isDone());
        revert.reply().complete(new JsonObject());
        result.join();
        assertFalse(h.chat.canRewind(message.id()));
        h.chat.event(turnEvent("turn/started", turn("first")));
        h.chat.event(itemEvent(THREAD, object("""
                {"id":"late-withdrawn","type":"agentMessage","text":"Already withdrawn"}
                """), "first"));
        assertFalse(h.chat.busy());
        assertTrue(h.displayed.isEmpty());
        assertEquals("prior", h.chat.checkpoint());
    }

    @Test
    void withdrawingSkipsTheClaimedMessageAndDeliversOnlyTheRemainingSteer() {
        var harness = new Harness();
        var first = harness.mailbox.submit("same", null);
        harness.chat.deliver();
        var start = harness.onlyRequest("turn/start");
        assertFalse(harness.mailbox.withdraw(first.id()));
        assertNull(harness.mailbox.appendQueued(first.id(), "late", null, null));

        var second = harness.mailbox.submit("same", null);
        var third = harness.mailbox.submit("next", null);
        assertTrue(harness.mailbox.withdraw(second.id()));
        assertEquals("next\nnew", harness.mailbox.appendQueued(third.id(), "new", null, null));
        harness.chat.deliver();
        assertEquals("same", inputText(harness.onlyRequest("turn/start").params()));
        assertTrue(harness.receipts.isEmpty());

        start.reply().complete(object("{\"turn\":{\"id\":\"turn-1\"}}"));
        var steer = harness.requestAt(1, "turn/steer");
        assertEquals("turn-1", steer.params().get("expectedTurnId").getAsString());
        assertEquals("next\nnew", inputText(steer.params()));
        assertFalse(harness.mailbox.withdraw(third.id()));
        steer.reply().complete(new JsonObject());
        assertEquals(2, harness.requests.size());
        assertEquals(List.of(new Receipt(first.id(), CodexChat.Delivery.ACCEPTED),
                new Receipt(third.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
    }

    @Test
    void immediateInputSteersOnceWithoutAnsweringOrRetiringThePendingTool() {
        var h = new Harness();
        h.chat.event(turnEvent("turn/started", turn("turn-1")));
        long barrier = h.mailbox.beginTool();
        var held = h.mailbox.submit("north", null, "codex");
        assertEquals("north\nkeep the roof", h.mailbox.appendQueued(held.id(), "keep the roof", null, "codex"));
        h.chat.deliver();
        assertTrue(h.requests.isEmpty());
        assertTrue(h.chat.canDeliver());
        h.mailbox.expedite("codex", java.util.Set.of(held.id()));
        h.chat.deliver();
        var steer = h.onlyRequest("turn/steer");
        assertEquals("north\nkeep the roof", inputText(steer.params()));
        assertEquals("turn-1", steer.params().get("expectedTurnId").getAsString());
        assertFalse(h.chat.canDeliver());
        h.chat.deliver();
        steer.reply().complete(new JsonObject());
        assertTrue(h.chat.canDeliver());
        assertTrue(h.mailbox.executing());
        h.mailbox.finishTool(barrier);
        h.chat.deliver();
        assertEquals(1, h.requests.size());
        assertEquals(List.of(new Receipt(held.id(), CodexChat.Delivery.ACCEPTED)), h.receipts);
    }

    @Test
    void steersTheCurrentThinkingTurn() {
        Harness harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.mailbox.submit("Add a covered walkway", null);

        harness.chat.deliver();

        Request request = harness.onlyRequest("turn/steer");
        assertEquals("turn-1", request.params().get("expectedTurnId").getAsString());
        assertEquals("Add a covered walkway", inputText(request.params()));
        request.reply().complete(new JsonObject());
        assertEquals(CodexChat.Delivery.ACCEPTED, harness.receipts.getFirst().delivery());
    }

    @Test
    void steeringDoesNotEndTheActiveTurnOrStartANewOne() {
        var harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("active")));
        for (int i = 0; i < 2; i++) {
            harness.mailbox.submit("Keep working " + i, null);
            harness.chat.deliver();
            var request = harness.requestAt(i, "turn/steer");
            assertEquals("active", request.params().get("expectedTurnId").getAsString());
            request.reply().complete(new JsonObject());
            harness.chat.event(turnEvent("turn/completed", turn("older")));
            assertTrue(harness.chat.busy());
        }

        harness.chat.event(turnEvent("turn/completed", turn("active")));
        assertFalse(harness.chat.busy());
        assertEquals(2, harness.requests.size());
    }

    @Test
    void completesOnceEvenIfTheLastSteerAcknowledgementArrivesLate() {
        var h = new Harness();
        h.chat.event(turnEvent("turn/started", turn("current")));
        h.mailbox.submit("Keep the arch", null);
        h.chat.deliver();
        var ended = turn("current");
        ended.addProperty("status", "completed");
        h.chat.event(turnEvent("turn/completed", ended));
        Assertions.assertNull(h.chat.pollCompletion(false));
        h.onlyRequest("turn/steer").reply().complete(new JsonObject());
        Assertions.assertNull(h.chat.pollCompletion(true));
        assertEquals("completed", h.chat.pollCompletion(false));
        Assertions.assertNull(h.chat.pollCompletion(false));
    }

    @Test
    void displaysOnlySelectedThreadUserAndAssistantMessages() {
        Harness harness = new Harness();
        harness.chat.event(itemEvent("thread-other", userItem("other-u", "not here", "client-x")));
        harness.chat.event(itemEvent(THREAD, object("""
                {"id":"reason-1","type":"reasoning","content":["private"]}
                """)));
        harness.chat.event(itemEvent(THREAD, userItem("user-1", "Hello", "external-client")));
        harness.chat.event(itemEvent(THREAD, object("""
                {"id":"assistant-1","type":"agentMessage","phase":"commentary","text":"Surveying."}
                """)));
        harness.chat.event(itemEvent(THREAD, object("""
                {"id":"tool-1","type":"commandExecution","command":"hidden command"}
                """)));

        assertEquals(List.of(
                new CodexTranscript.Entry("user-1", true, "Hello", "external-client"),
                new CodexTranscript.Entry("assistant-1", false, "Surveying.", null)), harness.displayed);
    }

    @Test
    void preservesOutgoingTextAndSuppressesItsClientIdEchoExactlyOnce() {
        Harness harness = new Harness();
        String original = "Keep this wording exactly.\nSecond line.";
        Mailbox.Message localMessage = harness.mailbox.submit(original, null);
        harness.chat.deliver();
        Request request = harness.onlyRequest("turn/start");
        String clientId = request.params().get("clientUserMessageId").getAsString();

        assertEquals(original, inputText(request.params()));
        JsonObject echo = userItem("user-local", original, clientId);
        harness.chat.event(itemEvent(THREAD, echo));
        assertEquals(List.of(new Receipt(localMessage.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts,
                "The local input must precede any response, even before the start acknowledgement");
        harness.chat.event(itemEvent(THREAD, echo));
        request.reply().complete(turn("turn-1"));

        assertTrue(harness.displayed.isEmpty(), "The app-server echo must not duplicate the local UI message");
        assertEquals(List.of(new Receipt(localMessage.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
        assertEquals(1, harness.requests.size(), "An echo must not cause a second request");
    }

    @Test
    void twoSubmissionsKeepTheirOwnSnapshotsAndAnExternalMessageHasNoDefault() {
        var harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.mailbox.submit("Build at the north point", object("{\"x\":10}"));
        harness.chat.deliver();
        harness.mailbox.submit("Build at the south point", object("{\"x\":20}"));

        var first = harness.requestAt(0, "turn/steer");
        String firstClient = first.params().get("clientUserMessageId").getAsString();
        harness.chat.event(itemEvent(THREAD, userItem("user-north", "Build at the north point", firstClient)));
        first.reply().complete(new JsonObject());
        var second = harness.requestAt(1, "turn/steer");
        String secondClient = second.params().get("clientUserMessageId").getAsString();
        harness.chat.event(itemEvent(THREAD, userItem("user-south", "Build at the south point", secondClient)));
        second.reply().complete(new JsonObject());

        var context = new JsonObject();
        harness.chat.addSelection(context);
        assertEquals(20, context.getAsJsonObject("submitted").get("x").getAsInt());
        assertEquals(2, context.getAsJsonArray("submittedMessages").size());
        var north = new JsonObject();
        harness.chat.addSelection(north, "user-north");
        assertEquals(10, north.getAsJsonObject("submitted").get("x").getAsInt());

        harness.chat.event(itemEvent(THREAD, userItem("user-external", "An external request", null)));
        var external = new JsonObject();
        harness.chat.addSelection(external);
        assertFalse(external.has("submitted"));
        var south = new JsonObject();
        harness.chat.addSelection(south, secondClient);
        assertEquals(20, south.getAsJsonObject("submitted").get("x").getAsInt());
        assertEquals(List.of(new CodexTranscript.Entry("user-external", true, "An external request", null)),
                harness.displayed);
    }

    @Test
    void reconnectReconcilesAnUnacknowledgedSubmissionFromHistoryWithoutResending() {
        var harness = new Harness();
        var message = harness.mailbox.submit("Keep the original point", object("{\"x\":10}"));
        harness.chat.deliver();
        var start = harness.onlyRequest("turn/start");
        String id = start.params().get("clientUserMessageId").getAsString();
        harness.chat.close();

        var history = object("{\"turns\":[{\"items\":[]}]}");
        history.getAsJsonArray("turns").get(0).getAsJsonObject().getAsJsonArray("items")
                .add(userItem("received-after-loss", "Keep the original point", id));
        var reconnected = new CodexChat(Runnable::run, harness.mailbox, THREAD, harness.transcript,
                harness.displayed::add, (number, status) -> harness.receipts.add(new Receipt(number, status)),
                (method, params) -> {
                    throw new AssertionError("The ambiguous submission must not be retried");
                });
        reconnected.history(history);

        assertEquals(List.of(new Receipt(message.id(), CodexChat.Delivery.UNKNOWN),
                new Receipt(message.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
        assertTrue(harness.displayed.isEmpty());
        var context = new JsonObject();
        reconnected.addSelection(context, "received-after-loss");
        assertEquals(10, context.getAsJsonObject("submitted").get("x").getAsInt());
        var current = new JsonObject();
        reconnected.addSelection(current);
        assertFalse(current.has("submitted"));
    }

    @Test
    void aLateAcknowledgementDoesNotRestoreASelectionAfterExternalInput() {
        var harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.mailbox.submit("Place it here", object("{\"x\":10}"));
        harness.chat.deliver();
        var steer = harness.onlyRequest("turn/steer");
        String clientId = steer.params().get("clientUserMessageId").getAsString();
        harness.chat.event(itemEvent(THREAD, userItem("external-user", "Use my external instructions", null)));
        steer.reply().complete(new JsonObject());

        var live = new JsonObject();
        harness.chat.addSelection(live);
        assertFalse(live.has("submitted"));
        var exact = new JsonObject();
        harness.chat.addSelection(exact, clientId);
        assertEquals(10, exact.getAsJsonObject("submitted").get("x").getAsInt());
    }

    @Test
    void waitsForOnlyToolsThatWereRunningWhenTheMessageWasSubmitted() {
        Harness harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.chat.event(toolStarted("tool-a", "turn-1"));
        harness.chat.event(toolStarted("tool-b", "turn-1"));
        harness.mailbox.submit("Change the bridge material", null);
        harness.chat.deliver();
        assertTrue(harness.requests.isEmpty());

        harness.chat.event(toolStarted("tool-c-later", "turn-1"));
        harness.chat.event(itemEvent(THREAD, tool("tool-a"), "turn-1"));
        assertTrue(harness.requests.isEmpty(), "The second tool from the original batch is still running");

        harness.chat.event(itemEvent(THREAD, tool("tool-b"), "turn-1"));
        Request request = harness.onlyRequest("turn/steer");
        assertEquals("Change the bridge material", inputText(request.params()));
        request.reply().complete(new JsonObject());
        assertEquals(1, harness.requests.size(), "A later parallel tool must not delay delivery");
    }

    @Test
    void interruptExpeditesOnePendingMessageExactlyOnce() {
        Harness harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.chat.event(toolStarted("tool-a", "turn-1"));
        Mailbox.Message message = harness.mailbox.submit("Stop and rebuild the arch", null);
        harness.chat.deliver();

        harness.chat.interrupt();
        harness.chat.interrupt();
        Request interrupt = harness.onlyRequest("turn/interrupt");
        assertEquals("turn-1", interrupt.params().get("turnId").getAsString());

        interrupt.reply().complete(new JsonObject());
        Request delivery = harness.requestAt(1, "turn/start");
        assertEquals("Stop and rebuild the arch", inputText(delivery.params()));
        delivery.reply().complete(turn("turn-2"));

        assertEquals(2, harness.requests.size());
        assertEquals(List.of(new Receipt(message.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
    }

    @Test
    void newTurnCanContinueWhileThePreviousInterruptReplyIsPending() {
        var harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        harness.chat.event(toolStarted("tool-a", "turn-1"));
        var first = harness.mailbox.submit("Resolve the latest correction", null);
        harness.chat.interrupt();
        var previousInterrupt = harness.onlyRequest("turn/interrupt");

        harness.chat.event(turnEvent("turn/started", turn("turn-2")));
        var steer = harness.requestAt(1, "turn/steer");
        assertEquals("turn-2", steer.params().get("expectedTurnId").getAsString());
        steer.reply().complete(new JsonObject());
        harness.chat.interrupt();
        var currentInterrupt = harness.requestAt(2, "turn/interrupt");
        assertEquals("turn-2", currentInterrupt.params().get("turnId").getAsString());
        var second = harness.mailbox.submit("Resume after the new interrupt", null);

        previousInterrupt.reply().complete(new JsonObject());
        harness.chat.deliver();
        assertEquals(3, harness.requests.size(), "A reply for the previous turn cannot release the current interrupt");

        currentInterrupt.reply().complete(new JsonObject());
        var after = harness.requestAt(3, "turn/start");
        assertEquals(second.text(), inputText(after.params()));
        after.reply().complete(turn("turn-3"));
        assertEquals(List.of(new Receipt(first.id(), CodexChat.Delivery.ACCEPTED),
                new Receipt(second.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
    }

    @Test
    void rejectedSteerAfterTurnEndedStartsANewTurnOnce() {
        Harness harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        Mailbox.Message message = harness.mailbox.submit("Continue with the roof", null);
        harness.chat.deliver();
        Request steer = harness.onlyRequest("turn/steer");
        String clientId = steer.params().get("clientUserMessageId").getAsString();

        steer.reply().completeExceptionally(new CodexSocket.RpcException(-32010, "turn already ended"));
        Request reconcile = harness.requestAt(1, "thread/turns/list");
        assertEquals(1, reconcile.params().get("limit").getAsInt());
        JsonObject completed = turn("turn-1");
        completed.addProperty("status", "completed");
        JsonArray turns = new JsonArray();
        turns.add(completed);
        JsonObject result = new JsonObject();
        result.add("data", turns);
        reconcile.reply().complete(result);

        Request retry = harness.requestAt(2, "turn/start");
        assertEquals("Continue with the roof", inputText(retry.params()));
        assertEquals(clientId, retry.params().get("clientUserMessageId").getAsString());
        retry.reply().complete(turn("turn-2"));

        assertEquals(3, harness.requests.size());
        assertEquals(List.of(new Receipt(message.id(), CodexChat.Delivery.ACCEPTED)), harness.receipts);
    }

    @Test
    void disconnectDuringSteerDoesNotReconcileOrResend() {
        Harness harness = new Harness();
        harness.chat.event(turnEvent("turn/started", turn("turn-1")));
        Mailbox.Message message = harness.mailbox.submit("Do not resend after disconnect", null);
        harness.chat.deliver();
        Request steer = harness.onlyRequest("turn/steer");

        harness.chat.close();
        steer.reply().completeExceptionally(new CodexSocket.RpcException(-32010, "connection closed"));
        harness.chat.event(itemEvent(THREAD, userItem("late-echo", "Do not resend after disconnect", "id")));

        assertEquals(1, harness.requests.size());
        assertEquals(List.of(new Receipt(message.id(), CodexChat.Delivery.UNKNOWN)), harness.receipts);
        assertTrue(harness.displayed.isEmpty());
    }

    @Test
    void approvalsExpireAtInterruptCloseAndReplacementBeforeLateAnswers() {
        for (String end : List.of("interrupt", "close", "replace")) {
            var h = new Harness();
            var pending = new CompletableFuture<CodexRequests.Answer>();
            var replies = new ArrayList<JsonObject>();
            h.chat.prompts(new CodexRequests(p -> pending, (id, reply) -> replies.add(reply)));
            h.chat.event(turnEvent("turn/started", turn("a")));
            var params = new JsonObject();
            params.addProperty("turnId", "a");
            params.addProperty("command", "test");
            var req = event("item/commandExecution/requestApproval", THREAD, params);
            req.addProperty("id", 11);
            h.chat.event(req);
            assertFalse(pending.isDone());

            switch (end) {
                case "interrupt" -> h.chat.interrupt();
                case "close" -> h.chat.close();
                default -> h.chat.event(turnEvent("turn/started", turn("b")));
            }

            assertTrue(pending.isCancelled());
            assertFalse(pending.complete(new CodexRequests.Answer(0, "")));
            assertTrue(replies.isEmpty());
        }
    }

    private static JsonObject turnEvent(String method, JsonObject turn) {
        JsonObject params = new JsonObject();
        params.add("turn", turn);
        return event(method, THREAD, params);
    }

    private static JsonObject event(String method, String thread, JsonObject params) {
        params.addProperty("threadId", thread);
        JsonObject event = new JsonObject();
        event.addProperty("method", method);
        event.add("params", params);
        return event;
    }

    private static JsonObject itemEvent(String thread, JsonObject item) {
        return itemEvent(thread, item, "turn-1");
    }

    private static JsonObject itemEvent(String thread, JsonObject item, String turnId) {
        return itemEvent("item/completed", thread, item, turnId);
    }

    private static JsonObject itemEvent(String method, String thread, JsonObject item, String turnId) {
        JsonObject params = new JsonObject();
        params.addProperty("turnId", turnId);
        params.add("item", item);
        return event(method, thread, params);
    }

    private static JsonObject toolStarted(String id, String turnId) {
        return itemEvent("item/started", THREAD, tool(id), turnId);
    }

    private static JsonObject tool(String id) {
        JsonObject item = new JsonObject();
        item.addProperty("id", id);
        item.addProperty("type", "commandExecution");
        return item;
    }

    private static JsonObject userItem(String id, String text, String clientId) {
        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text", text);
        JsonArray parts = new JsonArray();
        parts.add(content);
        JsonObject item = new JsonObject();
        item.addProperty("id", id);
        item.addProperty("type", "userMessage");
        item.addProperty("clientId", clientId);
        item.add("content", parts);
        return item;
    }

    private static JsonObject turn(String id) {
        JsonObject turn = new JsonObject();
        turn.addProperty("id", id);
        return turn;
    }

    private static String inputText(JsonObject params) {
        return params.getAsJsonArray("input").get(0).getAsJsonObject().get("text").getAsString();
    }

    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private record Request(String method, JsonObject params, CompletableFuture<JsonObject> reply) {
    }

    private record Receipt(long id, CodexChat.Delivery delivery) {
    }

    private static final class Harness {
        private final Mailbox mailbox = new Mailbox();
        private final List<Request> requests = new ArrayList<>();
        private final List<CodexTranscript.Entry> displayed = new ArrayList<>();
        private final List<Receipt> receipts = new ArrayList<>();
        private final CodexTranscript transcript = new CodexTranscript();
        private final CodexChat chat = new CodexChat(Runnable::run, mailbox, THREAD,
                transcript, displayed::add,
                (id, delivery) -> receipts.add(new Receipt(id, delivery)),
                (method, params) -> {
                    CompletableFuture<JsonObject> reply = new CompletableFuture<>();
                    requests.add(new Request(method, params, reply));
                    return reply;
                });

        private Request onlyRequest(String method) {
            assertEquals(1, requests.size());
            return requestAt(0, method);
        }

        private Request requestAt(int index, String method) {
            Request request = requests.get(index);
            assertEquals(method, request.method());
            return request;
        }
    }
}
