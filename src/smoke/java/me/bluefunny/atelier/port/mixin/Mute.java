package me.bluefunny.atelier.port.mixin;

import com.mojang.blaze3d.audio.Channel;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(Channel.class)
abstract class Mute {
    @ModifyVariable(method = "setVolume", at = @At("HEAD"), argsOnly = true)
    private float mute(float volume) {
        return 0;
    }
}
