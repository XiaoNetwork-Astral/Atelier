package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;

/** Per lead, confined to the game thread. Tool arguments never identify a caller. */
public final class NativeAgents<A> {
    public static final long TIMEOUT_NANOS = 30_000_000_000L;
    public static final long PREPARATION_TIMEOUT_NANOS = 120_000_000_000L;
    private static final String DENIED = "Atelier access not granted. Return the task to the verified lead.";
    private final Map<String, Entry<A>> entries = new HashMap<>();
    // Remember only that an ancestor needed a grant. Its actual permissions expire with the worker.
    private final Set<String> previouslyAssigned = new HashSet<>();
    private final BiConsumer<A, Boolean> release;
    private final LongSupplier clock;

    private static final class Entry<A> {
        final McpServer.Peer peer;
        final String thread;
        final String request = UUID.randomUUID().toString();
        final long since;
        final CompletableFuture<A> decision = new CompletableFuture<>();
        final Set<String> endedDuringVerification = new HashSet<>();
        List<String> parents = List.of();
        Assignment<A> offered;
        boolean delivered;
        long decisionSince;
        A worker;

        boolean expired(long now) {
            return delivered ? now - decisionSince >= TIMEOUT_NANOS : now - since >= PREPARATION_TIMEOUT_NANOS;
        }

        Entry(McpServer.Peer peer, String thread, long now) {
            this.peer = peer;
            this.thread = thread;
            since = now;
        }
    }

    public NativeAgents(BiConsumer<A, Boolean> release) {
        this(release, System::nanoTime);
    }

    NativeAgents(BiConsumer<A, Boolean> release, LongSupplier clock) {
        this.release = release;
        this.clock = clock;
    }

    public record Assignment<A>(int depth, A parent) {
    }

    // Every link comes from the connected app server, never the tool arguments. The verified lead is
    // the trust boundary and is excluded from the immediate-parent-first list.
    public static CompletableFuture<List<String>> parents(String thread, String lead, int limit,
            Function<String, CompletableFuture<JsonObject>> read) {
        if (thread.isBlank() || lead.isBlank() || thread.equals(lead) || limit < 1) {
            return denied();
        }
        return follow(thread, lead, 0, limit, new ArrayList<>(), read);
    }

    private static CompletableFuture<List<String>> follow(String id, String lead, int expectedDepth, int limit,
            List<String> chain, Function<String, CompletableFuture<JsonObject>> read) {
        chain.add(id);
        return read.apply(id).thenCompose(thread -> {
            if (thread == null || !id.equals(string(thread, "id"))) {
                return denied();
            }
            var source = child(child(child(thread, "source"), "subAgent"), "thread_spawn");
            int depth = Values.integer(source, "depth", 0, 1, limit);
            String parent = string(source, "parent_thread_id");
            if (depth < 1 || expectedDepth > 0 && depth != expectedDepth || parent.isBlank()
                    || chain.contains(parent) || thread.has("parentThreadId") && !parent.equals(string(thread,
                            "parentThreadId"))) {
                return denied();
            }
            if (parent.equals(lead)) {
                return depth == 1
                        ? CompletableFuture.completedFuture(List.copyOf(chain.subList(1, chain.size())))
                        : denied();
            }
            if (depth == 1 || chain.size() >= limit) {
                return denied();
            }
            return follow(parent, lead, depth - 1, limit, chain, read);
        });
    }

    private static String string(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : "";
    }

    private static JsonObject child(JsonObject root, String key) {
        return root.has(key) && root.get(key).isJsonObject() ? root.getAsJsonObject(key) : new JsonObject();
    }

    private Assignment<A> assignment(List<String> parents) {
        A nearest = null;
        for (int i = 0; i < parents.size(); i++) {
            var entry = entries.get(parents.get(i));
            if (entry == null) {
                // Only a parent that has worked exclusively outside the game can be skipped.
                if (previouslyAssigned.contains(parents.get(i))) {
                    throw new IllegalStateException(DENIED);
                }
                continue;
            }
            if (entry.worker == null || !entry.peer.isOpen()
                    || !entry.parents.equals(parents.subList(i + 1, parents.size()))) {
                throw new IllegalStateException(DENIED);
            }
            if (nearest == null) {
                nearest = entry.worker;
            }
        }
        return new Assignment<>(parents.size() + 1, nearest);
    }

