package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;

/** One player's actions in one dimension. The receipt survives a dropped client connection. */
public final class BuildHistory {
    public static final int MAX_CONCURRENT = 16;
    private static final Predicate<BlockPos> ALL_POSITIONS = pos -> true;

    private final UUID owner;
    private final HistoryStorage storage;
    private final LinkedHashMap<UUID, BuildAction> actions = new LinkedHashMap<>();
    private final Map<String, List<BuildAction>> conversations = new HashMap<>();
    private final Map<String, List<BuildAction>> agents = new HashMap<>();
    private final Map<UUID, List<Step>> steps = new HashMap<>();
    private final Map<UUID, Step> inverses = new HashMap<>();
    private final Map<UUID, Approval> approvals = new HashMap<>();
    private final Map<UUID, ApprovalGroup> approvalGroups = new HashMap<>();
    private final List<BuildAction> pending = new ArrayList<>();
    // Never put disk receipts into the pending, live action, or live conversation indexes.
    private final Map<UUID, BuildAction> previous = new HashMap<>();
    private final java.util.TreeMap<Long, BuildAction> timeline = new java.util.TreeMap<>();
    private final Map<UUID, Long> sequence = new HashMap<>();
    private boolean archiveEnabled = true;

    public record Approval(UUID id, String conversation, List<UUID> members) {
        public Approval {
            members = List.copyOf(members);
            if (conversation.isEmpty() || members.isEmpty() || Set.copyOf(members).size() != members.size()) {
                throw new IllegalArgumentException("Invalid approval");
            }
        }
    }

    private record ApprovalGroup(Approval approval, Set<UUID> members) {
        ApprovalGroup(Approval approval) {
            this(approval, Set.copyOf(approval.members()));
        }
    }

    public Approval approvalOf(UUID id) {
        return approvals.get(id);
    }

    public void approved(UUID id, String conversation, List<BuildAction> batch) {
        var approval = new Approval(id, conversation, batch.stream().map(BuildAction::id).toList());
        var design = batch.getFirst().design();
        if (design == null || approvalGroups.containsKey(id)) {
            throw new IllegalArgumentException("Invalid approval");
        }
        for (var action : batch) {
            if (actions.get(action.id()) != action || !design.equals(action.design()) || action.staged()
                    || action.phase() != BuildAction.Phase.QUEUED || !belongs(action, approval)
                    || approvals.containsKey(action.id()) || inverses.containsKey(action.id())) {
                throw new IllegalArgumentException("Invalid approved action");
            }
        }
        approvalGroups.put(id, new ApprovalGroup(approval));
        for (var action : batch) {
            approvals.put(action.id(), approval);
        }
    }

    private boolean belongs(BuildAction action, Approval approval) {
        return owner.equals(action.owner()) && approval.conversation().equals(action.conversation());
    }

    public record Inverse(UUID original, boolean undone, List<UUID> companions) {
        public Inverse(UUID original, boolean undone) {
            this(original, undone, List.of());
        }

        public Inverse {
            companions = List.copyOf(companions);
            if (companions.contains(original) || Set.copyOf(companions).size() != companions.size()) {
                throw new IllegalArgumentException("Invalid inverse sources");
            }
        }
    }

    public Inverse inverseOf(UUID id) {
        var step = inverses.get(id);
        return step == null ? null : step.inverse();
    }

    public BuildAction original(UUID id) {
        var restored = archiveEnabled ? previous.get(id) : null;
        return restored == null ? get(id) : restored;
    }

    public boolean recoverable(UUID id) {
        return archiveEnabled && previous.containsKey(id) || contains(id);
    }

    public void archiveEnabled(boolean enabled) {
        archiveEnabled = enabled;
    }

    void restore(BuildAction action, Inverse inverse, long order) {
        restore(action, inverse, order, null);
    }

    void restore(BuildAction action, Inverse inverse, long order, Approval approval) {
        if (!owner.equals(action.owner()) || !action.finished() || !archiveEnabled || recoverable(action.id())
                || timeline.containsKey(order)) {
            throw new IllegalArgumentException("Invalid archived action");
        }
        if (approval != null) {
            var group = approvalGroups.get(approval.id());
            if (group == null) {
                group = new ApprovalGroup(approval);
            }
            if (inverse != null || !belongs(action, approval) || !group.members().contains(action.id())
                    || !group.approval().equals(approval)) {
                throw new IllegalArgumentException("Invalid archived approval");
            }
            approvalGroups.putIfAbsent(approval.id(), group);
            approvals.put(action.id(), group.approval());
        }
        if (inverse != null) {
            checkArchivedSource(inverse.original(), order);
            var group = approvals.get(inverse.original());
            for (var other : inverse.companions()) {
                checkArchivedSource(other, order);
                if (group == null || group != approvals.get(other)) {
                    throw new IllegalArgumentException("Unrelated archived inverse sources");
                }
            }
            recordInverse(action, inverse, order, false);
        }
        previous.put(action.id(), action);
        sequence.put(action.id(), order);
        timeline.put(order, action);
    }

