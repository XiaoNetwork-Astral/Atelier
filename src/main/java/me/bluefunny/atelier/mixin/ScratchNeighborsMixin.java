package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(NeighborUpdater.class)
interface ScratchNeighborsMixin {

    @Inject(method = "executeUpdate", at = @At("HEAD"), cancellable = true)
    private static void atelier$budget(Level level, BlockState state, BlockPos p, Block block, Orientation orientation,
            boolean piston, CallbackInfo ci) {
        if (!ScratchSpace.neighbor(level, p)) {
            ci.cancel();
        }
    }
}
