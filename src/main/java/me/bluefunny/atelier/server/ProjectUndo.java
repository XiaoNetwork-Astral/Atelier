package me.bluefunny.atelier.server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.UndoJournal;
import me.bluefunny.atelier.protocol.Values;

/** Optional construction history beside the ordinary, always available project receipts. */
final class ProjectUndo {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    static final int POINTS = 4096;
    private final Map<String, String> records;
    private final Map<UUID, UndoJournal> writing = new HashMap<>();
    private final Set<UUID> eligible = new HashSet<>();
    private final Set<BuildHistory> loaded = new HashSet<>();
    private final Set<UUID> damaged = new HashSet<>();
    private UndoRevisions revisions;
    private CompletableFuture<Void> reader = CompletableFuture.completedFuture(null);
    private Load current;
    private long generation;

    ProjectUndo(Map<String, String> records) {
        this.records = records;
    }

    boolean enabled() {
        return revisions != null;
    }

    void retain(UndoRevisions next) {
        if (revisions == next) {
            return;
        }
        revisions = next;
        for (var entry : writing.entrySet()) {
            close(entry.getKey(), entry.getValue());
        }
        writing.clear();
        eligible.clear();
        generation++;
        if (current != null) {
            current.close();
        }
        // Keep the level's packed pages for a later reconnect. Only their accessibility changes.
        loaded.forEach(history -> history.archiveEnabled(next != null));
    }

    void accept(UUID id) {
        if (enabled()) {
            eligible.add(id);
        }
    }

    boolean tracking(UUID id) {
        return eligible.contains(id);
    }

    boolean available(UUID id) {
        return enabled() && records.containsKey("undo/" + id) && !damaged.contains(id);
    }

    private static void close(UUID id, UndoJournal journal) {
        if (journal != null) {
            try {
                journal.close();
            } catch (IOException failure) {
                LOGGER.warn("Could not close construction history for {}", id);
            }
        }
    }

    void progress(BuildHistory history, BuildAction action) {
        var id = action.id();
        if (!tracking(id)) {
            return;
        }

        var inverse = history.inverseOf(id);
        try {
            if (action.changes().isEmpty() && (inverse == null || action.skipped().isEmpty())) {
                return;
            }

            var journal = writing.get(id);
            if (journal == null) {
                journal = new UndoJournal(revisions.world(), action);
                writing.put(id, journal);
            }
            journal.append(action);
            if (action.finished() && action.unconfirmed() == 0) {
                journal.finish(records, action, inverse);
            }
        } catch (RuntimeException | IOException failure) {
            eligible.remove(id);
            LOGGER.warn("Construction history for {} remains temporary ({})", id, failure.getClass().getSimpleName());
        } finally {
            if (action.finished() || !tracking(id)) {
                eligible.remove(id);
                close(id, writing.remove(id));
            }
        }
    }

    record Query(String conversation, UUID target, BlockBox area, long after, Map<UUID, Integer> offsets) {
        boolean rewind() {
            return offsets != null;
        }
    }

    Query inverse(JsonObject args) {
        UUID target = args.has("action") ? Values.id(args, "action") : null;
        BlockBox area = args.has("area") ? Values.box(args.getAsJsonObject("area")) : null;
        if (area == null && target != null && records.containsKey("receipt/" + target)) {
            var receipt = read("receipt/" + target);
            if (receipt.has("bounds")) {
                area = Values.box(receipt.getAsJsonObject("bounds"));
            }
        }
        return new Query(Values.text(args, "conversation", ""), target, area, 0, null);
    }

    CompletableFuture<Point> load(ServerLevel level, UUID owner, BuildHistory history, List<UUID> ordered, Query query,
            WorkSlices slices, Predicate<ServerPlayer> canEditNbt, BooleanSupplier cancelled) {
        if (!enabled() || query == null) {
            return CompletableFuture.completedFuture(null);
        }
        loaded.add(history);
        long expected = generation;
        var task = new Load(level, owner, history, ordered, query, canEditNbt);
        var future = reader.thenCompose(ignored -> {
            current = task;
            return slices.run(() -> {
                if (expected != generation || cancelled.getAsBoolean()) {
                    throw new IllegalStateException("History request cancelled");
                }
                return CompletableFuture.completedFuture(task.advance());
            }, task::finish);
        }).whenComplete((value, error) -> {
            task.close();
            current = null;
        });
        reader = future.handle((result, error) -> null);
        return future;
    }

    private final class Load {
        private final ServerLevel level;
        private final UUID owner;
        private final BuildHistory history;
        private final List<UUID> ordered;
        private final int size;
        private final Query query;
        private final Predicate<ServerPlayer> canEditNbt;
        private final Set<UUID> needed = new HashSet<>();
        private final List<UUID> range = new ArrayList<>();
        private int scan;
        private int index;
        private UndoJournal.Recovery recovery;

        private Load(ServerLevel level, UUID owner, BuildHistory history, List<UUID> ordered, Query query,
                Predicate<ServerPlayer> canEditNbt) {
            this.level = level;
            this.owner = owner;
            this.history = history;
            this.ordered = ordered;
            this.size = ordered.size();
            this.query = query;
            this.canEditNbt = canEditNbt;
        }