    private void checkArchivedSource(UUID original, long order) {
        if (!previous.containsKey(original) || inverses.containsKey(original) || sequence.get(original) >= order) {
            throw new IllegalArgumentException("Missing original for archived inverse");
        }
    }

    private void recordInverse(BuildAction action, Inverse inverse, long order, boolean fullUndo) {
        var step = new Step(inverse, action, fullUndo);
        recordStep(inverse.original(), step, order);
        for (var other : inverse.companions()) {
            recordStep(other, step, order);
        }
        inverses.put(action.id(), step);
    }

    private void recordStep(UUID id, Step step, long order) {
        var chain = steps.computeIfAbsent(id, ignored -> new ArrayList<>());
        int index = chain.size();
        while (index > 0 && sequence.getOrDefault(chain.get(index - 1).action().id(), Long.MAX_VALUE) > order) {
            index--;
        }
        chain.add(index, step);
    }

    HistoryStorage storage() {
        return storage;
    }

    private Iterable<BuildAction> newestFirst() {
        if (!archiveEnabled || previous.isEmpty()) {
            return actions.reversed().values();
        }
        return () -> java.util.stream.Stream.concat(actions.reversed().values().stream(),
                timeline.descendingMap().values().stream()).iterator();
    }

    public BuildHistory(UUID owner) {
        this(owner, new HistoryStorage());
    }

    public BuildHistory(UUID owner, HistoryStorage storage) {
        this.owner = owner;
        this.storage = storage;
    }

    public BuildAction add(BuildAction action) {
        if (!owner.equals(action.owner())) {
            throw new IllegalArgumentException("Mismatched action owner");
        }
        if (!actions.containsKey(action.id()) && action.edits().size() > EditPages.THRESHOLD) {
            action.persist();
        }

        var existing = actions.putIfAbsent(action.id(), action);
        if (existing != null) {
            return existing;
        }
        action.storage(storage);
        conversations.computeIfAbsent(action.conversation(), ignored -> new ArrayList<>()).add(action);
        agents.computeIfAbsent(action.agent(), ignored -> new ArrayList<>()).add(action);
        pending.add(action);
        return action;
    }

    public BuildAction get(UUID id) {
        var action = actions.get(id);
        if (action == null) {
            throw new IllegalArgumentException("No action with that id in this project");
        }

        return action;
    }

    public boolean contains(UUID id) {
        return actions.containsKey(id);
    }

    public boolean isInverse(UUID id) {
        return inverses.containsKey(id);
    }

    public Collection<BuildAction> actions() {
        return Collections.unmodifiableCollection(actions.values());
    }

    public List<BuildAction> conversation(String id) {
        return Collections.unmodifiableList(conversations.getOrDefault(id, List.of()));
    }

    public List<BuildAction> agent(String id) {
        return Collections.unmodifiableList(agents.getOrDefault(id, List.of()));
    }

    public List<BuildAction> pending() {
        return Collections.unmodifiableList(pending);
    }

    public BuildAction tick(ServerLevel level, ServerPlayer player) {
        for (var action : pending) {
            if (action.phase() != BuildAction.Phase.PREVIEW) {
                advance(action, level, player, 4096);
                return action;
            }
        }

        return null;
    }

    public int advance(BuildAction action, ServerLevel level, ServerPlayer player, int allowance) {
        if (!pending.remove(action)) {
            return 0;
        }

        boolean available = allowance > 0 && pending.stream().map(BuildAction::activeTransport).filter(Objects::nonNull)
                .distinct().limit(MAX_CONCURRENT).count() < MAX_CONCURRENT;
        int sent = available || action.inFlight() ? action.tick(level, player, available ? allowance : 0) : 0;
        if (!action.finished()) {
            pending.add(action);
        }
        return sent;
    }

    public void stopAll(String reason) {
        pending.forEach(action -> action.stop(reason));
        pending.removeIf(BuildAction::finished);
    }

    public UUID latest(boolean redo, BlockBox area, List<BlockBox> protectedAreas) {
        return latest(redo, area, protectedAreas, a -> true);
    }

