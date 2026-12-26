package me.bluefunny.atelier.client.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;

import me.bluefunny.atelier.client.ui.SelectionTool;

@Mixin(value = MouseHandler.class, priority = 1100)
abstract class SelectionScrollMixin {
    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void atelier$scroll(long window, double x, double y, CallbackInfo ci) {
        if (window == Minecraft.getInstance().getWindow().getWindow() && y != 0 && SelectionTool.wheel(y)) {
            ci.cancel();
        }
    }
}
