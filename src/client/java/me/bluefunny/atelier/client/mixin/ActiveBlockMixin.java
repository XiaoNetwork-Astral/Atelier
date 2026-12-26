package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.tools.Tool;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.axiom.EditorInput;

@Mixin(value = Tool.class, remap = false)
public interface ActiveBlockMixin {
    @Inject(method = "getActiveBlock", at = @At("HEAD"), cancellable = true)
    private static void atelier$block(CallbackInfoReturnable<BlockState> ci) {
        var input = EditorInput.current();
        if (input != null) {
            ci.setReturnValue(input.active());
        }
    }
}
