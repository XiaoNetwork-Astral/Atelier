package me.bluefunny.atelier.server;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Support;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One immutable approval, including its support conditions, can span many repair rounds. */
final class RepairCycle {
    private static final int GROUP = 3;
    final String conversation;
    final SectionCells targets;
    List<BuildAction> goals;
    List<BuildAction> last;
    private Map<BlockPos, ObservedBlock> references;
    long expires = Long.MAX_VALUE;
    long retireAt = Long.MAX_VALUE;
    List<BuildAction> manifest = List.of();
    private final List<List<GoalEvidence>> approvals = new ArrayList<>();
    private final Map<BuildAction, GoalEvidence> byAction = new HashMap<>();
    private final Map<Long, List<GoalEvidence>> bySection = new HashMap<>();
    private final SectionCells redacted = new SectionCells();
    private final SectionCells hiddenReferences = new SectionCells();
    private final SectionCells retryTargets = new SectionCells();
    private final SectionCells unknownWrites = new SectionCells();
    private List<BlockBox> checkedHidden = List.of();
    private final Map<BlockPos, RuntimePlacement> placements = new HashMap<>();
    private final Map<BlockPos, RuntimeSample> accepted = new HashMap<>();
    private final Map<BlockPos, ObservedBlock> acceptedConnections = new HashMap<>();
    private Audit audit = new Audit();
    private Audit previousAudit;
    private final SectionCells revising = new SectionCells();
    private boolean staleEvidence;
    private Selection selecting;
    private int rounds;
    private int limit = GROUP;
    boolean checking;
    UUID staged;

    private static final class Audit implements AutoCloseable {
        List<Edit> differences = new ArrayList<>();
        EditPages.Writer spool;
        long section;
        final SectionCells cells = new SectionCells();
        final SectionCells blocked = new SectionCells();
        final SectionCells replanBlocked = new SectionCells();
        final SectionCells changedLinks = new SectionCells();
        final SectionCells unknown = new SectionCells();
        final Map<BlockPos, String> entityProblems = new HashMap<>();
        final Map<BlockPos, Edit> linked = new HashMap<>();
        final Map<BlockPos, RuntimeSample> runtime = new HashMap<>();
        final Map<BlockPos, ObservedBlock> connections = new HashMap<>();
        final SectionCells shown = new SectionCells();
        final SectionCells shownContents = new SectionCells();
        final Map<BlockPos, Map<String, NbtDifferences.Cursor>> cursors = new HashMap<>();
        final Map<BuildAction, SectionCells> stoppedTails = new HashMap<>();
        final Set<BuildAction> confirmedGoals = new HashSet<>();
        List<Map<BlockPos, String>> writeConflicts = List.of();
        int confirmed;
        boolean comparedContents;
        boolean markersOnly;
        UUID ticket;
        RepairSelection upload;

        @Override
        public void close() {
            if (spool != null) {
                spool.close();
            }
            if (differences instanceof EditPages pages) {
                pages.close();
            }
        }
    }

    static final class Unselectable extends IllegalArgumentException {
        private final JsonObject report = new JsonObject();

        Unselectable(Set<BlockPos> positions) {
            super("Select only eligible differences");
            var points = new JsonArray();
            positions.stream().limit(2048).sorted().forEach(pos -> points.add(Values.point(pos)));
            report.add("unselectable", points);
            if (points.size() < positions.size()) {
                report.addProperty("unselectableCount", positions.size());
            }
        }

        JsonObject report() {
            return report;
        }
    }

    private record RuntimeSample(ObservedBlock observed, long tick) {
        boolean follows(ObservedBlock current, long now) {
            int spent = NbtFields.furnaceCountdown(observed.image(), current.image());
            return spent >= 0 && spent <= now - tick;
        }
    }

    private record RuntimePlacement(WeakReference<LevelChunk> chunk, WeakReference<BlockEntity> entity,
            RuntimeSample initial) {
        boolean continuous(LevelChunk current, BlockPos pos) {
            // Contents revisions also represent player edits and cannot be classified as ticking.
            var original = entity.get();
            if (chunk.get() != current || original == null || !BlockRevisions.unchanged(current, pos,
                    initial.observed.revision(), ObservedBlock.Fields.BLOCK)) {
                return false;
            }
            try {
                return original == BlockImage.liveEntity(current, pos, initial.observed.image().state());
            } catch (BlockImage.EntityUnavailable unavailable) {
                return false;
            }
        }
    }

    private record Selection(UUID design) {
    }

    private static final class GoalEvidence {
        final BuildAction action;
        final SectionCells writes = new SectionCells();
        final SectionCells positions = new SectionCells();
        final Map<BlockPos, ObservedBlock> approved;
        Map<BlockPos, ObservedBlock> advanced = Map.of();

        GoalEvidence(BuildAction action, Map<BlockPos, ObservedBlock> approved) {
            this.action = action;
            this.approved = approved;
            action.addWrites(writes);
            positions.addAll(action.referencePositions());
        }

        ObservedBlock reference(BlockPos pos) {
            var next = advanced.get(pos);
            return next == null ? approved.get(pos) : next;
        }

