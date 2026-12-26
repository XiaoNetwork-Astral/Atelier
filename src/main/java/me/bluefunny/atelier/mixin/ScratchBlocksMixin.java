package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(Level.class)
abstract class ScratchBlocksMixin {

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"), cancellable = true)
    private void atelier$bound(BlockPos p, BlockState state, int flags, int depth, CallbackInfoReturnable<Boolean> ci) {
        if (!ScratchSpace.mutate((Level) (Object) this, p, state)) {
            ci.setReturnValue(false);
        }
    }
}
