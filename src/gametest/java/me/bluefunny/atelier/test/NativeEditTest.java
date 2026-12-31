package me.bluefunny.atelier.test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.world_modification.Dispatcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;

final class NativeEditTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(NativeEditTest.class);

    private NativeEditTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        for (boolean swap : List.of(false, true)) {
            world.getServer().runOnServer(server -> RiverFixture.reset(server.overworld(), swap));
            var west = swap ? Blocks.AIR.defaultBlockState() : RiverFixture.TARGET;
            var east = swap ? RiverFixture.TARGET : Blocks.AIR.defaultBlockState();
            AxiomBaseline.awaitState(context, world, west, east, "Atelier reset");
            var selection = context.computeOnClient(client -> {
                Selection.clearSelection();
                Selection.setBufferWithHistory(new SelectionBuffer.AABB(RiverFixture.NORTH, RiverFixture.NORTH.east()));
                return AxiomBaseline.SelectionSnapshot.capture();
            });

            if (selection.activeHistoryEntries() == 0) {
                throw new AssertionError("Expected a manual selection edit");
            }
            var changed = swap ? RiverFixture.WEST : RiverFixture.EAST;
            var existing = swap ? RiverFixture.EAST : RiverFixture.WEST;
            var history = world.getServer().computeOnServer(
                    server -> new BuildHistory(server.getPlayerList().getPlayers().getFirst().getUUID()));
            var applied = world.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var level = server.overworld();
                var action = history
                        .add(new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "Native placement", 2,
                                List.of(placement(level, existing), placement(level, changed)), Map.of()));
                action.start(level.getGameTime());
                return action;
            });

            boolean finished = false;
            for (int i = 0; i < 200; i++) {
                finished = world.getServer().computeOnServer(server -> {
                    history.tick(server.overworld(), server.getPlayerList().getPlayers().getFirst());
                    return applied.finished();
                });
                if (finished) {
                    break;
                }

                context.waitTick();
            }
            if (!finished) {
                throw new AssertionError("Timed out waiting for the cross-chunk action");
            }
            if (!applied.skipped().isEmpty() || applied.changes().size() != 1
                    || !applied.changes().getFirst().pos().equals(changed)) {
                throw new AssertionError("Wrong actual change count: " + applied);
            }

            AxiomBaseline.awaitState(context, world, RiverFixture.TARGET, RiverFixture.TARGET, "Atelier commit");

            var delta = applied.changes().getFirst();
            var undo = new NativeBatch.Edit(changed, delta.after(), delta.before().image());
            var undone = await(context, world.getServer().computeOnServer(server -> NativeBatch.submit(
                    server.getPlayerList().getPlayers().getFirst(), List.of(undo), () -> true)));
            if (undone.changes().size() != 1) {
                throw new AssertionError("Atelier failed to restore the original state: " + undone);
            }

            AxiomBaseline.awaitState(context, world, west, east, "Atelier undo");
            context.runOnClient(client -> {
                if (!selection.equals(AxiomBaseline.SelectionSnapshot.capture())) {
                    throw new AssertionError("Atelier touched the manual selection or its history");
                }

                Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) - 1);
                if (Selection.selectedBlockCount() != 0) {
                    throw new AssertionError("Axiom undo no longer restores the player's selection");
                }
            });
            LOGGER.info("Atelier proved selection undo and independent server readback, swapped={}", swap);
        }

        verifyConflicts(context, world);
    }

    private static NativeBatch.Edit placement(ServerLevel level, BlockPos pos) {
        var before = ObservedBlock.read(level.getChunkAt(pos), pos);
        return new NativeBatch.Edit(pos, before, BlockImage.of(RiverFixture.TARGET));
    }

    private static void verifyConflicts(ClientGameTestContext context, TestSingleplayerContext world) {
        var stale = RiverFixture.WEST;
        var fresh = stale.west();
        var result = await(context, world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            ServerPlayer player = server.getPlayerList().getPlayers().getFirst();
            var edits = List.of(placement(level, stale), placement(level, fresh));
            level.setBlock(stale, Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            level.setBlock(stale, Blocks.AIR.defaultBlockState(), 2);
            return NativeBatch.submit(player, edits, () -> true);
        }));

        if (!result.skipped().containsKey(stale) || result.changes().size() != 1
                || !result.changes().getFirst().pos().equals(fresh)) {
            throw new AssertionError("Mixed stale and fresh edit: " + result);
        }
        world.getServer().runOnServer(server -> {
            if (!server.overworld().getBlockState(stale).isAir()) {
                throw new AssertionError("Player's restored air was overwritten");
            }
        });

        LOGGER.info("Atelier preserved a manual edit restored to its initial state");
    }

    static NativeBatch.Result await(ClientGameTestContext context, CompletableFuture<NativeBatch.Result> future) {
        context.waitFor(client -> future.isDone(), 200);
        return future.join();
    }
}
