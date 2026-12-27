package me.bluefunny.atelier.test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch.Change;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.ObservedBlock;

/** Exercise an actual stop between linked batches in two loaded chunks. */
final class InterruptedUndo {
    private final BuildHistory history;
    private final BuildAction build;
    private final List<BlockPos> doors;
    private BuildAction action;
    private int stage;

    InterruptedUndo(ServerLevel level, ServerPlayer player, BlockPos west) {
        history = new BuildHistory(player.getUUID());
        doors = List.of(west, west.east(3));
        var edits = new ArrayList<Edit>();
        for (var bottom : doors) {
            require(level.isEmptyBlock(bottom.below()) && level.isEmptyBlock(bottom)
                    && level.isEmptyBlock(bottom.above()));
            level.setBlock(bottom.below(), Blocks.STONE.defaultBlockState(), 2);
            for (var pos : List.of(bottom, bottom.above())) {
                var half = pos.equals(bottom) ? DoubleBlockHalf.LOWER : DoubleBlockHalf.UPPER;
                var door = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, half);
                edits.add(new Edit(pos, ObservedBlock.read(level.getChunkAt(pos), pos), BlockImage.of(door)));
            }
        }

        build = history.add(new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "Doors", 4, edits, Map.of()));
        action = build;
        action.start(0);
    }

    boolean tick(ServerLevel level, ServerPlayer player) {
        // Collect the first undo receipt without dispatching the second pair.
        boolean draining = stage == 1 && action.dispatched() != 0;
        history.advance(action, level, player, draining ? 0 : 4);
        if (stage == 1 && action.processed() != 0) {
            require(action.processed() == 2 && !action.finished());
            history.stopAll("Stop after one complete door");
        }
        if (!action.finished()) {
            return false;
        }

        require(action.skipped().isEmpty() && action.unconfirmed() == 0);
        var order = build.changes().stream().map(Change::pos).toList();
        require(order.size() == 4);
        var lastPair = order.subList(2, 4);
        if (stage == 1 || stage == 2) {
            var changed = action.changes().stream().map(Change::pos).toList();
            require(changed.equals(stage == 1 ? lastPair.reversed() : lastPair));
        }

        for (var pos : order) {
            boolean present = stage != 3 && (stage != 1 || !lastPair.contains(pos));
            require(present ? level.getBlockState(pos).is(Blocks.OAK_DOOR) : level.isEmptyBlock(pos));
        }
        if (stage == 3) {
            require(action.changes().size() == 4);
            for (var bottom : doors) {
                level.setBlock(bottom.below(), Blocks.AIR.defaultBlockState(), 2);
            }
            LoggerFactory.getLogger("Atelier")
                    .info("Linked undo stopped after one door, selective redo and cleanup passed");
            return true;
        }

        stage++;
        action = history.inverse(UUID.randomUUID(), build.id(), stage == 2, null, "test");
        action.start(0);
        return false;
    }

    private void require(boolean value) {
        if (!value) {
            throw new AssertionError("Interrupted undo stage " + stage + " for " + doors);
        }
    }
}
