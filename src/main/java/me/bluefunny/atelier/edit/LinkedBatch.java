package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;

/**
 * A shared tail of one or more actions. Append the same groups in the same order to every participant, so no action can
 * wait on a later group in a cycle. Only the native write is shared. Receipts, attribution and undo stay separate.
 */
final class LinkedBatch {
    private record Member(BuildAction action, Edit edit, int order) {
    }

    private record Part(int order, List<Edit> edits) {
    }

    private final Map<BuildAction, Part> parts = new LinkedHashMap<>();

    static void prepare(List<BuildAction> actions) {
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

            action.prepareOrder();
        }
        var batches = new LinkedHashMap<Long, List<LinkedBatch>>();
        var queue = new ArrayDeque<BlockPos>();
        Predicate<BlockPos> structural = pos -> {
            var member = linked.get(pos);
            return member != null && !member.edit().onlyBiome();
        };
        while (!linked.isEmpty()) {
            var first = linked.firstEntry().getKey();
            queue.add(first);
            var group = new ArrayList<Member>();

            while (!queue.isEmpty()) {
                var member = linked.remove(queue.remove());
                if (member != null) {
                    group.add(member);
                    BlockLinks.visit(member.edit(), structural, queue::add);
                }
            }

            long chunk = ChunkPos.asLong(first);
            var list = batches.computeIfAbsent(chunk, ignored -> new ArrayList<>());
            if (list.isEmpty() || list.getLast().size + group.size() > 1024) {
                list.add(new LinkedBatch());
            }

            var batch = list.getLast();
            for (var m : group) {
                batch.parts.computeIfAbsent(m.action(), ignored -> new Part(m.order(), new ArrayList<>()))
                        .edits().add(m.edit());
                batch.size++;
            }
        }

        for (var list : batches.values()) {
            for (var batch : list) {
                batch.parts.forEach((action, part) -> action.appendLinked(batch, part.edits()));
            }
        }
    }

    // One physical dispatch can update the two halves in different actions. In history order
    // the first action sees its partner before the second write, the second sees the first
    // write confirmed. Neither action owns a second write or may undo it on the other's behalf.
    static Result withCompanions(Result report, ToIntFunction<BlockPos> order) {
        var changes = report.changes();
        Map<BlockPos, Integer> waiting = null;
        List<Change> paired = null;
        for (int i = 0; i < changes.size(); i++) {
            var change = changes.get(i);
            var state = change.before().image().state();
            if (change.companion() != null || state != change.after().image().state() || !state.hasBlockEntity()) {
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
            if (own == peer || !BlockLinks.paired(change.pos(), state, partner, other.before().image().state())
                    || change.before().image().sameBlock(change.after().image())
                            && other.before().image().sameBlock(other.after().image())) {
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
        return paired == null ? report : new Result(paired, report.skipped());
    }

    private int size;

    void dispatch(ServerLevel level, ServerPlayer player, BuildAction caller) {
        for (var action : parts.keySet()) {
            if (action.finished() || action.phase() == BuildAction.Phase.STOPPING) {
                // A participant stopped. Never place a surviving half.
                var skipped = new HashMap<BlockPos, String>();
                for (var edit : parts.get(caller).edits()) {
                    skipped.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                }
                caller.receiveLinked(parts.get(caller).edits(),
                        CompletableFuture.completedFuture(new Result(List.of(), skipped)));
                return;
            }
        }

        for (var action : parts.keySet()) {
            if (!action.readyFor(this)) {
                return;
            }
        }

        var edits = new ArrayList<Edit>(size);
        var owners = new HashMap<BlockPos, BuildAction>();
        parts.forEach((action, part) -> {
            edits.addAll(part.edits());
            part.edits().forEach(e -> owners.put(e.pos(), action));
        });
        var result = NativeBatch.submit(player, edits,
                () -> parts.keySet().stream().allMatch(a -> a.canWriteBatch(level)),
                change -> owners.get(change.pos()).verified(change),
                parts.keySet().stream().anyMatch(BuildAction::restoring));
        var receipts = parts.size() == 1
                ? result
                : result.thenApply(report -> withCompanions(report, pos -> parts.get(owners.get(pos)).order()));
        parts.forEach((action, part) -> action.receiveLinked(part.edits(), receipts.thenApply(report -> {
            if (parts.size() == 1) {
                return report;
            }

            var skipped = new LinkedHashMap<BlockPos, String>();
            for (var edit : part.edits()) {
                var reason = report.skipped().get(edit.pos());
                if (reason != null) {
                    skipped.put(edit.pos(), reason);
                }
            }

            return new Result(report.changes().stream().filter(c -> owners.get(c.pos()) == action).toList(), skipped);
        })));
    }
}
