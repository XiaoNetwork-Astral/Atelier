package me.bluefunny.atelier.test.mixin;

import com.mojang.blaze3d.platform.Window;

import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
abstract class PortWindowMixin {
    // Both loaders set the same window hints. NeoForge replaces the actual create call.
    @Inject(method = "<init>", at = @At(value = "INVOKE", remap = false, ordinal = 5, shift = At.Shift.AFTER, target = "Lorg/lwjgl/glfw/GLFW;glfwWindowHint(II)V"))
    private void hide(CallbackInfo ci) {
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_FOCUSED, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_FOCUS_ON_SHOW, GLFW.GLFW_FALSE);
    }
}
