package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(ChunkMap.class)
abstract class ScratchChunkSave {
    @Shadow
    @Final
    private ServerLevel level;

    // Chunk eviction and shutdown may bypass ServerLevel.save.
    @Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"), cancellable = true)
    private void atelier$discard(ChunkAccess chunk, CallbackInfoReturnable<Boolean> result) {
        if (ScratchSpace.temporary(level)) {
            chunk.setUnsaved(false);
            result.setReturnValue(false);
        }
    }
}
