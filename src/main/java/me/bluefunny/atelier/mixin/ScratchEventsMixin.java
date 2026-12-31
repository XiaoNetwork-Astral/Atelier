package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.server.NbtTrial;
import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(ServerLevel.class)
abstract class ScratchEventsMixin {

    @Inject(method = "blockEvent", at = @At("HEAD"), cancellable = true)
    private void atelier$isolate(BlockPos p, Block block, int type, int data, CallbackInfo ci) {
        var level = (ServerLevel) (Object) this;
        if (NbtTrial.event(level, p, block, type, data) || ScratchSpace.event(level, p, block, type, data)) {
            ci.cancel();
        }
    }

    @Inject(method = "addFreshEntity", at = @At("HEAD"), cancellable = true)
    private void atelier$trialEntity(Entity entity, CallbackInfoReturnable<Boolean> ci) {
        var level = (ServerLevel) (Object) this;
        if (NbtTrial.suppressSpawn(entity)) {
            ci.setReturnValue(false);
        } else if (ScratchSpace.isScratch(level.dimension())) {
            ci.setReturnValue(ScratchSpace.spawn(level, entity));
        }
    }

    @Inject(method = "addEntity", at = @At("HEAD"), cancellable = true)
    private void atelier$trialOtherSpawn(Entity entity, CallbackInfoReturnable<Boolean> ci) {
        if (NbtTrial.suppressSpawn(entity)) {
            ci.setReturnValue(false);
        }
    }
}
