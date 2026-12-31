package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.tools.shape.TerrainDistanceField;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.axiom.ShapeFusion;

@Mixin(TerrainDistanceField.class)
abstract class ShapeDistanceFieldMixin {
    @ModifyVariable(method = "calculateChamferEuclidean", at = @At("HEAD"), index = 0, argsOnly = true, remap = false, require = 1, allow = 1)
    private static Level atelier$bound(Level level, Level original, int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ) {
        return ShapeFusion.chamfer(level, minX, minY, minZ, maxX, maxY, maxZ);
    }

    @Redirect(method = "calculateChamferEuclidean", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"), require = 1, allow = 1)
    private static BlockState atelier$sample(Level level, BlockPos pos) {
        return ShapeFusion.sample(level, pos);
    }
}
