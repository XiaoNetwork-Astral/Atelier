package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import me.bluefunny.atelier.server.ScratchSpace;

/** Save the visit's return point, even during an external dimension change before departure. */
@Mixin(ServerPlayer.class)
abstract class ScratchVisitorSave {
    // Attaching a spectator camera also teleports its owner to the target entity.
    @Inject(method = "setCamera", at = @At("HEAD"), cancellable = true)
    private void atelier$keepVisitCamera(Entity target, CallbackInfo ci) {
        var player = (ServerPlayer) (Object) this;
        if (target != null && target != player && ScratchSpace.temporary(player.serverLevel())) {
            ci.cancel();
        }
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void atelier$saveOrigin(CompoundTag output, CallbackInfo ci) {
        ScratchSpace.saveOrigin((ServerPlayer) (Object) this, output);
    }
}
