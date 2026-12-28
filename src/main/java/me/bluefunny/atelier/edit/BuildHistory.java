package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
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

    private final UUID owner;
    private final HistoryStorage storage;
    private final LinkedHashMap<UUID, BuildAction> actions = new LinkedHashMap<>();
    private final Map<String, List<BuildAction>> conversations = new HashMap<>();
    private final Map<String, List<BuildAction>> agents = new HashMap<>();
    private final Map<UUID, List<Step>> steps = new HashMap<>();
    private final Map<UUID, Step> inverses = new HashMap<>();
    private final List<BuildAction> pending = new ArrayList<>();
    // Never put disk receipts into the pending, live action, or live conversation indexes.
    private final Map<UUID, BuildAction> previous = new HashMap<>();
    private final java.util.TreeMap<Long, BuildAction> timeline = new java.util.TreeMap<>();
    private final Map<UUID, Long> sequence = new HashMap<>();
    private boolean archiveEnabled = true;

    public record Inverse(UUID original, boolean undone) {
    }

    public Inverse inverseOf(UUID id) {
        var step = inverses.get(id);
        return step == null ? null : new Inverse(step.original(), step.undone());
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

    public void clearArchive() {
        inverses.keySet().removeAll(previous.keySet());
        steps.values().removeIf(chain -> {
            chain.removeIf(step -> previous.containsKey(step.action().id()));
            return chain.isEmpty();
        });
        previous.clear();
        timeline.clear();
        sequence.clear();
    }

    void restore(BuildAction action, Inverse inverse, long order) {
        if (!owner.equals(action.owner()) || !action.finished() || !archiveEnabled || recoverable(action.id())
                || timeline.containsKey(order)) {
            throw new IllegalArgumentException("Invalid archived action");
        }
        if (inverse != null) {
            if (!previous.containsKey(inverse.original()) || inverses.containsKey(inverse.original())
                    || sequence.get(inverse.original()) >= order) {
                throw new IllegalArgumentException("Missing original for archived inverse");
            }
            var step = new Step(inverse.original(), action, inverse.undone());
            var chain = steps.computeIfAbsent(inverse.original(), ignored -> new ArrayList<>());
            int index = chain.size();
            while (index > 0 && sequence.getOrDefault(chain.get(index - 1).action().id(), Long.MAX_VALUE) > order) {
                index--;
            }
            chain.add(index, step);
            inverses.put(action.id(), step);
        }
        previous.put(action.id(), action);
        sequence.put(action.id(), order);
        timeline.put(order, action);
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

    public void advance(BuildAction action, ServerLevel level, ServerPlayer player, int allowance) {
        if (!pending.remove(action)) {
            return;
        }
        if (action.inFlight() || pending.stream().filter(BuildAction::inFlight).count() < MAX_CONCURRENT) {
            action.tick(level, player, allowance);
        }

        if (!action.finished()) {
            pending.add(action);
        }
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
            var positions = chain.isEmpty()
                    ? null
                    : redo
                            ? states.computeIfAbsent(originalId, id -> positions(original, chain, area, selected))
                            : positions(original, chain, area, selected);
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
                    linked.put(guard.pos(), guard);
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

    // A selection can cut a pair or a biome cell. Do not keep choosing an impossible
    // operation ahead of an older complete one, or retire it for a wider selection.
    // A data-only edit may rely on the other half of an unchanged pair in a different biome
    // cell. Once the first half is filtered out, the remaining paint no longer exposes the
    // dependency. Cut its ring too, before the ordinary incomplete-link check runs.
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
        for (var edit : linked.values()) {
            if (!BlockLinks.complete(edit, linked)) {
                incomplete.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
            }
        }
        if (!incomplete.isEmpty()) {
            NativeBatch.propagateConflicts(linked, incomplete);
        }
        return linked.values().stream().anyMatch(e -> !e.guard() && !incomplete.containsKey(e.pos()));
    }

    private static boolean selected(Change change, Predicate<BlockPos> selected) {
        return selected.test(change.pos()) && (change.companion() == null || selected.test(change.companionPos()));
    }

    private static Edit companion(Change change) {
        var observed = change.companion();
        return observed == null ? null : new Edit(change.companionPos(), observed, observed.image());
    }

    /** Track undo state per position. Reversing a single arch leaves the rest of the span eligible. */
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
        if (actions.containsKey(request)) {
            return get(request);
        }

        var source = inverses.get(originalId);
        if (source != null) {
            throw new IllegalArgumentException("Use the original action for undo or redo: " + source.original());
        }
        var original = original(originalId);
        var chain = steps.getOrDefault(originalId, List.of());
        if (!original.finished() || hasPendingStep(chain)) {
            throw new IllegalStateException("Wait for this action to finish or stop it before undoing");
        }

        Predicate<BlockPos> selected = pos -> eligible(pos, area, protectedAreas);
        var positions = positions(original, chain, area, selected);
        positions.values().removeIf(state -> (state.undoneBy() != null) != redo);
        if (positions.size() < original.changes().size()) {
            excludeDetachedPartners(original, positions.keySet());
        }
        if (positions.isEmpty()) {
            throw new IllegalArgumentException("No recorded changes to restore in this area");
        }

        List<Edit> edits = new ArrayList<>();
        var guards = new HashSet<BlockPos>();
        for (var change : redo ? original.changes() : original.changes().reversed()) {
            var pos = change.pos();
            var current = positions.get(pos);
            if (current != null) {
                var target = redo ? change.after().image() : change.before().image();
                var edit = new Edit(pos, current.expected(), target);
                edits.add(edit);
                var guard = companion(change);
                if (guard != null) {
                    guards.add(guard.pos());
                    edits.add(guard);
                }
            }
        }
        if (!steps.isEmpty()) {
            // A read-only companion can be outside the stored bounds of the written receipts.
            var versions = restoredVersions(area == null && guards.isEmpty() ? original.bounds() : area,
                    pos -> positions.containsKey(pos) || guards.contains(pos));
            edits.replaceAll(edit -> {
                var current = versions.latest(edit.before());
                return current == edit.before() ? edit : new Edit(edit.pos(), current, edit.target());
            });
        }

        verify.accept(edits);
        var label = (redo ? "Redo " : "Undo ") + original.label();
        var inverse = add(BuildAction.restoration(request, owner, agent, label, 256, edits));
        if (redo) {
            inverse.applyProtections(List.of(original));
        } else {
            inverse.reverseOf(original);
        }

        var step = new Step(originalId, inverse, !redo);
        inverses.put(inverse.id(), step);
        steps.computeIfAbsent(originalId, id -> new ArrayList<>()).add(step);
        return inverse;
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
        for (var entry : steps.entrySet()) {
            if (!recoverable(entry.getKey())) {
                continue;
            }
            var original = original(entry.getKey());
            if (!overlaps(original, area)) {
                continue;
            }

            var candidates = new ArrayList<RestorationCandidates>();
            var needed = new HashSet<BlockPos>();
            for (var step : entry.getValue()) {
                if (!overlaps(step.action(), area)) {
                    continue;
                }

                var batch = restorationCandidates(step, selected);
                if (batch.selected().isEmpty()) {
                    continue;
                }
                for (var change : batch.selected()) {
                    needed.add(change.pos());
                }

                needed.addAll(batch.partners().keySet());
                candidates.add(batch);
            }
            if (candidates.isEmpty()) {
                continue;
            }

            var originals = confirmedChanges(original, needed);
            for (var batch : candidates) {
                for (var change : batch.selected()) {
                    var first = originals.get(change.pos());
                    if (matchesRestoration(change, first, batch.undone())
                            && batch.partnerConfirmed(partner(change, change.before()), originals)
                            && batch.partnerConfirmed(partner(change, change.after()), originals)) {
                        var source = batch.undone() ? first.after() : first.before();
                        var target = batch.undone() ? first.before() : first.after();
                        restorations.add(new Restoration(change, source, target));
                    }
                }
            }
        }
        // An action may span several batches, so its receipts can interleave with other actions.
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
        for (var change : changes) {
            if (!selected.test(change.pos()) || skipped.containsKey(change.pos()) || !advanced(change)) {
                continue;
            }

            candidates.add(change);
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
        if (!linked.isEmpty()) {
            partners = new HashMap<>();

            for (var change : changes) {
                if (linked.contains(change.pos()) && !skipped.containsKey(change.pos()) && advanced(change)) {
                    partners.put(change.pos(), change);
                }
            }
        }

        return new RestorationCandidates(step.undone(), candidates, partners);
    }

    private static BlockPos partner(Change change, ObservedBlock observation) {
        // A biome receipt can cover just one half of an unchanged structure at the cell edge.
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
            Predicate<BlockPos> selected) {
        var positions = new HashMap<BlockPos, State>();
        if (!overlaps(original, area)) {
            return positions;
        }

        for (var change : original.changes()) {
            if (selected(change, selected)) {
                positions.put(change.pos(), new State(change.after(), null, null));
            }
        }

        for (var step : chain) {
            var action = step.action();
            if (!overlaps(action, area)) {
                continue;
            }

            var skipped = action.skipped();
            for (var change : action.changes()) {
                // Readback can reject one layer after the other was written. Keep reporting
                // the failure, but use the observed image when reversing the actual change.
                if (positions.containsKey(change.pos())) {
                    positions.put(change.pos(), new State(change.after(), step.undone() ? action.id() : null, null));
                }
            }
            if (skipped.containsValue(NativeBatch.CHANGED_SINCE_READ)) {
                recordConflicts(positions, action, skipped);
            }
        }

        return positions;
    }

    // Paged actions dispatch every linked group in the tail. Index its rejected positions once;
    // a long chain of displaced pairs must never rescan the original action for every hop.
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

        // Decode only the rejected components reachable from this selection. Replaying the native
        // walk distinguishes a stale revision from a linked skip caused by a permission denial.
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
            BlockLinks.visit(edit, other -> {
                int offset = index.get(other.asLong());
                return offset >= 0 && !edits.get(offset).onlyBiome();
            }, queue::add);
            if (edit.changesBiome()) {
                queue.add(BiomePatch.previous(pos));
            }
        }
        // A dependent skip is blocked by the stale observation, not its own unchanged
        // revision. Restoring the conflicting cell must release the entire linked group.
        NativeBatch.propagateConflicts(rejected, conflicts, cause -> cause);
        conflicts.forEach((pos, cause) -> positions.computeIfPresent(pos, (p, state) -> state.withConflict(cause)));
    }

    private record Step(UUID original, BuildAction action, boolean undone) {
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
