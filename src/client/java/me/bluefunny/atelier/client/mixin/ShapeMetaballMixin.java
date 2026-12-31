package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.funcinterfaces.TriIntPredicate;
import com.moulberry.axiom.rasterization.RasterizationHelper;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.axiom.ShapeFusion;

@Mixin(RasterizationHelper.class)
abstract class ShapeMetaballMixin {
    @ModifyVariable(method = "metaball", at = @At("HEAD"), index = 0, argsOnly = true, remap = false, require = 1, allow = 1)
    private static Level atelier$bound(Level level, Level original, ChunkedBlockRegion region, int range,
            BlockState block, BlockPos center, int rx, int ry, int rz, TriIntPredicate inside) {
        return ShapeFusion.metaball(level, center, rx, ry, rz);
    }

    // This class has one terrain read, in the compiler-generated metaball predicate.
    @Redirect(method = "*", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"), require = 1, allow = 1)
    private static BlockState atelier$sample(Level level, BlockPos pos) {
        return ShapeFusion.sample(level, pos);
    }
}
