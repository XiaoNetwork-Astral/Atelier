package me.bluefunny.atelier.client.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;

@Mixin(LocalPlayer.class)
abstract class ScratchFlightMixin {
    @ModifyVariable(method = "move", at = @At("HEAD"), argsOnly = true)
    private Vec3 atelier$limitFlight(Vec3 motion) {
        return AtelierClient.limitFlight((LocalPlayer) (Object) this, motion);
    }
}
