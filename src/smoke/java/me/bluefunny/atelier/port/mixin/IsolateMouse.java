package me.bluefunny.atelier.port.mixin;

import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.sdl.SDLKeyboard;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(InputConstants.class)
abstract class IsolateMouse {
    // SDL_SetModState updates modifiers but not the physical scancodes polled by Minecraft.
    // Mirror the test modifier only at the native input boundary of the hidden client.
    @Inject(method = "isKeyDown", at = @At("HEAD"), cancellable = true)
    private static void heldModifier(int code, CallbackInfoReturnable<Boolean> result) {
        if (code == InputConstants.KEY_RALT && (SDLKeyboard.SDL_GetModState() & InputConstants.MOD_ALT) != 0) {
            result.setReturnValue(true);
        }
    }

    // A hidden SDL window can still warp the desktop pointer when entering a world or opening a screen.
    // Keep MouseHandler's in-game state changes and stop only the native cursor calls.
    @Inject(method = {"grabMouse", "releaseMouse"}, at = @At("HEAD"), cancellable = true, require = 2)
    private static void isolate(CallbackInfo ci) {
        ci.cancel();
        LoggerFactory.getLogger("AtelierPortSmoke").debug("Suppressed native mouse operation {}", ci.getId());
    }
}
