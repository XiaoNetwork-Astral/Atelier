package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;

import me.bluefunny.atelier.server.NbtTrial;
import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(NeighborUpdater.class)
interface ScratchNeighborsMixin {

    @Inject(method = "executeUpdate", at = @At("HEAD"), cancellable = true)
    private static void atelier$budget(Level level, BlockState state, BlockPos p, Block block, Orientation orientation,
            boolean piston, CallbackInfo ci) {
        var allowed = NbtTrial.neighbor(level, p, state);
        if (allowed == null ? !ScratchSpace.neighbor(level, p) : !allowed) {
            ci.cancel();
        }
    }

    @Inject(method = "executeShapeUpdate", at = @At("HEAD"), cancellable = true)
    private static void atelier$shape(LevelAccessor accessor, Direction direction, BlockPos p, BlockPos source,
            BlockState state, int flags, int depth, CallbackInfo ci) {
        if (accessor instanceof Level level && Boolean.FALSE.equals(NbtTrial.neighbor(level, p, null))) {
            ci.cancel();
        }
    }
}
