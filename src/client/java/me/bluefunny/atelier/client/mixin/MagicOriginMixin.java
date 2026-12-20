package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.tools.magic_select.MagicSelectionTask;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.axiom.EditorInput;

@Mixin(MagicSelectionTask.class)
abstract class MagicOriginMixin {
    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState atelier$origin(Level level, BlockPos pos) {
        var input = EditorInput.current();
        return input == null ? level.getBlockState(pos) : input.source().apply(pos);
    }
}
