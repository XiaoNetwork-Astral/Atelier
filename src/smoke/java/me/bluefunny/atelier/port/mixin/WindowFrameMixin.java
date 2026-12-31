package me.bluefunny.atelier.port.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.renderer.GameRenderer;

import me.bluefunny.atelier.client.ui.FeedbackWindows;

@Mixin(GameRenderer.class)
abstract class WindowFrameMixin {
    @Inject(method = "render", at = @At("RETURN"))
    private void afterRender(CallbackInfo ci) {
        FeedbackWindows.rendered();
    }
}
