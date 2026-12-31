package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.test.TestAccess;

/** Deliberately stagger two deliveries beyond the native chunk ticket's lifetime. */
public final class DispatchTest implements ChunkProcessHandler {
    private static final BlockPos EARLY = new BlockPos(-1528, 303, -1784);
    private static final BlockPos LATE = EARLY.offset(256, 0, 0);
    private static final BlockPos BUDGET = EARLY.above();
    private static final BlockPos SUPPORT = LATE.offset(256, -1, 0);
    private int writes;
    private volatile int completions;

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var receiver = new DispatchTest();
        var verified = new ArrayList<BlockPos>();
        var guard = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            var edits = List.of(EARLY, LATE).stream().map(pos -> new NativeBatch.Edit(pos,
                    ObservedBlock.read(level.getChunkAt(pos), pos),
                    BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState()))).toList();
            checkStoppedReceipt(player, edits);
            var keep = new NativeBatch(player, edits, () -> true, change -> verified.add(change.pos()))
                    .guard(receiver);
            var cancel = new NativeBatch(player, edits, () -> true, null).guard(receiver);
            var chunk = level.getChunkAt(EARLY);

            for (var handler : List.of(keep, cancel)) {
                handler.processChunk(player, level.getGameTime(), chunk.getPos(), chunk);
                handler.beforeWait(player, level.getGameTime());
            }
            cancel.done(null, level.getGameTime());
            return keep;
        });
        context.waitTicks(30);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            var cache = level.getChunkSource();
            if (cache.getChunkNow(LATE.getX() >> 4, LATE.getZ() >> 4) != null) {
                throw new AssertionError("Unheld control chunk never unloaded");
            }
            if (cache.getChunkNow(EARLY.getX() >> 4, EARLY.getZ() >> 4) == null) {
                throw new AssertionError("Ready chunk unloaded while waiting for the rest of the batch");
            }

            if (receiver.writes != 0 || receiver.completions != 1) {
                throw new AssertionError("Wrote during cancellation or before all chunks arrived");
            }
            var last = level.getChunkAt(LATE);
            guard.processChunk(player, level.getGameTime(), last.getPos(), last);
            guard.done(player, level.getGameTime());
        });
        context.waitFor(client -> receiver.completions == 2, 120);
        server.runOnServer(game -> {
            var level = game.overworld();
            if (receiver.writes != 2 || receiver.completions != 2 || !level.getBlockState(EARLY).is(Blocks.QUARTZ_BLOCK)
                    || !level.getBlockState(LATE).is(Blocks.QUARTZ_BLOCK)) {
                throw new AssertionError("Delayed batch did not dispatch exactly once");
            }
            if (!verified.equals(List.of(EARLY))) {
                throw new AssertionError("Attributed a same-target effect without a direct native write: " + verified);
            }
        });

        checkAccessDuringDispatch(world, receiver);

        context.waitTicks(30);
        server.runOnServer(game -> {
            if (game.overworld().getChunkSource().getChunkNow(EARLY.getX() >> 4, EARLY.getZ() >> 4) != null) {
                throw new AssertionError("Completed or cancelled batch leaked a chunk ticket");
            }
        });
        checkDispatchBudget(context, world);
        checkSecondaryAfterAdmission(context, world);
        checkUnloadedSupport(context, world);
        checkSupportRevocation(context, world);
        checkReducedBudget(context, world);
    }

    // Use timed samples, not sleeps, to move the isolated server between tiers while native receipts are in flight.
    private static void load(ConstructionBudget meter, int baselineMillis) {
        for (int tick = 0; tick < 80; tick++) {
            meter.begin();
            if (meter.open()) {
                meter.charge(meter.maxBatch(), 1_000);
            }
            meter.end(baselineMillis * 1_000_000L + meter.spent());
        }
        meter.begin();
    }

    private static void checkSupportRevocation(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var receiver = new DispatchTest();
        var target = BUDGET.above(2);
        try {
            server.runOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var level = player.level();
                var chunk = level.getChunkAt(target);
                var remote = level.getChunkAt(SUPPORT);
                var edit = new NativeBatch.Edit(target, ObservedBlock.read(chunk, target),
                        BlockImage.of(Blocks.BRICKS.defaultBlockState()),
                        new NativeBatch.Support(SUPPORT, ObservedBlock.read(remote, SUPPORT)));
                var batch = new NativeBatch(player, List.of(edit), () -> true, null);
                var writes = new LongArrayList();
                writes.add(ChunkPos.asLong(target));
                if (batch.requestChunks(writes).size() != 2) {
                    throw new AssertionError("Expected a separate support column");
                }
                var meter = ConstructionWrites.budget(game);
                load(meter, 8);
                meter.charge(1, 110_000_000);
                meter.end(118_000_000);
                meter.begin();
                var guard = batch.guard(receiver);
                guard.processChunk(player, level.getGameTime(), chunk.getPos(), chunk);
                guard.processChunk(player, level.getGameTime(), remote.getPos(), remote);
                guard.done(player, level.getGameTime());
                if (receiver.completions != 0) {
                    throw new AssertionError("Expected a fully loaded delivery waiting for write credit");
                }
                TestAccess.deny(player, AxiomPermission.CHUNK_REQUEST);
            });
            context.waitFor(client -> receiver.completions == 1, 5);
        } finally {
            server.runOnServer(game -> {
                TestAccess.restore();
                load(ConstructionWrites.budget(game), 8);
            });
        }
        context.waitTicks(30);
        server.runOnServer(game -> {
            var cache = game.overworld().getChunkSource();
            if (receiver.writes != 0 || receiver.completions != 1
                    || cache.getChunkNow(target.getX() >> 4, target.getZ() >> 4) != null
                    || cache.getChunkNow(SUPPORT.getX() >> 4, SUPPORT.getZ() >> 4) != null) {
                throw new AssertionError("Revoking remote read access did not release the whole paused delivery");
            }
        });
    }

    private record Pending(BuildHistory history, BuildAction action, CompletableFuture<NativeBatch.Result> transport) {
    }

    private static void checkReducedBudget(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var first = new BlockPos(0, 282, 0);
        for (boolean cancel : List.of(true, false)) {
            var releases = new AtomicInteger();
            var pending = server.computeOnServer(game -> {
                var level = game.overworld();
                var player = game.getPlayerList().getPlayers().getFirst();
                var chunk = level.getChunkAt(first);
                var blocks = new ArrayList<NativeBatch.Edit>();
                var target = BlockImage.of(Blocks.DIAMOND_BLOCK.defaultBlockState());
                for (int index = 0; index < 512; index++) {
                    var pos = first.offset(index & 15, index >> 8, (index >> 4) & 15);
                    blocks.add(new NativeBatch.Edit(pos, ObservedBlock.read(chunk, pos), target));
                }
                var history = new BuildHistory(player.getUUID());
                var action = history.add(BuildAction.restoration(UUID.randomUUID(), player.getUUID(), "MCP",
                        "Reduced budget", BuildAction.AUTO_PACE, blocks));
                action.guardRewind(() -> 0, () -> null, blocks.size());
                action.watchRestore(releases::incrementAndGet);
                action.start(0);
                var meter = ConstructionWrites.budget(game);
                load(meter, 8);
                if (history.advance(action, level, player, 512) != 512 || action.unconfirmed() != 512
                        || action.activeTransport() == null || action.processed() != 0) {
                    throw new AssertionError("Expected one admitted but unconfirmed 512-cell rewind");
                }
                load(meter, 90);
                return new Pending(history, action, action.activeTransport());
            });
            var action = pending.action();
            var history = pending.history();
            context.waitFor(client -> pending.transport().isDone(), 120);
            server.runOnServer(game -> {
                var level = game.overworld();
                var player = game.getPlayerList().getPlayers().getFirst();
                var chunk = level.getChunkAt(first);
                history.advance(action, level, player, 0);
                if (pending.transport().join() != NativeBatch.RETRY_SMALLER || releases.get() != 0
                        || action.processed() != 0 || action.dispatched() != 0 || action.rewindRemaining() != 512
                        || ActionReport.historySummary(action).get("unconfirmed").getAsInt() != 0
                        || action.finished() || !action.changes().isEmpty() || !action.skipped().isEmpty()
                        || action.edits().stream()
                                .anyMatch(e -> !e.before().equals(ObservedBlock.read(chunk, e.pos())))) {
                    throw new AssertionError("A reduced credit changed the world, the receipt or the rewind baseline");
                }
                if (cancel) {
                    action.stop("Stopped by player");
                    history.advance(action, level, player, 0);
                    if (action.phase() != BuildAction.Phase.STOPPED || releases.get() != 1
                            || !history.pending().isEmpty() || action.rewindRemaining() != 512) {
                        throw new AssertionError("An untouched rewind was not cancellable after its credit dropped");
                    }
                }
            });
            if (cancel) {
                context.waitTicks(3);
                server.runOnServer(game -> {
                    if (action.edits().stream().anyMatch(edit -> !game.overworld().isEmptyBlock(edit.pos()))) {
                        throw new AssertionError("Cancelled retry wrote cells after stopping");
                    }
                });
                continue;
            }
            for (int slice = 1; slice <= 4; slice++) {
                int expected = slice * 128;
                var receipt = server.computeOnServer(game -> {
                    var player = game.getPlayerList().getPlayers().getFirst();
                    load(ConstructionWrites.budget(game), 90);
                    if (history.advance(action, game.overworld(), player, 512) != 128 || action.unconfirmed() != 128
                            || action.activeTransport() == null || releases.get() != (expected == 128 ? 0 : 1)) {
                        throw new AssertionError("The same action did not reselect an intact smaller slice");
                    }
                    return action.activeTransport();
                });
                context.waitFor(client -> receipt.isDone(), 120);
                server.runOnServer(game -> {
                    history.advance(action, game.overworld(), game.getPlayerList().getPlayers().getFirst(), 0);
                    if (receipt.join().changes().size() != 128 || action.processed() != expected
                            || action.unconfirmed() != 0 || action.rewindRemaining() != 512 - expected
                            || action.changes().size() != expected || releases.get() != 1) {
                        throw new AssertionError("Incorrect partial rewind receipt at " + expected);
                    }
                });
            }
            server.runOnServer(game -> {
                var level = game.overworld();
                if (action.phase() != BuildAction.Phase.COMPLETE || !history.pending().isEmpty()
                        || !action.skipped().isEmpty() || history.get(action.id()) != action
                        || action.changes().stream().map(NativeBatch.Change::pos).distinct().count() != 512
                        || action.edits().stream()
                                .anyMatch(e -> !level.getBlockState(e.pos()).is(Blocks.DIAMOND_BLOCK))) {
                    throw new AssertionError("A retried rewind lost cells or history ownership");
                }
                for (var edit : action.edits()) {
                    level.setBlock(edit.pos(), edit.before().image().state(), 2);
                }
                load(ConstructionWrites.budget(game), 8);
            });
        }
    }

    private static void checkSecondaryAfterAdmission(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var resume = BUDGET.east();
        var revoke = BUDGET.west();
        var retry = new AtomicReference<>(Decision.UNAVAILABLE);
        var deny = new AtomicReference<>(Decision.UNAVAILABLE);
        var receipts = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            return List.of(resume, revoke).stream().map(pos -> {
                var before = ObservedBlock.read(level.getChunkAt(pos), pos);
                var edit = new NativeBatch.Edit(pos, before, BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()));
                var state = pos.equals(resume) ? retry : deny;
                var queries = new AtomicInteger();
                var receipt = NativeBatch.trySubmit(player, List.of(edit),
                        () -> queries.getAndIncrement() == 0 ? Decision.ALLOWED : state.get(),
                        () -> true, null, false, false);
                if (receipt == null) {
                    throw new AssertionError("Native permission test was not admitted");
                }
                return receipt;
            }).toList();
        });
        context.waitTicks(8);
        server.runOnServer(game -> {
            var level = game.overworld();
            if (receipts.stream().anyMatch(receipt -> receipt.isDone()) || !level.isEmptyBlock(resume)
                    || !level.isEmptyBlock(revoke)) {
                throw new AssertionError("Native callbacks committed or discarded work during the outage");
            }
            retry.set(Decision.ALLOWED);
            deny.set(Decision.DENIED);
        });
        context.waitFor(client -> receipts.stream().allMatch(receipt -> receipt.isDone()), 120);
        server.runOnServer(game -> {
            var level = game.overworld();
            var kept = receipts.getFirst().join();
            var stopped = receipts.getLast().join();
            if (kept.changes().size() != 1 || !kept.skipped().isEmpty()
                    || stopped.failure() != NativeBatch.Failure.ACCESS_CHANGED || !stopped.changes().isEmpty()
                    || !level.getBlockState(resume).is(Blocks.GOLD_BLOCK) || !level.isEmptyBlock(revoke)) {
                throw new AssertionError(
                        "The native recheck did not resume and revoke the original receipts independently");
            }
            level.setBlock(resume, Blocks.AIR.defaultBlockState(), 2);
        });
    }

    private static void checkDispatchBudget(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var receipt = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            var before = ObservedBlock.read(level.getChunkAt(BUDGET), BUDGET);
            var target = BlockImage.of(Blocks.DIAMOND_BLOCK.defaultBlockState());
            var edits = List.of(new NativeBatch.Edit(BUDGET, before, target));
            AxiomServer.consumeDispatchSends(player, 0, 0);
            if (NativeBatch.trySubmit(player, edits, () -> Decision.ALLOWED,
                    () -> true, null, false, false) != null) {
                throw new AssertionError("Reported an admitted write with no native credits");
            }
            var queued = NativeBatch.submit(player, edits, () -> true);
            if (queued.isDone() || !before.equals(ObservedBlock.read(level.getChunkAt(BUDGET), BUDGET))) {
                throw new AssertionError("A deferred native write was skipped or mutated the world before admission");
            }
            return queued;
        });
        context.waitFor(client -> receipt.isDone(), 120);
        server.runOnServer(game -> {
            var result = receipt.join();
            if (result.failure() != NativeBatch.Failure.NONE || !result.skipped().isEmpty()
                    || result.changes().size() != 1 || !result.changes().getFirst().pos().equals(BUDGET)
                    || !game.overworld().getBlockState(BUDGET).is(Blocks.DIAMOND_BLOCK)) {
                throw new AssertionError("Deferred write did not produce one admitted native receipt: " + result);
            }
        });
    }

    private static void checkUnloadedSupport(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var support = server.computeOnServer(game -> {
            var level = game.overworld();
            level.setBlock(SUPPORT, Blocks.STONE.defaultBlockState(), 2);
            return new NativeBatch.Support(SUPPORT, ObservedBlock.read(level.getChunkAt(SUPPORT), SUPPORT));
        });
        context.waitTicks(30);
        var target = BUDGET.above();
        var receipt = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            if (level.getChunkSource().getChunkNow(SUPPORT.getX() >> 4, SUPPORT.getZ() >> 4) != null) {
                throw new AssertionError("Support fixture did not unload");
            }
            var edit = new NativeBatch.Edit(target, ObservedBlock.read(level.getChunkAt(target), target),
                    BlockImage.of(Blocks.BRICKS.defaultBlockState()), support);
            return NativeBatch.submit(player, List.of(edit), () -> true);
        });
        context.waitFor(client -> receipt.isDone(), 120);
        server.runOnServer(game -> {
            var result = receipt.join();
            if (!result.skipped().isEmpty() || result.changes().size() != 1
                    || !game.overworld().getBlockState(target).is(Blocks.BRICKS)) {
                throw new AssertionError("A remote unloaded support was not retained and checked before the write");
            }
        });
    }

    private static void checkStoppedReceipt(ServerPlayer player, List<NativeBatch.Edit> edits) {
        var id = UUID.randomUUID();
        var action = new BuildAction(id, player.getUUID(), "MCP", "Private label", 1, edits, Map.of());
        action.stop("Stopped by player");
        var receipt = ActionReport.compactReceipt(ActionReport.historySummary(action));
        if (!receipt.get("action").getAsString().equals(id.toString())
                || !receipt.get("phase").getAsString().equals("stopped")
                || !receipt.get("reason").getAsString().equals("Stopped by player")
                || receipt.get("planned").getAsInt() != edits.size() || receipt.get("changed").getAsInt() != 0
                || receipt.get("unconfirmed").getAsInt() != 0) {
            throw new AssertionError("The compact receipt lost the original action's confirmed stop");
        }
        if (receipt.has("label") || receipt.has("bounds") || receipt.has("cursor")) {
            throw new AssertionError("The compact receipt included private action details");
        }
    }

    private static void checkAccessDuringDispatch(TestSingleplayerContext world, DispatchTest receiver) {
        var server = world.getServer();
        var owner = server.computeOnServer(game -> game.getPlayerList().getPlayers().getFirst().getUUID());
        var permission = new AtomicReference<>(Decision.ALLOWED);
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!node.equals("atelier.build") || !(source instanceof CommandSourceStack stack)
                    || !(stack.getEntity() instanceof ServerPlayer player) || !owner.equals(player.getUUID())) {
                return TriState.DEFAULT;
            }
            return switch (permission.get()) {
                case ALLOWED -> TriState.DEFAULT;
                case DENIED -> TriState.FALSE;
                case UNAVAILABLE -> throw new IllegalStateException("Build permission query failed");
            };
        });

        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayer(owner);
            var level = player.level();
            var edits = List.of(EARLY, LATE).stream().map(pos -> new NativeBatch.Edit(pos,
                    ObservedBlock.read(level.getChunkAt(pos), pos),
                    BlockImage.of(Blocks.GOLD_BLOCK.defaultBlockState()))).toList();
            for (var lost : List.of(Decision.UNAVAILABLE, Decision.DENIED)) {
                var guard = new NativeBatch(player, edits, () -> true, null).guard(receiver);
                var first = level.getChunkAt(EARLY);
                var last = level.getChunkAt(LATE);
                long now = level.getGameTime();
                guard.processChunk(player, now, first.getPos(), first);
                guard.beforeWait(player, now);
                permission.set(lost);
                try {
                    if (NativeBatch.buildDecision(player) != lost) {
                        throw new AssertionError("Expected live build permission to become " + lost);
                    }
                    int completed = receiver.completions;
                    guard.processChunk(player, now, last.getPos(), last);
                    guard.done(player, now);
                    if (receiver.writes != 2 || receiver.completions != completed + 1
                            || !level.getBlockState(EARLY).is(Blocks.QUARTZ_BLOCK)
                            || !level.getBlockState(LATE).is(Blocks.QUARTZ_BLOCK)) {
                        throw new AssertionError("Delayed native dispatch did not fail closed on " + lost);
                    }
                } finally {
                    permission.set(Decision.ALLOWED);
                }
            }
        });
    }

    @Override
    public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
        writes++;
        var state = Blocks.QUARTZ_BLOCK.defaultBlockState();
        if (pos.equals(new ChunkPos(EARLY))) {
            var batch = NativeBatch.writer(this);
            var edit = batch.expectedState(chunk, EARLY.getX(), EARLY.getY(), EARLY.getZ(), state);
            player.level().setBlock(EARLY, state, 2);
            if (edit != null) {
                batch.wroteState(chunk, edit);
            }
        } else {
            player.level().setBlock(LATE, state, 2);
        }
    }

    @Override
    public void beforeWait(ServerPlayer player, long now) {
    }

    @Override
    public void done(ServerPlayer player, long now) {
        completions++;
    }
}
