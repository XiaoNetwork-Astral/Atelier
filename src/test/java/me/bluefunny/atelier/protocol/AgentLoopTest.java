package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class AgentLoopTest {
    @Test
    void editingAQueuedBatchBlocksBothReplyPathsUntilThePlayerFinishes() {
        for (var response : List.of(reply("Done"), replyWithTool("Survey", "call", "survey", "{}"))) {
            var initial = new CompletableFuture<JsonObject>();
            var requests = new ArrayList<JsonArray>();
            var delivered = new ArrayList<Long>();
            var loop = new AgentLoop(Runnable::run, history -> {
                requests.add(history);
                return requests.size() == 1 ? initial : CompletableFuture.completedFuture(reply("OK"));
            }, (tool, args) -> {
                throw new AssertionError("A superseded tool ran");
            }, text -> {
            }, failure -> {
                throw new AssertionError(failure);
            }, accepted -> accepted.forEach(entry -> delivered.add(entry.id())));

            var selection = new JsonObject();
            selection.addProperty("private", "hidden");
            loop.submit(List.of(message(1, "sent")));
            loop.submit(List.of(new Mailbox.Message(2, "old", selection), message(3, "same")));
            assertEquals(Set.of(2L, 3L), loop.hold(Set.of(1L, 2L, 3L)));
            initial.complete(response);
            loop.resumeQueued();
            assertEquals(1, requests.size());
            assertEquals(List.of(1L), delivered);
            loop.redact(value -> value.remove("private"));
            loop.release(Map.of(1L, "late", 2L, "new"));
            loop.resumeQueued();
            loop.resumeQueued();
            assertEquals(List.of(1L, 2L, 3L), delivered);
            assertEquals(2, requests.size());

            var last = requests.getLast();
            assertUserText(last.get(1).getAsJsonObject(), "sent");
            assertUserText(last.get(last.size() - 2).getAsJsonObject(), "new");
            assertUserText(last.get(last.size() - 1).getAsJsonObject(), "same");
            assertFalse(last.toString().contains("hidden"));
            assertTrue(loop.canRewind(2));
        }
    }

    @Test
    void completesToolCycleKeepsToolDetailsHiddenAndSendsSelectionContext() {
        CompletableFuture<JsonObject> initial = new CompletableFuture<>();
        CompletableFuture<JsonObject> toolOutput = new CompletableFuture<>();
        List<JsonArray> requests = new ArrayList<>();
        List<String> visible = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            if (completions.getAndIncrement() == 0) {
                return initial;
            }

            return CompletableFuture.completedFuture(reply("Finished the survey."));
        }, (name, arguments) -> {
            assertEquals("survey", name);
            assertEquals(12, arguments.get("radius").getAsInt());
            toolCalls.incrementAndGet();
            return toolOutput;
        }, visible::add, failures::add);

        JsonObject context = new JsonObject();
        context.addProperty("dimension", "overworld");
        JsonObject point = new JsonObject();
        point.addProperty("x", 12);
        point.addProperty("z", -4);
        context.add("point", point);
        loop.submit(List.of(new Mailbox.Message(1, "Survey this bank", context)));

        assertTrue(loop.busy());
        assertEquals(1, requests.size());
        JsonObject userMessage = requests.getFirst().get(1).getAsJsonObject();
        assertEquals("user", userMessage.get("role").getAsString());
        JsonObject submitted = JsonParser.parseString(userMessage.get("content").getAsString()).getAsJsonObject();
        assertEquals("Survey this bank", submitted.get("text").getAsString());
        assertEquals(context, submitted.getAsJsonObject("selection"));

        initial.complete(replyWithTool("Starting a survey.", "call-1", "survey", "{\"radius\":12}"));
        assertEquals(List.of("Starting a survey."), visible);
        assertEquals(1, toolCalls.get());
        assertEquals(1, requests.size());
        assertTrue(loop.busy());
        toolOutput.complete(toolResult("private tool output"));

        assertEquals(List.of("Starting a survey.", "Finished the survey."), visible);
        assertTrue(failures.isEmpty());
        assertFalse(loop.busy());
        assertEquals(2, requests.size());
        JsonArray nextRequest = requests.get(1);
        assertEquals("assistant", nextRequest.get(2).getAsJsonObject().get("role").getAsString());
        assertEquals("tool", nextRequest.get(3).getAsJsonObject().get("role").getAsString());
        assertTrue(nextRequest.get(3).getAsJsonObject().get("content").getAsString()
                .contains("private tool output"));
        assertFalse(String.join(" ", visible).contains("private tool output"));
        assertFalse(String.join(" ", visible).contains("radius"));
    }

    @Test
    void waitsForEveryToolAndKeepsReplyAndQueuedMessageOrder() {
        CompletableFuture<JsonObject> firstTool = new CompletableFuture<>();
        CompletableFuture<JsonObject> secondTool = new CompletableFuture<>();
        List<JsonArray> requests = new ArrayList<>();
        List<String> visible = new ArrayList<>();
        AtomicInteger completions = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            if (completions.getAndIncrement() == 0) {
                return CompletableFuture.completedFuture(replyWithTools());
            }

            return CompletableFuture.completedFuture(reply("Queued requests handled."));
        }, (name, arguments) -> name.equals("first") ? firstTool : secondTool,
                visible::add, ignored -> {
                });

        loop.submit(List.of(message(1, "Start the survey")));
        loop.submit(List.of(message(2, "Preserve the gate"), message(3, "Then check the road")));
        assertEquals(1, requests.size());
        assertTrue(loop.busy());

        secondTool.complete(toolResult("second completed first"));
        assertEquals(1, requests.size());
        assertTrue(loop.busy());

        firstTool.complete(toolResult("first completed last"));
        assertEquals(2, requests.size());
        JsonArray continued = requests.get(1);
        assertEquals("assistant", continued.get(2).getAsJsonObject().get("role").getAsString());
        assertEquals("call-first", continued.get(3).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(continued.get(3).getAsJsonObject().get("content").getAsString()
                .contains("first completed last"));
        assertEquals("call-second", continued.get(4).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(continued.get(4).getAsJsonObject().get("content").getAsString()
                .contains("second completed first"));
        assertUserText(continued.get(5).getAsJsonObject(), "Preserve the gate");
        assertUserText(continued.get(6).getAsJsonObject(), "Then check the road");
        assertEquals(List.of("Queued requests handled."), visible);
        assertFalse(loop.busy());
    }

    @Test
    void ignoresToolRepliesFromAnInterruptedTurnAndStartsTheNextTurn() {
        CompletableFuture<JsonObject> oldTool = new CompletableFuture<>();
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger invocations = new AtomicInteger();
        List<String> visible = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            if (completions.getAndIncrement() == 0) {
                return CompletableFuture.completedFuture(replyWithTool(
                        "Old turn started.", "old-call", "old-tool", "{}"));
            }

            return CompletableFuture.completedFuture(reply("New turn finished."));
        }, (name, arguments) -> {
            invocations.incrementAndGet();
            return oldTool;
        }, visible::add, failures::add);

        loop.submit(List.of(message(1, "Old request")));
        assertTrue(loop.busy());
        loop.interrupt();
        assertFalse(loop.busy());
        loop.submit(List.of(message(2, "New request")));
        assertEquals(2, completions.get());
        assertEquals(List.of("Old turn started.", "New turn finished."), visible);

        oldTool.complete(toolResult("stale private result"));
        assertEquals(2, completions.get());
        assertEquals(1, invocations.get());
        assertEquals(List.of("Old turn started.", "New turn finished."), visible);
        assertTrue(failures.isEmpty());
        assertFalse(loop.busy());
    }

    @Test
    void interruptedToolReceiptsStayPairedAndLateActionIsNotDispatchedAgain() {
        CompletableFuture<JsonObject> pending = new CompletableFuture<>();
        List<JsonArray> requests = new ArrayList<>();
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            return CompletableFuture.completedFuture(completions.getAndIncrement() == 0
                    ? replyWithTool("", "build-1", "build", "{}")
                    : reply("Acknowledged."));
        }, (name, args) -> {
            calls.incrementAndGet();
            return pending;
        }, ignored -> {
        }, ignored -> {
        });

        loop.submit(List.of(message(1, "Build")));
        loop.interrupt();
        loop.submit(List.of(message(2, "Stop")));
        JsonArray resumed = requests.get(1);
        assertEquals("build-1", resumed.get(3).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(resumed.get(3).getAsJsonObject().get("content").getAsString().contains("unknown"));
        pending.complete(toolResult("action: abc-123"));
        loop.submit(List.of(message(3, "What happened?")));
        assertTrue(requests.get(2).get(3).getAsJsonObject().get("content").getAsString().contains("abc-123"));
        assertEquals(1, calls.get());
    }

    @Test
    void interruptionKeepsCompletedAndPendingParallelCallsInOrder() {
        var second = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var count = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            return CompletableFuture.completedFuture(count.getAndIncrement() == 0 ? replyWithTools() : reply("Done"));
        }, (name, args) -> name.equals("first")
                ? CompletableFuture.completedFuture(toolResult("action: kept-action"))
                : second,
                ignored -> {
                }, ignored -> {
                });

        loop.submit(List.of(message(1, "Build")));
        loop.interrupt();
        loop.submit(List.of(message(2, "Stop")));
        var history = requests.getLast();
        assertEquals("call-first", history.get(3).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(history.get(3).getAsJsonObject().get("content").getAsString().contains("kept-action"));
        assertEquals("call-second", history.get(4).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(history.get(4).getAsJsonObject().get("content").getAsString().contains("unknown"));
        assertUserText(history.get(5).getAsJsonObject(), "Stop");
    }

    @Test
    void keepsCompleteImageGroupsAndAllToolTextWhenTheyFit() {
        List<JsonArray> requests = new ArrayList<>();
        AtomicInteger count = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            int n = count.getAndIncrement();
            return CompletableFuture.completedFuture(n < 3
                    ? replyWithTool("", "capture-" + n, "capture", "{}")
                    : reply("Done"));
        }, (name, args) -> {
            var result = toolResult("capture text " + count.get());
            var image = new JsonObject();
            image.addProperty("data", "image" + count.get());
            image.addProperty("mimeType", "image/png");
            result.getAsJsonArray("content").add(image);
            return CompletableFuture.completedFuture(result);
        }, ignored -> {
        }, ignored -> {
        });

        loop.submit(List.of(message(1, "Capture")));
        String finalHistory = requests.getLast().toString();
        assertTrue(finalHistory.contains("base64,image1"));
        assertTrue(finalHistory.contains("base64,image2"));
        assertTrue(finalHistory.contains("base64,image3"));
        assertTrue(finalHistory.contains("capture text 1"));
        assertTrue(finalHistory.contains("capture text 2"));
        assertTrue(finalHistory.contains("capture text 3"));
    }

    @Test
    void ignoresLateModelReplyWhenTheApiCannotCancelItsRequest() {
        CompletableFuture<JsonObject> staleReply = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger invocations = new AtomicInteger();
        List<String> visible = new ArrayList<>();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            if (completions.getAndIncrement() == 0) {
                return staleReply;
            }

            return CompletableFuture.completedFuture(reply("Current turn finished."));
        }, (name, arguments) -> {
            invocations.incrementAndGet();
            return CompletableFuture.completedFuture(toolResult("unexpected"));
        }, visible::add, ignored -> {
        });

        loop.submit(List.of(message(1, "Old request")));
        loop.interrupt();
        loop.submit(List.of(message(2, "Current request")));
        assertEquals(List.of("Current turn finished."), visible);

        staleReply.complete(replyWithTool("Stale answer.", "stale-call", "stale-tool", "{}"));
        assertEquals(0, invocations.get());
        assertEquals(2, completions.get());
        assertEquals(List.of("Current turn finished."), visible);
        assertFalse(loop.busy());
    }

    @Test
    void redactsApiFailureDetailsAndCanProcessANewTurnAfterward() {
        List<String> failures = new ArrayList<>();
        List<String> visible = new ArrayList<>();
        AtomicInteger completions = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            if (completions.getAndIncrement() == 0) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("bearer secret-must-not-escape"));
            }

            return CompletableFuture.completedFuture(reply("Recovered."));
        }, (name, arguments) -> CompletableFuture.completedFuture(toolResult("unused")),
                visible::add, failures::add);

        loop.submit(List.of(message(1, "First request")));
        assertEquals(List.of("IllegalStateException"), failures);
        assertFalse(String.join(" ", failures).contains("secret-must-not-escape"));
        assertFalse(loop.busy());

        loop.submit(List.of(message(2, "Try again")));
        assertEquals(2, completions.get());
        assertEquals(List.of("Recovered."), visible);
        assertEquals(List.of("IllegalStateException"), failures);
        assertFalse(loop.busy());
    }

    @Test
    void onlyRemoteHttpNeedsConfirmationByHostAndEffectivePort() {
        for (String url : List.of("https://api.example.invalid/chat", "http://LOCALHOST:8080/chat",
                "http://127.0.0.1:1234/chat", "http://127.0.0.2/chat", "http://[::1]/chat",
                "http://[0:0:0:0:0:0:0:1]/chat")) {
            URI endpoint = URI.create(url);
            assertDoesNotThrow(() -> ChatApi.validate(endpoint, "model"));
            assertNull(ChatApi.remoteHttpDestination(endpoint), url);
        }

        URI remote = URI.create("HTTP://API.Example.invalid/v1/chat/completions");
        assertDoesNotThrow(() -> ChatApi.validate(remote, "model"));
        assertEquals("api.example.invalid:80", ChatApi.remoteHttpDestination(remote));
        assertEquals("api.example.invalid:80",
                ChatApi.remoteHttpDestination(URI.create("http://api.example.invalid:80/another/path")));
        assertEquals("localhost.example.invalid:8080",
                ChatApi.remoteHttpDestination(URI.create("http://localhost.example.invalid:8080/chat")));
        assertEquals("[2001:db8::1]:80", ChatApi.remoteHttpDestination(URI.create("http://[2001:db8::1]/chat")));
    }

    @Test
    void chatApiRejectsInvalidEndpointsAndBlankModels() {
        for (String url : List.of("https://user:secret@api.example.invalid/chat", "http://localhost/chat?key=secret",
                "http://api.example.invalid/chat#fragment", "ftp://api.example.invalid/chat", "/chat",
                "http:///chat", "http://localhost:0/chat", "https://api.example.invalid:65536/chat",
                "http://api.example.invalid:/chat")) {
            URI endpoint = URI.create(url);
            assertThrows(IllegalArgumentException.class, () -> ChatApi.validate(endpoint, "model"), url);
        }

        assertThrows(IllegalArgumentException.class,
                () -> ChatApi.validate(URI.create("http://api.example.invalid/chat"), "  "));
    }

    @Test
    void queuedMessageWaitsForReasoningAndDiscardsObsoleteToolCalls() {
        var pending = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var visible = new ArrayList<String>();
        var invoked = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            return requests.size() == 1 ? pending : CompletableFuture.completedFuture(reply("Updated"));
        }, (name, args) -> {
            invoked.incrementAndGet();
            return CompletableFuture.completedFuture(toolResult("unexpected"));
        }, visible::add, ignored -> {
        });

        loop.submit(List.of(message(1, "Build")));
        loop.submit(List.of(message(2, "Preserve the gate")));
        assertFalse(pending.isCancelled());
        assertEquals(1, requests.size());
        pending.complete(replyWithTool("I will build over the entrance now.", "old", "build", "{}"));
        assertEquals(0, invoked.get());
        assertEquals(List.of("Updated"), visible);
        assertEquals(2, requests.size());
        assertEquals("old", requests.get(1).get(3).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(requests.get(1).get(3).getAsJsonObject().get("content").getAsString().contains("Not executed"));
        assertUserText(requests.get(1).get(4).getAsJsonObject(), "Preserve the gate");
    }

    @Test
    void queuedMessageDoesNotHideAnEarlierPlainReply() {
        var first = new CompletableFuture<JsonObject>();
        var visible = new ArrayList<String>();
        var count = new AtomicInteger();
        var loop = new AgentLoop(Runnable::run, messages -> count.getAndIncrement() == 0
                ? first
                : CompletableFuture.completedFuture(reply("Second reply")), (name, args) -> {
                    throw new AssertionError("Neither reply requires tools");
                }, visible::add, ignored -> {
                });

        loop.submit(List.of(message(1, "What did you find?")));
        loop.submit(List.of(message(2, "What should we inspect next?")));
        first.complete(reply("First reply"));
        assertEquals(List.of("First reply", "Second reply"), visible);
    }

    @Test
    void queuedPlayerInputResumesToolsAfterThePreviousProviderCallFails() {
        var first = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var transitions = new ArrayList<String>();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            return switch (requests.size()) {
                case 1 -> first;
                case 2 -> CompletableFuture.completedFuture(replyWithTool("", "new", "build", "{}"));
                default -> CompletableFuture.completedFuture(reply("Updated"));
            };
        }, (name, args) -> {
            transitions.add("tool");
            return CompletableFuture.completedFuture(toolResult("done"));
        }, ignored -> {
        }, ignored -> transitions.add("stop"), messages -> transitions.add("player input"));
        loop.submit(List.of(message(1, "Build the bridge")));
        loop.submit(List.of(message(2, "Keep the existing entrance")));
        assertEquals(List.of("player input"), transitions);

        first.completeExceptionally(new IllegalStateException("The provider disconnected"));

        assertEquals(List.of("player input", "stop", "player input", "tool"), transitions);
        assertUserText(requests.get(1).get(2).getAsJsonObject(), "Keep the existing entrance");
        assertFalse(loop.busy());
    }

    @Test
    void explicitResumeAfterInterruptConsumesQueuedInputExactlyOnce() {
        var first = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var started = new AtomicInteger();
        var loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            return requests.size() == 1 ? first : CompletableFuture.completedFuture(reply("Continuing"));
        }, (name, args) -> CompletableFuture.completedFuture(toolResult("unexpected")),
                ignored -> {
                }, ignored -> {
                }, messages -> started.incrementAndGet());
        loop.submit(List.of(message(1, "Build the first part")));
        loop.submit(List.of(message(2, "Use the north entrance")));

        loop.interrupt();
        assertTrue(first.isCancelled());
        assertEquals(1, requests.size(), "Cancelling the connection must not restart queued work");
        loop.resumeQueued();
        loop.resumeQueued();

        assertEquals(2, requests.size());
        assertEquals(2, started.get());
        assertUserText(requests.get(1).asList().getLast().getAsJsonObject(), "Use the north entrance");
        assertFalse(loop.busy());
    }

    @Test
    void retainsSevenSmallToolBatchesAndTheirSurveyReadings() {
        String history = historyAfterSurveys("", false).toString();
        for (int i = 0; i < 7; i++) {
            assertTrue(history.contains("call-" + i));
            assertTrue(history.contains("survey-reading-" + i));
        }
    }

    @Test
    void compactsOnlyOverBudgetAndRetainsUnconfirmedReceiptsAndRecentPairs() {
        String history = historyAfterSurveys("x".repeat(20_000), true).toString();
        assertTrue(history.contains("Original request"));
        assertTrue(history.contains("call-0"));
        assertTrue(history.contains("outcome is unknown"));
        assertFalse(history.contains("call-1"));
        assertFalse(history.contains("survey-reading-1"));
        assertTrue(history.contains("call-6"));
        assertTrue(history.contains("survey-reading-6"));
    }

    @Test
    void avoidPinningEmptyLists() {
        assertTrue(AgentLoop.retainedReceipt("{\"actions\":[{\"skipped\":2}]}"));
        assertTrue(AgentLoop.retainedReceipt("{\"phase\":\"conflict\"}"));
        assertTrue(AgentLoop.retainedReceipt("{\"conflict\":1}"));
        assertFalse(AgentLoop.retainedReceipt("{\"actions\":[{\"phase\":\"complete\",\"skipped\":0}]}"));
        assertFalse(AgentLoop.retainedReceipt("{\"conflicts\":[],\"unconfirmedActions\":[],\"unconfirmed\":0}"));

        for (String key : List.of("unconfirmedActions", "conflicts", "unresolved")) {
            assertTrue(AgentLoop.retainedReceipt("{\"" + key + "\":[1]}"));
        }
        assertTrue(AgentLoop.retainedReceipt("{\"ok\":false}"));
        assertTrue(AgentLoop.retainedReceipt("{\"awaitingPlayer\":true}"));
    }

    @Test
    void keepsLatestDiscoveryAvailableAcrossCompaction() {
        var history = historyAfterSurveys("x".repeat(24_000), false);
        assertTrue(ToolCatalog.direct(history, false).toString().contains("atelier_shape"));
        assertFalse(history.toString().contains("call-0"));
        assertTrue(history.toString().contains("call-1"));
    }

    private static JsonArray historyAfterSurveys(String padding, boolean firstUnconfirmed) {
        var requests = new ArrayList<JsonArray>();
        var count = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages.deepCopy());
            int n = count.getAndIncrement();
            return CompletableFuture.completedFuture(n < 7
                    ? replyWithTool("", "call-" + n, "survey", "{}")
                    : reply("Done"));
        }, (name, args) -> {
            int reading = count.get() - 1;
            if (firstUnconfirmed && reading == 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("The tool reply was lost"));
            }

            if (!padding.isEmpty() && !firstUnconfirmed && reading < 2) {
                return CompletableFuture.completedFuture(toolResult(ToolCatalog.help("shape").toString()));
            }
            return CompletableFuture.completedFuture(toolResult("survey-reading-" + reading + padding));
        },
                ignored -> {
                }, ignored -> {
                });
        var provider = new SmallWindow();
        loop.context(() -> provider, () -> {
        });
        loop.submit(List.of(message(1, "Original request")));
        if (!padding.isEmpty()) {
            assertTrue(provider.summaries > 0);
            assertTrue(requests.getLast().toString().contains("compressed history"));
        }
        return requests.getLast();
    }

    private static final class SmallWindow implements ModelConnection {
        int summaries;

        @Override
        public int contextWindow() {
            return 40_000;
        }

        @Override
        public boolean nativeCompaction() {
            return true;
        }

        @Override
        public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
            if (nativeRequest) {
                return CompletableFuture.failedFuture(new ServiceError("HTTP 404", "No native endpoint"));
            }
            assertTrue(history.toString().contains("summary only"));
            summaries++;
            return CompletableFuture.completedFuture(reply("compressed history"));
        }

        @Override
        public String provider() {
            return "fixture";
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            throw new AssertionError();
        }

        @Override
        public void close() {
        }
    }

    @Test
    void reconnectRecallsGoalsAndDecisionsWithoutImportingActionRights() {
        var requests = new ArrayList<JsonArray>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return CompletableFuture.completedFuture(reply("Ready"));
        }, (name, args) -> {
            throw new AssertionError("Restore must not invoke a tool");
        }, text -> {
        }, error -> {
            throw new AssertionError(error);
        });
        loop.restore(List.of(new ConversationStore.Message("confirmed", "blue walls", false, "decision"),
                new ConversationStore.Message("plan", "add windows", false, "plan")),
                List.of(new TaskPlan.Step("a", "roof", true, "obsolete receipt")));
        assertTrue(requests.isEmpty());
        loop.submit(List.of(message(1, "What was decided?")));
        String history = requests.getFirst().toString();
        assertTrue(history.contains("blue walls"));
        assertTrue(history.contains("add windows"));
        assertTrue(history.contains("roof"));
        assertTrue(history.contains("not authorization"));
        assertFalse(history.contains("obsolete receipt"));
    }

    private static Mailbox.Message message(long id, String text) {
        return new Mailbox.Message(id, text, new JsonObject());
    }

    private static JsonObject reply(String content) {
        JsonObject reply = new JsonObject();
        reply.addProperty("role", "assistant");
        reply.addProperty("content", content);
        return reply;
    }

    private static JsonObject replyWithTool(String content, String id, String name, String arguments) {
        JsonObject reply = reply(content);
        JsonArray calls = new JsonArray();
        calls.add(toolCall(id, name, arguments));
        reply.add("tool_calls", calls);
        return reply;
    }

    private static JsonObject replyWithTools() {
        JsonObject reply = reply("");
        JsonArray calls = new JsonArray();
        calls.add(toolCall("call-first", "first", "{}"));
        calls.add(toolCall("call-second", "second", "{}"));
        reply.add("tool_calls", calls);
        return reply;
    }

    private static JsonObject toolCall(String id, String name, String arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        JsonObject call = new JsonObject();
        call.addProperty("id", id);
        call.add("function", function);
        return call;
    }

    private static JsonObject toolResult(String text) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        JsonArray content = new JsonArray();
        content.add(block);
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", false);
        return result;
    }

    private static void assertUserText(JsonObject message, String expected) {
        assertEquals("user", message.get("role").getAsString());
        JsonObject content = JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
        assertEquals(expected, content.get("text").getAsString());
    }
}
