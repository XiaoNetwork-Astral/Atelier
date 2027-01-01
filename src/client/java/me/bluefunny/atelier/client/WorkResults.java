package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.camera.ScenePlan;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.network.CellDelta;
import me.bluefunny.atelier.protocol.Values;

public final class WorkResults {
    private static final int DECISION_TICKS = 3600;
    private static final int LEASE_INTERVAL = 2400;
    private static final int READ_RETRY_TICKS = 12_000;
    private static final int ACTION_READ_ATTEMPTS = 3;
    private static final int REPAIR_MANIFEST_RETRIES = 3;

    private final Anchors anchors;
    private final List<Job> jobs = new ArrayList<>();
    private final Map<String, ActiveAction> running = new HashMap<>();
    private final Map<Integer, Visit> visits = new HashMap<>();
    private final Map<Integer, Component> problems = new HashMap<>();
    private final Map<Integer, Outstanding> outstanding = new HashMap<>();
    private int differenceVersion;
    private final Set<String> restoredStoppedActions = new HashSet<>();
    private Job current;
    private long nextTask;
    private final AtelierSession session;
    private int tick;

    private record ActiveAction(Job job, String verification) {
    }

    private static final class Visit {
        int nearby;
        Anchors.Outcome outcome;
    }

    private record MarkerSource(String id, boolean verification, String abandonedAction) {
        MarkerSource(String id, boolean verification) {
            this(id, verification, null);
        }

        boolean revokedBy(String action, String stage) {
            return verification ? id.equals(stage) || action.equals(abandonedAction) : id.equals(action);
        }
    }

    private record Outstanding(Markers marks, Map<MarkerSource, Integer> unknown, Component note) {
        int count() {
            return unlocatedCount(unknown) + marks.count();
        }

        boolean isEmpty() {
            return unknown.isEmpty() && marks.isEmpty();
        }
    }

    private static final class Markers {
        private final Map<MarkerSource, Set<BlockPos>> sources = new HashMap<>();

        boolean isEmpty() {
            return sources.isEmpty();
        }

        void merge(MarkerSource source, Set<BlockPos> cells) {
            sources.merge(source, cells, (known, added) -> {
                known.addAll(added);
                return known;
            });
        }

        void merge(Markers incoming) {
            incoming.sources.forEach(this::merge);
        }

        void add(MarkerSource source, BlockPos pos) {
            sources.computeIfAbsent(source, key -> new HashSet<>()).add(pos);
        }

        boolean removeIf(Predicate<BlockPos> revoked) {
            boolean changed = false;
            for (var it = sources.values().iterator(); it.hasNext();) {
                var cells = it.next();
                if (cells.removeIf(revoked)) {
                    changed = true;
                    if (cells.isEmpty()) {
                        it.remove();
                    }
                }
            }
            return changed;
        }

        boolean removeSources(Predicate<MarkerSource> revoked) {
            return sources.keySet().removeIf(revoked);
        }

        boolean confirmed(BlockPos pos) {
            boolean changed = false;
            for (var it = sources.values().iterator(); it.hasNext();) {
                var cells = it.next();
                if (cells.remove(pos)) {
                    changed = true;
                    if (cells.isEmpty()) {
                        it.remove();
                    }
                }
            }
            return changed;
        }

        Markers within(BlockBox bounds) {
            Markers selected = null;
            for (var source : sources.entrySet()) {
                Set<BlockPos> matches = null;
                for (var pos : source.getValue()) {
                    if (bounds.contains(pos)) {
                        if (matches == null) {
                            matches = new HashSet<>();
                        }
                        matches.add(pos);
                    }
                }

                if (matches != null) {
                    if (selected == null) {
                        selected = new Markers();
                    }
                    selected.sources.put(source.getKey(), matches);
                }
            }
            return selected;
        }

        void collect(Set<BlockPos> points) {
            sources.values().forEach(points::addAll);
        }

        int count() {
            if (sources.size() <= 1) {
                return sources.isEmpty() ? 0 : sources.values().iterator().next().size();
            }
            var points = new HashSet<BlockPos>();
            collect(points);
            return points.size();
        }
    }

    private enum Delivery {
        READY,
        QUEUED,
        CLAIMED,
        REJECTED,
        UNKNOWN
    }

    private static final class Verification {
        final String id;
        String ticket;
        String evidenceTicket;
        BooleanSupplier evidenceReadable;
        int decisionTicks;
        int leaseAt;
        int retryAt;
        int retryUntil;
        int markerOffset;
        int manifestRetries;
        int manifestRetryAt;
        int rounds;
        int accepted;
        boolean checking;
        boolean reading;
        boolean leasing;
        boolean staged;
        boolean stopped;
        boolean renewal;
        boolean collecting;
        Delivery delivery = Delivery.READY;
        int remaining = -1;
        JsonObject undelivered;
        Markers residuals;

        Verification(String id) {
            this.id = id;
        }
    }

    private static final class Job {
        final Anchors.Task owner;
        String phase;
        boolean claimed;
        boolean reserving;
        final UUID task = UUID.randomUUID();
        final Map<Integer, BlockBox> reserved = new HashMap<>();
        final Map<Integer, ReadOnlyChange> afterBuild = new HashMap<>();
        boolean verified;
        long claimRevision;

        Job(Anchors.Task owner, String phase) {
            this.owner = owner;
            this.phase = phase;
        }

        final Set<Integer> regions = new HashSet<>();
        final LinkedHashMap<String, Integer> pending = new LinkedHashMap<>();
        final Map<String, AABB> areas = new HashMap<>();
        int nextActionCheck = -1;
        boolean checkingAction;
        boolean actionUnknown;
        String name = "";
        String reason = "";
        Component reference;
        String referenceAction;
        final Markers missed = new Markers();
        final Map<String, Integer> reported = new HashMap<>();
        final Map<MarkerSource, Integer> unknown = new HashMap<>();
        int quiet;

        void unlocated(MarkerSource source, int count) {
            if (count > 0) {
                unknown.merge(source, count, Integer::sum);
            }
        }

        String state(int count) {
            if (!reason.isEmpty() || actionUnknown) {
                return "failed";
            }
            return count > 0 ? "conflict" : stopped || interrupted ? "stopped" : "complete";
        }

        Component note() {
            var text = reference != null && reference.getString().equals(reason)
                    ? reference.copy()
                    : Component.literal(reason);
            if (!redactedActions.isEmpty() || !redactedChecks.isEmpty()) {
                text.append(reason.isEmpty() ? "" : "  ").append(Component.translatable("atelier.reason.access"));
            }
            if (actionUnknown && !reason.equals(I18n.get("atelier.repair.unknown"))) {
                text.append(text.getString().isEmpty() ? "" : "  ")
                        .append(Component.translatable("atelier.repair.unknown"));
            }
            return text;
        }

        void outcomes(String id, JsonObject event, boolean end, Predicate<BlockPos> hidden) {
            var source = new MarkerSource(id, false);
            if (event.has("missedAt")) {
                var items = event.getAsJsonArray("missedAt");
                int count = CellDelta.each(items, pos -> {
                    if (hidden == null || !hidden.test(pos)) {
                        missed.add(source, pos);
                    }
                });
                reported.merge(id, count, Integer::sum);
            }

            if (end) {
                // Retain a warning for older servers or missing deltas.
                unlocated(source, event.get("skipped").getAsInt() - reported.getOrDefault(id, 0));
                reported.remove(id);
            }
        }

        boolean stopped;
        boolean released;
        boolean interrupted;
        boolean sealed;
        boolean disconnected;
        final LinkedHashMap<String, Verification> checks = new LinkedHashMap<>();
        final Set<String> redactedActions = new HashSet<>();
        final Set<String> redactedChecks = new HashSet<>();

        Verification next() {
            return checks.isEmpty() ? null : checks.firstEntry().getValue();
        }
    }

    WorkResults(AtelierSession session) {
        this.session = session;
        this.anchors = session.anchors();
    }

    void removed(int id) {
        session.workspace().notices().clearCompletion(session, id);
        visits.remove(id);
        problems.remove(id);
        outstanding.remove(id);
        for (var job : jobs) {
            job.regions.remove(id);
            if (job.reserved.remove(id) != null) {
                job.claimRevision++;
            }
        }
    }

