package me.bluefunny.atelier.test.mixin;

import java.util.UUID;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import me.bluefunny.atelier.test.TestAccess;

/** Hold the camera cache or active flag across real server ticks in the isolated game. */
@Mixin(value = AxiomServer.class, remap = false)
abstract class TestPermissionMixin implements TestAccess.Credits {
    @Shadow
    @Final
    private Object2IntOpenHashMap<UUID> availableDispatchSends;

    @Override
    public int atelier$credits(UUID id) {
        return availableDispatchSends.getOrDefault(id, -1);
    }

    @Inject(method = "onAxiomActive", at = @At("TAIL"))
    private static void recordHandshake(MinecraftServer server, ServerPlayer player, CallbackInfo ci) {
        TestAccess.activated(player);
    }

    @Inject(method = "onAxiomActive", at = @At("HEAD"), cancellable = true)
    private static void delayHandshake(MinecraftServer server, ServerPlayer player, CallbackInfo ci) {
        if (TestAccess.waiting(player)) {
            ci.cancel();
        }
    }

    @Inject(method = "hasPermission", at = @At("HEAD"), cancellable = true)
    private static void deny(ServerPlayer player, AxiomPermission permission, CallbackInfoReturnable<Boolean> result) {
        if (TestAccess.denied(player, permission)) {
            result.setReturnValue(false);
        } else if (TestAccess.cachedGrant(player, permission)) {
            result.setReturnValue(true);
        }
    }
}
