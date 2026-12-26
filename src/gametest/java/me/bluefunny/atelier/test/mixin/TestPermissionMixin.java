package me.bluefunny.atelier.test.mixin;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.test.TestAccess;

/** Hold a single Axiom permission denied across handshake refreshes in the isolated game. */
@Mixin(value = AxiomServer.class, remap = false)
abstract class TestPermissionMixin {
    @Inject(method = "hasPermission", at = @At("HEAD"), cancellable = true)
    private static void deny(ServerPlayer player, AxiomPermission permission, CallbackInfoReturnable<Boolean> result) {
        if (TestAccess.denied(player, permission)) {
            result.setReturnValue(false);
        }
    }
}
