package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;

class NativeAgentsTest {
    private final McpServer.Peer host = () -> true;
    private final McpServer.Peer other = () -> true;
    private final List<String> asks = new ArrayList<>();
    private final List<String> released = new ArrayList<>();
    private long now;
    private final NativeAgents<String> gate = new NativeAgents<>((agent, ok) -> released.add(agent + ok), () -> now);

    private static JsonObject link(String id, String parent, int depth) {
        var spawn = new JsonObject();
        spawn.addProperty("depth", depth);
        spawn.addProperty("parent_thread_id", parent);
        var agent = new JsonObject();
        agent.add("thread_spawn", spawn);
        var source = new JsonObject();
        source.add("subAgent", agent);
        var thread = new JsonObject();
        thread.addProperty("id", id);
        thread.add("source", source);
        thread.addProperty("parentThreadId", parent);
        return thread;
    }

    private static CompletableFuture<List<String>> verify(Map<String, JsonObject> threads, int limit) {
        return NativeAgents.parents("child", "lead", limit, id -> CompletableFuture.completedFuture(threads.get(id)));
    }

    @Test
    void requiresEveryLinkToMatchIdsAndAbsoluteDepth() {
        var parent = link("parent", "lead", 1);
        var child = link("child", "parent", 2);
        var pair = Map.of("child", child, "parent", parent);
        assertEquals(List.of("parent"), verify(pair, 2).join());
        assertTrue(verify(pair, 1).isCompletedExceptionally());
        assertTrue(verify(Map.of("child", child), 2).isCompletedExceptionally());
        assertTrue(verify(Map.of("child", link("child", "lead", 2)), 2).isCompletedExceptionally());
        assertTrue(verify(Map.of("child", link("other", "lead", 1)), 1).isCompletedExceptionally());
        assertTrue(verify(Map.of("child", child, "parent", link("parent", "child", 1)), 2)
                .isCompletedExceptionally());
        parent.addProperty("parentThreadId", "wrong");
        assertTrue(verify(pair, 2).isCompletedExceptionally());
        parent.addProperty("parentThreadId", "lead");
        parent.addProperty("source", "cli");
        assertTrue(verify(pair, 2).isCompletedExceptionally());
    }

    private CompletableFuture<Boolean> ask(String request, NativeAgents.Assignment<String> scope) {
        asks.add(request);
        return CompletableFuture.completedFuture(true);
    }

    @Test
    void usesConfiguredCapacityAndRevokesNestedGrantsWithTheirParent() {
        var yes = CompletableFuture.completedFuture(List.<String>of());
        assertTrue(gate.request(host, "off", 0, 2, () -> yes, this::ask, 0).isCompletedExceptionally());
        for (int i = 0; i < 5; i++) {
            assertFalse(gate.request(host, "agent" + i, 5, 2, () -> yes, this::ask, 0).isDone());
        }
        assertTrue(gate.request(host, "full", 5, 2, () -> yes, this::ask, 0).isCompletedExceptionally());
        gate.decide(asks.getFirst(), scope -> "parent", 1);
        var child = gate.request(other, "child", 5, 2, () -> CompletableFuture.completedFuture(List.of("agent0")),
                this::ask, 2);
        gate.decide(asks.getLast(), scope -> {
            assertEquals(2, scope.depth());
            assertEquals("parent", scope.parent());
            return "worker";
        }, 3);
        assertEquals("worker", child.join());
        assertEquals("worker", gate.worker("child"));
        gate.end("agent0", true);
        assertNull(gate.worker("child"));
        assertEquals(List.of("workerfalse", "parenttrue"), released);
    }

    @Test
    void aLateGrandchildCannotSkipItsRetiredParent() {
        var parent = CompletableFuture.completedFuture(List.of("parent"));
        var direct = CompletableFuture.completedFuture(List.<String>of());
        gate.request(host, "parent", 3, 2, () -> direct, this::ask, 0);
        gate.decide(asks.getFirst(), scope -> "read-only", 1);
        gate.end("parent", true);
        assertTrue(gate.request(other, "late", 3, 2, () -> parent, this::ask, 2).isCompletedExceptionally());
        assertEquals(1, asks.size());

        gate.request(host, "parent", 3, 2, () -> direct, this::ask, 3);
        gate.decide(asks.getLast(), scope -> "new grant", 4);
        var retry = gate.request(other, "late", 3, 2, () -> parent, this::ask, 5);
        gate.decide(asks.getLast(), scope -> scope.parent(), 6);
        assertEquals("new grant", retry.join());
    }

