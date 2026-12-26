package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.VersionUtilsClient;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.screen.SwitchBuilderToolScreen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

import me.bluefunny.atelier.client.ui.SelectionTool;

@Mixin(value = VersionUtilsClient.class, remap = false)
abstract class BuilderIconMixin {
    // The hotbar and the switcher address the same 16-pixel icon strip.
    @Inject(method = "blit256", at = @At("HEAD"), cancellable = true)
    private static void atelier$icon(GuiGraphicsExtractor g, Identifier texture, int x, int y, int u, int v, int width,
            int height, CallbackInfo ci) {
        if (width != 16 || height != 16 || v != 0 || u < 46 || (u - 46) % 16 != 0
                || !texture.equals(SwitchBuilderToolScreen.TOOL_SWAPPER_LOCATION)) {
            return;
        }

        int slot = (u - 46) / 16;
        if (slot < BuilderToolManager.getToolCount()
                && BuilderToolManager.getToolForIndex(slot) instanceof SelectionTool) {
            SelectionTool.drawIcon(g, x, y);
            ci.cancel();
        }
    }
}