        void advance(Change change) {
            var pos = change.pos();
            if (positions.contains(pos) && change.before().equals(reference(pos))) {
                if (advanced.isEmpty()) {
                    advanced = new HashMap<>();
                }
                advanced.put(pos, change.after());
            }
        }
    }

    private record Link(BuildAction action, Edit edit, boolean hidden) {
    }

    RepairCycle(List<BuildAction> goals, Map<BlockPos, ObservedBlock> references, SectionCells targets) {
        this.targets = targets;
        this.conversation = goals.getFirst().conversation();
        this.goals = last = goals;
        this.references = references;
        addApproval(goals, references);
    }

    private void addApproval(List<BuildAction> actions, Map<BlockPos, ObservedBlock> baseline) {
        var group = new ArrayList<GoalEvidence>(actions.size());
        for (var action : actions) {
            var goal = new GoalEvidence(action, baseline);
            removeOwnership(goal.writes);
            goal.writes.sections((key, mask) -> bySection.computeIfAbsent(key, ignored -> new ArrayList<>()).add(goal));
            byAction.put(action, goal);
            group.add(goal);
        }
        approvals.add(group);
    }

    private void removeOwnership(SectionCells removed) {
        var touched = new HashSet<GoalEvidence>();
        removed.sections((key, mask) -> {
            var candidates = bySection.get(key);
            if (candidates != null) {
                touched.addAll(candidates);
            }
        });
        for (var goal : touched) {
            goal.writes.subtract(removed);
        }
    }

    boolean hasActiveTargets(BuildAction goal) {
        var source = byAction.get(goal);
        return source != null && !source.writes.isEmpty();
    }

    BuildAction goalAt(BlockPos pos) {
        if (targets.contains(pos)) {
            var candidates = bySection.get(SectionPos.asLong(pos));
            if (candidates != null) {
                for (int i = candidates.size() - 1; i >= 0; i--) {
                    var candidate = candidates.get(i);
                    if (candidate.writes.contains(pos)) {
                        return candidate.action;
                    }
                }
            }
        }
        return null;
    }

    Map<BlockPos, ObservedBlock> referenceEvidence(BuildAction goal) {
        var source = byAction.get(goal);
        if (source == null || source.positions.isEmpty()) {
            return Map.of();
        }
        var result = new HashMap<BlockPos, ObservedBlock>();
        for (var pos : source.positions) {
            if (!hiddenReferences.contains(pos)) {
                result.put(pos, source.reference(pos));
            }
        }
        return result;
    }

