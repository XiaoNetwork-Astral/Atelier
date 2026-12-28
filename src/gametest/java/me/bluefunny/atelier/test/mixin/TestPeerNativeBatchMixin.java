package me.bluefunny.atelier.test.mixin;

import java.util.List;

import com.moulberry.axiom.collections.PositionSet;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.test.PeerTest;

@Mixin(value = NativeBatch.class, remap = false)
abstract class TestPeerNativeBatchMixin {
    @Shadow
    @Final
    private ServerPlayer owner;
    @Shadow
    @Final
    private List<NativeBatch.Change> changes;

    @Inject(method = "accept(Lcom/moulberry/axiom/collections/PositionSet;)V", at = @At("HEAD"), cancellable = true)
    private void atelier$holdTailConfirmation(PositionSet candidates, CallbackInfo callback) {
        // Axiom has already applied the buffer. Keep the actual callback and its readback until the test releases it.
        var batch = (NativeBatch) (Object) this;
        if (PeerTest.holdNativeTail(owner.getUUID(), changes, () -> batch.accept(candidates))) {
            callback.cancel();
        }
    }
}
