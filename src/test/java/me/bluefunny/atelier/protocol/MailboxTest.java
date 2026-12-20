package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

final class MailboxTest {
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
    void switchingDestinationKeepsOfflineAndProvisionalMessagesOnly() {
        var mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        var previous = mailbox.submit("old thread", null, "old");
        var offline = mailbox.submit("offline", null);
        var connecting = mailbox.submit("during the selected connection attempt", null, "connecting");
        var same = mailbox.submit("already addressed to the selected thread", null, "new");

        assertEquals(List.of(previous), mailbox.select("new", "connecting"));
        assertTrue(mailbox.takeReady().isEmpty());
        mailbox.finishTools();
        mailbox.finishTool(tool);
        assertEquals(List.of(offline, connecting, same), mailbox.takeReady());
    }

    @Test
    void retiringAPeerDoesNotDiscardOfflineMessages() {
        var mailbox = new Mailbox();
        var previous = mailbox.submit("first peer", null, "peer");
        var offline = mailbox.submit("waiting for a connection", null);

        assertEquals(List.of(previous), mailbox.discard("peer"));
        assertEquals(List.of(), mailbox.select("next", null));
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
    void expediteMakesOnlyAlreadySubmittedMessagesReadyAndPreservesOrder() {
        Mailbox mailbox = new Mailbox();
        long tool = mailbox.beginTool();
        Mailbox.Message first = mailbox.submit("first", new JsonObject());
        Mailbox.Message second = mailbox.submit("second", new JsonObject());

        mailbox.expedite();
        Mailbox.Message submittedAfterEsc = mailbox.submit("after esc", new JsonObject());
        assertEquals(3, mailbox.pending());
        assertEquals(List.of(first, second), mailbox.takeReady());
        assertTrue(mailbox.takeReady().isEmpty());

        mailbox.finishTool(tool);
        assertEquals(List.of(submittedAfterEsc), mailbox.takeReady());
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
