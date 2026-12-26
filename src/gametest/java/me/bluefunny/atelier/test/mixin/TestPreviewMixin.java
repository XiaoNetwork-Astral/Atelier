package me.bluefunny.atelier.test.mixin;

import java.util.Map;

import com.google.gson.JsonObject;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.bluefunny.atelier.client.Design;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.test.PeerTest;

@Mixin(value = PreviewRenderer.class, remap = false)
abstract class TestPreviewMixin {
    @Shadow
    @Final
    private Map<String, ?> previews;

    @Inject(method = "apply", at = @At("RETURN"))
    private void recordPreview(JsonObject event, Design design, CallbackInfo ci) {
        if (event.has("dismiss") && previews.containsKey(event.get("dismiss").getAsString())) {
            throw new AssertionError("Dismissed preview remained in the client renderer");
        }

        PeerTest.observe(event);
    }
}
