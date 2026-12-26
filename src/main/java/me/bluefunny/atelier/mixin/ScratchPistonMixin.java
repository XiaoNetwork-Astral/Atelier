package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(PistonMovingBlockEntity.class)
abstract class ScratchPistonMixin {

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private static void atelier$bound(Level level, BlockPos p, BlockState s, PistonMovingBlockEntity be,
            CallbackInfo ci) {
        if (!ScratchSpace.neighbor(level, p)) {
            ci.cancel();
        }
    }
}
