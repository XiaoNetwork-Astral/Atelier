package me.bluefunny.atelier.test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.moulberry.axiom.hooks.ServerLevelExt;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongArrayList;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.HistoryStorage;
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
        linkedInverses(context, world);
        stopBeforeWrite(context, world);
    }

    private static void linkedInverses(ClientGameTestContext context, TestSingleplayerContext world) {
        var lower = new BlockPos(5, 106, 5);
        var upper = lower.above();
        var rejected = lower.east();
        var unchanged = lower.east(2);
        var alreadyUndone = lower.east(3);
        var unrelated = lower.east(4);
        var stopped = lower.south(2);
        var door = Blocks.OAK_DOOR.defaultBlockState();
        var top = door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        var server = world.getServer();
        var history = server
                .computeOnServer(s -> new BuildHistory(s.getPlayerList().getPlayers().getFirst().getUUID()));
        var batch = server.computeOnServer(s -> {
            var level = s.overworld();
            var owner = s.getPlayerList().getPlayers().getFirst().getUUID();
            level.setBlock(lower.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(stopped.below(), Blocks.STONE.defaultBlockState(), 2);
            var version = UUID.randomUUID();
            var responses = List.of(
                    stage(history, owner, "first", version, List.of(edit(level, lower, door),
                            edit(level, rejected, Blocks.COPPER_BLOCK.defaultBlockState()),
                            edit(level, unchanged, Blocks.AIR.defaultBlockState()),
                            edit(level, alreadyUndone, Blocks.STONE.defaultBlockState()))),
                    stage(history, owner, "first", version, List.of(edit(level, upper, top),
                            edit(level, unrelated, Blocks.STONE.defaultBlockState()))),
                    stage(history, owner, "first", version, List.of(edit(level, stopped, door))),
                    stage(history, owner, "first", version, List.of(edit(level, stopped.above(), top))));
            BuildAction.approveDesign(responses, 0);
            history.approved(UUID.randomUUID(), "first", responses);
            level.setBlock(rejected, Blocks.GLASS.defaultBlockState(), 2);
            responses.get(2).stop("Cancelled a different pair");
            return responses;
        });
        var first = batch.getFirst();
        var second = batch.get(1);
        finish(context, world, history, first, 2, 1);
        finish(context, world, history, second, 2, 0);
        finish(context, world, history, batch.getLast(), 0, 1);
        var partial = server.computeOnServer(
                s -> history.inverse(UUID.randomUUID(), first.id(), false, BlockBox.of(alreadyUndone), "Player@first"));
        finish(context, world, history, partial, 1, 0);

        var undo = server.computeOnServer(s -> {
            var level = s.overworld();
            var pair = Set.of(lower, upper);
            var request = UUID.randomUUID();
            try {
                history.inverse(request, first.id(), false, null, "Player@first", List.of(BlockBox.of(upper)));
                throw new AssertionError("Protected half did not block its partner");
            } catch (IllegalArgumentException expected) {
                assertUntouched(history, request, level, lower, door, top);
            }
            var denied = new IllegalStateException("Test rejected the actual second write");
            try {
                history.inverse(request, first.id(), false, null, "Player@first", List.of(), edits -> {
                    verifyPositions(edits, pair);
                    throw denied;
                });
                throw new AssertionError("A rejected inverse was registered");
            } catch (IllegalStateException failure) {
                if (failure != denied) {
                    throw failure;
                }
                assertUntouched(history, request, level, lower, door, top);
            }
            var sources = new HashSet<UUID>();
            var reversal = history.inverse(request, first.id(), false, null, "Player@first", List.of(),
                    edits -> verifyPositions(edits, pair), receipt -> sources.add(receipt.id()));
            if (!sources.equals(Set.of(first.id(), second.id()))) {
                throw new AssertionError("Inverse did not authorize both actual source receipts");
            }
            return reversal;
        });
        finish(context, world, history, undo, 2, 0);
        var redo = server.computeOnServer(s -> {
            var level = s.overworld();
            if (!level.getBlockState(lower).isAir() || !level.getBlockState(upper).isAir()
                    || !level.getBlockState(alreadyUndone).isAir() || !level.getBlockState(unchanged).isAir()
                    || !level.getBlockState(rejected).is(Blocks.GLASS)
                    || !level.getBlockState(unrelated).is(Blocks.STONE)
                    || !level.getBlockState(stopped).isAir() || !level.getBlockState(stopped.above()).isAir()) {
                throw new AssertionError("Undo did not remove only its confirmed linked pair");
            }
            return history.inverse(UUID.randomUUID(), second.id(), true, null, "Player@first", List.of(),
                    edits -> verifyPositions(edits, Set.of(lower, upper)));
        });
        finish(context, world, history, redo, 2, 0);

        var otherSession = server.computeOnServer(s -> {
            var level = s.overworld();
            if (level.getBlockState(lower) != door || level.getBlockState(upper) != top
                    || !level.getBlockState(alreadyUndone).isAir()
                    || !level.getBlockState(unrelated).is(Blocks.STONE)) {
                throw new AssertionError("Redo did not restore exactly its pair");
            }
            level.setBlock(lower, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(upper, Blocks.AIR.defaultBlockState(), 2);
            var owner = s.getPlayerList().getPlayers().getFirst().getUUID();
            var version = UUID.randomUUID();
            var actions = List.of(
                    stage(history, owner, "second", version, List.of(edit(level, lower, door))),
                    stage(history, owner, "second", version, List.of(edit(level, upper, top))));
            BuildAction.approveDesign(actions, 0);
            history.approved(UUID.randomUUID(), "second", actions);
            return actions;
        });
        for (var action : otherSession) {
            finish(context, world, history, action, 1, 0);
        }
        server.runOnServer(s -> {
            var area = BlockBox.of(lower, upper);
            try {
                history.latest(false, area, List.of(), a -> a == first || a == otherSession.getLast());
                throw new AssertionError("Undo joined halves from different sessions or approvals");
            } catch (IllegalStateException expected) {
                if (s.overworld().getBlockState(lower) != door || s.overworld().getBlockState(upper) != top) {
                    throw new AssertionError("The rejected selection changed the world");
                }
            }
            try (var storage = new HistoryStorage()) {
                var foreign = new BuildHistory(UUID.randomUUID(), storage);
                try {
                    foreign.add(otherSession.getLast());
                    throw new AssertionError("Another player's history accepted a linked receipt");
                } catch (IllegalArgumentException expected) {
                    if (foreign.recoverable(otherSession.getLast().id()) || !foreign.pending().isEmpty()) {
                        throw new AssertionError("The rejected receipt was published");
                    }
                }
            }
        });
        var stale = server.computeOnServer(s -> {
            var level = s.overworld();
            var chunk = level.getChunkAt(upper);
            var bottom = ObservedBlock.read(chunk, lower);
            var original = ObservedBlock.read(chunk, upper);
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(upper, Blocks.AIR.defaultBlockState(), flags);
            level.setBlock(upper, top, flags);
            var changed = ObservedBlock.read(chunk, upper);
            if (!bottom.equals(ObservedBlock.read(chunk, lower)) || bottom.image().state() != door
                    || !original.image().equals(changed.image()) || original.revision() == changed.revision()) {
                throw new AssertionError("The fixture must change only the upper revision before undo");
            }
            return history.inverse(UUID.randomUUID(), otherSession.getFirst().id(), false, null, "Player@second");
        });
        finish(context, world, history, stale, 0, 2);
        server.runOnServer(s -> {
            if (s.overworld().getBlockState(lower) != door || s.overworld().getBlockState(upper) != top) {
                throw new AssertionError("Undo wrote half of a pair whose upper revision had changed");
            }
        });
    }

    private static BuildAction stage(BuildHistory history, UUID owner, String conversation, UUID version,
            List<NativeBatch.Edit> edits) {
        var action = new BuildAction(UUID.randomUUID(), owner, "Agent@" + conversation, "Door", 16, edits, Map.of());
        action.stage(version);
        return history.add(action);
    }

    private static NativeBatch.Edit edit(ServerLevel level, BlockPos pos, BlockState state) {
        return new NativeBatch.Edit(pos, ObservedBlock.read(level.getChunkAt(pos), pos), BlockImage.of(state));
    }

    private static void assertUntouched(BuildHistory history, UUID request, ServerLevel level, BlockPos lower,
            BlockState door, BlockState top) {
        if (history.contains(request) || !history.pending().isEmpty()
                || level.getBlockState(lower) != door || level.getBlockState(lower.above()) != top) {
            throw new AssertionError("Rejected inverse changed the world or registered a receipt");
        }
    }

    private static void verifyPositions(List<NativeBatch.Edit> edits, Set<BlockPos> expected) {
        var positions = new HashSet<BlockPos>();
        for (var edit : edits) {
            if (!positions.add(edit.pos())) {
                throw new AssertionError("Inverse tried to verify a position twice");
            }
        }
        if (!positions.equals(expected)) {
            throw new AssertionError("Inverse verified " + positions + " instead of " + expected);
        }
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

        LOGGER.info("Atelier stopped a native batch already queued without touching the world");
    }
}
