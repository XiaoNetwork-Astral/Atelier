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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.subscription.ResponsesJson;

final class AgentLoopTest {
    @Test
    void withdrawingOneInputLetsBothReplyPathsDeliverTheMergedTail() {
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
            selection.addProperty("grant", 1);
            var tail = new Mailbox.Message(3, "same", selection);
            loop.submit(List.of(message(1, "sent")));
            loop.submit(List.of(message(2, "withdraw this correction"), tail));
            assertNull(loop.appendQueued(1, "late", null));
            assertFalse(loop.withdraw(1));
            assertNull(loop.appendQueued(2, "not the tail", null));
            assertTrue(loop.withdraw(2));
            assertFalse(loop.withdraw(2));
            loop.redact(value -> value.remove("private"));
            assertNull(loop.appendQueued(3, "stale snapshot", selection));
            var otherGrant = tail.context();
            otherGrant.addProperty("grant", 2);
            assertNull(loop.appendQueued(3, "wrong grant", otherGrant));
            assertEquals("same\nnew", loop.appendQueued(3, "new", tail.context()));
            assertEquals(List.of(1L), delivered);

            initial.complete(response);
            assertEquals(List.of(1L, 3L), delivered);
            assertEquals(2, requests.size());

            var last = requests.getLast();
            assertUserText(last.get(1).getAsJsonObject(), "sent");
            assertUserText(last.get(last.size() - 1).getAsJsonObject(), "same\nnew");
            String serialized = last.toString();
            assertFalse(serialized.contains("withdraw this correction") || serialized.contains("hidden"));
            assertFalse(loop.canRewind(2));
            assertTrue(loop.canRewind(3));
        }
    }

    @Test
    void completesToolCycleKeepsToolDetailsHiddenAndSendsSelectionContext() {
        CompletableFuture<JsonObject> initial = new CompletableFuture<>();
        CompletableFuture<JsonObject> toolOutput = new CompletableFuture<>();
        List<JsonArray> requests = new ArrayList<>();
        List<String> visible = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        AtomicInteger toolCalls = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
            if (requests.size() == 1) {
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
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
            if (requests.size() == 1) {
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
    void redactionStopsReplayingOnlyTheRevokedVerificationAndItsToolEvidence() {
        var requests = new ArrayList<JsonArray>();
        var reminder = uncancellableReply();
        var visible = new ArrayList<String>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            if (requests.size() == 2) {
                var reply = replyWithTool("", "repair-call", "atelier_action",
                        "{\"op\":\"repair_page\",\"ticket\":\"old-ticket\",\"positions\":[\"old-position\"]}");
                reply.getAsJsonArray("tool_calls").add(toolCall("survey-call", "survey", "{}"));
                reply.add("messages_blocks", JsonParser.parseString("""
                        [{"type":"thinking","signature":"revoked-signature"},
                         {"type":"tool_use","id":"repair-call","name":"atelier_action",
                          "input":{"op":"repair_page","ticket":"old-ticket","positions":["revoked-provider-position"]}},
                         {"type":"tool_use","id":"survey-call","name":"survey","input":{}}]
                        """));
                reply.add("responses_output", JsonParser.parseString("""
                        [{"type":"reasoning","encrypted_content":"revoked-encrypted-reasoning"},
                         {"type":"function_call","call_id":"repair-call","name":"action",
                          "arguments":"{\\"ticket\\":\\"revoked-replay-ticket\\"}"},
                         {"type":"function_call","call_id":"survey-call","name":"survey","arguments":"{}"}]
                        """));
                return CompletableFuture.completedFuture(reply);
            }
            if (requests.size() == 3) {
                return reminder;
            }
            return CompletableFuture.completedFuture(reply("Acknowledged."));
        }, (name, args) -> CompletableFuture.completedFuture(toolResult(
                name.equals("atelier_action") ? "revoked-page" : "unrelated-survey")), visible::add, failure -> {
                    throw new AssertionError(failure);
                });

        loop.submit(List.of(message(1, "player-request")));
        var selection = new JsonObject();
        selection.addProperty("selection", "revoked-selection");
        loop.verificationInput(2, "interrupted-stage", "old-ticket");
        loop.verificationInput(3, "independent-stage", "independent-ticket");
        loop.submit(List.of(new Mailbox.Message(2, "revoked-prompt", selection), message(3, "independent-prompt")));
        String before = requests.getLast().toString();
        assertTrue(before.contains("revoked-prompt") && before.contains("revoked-selection")
                && before.contains("revoked-page") && before.contains("old-position")
                && before.contains("revoked-provider-position") && before.contains("revoked-signature")
                && before.contains("revoked-replay-ticket") && before.contains("revoked-encrypted-reasoning"));

        loop.verificationInput(4, "interrupted-stage", "queued-ticket");
        loop.submit(List.of(message(4, "revoked-queued")));
        loop.redactVerification("interrupted-stage");
        loop.verificationInput(5, "interrupted-stage", "new-ticket");
        loop.submit(List.of(message(5, "surviving-targets")));
        reminder.complete(reply("Previous reply. The failed block is at revoked-position (12, 71, -9)."));

        assertEquals(List.of("Acknowledged.", "Acknowledged."), visible);
        String after = requests.getLast().toString();
        assertFalse(visible.contains("Previous reply."));
        assertFalse(after.contains("Previous reply.") || after.contains("revoked-")
                || after.contains("old-ticket") || after.contains("old-position"));
        assertTrue(after.contains("player-request") && after.contains("independent-prompt")
                && after.contains("unrelated-survey") && after.contains("surviving-targets"));
        int receipt = 0;
        for (var entry : requests.getLast()) {
            if ("repair-call".equals(Values.text(entry.getAsJsonObject(), "tool_call_id", ""))) {
                receipt++;
            }
        }
        assertEquals(1, receipt);

        loop.redactVerification("interrupted-stage");
        loop.submit(List.of(message(6, "Check the new scope")));
        String narrowedAgain = requests.getLast().toString();
        assertFalse(narrowedAgain.contains("surviving-targets"));
        assertTrue(narrowedAgain.contains("independent-prompt"));
    }

    @Test
    void revokedResponsesArgumentsDisappearFromReplayAndCompactionWithoutOrphaningReceipts() {
        var codec = new ResponsesJson(false, true);
        var response = JsonParser.parseString("""
                {"status":"completed","output":[
                  {"type":"reasoning","id":"r","encrypted_content":"private-thought"},
                  {"type":"function_call","name":"action","call_id":"first"},
                  {"type":"function_call","name":"action","call_id":"second"}]}
                """).getAsJsonObject();
        var output = response.getAsJsonArray("output");
        output.get(1).getAsJsonObject().addProperty("arguments", """
                {"op":"repair_page","ticket":"private-ticket","positions":[[901,72,18]],"reason":"private-detail"}
                """);
        output.get(2).getAsJsonObject().addProperty("arguments", """
                {"op":"repair_page","ticket":"other-ticket","page":4}
                """);
        var pending = uncancellableReply();
        var requests = new ArrayList<JsonArray>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return switch (requests.size()) {
                case 1 -> CompletableFuture.completedFuture(codec.reply(response, Map.of()));
                case 2 -> pending;
                default -> CompletableFuture.completedFuture(reply("Continuing."));
            };
        }, (name, args) -> CompletableFuture.completedFuture(toolResult(args.get("ticket").getAsString() + " page")),
                text -> {
                }, failure -> {
                    throw new AssertionError(failure);
                });
        loop.verificationInput(1, "first-stage", "private-ticket");
        loop.verificationInput(2, "second-stage", "other-ticket");
        loop.submit(List.of(message(1, "private-report"), message(2, "Other report")));
        String before = codec.request(requests.getLast()).get("input").toString();
        assertTrue(before.contains("private-ticket page") && before.contains("private-detail")
                && before.contains("private-thought") && before.contains("901"));

        loop.redactVerification("first-stage");
        pending.complete(reply("private-answer"));
        assertEquals(3, requests.size());
        var resumed = requests.getLast();
        for (var request : List.of(codec.request(resumed), codec.compact("model", resumed))) {
            var input = request.getAsJsonArray("input");
            assertFalse(input.toString().contains("private-") || input.toString().contains("901"));
            var paired = new ArrayList<String>();
            for (var item : input) {
                var entry = item.getAsJsonObject();
                if (!entry.has("call_id")) {
                    continue;
                }
                String id = entry.get("call_id").getAsString();
                String type = entry.get("type").getAsString();
                paired.add(type + ":" + id);
                if (type.equals("function_call")) {
                    var args = JsonParser.parseString(entry.get("arguments").getAsString()).getAsJsonObject();
                    if (id.equals("first")) {
                        assertTrue(args.isEmpty());
                    } else {
                        assertEquals("other-ticket", args.get("ticket").getAsString());
                        assertEquals(4, args.get("page").getAsInt());
                    }
                } else if (id.equals("second")) {
                    assertTrue(entry.get("output").getAsString().contains("other-ticket page"));
                }
            }
            assertEquals(List.of("function_call:first", "function_call:second",
                    "function_call_output:first", "function_call_output:second"), paired);
        }
    }

    @Test
    void aRevokedModelReplyCannotExposeThinkingOrDispatchToolsEvenWithNoQueuedMessage() {
        var pending = uncancellableReply();
        var requests = new ArrayList<JsonArray>();
        var visible = new ArrayList<String>();
        var invocations = new AtomicInteger();
        var answers = new AtomicInteger();
        var delivered = new ArrayList<Long>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return requests.size() == 2 ? pending : CompletableFuture.completedFuture(reply("Independent work."));
        }, (name, args) -> {
            invocations.incrementAndGet();
            return new CompletableFuture<>();
        }, visible::add, failure -> {
            throw new AssertionError(failure);
        }, inputs -> inputs.forEach(input -> delivered.add(input.id())));
        loop.answered(answers::incrementAndGet);
        loop.submit(List.of(message(1, "Follow the independent plan")));
        loop.verificationInput(2, "stage", "private-ticket");
        loop.submit(List.of(message(2, "Private report: missing brick")));
        loop.redactVerification("stage");

        var stale = replyWithTool("Build at the private coordinates.", "stale-call", "build", "{\"x\":901}");
        stale.add("messages_blocks", JsonParser.parseString("""
                [{"type":"thinking","signature":"private-thinking"},{"type":"redacted_thinking","data":"private-data"}]
                """));
        pending.complete(stale);

        assertEquals(0, invocations.get());
        assertEquals(2, answers.get());
        assertEquals(List.of(1L, 2L), delivered);
        assertEquals(List.of("Independent work.", "Independent work."), visible);
        assertEquals(3, requests.size());
        String resumed = requests.getLast().toString();
        assertTrue(resumed.contains("Follow the independent plan") && resumed.contains("Independent work."));
        assertFalse(resumed.contains("stale-call") || resumed.contains("private coordinates")
                || resumed.contains("private-thinking") || resumed.contains("private-data")
                || resumed.contains("Private report"));
        assertFalse(loop.busy());
    }

    @Test
    void revocationCancelsTheLiveRequestAndContinuesTheQueuedInstructionWithoutReportingFailure() {
        var pending = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var visible = new ArrayList<String>();
        var failures = new ArrayList<String>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return requests.size() == 1 ? pending : CompletableFuture.completedFuture(reply("Checking the gate."));
        }, (name, args) -> {
            throw new AssertionError("There must be no tool dispatch");
        }, visible::add, failures::add);
        loop.verificationInput(1, "stage", "private-ticket");
        loop.submit(List.of(message(1, "Private report: closed road")));
        loop.submit(List.of(message(2, "Inspect the gate instead")));
        loop.redactVerification("stage");

        assertTrue(pending.isCancelled());
        assertEquals(2, requests.size());
        String resumed = requests.getLast().toString();
        assertFalse(resumed.contains("Private report"));
        assertTrue(resumed.contains("Inspect the gate instead"));
        assertEquals(List.of("Checking the gate."), visible);
        assertTrue(failures.isEmpty());
        assertFalse(loop.busy());
    }

    @Test
    void inFlightToolCallsFromRevokedVerificationNeverExecuteOrReenterHistory() {
        var cancellations = new AtomicInteger();
        var pending = new CompletableFuture<JsonObject>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancellations.incrementAndGet();
                return false;
            }
        };
        var requests = new ArrayList<JsonArray>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return requests.size() == 1 ? pending : CompletableFuture.completedFuture(reply("Current work."));
        }, (name, args) -> {
            throw new AssertionError("A tool call derived from revoked evidence ran");
        }, ignored -> {
        }, failure -> {
            throw new AssertionError(failure);
        });
        loop.restore(List.of(new ConversationStore.Message("Player", "Archived work", true, "")), List.of());

        loop.verificationInput(1, "stage", "ticket");
        loop.submit(List.of(message(1, "Revoked evidence")));
        loop.redactVerification("stage");
        assertEquals(1, cancellations.get());
        assertFalse(loop.busy());
        pending.complete(replyWithTool("Old response.", "revoked-call", "atelier_build", "{}"));
        assertEquals(1, requests.size());
        assertFalse(loop.busy());

        loop.submit(List.of(message(2, "Check the current scope")));
        String continued = requests.getLast().toString();
        assertFalse(continued.contains("revoked-call") || continued.contains("Old response.")
                || continued.contains("Revoked evidence"));
        assertTrue(continued.contains("Check the current scope"));
    }

    @Test
    void aRevokedVerificationPageCompletingAfterInterruptDoesNotReenterHistory() {
        var requests = new ArrayList<JsonArray>();
        var pending = new CompletableFuture<JsonObject>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return CompletableFuture.completedFuture(requests.size() == 1
                    ? replyWithTool("", "repair-call", "atelier_action",
                            "{\"op\":\"repair_page\",\"ticket\":\"old-ticket\"}")
                    : reply("Acknowledged."));
        }, (name, args) -> pending, ignored -> {
        }, failure -> {
            throw new AssertionError(failure);
        });

        loop.verificationInput(1, "interrupted-stage", "old-ticket");
        loop.submit(List.of(message(1, "Revoked report")));
        loop.interrupt();
        loop.redactVerification("interrupted-stage");
        pending.complete(toolResult("hidden coordinates from a late page"));
        loop.submit(List.of(message(2, "Continue the authorized work")));

        String after = requests.getLast().toString();
        assertFalse(after.contains("hidden coordinates") || after.contains("Revoked report"));
        assertTrue(after.contains("Continue the authorized work"));
    }

    @Test
    void interruptedToolReceiptsStayPairedAndLateActionIsNotDispatchedAgain() {
        CompletableFuture<JsonObject> pending = new CompletableFuture<>();
        List<JsonArray> requests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
            return CompletableFuture.completedFuture(requests.size() == 1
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
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
            return CompletableFuture.completedFuture(requests.size() == 1 ? replyWithTools() : reply("Done"));
        }, (name, args) -> name.equals("first")
                ? CompletableFuture.completedFuture(toolResult("action: kept-action", "kept-image"))
                : second,
                ignored -> {
                }, ignored -> {
                });

        loop.submit(List.of(message(1, "Build")));
        loop.submit(List.of(message(2, "Keep building")));
        loop.interrupt();
        loop.resumeQueued();
        assertEquals(1, requests.size());
        loop.submit(List.of(message(3, "What happened?")));
        var history = requests.getLast();
        assertEquals("call-first", history.get(3).getAsJsonObject().get("tool_call_id").getAsString());
        assertTrue(history.get(3).getAsJsonObject().get("content").getAsString().contains("kept-action"));
        var pending = history.get(4).getAsJsonObject();
        assertEquals("call-second", pending.get("tool_call_id").getAsString());
        assertTrue(pending.get("content").getAsString().contains("unknown"));
        assertTrue(history.get(5).getAsJsonObject().getAsJsonArray("content").toString().contains("kept-image"));
        assertUserText(history.get(6).getAsJsonObject(), "What happened?");
        assertFalse(history.toString().contains("Keep building"));

        second.complete(toolResult("action: late-action", "late-image"));
        assertEquals(2, requests.size());
        assertTrue(pending.get("content").getAsString().contains("unknown"));
        loop.submit(List.of(message(4, "Check the results")));
        var continued = requests.getLast();
        assertTrue(continued.get(4).getAsJsonObject().get("content").getAsString().contains("late-action"));
        assertEquals(history.get(5), continued.get(5));
        assertFalse(continued.toString().contains("late-image"));
    }

    @Test
    void keepsCompleteImageGroupsAndAllToolTextWhenTheyFit() {
        var last = new AtomicReference<JsonArray>();
        var count = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            last.set(messages);
            int n = count.getAndIncrement();
            return CompletableFuture.completedFuture(n < 3
                    ? replyWithTool("", "capture-" + n, "capture", "{}")
                    : reply("Done"));
        }, (name, args) -> {
            int n = count.get();
            return CompletableFuture.completedFuture(toolResult("capture text " + n, "image" + n));
        }, ignored -> {
        }, ignored -> {
        });

        loop.submit(List.of(message(1, "Capture")));
        String finalHistory = last.get().toString();
        assertTrue(finalHistory.contains("base64,image1"));
        assertTrue(finalHistory.contains("base64,image2"));
        assertTrue(finalHistory.contains("base64,image3"));
        assertTrue(finalHistory.contains("capture text 1"));
        assertTrue(finalHistory.contains("capture text 2"));
        assertTrue(finalHistory.contains("capture text 3"));
    }

    @Test
    void ignoresLateModelReplyWhenTheApiCannotCancelItsRequest() {
        var staleReply = uncancellableReply();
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
                "https://api.example.invalid/v1?api-version=1&api%2Dkey=secret",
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
            requests.add(messages);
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
    void onlyFreshPlayerInputResumesToolsAfterTheProviderFails() {
        var first = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var transitions = new ArrayList<String>();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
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

        loop.resumeQueued();
        assertEquals(List.of("player input", "stop"), transitions);
        assertEquals(1, requests.size());
        assertFalse(loop.busy());

        loop.submit(List.of(message(3, "Inspect the foundations instead")));
        assertEquals(List.of("player input", "stop", "player input", "tool"), transitions);
        assertEquals(3, requests.size());
        assertUserText(requests.get(1).get(1).getAsJsonObject(), "Build the bridge");
        assertUserText(requests.get(1).get(2).getAsJsonObject(), "Inspect the foundations instead");
        assertFalse(requests.get(1).toString().contains("Keep the existing entrance"));
        assertFalse(loop.busy());
    }

    @Test
    void aWithdrawnCorrectionDoesNotInterruptReasoningOrToolCompletion() {
        var initial = new CompletableFuture<JsonObject>();
        var tool = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var delivered = new ArrayList<Long>();
        var invoked = new ArrayList<String>();
        var loop = new AgentLoop(Runnable::run, history -> {
            requests.add(history);
            return requests.size() == 1 ? initial : CompletableFuture.completedFuture(reply("Done"));
        }, (name, args) -> {
            invoked.add(name);
            return tool;
        }, ignored -> {
        }, failure -> {
            throw new AssertionError(failure);
        }, accepted -> accepted.forEach(entry -> delivered.add(entry.id())));

        loop.submit(List.of(message(1, "Inspect the bridge")));
        loop.verificationInput(2, "stage", "ticket");
        loop.submit(List.of(message(2, "private report")));
        assertNull(loop.appendQueued(2, "player text", null));
        assertTrue(loop.withdraw(2));
        loop.submit(List.of(message(3, "withdraw while reasoning")));
        assertTrue(loop.withdraw(3));
        initial.complete(replyWithTool("", "survey", "survey", "{}"));
        assertEquals(List.of("survey"), invoked);
        assertEquals(1, requests.size());

        loop.submit(List.of(message(4, "withdraw during survey")));
        assertTrue(loop.withdraw(4));
        tool.complete(toolResult("survey result"));
        assertEquals(List.of(1L), delivered);
        assertEquals(2, requests.size());
        var continued = requests.getLast();
        assertUserText(continued.get(1).getAsJsonObject(), "Inspect the bridge");
        assertEquals("survey", continued.get(3).getAsJsonObject().get("tool_call_id").getAsString());
        String serialized = continued.toString();
        assertFalse(serialized.contains("private report") || serialized.contains("withdraw"));
        assertFalse(loop.busy());
    }

    @Test
    void interruptDoesNotResurrectWithdrawnInputOrBlockTheNextSubmission() {
        var first = new CompletableFuture<JsonObject>();
        var requests = new ArrayList<JsonArray>();
        var started = new AtomicInteger();
        var loop = new AgentLoop(Runnable::run, messages -> {
            requests.add(messages);
            return requests.size() == 1 ? first : CompletableFuture.completedFuture(reply("Continuing"));
        }, (name, args) -> CompletableFuture.completedFuture(toolResult("unexpected")),
                ignored -> {
                }, ignored -> {
                }, messages -> started.incrementAndGet());
        loop.submit(List.of(message(1, "Build the first part")));
        loop.submit(List.of(message(2, "Use the north entrance")));
        assertTrue(loop.withdraw(2));

        loop.interrupt();
        assertTrue(first.isCancelled());
        loop.resumeQueued();
        assertEquals(1, requests.size(), "Cancelling the connection must not restart queued work");

        loop.submit(List.of(message(3, "Inspect the result")));
        assertNull(loop.appendQueued(2, "Use the south entrance", null));
        assertFalse(loop.withdraw(2));

        assertEquals(2, requests.size());
        assertEquals(2, started.get());
        var resumed = requests.getLast();
        assertUserText(resumed.get(1).getAsJsonObject(), "Build the first part");
        assertUserText(resumed.asList().getLast().getAsJsonObject(), "Inspect the result");
        assertFalse(resumed.toString().contains("entrance"));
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
    void budgetsLiveVerificationPagesBeforeSendingAndCompactsOnlyTheirPublicRecords() {
        var pages = new VerificationPages(4700, false);
        pages.start();

        assertEquals(2, pages.requests.size());
        assertTrue(pages.requests.getLast().toString().contains("private-report"));
        assertTrue(pages.requests.getLast().toString().contains("private-page-1"));
        assertPublicPageSummary(pages);
        pages.loop.submit(List.of(message(2, "withdraw during compaction")));
        assertTrue(pages.loop.withdraw(2));
        pages.summary.complete(reply("Earlier work noted."));

        assertEquals(1, pages.compacted);
        assertEquals(3, pages.requests.size());
        String resumed = pages.requests.getLast().toString();
        assertTrue(resumed.contains("private-report") && resumed.contains("private-page-2"));
        assertTrue(resumed.contains("Earlier work noted."));
        assertFalse(resumed.contains("withdraw during compaction"));
        assertFalse(resumed.contains("private-page-1") || resumed.contains("\"tool_call_id\":\"page-1\""));
        assertTrue(resumed.contains("\"tool_call_id\":\"page-2\""));
        assertEquals(List.of("Continuing."), pages.visible);
        assertTrue(pages.failures.isEmpty());
    }

    @Test
    void revocationDuringCompactionDiscardsTheSummaryAndContinuesWithNewAuthorization() {
        var pages = new VerificationPages(4700, false);
        pages.start();
        assertPublicPageSummary(pages);

        pages.loop.redactVerification("stage");
        pages.loop.verificationInput(2, "stage", "fresh-ticket");
        pages.loop.submit(List.of(message(2, "Fresh authorized scope"), message(3, "Preserve the entrance")));
        pages.summary.complete(reply("Stale summary: private-coordinates (901, 72, 18)."));

        assertEquals(0, pages.compacted);
        assertEquals(3, pages.requests.size());
        assertEquals(1, pages.summaries.size());
        String resumed = pages.requests.getLast().toString();
        assertFalse(resumed.contains("private-") || resumed.contains("Stale summary"));
        assertTrue(resumed.contains("\"tool_call_id\":\"page-1\""));
        assertTrue(resumed.contains("\"tool_call_id\":\"page-2\""));
        assertTrue(resumed.contains("Fresh authorized scope") && resumed.contains("Preserve the entrance"));
        assertEquals(List.of("Continuing."), pages.visible);
        assertTrue(pages.failures.isEmpty());
    }

    @Test
    void interruptAfterRevocationDoesNotRestartACompactionOrAcceptItsLateAnswer() {
        var pages = new VerificationPages(4700, false);
        pages.start();
        assertPublicPageSummary(pages);
        pages.loop.redactVerification("stage");
        pages.loop.interrupt();
        assertEquals(2, pages.requests.size());
        assertFalse(pages.loop.busy());
        pages.loop.submit(List.of(message(2, "Check the gate instead")));
        pages.summary.complete(reply("Late summary about private-coordinates."));

        assertEquals(0, pages.compacted);
        assertEquals(3, pages.requests.size());
        assertEquals(1, pages.summaries.size());
        String resumed = pages.requests.getLast().toString();
        assertTrue(resumed.contains("Check the gate instead"));
        assertFalse(resumed.contains("private-") || resumed.contains("Late summary"));
        assertEquals(List.of("Continuing."), pages.visible);
        assertTrue(pages.failures.isEmpty());
    }

    @Test
    void recoversFromActualVerificationOverflowWithoutRepeatingAnOversizedRequest() {
        for (boolean rejectSummary : new boolean[]{false, true}) {
            var pages = new VerificationPages(12_000, true);
            pages.start();

            assertEquals(3, pages.requests.size());
            var rejected = pages.requests.getLast();
            assertTrue(rejected.toString().contains("private-report"));
            assertTrue(rejected.toString().contains("private-page-1"));
            assertTrue(rejected.toString().contains("private-page-2"));
            assertPublicPageSummary(pages);
            if (rejectSummary) {
                pages.summary.completeExceptionally(VerificationPages.overflow());
                assertEquals(0, pages.compacted);
                assertEquals(3, pages.requests.size());
                assertEquals(List.of("context_length_exceeded"), pages.failures);
            } else {
                pages.summary.complete(reply("Keep the earlier progress."));
                assertEquals(1, pages.compacted);
                assertEquals(4, pages.requests.size());
                var resumed = pages.requests.getLast();
                assertTrue(ContextWindow.size(resumed, pages, ModelConnection.Purpose.TURN) < ContextWindow
                        .size(rejected, pages, ModelConnection.Purpose.TURN));
                assertTrue(resumed.toString().contains("private-page-2"));
                assertFalse(resumed.toString().contains("private-page-1"));
                assertTrue(pages.failures.isEmpty());
            }
            assertEquals(1, pages.summaries.size());
            assertFalse(pages.loop.busy());
        }
    }

    @Test
    void recoveryBudgetsFromTheRejectedLiveInputRatherThanItsShorterPublicRecord() {
        int base = VerificationPages.systemCost(new SmallWindow());
        int archiveCost = Math.max(2 * base + 700, base + 3200);
        try (var pages = new VerificationPages(archiveCost + 12_000, true)) {
            pages.loop.restore(List.of(new ConversationStore.Message("Agent",
                    "Earlier independent work " + "d".repeat(3 * archiveCost), false, "")), List.of());

            pages.start();

            assertEquals(3, pages.requests.size());
            assertEquals(1, pages.summaries.size());
            String summaryInput = pages.summaries.getFirst().toString();
            assertTrue(summaryInput.contains("Earlier independent work"));
            assertFalse(summaryInput.contains("private-"));
            pages.summary.complete(reply("The independent work is recorded."));

            assertEquals(4, pages.requests.size());
            String resumed = pages.requests.getLast().toString();
            assertTrue(resumed.contains("The independent work is recorded."));
            assertTrue(resumed.contains("private-page-1") && resumed.contains("private-page-2"));
            assertTrue(pages.failures.isEmpty());
        }
    }

    private static void assertPublicPageSummary(VerificationPages pages) {
        assertEquals(1, pages.summaries.size());
        String input = pages.summaries.getFirst().toString();
        assertTrue(input.contains("\"tool_call_id\":\"page-1\""));
        assertFalse(input.contains("private-") || input.contains("\"tool_call_id\":\"page-2\""));
    }

    private static final class VerificationPages implements ModelConnection {
        final List<JsonArray> requests = new ArrayList<>();
        final List<JsonArray> summaries = new ArrayList<>();
        final List<String> visible = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        final CompletableFuture<JsonObject> summary = uncancellableReply();
        final AgentLoop loop = new AgentLoop(Runnable::run, this::complete, (name, args) -> {
            int page = args.get("page").getAsInt();
            return CompletableFuture.completedFuture(toolResult("private-page-" + page + " " + "p".repeat(5400)));
        }, visible::add, failures::add);
        final int capacity;
        final boolean rejectThirdRequest;
        int compacted;

        VerificationPages(int room, boolean rejectThirdRequest) {
            capacity = (systemCost(this) + room) * 4 / 3 + 1;
            this.rejectThirdRequest = rejectThirdRequest;
            loop.context(() -> this, () -> compacted++);
        }

        private static int systemCost(ModelConnection provider) {
            var system = new JsonArray();
            system.add(AgentLoop.message("system", BuildingGuidance.INSTRUCTIONS));
            return Math.toIntExact(ContextWindow.size(system, provider, ModelConnection.Purpose.TURN));
        }

        void start() {
            loop.verificationInput(1, "stage", "private-ticket");
            loop.submit(List.of(message(1, "private-report " + "r".repeat(4200))));
        }

        @Override
        public String provider() {
            return "fixture";
        }

        @Override
        public int contextWindow() {
            return capacity;
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            requests.add(history);
            int count = requests.size();
            if (count <= 2) {
                return CompletableFuture.completedFuture(replyWithTool("", "page-" + count, "atelier_action",
                        "{\"op\":\"repair_page\",\"ticket\":\"private-ticket\",\"page\":" + count + "}"));
            }
            if (count == 3 && rejectThirdRequest) {
                return CompletableFuture.failedFuture(overflow());
            }
            assertTrue(count <= 4, "Inference must not resend oversized input");
            return CompletableFuture.completedFuture(reply("Continuing."));
        }

        @Override
        public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
            summaries.add(history);
            assertEquals(1, summaries.size(), "Compaction must not resend the rejected summary input");
            return summary;
        }

        @Override
        public void close() {
        }

        private static ServiceError overflow() {
            return new ServiceError("HTTP 413", "Input is too long");
        }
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
        assertTrue(AgentLoop.retainedReceipt("{\"constructionPaused\":true}"));
        assertFalse(AgentLoop.retainedReceipt("{\"constructionPaused\":false}"));
        assertTrue(AgentLoop.retainedReceipt("{\"awaitingPlayer\":true}"));
        assertTrue(AgentLoop.retainedReceipt("{\"waitingForPlayer\":true,\"question\":4}"));
        assertTrue(AgentLoop.retainedReceipt("{\"agents\":[{\"worker\":4,\"status\":\"waiting\"}]}"));
        assertTrue(AgentLoop.retainedReceipt("{\"worker\":4,\"status\":\"completed\",\"delivery\":\"unknown\"}"));
        assertFalse(AgentLoop.retainedReceipt("{\"worker\":4,\"status\":\"completed\",\"delivery\":\"accepted\"}"));
    }

    @Test
    void keepsLatestDiscoveryAvailableAcrossCompaction() {
        var history = historyAfterSurveys("x".repeat(24_000), false);
        assertTrue(ToolCatalog.direct(history, false).toString().contains("atelier_shape"));
        String text = history.toString();
        assertFalse(text.contains("call-0"));
        assertTrue(text.contains("call-1"));
    }

    @Test
    void compactionBudgetIncludesLiveEvidenceButSummaryDoesNotReceiveIt() {
        for (String summary : List.of("compressed history", "")) {
            var requests = new ArrayList<JsonArray>();
            var failures = new ArrayList<String>();
            var provider = new SmallWindow();
            provider.summary = summary;
            var loop = new AgentLoop(Runnable::run, history -> {
                requests.add(history);
                return CompletableFuture.completedFuture(reply("Noted."));
            }, (name, args) -> {
                throw new AssertionError("Unexpected tool");
            }, ignored -> {
            }, failures::add);
            loop.context(() -> provider, () -> {
            });
            loop.submit(List.of(message(1, "Earlier decision " + "a".repeat(24_000))));
            loop.submit(List.of(message(2, "Earlier design " + "b".repeat(24_000))));
            loop.verificationInput(3, "stage", "ticket");
            loop.submit(List.of(message(3, "Live verification details " + "c".repeat(60_000))));

            assertTrue(provider.summaries > 0);
            assertFalse(provider.summaryInput.toString().contains("Live verification details"));
            if (summary.isEmpty()) {
                assertEquals(List.of("context_compaction_failed"), failures);
                assertEquals(2, requests.size());
            } else {
                assertTrue(failures.isEmpty());
                assertTrue(requests.getLast().toString().contains("Live verification details"));
                assertTrue(requests.getLast().toString().contains(summary));
            }
        }
    }

    @Test
    void classifiesProviderFailuresWithoutDependingOnExactProviderDetail() {
        var failures = new ArrayList<String>();
        var provider = new SmallWindow();
        var loop = new AgentLoop(Runnable::run, history -> CompletableFuture.failedFuture(failures.isEmpty()
                ? new ServiceError("HTTP 400", "context_length_exceeded: requested input exceeded the limit")
                : new ServiceError("HTTP 401", "HTTP 401  authorization must be renewed")),
                (name, args) -> {
                    throw new AssertionError("Unexpected tool");
                }, ignored -> {
                }, failures::add);
        loop.context(() -> provider, () -> {
        });
        loop.submit(List.of(message(1, "Current request")));
        loop.submit(List.of(message(2, "New request")));

        assertEquals(List.of("context_length_exceeded", "HTTP 401"), failures);
        assertFalse(loop.busy());
    }

    private static JsonArray historyAfterSurveys(String padding, boolean firstUnconfirmed) {
        var last = new AtomicReference<JsonArray>();
        var count = new AtomicInteger();
        AgentLoop loop = new AgentLoop(Runnable::run, messages -> {
            last.set(messages);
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
            assertTrue(last.get().toString().contains("compressed history"));
        }
        return last.get();
    }

    private static final class SmallWindow implements ModelConnection {
        int summaries;
        JsonArray summaryInput;
        String summary = "compressed history";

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
            summaryInput = history;
            summaries++;
            return CompletableFuture.completedFuture(reply(summary));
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
                new ConversationStore.Message("plan", "add windows", false, "plan"),
                new ConversationStore.Message("player", "undelivered design revision", true, "undelivered"),
                new ConversationStore.Message("player", "unconfirmed design revision", true, "delivery_unknown")),
                List.of(new TaskPlan.Step("a", "roof", true, "obsolete receipt")));
        assertTrue(requests.isEmpty());
        loop.submit(List.of(message(1, "What was decided?")));
        String history = requests.getFirst().toString();
        assertTrue(history.contains("blue walls"));
        assertTrue(history.contains("add windows"));
        assertTrue(history.contains("roof"));
        assertTrue(history.contains("not authorization"));
        assertFalse(history.contains("obsolete receipt") || history.contains("design revision"));
    }

    private static CompletableFuture<JsonObject> uncancellableReply() {
        return new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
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

    private static JsonObject toolResult(String text, String imageData) {
        var result = toolResult(text);
        var image = new JsonObject();
        image.addProperty("data", imageData);
        image.addProperty("mimeType", "image/png");
        result.getAsJsonArray("content").add(image);
        return result;
    }

    private static void assertUserText(JsonObject message, String expected) {
        assertEquals("user", message.get("role").getAsString());
        JsonObject content = JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
        assertEquals(expected, content.get("text").getAsString());
    }
}
