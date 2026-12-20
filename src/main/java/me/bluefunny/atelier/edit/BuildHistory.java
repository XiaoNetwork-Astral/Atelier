package me.bluefunny.atelier.edit;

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
import java.util.function.Predicate;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;

/** One player's actions in one dimension. The receipt survives a dropped client connection. */
public final class BuildHistory {
    public static final int MAX_CONCURRENT = 16;
    private static final int DESIGN_BLOCKS = 4 * BuildPlan.MAX_TARGETS;
    private final UUID owner;
    private final LinkedHashMap<UUID, BuildAction> actions = new LinkedHashMap<>();
    private final Map<String, List<BuildAction>> conversations = new HashMap<>();
    private final Map<String, List<BuildAction>> agents = new HashMap<>();
    private final Map<UUID, List<Step>> steps = new HashMap<>();
    private final Map<UUID, Step> inverses = new HashMap<>();
    private final List<BuildAction> pending = new ArrayList<>();

    public BuildHistory(UUID owner) {
        this.owner = owner;
    }

    public BuildAction add(BuildAction action) {
        if (!owner.equals(action.owner())) {
            throw new IllegalArgumentException("Mismatched action owner");
        }
        var existing = actions.putIfAbsent(action.id(), action);
        if (existing != null) {
            return existing;
        }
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

    // Count the post-revision draft before mutating a single existing action.
    public void checkProjection(UUID version, Set<BlockPos> replaced, int incoming) {
        long blocks = incoming;
        for (var action : pending) {
            if (!action.staged() || action.finished())
                continue;
            if (!version.equals(action.design()))
                blocks += action.edits().size();
            else if (replaced != null)
                blocks += action.edits().stream().filter(edit -> !replaced.contains(edit.pos())).count();
        }
        if (blocks > DESIGN_BLOCKS)
            throw new IllegalArgumentException("Pending designs would contain " + blocks + " blocks (limit "
                    + DESIGN_BLOCKS + "). Present the current design or reduce its footprint.");
    }

    public BuildAction tick(ServerLevel level, ServerPlayer player) {
        // One native batch per owner per tick. Rotate jobs so a distant chunk cannot starve local work.
        for (int i = 0; i < pending.size(); i++) {
            var action = pending.get(i);
            if (action.phase() == BuildAction.Phase.PREVIEW) {
                continue;
            }
            pending.remove(i);
            // A single approval can queue many parts. Keep polling dispatched batches at capacity.
            if (action.inFlight() || pending.stream().filter(BuildAction::inFlight).count() < MAX_CONCURRENT)
                action.tick(level, player);
            if (!action.finished()) {
                pending.add(action);
            }
            return action;
        }
        return null;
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
        for (var candidate : actions.reversed().values()) {
            var step = inverses.get(candidate.id());
            if (!owned.test(candidate) || !candidate.finished() || candidate.changes().isEmpty()
                    || (redo ? step == null || !step.undone() : step != null)
                    || !overlaps(candidate, area)) {
                continue;
            }
            var originalId = redo ? step.original() : candidate.id();
            var chain = steps.getOrDefault(originalId, List.of());
            if (hasPendingStep(chain)) {
                continue;
            }
            if (chain.isEmpty()) {
                if (candidate.changes().stream().anyMatch(change -> selected.test(change.pos()))) {
                    return originalId;
                }
                continue;
            }
            var positions = redo
                    ? states.computeIfAbsent(originalId, id -> positions(get(id), chain, area, selected))
                    : positions(candidate, chain, area, selected);
            for (var change : candidate.changes()) {
                var state = positions.get(change.pos());
                if (state == null || !(redo ? candidate.id().equals(state.undoneBy()) : state.undoneBy() == null)) {
                    continue;
                }
                if (state.rejected() == null) {
                    return originalId;
                }
                if (versions == null) {
                    versions = restoredVersions(area, selected);
                }
                if (!state.rejected().equals(versions.latest(state.rejected()))) {
                    return originalId;
                }
            }
        }
        throw new IllegalStateException(redo ? "Nothing to redo in this project" : "Nothing to undo in this project");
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
            List<BlockBox> protectedAreas, java.util.function.Consumer<List<Edit>> verify) {
        if (actions.containsKey(request)) {
            return get(request);
        }
        var source = inverses.get(originalId);
        if (source != null) {
            throw new IllegalArgumentException("Use the original action for undo or redo: " + source.original());
        }
        var original = get(originalId);
        var chain = steps.getOrDefault(originalId, List.of());
        if (!original.finished() || hasPendingStep(chain)) {
            throw new IllegalStateException("Wait for this action to finish or stop it before undoing");
        }
        var positions = positions(original, chain, area, pos -> eligible(pos, area, protectedAreas));
        positions.values().removeIf(state -> (state.undoneBy() != null) != redo);
        if (positions.isEmpty()) {
            throw new IllegalArgumentException("No recorded changes to restore in this area");
        }
        var versions = restoredVersions(area == null ? original.bounds() : area, positions::containsKey);
        List<Edit> edits = new ArrayList<>();
        for (var change : redo ? original.changes() : original.changes().reversed()) {
            var pos = change.pos();
            var current = positions.get(pos);
            if (current != null) {
                var expected = versions.latest(current.expected());
                var target = redo ? change.after().image() : change.before().image();
                edits.add(new Edit(pos, expected, target));
            }
        }
        verify.accept(edits);
        var label = (redo ? "Redo " : "Undo ") + original.label();
        var inverse = add(new BuildAction(request, owner, agent, label, 256, edits, Map.of()));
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
            var original = get(entry.getKey());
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
        return BlockLinks.partner(change.pos(), observation.image().state());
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
            if (selected.test(change.pos())) {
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
                if (positions.containsKey(change.pos()) && !skipped.containsKey(change.pos())) {
                    positions.put(change.pos(), new State(change.after(), step.undone() ? action.id() : null, null));
                }
            }
            // A linked skip is conclusive only when the other half had a revision conflict.
            if (skipped.containsValue(NativeBatch.CHANGED_SINCE_READ)) {
                for (var edit : action.edits()) {
                    if (!positions.containsKey(edit.pos())) {
                        continue;
                    }
                    String reason = skipped.get(edit.pos());
                    if (NativeBatch.CHANGED_SINCE_READ.equals(reason)
                            || NativeBatch.LINKED_BLOCK_CHANGED.equals(reason)
                                    && NativeBatch.CHANGED_SINCE_READ.equals(skipped.get(BlockLinks.partner(edit)))) {
                        positions.put(edit.pos(), positions.get(edit.pos()).withConflict(edit.before()));
                    }
                }
            }
        }
        return positions;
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
