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

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.NativeBatch.Result;

/**
 * A shared tail of one or more actions. Append the same groups in the same order to every participant, so no action can
 * wait on a later group in a cycle. Only the native write is shared. Receipts, attribution and undo stay separate.
 */
final class LinkedBatch {
    private record Member(BuildAction action, Edit edit) {
    }

    private final Map<BuildAction, List<Edit>> parts = new LinkedHashMap<>();

    static void prepare(List<BuildAction> actions) {
        SequencedMap<BlockPos, Member> linked = actions.stream().anyMatch(BuildAction::recordedOrder)
                ? new LinkedHashMap<>()
                : new TreeMap<>(BuildOrder.POSITIONS);
        for (var action : actions) {
            for (var edit : action.linkedEdits()) {
                if (BlockLinks.partner(edit) != null) {
                    linked.put(edit.pos(), new Member(action, edit));
                }
            }

            action.prepareOrder();
        }
        var batches = new LinkedHashMap<Long, List<LinkedBatch>>();
        var queue = new ArrayDeque<BlockPos>();
        while (!linked.isEmpty()) {
            var first = linked.firstEntry().getKey();
            queue.add(first);
            var group = new ArrayList<Member>();

            while (!queue.isEmpty()) {
                var member = linked.remove(queue.remove());
                if (member != null) {
                    group.add(member);
                    BlockLinks.visit(member.edit(), queue::add);
                }
            }

            long chunk = ChunkPos.asLong(first);
            var list = batches.computeIfAbsent(chunk, ignored -> new ArrayList<>());
            if (list.isEmpty() || list.getLast().size + group.size() > 1024) {
                list.add(new LinkedBatch());
            }

            var batch = list.getLast();
            for (var m : group) {
                batch.parts.computeIfAbsent(m.action(), ignored -> new ArrayList<>()).add(m.edit());
                batch.size++;
            }
        }

        for (var list : batches.values()) {
            for (var batch : list) {
                batch.parts.forEach((action, edits) -> action.appendLinked(batch, edits));
            }
        }
    }

    private int size;

    void dispatch(ServerLevel level, ServerPlayer player, BuildAction caller) {
        for (var action : parts.keySet()) {
            if (action.finished() || action.phase() == BuildAction.Phase.STOPPING) {
                // A participant stopped. Never place a surviving half.
                var skipped = new HashMap<BlockPos, String>();
                for (var edit : parts.get(caller)) {
                    skipped.put(edit.pos(), NativeBatch.LINKED_BLOCK_CHANGED);
                }
                caller.receiveLinked(parts.get(caller),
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
            edits.addAll(part);
            part.forEach(e -> owners.put(e.pos(), action));
        });
        var result = NativeBatch.submit(player, edits,
                () -> parts.keySet().stream().allMatch(a -> a.canWriteBatch(level)),
                change -> owners.get(change.pos()).verified(change),
                parts.keySet().stream().anyMatch(BuildAction::restoring));
        parts.forEach((action, part) -> action.receiveLinked(part, result.thenApply(report -> {
            if (parts.size() == 1) {
                return report;
            }

            var skipped = new LinkedHashMap<BlockPos, String>();
            for (var edit : part) {
                var reason = report.skipped().get(edit.pos());
                if (reason != null) {
                    skipped.put(edit.pos(), reason);
                }
            }

            return new Result(report.changes().stream().filter(c -> owners.get(c.pos()) == action).toList(), skipped);
        })));
    }
}
