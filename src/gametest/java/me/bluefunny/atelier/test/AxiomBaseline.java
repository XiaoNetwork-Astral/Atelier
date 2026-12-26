package me.bluefunny.atelier.test;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.Dispatcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

final class AxiomBaseline {
    private static final Logger LOGGER = LoggerFactory.getLogger(AxiomBaseline.class);
    private static final int MAX_WAIT_TICKS = 400;
    private static final BlockPos SELECTION_MIN = new BlockPos(12, 80, 8);
    private static final BlockPos SELECTION_MAX = new BlockPos(13, 80, 8);

    private AxiomBaseline() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        runTrial(context, world, false);
        runTrial(context, world, true);
    }

    private static void runTrial(ClientGameTestContext context, TestSingleplayerContext world, boolean swapped) {
        world.getServer().runOnServer(server -> RiverFixture.reset(server.overworld(), swapped));

        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState initialWest = swapped ? air : RiverFixture.TARGET;
        BlockState initialEast = swapped ? RiverFixture.TARGET : air;
        awaitState(context, world, initialWest, initialEast, "fixture reset");

        SelectionSnapshot selection = context.computeOnClient(mc -> {
            Selection.clearSelection();
            Selection.setBufferWithHistory(new SelectionBuffer.AABB(SELECTION_MIN, SELECTION_MAX));
            return SelectionSnapshot.capture();
        });
        if (selection.size() != 2L || selection.activeHistoryEntries() == 0) {
            throw new AssertionError("Axiom baseline did not establish a manual selection with active history");
        }

        context.runOnClient(mc -> {
            ChunkedBlockRegion region = new ChunkedBlockRegion();
            region.addBlock(RiverFixture.WEST, RiverFixture.TARGET);
            region.addBlock(RiverFixture.EAST, RiverFixture.TARGET);
            RegionHelper.pushBlockRegionChange(region, "Atelier A4 baseline");
        });

        awaitState(context, world, RiverFixture.TARGET, RiverFixture.TARGET, "native commit");
        SelectionSnapshot afterCommit = context.computeOnClient(mc -> SelectionSnapshot.capture());
        if (!selection.sameSelection(afterCommit)) {
            throw new AssertionError("Native commit changed the manual selection geometry");
        }
        if (afterCommit.activeHistoryEntries() != 0) {
            throw new AssertionError("Native commit retained active selection undo history");
        }

        int postCommitHistoryPosition = context.computeOnClient(mc -> Dispatcher.getHistoryPosition(false));
        context.runOnClient(mc -> Dispatcher.setHistoryPosition(postCommitHistoryPosition - 1));
        awaitState(context, world, initialWest, initialEast, "native undo");
        SelectionSnapshot afterUndo = context.computeOnClient(mc -> SelectionSnapshot.capture());
        if (!selection.sameSelection(afterUndo)) {
            throw new AssertionError("Native undo changed the manual selection geometry");
        }
        if (afterUndo.activeHistoryEntries() != 0) {
            throw new AssertionError("Native world undo unexpectedly created active selection history");
        }

        LOGGER.info(
                "Axiom A4 native baseline completed; swapped={}, active selection history cleared by commit, world" +
                        " state restored by undo.",
                swapped);
    }

    static void awaitState(
            ClientGameTestContext context,
            TestSingleplayerContext world,
            BlockState west,
            BlockState east,
            String phase) {
        context.waitFor(mc -> clientHas(mc, west, east), MAX_WAIT_TICKS);
        if (!serverHas(world, west, east)) {
            throw new AssertionError("Server state did not converge during " + phase);
        }
    }

    private static boolean clientHas(Minecraft minecraft, BlockState west, BlockState east) {
        return minecraft.level != null
                && minecraft.level.getBlockState(RiverFixture.WEST).equals(west)
                && minecraft.level.getBlockState(RiverFixture.EAST).equals(east)
                && minecraft.level.getBlockState(RiverFixture.PROTECTED).equals(Blocks.GOLD_BLOCK.defaultBlockState());
    }

    private static boolean serverHas(TestSingleplayerContext world, BlockState west, BlockState east) {
        return world.getServer().computeOnServer(server -> {
            ServerLevel level = server.overworld();
            return level.getBlockState(RiverFixture.WEST).equals(west)
                    && level.getBlockState(RiverFixture.EAST).equals(east)
                    && level.getBlockState(RiverFixture.PROTECTED).equals(Blocks.GOLD_BLOCK.defaultBlockState());
        });
    }

    record SelectionSnapshot(BlockPos min, BlockPos max, long size, int activeHistoryEntries) {
        static SelectionSnapshot capture() {
            SelectionBuffer buffer = Selection.getSelectionBuffer();
            int activeHistoryEntries = 0;
            for (int i = 0; i < Dispatcher.getHistoryDataCount(); i++) {
                Dispatcher.HistoryData data = Dispatcher.getHistoryData(i);
                if (data != null && data.isActiveSelection()) {
                    activeHistoryEntries++;
                }
            }

            return new SelectionSnapshot(buffer.min(), buffer.max(), buffer.size(), activeHistoryEntries);
        }

        private boolean sameSelection(SelectionSnapshot other) {
            return this.size == other.size && this.min.equals(other.min) && this.max.equals(other.max);
        }
    }
}