        private void select(UUID id) {
            if (!query.rewind() && (history.recoverable(id) || !available(id))) {
                return;
            }
            var receipt = read("receipt/" + id);
            boolean mine = query.conversation().isEmpty()
                    || receipt.get("agent").getAsString().endsWith("@" + query.conversation());
            String original = records.get("undoOf/" + id);
            if (query.rewind()) {
                if (!mine || receipt.get("sequence").getAsLong() <= query.after()
                        && !query.offsets().containsKey(id)) {
                    return;
                }
                range.add(id);
            } else {
                // Other inverses in this area can establish a new valid revision of a restored block.
                if (original == null && (query.target() != null ? !query.target().equals(id) : !mine)) {
                    return;
                }
                if (query.area() != null && receipt.has("bounds")
                        && !query.area().aabb().intersects(Values.box(receipt.getAsJsonObject("bounds")).aabb())) {
                    return;
                }
            }
            needed.add(id);
            if (original != null) {
                needed.add(UUID.fromString(original));
            }
        }

        private boolean advance() {
            int budget = 64;
            long end = System.nanoTime() + 500_000L;
            while (scan < size) {
                select(ordered.get(scan++));
                if (--budget == 0 || System.nanoTime() >= end) {
                    return true;
                }
            }
            while (index < size && !needed.isEmpty()) {
                var id = ordered.get(index);
                if (!needed.contains(id) || history.recoverable(id) || !available(id)) {
                    index++;
                    needed.remove(id);
                    if (--budget == 0 || System.nanoTime() >= end) {
                        return true;
                    }
                    continue;
                }
                try {
                    if (recovery == null) {
                        var receipt = read("receipt/" + id);
                        var phase = BuildAction.Phase
                                .valueOf(Values.required(receipt, "phase").toUpperCase(Locale.ROOT));
                        var action = new BuildAction(id, owner, receipt.get("agent").getAsString(),
                                receipt.get("label").getAsString(), 1, List.of(), Map.of());
                        var entry = new UndoJournal.Receipt(action, phase, Values.text(receipt, "reason", ""),
                                receipt.get("changed").getAsInt(), receipt.get("sequence").getAsLong());
                        recovery = new UndoJournal.Recovery(records, revisions.world(), revisions.through(), history,
                                entry, state -> Values.state(level, state), canEditNbt);
                    }
                    if (recovery.advance()) {
                        return true;
                    }
                } catch (IOException | RuntimeException failure) {
                    damaged.add(id);
                    LOGGER.warn("Ignoring unreadable construction history for {} ({})", id,
                            failure.getClass().getSimpleName());
                }
                close();
                index++;
                needed.remove(id);
                return true;
            }
            return false;
        }

        private Point finish() {
            return query.rewind() ? resolve(query, range, history) : null;
        }

        private void close() {
            if (recovery != null) {
                try {
                    recovery.close();
                } catch (IOException failure) {
                    LOGGER.warn("Could not close construction history reader");
                }
                recovery = null;
            }
        }
    }

    private JsonObject read(String key) {
        return JsonParser.parseString(records.get(key)).getAsJsonObject();
    }

    void mark(UUID marker, String conversation, String project, Map<UUID, Integer> offsets) {
        String key = "undoPoint/" + marker;
        if (!enabled() || records.containsKey(key)) {
            return;
        }
        long order = Long.parseLong(records.getOrDefault("undoOrder", "0")) + 1;
        if (order > POINTS) {
            records.remove("undoPoint/" + records.remove("undoOrder/" + (order - POINTS)));
        }
        records.put("undoOrder", Long.toString(order));
        records.put("undoOrder/" + order, marker.toString());
        var point = new JsonObject();
        point.addProperty("conversation", conversation);
        point.addProperty("project", project);
        point.addProperty("through", Long.parseLong(records.getOrDefault("sequence", "0")));
        var pending = new JsonObject();
        offsets.forEach((id, count) -> pending.addProperty(id.toString(), count));
        point.add("offsets", pending);
        records.put(key, point.toString());
    }

    record Point(Map<UUID, Integer> offsets, List<BuildAction> actions) {
    }

    Query rewind(UUID marker, String conversation, String project) {
        String key = "undoPoint/" + marker;
        if (!enabled() || !records.containsKey(key)) {
            return null;
        }
        var point = read(key);
        if (!conversation.equals(Values.required(point, "conversation"))
                || !project.equals(Values.required(point, "project"))) {
            return null;
        }

        long through = point.get("through").getAsLong();
        var offsets = new HashMap<UUID, Integer>();
        point.getAsJsonObject("offsets").entrySet()
                .forEach(e -> offsets.put(UUID.fromString(e.getKey()), e.getValue().getAsInt()));
        return new Query(conversation, null, null, through, Map.copyOf(offsets));
    }

    private Point resolve(Query query, List<UUID> range, BuildHistory history) {
        var actions = new ArrayList<BuildAction>();
        for (var id : range) {
            if (!history.recoverable(id)) {
                var receipt = read("receipt/" + id);
                // Never offer a partial rewind across a missing, unlicensed or uncertain write.
                if (receipt.get("changed").getAsInt() == 0 && receipt.get("unconfirmed").getAsInt() == 0
                        && Set.of("complete", "conflict", "stopped").contains(Values.required(receipt, "phase"))) {
                    continue;
                }
                return null;
            }
            var action = history.original(id);
            int offset = query.offsets().getOrDefault(id, 0);
            if (offset < 0 || offset > action.changes().size()) {
                return null;
            }
            actions.add(action);
        }
        return new Point(query.offsets(), List.copyOf(actions));
    }
}
