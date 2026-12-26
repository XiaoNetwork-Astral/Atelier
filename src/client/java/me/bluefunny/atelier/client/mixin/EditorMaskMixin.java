package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.mask.MaskManager;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.bluefunny.atelier.client.axiom.EditorInput;

@Mixin(value = MaskManager.class, remap = false)
abstract class EditorMaskMixin {
    @Inject(method = {"getDestMask", "getSourceMask", "createSolidDestMask",
            "createSolidSourceMask"}, at = @At("HEAD"), cancellable = true)
    private static void atelier$mask(CallbackInfoReturnable<MaskElement> ci) {
        var input = EditorInput.current();
        if (input != null) {
            ci.setReturnValue(input.mask());
        }
    }
}
