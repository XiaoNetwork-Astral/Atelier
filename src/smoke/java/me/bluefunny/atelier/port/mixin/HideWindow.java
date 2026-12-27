package me.bluefunny.atelier.port.mixin;

import com.mojang.blaze3d.platform.Window;

import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
abstract class HideWindow {
    @Inject(method = "updateWindowMouseGrab", at = @At("HEAD"), cancellable = true)
    private void preventMouseGrab(CallbackInfo ci) {
        ci.cancel();
    }

    // Both graphics backends take the same SDL flags. Hide the window before it can take focus.
    @ModifyArg(method = "createWindow", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/"
            + "api/device/GpuBackend;createWindow(Ljava/lang/String;IIJ)J"), index = 3)
    private long hide(long flags) {
        return flags | SDLVideo.SDL_WINDOW_HIDDEN | SDLVideo.SDL_WINDOW_NOT_FOCUSABLE;
    }
}
