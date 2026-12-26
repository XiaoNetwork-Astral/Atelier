package me.bluefunny.atelier.test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.moulberry.axiom.hooks.ServerLevelExt;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongArrayList;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;

final class HistoryTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(HistoryTest.class);

    private HistoryTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var history = server
                .computeOnServer(s -> new BuildHistory(s.getPlayerList().getPlayers().getFirst().getUUID()));
        var origin = new BlockPos(1, 95, 1);
        var build = server.computeOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var edits = line(s.overworld(), origin, 100);
            var action = history
                    .add(new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "paving", 20, edits, Map.of()));
            var retry = history
                    .add(new BuildAction(action.id(), player.getUUID(), "test", "retry", 1, edits, Map.of()));
            if (action != retry || history.pending().size() != 1) {
                throw new AssertionError("Lost receipt created a second job");
            }

            return action;
        });
        finish(context, world, history, build, 100, 0);
        var undo = server.computeOnServer(s -> {
            var level = s.overworld();
            level.setBlock(origin, Blocks.DIAMOND_BLOCK.defaultBlockState(), 2);
            level.setBlock(origin.east(), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(origin.east(2), Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            level.setBlock(origin.east(2), RiverFixture.TARGET, 2);
            return history.inverse(UUID.randomUUID(), build.id(), false, null, "test");
        });

        finish(context, world, history, undo, 97, 3);
        var redo = server.computeOnServer(s -> {
            s.overworld().setBlock(origin.east(3), Blocks.GLASS.defaultBlockState(), 2);
            return history.inverse(UUID.randomUUID(), build.id(), true, null, "test");
        });
        finish(context, world, history, redo, 96, 1);
        server.runOnServer(s -> {
            var level = s.overworld();
            if (!level.getBlockState(origin).is(Blocks.DIAMOND_BLOCK) || !level.getBlockState(origin.east()).isAir()
                    || !level.getBlockState(origin.east(3)).is(Blocks.GLASS) || build.changes().size() != 100) {
                throw new AssertionError("Undo or redo touched the player's edits or original receipt");
            }
        });

        LOGGER.info("Atelier validated replay and selective history: 100 changes, 97 restored, 96 redone");
        stopBeforeWrite(context, world);
    }

    private static List<NativeBatch.Edit> line(ServerLevel level, BlockPos start, int count) {
        List<NativeBatch.Edit> edits = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            var pos = start.offset(index % 10, 0, index / 10);
            var before = ObservedBlock.read(level.getChunkAt(pos), pos);
            edits.add(new NativeBatch.Edit(pos, before, BlockImage.of(RiverFixture.TARGET)));
        }

        return edits;
    }

    static void finish(ClientGameTestContext context, TestSingleplayerContext world, BuildHistory history,
            BuildAction action, int count, int skipped) {
        var server = world.getServer();
        server.runOnServer(s -> action.start(s.overworld().getGameTime()));
        for (int i = 0; i < 200; i++) {
            if (server.computeOnServer(s -> {
                history.tick(s.overworld(), s.getPlayerList().getPlayers().getFirst());
                return action.finished();
            })) {
                if (action.changes().size() != count || action.skipped().size() != skipped
                        || action.unconfirmed() != 0) {
                    throw new AssertionError("Unexpected result for " + action.label() + ": "
                            + action.changes().size() + " changed, " + action.skipped().size() + " skipped");
                }

                return;
            }
            context.waitTick();
        }
        throw new AssertionError("Timed out waiting for action " + action.label());
    }

    private static void stopBeforeWrite(ClientGameTestContext context, TestSingleplayerContext world) {
        var origin = new BlockPos(4, 86, 4);
        var test = new AtomicReference<BuildAction>();
        var drained = new AtomicBoolean();
        var server = world.getServer();
        var history = server.computeOnServer(s -> {
            var level = s.overworld();
            var player = s.getPlayerList().getPlayers().getFirst();
            var id = player.getUUID();
            var jobs = new BuildHistory(id);
            var action = jobs
                    .add(new BuildAction(UUID.randomUUID(), id, "test", "queued", 1, line(level, origin, 2), Map.of()));
            test.set(action);
            // Occupy the player's native queue with a genuinely unloaded chunk before dispatch.
            var queue = ((ServerLevelExt) level).axiom$getChunkLoadProvider();
            var distant = LongArrayList.of(ChunkPos.asLong(-73, 81));
            var waiting = new ChunkProcessHandler() {
                @Override
                public void processChunk(ServerPlayer source, long now, ChunkPos pos, LevelChunk chunk) {
                }

                @Override
                public void beforeWait(ServerPlayer source, long now) {
                }

                @Override
                public void done(ServerPlayer source, long now) {
                    drained.set(true);
                }
            };
            if (!queue.request(id, true, distant, waiting)) {
                throw new AssertionError("Could not arrange queued write");
            }

            action.start(level.getGameTime());
            jobs.tick(level, player);
            if (action.unconfirmed() != 1 || drained.get()) {
                throw new AssertionError("Test did not exercise a delayed native dispatch");
            }

            jobs.stopAll("test stop");
            return jobs;
        });
        context.waitFor(client -> drained.get(), 600);
        server.runOnServer(s -> {
            var level = s.overworld();
            history.tick(level, s.getPlayerList().getPlayers().getFirst());
            if (test.get().phase() != BuildAction.Phase.STOPPED || !level.getBlockState(origin).isAir()
                    || !level.getBlockState(origin.east()).isAir() || !test.get().changes().isEmpty()) {
                throw new AssertionError("Stopped job wrote after cancellation");
            }
        });

        LOGGER.info("Atelier A5 stopped a native batch already queued without touching the world");
    }
}
