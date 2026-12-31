package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

/**
 * Queue linked groups in the same order for every participant to avoid cyclic waits. Groups share native dispatch, but
 * each action keeps its own receipts, attribution, and undo state.
 */
final class LinkedBatch {
    private record Member(BuildAction action, Edit edit, int order) {
    }

    private record Part(int order, List<Edit> edits) {
    }

    private final Map<BuildAction, Part> parts = new LinkedHashMap<>();
    private final int size;
    private final int interval;
    private final boolean hasBelt;

    private LinkedBatch(int size, int interval, boolean hasBelt) {
        this.size = size;
        this.interval = interval;
        this.hasBelt = hasBelt;
    }

    static void prepare(List<BuildAction> actions) {
        prepare(actions, null);
    }

    static void prepare(List<BuildAction> actions, Consumer<List<LinkedBatch>> validate) {
        SequencedMap<BlockPos, Member> linked = actions.stream().anyMatch(BuildAction::recordedOrder)
                ? new LinkedHashMap<>()
                : new TreeMap<>(BuildOrder.POSITIONS);
        for (int order = 0; order < actions.size(); order++) {
            var action = actions.get(order);
            for (var edit : action.linkedEdits()) {
                if (BlockLinks.partner(edit) != null) {
                    linked.put(edit.pos(), new Member(action, edit, order));
                }
            }
        }
        var batches = new ArrayList<LinkedBatch>();
        var group = new ArrayList<Member>();
        while (!linked.isEmpty()) {
            group.clear();
            group.add(linked.pollFirstEntry().getValue());

            boolean hasBelt = false;
            int interval = 0;
            for (int i = 0; i < group.size(); i++) {
                var member = group.get(i);
                var edit = member.edit();
                interval = Math.max(interval, member.action().interval());
                hasBelt |= BlockLinks.isBelt(edit.before().image().state()) || BlockLinks.isBelt(edit.target().state());
                BlockLinks.visitMembers(edit, pos -> {
                    var other = linked.get(pos);
                    return other == null ? null : other.edit();
                }, pos -> {
                    var other = linked.remove(pos);
                    if (other != null) {
                        group.add(other);
                    }
                });
            }

            // Only a real dependency component may exceed the current write quota or a participant's pace.
            var batch = new LinkedBatch(group.size(), interval, hasBelt);
            for (var m : group) {
                batch.parts.computeIfAbsent(m.action(), ignored -> new Part(m.order(), new ArrayList<>()))
                        .edits().add(m.edit());
            }
            batches.add(batch);
        }

        if (validate != null) {
            validate.accept(batches);
        }
        actions.forEach(BuildAction::prepareOrder);
        for (var batch : batches) {
            if (batch.hasBelt) {
                batch.recordApprovedBelts();
            }
            batch.parts.forEach((action, part) -> action.appendLinked(batch, part.edits()));
        }
    }

    private void recordApprovedBelts() {
        Map<BlockPos, Member> beltTargets = null;
        for (var entry : parts.entrySet()) {
            var action = entry.getKey();
            var part = entry.getValue();
            for (var edit : part.edits()) {
                if (!edit.onlyBiome() && BlockLinks.isBelt(edit.target().state())) {
                    if (beltTargets == null) {
                        beltTargets = new LinkedHashMap<>();
                    }
                    beltTargets.put(edit.pos(), new Member(action, edit, part.order()));
                }
            }
        }
        if (beltTargets == null) {
            return;
        }

        var targets = beltTargets;
        while (!targets.isEmpty()) {
            var seed = targets.values().iterator().next().edit();
            var chain = BlockLinks.beltChain(seed.pos(), seed.target().state(), pos -> {
                var member = targets.get(pos);
                return member == null ? null : member.edit().target().state();
            });
            boolean complete = chain.status() == BlockLinks.BeltStatus.COMPLETE;
            var positions = complete ? chain.positions() : List.of(seed.pos());
            var members = new ArrayList<BlockLinks.BeltMember>(positions.size());
            var owners = new HashSet<BuildAction>();
            for (var pos : positions) {
                var member = targets.remove(pos);
                var edit = member.edit();
                members.add(new BlockLinks.BeltMember(pos, edit.target().state(), edit.guard()));
                if (!edit.guard()) {
                    owners.add(member.action());
                }
            }
            var approved = new BlockLinks.ApprovedBelt(List.copyOf(members), complete);
            owners.forEach(action -> action.recordApprovedBelt(approved));
        }
    }

    void forEachPart(BiConsumer<BuildAction, List<Edit>> visit) {
        parts.forEach((action, part) -> visit.accept(action, part.edits()));
    }

