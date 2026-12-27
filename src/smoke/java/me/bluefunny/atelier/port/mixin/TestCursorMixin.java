package me.bluefunny.atelier.port.mixin;

import com.mojang.blaze3d.platform.InputConstants;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InputConstants.class)
abstract class TestCursorMixin {
    // A hidden test window can still move the system pointer when opening or closing a screen.
    @Inject(method = "grabOrReleaseMouse", at = @At("HEAD"), cancellable = true)
    private static void keepDesktopCursor(CallbackInfo ci) {
        ci.cancel();
    }
}