    public UUID latest(boolean redo, BlockBox area, List<BlockBox> protectedAreas, Predicate<BuildAction> owned) {
        var states = new HashMap<UUID, Map<BlockPos, State>>();
        var approvalChoices = new HashMap<UUID, Set<UUID>>();
        Predicate<BlockPos> selected = pos -> eligible(pos, area, protectedAreas);
        RestoredVersions versions = null;
        for (var candidate : newestFirst()) {
            var step = inverses.get(candidate.id());
            if (!owned.test(candidate) || !candidate.finished() || candidate.changes().isEmpty()
                    || (redo ? step == null || !step.undone() : step != null)
                    || !overlaps(candidate, area)) {
                continue;
            }

            var originalId = redo ? step.original() : candidate.id();
            var chain = steps.getOrDefault(originalId, List.of());
            if (!recoverable(originalId) || hasPendingStep(chain)) {
                continue;
            }
            var original = redo ? original(originalId) : candidate;
            var approval = approvalOf(originalId);
            if (approval != null && approval.members().size() > 1) {
                var undo = redo ? candidate.id() : null;
                var choices = approvalChoices.computeIfAbsent(redo ? undo : approval.id(),
                        ignored -> restorableSources(approval, redo, area, selected, undo, owned));
                if (choices.contains(originalId)) {
                    return originalId;
                }
                if (redo) {
                    for (var other : step.inverse().companions()) {
                        if (choices.contains(other)) {
                            return other;
                        }
                    }
                }
                continue;
            }
            var positions = chain.isEmpty()
                    ? null
                    : redo
                            ? states.computeIfAbsent(originalId, id -> positions(original, chain, area, selected, true))
                            : positions(original, chain, area, selected, true);
            Map<BlockPos, Edit> linked = null;
            for (var change : original.changes()) {
                var pos = change.pos();
                var current = change.after();
                if (positions == null) {
                    if (!selected(change, selected)) {
                        continue;
                    }
                } else {
                    var state = positions.get(pos);
                    if (state == null || (redo ? !candidate.id().equals(state.undoneBy()) : state.undoneBy() != null)) {
                        continue;
                    }
                    if (state.rejected() != null) {
                        if (versions == null) {
                            versions = restoredVersions(area, selected);
                        }
                        if (state.rejected().equals(versions.latest(state.rejected()))) {
                            continue;
                        }
                    }
                    current = state.expected();
                }
                var target = redo ? change.after().image() : change.before().image();
                if (current.image().equals(target)) {
                    continue;
                }
                var edit = new Edit(pos, current, target);
                if (BlockLinks.partner(edit) == null) {
                    return originalId;
                }
                if (linked == null) {
                    linked = new HashMap<>();
                }
                linked.put(pos, edit);
                var guard = companion(change);
                if (guard != null) {
                    linked.putIfAbsent(guard.pos(), guard);
                }
            }
            if (linked != null) {
                if (positions != null || area != null || !protectedAreas.isEmpty()) {
                    excludeDetachedPartners(original, linked.keySet());
                }
                if (restorable(linked)) {
                    return originalId;
                }
            }
        }

        throw new IllegalStateException(redo ? "Nothing to redo in this project" : "Nothing to undo in this project");
    }

    private Set<UUID> restorableSources(Approval approval, boolean redo, BlockBox area, Predicate<BlockPos> selected,
            UUID undoneBy, Predicate<BuildAction> owned) {
        var result = new HashSet<UUID>();
        var linked = new HashMap<BlockPos, Edit>();
        var sources = new HashMap<BlockPos, Candidate>();
        var blocked = new HashMap<BlockPos, String>();
        for (var id : approval.members()) {
            if (!recoverable(id) || approval != approvalOf(id) || hasPendingStep(chain(id))) {
                continue;
            }
            var source = original(id);
            if (!source.finished() || !owned.test(source) || !overlaps(source, area)) {
                continue;
            }
            for (var candidate : candidates(source, redo, area, selected, undoneBy, true, false).values()) {
                var edit = candidate.edit();
                if (BlockLinks.partner(edit) == null) {
                    result.add(id);
                } else if (linked.putIfAbsent(edit.pos(), edit) == null) {
                    sources.put(edit.pos(), candidate);
                } else {
                    blocked.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                }
            }
        }
        sources.values().forEach(candidate -> addGuard(candidate.guard(), linked, blocked));
        recordIncomplete(linked, blocked);
        if (!blocked.isEmpty()) {
            NativeBatch.propagateConflicts(linked, blocked);
        }
        sources.forEach((pos, candidate) -> {
            if (!blocked.containsKey(pos)) {
                result.add(candidate.source().id());
            }
        });
        return result;
    }

    // A biome-only receipt may not expose its link to an excluded block-entity data change.
    private static void excludeDetachedPartners(BuildAction original, Set<BlockPos> included) {
        for (var change : original.changes()) {
            var before = change.before().image();
            var after = change.after().image();
            if (before.state() == after.state() && !before.sameBlock(after) && !included.contains(change.pos())) {
                var partner = BlockLinks.partner(change.pos(), before.state());
                if (partner != null) {
                    included.remove(partner);
                }
            }
        }
    }

    private static boolean restorable(Map<BlockPos, Edit> linked) {
        var incomplete = new HashMap<BlockPos, String>();
        recordIncomplete(linked, incomplete);
        if (!incomplete.isEmpty()) {
            NativeBatch.propagateConflicts(linked, incomplete);
        }
        return linked.values().stream().anyMatch(e -> !e.guard() && !incomplete.containsKey(e.pos()));
    }

    private static void recordIncomplete(Map<BlockPos, Edit> linked, Map<BlockPos, String> incomplete) {
        var complete = BlockLinks.completeness(linked);
        for (var edit : linked.values()) {
            if (!complete.test(edit)) {
                incomplete.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
            }
        }
    }

    private static boolean selected(Change change, Predicate<BlockPos> selected) {
        return selected.test(change.pos()) && (change.companion() == null || selected.test(change.companionPos()));
    }

    private static Edit companion(Change change) {
        var observed = change.companion();
        return observed == null ? null : new Edit(change.companionPos(), observed, observed.image());
    }

