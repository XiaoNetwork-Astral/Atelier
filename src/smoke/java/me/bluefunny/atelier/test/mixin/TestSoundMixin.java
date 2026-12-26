package me.bluefunny.atelier.test.mixin;

import com.mojang.blaze3d.audio.Listener;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Silence only test clients without changing any saved sound options. */
@Mixin(Listener.class)
abstract class TestSoundMixin {
    @ModifyVariable(method = "setGain", at = @At("HEAD"), argsOnly = true)
    private float testVolume(float gain) {
        return Boolean.getBoolean("atelier.test.audio") ? gain : 0.0F;
    }
}
