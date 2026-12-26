package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(LevelTicks.class)
abstract class ScratchTicksMixin {

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void atelier$queue(ScheduledTick<?> tick, CallbackInfo ci) {
        if (ScratchSpace.schedule(this, tick)) {
            ci.cancel();
        }
    }
}
