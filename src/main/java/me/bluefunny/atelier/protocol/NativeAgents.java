package me.bluefunny.atelier.protocol;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;

/** Per lead, confined to the game thread. Tool arguments never identify a caller. */
public final class NativeAgents<A> {
    public static final long TIMEOUT_NANOS = 30_000_000_000L;
    private static final String DENIED = "Atelier access not granted. Return the task to the verified lead.";
    private final Map<String, Entry<A>> entries = new HashMap<>();
    private final BiConsumer<A, Boolean> release;

    private static final class Entry<A> {
        final McpServer.Peer peer;
        final String thread;
        final String request = UUID.randomUUID().toString();
        final long since;
        final CompletableFuture<A> decision = new CompletableFuture<>();
        boolean offered;
        A worker;

        Entry(McpServer.Peer peer, String thread, long now) {
            this.peer = peer;
            this.thread = thread;
            since = now;
        }
    }

    public NativeAgents(BiConsumer<A, Boolean> release) {
        this.release = release;
    }

    public static boolean directChild(JsonObject thread, String id, String lead) {
        if (thread == null || id.isBlank() || lead.isBlank() || id.equals(lead)
                || !id.equals(Values.text(thread, "id", ""))) {
            return false;
        }

        var source = child(child(child(thread, "source"), "subAgent"), "thread_spawn");
        return lead.equals(Values.text(source, "parent_thread_id", ""))
                && lead.equals(Values.text(thread, "parentThreadId", lead))
                && source.has("depth") && source.get("depth").getAsInt() == 1;
    }

    private static JsonObject child(JsonObject root, String key) {
        return root.has(key) && root.get(key).isJsonObject() ? root.getAsJsonObject(key) : new JsonObject();
    }

    public CompletableFuture<A> request(McpServer.Peer peer, String thread,
            Supplier<CompletableFuture<Boolean>> proof,
            Predicate<String> ask, long now) {
        if (!peer.isOpen() || thread.isBlank()) {
            return denied();
        }

        var old = entries.get(thread);
        if (old != null) {
            return old.peer == peer ? old.decision : denied();
        }
        if (entries.size() >= 64 || entries.values().stream().filter(e -> !e.decision.isDone()).count() >= 4) {
            return denied();
        }

        var entry = new Entry<A>(peer, thread, now);
        entries.put(thread, entry);
        try {
            proof.get().whenComplete((verified, error) -> {
                if (entries.get(thread) != entry || entry.decision.isDone()) {
                    return;
                }
                if (error == null && Boolean.TRUE.equals(verified) && peer.isOpen()) {
                    entry.offered = true;

                    try {
                        if (ask.test(entry.request)) {
                            return;
                        }
                    } catch (RuntimeException ignored) {
                        // A disconnected or busy lead cannot authorize a worker.
                    }
                }
                reject(entry);
            });
        } catch (RuntimeException e) {
            reject(entry);
        }

        return entry.decision;
    }

    public A decide(String request, Supplier<A> assignment, long now) {
        var current = entries.values().stream().filter(e -> e.request.equals(request) && e.offered
                && !e.decision.isDone() && e.peer.isOpen() && now - e.since < TIMEOUT_NANOS)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown or expired child request"));
        if (assignment == null) {
            reject(current);
            return null;
        }

        current.worker = Objects.requireNonNull(assignment.get());
        current.decision.complete(current.worker);
        return current.worker;
    }

    public String challenge(McpServer.Peer peer, String thread) {
        return probing(peer, thread) ? entries.get(thread).request : null;
    }

    public boolean probing(McpServer.Peer peer, String thread) {
        var entry = entries.get(thread);
        return entry != null && entry.peer == peer && !entry.offered && !entry.decision.isDone();
    }

    public boolean pending() {
        return entries.values().stream().anyMatch(e -> !e.decision.isDone());
    }

    public boolean busy() {
        return entries.values().stream().anyMatch(e -> e.worker != null || !e.decision.isDone());
    }

    public void tick(long now, Predicate<A> active) {
        for (var e : List.copyOf(entries.values())) {
            if (!e.peer.isOpen() || e.worker != null && !active.test(e.worker)
                    || e.worker == null && now - e.since >= TIMEOUT_NANOS) {
                end(e.thread, false);
            }
        }
    }

    public void end(String thread, boolean success) {
        var entry = entries.remove(thread);
        if (entry == null) {
            return;
        }
        if (entry.worker != null) {
            release.accept(entry.worker, success);
        } else {
            reject(entry);
        }
    }

    public void reset() {
        for (var thread : List.copyOf(entries.keySet())) {
            end(thread, false);
        }
    }

    private static <A> CompletableFuture<A> denied() {
        return CompletableFuture.failedFuture(new IllegalStateException(DENIED));
    }

    private void reject(Entry<A> e) {
        e.decision.completeExceptionally(new IllegalStateException(DENIED));
    }
}
