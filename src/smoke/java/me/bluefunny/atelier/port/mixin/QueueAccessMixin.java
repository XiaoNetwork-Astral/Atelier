package me.bluefunny.atelier.port.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.server.ScratchQueueProbe;
import me.bluefunny.atelier.server.ScratchSpace;

/** Simulate permission changes within one dedicated test tick, without modifying operator grants. */
@Mixin(value = ScratchSpace.class, remap = false)
abstract class QueueAccessMixin {
    @Inject(method = "canUse", at = @At("HEAD"), cancellable = true)
    private static void queuedAccess(ServerPlayer player, CallbackInfoReturnable<Boolean> result) {
        var decision = ScratchQueueProbe.access(player);
        if (decision != null) {
            result.setReturnValue(decision);
        }
    }
}
