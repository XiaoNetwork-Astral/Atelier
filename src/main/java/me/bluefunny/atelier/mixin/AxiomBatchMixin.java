package me.bluefunny.atelier.mixin;

import java.util.UUID;
import java.util.function.Consumer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.packets.AxiomServerboundSetBuffer;
import com.moulberry.axiom.world_modification.BiomeBuffer;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongCollection;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.PlayerEdit;

@Mixin(value = AxiomServerboundSetBuffer.class, remap = false)
abstract class AxiomBatchMixin {
    @WrapOperation(method = "applyBiomeBufferServer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;request("
            + "Ljava/util/UUID;ZLit/unimi/dsi/fastutil/longs/LongCollection;"
            + "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider$ChunkProcessHandler;)Z"))
    private static boolean applyAtelierBiomes(ServerChunkLoadProvider queue, UUID id, boolean cancelOnDisconnect,
            LongCollection chunks, ChunkProcessHandler handler, Operation<Boolean> request,
            BiomeBuffer buffer) {
        return buffer instanceof BiomePatch patch
                ? patch.process(chunks, handler)
                : request.call(queue, id, cancelOnDisconnect, chunks, handler);
    }

    @WrapOperation(method = "applyBlockBufferServer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;request("
            + "Ljava/util/UUID;ZLit/unimi/dsi/fastutil/longs/LongCollection;"
            + "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider$ChunkProcessHandler;)Z"))
    private static boolean guardAtelierWrite(ServerChunkLoadProvider queue, UUID id, boolean cancelOnDisconnect,
            LongCollection chunks, ChunkProcessHandler handler, Operation<Boolean> request,
            BlockBuffer buffer, ServerLevel level, Consumer<PositionSet> callback) {
        if (!(callback instanceof NativeBatch batch)) {
            return request.call(queue, id, cancelOnDisconnect, chunks, new ChunkProcessHandler() {
                @Override
                public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
                    PlayerEdit.by(id, () -> {
                        handler.processChunk(player, now, pos, chunk);
                        return null;
                    });
                }

                @Override
                public void beforeWait(ServerPlayer player, long now) {
                    handler.beforeWait(player, now);
                }

                @Override
                public void done(ServerPlayer player, long now) {
                    handler.done(player, now);
                }
            });
        }

        boolean accepted = request.call(queue, id, true, chunks, batch.guard(handler));
        if (!accepted) {
            batch.reject("Axiom queue full");
        }
        return accepted;
    }
}
