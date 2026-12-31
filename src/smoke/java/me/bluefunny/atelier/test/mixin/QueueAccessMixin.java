package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.ScratchQueueProbe;

/** Only withdraw the queued player's scratch node; all other permissions remain live. */
@Mixin(value = AtelierPermission.class, remap = false)
abstract class QueueAccessMixin {
    @Inject(method = "decision", at = @At("HEAD"), cancellable = true)
    private void queuedAccess(ServerPlayer player, CallbackInfoReturnable<AtelierPermission.Decision> result) {
        if ((Object) this == AtelierPermission.SCRATCH_USE && ScratchQueueProbe.suspended(player)) {
            result.setReturnValue(AtelierPermission.Decision.DENIED);
        }
    }
}
