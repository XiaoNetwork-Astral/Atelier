package me.bluefunny.atelier.edit;

import java.util.List;

import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

/** Deliberately stagger two deliveries beyond the native chunk ticket's lifetime. */
public final class DispatchTest implements ChunkProcessHandler {
    private static final BlockPos EARLY = new BlockPos(-1528, 303, -1784);
    private static final BlockPos LATE = EARLY.offset(256, 0, 0);
    private int writes;
    private int completions;

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var receiver = new DispatchTest();
        var guard = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            var edits = List.of(EARLY, LATE).stream().map(pos -> new NativeBatch.Edit(pos,
                    ObservedBlock.read(level.getChunkAt(pos), pos),
                    BlockImage.of(Blocks.QUARTZ_BLOCK.defaultBlockState()))).toList();
            var keep = new NativeBatch(player, edits, () -> true, null).guard(receiver);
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
            if (receiver.writes != 2 || receiver.completions != 2 || !level.getBlockState(EARLY).is(Blocks.QUARTZ_BLOCK)
                    || !level.getBlockState(LATE).is(Blocks.QUARTZ_BLOCK)) {
                throw new AssertionError("Delayed batch did not dispatch exactly once");
            }
        });

        context.waitTicks(30);
        server.runOnServer(game -> {
            if (game.overworld().getChunkSource().getChunkNow(EARLY.getX() >> 4, EARLY.getZ() >> 4) != null) {
                throw new AssertionError("Completed or cancelled batch leaked a chunk ticket");
            }
        });
    }

    @Override
    public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
        writes++;
        player.level().setBlock(pos.equals(new ChunkPos(EARLY)) ? EARLY : LATE, Blocks.QUARTZ_BLOCK.defaultBlockState(),
                2);
    }

    @Override
    public void beforeWait(ServerPlayer player, long now) {
    }

    @Override
    public void done(ServerPlayer player, long now) {
        completions++;
    }
}