    boolean owns(int id) {
        return anchors.heldBy(id, session.identity);
    }

    boolean claimed() {
        return jobs.stream().anyMatch(job -> !job.regions.isEmpty());
    }

    boolean controls(int id) {
        return current != null && current.regions.contains(id) && owns(id);
    }

    Anchors.Task controllingTask(int id) {
        return controls(id) ? current.owner : null;
    }

    boolean canRequestReadOnly(Anchors.Anchor a, Anchors.Task task) {
        if (!anchors.canStash(a) || anchors.permission(a) != Anchors.Permission.WRITE
                || !anchors.canSetPermission(a, Anchors.Permission.READ)) {
            return false;
        }
        var linked = session.conversations().linked(a.id());
        if (linked != null && linked != session) {
            return false;
        }
        if (task == null) {
            return !anchors.lockedFamily(a);
        }
        return task == controllingTask(a.id()) && !current.stopped && !current.interrupted && !current.released
                && !current.afterBuild.containsKey(a.id());
    }

    void onCompletionReadOnly(Anchors.Anchor a, BooleanSupplier authorized) {
        current.afterBuild.put(a.id(), new ReadOnlyChange(a, a.bounds(), authorized));
    }

    private record ReadOnlyChange(Anchors.Anchor anchor, BlockBox bounds, BooleanSupplier authorized) {
    }

    private void applyReadOnly(Job job, boolean complete) {
        if (job.afterBuild.isEmpty()) {
            return;
        }
        // Release this job first. A scheduled change must never interrupt a new owner or a child task.
        boolean eligible = complete && job.verified && session.consentReady() && !session.tasks().paused();
        for (var change : job.afterBuild.values()) {
            var a = change.anchor();
            if (!eligible || !change.authorized().getAsBoolean() || !canRequestReadOnly(a, null)
                    || !change.bounds().equals(a.bounds()) || outstanding.containsKey(a.id())) {
                session.event(I18n.get("atelier.team.read_only.cancelled"), 0, 0);
                continue;
            }
            anchors.permission(a, Anchors.Permission.READ);
            session.accessReady().thenRun(() -> {
                if (change.authorized().getAsBoolean() && anchors.canStash(a) && anchors.readOnly(a)) {
                    session.event(I18n.get("atelier.team.read_only.applied", a.title()), 0, 0);
                }
            });
        }
        job.afterBuild.clear();
    }

    void attach(int id) {
        var j = job("inspect");
        j.claimed = true;
        lock(j, id);
    }

    String phase() {
        return building() ? "building" : current == null ? "idle" : current.phase;
    }

    public String problem(Anchors.Anchor a) {
        var summary = problems.get(a.id());
        return summary == null ? "" : summary.getString();
    }

    public Component problemLabel(Anchors.Anchor a) {
        var entry = outstanding.get(a.id());
        return entry == null ? problems.getOrDefault(a.id(), Component.empty()) : entry.note();
    }

    public record Differences(List<BlockPos> positions, int unlocated) {
    }

    public boolean hasDifferences(Anchors.Anchor a) {
        return readableDifferences(a) != null;
    }

    public long differencesRevision(Anchors.Anchor a) {
        if (!hasDifferences(a)) {
            return -1;
        }
        return (long) (differenceVersion & Integer.MAX_VALUE) << 32 | Integer.toUnsignedLong(session.privacyVersion());
    }

    private Outstanding readableDifferences(Anchors.Anchor a) {
        var entry = a == null ? null : outstanding.get(a.id());
        return entry != null && session.siteReadable() && session.selectionReady() && anchors.find(a.id()) == a
                && anchors.here(a) && !anchors.blocked(a) ? entry : null;
    }

    public Differences differences(Anchors.Anchor a) {
        var entry = readableDifferences(a);
        if (entry == null) {
            return new Differences(List.of(), 0);
        }
        var positions = new HashSet<BlockPos>();
        entry.marks().collect(positions);
        var bounds = a.bounds();
        positions.removeIf(pos -> !bounds.contains(pos) || hidden(pos));
        return new Differences(positions.stream().sorted().toList(), unlocatedCount(entry.unknown()));
    }

    public boolean canAcknowledge(Anchors.Anchor a) {
        var outcome = anchors.outcome(a, session);
        return outcome != null && switch (outcome.state()) {
            case "complete", "stopped", "failed" -> !outstanding.containsKey(a.id())
                    && anchors.find(a.id()) == a && !anchors.locked(a)
                    && session.conversations().requesting(a.id()) == null;
            default -> false;
        };
    }

    public void acknowledge(Anchors.Anchor a) {
        if (canAcknowledge(a)) {
            clearOutcome(a);
        }
    }

    private void clearOutcome(Anchors.Anchor a) {
        visits.remove(a.id());
        problems.remove(a.id());
        anchors.result(a, session, null, false);
        session.workspace().notices().clearCompletion(session, a.id());
    }

    private Job job(String phase) {
        if (current == null) {
            current = new Job(new Anchors.Task(session.identity, ++nextTask), phase);
            jobs.add(current);
        }

        return current;
    }

    CompletableFuture<JsonObject> claim(JsonObject args) {
        if (!args.has("regions") || !args.get("regions").isJsonArray()) {
            throw new IllegalArgumentException("Pass regions as an array of selection IDs from context");
        }
        var ids = args.getAsJsonArray("regions");
        if (ids.isEmpty() || ids.size() > 128) {
            throw new IllegalArgumentException("Select 1 to 128 regions");
        }

        var selected = new HashSet<Integer>();
        var available = anchors.entries();
        for (var value : ids) {
            var region = new JsonObject();
            region.add("id", value);
            int id = Values.integer(region, "id", 0, 1, Integer.MAX_VALUE);
            var a = available.stream().filter(candidate -> candidate.id() == id).findFirst().orElse(null);
            if (a == null || anchors.parent(a) != 0 || anchors.hidden(a.bounds())) {
                throw new IllegalArgumentException("Selection unavailable. Refresh context before retrying.");
            }
            if (anchors.dragging(a)) {
                throw new IllegalArgumentException("The player is adjusting this selection. Wait until the drag ends.");
            }
            if (anchors.locked(a) && !controls(id) || !anchors.readOnly(a) && available.stream()
                    .anyMatch(b -> anchors.foreign(b, session.identity) && !anchors.readOnly(b)
                            && b.bounds().aabb().intersects(a.bounds().aabb()))) {
                throw new IllegalStateException("Another task already controls this selection or an overlapping area");
            }

            selected.add(id);
        }
        var job = job("inspect");
        var next = new HashMap<>(job.reserved);
        var snapshot = new HashMap<Integer, Anchors.Anchor>();
        for (int id : selected) {
            var a = anchors.find(id);
            snapshot.put(id, a);
            if (!anchors.readOnly(a)) {
                next.put(id, a.bounds());
            }
        }

        return reserve(job, next, () -> {
            for (var a : snapshot.values()) {
                if (anchors.find(a.id()) != a || anchors.dragging(a) || anchors.hidden(a.bounds())
                        || anchors.foreign(a, session.identity) || anchors.readOnly(a) == next.containsKey(a.id())) {
                    throw new IllegalStateException("Selection changed during claim. Refresh context.");
                }
            }

            job.claimed = true;
            selected.forEach(id -> lock(job, id));
            var reply = new JsonObject();
            reply.add("regions", ids.deepCopy());
            reply.addProperty("phase", job.phase);
            return reply;
        });
    }

    private JsonObject taskRequest(Job job) {
        var args = new JsonObject();
        args.addProperty("conversation", session.scope);
        args.addProperty("task", job.task.toString());
        return args;
    }

    private CompletableFuture<JsonObject> sync(Job job, Map<Integer, BlockBox> regions) {
        var args = taskRequest(job);
        var boxes = new JsonArray();
        regions.forEach((id, b) -> {
            var area = Values.box(b);
            area.addProperty("id", id);
            boxes.add(area);
        });
        args.add("regions", boxes);
        return session.link().call("selection_claim", args);
    }

