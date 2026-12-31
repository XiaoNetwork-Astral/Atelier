package me.bluefunny.atelier.server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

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
import me.bluefunny.atelier.server.AtelierPermission.Decision;

/** Optional construction history beside the ordinary, always available project receipts. */
final class ProjectUndo {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    static final int POINTS = 4096;
    private final Map<String, String> records;
    private final Map<UUID, UndoJournal> writing = new HashMap<>();
    private final Set<UUID> eligible = new HashSet<>();
    private final Set<BuildHistory> loaded = new HashSet<>();
    private final Set<UUID> damaged = new HashSet<>();
    private final LinkedHashMap<UUID, Retained> points = new LinkedHashMap<>();
    private long pointOrder;
    private UndoRevisions revisions;
    private CompletableFuture<Void> reader = CompletableFuture.completedFuture(null);
    private Read<?> current;
    private long generation;

    ProjectUndo(Map<String, String> records) {
        this.records = records;
        var ordered = new TreeMap<Long, UUID>();
        String prefix = "undoOrder/";
        records.forEach((key, value) -> {
            if (key.startsWith(prefix)) {
                try {
                    ordered.put(Long.parseLong(key.substring(prefix.length())), UUID.fromString(value));
                } catch (IllegalArgumentException invalid) {
                    LOGGER.warn("[Atelier] Ignoring invalid construction rewind order");
                }
            }
        });
        if (!ordered.isEmpty()) {
            pointOrder = ordered.lastKey();
        }
        ordered.forEach((order, marker) -> {
            String key = "undoPoint/" + marker;
            if (records.containsKey(key)) {
                try {
                    var point = read(key);
                    var scope = new Scope(Values.required(point, "conversation"), Values.required(point, "project"));
                    long through = point.get("through").getAsLong();
                    var offsets = new HashMap<UUID, Integer>();
                    point.getAsJsonObject("offsets").entrySet()
                            .forEach(e -> offsets.put(UUID.fromString(e.getKey()), e.getValue().getAsInt()));
                    points.put(marker, new Retained(marker, scope, order, through, Map.copyOf(offsets)));
                } catch (RuntimeException invalid) {
                    LOGGER.warn("[Atelier] Ignoring unreadable construction rewind point {}", marker);
                }
            }
        });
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

    enum EntryState {
        DISABLED,
        MISSING,
        AVAILABLE,
        DAMAGED
    }

    EntryState entryState(UUID id) {
        if (!enabled()) {
            return EntryState.DISABLED;
        }
        if (!records.containsKey("undo/" + id)) {
            return EntryState.MISSING;
        }
        return !damaged.contains(id) && UndoJournal.complete(records, id) ? EntryState.AVAILABLE : EntryState.DAMAGED;
    }

    private boolean stored(UUID id) {
        return records.containsKey("undo/" + id) && !damaged.contains(id);
    }

    private static void close(UUID id, UndoJournal journal) {
        if (journal != null) {
            try {
                journal.close();
            } catch (IOException failure) {
                LOGGER.warn("[Atelier] Could not close construction history for {}", id);
            }
        }
    }

    void progress(BuildHistory history, BuildAction action) {
        var id = action.id();
        if (!tracking(id)) {
            return;
        }

        var inverse = history.inverseOf(id);
        var approval = history.approvalOf(id);
        try {
            if (action.changes().isEmpty() && (inverse == null || action.skipped().isEmpty())
                    && (approval == null || !action.finished())) {
                return;
            }

            var journal = writing.get(id);
            if (journal == null) {
                journal = new UndoJournal(revisions.world(), action);
                writing.put(id, journal);
            }
            journal.append(action);
            if (action.finished() && action.unconfirmed() == 0) {
                journal.finish(records, action, inverse, approval);
            }
        } catch (RuntimeException | IOException failure) {
            eligible.remove(id);
            LOGGER.warn("[Atelier] Construction history for {} remains temporary ({})", id,
                    failure.getClass().getSimpleName());
        } finally {
            if (action.finished() || !tracking(id)) {
                eligible.remove(id);
                close(id, writing.remove(id));
            }
        }
    }

    record Query(String conversation, UUID target, BlockBox area, long after, Map<UUID, Integer> offsets,
            Retained point) {
        boolean rewind() {
            return point != null;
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
        return new Query(Values.text(args, "conversation", ""), target, area, 0, null, null);
    }

    CompletableFuture<Point> load(ServerLevel level, UUID owner, BuildHistory history, List<UUID> ordered, Query query,
            WorkSlices slices, Function<ServerPlayer, Decision> canEditNbt, BooleanSupplier cancelled) {
        if (!enabled()) {
            return CompletableFuture.completedFuture(null);
        }
        loaded.add(history);
        return enqueue(new Load(level, owner, history, ordered, query, canEditNbt), slices, cancelled);
    }

    CompletableFuture<Void> readAction(ServerLevel level, UUID owner, BuildHistory target, UUID id, WorkSlices slices,
            BooleanSupplier cancelled) {
        if (!enabled() || !stored(id)) {
            return CompletableFuture.completedFuture(null);
        }
        return enqueue(new Read<Void>(level, owner, target, player -> Decision.DENIED) {
            @Override
            boolean advance() {
                return (recovery != null || stored(id)) && recover(id, null);
            }

            @Override
            Void finish() {
                return null;
            }
        }, slices, cancelled);
    }

    private <T> CompletableFuture<T> enqueue(Read<T> task, WorkSlices slices, BooleanSupplier cancelled) {
        long expected = generation;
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

    private abstract class Read<T> {
        private final ServerLevel level;
        private final UUID owner;
        final BuildHistory history;
        private final Function<ServerPlayer, Decision> canEditNbt;
        UndoJournal.Recovery recovery;

        private Read(ServerLevel level, UUID owner, BuildHistory history, Function<ServerPlayer, Decision> canEditNbt) {
            this.level = level;
            this.owner = owner;
            this.history = history;
            this.canEditNbt = canEditNbt;
        }

        abstract boolean advance();

        abstract T finish();

        final boolean recover(UUID id, UndoJournal.Approvals approvals) {
            try {
                if (recovery == null) {
                    var receipt = read("receipt/" + id);
                    var phase = BuildAction.Phase.valueOf(Values.required(receipt, "phase").toUpperCase(Locale.ROOT));
                    var action = new BuildAction(id, owner, receipt.get("agent").getAsString(),
                            receipt.get("label").getAsString(), 1, List.of(), Map.of());
                    var entry = new UndoJournal.Receipt(action, phase, Values.text(receipt, "reason", ""),
                            receipt.get("changed").getAsInt(), receipt.get("sequence").getAsLong());
                    recovery = new UndoJournal.Recovery(records, revisions.world(), revisions.through(), history,
                            approvals, entry, state -> Values.state(level, state), canEditNbt);
                }
                if (recovery.advance()) {
                    return true;
                }
            } catch (IOException | RuntimeException failure) {
                damaged.add(id);
                LOGGER.warn("[Atelier] Ignoring unreadable construction history for {} ({})", id,
                        failure.getClass().getSimpleName());
            }
            close();
            return false;
        }

        final void close() {
            if (recovery != null) {
                try {
                    recovery.close();
                } catch (IOException failure) {
                    LOGGER.warn("[Atelier] Could not close construction history reader");
                }
                recovery = null;
            }
        }
    }

    private final class Load extends Read<Point> {
        private final List<UUID> ordered;
        private final int size;
        private final Query query;
        private final Set<UUID> needed = new HashSet<>();
        private final Set<UUID> expanded = new HashSet<>();
        private final UndoJournal.Approvals approvals = new UndoJournal.Approvals(records);
        private final List<UUID> range = new ArrayList<>();
        private int offsetsSeen;
        private int scan;
        private int index;

        private Load(ServerLevel level, UUID owner, BuildHistory history, List<UUID> ordered, Query query,
                Function<ServerPlayer, Decision> canEditNbt) {
            super(level, owner, history, canEditNbt);
            this.ordered = ordered;
            this.size = ordered.size();
            this.query = query;
        }

        private void select(UUID id) {
            if (!query.rewind() && (history.recoverable(id) ? history.approvalOf(id) == null : !stored(id))) {
                return;
            }
            var receipt = read("receipt/" + id);
            boolean mine = query.conversation().isEmpty()
                    || receipt.get("agent").getAsString().endsWith("@" + query.conversation());
            String original = records.get("undoOf/" + id);
            if (query.rewind()) {
                boolean offset = query.offsets().containsKey(id);
                if (!mine || !offset && receipt.get("sequence").getAsLong() <= query.after()) {
                    return;
                }
                if (offset) {
                    offsetsSeen++;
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
            need(id);
            if (original != null) {
                need(UUID.fromString(original));
            }
        }

        private void need(UUID id) {
            if (!history.recoverable(id)) {
                needed.add(id);
            }
            try {
                var approval = history.approvalOf(id);
                if (approval == null) {
                    approval = approvals.action(id);
                }
                if (approval != null && expanded.add(approval.id())) {
                    needed.addAll(approval.members());
                }
            } catch (IOException | IllegalArgumentException invalid) {
                damaged.add(id);
            }
        }

        @Override
        boolean advance() {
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
                if (recovery == null && (!needed.contains(id) || history.recoverable(id) || !stored(id))) {
                    index++;
                    needed.remove(id);
                    if (--budget == 0 || System.nanoTime() >= end) {
                        return true;
                    }
                    continue;
                }
                if (recover(id, approvals)) {
                    return true;
                }
                index++;
                needed.remove(id);
                return true;
            }
            return false;
        }

        @Override
        Point finish() {
            return query.rewind() && points.get(query.point().marker()) == query.point()
                    && offsetsSeen == query.offsets().size() ? resolve(query, range, history) : null;
        }
    }

    private JsonObject read(String key) {
        return JsonParser.parseString(records.get(key)).getAsJsonObject();
    }

    private record Scope(String conversation, String project) {
    }

    private record Retained(UUID marker, Scope scope, long order, long through, Map<UUID, Integer> offsets) {
        boolean saved() {
            return order != 0;
        }
    }

    record Retention(boolean accepted, boolean created, boolean persistent, UUID evicted) {
    }

    Retention retainPoint(UUID marker, String conversation, String project, Map<UUID, Integer> offsets,
            boolean persist) {
        var scope = new Scope(conversation, project);
        var existing = points.get(marker);
        if (existing != null) {
            boolean same = existing.scope().equals(scope);
            return new Retention(same, false, same && enabled() && existing.saved(), null);
        }

        var evicted = points.size() >= POINTS ? eviction(scope) : null;
        if (points.size() >= POINTS && evicted == null) {
            return new Retention(false, false, false, null);
        }

        boolean saved = persist && enabled();
        long order = 0;
        long through = 0;
        if (saved) {
            through = Long.parseLong(records.getOrDefault("sequence", "0"));
            var point = new JsonObject();
            point.addProperty("conversation", conversation);
            point.addProperty("project", project);
            point.addProperty("through", through);
            var pending = new JsonObject();
            offsets.forEach((id, count) -> pending.addProperty(id.toString(), count));
            point.add("offsets", pending);
            order = ++pointOrder;
            records.put("undoOrder", Long.toString(order));
            records.put("undoOrder/" + order, marker.toString());
            records.put("undoPoint/" + marker, point.toString());
        }
        if (evicted != null) {
            points.remove(evicted.marker());
            if (evicted.saved()) {
                records.remove("undoOrder/" + evicted.order());
                records.remove("undoPoint/" + evicted.marker());
            }
        }
        points.put(marker, new Retained(marker, scope, order, through, saved ? Map.copyOf(offsets) : Map.of()));
        return new Retention(true, true, saved, evicted == null ? null : evicted.marker());
    }

    private Retained eviction(Scope scope) {
        for (var point : points.values()) {
            if (point.scope().equals(scope) && (enabled() || !point.saved())) {
                return point;
            }
        }

        // A later online point does not replace another conversation's last saved point.
        var latest = new HashMap<Scope, Retained>();
        var latestSaved = new HashMap<Scope, Retained>();
        for (var point : points.values()) {
            if (point.scope().project().equals(scope.project())) {
                latest.put(point.scope(), point);
                if (point.saved()) {
                    latestSaved.put(point.scope(), point);
                }
            }
        }
        for (var point : points.values()) {
            if (!point.scope().project().equals(scope.project())) {
                continue;
            }
            boolean duplicate = point.saved()
                    ? enabled() && latestSaved.get(point.scope()) != point
                    : latest.get(point.scope()) != point || latestSaved.containsKey(point.scope());
            if (duplicate) {
                return point;
            }
        }
        return null;
    }

    void clearOnlinePoints() {
        points.values().removeIf(point -> !point.saved());
    }

    record Point(Map<UUID, Integer> offsets, List<BuildAction> actions) {
    }

    Query rewind(UUID marker, String conversation, String project) {
        var retained = points.get(marker);
        if (!enabled() || retained == null || !retained.saved()
                || !retained.scope().equals(new Scope(conversation, project))) {
            return null;
        }
        return new Query(conversation, null, null, retained.through(), retained.offsets(), retained);
    }

    private Point resolve(Query query, List<UUID> range, BuildHistory history) {
        var actions = new ArrayList<BuildAction>();
        for (var id : range) {
            if (!history.recoverable(id)) {
                var receipt = read("receipt/" + id);
                // Never offer a partial rewind across a missing, unlicensed or uncertain write.
                if (query.offsets().getOrDefault(id, 0) == 0 && receipt.get("changed").getAsInt() == 0
                        && receipt.get("unconfirmed").getAsInt() == 0
                        && Set.of("complete", "conflict", "stopped").contains(Values.required(receipt, "phase"))) {
                    continue;
                }
                return null;
            }
            var action = history.original(id);
            int offset = query.offsets().getOrDefault(id, 0);
            if (action.unconfirmed() != 0 || offset < 0 || offset > action.changes().size()) {
                return null;
            }
            actions.add(action);
        }
        return new Point(query.offsets(), List.copyOf(actions));
    }
}
