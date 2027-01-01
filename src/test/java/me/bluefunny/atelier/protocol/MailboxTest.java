package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

final class MailboxTest {
    @Test
    void appendingRequiresTheTailDestinationSnapshotAndCurrentToolBarrier() {
        var mailbox = new Mailbox();
        var sent = mailbox.submit("sent", null);
        assertEquals(sent, mailbox.pollReady());
        long tool = mailbox.beginTool();
        var context = new JsonObject();
        context.addProperty("private", "old");
        context.addProperty("grant", 1);
        var first = mailbox.submit("first", context, "current");
        var last = mailbox.submit("last", context, "current");

        assertNull(mailbox.appendQueued(sent.id(), "late", null, "current"));
        assertNull(mailbox.appendQueued(first.id(), "not the tail", context, "current"));
        assertNull(mailbox.appendQueued(last.id(), "wrong destination", context, "other"));
        var otherGrant = context.deepCopy();
        otherGrant.addProperty("grant", 2);
        assertNull(mailbox.appendQueued(last.id(), "wrong grant", otherGrant, "current"));
        long laterTool = mailbox.beginTool();
        assertNull(mailbox.appendQueued(last.id(), "different barrier", context, "current"));
        mailbox.finishTool(laterTool);

        mailbox.redact(value -> value.remove("private"));
        assertNull(mailbox.appendQueued(last.id(), "stale snapshot", context, "current"));
        var current = last.context();
        assertEquals("last\n  corrected  ", mailbox.appendQueued(last.id(), "  corrected  ", current, "current"));
        current.addProperty("grant", 3);
        assertNull(mailbox.pollReady());
        mailbox.finishTool(tool);
        var ready = mailbox.takeReady();
        assertEquals(List.of(first, new Mailbox.Message(last.id(), "last\n  corrected  ", last.context())), ready);
        assertFalse(ready.getLast().context().has("private"));
        assertEquals(1, ready.getLast().context().get("grant").getAsInt());
    }

    @Test
    void appendCountsUtf16UnitsIncludingTheNewlineAndLeavesOverflowUnchanged() {
        var mailbox = new Mailbox();
        String original = "\uD83C\uDF09".repeat(4095);
        var queued = mailbox.submit(original, null);
        String merged = original + "\nx";
        assertEquals(merged, mailbox.appendQueued(queued.id(), "x", null, null));
        assertNull(mailbox.appendQueued(queued.id(), "y", null, null));
        assertEquals(merged, mailbox.pollReady().text());
    }

    @Test
    void withdrawingOrDiscardingMessagesDoesNotBlockOrChangeTheOtherEntries() {
        var mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        var withdrawn = mailbox.submit("withdraw", null, "current");
        var kept = mailbox.submit("keep", null, "current");
        var discarded = mailbox.submit("old endpoint", null, "old");
        assertTrue(mailbox.withdraw(withdrawn.id()));
        assertFalse(mailbox.withdraw(withdrawn.id()));
        assertEquals(List.of(discarded), mailbox.discard("old"));
        assertNull(mailbox.appendQueued(withdrawn.id(), "late", null, "current"));
        assertNull(mailbox.appendQueued(discarded.id(), "late", null, "old"));
        assertNull(mailbox.pollReady());

        mailbox.finishTool(tool);
        assertEquals(List.of(kept), mailbox.takeReady());
        assertFalse(mailbox.withdraw(kept.id()));
    }

    @Test
    void anAgentRequestIsNotAnAppendTargetEvenWhenItIsTheOnlyPendingMessage() {
        var mailbox = new Mailbox();
        var question = mailbox.submitAgentRequest("decide", null, "current");
        assertNull(mailbox.appendQueued(question.id(), "player text", null, "current"));
        assertEquals(question, mailbox.pollReady());
    }

    @Test
    void aChildQuestionCanReachTheLeadWhileWaitingForThatChild() {
        var mailbox = new Mailbox();
        long waiting = mailbox.beginTool();
        var instruction = mailbox.submit("new instruction", null, "current");
        var ask = mailbox.submitAgentRequest("decide", null, "current");
        assertEquals(ask, mailbox.pollReady());
        assertEquals(1, mailbox.pending());
        assertTrue(mailbox.takeReady().isEmpty());
        mailbox.finishTool(waiting);
        assertEquals(instruction, mailbox.pollReady());
    }

