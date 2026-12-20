package me.bluefunny.atelier.client.mixin;

import com.moulberry.axiom.AxiomClient;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;

@Mixin(value = AxiomClient.class, remap = false)
abstract class AxiomTipMixin {
    // Follow Axiom's actual config hint, including its introduction, key conflict and preference checks.
    @Inject(method = "onAxiomEnabled", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/utils/ChatUtils;info(Ljava/lang/String;)V", shift = At.Shift.AFTER), require = 1, allow = 1)
    private static void atelier$configTip(CallbackInfo ci) {
        var client = Minecraft.getInstance();
        if (client.player == null)
            return;
        var command = Component.literal("/atelierconfig")
                .withStyle(style -> style.withClickEvent(new ClickEvent.RunCommand("/atelierconfig")));
        client.gui.getChat().addMessage(Component.translatable("atelier.config.tip", command)
                .withStyle(ChatFormatting.GREEN));
    }
}
