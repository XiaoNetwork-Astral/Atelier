package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.AxiomClient;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.client.ui.AtelierControls;

@Mixin(value = AxiomClient.class, remap = false)
abstract class AxiomTipMixin {
    // Follow Axiom's actual config hint, including its introduction, key conflict and preference checks.
    @Inject(method = "onAxiomEnabled", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/utils/ChatUtils;info(Ljava/lang/String;)V", shift = At.Shift.AFTER), require = 1, allow = 1)
    private static void atelier$configTip(CallbackInfo ci) {
        var client = Minecraft.getInstance();
        if (client.player == null) {
            return;
        }

        client.gui.hud.getChat().addClientSystemMessage(AtelierControls.configTip());
    }
}