    // Only a biome repaint can stand in for a read-only half of another action's inventory edit.
    // In history order, the earlier receipt sees its partner's before-image; the later sees its after-image.
    static Result withCompanions(Result report, ToIntFunction<BlockPos> order) {
        var changes = report.changes();
        Map<BlockPos, Integer> waiting = null;
        List<Change> paired = null;
        for (int i = 0; i < changes.size(); i++) {
            var change = changes.get(i);
            var state = change.before().image().state();
            if (change.companion() != null || report.skipped().containsKey(change.pos())
                    || state != change.after().image().state() || !state.hasBlockEntity()) {
                continue;
            }
            var partner = change.companionPos();
            if (partner == null) {
                continue;
            }
            if (waiting == null) {
                waiting = new HashMap<>();
            }
            var j = waiting.remove(partner);
            if (j == null) {
                waiting.put(change.pos(), i);
                continue;
            }
            var other = changes.get(j);
            int own = order.applyAsInt(change.pos());
            int peer = order.applyAsInt(partner);
            boolean onlyBiome = change.before().image().sameBlock(change.after().image());
            boolean peerOnlyBiome = other.before().image().sameBlock(other.after().image());
            if (own == peer || onlyBiome == peerOnlyBiome
                    || !BlockLinks.paired(change.pos(), state, partner, other.before().image().state())) {
                continue;
            }
            if (paired == null) {
                paired = new ArrayList<>(changes);
            }
            paired.set(i, new Change(change.pos(), change.before(), change.after(), change.pinned(),
                    own < peer ? other.before() : other.after()));
            paired.set(j, new Change(partner, other.before(), other.after(), other.pinned(),
                    own < peer ? change.after() : change.before()));
        }
        return paired == null ? report : new Result(paired, report.skipped(), report.failure(), report.conflicts());
    }

    int dispatch(ServerLevel level, ServerPlayer player, BuildAction caller) {
        for (var action : parts.keySet()) {
            if (action.finished() || action.phase() == BuildAction.Phase.STOPPING) {
                // Do not dispatch an incomplete linked group.
                var skipped = new HashMap<BlockPos, String>();
                for (var edit : parts.get(caller).edits()) {
                    skipped.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                }
                var failed = CompletableFuture.completedFuture(new Result(List.of(), skipped));
                caller.receiveLinked(parts.get(caller).edits(), failed);
                return 0;
            }
        }

        for (var action : parts.keySet()) {
            if (!action.readyFor(this)) {
                return 0;
            }
        }

        if (batchAccess(player) != Decision.ALLOWED) {
            return 0;
        }
        for (var part : parts.entrySet()) {
            if (!part.getKey().prepareDependencies(level, player, part.getValue().edits())) {
                return 0;
            }
        }

        var edits = new ArrayList<Edit>(size);
        var owners = new HashMap<BlockPos, BuildAction>();
        parts.forEach((action, part) -> {
            for (var edit : part.edits()) {
                edits.add(action.runtimeEdit(edit));
                owners.put(edit.pos(), action);
            }
        });
        var result = NativeBatch.trySubmit(player, edits, () -> batchAccess(player),
                () -> parts.keySet().stream().allMatch(a -> a.canWriteBatch(level)),
                change -> owners.get(change.pos()).verified(change),
                parts.keySet().stream().anyMatch(BuildAction::restoring),
                parts.keySet().stream().anyMatch(BuildAction::recordedOrder));
        if (result == null) {
            parts.keySet().forEach(BuildAction::releaseReferences);
            return 0;
        }
        if (!result.isDone()) {
            parts.keySet().forEach(action -> action.retainReferences(level));
        }
        receive(result, owners);
        return size;
    }

    void receive(CompletableFuture<Result> result, Map<BlockPos, BuildAction> owners) {
        if (parts.size() == 1) {
            var part = parts.entrySet().iterator().next();
            part.getKey().receiveLinked(part.getValue().edits(), result);
            return;
        }
        var receipts = result.thenApply(report -> withCompanions(report, pos -> parts.get(owners.get(pos)).order()));
        parts.forEach((action, part) -> action.receiveLinked(part.edits(),
                receipts.thenApply(report -> receipt(report, part.edits(), pos -> owners.get(pos) == action)),
                result, interval));
    }

    private Decision batchAccess(ServerPlayer player) {
        var access = Decision.ALLOWED;
        for (var action : parts.keySet()) {
            access = access.and(action.batchAccess(player));
        }
        return access;
    }

    static Result receipt(Result report, List<Edit> edits, Predicate<BlockPos> owns) {
        var skipped = new LinkedHashMap<BlockPos, String>();
        int conflicts = 0;
        for (var edit : edits) {
            var reason = report.skipped().get(edit.pos());
            if (reason != null) {
                skipped.put(edit.pos(), reason);
                if (!edit.guard() && NativeBatch.CHANGED_SINCE_READ.equals(reason)) {
                    conflicts++;
                }
            }
        }

        return new Result(report.changes().stream().filter(c -> owns.test(c.pos())).toList(),
                skipped, skipped.isEmpty() ? NativeBatch.Failure.NONE : report.failure(), conflicts);
    }
}