    void record(BuildAction action, Change change, ServerLevel level) {
        var observed = change.after();
        var pos = change.pos();
        if (change.after().equals(references.get(pos))) {
            for (var source : byAction.values()) {
                if (source.approved != references) {
                    source.advance(change);
                }
            }
        }
        if (!NbtFields.burningFurnace(observed.image()) || !targets.contains(pos) || !last.contains(action)) {
            return;
        }

        // Only exact native readback can establish the start of a countdown.
        placements.remove(pos);
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || BlockRevisions.at(chunk, pos) != observed.revision()) {
            return;
        }
        try {
            var entity = BlockImage.liveEntity(chunk, pos, observed.image().state());
            if (NbtFields.vanillaFurnaceEntity(observed.image().state(), entity)) {
                placements.put(pos, new RuntimePlacement(new WeakReference<>(chunk), new WeakReference<>(entity),
                        new RuntimeSample(observed, level.getGameTime())));
            }
        } catch (BlockImage.EntityUnavailable unavailable) {
            // An unverified entity cannot establish a runtime baseline.
        }
    }

    // Only a later approval in this conversation changes the final targets. Keep the original
    // actions intact for history and protection checks, even if every target was replaced.
    boolean supersede(SectionCells later) {
        if (!targets.subtract(later)) {
            return false;
        }
        removeOwnership(later);
        unknownWrites.subtract(later);
        accepted.keySet().removeIf(later::contains);
        acceptedConnections.keySet().removeIf(later::contains);
        placements.keySet().removeIf(later::contains);
        if (audit.ticket != null || checking) {
            staged = null;
            clear();
        }

        return true;
    }

    boolean abandon(Set<UUID> stoppedActions) {
        var removed = new SectionCells();
        for (var goal : goals) {
            if (!stoppedActions.contains(goal.id()) || goal.phase() != BuildAction.Phase.STOPPED) {
                continue;
            }
            for (var pos : goal.targetsFrom(goal.dispatched())) {
                if (activeTarget(goal, pos) && !retryTargets.contains(pos)) {
                    removed.add(pos);
                }
            }
            for (var change : goal.changes()) {
                var pos = change.pos();
                if (activeTarget(goal, pos) && !retryTargets.contains(pos)) {
                    removed.add(pos);
                }
            }
        }
        return supersede(removed);
    }

    void start(List<BuildAction> actions, Map<BlockPos, ObservedBlock> refs, SectionCells occupied) {
        occupied.sections(targets::add);
        for (var action : actions) {
            if (action.repair() != null && !replanning()) {
                action.addWrites(retryTargets);
            }
        }
        var additions = actions.stream()
                .filter(a -> (replanning() || a.repair() == null) && !a.edits().isEmpty()).toList();
        if (!additions.isEmpty()) {
            accepted.keySet().removeIf(revising::contains);
            acceptedConnections.keySet().removeIf(revising::contains);
            placements.keySet().removeIf(revising::contains);
            retryTargets.subtract(revising);
            var combined = new ArrayList<>(goals);
            combined.addAll(additions);
            goals = List.copyOf(combined);
            addApproval(additions, refs);
        }
        references = refs;
        last = actions;
        staged = null;
        rounds++;
        expires = retireAt = Long.MAX_VALUE;
        clear();
    }

    UUID pendingDesign() {
        return selecting == null ? staged : selecting.design;
    }

    void cancelPending(String keepDesign, long deadline) {
        var design = pendingDesign();
        if (design != null && design.toString().equals(keepDesign)) {
            return;
        }

        expires = retireAt = Math.min(retireAt, deadline);
        if (design == null && !checking && audit.upload == null) {
            // Keep independent reports readable until retirement, but require a new check before any decision.
            staleEvidence = audit.ticket != null;
            return;
        }

        staged = null;
        selecting = null;
        manifest = List.of();
        revising.clear();
        discardUpload();
        // A cancelled proposal retains markers only.
        audit.markersOnly = true;
        if (previousAudit != null) {
            previousAudit.markersOnly = true;
        }
    }

    void discardUpload() {
        audit.upload = null;
        if (previousAudit != null) {
            previousAudit.upload = null;
        }
    }

    void clear() {
        selecting = null;
        manifest = List.of();
        audit.close();
        audit = new Audit();
        discardPreviousAudit();
        revising.clear();
        staleEvidence = false;
    }

    void abort() {
        audit.close();
        audit = previousAudit == null ? new Audit() : previousAudit;
        previousAudit = null;
        staleEvidence = audit.ticket != null;
    }

    private void discardPreviousAudit() {
        if (previousAudit != null) {
            previousAudit.close();
            previousAudit = null;
        }
    }

    void checkRead(SelectionAccess access) {
        if (!access.hidden().isEmpty() && !checkedHidden.equals(access.hidden())) {
            throw new IllegalStateException("Access changed. Verify the remaining targets again.");
        }
    }

    boolean interrupted() {
        return !redacted.isEmpty();
    }

    Set<BuildAction> redact(SelectionAccess access) {
        var hidden = access.hidden();
        if (hidden.equals(checkedHidden)) {
            return Set.of();
        }
        if (hidden.isEmpty()) {
            checkedHidden = hidden;
            return Set.of();
        }

        var removed = new SectionCells();
        var affected = new HashSet<BuildAction>();
        for (var group : approvals) {
            if (group.stream().noneMatch(goal -> access.privateAction(goal.action))) {
                continue;
            }
            var links = new HashMap<BlockPos, Link>();
            for (var goal : group) {
                boolean seed = access.privateArea(goal.action.sourceArea())
                        || hidden.stream().anyMatch(goal.positions::overlaps);
                collectRedactions(goal.action, access, seed, links, removed, affected);
                for (var pos : goal.positions) {
                    if (access.hiddenCell(pos)) {
                        hiddenReferences.add(pos);
                    }
                }
            }
            redactLinks(links, removed, affected);
        }
        if (targets.subtract(removed)) {
            removeOwnership(removed);
            unknownWrites.subtract(removed);
            removed.sections(redacted::add);
            accepted.keySet().removeIf(removed::contains);
            acceptedConnections.keySet().removeIf(removed::contains);
            placements.keySet().removeIf(removed::contains);
            staged = null;
            clear();
        }
        checkedHidden = hidden;
        return affected;
    }

    private void collectRedactions(BuildAction action, SelectionAccess access, boolean seed,
            Map<BlockPos, Link> links, SectionCells removed, Set<BuildAction> affected) {
        var edits = action.edits();
        var pages = action.pages();
        if (pages != null) {
            for (var page : pages.pages()) {
                if (page.linked() || page.supported() && !seed) {
                    for (int i = page.start(), end = i + page.count(); i < end; i++) {
                        collectRedaction(action, edits.get(i), access, seed, links, removed, affected);
                    }
                } else if (seed || access.hidden().stream().anyMatch(box -> SectionCells.overlaps(
                        page.section(), page.cells(), box))) {
                    SectionCells.each(page.section(), page.cells(), pos -> {
                        if (seed || access.hiddenCell(pos)) {
                            removeTarget(action, pos, removed, affected);
                        }
                    });
                }
            }
        }
        for (int i = pages == null ? 0 : pages.size(); i < edits.size(); i++) {
            collectRedaction(action, edits.get(i), access, seed, links, removed, affected);
        }
    }

    private void collectRedaction(BuildAction action, Edit edit, SelectionAccess access, boolean seed,
            Map<BlockPos, Link> links, SectionCells removed, Set<BuildAction> affected) {
        var pos = edit.pos();
        boolean unavailable = seed || access.hiddenCell(pos)
                || edit.support() != null && access.hiddenCell(edit.support().pos());
        if (BlockLinks.partner(edit) != null) {
            links.put(pos, new Link(action, edit, unavailable));
        } else if (unavailable) {
            removeTarget(action, pos, removed, affected);
        }
    }

    private void removeTarget(BuildAction action, BlockPos pos, SectionCells removed, Set<BuildAction> affected) {
        if (activeTarget(action, pos) && removed.add(pos)) {
            affected.add(action);
        }
    }

    private void redactLinks(Map<BlockPos, Link> links, SectionCells removed, Set<BuildAction> affected) {
        if (links.isEmpty()) {
            return;
        }
        var queue = new ArrayDeque<BlockPos>();
        var visited = new SectionCells();
        links.forEach((pos, link) -> {
            if (link.hidden() && visited.add(pos)) {
                queue.add(pos);
            }
        });
        while (!queue.isEmpty()) {
            var pos = queue.remove();
            var link = links.get(pos);
            if (!link.edit().guard()) {
                removeTarget(link.action(), pos, removed, affected);
            }
            BlockLinks.visitMembers(link.edit(), p -> {
                var member = links.get(p);
                return member == null || member.edit().onlyBiome() ? null : member.edit();
            }, p -> {
                if (links.containsKey(p) && visited.add(p)) {
                    queue.add(p);
                }
            });
        }
    }

    void begin() {
        if (checking || selecting != null || staged != null) {
            throw new IllegalStateException("Verification already pending");
        }
        checking = true;
        discardUpload();
        previousAudit = audit;
        audit = new Audit();
        audit.writeConflicts = last.stream().map(BuildAction::writeConflicts).filter(map -> !map.isEmpty()).toList();
    }

    void inspect(ServerPlayer player, BuildAction goal, List<Edit> range, WorldSurvey view, SelectionAccess access,
            Predicate<BlockPos> protectedArea, Set<BlockPos> reshaped, Set<BlockPos> changedCompanions,
            Set<BlockPos> matchedConnections, boolean changedReference) {
        long key = SectionPos.asLong(range.getFirst().pos());
        if (audit.section != key && (audit.spool != null || audit.differences.size() >= EditPages.THRESHOLD)) {
            if (audit.spool == null) {
                audit.spool = new EditPages.Writer();
            }

            audit.spool.append(audit.differences);
            audit.differences.clear();
        }
        audit.section = key;
        for (var e : range) {
            var pos = e.pos();
            if (e.guard() || !activeTarget(goal, pos)) {
                continue;
            }

            var chunk = view.chunk(pos);
            if (chunk == null) {
                throw new IllegalStateException("Verification unavailable");
            }
            boolean unknownWrite = unknownWrites.contains(pos);
            if (!unknownWrite) {
                for (var conflicts : audit.writeConflicts) {
                    if (NativeBatch.WRITE_OUTCOME_UNKNOWN.equals(conflicts.get(pos))) {
                        unknownWrites.add(pos);
                        unknownWrite = true;
                        break;
                    }
                }
            }

            boolean companionChanged = changedCompanions.contains(pos) || goal.linkedReadbackFailed(pos)
                    || BlockLinks.partner(e) != null && !last.contains(goal)
                            && last.stream().anyMatch(a -> a.linkedReadbackFailed(pos));
            boolean structuralChange = companionChanged || reshaped.contains(pos);
            var state = chunk.getBlockState(pos);
            var target = e.onlyBiome() && e.target().data() == null
                    ? BlockImage.of(state).withBiome(e.target().biome())
                    : e.target();
            if (!reshaped.contains(pos) && target.state() == state) {
                if (target.data() != null) {
                    NbtTools.requireRead(player);
                    NbtCodec.check(player, state);
                    audit.comparedContents = true;
                } else if (!structuralChange && !e.changesBiome() && !state.hasBlockEntity()) {
                    try {
                        BlockImage.liveEntity(chunk, pos, state);
                        continue;
                    } catch (BlockImage.EntityUnavailable unavailable) {
                        // Keep unexpected entity data in the blocked difference report.
                    }
                }
            }

            var current = ObservedBlock.read(chunk, pos);
            var placement = placements.get(pos);
            long now = placement == null ? 0 : chunk.getLevel().getGameTime();
            if (placement != null && (!placement.continuous(chunk, pos) || !placement.initial.follows(current, now)
                    || !target.matches(placement.initial.observed.image()))) {
                placements.remove(pos);
                placement = null;
            }
            if (!structuralChange && target.matches(current.image())) {
                continue;
            }
            var support = e.support();
            var expectedSupport = support == null ? null : supportEvidence(goal, support);
            boolean supportChanged = support != null && (expectedSupport == null
                    || !expectedSupport.matches(view.chunk(support.pos()), support.pos(), ObservedBlock.Fields.ALL));
            if (support != null && support.projectedState() != null && !supportChanged) {
                support = new Support(support.pos(), expectedSupport);
            }
            var retry = new Edit(pos, current, target, support, e.pinned());
            boolean protectedTarget = goal.protectedAt(pos, current.image()) || protectedArea.test(pos)
                    || goals.stream().anyMatch(action -> action != goal && action.spatiallyProtectedAt(pos))
                    || access.restricted(List.of(retry));
            boolean unsafe = changedReference || protectedTarget || supportChanged || unknownWrite;
            var issue = current.image().entityIssue();
            var problem = issue != null
                    ? issue.message(pos)
                    : unsafe || structuralChange ? null : NativeBatch.entityProblem(retry);
            if (problem != null) {
                audit.entityProblems.put(pos, problem);
            }

            boolean runtimeOnly = placement != null && !unsafe && !structuralChange && problem == null
                    && !e.changesBiome();
            var previous = accepted.get(pos);
            if (previous != null) {
                if (runtimeOnly && previous.follows(current, now)) {
                    audit.comparedContents = true;
                    audit.confirmedGoals.add(goal);
                    audit.confirmed++;
                    continue;
                }
                accepted.remove(pos);
            }
            if (runtimeOnly) {
                audit.runtime.put(pos, new RuntimeSample(current, now));
            }
            boolean linked = BlockLinks.partner(retry) != null;
            boolean connectionOnly = matchedConnections.contains(pos) && !unsafe && !companionChanged
                    && problem == null && !linked && !e.changesBiome() && current.image().data() == null
                    && target.data() == null;
            var connection = acceptedConnections.get(pos);
            if (connectionOnly && connection != null
                    && connection.matches(chunk, pos, ObservedBlock.Fields.ALL)) {
                audit.confirmedGoals.add(goal);
                audit.confirmed++;
                continue;
            }
            acceptedConnections.remove(pos);
            if (connectionOnly) {
                audit.connections.put(pos, current);
            }
            if (linked) {
                audit.linked.put(pos, retry);
            }
            audit.differences.add(retry);
            audit.cells.add(pos);
            if (companionChanged) {
                audit.changedLinks.add(pos);
            }
            if (unknownWrite) {
                audit.unknown.add(pos);
            }
            if (protectedTarget || unknownWrite) {
                audit.replanBlocked.add(pos);
            }
            if (unsafe || structuralChange || problem != null || current.image().data() != null
                    || target.data() != null) {
                audit.blocked.add(pos);
            }
        }
    }

    private ObservedBlock supportEvidence(BuildAction goal, Support support) {
        if (support.projectedState() == null) {
            return support.observed();
        }
        var expected = byAction.get(goal).reference(support.pos());
        return expected != null && !expected.equals(support.observed())
                && expected.image().state() == support.projectedState() ? expected : null;
    }

    boolean activeTarget(BuildAction goal, BlockPos pos) {
        var source = byAction.get(goal);
        return source != null && source.writes.contains(pos) && targets.contains(pos);
    }

    void changedReferences(BuildAction goal) {
        if (audit.confirmedGoals.contains(goal)) {
            throw new IllegalStateException("World changed during verification. Retry the check.");
        }
        var writes = byAction.get(goal).writes;
        var smaller = writes.size() < audit.cells.size() ? writes : audit.cells;
        var larger = smaller == writes ? audit.cells : writes;
        for (var pos : smaller) {
            if (larger.contains(pos)) {
                audit.blocked.add(pos);
                audit.runtime.remove(pos);
                audit.connections.remove(pos);
            }
        }
    }

    void changedCompanions(BuildAction goal, SectionCells positions) {
        if (positions.stream().anyMatch(pos -> activeTarget(goal, pos))) {
            throw new IllegalStateException("World changed during verification. Retry the check.");
        }
    }

    JsonObject finish(ServerPlayer player) {
        checkComparedContents(player);
        // Report a broken pair to the model. A partial repair is never promoted
        // to a complete structure merely because its other half was not selected.
        if (audit.spool != null || audit.differences.size() > EditPages.THRESHOLD) {
            if (audit.spool == null) {
                audit.spool = new EditPages.Writer();
            }
            audit.spool.append(audit.differences);
            audit.differences = audit.spool.finish();
            audit.spool = null;
        }

        for (var edit : audit.linked.values()) {
            if (!BlockLinks.complete(edit, audit.linked)) {
                audit.blocked.add(edit.pos());
            }
        }

        expandPairs(audit.blocked);
        expandPairs(audit.replanBlocked);
        if (!audit.differences.isEmpty()) {
            audit.ticket = UUID.randomUUID();
        }
        staleEvidence = false;
        var report = page(player, 0, false, "");
        retireAt = Long.MAX_VALUE;
        discardPreviousAudit();
        return report;
    }

    private void expandPairs(Set<BlockPos> positions) {
        if (audit.linked.isEmpty()) {
            return;
        }
        var queue = new ArrayDeque<BlockPos>();
        for (var pos : audit.linked.keySet()) {
            if (positions.contains(pos)) {
                queue.add(pos);
            }
        }

        while (!queue.isEmpty()) {
            BlockLinks.visitMembers(audit.linked.get(queue.remove()), p -> {
                var member = audit.linked.get(p);
                return member == null || member.onlyBiome() ? null : member;
            }, pos -> {
                if (audit.linked.containsKey(pos) && positions.add(pos)) {
                    queue.add(pos);
                }
            });
        }
    }

    boolean waitingForPlayer() {
        return checking || selecting != null || staged != null
                || audit.ticket != null && !audit.markersOnly && rounds >= limit;
    }

    boolean clean() {
        return audit.differences.isEmpty();
    }

    boolean matchesTicket(JsonObject args) {
        return audit.ticket != null && audit.ticket.equals(Values.id(args, "ticket"));
    }

    void authorize(JsonObject args, boolean readMarkers) {
        if (!matchesTicket(args) || checking || selecting != null || audit.markersOnly && !readMarkers) {
            throw new IllegalStateException("Expired repair ticket");
        }
    }

    JsonObject uploadDecision(JsonObject args) {
        checkDecision();
        var id = Values.id(args, "selection");
        int offset = Values.integer(args, "offset", -1, 0, Integer.MAX_VALUE);
        var upload = audit.upload;
        String decision = Values.required(args, "decision");
        if (upload == null || !upload.id.equals(id)) {
            if (offset != 0) {
                throw new IllegalArgumentException("Start the repair selection at offset zero");
            }
            upload = new RepairSelection(id, decision);
        }
        int next = upload.append(decision, offset, args.getAsJsonArray("positions"), audit.cells.size());
        audit.upload = upload;
        var result = new JsonObject();
        result.addProperty("nextOffset", next);
        return result;
    }

    private Set<BlockPos> decisionPositions(JsonObject args, String decision) {
        if (args.has("selection") || args.has("count")) {
            if (args.has("positions") || audit.upload == null
                    || !audit.upload.id.equals(Values.id(args, "selection"))) {
                throw new IllegalArgumentException("Unknown repair selection");
            }
            int count = Values.integer(args, "count", 0, 1, Integer.MAX_VALUE);
            var positions = audit.upload.complete(decision, count);
            audit.upload = null;
            return positions;
        }
        return args.has("positions") ? positions(args.getAsJsonArray("positions")) : null;
    }

    private void checkDecision() {
        requireFreshEvidence();
        if (rounds >= limit) {
            throw new IllegalStateException("Player decision required");
        }
        if (staged != null) {
            throw new IllegalStateException("Dismiss the staged repair first");
        }
    }

    void checkComparedContents(ServerPlayer player) {
        if (audit.comparedContents) {
            NbtTools.requireRead(player);
        }
    }

    JsonObject page(ServerPlayer player, int offset, boolean points, String cursor) {
        var differences = audit.differences;
        if (!cursor.isEmpty() && (points || offset == differences.size())) {
            throw new IllegalArgumentException("Expected a difference for NBT continuation");
        }
        if (offset < 0 || offset > differences.size()) {
            throw new IllegalArgumentException("Invalid difference offset");
        }

        var report = new JsonObject();
        report.addProperty("remaining", differences.size());
        report.addProperty("accepted", audit.confirmed);
        report.addProperty("offset", offset);
        report.addProperty("blocked", audit.blocked.size());
        if (staleEvidence) {
            report.addProperty("stale", true);
        }
        report.addProperty("rounds", rounds);
        report.addProperty("roundsLeft", limit - rounds);
        if (interrupted()) {
            report.addProperty("redacted", true);
        }
        if (interrupted() || last.stream().anyMatch(action -> action.phase() == BuildAction.Phase.STOPPED)
                || goals.stream().anyMatch(action -> action.phase() == BuildAction.Phase.STOPPED
                        && hasActiveTargets(action))) {
            report.addProperty("interrupted", true);
        }
        if (audit.ticket != null) {
            report.addProperty("ticket", audit.ticket.toString());
        }

        var list = new JsonArray();
        Map<BuildAction, JsonArray> abandoned = null;
        int bytes = 0;
        int end = offset + Math.min(differences.size() - offset, points ? 2048 : 64);
        for (int i = offset; i < end; i++) {
            var edit = differences.get(i);
            if (points) {
                var pos = edit.pos();
                list.add(pos.asLong());
                var goal = goalAt(pos);
                if (goal != null && goal.phase() == BuildAction.Phase.STOPPED && !retryTargets.contains(pos)
                        && audit.stoppedTails.computeIfAbsent(goal, action -> action.targetsFrom(action.dispatched()))
                                .contains(pos)) {
                    if (abandoned == null) {
                        abandoned = new HashMap<>();
                    }
                    abandoned.computeIfAbsent(goal, ignored -> new JsonArray()).add(pos.asLong());
                }
                continue;
            }

            var item = new JsonObject();
            item.add("at", Values.point(edit.pos()));
            var actual = edit.before().image();
            item.addProperty("target", BlockStateParser.serialize(edit.target().state()));
            item.addProperty("actual", BlockStateParser.serialize(actual.state()));
            if (edit.changesBiome()) {
                var actualBiome = actual.biome();
                item.addProperty("biome", edit.target().biome().identifier().toString());
                item.addProperty("actualBiome", actualBiome == null ? null : actualBiome.identifier().toString());
            }

            if (audit.blocked.contains(edit.pos())) {
                item.addProperty("requiresReplan", true);
            }
            if (audit.changedLinks.contains(edit.pos())) {
                item.addProperty("linkedChanged", true);
            }
            if (audit.unknown.contains(edit.pos())) {
                item.addProperty("writeOutcomeUnknown", true);
            }
            var problem = audit.entityProblems.get(edit.pos());
            if (problem != null) {
                item.addProperty("entityProblem", problem);
            }
            var start = NbtDifferences.Cursor.START;
            if (i == offset && !cursor.isEmpty()) {
                var issued = audit.cursors.get(edit.pos());
                start = issued == null ? null : issued.get(cursor);
                if (start == null) {
                    throw new IllegalArgumentException("Read the previous NBT page for this position first");
                }
            }

            boolean unconfirmedBelt = audit.changedLinks.contains(edit.pos()) && edit.target().data() == null
                    && edit.target().state() == actual.state() && BlockLinks.isBelt(actual.state());
            boolean readable = NbtTools.canReadChanges(player, edit.target(), actual);
            NbtDifferences.Cursor next = null;
            if (!readable) {
                item.addProperty("nbtUnavailable", true);
            } else if (!unconfirmedBelt && !Objects.equals(edit.target().data(), actual.data())) {
                next = NbtDifferences.page(edit.target().data(), actual.data(), item, start);
                if (audit.runtime.containsKey(edit.pos())) {
                    item.addProperty("runtimeOnly", true);
                }
            }

            boolean selectable = readable && next == null && !staleEvidence;
            item.addProperty("canReplan", selectable && !audit.replanBlocked.contains(edit.pos()));
            item.addProperty("canAccept", selectable
                    && (audit.runtime.containsKey(edit.pos()) || audit.connections.containsKey(edit.pos())));
            bytes += item.toString().getBytes(StandardCharsets.UTF_8).length;
            if (i > offset && bytes > 32768) {
                end = i;
                break;
            }

            list.add(item);
            if (next != null) {
                String token = next.field() + "/" + next.character();
                audit.cursors.computeIfAbsent(edit.pos(), ignored -> new HashMap<>()).put(token, next);
                report.addProperty("nextNbtCursor", token);
                end = i;
                break;
            }

            if (readable) {
                audit.shown.add(edit.pos());
                if (edit.target().data() != null || actual.data() != null) {
                    audit.shownContents.add(edit.pos());
                }
            }
        }

        report.add(points ? "points" : "differences", list);
        if (abandoned != null) {
            var owners = new JsonObject();
            abandoned.forEach((action, positions) -> owners.add(action.id().toString(), positions));
            report.add("abandoned", owners);
        }
        if (end < differences.size()) {
            report.addProperty("nextOffset", end);
        }
        return report;
    }

    JsonObject decide(ServerPlayer player, JsonObject args, UUID revision) {
        authorize(args, false);
        checkDecision();
        if (Values.required(args, "reason").length() > 2048) {
            throw new IllegalArgumentException("Decision reason too long");
        }

        var requested = decisionPositions(args, revision == null ? "repair_accept" : "repair_replan");
        if (requested == null || requested.isEmpty()) {
            throw new IllegalArgumentException("Specify positions from the verified differences");
        }
        var rejected = new HashSet<BlockPos>();
        var access = SelectionAccess.current(player);
        var level = WorkOrigin.level(player);
        for (var pos : requested) {
            if (!audit.shown.contains(pos) || access.hiddenCell(pos) || !canReadEvidence(player, pos)) {
                rejected.add(pos);
                continue;
            }
            if (revision != null) {
                if (audit.replanBlocked.contains(pos)) {
                    rejected.add(pos);
                }
            } else if (!canAccept(level, pos)) {
                rejected.add(pos);
            }
        }
        if (!rejected.isEmpty()) {
            return new Unselectable(rejected).report();
        }

        discardUpload();
        retireAt = Long.MAX_VALUE;
        var result = new JsonObject();
        if (revision == null) {
            for (var pos : requested) {
                var sample = audit.runtime.get(pos);
                if (sample == null) {
                    acceptedConnections.put(pos, audit.connections.get(pos));
                } else {
                    accepted.put(pos, sample);
                }
            }
            result.addProperty("pendingVerification", requested.size());
            // Retain the coordinates while a new scan verifies acceptance without scheduling a write.
            staleEvidence = true;
        } else {
            revising.addAll(requested);
            staged = revision;
            result.addProperty("replan", true);
        }

        return result;
    }

    private boolean canReadEvidence(ServerPlayer player, BlockPos pos) {
        if (!audit.shownContents.contains(pos)) {
            return true;
        }
        if (audit.differences instanceof EditPages pages) {
            var edit = pages.find(pos);
            return NbtTools.canReadChanges(player, edit.target(), edit.before().image());
        }
        for (var edit : audit.differences) {
            if (edit.pos().equals(pos)) {
                return NbtTools.canReadChanges(player, edit.target(), edit.before().image());
            }
        }
        return false;
    }

    private boolean canAccept(ServerLevel level, BlockPos pos) {
        var connection = audit.connections.get(pos);
        var sample = audit.runtime.get(pos);
        if (connection == null && sample == null) {
            return false;
        }
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return false;
        }
        if (connection != null) {
            return connection.matches(chunk, pos, ObservedBlock.Fields.ALL);
        }
        var placement = placements.get(pos);
        return placement != null && placement.continuous(chunk, pos)
                && sample.follows(ObservedBlock.read(chunk, pos), level.getGameTime());
    }

    private void requireFreshEvidence() {
        if (staleEvidence) {
            throw new IllegalStateException("Verification is stale. Retry the check.");
        }
    }

    private static Set<BlockPos> positions(JsonArray points) {
        var result = new HashSet<BlockPos>();
        for (var point : points) {
            if (!result.add(Values.point(point, "positions"))) {
                throw new IllegalArgumentException("Duplicate repair position");
            }
        }
        return result;
    }

    boolean replanning() {
        return !revising.isEmpty();
    }

    void checkRevision(SectionCells occupied) {
        if (redacted.stream().anyMatch(occupied::contains)) {
            throw new IllegalArgumentException("An interrupted target needs a new approval");
        }
        if (replanning() && !occupied.containsAll(revising)) {
            throw new IllegalArgumentException("The revised design must address each selected difference");
        }
    }

    JsonObject extend() {
        if (staged != null || rounds < limit || staleEvidence) {
            throw new IllegalStateException("No active renewal request");
        }
        limit = Math.addExact(limit, GROUP);
        discardUpload();
        retireAt = Long.MAX_VALUE;
        // A decision only authorizes additional rounds. Re-read before issuing a fresh ticket.
        staleEvidence = true;
        var result = new JsonObject();
        result.addProperty("additional", GROUP);
        return result;
    }

    void checkAddition(BuildAction action, Set<BlockPos> replaced) {
        if (replaced.stream().anyMatch(pos -> targets.contains(pos) && !revising.contains(pos))) {
            throw new IllegalStateException("Original targets require explicit replan positions");
        }
        if (replaced.stream().anyMatch(pos -> goals.stream().anyMatch(goal -> goal.spatiallyProtectedAt(pos)))) {
            throw new IllegalStateException("Repair cannot override original protections");
        }
        for (var edit : action.edits()) {
            var pos = edit.pos();
            if (!edit.guard() && targets.contains(pos) && !revising.contains(pos)) {
                throw new IllegalStateException("Original targets require explicit replan positions");
            }
            for (var original : goals) {
                var exclusion = original.excluded().get(pos);
                if ((exclusion != null && !exclusion.equals("filtered by only"))
                        || original.protectedAt(pos, edit.before().image())) {
                    throw new IllegalStateException("Repair cannot override original protections");
                }
            }
        }

        action.applyProtections(goals);
    }

    CompletableFuture<List<Edit>> select(ServerPlayer player, JsonObject args, WorkSlices slices) {
        authorize(args, false);
        checkDecision();
        checkComparedContents(player);
        var requested = decisionPositions(args, "repair_apply");
        boolean all = requested == null;
        var positions = all ? Set.<BlockPos>of() : requested;
        if (!all && positions.isEmpty()) {
            throw new IllegalArgumentException("Omit positions to repair all eligible targets");
        }
        if (!all) {
            var rejected = new HashSet<BlockPos>();
            for (var pos : positions) {
                if (!audit.shown.contains(pos) || audit.blocked.contains(pos) || !canReadEvidence(player, pos)) {
                    rejected.add(pos);
                }
            }
            if (!rejected.isEmpty()) {
                throw new Unselectable(rejected);
            }
            expandPairs(positions);
        }
        discardUpload();
        if (!(audit.differences instanceof EditPages pages)) {
            var result = choose(audit.differences, all, positions);
            validate(positions, result.size());
            return CompletableFuture.completedFuture(result);
        }

        var selection = new Selection(Values.id(args, "review"));
        var output = new EditPages.Writer();
        var it = pages.pages().iterator();
        selecting = selection;
        return slices.<List<Edit>>run(() -> {
            requireSelection(selection);
            var page = it.next();
            var part = choose(pages.subList(page.start(), page.start() + page.count()), all, positions);
            output.append(part);
            return CompletableFuture.completedFuture(it.hasNext() && (all || !positions.isEmpty()));
        }, () -> {
            requireSelection(selection);
            var result = output.finish();
            try {
                validate(positions, result.size());
                if (result.size() > EditPages.THRESHOLD) {
                    return result;
                }

                return List.copyOf(result);
            } finally {
                if (result.size() <= EditPages.THRESHOLD || !positions.isEmpty()) {
                    result.close();
                }
            }
        }).whenComplete((result, failure) -> {
            if (selecting == selection) {
                selecting = null;
            }
            output.close();
        });
    }

    private void requireSelection(Selection selection) {
        if (selecting != selection) {
            throw new IllegalStateException("Verification expired");
        }
    }

    private static void validate(Set<BlockPos> positions, int count) {
        if (!positions.isEmpty()) {
            throw new Unselectable(positions);
        }
        if (count == 0) {
            throw new IllegalArgumentException("Select only eligible differences");
        }
    }

    private List<Edit> choose(List<Edit> part, boolean all, Set<BlockPos> positions) {
        var chosen = new ArrayList<Edit>();
        for (var e : part) {
            if (!audit.blocked.contains(e.pos()) && (all || positions.remove(e.pos()))) {
                chosen.add(e);
            }
        }

        return chosen;
    }
}
