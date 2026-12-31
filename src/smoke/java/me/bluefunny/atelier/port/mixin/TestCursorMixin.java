package me.bluefunny.atelier.port.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;

import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.port.TestWorld;

@Mixin(InputConstants.class)
abstract class TestCursorMixin {
    @Inject(method = "isKeyDown", at = @At("HEAD"), cancellable = true)
    private static void heldModifier(Window window, int key, CallbackInfoReturnable<Boolean> result) {
        int modifiers = TestWorld.modifiers(Minecraft.getInstance());
        if (modifiers < 0) {
            return;
        }
        switch (key) {
            case GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_RIGHT_ALT ->
                result.setReturnValue((modifiers & GLFW.GLFW_MOD_ALT) != 0);
            case GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_RIGHT_CONTROL ->
                result.setReturnValue((modifiers & GLFW.GLFW_MOD_CONTROL) != 0);
        }
    }

    // A hidden test window can still move the system pointer when opening or closing a screen.
    @Inject(method = "grabOrReleaseMouse", at = @At("HEAD"), cancellable = true)
    private static void keepDesktopCursor(CallbackInfo ci) {
        ci.cancel();
    }
}
