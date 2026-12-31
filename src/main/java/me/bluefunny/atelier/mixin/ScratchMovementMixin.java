package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.network.ServerGamePacketListenerImpl;

import me.bluefunny.atelier.server.WorkOrigin;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class ScratchMovementMixin {
    // Movement packets can be applied after the last world tick, before another operation sees the player.
    @Inject(method = "handleMovePlayer", at = @At("RETURN"))
    private void atelier$limitFlight(CallbackInfo ci) {
        WorkOrigin.limitFlight(((ServerGamePacketListenerImpl) (Object) this).player);
    }
}
