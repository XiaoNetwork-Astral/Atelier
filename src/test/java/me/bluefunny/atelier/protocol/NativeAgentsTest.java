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
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

class NativeAgentsTest {
    private final McpServer.Peer host = () -> true;
    private final McpServer.Peer other = () -> true;
    private final List<String> asks = new ArrayList<>();
    private final List<String> released = new ArrayList<>();
    private final NativeAgents<String> gate = new NativeAgents<>((agent, ok) -> released.add(agent + ok));

    @Test
    void requiresVerifiedParentAndNativeSpawn() {
        var thread = JsonParser
                .parseString(
                        """
                                {"id":"child","source":{"subAgent":{"thread_spawn":{"depth":1,"parent_thread_id":"lead"}}},"parentThreadId":"lead"}
                                """)
                .getAsJsonObject();
        assertTrue(NativeAgents.directChild(thread, "child", "lead"));
        assertFalse(NativeAgents.directChild(thread, "child", "different"));
        assertFalse(NativeAgents.directChild(thread, "imposter", "lead"));
        thread.addProperty("parentThreadId", "wrong");
        assertFalse(NativeAgents.directChild(thread, "child", "lead"));
        thread.addProperty("source", "cli");
        thread.addProperty("parentThreadId", "lead");
        assertFalse(NativeAgents.directChild(thread, "child", "lead"));
    }

    @Test
    void independentAndSharedPeersMustWaitForLead() {
        var proof = new CompletableFuture<Boolean>();
        var call = gate.request(host, "child", () -> proof, asks::add, 0);
        assertFalse(call.isDone());
        assertTrue(gate.busy());
        assertTrue(gate.pending());
        assertTrue(asks.isEmpty());
        assertNotNull(gate.challenge(host, "child"));
        assertNull(gate.challenge(other, "child"));
        proof.complete(true);
        assertFalse(call.isDone());
        assertSame(call, gate.request(host, "child", () -> proof, asks::add, 0));
        assertTrue(gate.request(other, "child", () -> proof, asks::add, 0).isCompletedExceptionally());

        var next = gate.request(other, "second", () -> proof, asks::add, 0);
        assertEquals(2, asks.size());
        gate.decide(asks.get(1), null, 2);
        assertTrue(next.isCompletedExceptionally());
        gate.decide(asks.getFirst(), () -> "worker", 2);
        assertEquals("worker", call.join());
        assertTrue(gate.busy());
        assertFalse(gate.pending());
        assertThrows(IllegalArgumentException.class, () -> gate.decide(asks.getFirst(), () -> "another", 3));
        gate.end("child", true);
        assertFalse(gate.busy());
        assertEquals(List.of("workertrue"), released);
    }

    @Test
    void timeoutsAndDisconnectCannotBeApprovedAfterwards() {
        var yes = CompletableFuture.completedFuture(true);
        assertTrue(gate.request(host, "fake", () -> CompletableFuture.completedFuture(false), asks::add, 0)
                .isCompletedExceptionally());
        var timed = gate.request(host, "child", () -> yes, asks::add, 0);
        assertEquals(1, asks.size());
        gate.tick(NativeAgents.TIMEOUT_NANOS, a -> true);
        assertTrue(timed.isCompletedExceptionally());
        assertFalse(gate.busy());
        assertThrows(IllegalArgumentException.class, () -> gate.decide(asks.getFirst(), () -> "mistake", 1));

        var proof = new CompletableFuture<Boolean>();
        var call = gate.request(host, "child", () -> proof, asks::add, 0);
        gate.reset();
        proof.complete(true);
        assertTrue(call.isCompletedExceptionally());
        assertEquals(1, asks.size());
    }
}
