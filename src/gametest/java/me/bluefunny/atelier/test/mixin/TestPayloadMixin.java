package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.test.GameMeasurements;

@Mixin(value = AtelierPackets.Display.class, remap = false)
abstract class TestPayloadMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void bytes(String payload, CallbackInfo ci) {
        // Integrated test servers can pass the packet object without a codec round trip.
        if (Thread.currentThread().getName().equals("Server thread")) {
            GameMeasurements.display(payload);
        }
    }
}