    private CompletableFuture<JsonObject> reserve(Job job, Map<Integer, BlockBox> next,
            Supplier<JsonObject> commit) {
        if (job.reserving) {
            return CompletableFuture.failedFuture(new IllegalStateException("Wait for the pending selection request"));
        }

        job.reserving = true;
        return sync(job, next).thenApply(reply -> {
            if (reply.has("error")) {
                throw new IllegalStateException(reply.get("error").getAsString());
            }
            if (current != job) {
                throw new IllegalStateException("Task expired");
            }

            var result = commit.get();
            if (!job.reserved.equals(next)) {
                job.reserved.clear();
                job.reserved.putAll(next);
                job.claimRevision++;
            }
            return result;
        }).whenComplete((reply, error) -> {
            job.reserving = false;
            if (error != null && current == job) {
                sync(job, job.reserved);
                if (job.regions.isEmpty() && job.areas.isEmpty()) {
                    cancelDraft();
                }
            }
        });
    }

    CompletableFuture<JsonObject> resize(int id, BlockBox area, BooleanSupplier valid) {
        var next = new HashMap<>(current.reserved);
        if (!anchors.readOnly(anchors.find(id))) {
            next.put(id, area);
        }

        return reserve(current, next, () -> {
            if (!valid.getAsBoolean()) {
                throw new IllegalStateException("The selection changed before approval");
            }
            return anchors.resize(anchors.find(id), area);
        });
    }

    private static boolean covers(Job job, BlockBox area) {
        var regions = job.reserved.values();
        for (var region : regions) {
            if (region.contains(area.min()) && region.contains(area.max())) {
                return true;
            }
        }
        return regions.size() > 1 && ScenePlan.uncovered(area, List.copyOf(regions)).isEmpty();
    }

    BooleanSupplier updateLease(BlockBox area) {
        var job = current;
        if (job == null || job.reserving || !covers(job, area)) {
            return () -> false;
        }

        long revision = job.claimRevision;
        var access = session.accessReady();
        var readable = session.siteReadLease();
        return () -> current == job && !job.reserving && job.claimRevision == revision
                && access == session.accessReady() && !session.constructionPaused()
                && readable.getAsBoolean() && !anchors.hidden(area);
    }

    CompletableFuture<JsonObject> updateArea(BlockBox area) {
        var args = taskRequest(current);
        args.add("from", Values.point(area.min()));
        args.add("to", Values.point(area.max()));
        return session.link().call("selection_update", args);
    }

    private void release(Job job) {
        if (job.released) {
            return;
        }
        job.released = true;
        anchors.release(job.owner);
        if (job.reserving || !job.reserved.isEmpty()) {
            job.reserved.clear();
            job.claimRevision++;
            sync(job, Map.of());
        }
    }

    private void lock(Job job, int id) {
        var anchor = anchors.find(id);
        if (anchor == null || anchors.dragging(anchor) || anchors.foreign(anchor, job.owner.session())) {
            return;
        }
        if (job.regions.add(id) && visits.containsKey(id)) {
            clearOutcome(anchor);
        }

        anchors.lock(job.owner, id, job.phase);
    }

    void phase(String phase) {
        if (current != null) {
            phase(current, phase);
        }
    }

    private void phase(Job job, String phase) {
        // A late receipt can still refine the result, never reclaim a released selection.
        if (job.released) {
            return;
        }
        job.phase = phase;
        for (int id : job.regions) {
            anchors.lock(job.owner, id, phase);
        }
    }

    void cancelDraft() {
        if (current != null && current.areas.isEmpty() && current.pending.isEmpty() && current.checks.isEmpty()
                && current.missed.isEmpty() && current.unknown.isEmpty()) {
            release(current);
            applyReadOnly(current, false);
            jobs.remove(current);
            current = null;
        }
    }

    void lostConnection() {
        for (var job : jobs) {
            if (!job.sealed || !job.pending.isEmpty() || !job.checks.isEmpty()) {
                job.disconnected = true;
            }
        }
    }

    void resumeReadbacks() {
        for (var job : jobs) {
            if (!job.disconnected) {
                continue;
            }

            job.disconnected = false;
            job.pending.replaceAll((id, remaining) -> ACTION_READ_ATTEMPTS);
            job.nextActionCheck = job.pending.isEmpty() ? -1 : tick;
            job.quiet = tick;
            job.checks.replaceAll((id, old) -> refreshRead(old));
        }
    }

    private void reconcileAction(Job job) {
        if (job.checkingAction || job.nextActionCheck < 0 || tick < job.nextActionCheck) {
            return;
        }
        for (var action : job.pending.entrySet()) {
            if (action.getValue() > 0) {
                checkAction(job, action.getKey(), action.getValue());
                return;
            }
        }
        job.nextActionCheck = -1;
    }

    private void checkAction(Job job, String id, int attempts) {
        job.pending.putLast(id, attempts);
        job.checkingAction = true;
        var args = new JsonObject();
        args.addProperty("op", "status");
        args.addProperty("action", id);
        var readable = session.siteReadLease();
        session.link().call("atelier_action", args).whenComplete((reply, error) -> {
            job.checkingAction = false;
            job.nextActionCheck = tick + 20;
            if (!jobs.contains(job) || job.disconnected || !job.pending.containsKey(id) || !readable.getAsBoolean()) {
                return;
            }
            if (error == null && settledAction(id, reply)) {
                reply.addProperty("personal", true);
                receive(reply);
            } else if (attempts > 1) {
                job.pending.put(id, attempts - 1);
            } else {
                job.pending.remove(id);
                running.remove(id);
                job.reported.remove(id);
                job.quiet = tick;
                job.interrupted = job.sealed = job.actionUnknown = true;
                session.link().rememberActionUnknown(id);
            }
        });
    }

