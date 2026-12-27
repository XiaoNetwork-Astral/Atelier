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

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(ServerLevel.class)
abstract class ScratchEventsMixin {

    @Inject(method = "blockEvent", at = @At("HEAD"), cancellable = true)
    private void atelier$isolate(BlockPos p, Block block, int type, int data, CallbackInfo ci) {
        if (ScratchSpace.event((ServerLevel) (Object) this, p, block, type, data)) {
            ci.cancel();
        }
    }

    @Inject(method = "addFreshEntity", at = @At("HEAD"), cancellable = true)
    private void atelier$trialEntity(Entity entity, CallbackInfoReturnable<Boolean> ci) {
        if (ScratchSpace.isScratch(((ServerLevel) (Object) this).dimension())) {
            ci.setReturnValue(ScratchSpace.spawn((ServerLevel) (Object) this, entity));
        }
    }
}
