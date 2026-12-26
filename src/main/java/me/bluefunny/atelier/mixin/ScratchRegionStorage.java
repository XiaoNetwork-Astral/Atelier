package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(RegionFileStorage.class)
abstract class ScratchRegionStorage {
    @Shadow
    @Final
    private RegionStorageInfo info;

    // Opening a nonexistent region for reading can create a file. These levels have no previous session to load.
    @Inject(method = "read", at = @At("HEAD"), cancellable = true)
    private void atelier$empty(ChunkPos pos, CallbackInfoReturnable<CompoundTag> result) {
        if (ScratchSpace.disposable(info.dimension())) {
            result.setReturnValue(null);
        }
    }

    @Inject(method = "scanChunk", at = @At("HEAD"), cancellable = true)
    private void atelier$skipScan(ChunkPos pos, StreamTagVisitor visitor, CallbackInfo callback) {
        if (ScratchSpace.disposable(info.dimension())) {
            callback.cancel();
        }
    }

    // Entity and point-of-interest storage run independently of ChunkMap and the level's noSave flag.
    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void atelier$discard(ChunkPos pos, CompoundTag value, CallbackInfo callback) {
        if (ScratchSpace.disposable(info.dimension())) {
            callback.cancel();
        }
    }
}
