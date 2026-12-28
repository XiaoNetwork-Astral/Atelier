package me.bluefunny.atelier.mixin;

import java.util.UUID;
import java.util.function.Consumer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.packets.AxiomServerboundSetBuffer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.BiomeBuffer;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongCollection;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.server.WorkOrigin;

@Mixin(value = AxiomServerboundSetBuffer.class, remap = false)
abstract class AxiomBatchMixin {
    // Axiom snapshots both flags before it schedules the native handler. Only Atelier's own batch
    // can carry original-world authority. Native packets keep the current player's permissions.
    @WrapOperation(method = "applyBlockBufferServer", at = @At(value = "INVOKE", remap = true, target = "Lcom/moulberry/axiom/AxiomServer;canUseAxiom("
            + "Lnet/minecraft/server/level/ServerPlayer;Lcom/moulberry/axiom/restrictions/AxiomPermission;)Z"))
    private static boolean checkWorkPermission(ServerPlayer player, AxiomPermission permission,
            Operation<Boolean> original, BlockBuffer buffer, ServerLevel level, Consumer<PositionSet> callback) {
        if (callback instanceof NativeBatch) {
            return WorkOrigin.level(player) == level && WorkOrigin.canUseAxiom(player, permission);
        }
        return original.call(player, permission);
    }

    @WrapOperation(method = "applyBlockBufferServer", at = @At(value = "INVOKE", remap = true, target = "Lnet/minecraft/server/level/ServerPlayer;canUseGameMasterBlocks()Z"))
    private static boolean checkWorkGameMaster(ServerPlayer player, Operation<Boolean> original,
            BlockBuffer buffer, ServerLevel level, Consumer<PositionSet> callback) {
        if (callback instanceof NativeBatch && level != player.serverLevel()) {
            return WorkOrigin.level(player) == level && WorkOrigin.canUseGameMasterBlocks(player);
        }
        return original.call(player);
    }

    @WrapOperation(method = "applyBiomeBufferServer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;request("
            + "Ljava/util/UUID;ZLit/unimi/dsi/fastutil/longs/LongCollection;"
            + "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider$ChunkProcessHandler;)Z"))
    private static boolean applyAtelierBiomes(ServerChunkLoadProvider queue, UUID id, boolean cancelOnDisconnect,
            LongCollection chunks, ChunkProcessHandler handler, Operation<Boolean> request,
            BiomeBuffer buffer) {
        if (buffer instanceof BiomePatch patch) {
            return patch.process(chunks, observeBiomes(handler));
        }
        return request.call(queue, id, cancelOnDisconnect, chunks, playerEdit(id, observeBiomes(handler)));
    }

    @WrapOperation(method = "applyBlockBufferServer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;request("
            + "Ljava/util/UUID;ZLit/unimi/dsi/fastutil/longs/LongCollection;"
            + "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider$ChunkProcessHandler;)Z"))
    private static boolean guardAtelierWrite(ServerChunkLoadProvider queue, UUID id, boolean cancelOnDisconnect,
            LongCollection chunks, ChunkProcessHandler handler, Operation<Boolean> request,
            BlockBuffer buffer, ServerLevel level, Consumer<PositionSet> callback) {
        if (!(callback instanceof NativeBatch batch)) {
            return request.call(queue, id, cancelOnDisconnect, chunks, playerEdit(id, handler));
        }

        // The guarded callback resolves the original player even after a spectator teleport.
        boolean accepted = request.call(queue, id, false, chunks, batch.guard(handler));
        if (!accepted) {
            batch.reject("Axiom queue full");
        }
        return accepted;
    }

    @Unique
    private static ChunkProcessHandler playerEdit(UUID id, ChunkProcessHandler handler) {
        return new ChunkProcessHandler() {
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
        };
    }

    @Unique
    private static ChunkProcessHandler observeBiomes(ChunkProcessHandler handler) {
        return new ChunkProcessHandler() {
            @Override
            public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
                int count = chunk == null ? 0 : chunk.getSectionsCount();
                for (int i = 0; i < count; i++) {
                    ((BlockRevisions) chunk.getSection(i)).atelier$beginBiomes();
                }
                try {
                    handler.processChunk(player, now, pos, chunk);
                } finally {
                    for (int i = 0; i < count; i++) {
                        ((BlockRevisions) chunk.getSection(i)).atelier$endBiomes();
                    }
                }
            }

            @Override
            public void beforeWait(ServerPlayer player, long now) {
                handler.beforeWait(player, now);
            }

            @Override
            public void done(ServerPlayer player, long now) {
                handler.done(player, now);
            }
        };
    }
}
