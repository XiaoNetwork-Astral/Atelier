package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.server.ScratchSpace;

/** A level that disappears on restart must never be a player's saved login destination. */
@Mixin(ServerPlayer.class)
abstract class ScratchVisitorSave {
    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void atelier$saveOrigin(CompoundTag output, CallbackInfo ci) {
        ScratchSpace.saveOrigin((ServerPlayer) (Object) this, output);
    }
}