    private static boolean settledAction(String id, JsonObject reply) {
        try {
            return !reply.has("error") && !Values.flag(reply, "redacted", false)
                    && id.equals(Values.text(reply, "action", "")) && reply.get("bounds") instanceof JsonObject
                    && Set.of("complete", "stopped", "conflict").contains(Values.text(reply, "phase", ""))
                    && Values.integer(reply, "skipped", -1, -1, Integer.MAX_VALUE) >= 0
                    && Values.integer(reply, "unconfirmed", -1, -1, Integer.MAX_VALUE) == 0;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    boolean building() {
        return !running.isEmpty();
    }

    boolean active() {
        return !jobs.isEmpty();
    }

    boolean verifying() {
        return jobs.stream().anyMatch(j -> !j.checks.isEmpty());
    }

    void approved(String version, String repair, JsonObject receipt) {
        var job = job("building");
        // Drop any outstanding ticket and ignore in-flight callbacks for the former target set.
        if (receipt.has("recheck")) {
            for (var prior : receipt.getAsJsonArray("recheck")) {
                job.checks.computeIfPresent(prior.getAsString(), (id, old) -> replacement(old));
            }
        }

        if (repair != null) {
            job.checks.compute(repair, (id, old) -> old == null ? new Verification(id) : replacement(old));
            job.quiet = tick;
            return;
        }

        job.checks.computeIfAbsent(version, Verification::new);
        if (!job.redactedChecks.contains(version)) {
            session.tasks().begin(version);
        }
        job.quiet = tick;
        job.sealed = true;
    }

    void stop(boolean restricted) {
        for (var job : jobs) {
            if (!job.stopped) {
                // Stop invalidates repair decisions, not readbacks already sent under the same read permissions.
                job.checks.replaceAll((id, old) -> old.reading ? old : replacement(old));
                job.stopped = job.sealed = true;
            }
            if (job.disconnected) {
                job.reason = I18n.get("atelier.reason.connection");
            } else if (restricted) {
                job.reason = I18n.get("atelier.reason.access");
                release(job);
            }
        }

        cancelDraft();
        current = null;
    }

    void incomplete() {
        if (current != null) {
            current.reason = I18n.get("atelier.task.stalled");
            current.sealed = true;
        }
    }

    void seal() {
        if (current == null) {
            return;
        }
        current.sealed = true;
        if (current.areas.isEmpty() && !session.tasks().running() && !session.team().working() && !session.busy()) {
            cancelDraft();
        }
    }

    void leave() {
        reset();
        for (var a : anchors.managed()) {
            anchors.result(a, session, null, false);
        }
        visits.clear();
        problems.clear();
        outstanding.clear();
        restoredStoppedActions.clear();
    }

    void reset() {
        lastVerification = null;
        current = null;
        jobs.forEach(this::release);
        jobs.clear();
        running.clear();
        session.workspace().notices().remove(session, false);
    }

    private boolean hidden(BlockPos pos) {
        return anchors.hidden(BlockBox.of(pos));
    }

    void redactHidden() {
        if (!anchors.hasHidden()) {
            return;
        }
        // A restored mask must not make previously revoked historical markers visible again.
        for (var job : jobs) {
            job.missed.removeIf(this::hidden);
            for (var check : job.checks.values()) {
                if (check.residuals != null) {
                    check.residuals.removeIf(this::hidden);
                }
            }
        }
        outstanding.entrySet().removeIf(entry -> {
            var anchor = anchors.find(entry.getKey());
            var result = entry.getValue();
            return anchor != null && anchors.here(anchor) && result.marks().removeIf(this::hidden)
                    && updateOutstanding(entry.getKey(), result);
        });
    }

    private boolean updateOutstanding(int id, Outstanding result) {
        var anchor = anchors.find(id);
        var outcome = anchor == null ? null : anchors.outcome(anchor, session);
        differenceVersion++;
        boolean empty = result.isEmpty();
        if (outcome != null) {
            var note = withConflicts(result.note(), result.count());
            if (note.getString().isEmpty()) {
                problems.remove(id);
            } else {
                problems.put(id, note);
            }

            if (empty) {
                String state = outcome.state().equals("conflict") ? "stopped" : outcome.state();
                anchors.result(anchor, session, state, false);
            }
        }
        return empty;
    }

    private void revokeMarkers(String action, String stage) {
        removeMarkerSources(source -> source.revokedBy(action, stage));
    }

    private void removeMarkerSources(Predicate<MarkerSource> revoked) {
        for (var job : jobs) {
            job.missed.removeSources(revoked);
            job.unknown.keySet().removeIf(revoked);
            for (var check : job.checks.values()) {
                if (check.residuals != null) {
                    check.residuals.removeSources(revoked);
                }
            }
        }
        outstanding.entrySet().removeIf(entry -> {
            var result = entry.getValue();
            boolean changed = result.marks().removeSources(revoked);
            changed |= result.unknown().keySet().removeIf(revoked);
            return changed && updateOutstanding(entry.getKey(), result);
        });
    }

    void actionRedacted(String id, String verification, boolean evidenceOnly) {
        var action = evidenceOnly ? running.get(id) : running.remove(id);
        if (verification.isEmpty() && action != null) {
            verification = action.verification();
        }
        Job job = action == null ? null : action.job();
        if (job == null) {
            for (var candidate : jobs) {
                if (candidate.areas.containsKey(id) || candidate.checks.containsKey(verification)) {
                    job = candidate;
                    break;
                }
            }
        }
        // The notice identifies sources, not target coordinates. Invalidate their stale evidence;
        // the next verification will supply the authorized remainder.
        revokeMarkers(id, verification);
        if (!verification.isEmpty()) {
            session.redactVerification(verification);
            if (lastVerification != null && verification.equals(Values.text(lastVerification, "stage", ""))) {
                lastVerification.addProperty("verified", false);
                lastVerification.addProperty("interrupted", true);
                lastVerification.remove("accepted");
                lastVerification.remove("remaining");
            }
        }
        if (job == null) {
            return;
        }
        boolean first = job.redactedActions.add(id);
        // A linked source may still be building after some of its verification evidence is removed.
        if (!evidenceOnly) {
            job.pending.remove(id);
        }
        job.areas.remove(id);
        if (id.equals(job.referenceAction)) {
            if (job.reference.getString().equals(job.reason)) {
                job.reason = "";
            }
            job.reference = null;
            job.referenceAction = null;
        }
        job.name = "Atelier";
        job.reported.remove(id);
        job.quiet = tick;
        job.interrupted = job.sealed = true;
        if (!verification.isEmpty()) {
            // Only the evidence and tickets changed. The remaining targets still need a readback.
            job.checks.computeIfPresent(verification, (key, old) -> refreshRead(old));
            markRedacted(job, verification);
        } else if (first) {
            session.event(I18n.get("atelier.reason.access"), 0, 0);
        }
        if (job.areas.isEmpty() && job.pending.isEmpty() && job.checks.isEmpty()) {
            job.stopped = true;
        }
    }

    private void markRedacted(Job job, String verification) {
        job.interrupted = job.sealed = true;
        if (job.redactedChecks.add(verification)) {
            session.event(I18n.get("atelier.reason.access"), 0, 0);
        }
        if (session.tasks().owns(verification)) {
            session.tasks().pause("stopped");
        }
    }

    void receive(JsonObject event) {
        if (!Values.flag(event, "personal", false) || !event.has("action") || !event.has("bounds")) {
            return;
        }
        String id = Values.required(event, "action");
        String phase = Values.required(event, "phase");
        if (event.get("abandonedActions") instanceof JsonArray abandoned) {
            restored(abandoned);
        }
        if (phase.equals("preview")) {
            return;
        }

        boolean end = Set.of("complete", "conflict", "stopped").contains(phase);
        var active = running.get(id);
        var job = active == null ? null : active.job();
        if (job != null
                ? job.redactedActions.contains(id)
                : jobs.stream().anyMatch(candidate -> candidate.redactedActions.contains(id))) {
            if (end && job != null) {
                running.remove(id);
                job.pending.remove(id);
                job.quiet = tick;
            }
            return;
        }
        String verification = Values.text(event, "verify", active == null ? "" : active.verification());
        if (!verification.isEmpty() && job == null && !end) {
            var previous = jobs.stream().filter(j -> j.checks.containsKey(verification)).findFirst().orElse(null);
            if (previous != null) {
                job = previous;
            }
        }

        if (job == null) {
            if (end) {
                return;
            }
            job = job("building");
            job.name = Values.text(event, "label", "Atelier");
        }
        if (active == null) {
            phase(job, "building");
            job.pending.putIfAbsent(id, 0);
            job.areas.put(id, Values.box(event.getAsJsonObject("bounds")).aabb());
        }
        if (!end && (active == null || !verification.equals(active.verification()))) {
            running.put(id, new ActiveAction(job, verification));
        }
        if (!verification.isEmpty()) {
            var check = job.checks.computeIfAbsent(verification, Verification::new);
            retireTicket(check);
            check.stopped |= phase.equals("stopped");
        }

        job.quiet = tick;
        // The complete world readback supersedes speculative skips. Independent stages never
        // share unresolved results; non-staged edits retain their ordinary action diagnostics.
        if (verification.isEmpty() || phase.equals("stopped")) {
            job.outcomes(id, event, end, anchors.hasHidden() ? this::hidden : null);
        }
        if (event.get("verifiedAt") instanceof JsonArray confirmed) {
            confirm(job, confirmed);
        }

        if (!end) {
            return;
        }
        running.remove(id);
        job.pending.remove(id);
        if (phase.equals("stopped")) {
            String reason = Values.text(event, "reason", "");
            if ("Stopped by model".equals(reason)) {
                job.interrupted = true;
                if (current == job && job.pending.isEmpty()) {
                    phase("inspect");
                }
                return;
            }
            if (event.has("referencePoint")) {
                job.reference = Component.translatable(
                        Values.flag(event, "referenceUnloaded", false)
                                ? "atelier.reason.unloaded"
                                : "atelier.reason.reference",
                        RegionCoordinates.point(Values.point(event, "referencePoint")));
                job.referenceAction = id;
                job.reason = job.reference.getString();
            } else if (reason.equals("Connection closed") || job.disconnected && reason.equals("Stopped by player")) {
                job.reason = I18n.get("atelier.reason.connection");
            } else if (reason.equals("Stopped by player")) {
                job.interrupted = true;
            } else {
                job.reason = switch (reason) {
                    case "Player restricted access to this selection" -> I18n.get("atelier.reason.access");
                    case "Atelier access revoked" -> I18n.get("atelier.access.revoked");
                    case "Owner left the world or lost permission" -> I18n.get("atelier.reason.owner");
                    case "A new protection overlaps this action" -> I18n.get("atelier.reason.protected");
                    default -> reason.isBlank() ? I18n.get("atelier.unknown") : reason;
                };
            }

            job.sealed = true;
        }
    }

    private void confirm(Job job, JsonArray confirmed) {
        // A receipt only resolves evidence from selections held by this job in this conversation.
        List<Integer> candidates = null;
        if (!outstanding.isEmpty()) {
            for (int id : job.regions) {
                var prior = outstanding.get(id);
                if (prior != null && !prior.marks().isEmpty()) {
                    if (candidates == null) {
                        candidates = new ArrayList<>();
                    }
                    candidates.add(id);
                }
            }
        }
        if (candidates == null) {
            if (!job.missed.isEmpty()) {
                CellDelta.each(confirmed, job.missed::confirmed);
            }
            return;
        }

        var regions = candidates;
        var changed = new HashSet<Integer>();
        CellDelta.each(confirmed, pos -> {
            if (!job.missed.isEmpty()) {
                job.missed.confirmed(pos);
            }
            for (int id : regions) {
                if (outstanding.get(id).marks().confirmed(pos)) {
                    changed.add(id);
                }
            }
        });
        for (int id : changed) {
            if (updateOutstanding(id, outstanding.get(id))) {
                outstanding.remove(id);
            }
        }
    }

    private void restored(JsonArray actions) {
        for (var entry : actions) {
            String action = entry.getAsString();
            if (restoredStoppedActions.add(action)) {
                removeMarkerSources(source -> action.equals(source.abandonedAction()));
            }
        }
    }

    public Set<BlockPos> residuals() {
        if (outstanding.isEmpty() || !session.siteReadable()) {
            return Set.of();
        }
        var result = new HashSet<BlockPos>();
        for (var entry : outstanding.entrySet()) {
            var anchor = anchors.find(entry.getKey());
            if (anchor != null && anchors.here(anchor) && !anchors.blocked(anchor)) {
                entry.getValue().marks().collect(result);
            }
        }
        if (!result.isEmpty() && anchors.hasHidden()) {
            result.removeIf(this::hidden);
        }
        return result;
    }

    private JsonObject verification(Verification check) {
        var args = new JsonObject();
        args.addProperty("design", check.id);
        args.addProperty("conversation", session.scope);
        return args;
    }

    private JsonObject ticket(Verification check) {
        var request = verification(check);
        request.addProperty("ticket", check.ticket);
        return request;
    }

    private boolean live(Job job, Verification check) {
        return jobs.contains(job) && job.next() == check && !job.disconnected;
    }

    private void retireTicket(Verification check) {
        if (check.ticket != null) {
            String token = check.ticket;
            check.ticket = null;
            session.withdrawVerification(check.id, token);
        }
        check.undelivered = null;
        check.delivery = Delivery.READY;
        check.leasing = false;
    }

    private Verification replacement(Verification old) {
        retireTicket(old);
        return new Verification(old.id);
    }

    private Verification refreshRead(Verification old) {
        var check = replacement(old);
        check.stopped = old.stopped;
        check.collecting = old.collecting;
        return check;
    }

    void verificationClaimed(String stage, String ticket) {
        var check = verificationDelivery(stage, ticket);
        if (check != null) {
            claimVerification(check);
        }
    }

    private static void claimVerification(Verification check) {
        check.delivery = Delivery.CLAIMED;
        check.decisionTicks = DECISION_TICKS;
    }

    void verificationDeliveryFailed(String stage, String ticket, boolean unknown) {
        var check = verificationDelivery(stage, ticket);
        if (check != null) {
            check.delivery = unknown ? Delivery.UNKNOWN : Delivery.REJECTED;
        }
    }

    private Verification verificationDelivery(String stage, String ticket) {
        for (var job : jobs) {
            var check = job.next();
            if (check != null && (check.delivery == Delivery.QUEUED || check.delivery == Delivery.UNKNOWN)
                    && stage.equals(check.id) && ticket.equals(check.ticket)) {
                return check;
            }
        }
        return null;
    }

    private void extendLease(Verification check) {
        check.leaseAt = tick + LEASE_INTERVAL;
    }

    private CompletableFuture<JsonObject> repairReply(Job job, Verification check, String operation, JsonObject args) {
        var readable = session.siteReadLease();
        String token = check.ticket;
        return session.link().call(operation, args).thenApply(reply -> {
            if (!token.equals(check.ticket)) {
                throw new IllegalArgumentException("Expired ticket");
            }
            return currentReply(job, check, readable, reply);
        });
    }

    private JsonObject currentReply(Job job, Verification check, BooleanSupplier readable, JsonObject reply) {
        if (!live(job, check) || !readable.getAsBoolean()) {
            throw new IllegalArgumentException("Expired ticket");
        }
        return reply;
    }

    CompletableFuture<JsonObject> repair(JsonObject args) {
        String token = Values.required(args, "ticket");
        var job = jobs.stream().filter(j -> j.next() != null && token.equals(j.next().ticket)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Expired ticket"));
        var check = job.next();
        String op = Values.required(args, "op");
        if (!check.evidenceReadable.getAsBoolean()) {
            throw new IllegalArgumentException("Expired ticket");
        }
        boolean recovering = session.design().awaitingRepairReceipt(check.id);
        if (!live(job, check) || job.stopped || check.checking || check.collecting || (check.staged || recovering)
                && !(op.equals("repair_end") && session.design().canAbandonRepair(check.id))
                && !(recovering && op.equals("repair"))) {
            throw new IllegalStateException("Wait for review");
        }
        if (check.delivery == Delivery.QUEUED || check.delivery == Delivery.UNKNOWN) {
            claimVerification(check);
        }

        var request = ticket(check);
        if (op.equals("repair_page")) {
            request.addProperty("offset", Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE));
            if (args.has("nbtCursor")) {
                request.addProperty("nbtCursor", Values.required(args, "nbtCursor"));
            }

            return repairReply(job, check, "repair_page", request).thenApply(page -> {
                if (staleEvidence(page)) {
                    recheck(job, check, true);
                } else if (repairExpired(page)) {
                    recheck(job, check, false);
                } else if (page.has("differences")) {
                    extendLease(check);
                    check.decisionTicks = DECISION_TICKS;
                }
                return page;
            });
        }
        String reason = op.equals("repair") ? "" : Values.required(args, "reason");
        if (reason.length() > 2048) {
            throw new IllegalArgumentException("Give the player a short reason (up to 2048 characters)");
        }
        if (op.equals("repair_end")) {
            session.explainRepair(reason);
            if (check.staged || recovering) {
                session.design().discard();
            } else {
                collectResiduals(check);
            }

            var result = new JsonObject();
            result.addProperty("stopped", true);
            return CompletableFuture.completedFuture(result);
        }
        if (recovering) {
            check.manifestRetries = REPAIR_MANIFEST_RETRIES;
            return recoverRepair(job, check);
        }
        if (check.renewal) {
            renew(job, check);
            var answer = new JsonObject();
            answer.addProperty("waitingForPlayer", true);
            return CompletableFuture.completedFuture(answer);
        }
        session.team().guard(null, request);
        var positions = args.getAsJsonArray("positions");
        if (positions != null && positions.isEmpty()) {
            throw new IllegalArgumentException("Select at least one repair position");
        }
        if (!op.equals("repair")) {
            request.addProperty("reason", reason);
        }
        String operation = op.equals("repair") ? "repair_apply" : op;
        var readable = session.siteReadLease();
        Supplier<CompletableFuture<JsonObject>> submit = () -> submitRepair(job, check, operation, request, positions);
        if (op.equals("repair_accept")) {
            check.checking = true;
            return submit.get().thenApply(reply -> currentReply(job, check, readable, reply))
                    .whenComplete((decision, error) -> {
                        check.checking = false;
                        if (!live(job, check)) {
                            return;
                        }
                        if (error == null && decision.has("pendingVerification")) {
                            session.explainRepair(reason);
                            recheck(job, check, true);
                        } else {
                            decisionFailed(job, check, decision, error);
                        }
                    });
        }

        boolean revise = op.equals("repair_replan");
        if (!revise) {
            check.manifestRetries = REPAIR_MANIFEST_RETRIES;
        }
        var result = revise
                ? session.design().replan(check.id, request, submit)
                : session.design().repair(check.id, request, submit);
        return repairDesignReply(job, check, result, readable, revise, reason);
    }

    private CompletableFuture<JsonObject> submitRepair(Job job, Verification check, String operation,
            JsonObject request, JsonArray positions) {
        if (positions == null) {
            return session.link().call(operation, request);
        }
        String selection = UUID.randomUUID().toString();
        var page = ticket(check);
        page.addProperty("decision", operation);
        page.addProperty("selection", selection);
        request.addProperty("selection", selection);
        request.addProperty("count", positions.size());
        return selectRepair(job, check, page, positions, 0).thenCompose(reply -> reply.has("error")
                ? CompletableFuture.completedFuture(reply)
                : repairReply(job, check, operation, request));
    }

    private CompletableFuture<JsonObject> selectRepair(Job job, Verification check, JsonObject page,
            JsonArray positions, int offset) {
        int end = offset + Math.min(positions.size() - offset, AtelierPackets.MAX_REPAIR_SELECTION_PAGE);
        var points = new JsonArray(end - offset);
        try {
            for (int i = offset; i < end; i++) {
                points.add(Values.point(Values.point(positions.get(i), "positions")));
            }
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(Values.error(invalid.getMessage()));
        }
        page.addProperty("offset", offset);
        page.add("positions", points);
        return uploadSelectionPage(job, check, page, positions, end, true);
    }

    private CompletableFuture<JsonObject> uploadSelectionPage(Job job, Verification check, JsonObject page,
            JsonArray positions, int end, boolean mayRetry) {
        return repairReply(job, check, "repair_select", page).handle((ack, failure) -> {
            boolean uncertain = unconfirmed(failure) || submissionUnconfirmed(ack);
            if (uncertain && mayRetry && live(job, check) && check.evidenceReadable.getAsBoolean()) {
                // The server treats an identical page at this offset as an idempotent upload.
                return uploadSelectionPage(job, check, page, positions, end, false);
            }
            if (failure != null || uncertain) {
                return CompletableFuture.completedFuture(
                        Values.error("Repair selection was not confirmed. No decision was submitted."));
            }
            if (ack.has("error")) {
                return CompletableFuture.completedFuture(ack);
            }
            if (Values.integer(ack, "nextOffset", -1, 0, Integer.MAX_VALUE) != end) {
                return CompletableFuture.completedFuture(Values.error("Repair selection was not confirmed."));
            }
            return end == positions.size()
                    ? CompletableFuture.completedFuture(ack)
                    : selectRepair(job, check, page, positions, end);
        }).thenCompose(result -> result);
    }

    private CompletableFuture<JsonObject> recoverRepair(Job job, Verification check) {
        check.manifestRetries--;
        return repairDesignReply(job, check, session.design().recoverRepair(check.id, ticket(check)),
                session.siteReadLease(), false, "");
    }

    private CompletableFuture<JsonObject> repairDesignReply(Job job, Verification check,
            CompletableFuture<JsonObject> result, BooleanSupplier readable, boolean revise, String reason) {
        check.checking = true;
        return result.thenApply(reply -> currentReply(job, check, readable, reply)).whenComplete((receipt, error) -> {
            check.checking = false;
            if (!live(job, check)) {
                return;
            }
            if (session.design().awaitingRepairReceipt(check.id)) {
                check.manifestRetryAt = tick + 40;
                if (check.manifestRetries == 0) {
                    session.event(I18n.get("atelier.repair.unknown"), 0, 0);
                }
                return;
            }
            check.staged = false;
            if (error != null || receipt.has("error") || receipt.has("unselectable") || submissionUnconfirmed(receipt)
                    || (revise ? !Values.flag(receipt, "replan", false) : !receipt.has("action"))) {
                decisionFailed(job, check, receipt, error);
            } else {
                if (revise) {
                    session.explainRepair(reason);
                }
                check.staged = true;
                phase(job, "inspect");
            }
        });
    }

    void repairStopped(String id) {
        for (var job : jobs) {
            if (job.checks.computeIfPresent(id, (key, old) -> replacement(old)) != null) {
                job.quiet = tick;
            }
        }
    }

    void discardRepair(String id) {
        for (var job : List.copyOf(jobs)) {
            var check = job.next();
            if (check != null && check.id.equals(id) && check.ticket != null && !check.checking) {
                check.staged = false;
                collectResiduals(check);
            }
        }
    }

    private void collectResiduals(Verification check) {
        if (!check.collecting) {
            check.collecting = true;
            check.undelivered = null;
            if (check.ticket != null) {
                session.withdrawVerification(check.id, check.ticket);
            }
        }
    }

    private static boolean repairExpired(JsonObject reply) {
        return reply != null && "repair_expired".equals(Values.text(reply, "code", ""));
    }

    private static boolean staleEvidence(JsonObject reply) {
        return reply != null && (Values.flag(reply, "stale", false)
                || "repair_changed".equals(Values.text(reply, "code", "")));
    }

    private static boolean submissionUnconfirmed(JsonObject reply) {
        return reply != null && "unconfirmed".equals(Values.text(reply, "submission", ""));
    }

    private static boolean unconfirmed(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure instanceof ServerLink.UnconfirmedReply;
    }

    private static int readDelay(JsonObject reply, Throwable error) {
        if (error != null) {
            return unconfirmed(error) ? 80 : 0;
        }
        return switch (Values.text(reply, "code", "")) {
            case "repair_busy" -> 40;
            case "repair_changed" -> 20;
            case "repair_unloaded" -> 120;
            default -> 0;
        };
    }

    private boolean retryRead(Verification check, int delay) {
        if (delay == 0) {
            return false;
        }
        if (check.retryUntil == 0) {
            check.retryUntil = tick + READ_RETRY_TICKS;
        }
        check.retryAt = tick + delay;
        return check.retryAt <= check.retryUntil;
    }

    private void recheck(Job job, Verification check, boolean retainEvidence) {
        check.evidenceTicket = retainEvidence ? check.ticket : null;
        retireTicket(check);
        check.retryAt = tick + 20;
        job.quiet = tick;
    }

    private void decisionFailed(Job job, Verification check, JsonObject decision, Throwable error) {
        if (repairExpired(decision) || staleEvidence(decision) || unconfirmed(error)
                || submissionUnconfirmed(decision)) {
            recheck(job, check, !repairExpired(decision));
        } else {
            check.decisionTicks = DECISION_TICKS;
        }
    }

    private JsonObject markerPage(Verification check, int offset) {
        var args = ticket(check);
        args.addProperty("points", true);
        args.addProperty("offset", offset);
        return args;
    }

    private void keepTicket(Job job, Verification check) {
        check.leasing = true;
        String token = check.ticket;
        var readable = session.siteReadLease();
        session.link().call("repair_page", markerPage(check, check.remaining)).whenComplete((page, error) -> {
            if (!live(job, check) || !token.equals(check.ticket)) {
                return;
            }
            check.leasing = false;
            if (!readable.getAsBoolean() || check.checking || check.staged) {
                check.leaseAt = tick + 40;
                return;
            }
            if (staleEvidence(page)) {
                recheck(job, check, true);
            } else if (error == null && page.has("points")) {
                extendLease(check);
            } else {
                int delay = readDelay(page, error);
                if (delay > 0) {
                    check.leaseAt = tick + delay;
                } else {
                    recheck(job, check, false);
                }
            }
        });
    }

    // Marker pages stay off the model connection and retain ownership for confirmed undo.
    private void readResiduals(Job job, Verification check) {
        check.checking = check.reading = true;
        String token = check.ticket;
        var readable = session.siteReadLease();
        session.link().call("repair_page", markerPage(check, check.markerOffset)).whenComplete((page, error) -> {
            check.checking = check.reading = false;
            if (!live(job, check) || !token.equals(check.ticket)) {
                return;
            }
            if (!readable.getAsBoolean()) {
                job.checks.put(check.id, refreshRead(check));
                job.quiet = tick;
                return;
            }
            if (error != null || !page.has("points")) {
                if (repairExpired(page)) {
                    recheck(job, check, false);
                } else if (!retryRead(check, readDelay(page, error))) {
                    failed(job, check);
                }
                return;
            }

            check.retryAt = check.retryUntil = 0;
            var points = page.getAsJsonArray("points");
            if (!points.isEmpty()) {
                rememberResiduals(check, page, points);
            }
            if (page.has("nextOffset")) {
                check.markerOffset = page.get("nextOffset").getAsInt();
            } else {
                check.markerOffset += points.size();
                failed(job, check);
            }
        });
    }

    private void rememberResiduals(Verification check, JsonObject page, JsonArray points) {
        if (check.residuals == null) {
            check.residuals = new Markers();
        }
        var markers = check.residuals;
        boolean masked = anchors.hasHidden();
        Set<BlockPos> classified = Set.of();
        if (page.get("abandoned") instanceof JsonObject abandoned && !abandoned.isEmpty()) {
            classified = new HashSet<>();
            for (var entry : abandoned.entrySet()) {
                String action = entry.getKey();
                boolean restored = restoredStoppedActions.contains(action);
                var source = new MarkerSource(check.id, true, action);
                for (var cell : entry.getValue().getAsJsonArray()) {
                    var pos = BlockPos.of(cell.getAsLong());
                    classified.add(pos);
                    if (!restored && (!masked || !hidden(pos))) {
                        markers.add(source, pos);
                    }
                }
            }
        }
        var source = new MarkerSource(check.id, true);
        for (var cell : points) {
            var pos = BlockPos.of(cell.getAsLong());
            if (!classified.contains(pos) && (!masked || !hidden(pos))) {
                markers.add(source, pos);
            }
        }
    }

    private void renew(Job job, Verification check) {
        var readable = session.siteReadLease();
        String token = check.ticket;
        BooleanSupplier valid = () -> live(job, check) && token.equals(check.ticket) && !job.stopped
                && !session.constructionPaused() && readable.getAsBoolean();
        var prompt = session.team().renewRepairs(check.rounds, check.remaining, valid);
        check.checking = true;
        prompt.whenComplete((answer, error) -> {
            if (!valid.getAsBoolean()) {
                check.checking = false;
                return;
            }
            if (error != null || !Values.flag(answer, "extend", false)) {
                check.checking = false;
                collectResiduals(check);
                return;
            }

            session.link().call("repair_extend", ticket(check)).whenComplete((ack, failure) -> {
                check.checking = false;
                if (!valid.getAsBoolean()) {
                    return;
                }
                if ((failure == null && ack.has("additional")) || repairExpired(ack)) {
                    recheck(job, check, false);
                } else {
                    decisionFailed(job, check, ack, failure);
                    if (check.ticket != null) {
                        collectResiduals(check);
                    }
                }
            });
        });
    }

    private JsonObject lastVerification;

    void describe(JsonObject snapshot) {
        if (lastVerification != null) {
            snapshot.add("lastVerification", lastVerification.deepCopy());
        }
    }

    private void recordVerification(Job job, Verification check, boolean verified) {
        job.verified = verified;
        lastVerification = new JsonObject();
        lastVerification.addProperty("stage", check.id);
        lastVerification.addProperty("verified", verified);
        if (check.stopped || job.redactedChecks.contains(check.id)) {
            lastVerification.addProperty("interrupted", true);
        }
        if (check.accepted > 0) {
            lastVerification.addProperty("accepted", check.accepted);
        }

        if (check.remaining >= 0) {
            lastVerification.addProperty("remaining", check.remaining);
        }
    }

    private void verified(Job job, Verification check) {
        boolean complete = !check.stopped && !job.redactedChecks.contains(check.id);
        recordVerification(job, check, complete);
        job.checks.remove(check.id);
        job.quiet = tick;
        if (complete && !job.stopped && session.tasks().verified(check.id)) {
            session.taskProgress(false);
            phase(job, "inspect");
            if (session.constructionPaused()) {
                return;
            }
            var next = session.tasks().describe(false);
            String result = check.accepted == 0 ? "与方案一致。" : "已验收，其中 " + check.accepted + " 格为你确认的运行变化，告知玩家依据。";
            var message = "[Atelier 阶段验收] 已回读世界，阶段 " + check.id + " " + result + next
                    + (session.tasks().running() ? " 继续当前未完成项，核对现场后执行。" : " 全部阶段已验收，简短告知玩家结果。");
            if (!session.continueQuestion(message)) {
                session.tasks().pause("delivery");
            }
        }
    }

    private void failed(Job job, Verification check) {
        if (check.ticket != null) {
            session.link().call("repair_close", ticket(check));
            retireTicket(check);
        }
        if (check.residuals != null) {
            job.missed.merge(check.residuals);
        }
        job.unlocated(new MarkerSource(check.id, true), check.remaining - check.markerOffset);
        if (check.remaining != check.markerOffset || check.residuals == null || check.residuals.isEmpty()) {
            job.interrupted = true;
        }
        recordVerification(job, check, false);
        job.checks.remove(check.id);
        if (session.tasks().owns(check.id)) {
            session.tasks().pause("verification");
        }
    }

    private void verify(Job job, Verification check) {
        check.checking = check.reading = true;
        var readable = session.siteReadLease();
        session.link().call("repair_check", verification(check)).whenComplete((report, error) -> {
            check.checking = check.reading = false;
            if (!live(job, check)) {
                return;
            }
            if (!readable.getAsBoolean()) {
                job.quiet = tick;
                return;
            }
            if (error == null && Values.flag(report, "pending", false)) {
                check.retryAt = tick + 20;
                return;
            }
            if (error != null || !report.has("differences")) {
                if (retryRead(check, readDelay(report, error))) {
                    return;
                }
                if (job.reason.isEmpty()) {
                    job.reason = I18n.get("atelier.repair.unknown");
                }
                if (check.evidenceTicket != null && check.evidenceReadable.getAsBoolean()) {
                    check.ticket = check.evidenceTicket;
                    check.evidenceTicket = null;
                    check.retryAt = check.retryUntil = 0;
                    collectResiduals(check);
                } else {
                    failed(job, check);
                }
                return;
            }
            check.evidenceTicket = null;
            check.evidenceReadable = readable;
            boolean narrowed = Values.flag(report, "redacted", false);
            if (narrowed && !job.redactedChecks.contains(check.id)) {
                revokeMarkers("", check.id);
                session.redactVerification(check.id);
                markRedacted(job, check.id);
            }
            boolean stopped = Values.flag(report, "interrupted", false) && !narrowed;
            if (stopped) {
                check.stopped = job.interrupted = true;
                if (session.tasks().owns(check.id)) {
                    session.tasks().pause("stopped");
                }
            }
            check.retryAt = check.retryUntil = check.markerOffset = 0;
            check.residuals = null;
            check.accepted = Values.integer(report, "accepted", 0, 0, Integer.MAX_VALUE);
            check.remaining = report.get("remaining").getAsInt();
            if (check.remaining == 0) {
                verified(job, check);
                return;
            }

            check.ticket = Values.required(report, "ticket");
            extendLease(check);
            if (check.collecting || check.stopped || job.stopped || session.constructionPaused()) {
                collectResiduals(check);
                return;
            }
            check.rounds = report.get("rounds").getAsInt();
            check.renewal = report.get("roundsLeft").getAsInt() == 0;
            check.undelivered = report;
        });
    }

    private void deliverVerification(Job job, Verification check) {
        boolean redacted = job.redactedChecks.contains(check.id);
        check.delivery = Delivery.QUEUED;
        check.decisionTicks = DECISION_TICKS;
        if (session.continueVerification(check.id, check.ticket,
                "[Atelier 自动验收] 逐项对照原意、目标与现场，告诉玩家结论和依据。"
                        + "用 atelier_action 和本轮 ticket，repair_page 加 options.offset 续查。"
                        + "有 nextNbtCursor 时用 options.offset=nextOffset 与 options.nbtCursor=nextNbtCursor"
                        + " 续读同一格。拼接所有 fragment 到 last 为真。nbtChanges 是路径和目标/现场 SNBT，null 表示缺失。"
                        + "同一 ticket 中将所有已完整阅读的页汇入一次决定，直接传 positions 和面向玩家的 reason。"
                        + "仅 canAccept 且证据表明符合原意的运行变化用 repair_accept，不写回，等待重新核验。"
                        + "仅 canReplan 的位置可用 repair_replan，先读齐再提交；按权限用 build 或 nbt patch 修订并 present。"
                        + "普通 repair 省略 positions 选全部可直接补修项，显式位置不能混入 requiresReplan。"
                        + "writeOutcomeUnknown 表示原写入结果未知，不得在本轮重发。先核对现场；确需新方案时另请玩家审批。"
                        + "unselectable 退回不可选位置，整单未生效，核对后重选。每轮只 present 一次。"
                        + "独立准备稿会在补修期间保留；不要把它混入当前补修或抢先交付。"
                        + "若补修预览回执未确认，用同一 ticket 再调用 repair 核查原预览，不会重新申请补修。"
                        + "三轮后需玩家续额，不得重复申请或继续写入。不要盲目覆盖机器。"
                        + "不能决定或修正时用 repair_end 加 reason，说明未完成和玩家可选的下一步。"
                        + (redacted ? "部分批准因权限变化中断，不得宣告整个阶段通过。" : "")
                        + check.undelivered)) {
            check.undelivered = null;
            check.retryAt = check.retryUntil = 0;
        } else {
            check.delivery = Delivery.READY;
            if (!retryRead(check, 40)) {
                unanswered(job, check);
            }
        }
    }

    private void unanswered(Job job, Verification check) {
        job.reason = I18n
                .get(check.delivery == Delivery.UNKNOWN ? "atelier.repair.unknown" : "atelier.repair.unanswered");
        session.event(job.reason, 0, 0);
        check.retryAt = check.retryUntil = 0;
        collectResiduals(check);
    }

    private static Component withConflicts(Component note, int count) {
        return count == 0
                ? note
                : note.copy().append(note.getString().isEmpty() ? "" : "  ")
                        .append(Component.translatable("atelier.conflicts", count));
    }

    private static int unlocatedCount(Map<MarkerSource, Integer> unknown) {
        return unknown.values().stream().mapToInt(Integer::intValue).sum();
    }

    private void finish(Job job) {
        release(job);
        if (job.areas.isEmpty() && job.missed.isEmpty() && job.unknown.isEmpty()) {
            applyReadOnly(job, false);
            return;
        }

        int unlocated = unlocatedCount(job.unknown);
        int total = unlocated + job.missed.count();
        String state = job.state(total);
        var note = job.note();
        boolean hasNote = !note.getString().isEmpty();
        Set<BlockPos> combinedMarks = null;
        Map<MarkerSource, Integer> combinedUnknown = null;
        Anchors.Anchor label = null;
        Anchors.Anchor conflict = null;
        for (var a : anchors.entries()) {
            if (!job.regions.contains(a.id())) {
                continue;
            }

            var remaining = job.missed.within(a.bounds());
            if (remaining == null) {
                var bounds = a.bounds().aabb();
                if (job.areas.values().stream().noneMatch(bounds::intersects)) {
                    continue;
                }
            }

            Map<MarkerSource, Integer> unknown = job.unknown;
            var localNote = note;
            var prior = outstanding.get(a.id());
            if (prior != null) {
                if (combinedMarks == null) {
                    combinedMarks = new HashSet<>();
                    job.missed.collect(combinedMarks);
                    combinedUnknown = new HashMap<>(job.unknown);
                }
                prior.marks().collect(combinedMarks);
                if (!prior.unknown().isEmpty()) {
                    unknown = new HashMap<>(job.unknown);
                    for (var entry : prior.unknown().entrySet()) {
                        unknown.merge(entry.getKey(), entry.getValue(), Math::max);
                        combinedUnknown.merge(entry.getKey(), entry.getValue(), Math::max);
                    }
                }
                if (!hasNote) {
                    localNote = prior.note();
                }

                if (remaining == null) {
                    remaining = prior.marks();
                } else {
                    remaining.merge(prior.marks());
                }
            }

            int count = (unknown == job.unknown ? unlocated : unlocatedCount(unknown))
                    + (remaining == null ? 0 : remaining.count());
            if (count > 0) {
                var marks = remaining == null ? new Markers() : remaining;
                differenceVersion++;
                outstanding.put(a.id(), new Outstanding(marks,
                        unknown == job.unknown ? new HashMap<>(unknown) : unknown, localNote));
            }

            var local = job.state(count);
            if (label == null && local.equals(state)) {
                label = a;
            }
            if (conflict == null && local.equals("conflict")) {
                conflict = a;
            }

            anchors.result(a, session, local, count > 0);
            var problem = withConflicts(localNote, count);
            if (problem.getString().isEmpty()) {
                problems.remove(a.id());
            } else {
                problems.put(a.id(), problem);
            }
            if (local.equals("complete")) {
                var visit = new Visit();
                visit.outcome = anchors.outcome(a, session);
                visits.put(a.id(), visit);
            }
        }

        if (combinedMarks != null) {
            total = combinedMarks.size() + unlocatedCount(combinedUnknown);
            String combinedState = job.state(total);
            if (!state.equals(combinedState)) {
                state = combinedState;
                label = conflict;
            }
        }
        applyReadOnly(job, state.equals("complete"));
        if (!state.equals("stopped")) {
            var detail = withConflicts(note, total);
            session.workspace().notices().add(session, state,
                    Component.literal(label == null ? job.name : label.title())
                            .append(detail.getString().isEmpty() ? "" : "  ").append(detail),
                    state.equals("complete") && label != null ? label.id() : 0);
        }
    }

    void tick(boolean busy) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.isPaused()) {
            return;
        }

        tick++;
        for (var job : List.copyOf(jobs)) {
            if (job.disconnected || job.reserving) {
                continue;
            }
            if (!job.pending.isEmpty()) {
                reconcileAction(job);
                continue;
            }

            var check = job.next();
            if (check != null) {
                if (check.checking || check.staged) {
                    continue;
                }
                if (check.ticket != null && session.design().awaitingRepairReceipt(check.id)
                        && check.evidenceReadable.getAsBoolean()) {
                    if (check.manifestRetries > 0 && tick >= check.manifestRetryAt) {
                        recoverRepair(job, check);
                    }
                    continue;
                }
                if ((check.ticket != null || check.evidenceTicket != null)
                        && !check.evidenceReadable.getAsBoolean()) {
                    job.checks.put(check.id, refreshRead(check));
                    job.quiet = tick;
                    continue;
                }
                if (check.ticket == null) {
                    if (tick >= check.retryAt && (check.stopped || tick - job.quiet >= 20)) {
                        verify(job, check);
                    }
                    continue;
                }
                if (check.collecting || check.stopped || job.stopped || session.constructionPaused()) {
                    collectResiduals(check);
                    if (tick >= check.retryAt) {
                        readResiduals(job, check);
                    }
                    continue;
                }
                if (!check.leasing && tick >= check.leaseAt) {
                    keepTicket(job, check);
                    continue;
                }
                if (check.delivery == Delivery.REJECTED
                        || check.delivery != Delivery.READY && (check.delivery != Delivery.CLAIMED || !busy)
                                && --check.decisionTicks <= 0) {
                    unanswered(job, check);
                } else if (!busy && check.undelivered != null && tick >= check.retryAt) {
                    deliverVerification(job, check);
                }
                continue;
            }
            if (!job.stopped && (busy || session.design().hasDraft()
                    || session.tasks().running()
                    || !job.sealed && (job.claimed || job.areas.isEmpty() || tick - job.quiet < 45))) {
                continue;
            }

            finish(job);
            if (job == current) {
                current = null;
            }
            jobs.remove(job);
        }

        if (!visits.isEmpty()) {
            for (var a : anchors.managed()) {
                var visit = visits.get(a.id());
                if (visit == null) {
                    continue;
                }
                if (anchors.outcome(a, session) != visit.outcome) {
                    visits.remove(a.id());
                    continue;
                }
                if (anchors.here(a) && canAcknowledge(a)
                        && a.bounds().aabb().distanceToSqr(mc.player.position()) <= 16 * 16) {
                    if (++visit.nearby >= 100) {
                        clearOutcome(a);
                    }
                } else {
                    visit.nearby = 0;
                }
            }
        }
    }

    public void clearReview() {
        session.workspace().notices().remove(session, true);
    }

    public void notify(String state, String message) {
        session.workspace().notices().add(session, state, Component.literal(message), 0);
    }
}
