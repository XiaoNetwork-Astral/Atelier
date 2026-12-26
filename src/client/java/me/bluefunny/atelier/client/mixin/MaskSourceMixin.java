package me.bluefunny.atelier.client.mixin;

import java.util.function.Function;

import com.moulberry.axiom.mask.MaskContext;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.axiom.EditorInput;

@Mixin(value = MaskContext.class, remap = false)
abstract class MaskSourceMixin {
    @Shadow
    @Final
    @Mutable
    private Function<BlockPos, BlockState> blockGetter;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void atelier$source(CallbackInfo ci) {
        var input = EditorInput.current();
        if (input != null) {
            blockGetter = input.source();
        }
    }
}