    @Test
    void failedPushKeepsMessageAndFollowingOnesForTheNextTool() {
        var mailbox = new Mailbox();
        var first = mailbox.submit("delivered", null);
        var second = mailbox.submit("queued", null);
        var third = mailbox.submit("later", null);
        assertEquals(List.of(first), mailbox.takeReadyIf(message -> message != second));
        assertEquals(List.of(second, third), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());
    }

    @Test
    void idleMessagesAreImmediatelyReadyAndConsumedOnlyOnce() {
        Mailbox mailbox = new Mailbox();
        Mailbox.Message message = mailbox.submit("inspect bridge", new JsonObject());

        assertEquals(1, mailbox.pending());
        assertEquals(List.of(message), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());
        assertEquals(0, mailbox.pending());
    }

    @Test
    void switchingDestinationKeepsOfflineAndSelectedThreadMessagesOnly() {
        var mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        var previous = mailbox.submit("old thread", null, "old");
        var offline = mailbox.submit("offline", null);
        var same = mailbox.submit("already addressed to the selected thread", null, "new");

        assertEquals(List.of(previous), mailbox.select("new"));
        assertTrue(mailbox.takeReady().isEmpty());
        mailbox.finishTools();
        mailbox.finishTool(tool);
        assertEquals(List.of(offline, same), mailbox.takeReady());
    }

    @Test
    void retiringAPeerDoesNotDiscardOfflineMessages() {
        var mailbox = new Mailbox();
        var previous = mailbox.submit("first peer", null, "peer");
        var offline = mailbox.submit("waiting for a connection", null);

        assertEquals(List.of(previous), mailbox.discard("peer"));
        assertEquals(List.of(), mailbox.select("next"));
        assertEquals(List.of(offline), mailbox.takeReady());
    }

    @Test
    void eachMessageWaitsOnlyForToolsRunningWhenItWasSubmitted() {
        Mailbox mailbox = new Mailbox();
        long firstTool = mailbox.beginTool();
        Mailbox.Message first = mailbox.submit("first", new JsonObject());
        long secondTool = mailbox.beginTool();
        Mailbox.Message second = mailbox.submit("second", new JsonObject());

        mailbox.finishTool(firstTool);
        Mailbox.Message third = mailbox.submit("third", new JsonObject());
        long laterTool = mailbox.beginTool();

        assertEquals(List.of(first), mailbox.takeReady());
        mailbox.finishTool(laterTool);
        assertTrue(mailbox.takeReady().isEmpty());
        mailbox.finishTool(secondTool);
        assertEquals(List.of(second, third), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());
        assertEquals(0, mailbox.pending());
    }

    @Test
    void finishingUnknownOrAlreadyFinishedToolsDoesNotChangeTheQueue() {
        Mailbox mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        Mailbox.Message waiting = mailbox.submit("waiting", new JsonObject());

        mailbox.finishTool(tool + 100);
        mailbox.finishTool(tool);
        mailbox.finishTool(tool);
        assertEquals(List.of(waiting), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());
    }

    @Test
    void immediateSendCannotFrontRunAnUnrelatedReceiptOrReleaseAnInternalContinuation() {
        var mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        var first = mailbox.submit("one", null, "active");
        var internal = mailbox.submit("check", null, "active");
        var later = mailbox.submit("later", null, "active");
        var player = Set.of(first.id(), later.id());
        assertFalse(mailbox.canExpedite("former", player));
        mailbox.expedite("former", player);
        assertNull(mailbox.pollReady());
        var agent = mailbox.submitAgentRequest("child", null, "active");
        assertFalse(mailbox.canExpedite("active", player));
        assertEquals(agent, mailbox.pollReady());
        assertTrue(mailbox.canExpedite("active", player));
        mailbox.expedite("active", player);
        assertEquals(List.of(first), mailbox.takeReady());
        assertTrue(mailbox.executing());
        assertFalse(mailbox.canExpedite("active", player));
        mailbox.expedite("active", player);
        assertTrue(mailbox.takeReady().isEmpty());
        mailbox.finishTool(tool);
        assertEquals(List.of(internal, later), mailbox.takeReady());
    }