    @Test
    void crossingParentLifetimesCannotBroadenTheDelegation() {
        var proof = new CompletableFuture<List<String>>();
        var abandoned = gate.request(host, "child", 4, 2, () -> proof, this::ask, 0);
        gate.end("parent", false);
        proof.complete(List.of("parent"));
        assertTrue(abandoned.isCompletedExceptionally());
        assertTrue(asks.isEmpty());

        var parents = CompletableFuture.completedFuture(List.of("parent"));
        var first = gate.request(host, "child", 4, 2, () -> parents, this::ask, 1);
        gate.decide(asks.getLast(), scope -> "old", 2);
        assertEquals("old", first.join());
        gate.request(other, "parent", 4, 2, () -> CompletableFuture.completedFuture(List.of()), this::ask, 3);
        assertEquals(List.of("oldfalse"), released);
        gate.decide(asks.getLast(), scope -> "narrow", 4);
        var second = gate.request(host, "child", 4, 2, () -> parents, this::ask, 5);
        assertFalse(second.isDone());
        gate.decide(asks.getLast(), scope -> {
            assertEquals("narrow", scope.parent());
            return "new";
        }, 6);
        assertEquals("new", second.join());
    }

    @Test
    void independentAndSharedPeersMustWaitForLead() {
        var proof = new CompletableFuture<List<String>>();
        var call = gate.request(host, "child", 4, 2, () -> proof, this::ask, 0);
        assertFalse(call.isDone());
        assertTrue(gate.busy());
        assertTrue(gate.pending());
        assertTrue(asks.isEmpty());
        assertNotNull(gate.challenge(host, "child"));
        assertNull(gate.challenge(other, "child"));
        proof.complete(List.of());
        assertFalse(call.isDone());
        assertSame(call, gate.request(host, "child", 4, 2, () -> proof, this::ask, 0));
        assertTrue(gate.request(other, "child", 4, 2, () -> proof, this::ask, 0).isCompletedExceptionally());

        var next = gate.request(other, "second", 4, 2, () -> proof, this::ask, 0);
        assertEquals(2, asks.size());
        gate.decide(asks.get(1), null, 2);
        assertTrue(next.isCompletedExceptionally());
        gate.decide(asks.getFirst(), scope -> "worker", 2);
        assertEquals("worker", call.join());
        assertTrue(gate.busy());
        assertFalse(gate.pending());
        assertThrows(IllegalArgumentException.class, () -> gate.decide(asks.getFirst(), scope -> "another", 3));
        gate.end("child", true);
        assertFalse(gate.busy());
        assertEquals(List.of("workertrue"), released);
    }

    @Test
    void decisionWindowBeginsOnlyWhenLeadReceivesTheVerifiedRequest() {
        var proof = new CompletableFuture<List<String>>();
        var delivered = new CompletableFuture<Boolean>();
        var call = gate.request(host, "child", 1, 1, () -> proof, (request, scope) -> {
            asks.add(request);
            return delivered;
        }, now);
        now = NativeAgents.TIMEOUT_NANOS + 1;
        proof.complete(List.of());
        String request = asks.getFirst();
        assertThrows(IllegalArgumentException.class, () -> gate.decide(request, scope -> "worker", now));
        assertNull(gate.worker("child"));
        now += 2 * NativeAgents.TIMEOUT_NANOS;
        gate.tick(now, a -> true);
        assertFalse(call.isDone());
        delivered.complete(true);
        now += NativeAgents.TIMEOUT_NANOS - 1;
        assertEquals("worker", gate.decide(request, scope -> "worker", now));
        assertEquals("worker", call.join());
    }

    @Test
    void latePreparationAndUnconfirmedDeliveryCannotGrantAccess() {
        var proof = new CompletableFuture<List<String>>();
        var call = gate.request(host, "child", 1, 1, () -> proof, this::ask, now);
        now = NativeAgents.PREPARATION_TIMEOUT_NANOS;
        proof.complete(List.of());
        assertTrue(call.isCompletedExceptionally());
        assertTrue(asks.isEmpty());

        var delivery = new CompletableFuture<Boolean>();
        var outstanding = gate.request(host, "next", 1, 1, () -> proof, (request, scope) -> {
            asks.add(request);
            return delivery;
        }, now);
        now += NativeAgents.PREPARATION_TIMEOUT_NANOS;
        gate.tick(now, a -> true);
        delivery.complete(true);
        assertTrue(outstanding.isCompletedExceptionally());
        assertThrows(IllegalArgumentException.class, () -> gate.decide(asks.getFirst(), scope -> "worker", now));
    }

    @Test
    void timeoutsAndDisconnectCannotBeApprovedAfterwards() {
        var yes = CompletableFuture.completedFuture(List.<String>of());
        assertTrue(gate.request(host, "fake", 4, 2, () -> CompletableFuture.failedFuture(
                new IllegalStateException()), this::ask, 0)
                .isCompletedExceptionally());
        var timed = gate.request(host, "child", 4, 2, () -> yes, this::ask, 0);
        assertEquals(1, asks.size());
        gate.tick(NativeAgents.TIMEOUT_NANOS, a -> true);
        assertTrue(timed.isCompletedExceptionally());
        assertFalse(gate.busy());
        assertThrows(IllegalArgumentException.class, () -> gate.decide(asks.getFirst(), scope -> "mistake", 1));

        var proof = new CompletableFuture<List<String>>();
        var call = gate.request(host, "child", 4, 2, () -> proof, this::ask, 0);
        gate.reset();
        proof.complete(List.of());
        assertTrue(call.isCompletedExceptionally());
        assertEquals(1, asks.size());
    }
}