    public CompletableFuture<A> request(McpServer.Peer peer, String thread, int available, int depth,
            Supplier<CompletableFuture<List<String>>> proof,
            BiFunction<String, Assignment<A>, CompletableFuture<Boolean>> ask, long now) {
        if (!peer.isOpen() || thread.isBlank() || depth < 1) {
            return denied();
        }
        var old = entries.get(thread);
        if (old != null) {
            if (old.peer != peer || old.parents.size() >= depth) {
                return denied();
            }
            if (old.worker == null && old.expired(now) || old.offered != null && !valid(old)) {
                end(thread, false);
                return denied();
            }
            return old.decision;
        }
        if (pendingCount() >= available) {
            return denied();
        }

        var entry = new Entry<A>(peer, thread, now);
        entries.put(thread, entry);
        try {
            proof.get().whenComplete((parents, error) -> {
                if (entries.get(thread) != entry || entry.decision.isDone()) {
                    return;
                }
                if (error == null && parents != null && parents.size() < depth && peer.isOpen()
                        && !entry.expired(clock.getAsLong())) {
                    try {
                        if (parents.stream().anyMatch(entry.endedDuringVerification::contains)) {
                            reject(entry);
                            return;
                        }
                        entry.endedDuringVerification.clear();
                        entry.parents = List.copyOf(parents);
                        entry.offered = assignment(entry.parents);
                        // A formerly out-of-game intermediate parent is now asking for its own restrictions.
                        // Old descendant grants cannot be reused under a different chain.
                        revokeChildren(thread);
                        ask.apply(entry.request, entry.offered).whenComplete((delivered, failure) -> {
                            if (entries.get(thread) != entry || entry.decision.isDone()) {
                                return;
                            }
                            long received = clock.getAsLong();
                            if (failure == null && Boolean.TRUE.equals(delivered) && peer.isOpen()
                                    && !entry.expired(received) && valid(entry)) {
                                entry.decisionSince = received;
                                entry.delivered = true;
                            } else {
                                reject(entry);
                            }
                        });
                        return;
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

    private boolean valid(Entry<A> entry) {
        try {
            return entry.offered.equals(assignment(entry.parents));
        } catch (IllegalStateException unavailable) {
            return false;
        }
    }

    public A decide(String request, Function<Assignment<A>, A> grant, long now) {
        var current = entries.values().stream().filter(e -> e.request.equals(request) && e.delivered
                && !e.decision.isDone() && e.peer.isOpen() && !e.expired(now))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown or expired child request"));
        if (grant == null) {
            reject(current);
            return null;
        }

        // Permission, parent assignment and capacity can change while the lead is deciding.
        if (!valid(current)) {
            reject(current);
            throw new IllegalStateException(DENIED);
        }
        try {
            current.worker = Objects.requireNonNull(grant.apply(current.offered));
        } catch (RuntimeException failure) {
            reject(current);
            throw failure;
        }
        previouslyAssigned.add(current.thread);
        current.decision.complete(current.worker);
        return current.worker;
    }

    public String challenge(McpServer.Peer peer, String thread) {
        var entry = entries.get(thread);
        return entry != null && entry.peer == peer && entry.offered == null && !entry.decision.isDone()
                ? entry.request
                : null;
    }

    public boolean pending() {
        return entries.values().stream().anyMatch(e -> !e.decision.isDone());
    }

    public int pendingCount() {
        return (int) entries.values().stream().filter(e -> !e.decision.isDone()).count();
    }

    public A worker(String thread) {
        var entry = entries.get(thread);
        return entry != null && entry.worker != null && entry.peer.isOpen() && valid(entry) ? entry.worker : null;
    }

    public boolean busy() {
        return entries.values().stream().anyMatch(e -> e.worker != null || !e.decision.isDone());
    }

    public void tick(long now, Predicate<A> active) {
        for (var e : List.copyOf(entries.values())) {
            if (!e.peer.isOpen() || e.worker != null && !active.test(e.worker)
                    || e.worker == null && e.expired(now)) {
                end(e.thread, false);
            }
        }
    }

    public void end(String thread, boolean success) {
        if (thread.isBlank()) {
            return;
        }
        for (var child : entries.values()) {
            if (child.offered == null) {
                child.endedDuringVerification.add(thread);
            }
        }
        revokeChildren(thread);
        finish(thread, success);
    }

    private void revokeChildren(String thread) {
        for (var child : List.copyOf(entries.values())) {
            if (child.parents.contains(thread)) {
                finish(child.thread, false);
            }
        }
    }

    private void finish(String thread, boolean success) {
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
        entries.remove(e.thread, e);
        e.decision.completeExceptionally(new IllegalStateException(DENIED));
    }
}