    /** Whether the full receipt has a reverse candidate, before any live access or version checks. */
    public boolean undoAvailable(UUID id) {
        if (!recoverable(id) || isInverse(id)) {
            return false;
        }
        var original = original(id);
        var chain = chain(id);
        if (!inverseReady(original, chain)) {
            return false;
        }

        var changes = original.changes();
        if (changes.isEmpty()) {
            return false;
        }

        // An incomplete link can reject even a neighboring write that has no outgoing link.
        if (hasLinkedChanges(original, chain)) {
            return !selectInverse(original, false, null, ALL_POSITIONS, false).edits().isEmpty();
        }
        var positions = chain.isEmpty() ? null : positions(original, chain, null, ALL_POSITIONS, false);
        for (var change : changes.reversed()) {
            var state = positions == null ? null : positions.get(change.pos());
            if (positions != null && (state == null || state.undoneBy() != null)) {
                continue;
            }
            var expected = state == null ? change.after() : state.expected();
            if (inverseTarget(change, expected, false) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLinkedChanges(BuildAction original, List<Step> chain) {
        if (original.hasLinkedChanges()) {
            return true;
        }
        for (var step : chain) {
            if (step.action().hasLinkedChanges()) {
                return true;
            }
        }
        return false;
    }

    /** Track undo and redo state per position. */
    public BuildAction inverse(UUID request, UUID originalId, boolean redo, BlockBox area, String agent) {
        return inverse(request, originalId, redo, area, agent, List.of());
    }

    public BuildAction inverse(UUID request, UUID originalId, boolean redo, BlockBox area, String agent,
            List<BlockBox> protectedAreas) {
        return inverse(request, originalId, redo, area, agent, protectedAreas, ignored -> {
        });
    }

    public BuildAction inverse(UUID request, UUID originalId, boolean redo, BlockBox area, String agent,
            List<BlockBox> protectedAreas, Consumer<List<Edit>> verify) {
        return inverse(request, originalId, redo, area, agent, protectedAreas, verify, ignored -> {
        });
    }

    public BuildAction inverse(UUID request, UUID originalId, boolean redo, BlockBox area, String agent,
            List<BlockBox> protectedAreas, Consumer<List<Edit>> verify, Consumer<BuildAction> verifySource) {
        if (actions.containsKey(request)) {
            return get(request);
        }
        var source = inverses.get(originalId);
        if (source != null) {
            throw new IllegalArgumentException("Use the original action for undo or redo: " + source.original());
        }
        var original = original(originalId);
        if (!inverseReady(original, chain(originalId))) {
            throw new IllegalStateException("Wait for this action to finish or stop it before undoing");
        }

        Predicate<BlockPos> selected = pos -> eligible(pos, area, protectedAreas);
        var selection = selectInverse(original, redo, area, selected, area != null || !protectedAreas.isEmpty());
        if (selection.edits().isEmpty()) {
            throw new IllegalArgumentException("No recorded changes to restore in this area");
        }

        var plan = plan(original, selection);
        plan.sources().forEach(verifySource);
        verify.accept(plan.edits());
        var label = (redo ? "Redo " : "Undo ") + original.label();
        var inverse = BuildAction.restoration(request, owner, agent, label, 256, plan.edits());
        if (redo) {
            inverse.applyProtections(plan.sources());
        } else {
            plan.sources().forEach(inverse::reverseOf);
        }
        var companions = plan.sources().stream().map(BuildAction::id).filter(id -> !id.equals(originalId)).toList();
        var receipt = new Inverse(originalId, !redo, companions);
        try {
            if (plan.edits().size() > EditPages.THRESHOLD) {
                inverse.persist();
            }
            inverse.prepareRestoration();
            add(inverse);
        } catch (RuntimeException failure) {
            inverse.releaseStorage();
            throw failure;
        }
        recordInverse(inverse, receipt, Long.MAX_VALUE, !redo && area == null);
        return inverse;
    }

    /** Stopped plans can be abandoned only after an uncropped undo proves every actual effect was reverted. */
    public List<UUID> abandonedActions(BuildAction inverse) {
        var step = inverses.get(inverse.id());
        if (step == null || step.action() != inverse || !step.fullUndo()
                || inverse.phase() != BuildAction.Phase.COMPLETE || inverse.unconfirmed() != 0
                || !inverse.skipped().isEmpty() || inverse.plannedWrites() != inverse.changes().size()) {
            return List.of();
        }

        var candidates = new ArrayList<BuildAction>();
        addStoppedSource(step, step.original(), candidates);
        for (var id : step.inverse().companions()) {
            addStoppedSource(step, id, candidates);
        }
        if (candidates.isEmpty()) {
            return List.of();
        }

        var restored = new HashMap<BlockPos, Change>();
        for (var change : inverse.changes()) {
            restored.put(change.pos(), change);
        }
        var abandoned = new ArrayList<UUID>();
        for (var source : candidates) {
            if (source.changes().stream().allMatch(change -> reversed(change, restored.get(change.pos())))) {
                abandoned.add(source.id());
            }
        }
        return abandoned;
    }

    private void addStoppedSource(Step undo, UUID id, List<BuildAction> candidates) {
        if (!recoverable(id) || chain(id).getLast() != undo) {
            return;
        }
        var source = original(id);
        if (source.phase() == BuildAction.Phase.STOPPED && source.unconfirmed() == 0 && source.skipped().isEmpty()
                && !source.changes().isEmpty()
                && ("Stopped by player".equals(source.reason()) || "Stopped by model".equals(source.reason()))) {
            candidates.add(source);
        }
    }

    private static boolean reversed(Change change, Change reversal) {
        return matchesRestoration(reversal, change, true) && advanced(reversal)
                && reversal.before().image().equals(change.after().image());
    }

    private record InversePlan(List<Edit> edits, List<BuildAction> sources) {
    }

    private record Candidate(Edit edit, Edit guard, BuildAction source, UUID undoneBy) {
    }

    private record InverseSelection(Map<BlockPos, Edit> edits, Map<BlockPos, Candidate> sources) {
        private static final InverseSelection EMPTY = new InverseSelection(Map.of(), Map.of());
    }

    private static boolean inverseReady(BuildAction original, List<Step> chain) {
        return original.finished() && original.unconfirmed() == 0 && !hasPendingStep(chain);
    }

    private InverseSelection selectInverse(BuildAction original, boolean redo, BlockBox area,
            Predicate<BlockPos> selected, boolean cropped) {
        var roots = candidates(original, redo, area, selected, null, false, false);
        if (roots.isEmpty()) {
            return InverseSelection.EMPTY;
        }

        var pending = new LinkedHashMap<BlockPos, Edit>();
        var linked = new ArrayDeque<Candidate>();
        for (var root : roots.values()) {
            var edit = root.edit();
            if (BlockLinks.partner(edit) != null) {
                linked.add(root);
            }
            pending.put(edit.pos(), edit);
        }
        if (linked.isEmpty()) {
            return new InverseSelection(pending, Map.of());
        }

        var approval = approvalOf(original.id());
        var sources = new HashMap<BlockPos, Candidate>();
        var blocked = new HashMap<BlockPos, String>();
        var bySource = new HashMap<UUID, Map<BlockPos, Candidate>>();
        var index = new Long2IntOpenHashMap[1];
        // Index the approval only when a selected receipt actually needs a possible cross-action partner.
        Function<BlockPos, Candidate> candidateAt = pos -> {
            var root = roots.get(pos);
            if (root != null || approval == null || approval.members().size() == 1) {
                return root;
            }
            if (index[0] == null) {
                index[0] = linkedChanges(approval, selected);
            }
            int member = index[0].get(pos.asLong());
            if (member <= 0) {
                return null;
            }
            var id = approval.members().get(member - 1);
            if (id.equals(original.id())) {
                return null;
            }
            return bySource.computeIfAbsent(id, key -> hasPendingStep(chain(key))
                    ? Map.of()
                    : candidates(original(key), redo, area, selected, null, false, true)).get(pos);
        };
        Function<BlockPos, Edit> editAt = pos -> {
            var candidate = candidateAt.apply(pos);
            return candidate == null ? null : candidate.edit();
        };
        while (!linked.isEmpty()) {
            var candidate = linked.remove();
            var edit = candidate.edit();
            if (sources.putIfAbsent(edit.pos(), candidate) != null) {
                continue;
            }
            pending.put(edit.pos(), edit);
            addGuard(candidate.guard(), pending, blocked);
            BlockLinks.visitMembers(edit, editAt, pos -> {
                var next = candidateAt.apply(pos);
                if (next != null) {
                    if (!Objects.equals(candidate.undoneBy(), next.undoneBy())) {
                        blocked.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                        blocked.put(pos, NativeBatch.LINKED_BLOCK_CHANGED);
                    } else if (!roots.containsKey(pos) && !sources.containsKey(pos)) {
                        linked.add(next);
                    }
                }
            });
        }

        // Keep native atomic rejection for an explicit crop of a single biome receipt.
        if (!cropped || (approval != null && approval.members().size() > 1)
                || pending.values().stream()
                        .anyMatch(e -> !e.onlyBiome() && !e.guard() && BlockLinks.partner(e) != null)) {
            recordIncomplete(pending, blocked);
        }
        if (!blocked.isEmpty()) {
            NativeBatch.propagateConflicts(pending, blocked);
            pending.keySet().removeAll(blocked.keySet());
        }
        // An inverse must still contain a selected write from its primary receipt.
        for (var pos : roots.keySet()) {
            var edit = pending.get(pos);
            if (edit != null && !edit.guard()) {
                return new InverseSelection(pending, sources);
            }
        }
        return InverseSelection.EMPTY;
    }

    private InversePlan plan(BuildAction original, InverseSelection selection) {
        var pending = selection.edits();
        var contributors = new LinkedHashSet<BuildAction>();
        contributors.add(original);
        var edits = new ArrayList<>(pending.values());
        if (!steps.isEmpty()) {
            // The required observations include read-only guards, which can lie outside the original's writes.
            BlockBox bounds = null;
            for (var pos : pending.keySet()) {
                bounds = bounds == null ? BlockBox.of(pos) : bounds.include(pos);
            }
            var versions = restoredVersions(bounds, pending::containsKey);
            edits.replaceAll(edit -> {
                var current = versions.latest(edit.before());
                return current == edit.before() ? edit : new Edit(edit.pos(), current, edit.target());
            });
        }
        for (var pos : pending.keySet()) {
            var source = selection.sources().get(pos);
            if (source != null) {
                contributors.add(source.source());
            }
        }
        return new InversePlan(Collections.unmodifiableList(edits), List.copyOf(contributors));
    }

    private static void addGuard(Edit guard, Map<BlockPos, Edit> edits, Map<BlockPos, String> blocked) {
        if (guard != null) {
            var prior = edits.putIfAbsent(guard.pos(), guard);
            if (prior != null && prior.guard() && !prior.equals(guard)) {
                blocked.put(guard.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
            }
        }
    }

    private Long2IntOpenHashMap linkedChanges(Approval approval, Predicate<BlockPos> selected) {
        var index = new Long2IntOpenHashMap();
        for (int i = 0; i < approval.members().size(); i++) {
            var id = approval.members().get(i);
            if (!recoverable(id) || approval != approvalOf(id)) {
                continue;
            }
            var action = original(id);
            if (!action.finished()) {
                continue;
            }
            for (var change : action.changes()) {
                if (selected.test(change.pos()) && BlockLinks.linked(change)) {
                    if (index.putIfAbsent(change.pos().asLong(), i + 1) != 0) {
                        index.put(change.pos().asLong(), -1);
                    }
                }
            }
        }
        return index;
    }

    private Map<BlockPos, Candidate> candidates(BuildAction original, boolean redo, BlockBox area,
            Predicate<BlockPos> selected, UUID undoneBy, boolean automatic, boolean onlyLinked) {
        var chain = chain(original.id());
        var changes = original.changes();
        if (changes.isEmpty() || !overlaps(original, area) || (redo && chain.isEmpty())) {
            return Map.of();
        }
        var positions = chain.isEmpty() ? null : positions(original, chain, area, selected, automatic);
        if (positions != null) {
            positions.values().removeIf(state -> (state.undoneBy() != null) != redo
                    || (undoneBy != null && !undoneBy.equals(state.undoneBy())));
            if (positions.isEmpty()) {
                return Map.of();
            }
            if (positions.size() < changes.size()) {
                excludeDetachedPartners(original, positions.keySet());
            }
        }
        RestoredVersions versions = null;
        var edits = new LinkedHashMap<BlockPos, Candidate>();
        for (var change : redo ? changes : changes.reversed()) {
            var current = positions == null ? null : positions.get(change.pos());
            if (positions == null ? !selected(change, selected) : current == null) {
                continue;
            }
            if (automatic && current != null && current.rejected() != null) {
                if (versions == null) {
                    versions = restoredVersions(area, selected);
                }
                if (current.rejected().equals(versions.latest(current.rejected()))) {
                    continue;
                }
            }
            var expected = current == null ? change.after() : current.expected();
            var target = inverseTarget(change, expected, redo);
            if (target == null) {
                continue;
            }
            var edit = new Edit(change.pos(), expected, target);
            if (!onlyLinked || BlockLinks.partner(edit) != null) {
                edits.put(change.pos(), new Candidate(edit, companion(change), original,
                        current == null ? null : current.undoneBy()));
            }
        }
        if (positions == null && !edits.isEmpty() && edits.size() < changes.size()) {
            excludeDetachedPartners(original, edits.keySet());
        }
        return edits;
    }

    private static BlockImage inverseTarget(Change change, ObservedBlock expected, boolean redo) {
        var target = (redo ? change.after() : change.before()).image();
        return target.equals(expected.image()) ? null : target;
    }

    private List<Step> chain(UUID id) {
        return steps.getOrDefault(id, List.of());
    }

    private static boolean hasPendingStep(List<Step> chain) {
        return !chain.isEmpty() && !chain.getLast().action().finished();
    }

    private static boolean eligible(BlockPos pos, BlockBox area, List<BlockBox> protectedAreas) {
        return (area == null || area.contains(pos)) && protectedAreas.stream().noneMatch(box -> box.contains(pos));
    }

    private static boolean overlaps(BuildAction action, BlockBox area) {
        return area == null || action.bounds() != null && action.bounds().aabb().intersects(area.aabb());
    }

    private RestoredVersions restoredVersions(BlockBox area, Predicate<BlockPos> selected) {
        var restorations = new ArrayList<Restoration>();
        for (var step : inverses.values()) {
            if (!recoverable(step.action().id()) || !recoverable(step.original()) || !overlaps(step.action(), area)
                    || step.inverse().companions().stream().anyMatch(id -> !recoverable(id))) {
                continue;
            }
            var batch = restorationCandidates(step, selected);
            if (batch.selected().isEmpty()) {
                continue;
            }

            var needed = new HashSet<>(batch.partners().keySet());
            for (var change : batch.selected()) {
                needed.add(change.pos());
            }
            var originals = confirmedChanges(original(step.original()), needed);
            for (var id : step.inverse().companions()) {
                for (var entry : confirmedChanges(original(id), needed).entrySet()) {
                    originals.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
            var rejectedBelts = rejectedBeltRestorations(batch, originals);
            for (var change : batch.selected()) {
                var first = originals.get(change.pos());
                if (matchesRestoration(change, first, batch.undone())
                        && !rejectedBelts.contains(change.pos())
                        && batch.partnerConfirmed(partner(change, change.before()), originals)
                        && batch.partnerConfirmed(partner(change, change.after()), originals)) {
                    var source = batch.undone() ? first.after() : first.before();
                    var target = batch.undone() ? first.before() : first.after();
                    restorations.add(new Restoration(change, source, target));
                }
            }
        }
        // Receipts from different actions can interleave. Sort the derived restorations, never the receipts.
        restorations.sort(Comparator.comparingLong(restoration -> restoration.change().after().revision()));
        var versions = new RestoredVersions();
        restorations.forEach(versions::record);
        return versions;
    }

    private static RestorationCandidates restorationCandidates(Step step, Predicate<BlockPos> selected) {
        var action = step.action();
        var skipped = action.skipped();
        var changes = action.changes();
        var candidates = new ArrayList<Change>();
        var linked = new HashSet<BlockPos>();
        boolean belts = false;
        for (var change : changes) {
            if (!selected.test(change.pos()) || skipped.containsKey(change.pos()) || !advanced(change)) {
                continue;
            }

            candidates.add(change);
            belts |= beltRestoration(change);
            var beforePartner = partner(change, change.before());
            var afterPartner = partner(change, change.after());
            if (beforePartner != null) {
                linked.add(beforePartner);
            }

            if (afterPartner != null) {
                linked.add(afterPartner);
            }
        }
        Map<BlockPos, Change> partners = Map.of();
        if (belts || !linked.isEmpty()) {
            partners = new HashMap<>();
            for (var change : changes) {
                if ((linked.contains(change.pos()) || belts && beltRestoration(change))
                        && !skipped.containsKey(change.pos()) && advanced(change)) {
                    partners.put(change.pos(), change);
                }
            }
        }

        return new RestorationCandidates(step.undone(), candidates, partners);
    }

    private static boolean beltRestoration(Change change) {
        var before = change.before().image().state();
        var after = change.after().image().state();
        return before != after && (BlockLinks.isBelt(before) || BlockLinks.isBelt(after));
    }

    private static Set<BlockPos> rejectedBeltRestorations(RestorationCandidates batch,
            Map<BlockPos, Change> originals) {
        Map<BlockPos, Edit> belts = null;
        for (var change : batch.partners().values()) {
            if (beltRestoration(change)) {
                if (belts == null) {
                    belts = new HashMap<>();
                }
                belts.put(change.pos(), new Edit(change.pos(), change.before(), change.after().image()));
            }
        }
        if (belts == null) {
            return Set.of();
        }
        var rejected = new HashMap<BlockPos, Boolean>();
        var complete = BlockLinks.completeness(belts);
        for (var edit : belts.values()) {
            var pos = edit.pos();
            if (!complete.test(edit)
                    || !matchesRestoration(batch.partners().get(pos), originals.get(pos), batch.undone())) {
                rejected.put(pos, true);
            }
        }
        NativeBatch.propagateConflicts(belts, rejected, same -> same);
        return rejected.keySet();
    }

    private static BlockPos partner(Change change, ObservedBlock observation) {
        // Biome-only receipts do not require another structural write.
        return change.companion() != null || change.before().image().sameBlock(change.after().image())
                ? null
                : BlockLinks.partner(change.pos(), observation.image().state());
    }

    private static boolean advanced(Change change) {
        return change.after().revision() > change.before().revision();
    }

    private static boolean matchesRestoration(Change change, Change original, boolean undone) {
        return change != null && original != null
                && change.after().image().equals((undone ? original.before() : original.after()).image());
    }

    private static Map<BlockPos, Change> confirmedChanges(BuildAction action, Set<BlockPos> needed) {
        var confirmed = new HashMap<BlockPos, Change>();
        var skipped = action.skipped();
        for (var change : action.changes()) {
            if (needed.contains(change.pos()) && !skipped.containsKey(change.pos())) {
                confirmed.put(change.pos(), change);
            }
        }

        return confirmed;
    }

    private static Map<BlockPos, State> positions(BuildAction original, List<Step> chain, BlockBox area,
            Predicate<BlockPos> selected, boolean automatic) {
        var positions = new HashMap<BlockPos, State>();
        if (!overlaps(original, area)) {
            return positions;
        }

        for (var change : original.changes()) {
            if (!change.before().image().equals(change.after().image()) && selected(change, selected)) {
                positions.put(change.pos(), new State(change.after(), null, null));
            }
        }

        for (var step : chain) {
            var action = step.action();
            if (!overlaps(action, area)) {
                continue;
            }

            for (var change : action.changes()) {
                // A partial write can report a failure and still have an observed image to reverse.
                if (positions.containsKey(change.pos())) {
                    positions.put(change.pos(), new State(change.after(), step.undone() ? action.id() : null, null));
                }
            }
            if (automatic) {
                var skipped = action.skipped();
                if (skipped.containsValue(NativeBatch.CHANGED_SINCE_READ)) {
                    recordConflicts(positions, action, skipped);
                }
            }
        }

        return positions;
    }

    // Index rejected tail positions once so a linked chain does not require repeated scans.
    private static void recordConflicts(Map<BlockPos, State> positions, BuildAction action,
            Map<BlockPos, String> skipped) {
        var pages = action.pages();
        var queue = new ArrayDeque<BlockPos>();
        int direct = 0;
        var candidates = positions.size() <= skipped.size() ? positions.keySet() : skipped.keySet();
        for (var pos : candidates) {
            var state = positions.get(pos);
            if (state == null) {
                continue;
            }
            var reason = skipped.get(pos);
            if (NativeBatch.LINKED_BLOCK_CHANGED.equals(reason)) {
                queue.add(pos);
            } else if (NativeBatch.CHANGED_SINCE_READ.equals(reason)) {
                var edit = pages == null ? null : pages.find(pos);
                if (edit == null) {
                    direct++;
                } else {
                    positions.put(pos, state.withConflict(edit.before()));
                }
            }
        }
        if (queue.isEmpty() && direct == 0) {
            return;
        }

        var edits = action.edits();
        var index = new Long2IntOpenHashMap();
        index.defaultReturnValue(-1);
        for (int i = pages == null ? 0 : pages.size(); i < edits.size(); i++) {
            var edit = edits.get(i);
            var pos = edit.pos();
            var reason = skipped.get(pos);
            if (NativeBatch.CHANGED_SINCE_READ.equals(reason)) {
                var state = positions.get(pos);
                if (state != null) {
                    positions.put(pos, state.withConflict(edit.before()));
                    if (--direct == 0 && queue.isEmpty()) {
                        return;
                    }
                }
            } else if (!NativeBatch.LINKED_BLOCK_CHANGED.equals(reason)) {
                continue;
            }
            if (!queue.isEmpty() && BlockLinks.partner(edit) != null) {
                index.put(pos.asLong(), i);
            }
        }

        // Walk the reachable rejected groups to distinguish stale revisions from permission failures.
        var rejected = new HashMap<BlockPos, Edit>();
        var conflicts = new HashMap<BlockPos, ObservedBlock>();
        while (!queue.isEmpty()) {
            var pos = queue.remove();
            int i = index.remove(pos.asLong());
            if (i < 0) {
                continue;
            }
            var edit = edits.get(i);
            rejected.put(pos, edit);
            if (NativeBatch.CHANGED_SINCE_READ.equals(skipped.get(pos))) {
                conflicts.put(pos, edit.before());
            }
            BlockLinks.visitMembers(edit, other -> {
                int offset = index.get(other.asLong());
                if (offset >= 0) {
                    return edits.get(offset);
                }
                return rejected.get(other);
            }, queue::add);
            if (edit.changesBiome()) {
                queue.add(BiomePatch.previous(pos));
            }
        }
        // The stale observation blocks the entire linked group until the conflicting cell is restored.
        NativeBatch.propagateConflicts(rejected, conflicts, cause -> cause);
        conflicts.forEach((pos, cause) -> positions.computeIfPresent(pos, (p, state) -> state.withConflict(cause)));
    }

    private record Step(Inverse inverse, BuildAction action, boolean fullUndo) {
        UUID original() {
            return inverse.original();
        }

        boolean undone() {
            return inverse.undone();
        }
    }

    private record State(ObservedBlock expected, UUID undoneBy, ObservedBlock rejected) {
        State withConflict(ObservedBlock observation) {
            return new State(expected, undoneBy, observation);
        }
    }

    private record Restoration(Change change, ObservedBlock source, ObservedBlock target) {
    }

    private record RestorationCandidates(boolean undone, List<Change> selected, Map<BlockPos, Change> partners) {
        boolean partnerConfirmed(BlockPos pos, Map<BlockPos, Change> originals) {
            return pos == null || matchesRestoration(partners.get(pos), originals.get(pos), undone);
        }
    }

    private static final class RestoredVersions {
        // Revisions are unique across positions. Keep the image in each key for an exact comparison.
        private final Map<ObservedBlock, ObservedBlock> origins = new HashMap<>();
        private final Map<ObservedBlock, ObservedBlock> latest = new HashMap<>();

        void record(Restoration restoration) {
            var change = restoration.change();
            if (origin(change.before()).equals(origin(restoration.source()))) {
                var restored = origin(restoration.target());
                origins.put(change.after(), restored);
                latest.put(restored, change.after());
            }
        }

        private ObservedBlock origin(ObservedBlock observation) {
            return origins.getOrDefault(observation, observation);
        }

        ObservedBlock latest(ObservedBlock observation) {
            return latest.getOrDefault(origin(observation), observation);
        }
    }
}
