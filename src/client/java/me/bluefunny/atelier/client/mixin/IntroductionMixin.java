package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.screen.AxiomIntroductionScreen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.GuideScreen;

@Mixin(value = AxiomIntroductionScreen.class, remap = false)
abstract class IntroductionMixin {
    @Shadow
    private void initStage4() {
        throw new AssertionError();
    }

    // Axiom's fifth page only says goodbye. Defer that page until all settings are covered.
    @Inject(method = "initStage5", at = @At("HEAD"), cancellable = true)
    private void atelier$continue(CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        var intro = (AxiomIntroductionScreen) (Object) this;
        if (client.screen != intro || client.level == null)
            return;
        int row = intro.children().stream().filter(Button.class::isInstance)
                .mapToInt(child -> ((Button) child).getY()).max().orElse(-1);
        client.setScreen(GuideScreen.afterAxiom(AtelierClient.session(), row, () -> {
            client.setScreen(intro);
            initStage4();
        }));
        ci.cancel();
    }
}
