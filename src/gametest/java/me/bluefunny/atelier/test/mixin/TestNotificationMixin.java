package me.bluefunny.atelier.test.mixin;

import java.util.function.Consumer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.bluefunny.atelier.bridge.LocalBridge;
import me.bluefunny.atelier.test.VerificationDeliveryTest;

@Mixin(value = LocalBridge.class, remap = false)
abstract class TestNotificationMixin {
    @Inject(method = "offerNotification", at = @At("HEAD"), cancellable = true)
    private void atelier$holdVerification(LocalBridge.Peer peer, String line,
            Consumer<LocalBridge.NotificationReceipt> receipt,
            CallbackInfoReturnable<LocalBridge.NotificationStatus> callback) {
        if (VerificationDeliveryTest.capture(line, receipt)) {
            callback.setReturnValue(LocalBridge.NotificationStatus.QUEUED);
        }
    }
}