    @Test
    void pushExpeditedCommitsOnlyTheAcceptedPrefixAndDoesNotReleaseRejectedBarriers() {
        var mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        var first = mailbox.submit("accepted", null, "active");
        var second = mailbox.submit("original text", null, "active");
        var later = mailbox.submit("later", null, "active");
        var player = Set.of(first.id(), second.id(), later.id());
        var offered = new ArrayList<Mailbox.Message>();

        assertFalse(mailbox.pushExpedited("active", player, message -> false));
        assertNull(mailbox.pollReady());
        assertTrue(mailbox.pushExpedited("active", player, message -> {
            offered.add(message);
            return message.id() == first.id();
        }));
        assertEquals(List.of(first, second), offered);
        assertTrue(mailbox.executing());
        assertFalse(mailbox.withdraw(first.id()));
        assertTrue(mailbox.takeReady().isEmpty());
        assertTrue(mailbox.withdraw(later.id()));
        assertEquals("original text\nrevised", mailbox.appendQueued(second.id(), "revised", null, "active"));
        mailbox.finishTool(tool);
        assertEquals("original text\nrevised", mailbox.pollReady().text());
        assertTrue(mailbox.takeReady().isEmpty());
    }

    @Test
    void expediteMakesOnlyAlreadySubmittedMessagesReadyAndPreservesOrder() {
        Mailbox mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        Mailbox.Message first = mailbox.submit("first", new JsonObject());
        Mailbox.Message second = mailbox.submit("second", new JsonObject());

        mailbox.expedite(null, Set.of(first.id(), second.id()));
        Mailbox.Message submittedAfterSend = mailbox.submit("after send", new JsonObject());
        assertEquals(3, mailbox.pending());
        assertEquals(List.of(first, second), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());

        mailbox.finishTool(tool);
        assertEquals(List.of(submittedAfterSend), mailbox.takeReady());
        assertEquals(0, mailbox.pending());
    }

    @Test
    void clearStartsANewGenerationAndOldToolCompletionCannotReleaseNewMessages() {
        Mailbox mailbox = new Mailbox();
        long oldTool = mailbox.beginTool();
        Mailbox.Message oldMessage = mailbox.submit("old task", new JsonObject());
        mailbox.clear();

        long newTool = mailbox.beginTool();
        assertNotEquals(oldTool, newTool);
        Mailbox.Message current = mailbox.submit("new task", new JsonObject());
        assertNotEquals(oldMessage.id(), current.id());
        mailbox.finishTool(oldTool);
        assertTrue(mailbox.takeReady().isEmpty());
        assertEquals(1, mailbox.pending());

        mailbox.finishTool(newTool);
        assertEquals(List.of(current), mailbox.takeReady());
    }

    @Test
    void contextIsDeepCopiedAtSubmissionAndWhenReadFromTheReturnedMessage() {
        Mailbox mailbox = new Mailbox();
        JsonObject context = new JsonObject();
        JsonObject selection = new JsonObject();
        selection.addProperty("x", 12);
        context.add("selection", selection);
        Mailbox.Message returned = mailbox.submit("use this point", context);

        selection.addProperty("x", 99);
        returned.context().getAsJsonObject("selection").addProperty("x", 88);
        Mailbox.Message delivered = mailbox.takeReady().getFirst();

        assertEquals(12, delivered.context().getAsJsonObject("selection").get("x").getAsInt());
        context.addProperty("later", true);
        assertFalse(delivered.context().has("later"));
    }

    @Test
    void concurrentToolCompletionsReleaseOneMessageExactlyOnce() throws Exception {
        Mailbox mailbox = new Mailbox();
        long firstTool = mailbox.beginTool();
        long secondTool = mailbox.beginTool();
        Mailbox.Message message = mailbox.submit("continue", new JsonObject());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<?> first = executor.submit(() -> finishAfter(start, mailbox, firstTool));
            Future<?> second = executor.submit(() -> finishAfter(start, mailbox, secondTool));
            start.countDown();
            first.get(2, TimeUnit.SECONDS);
            second.get(2, TimeUnit.SECONDS);

            assertEquals(List.of(message), mailbox.takeReady());
            assertTrue(mailbox.takeReady().isEmpty());
            assertEquals(0, mailbox.pending());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static void finishAfter(CountDownLatch start, Mailbox mailbox, long tool) {
        try {
            if (!start.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("Tool completion did not start.");
            }

            mailbox.finishTool(tool);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Tool completion was interrupted.", interrupted);
        }
    }
}
