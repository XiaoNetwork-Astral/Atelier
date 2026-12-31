package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.server.NbtTrial;
import me.bluefunny.atelier.server.ScratchSpace;

@Mixin(LevelTicks.class)
abstract class ScratchTicksMixin {

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void atelier$queue(ScheduledTick<?> tick, CallbackInfo ci) {
        if (ScratchSpace.schedule(this, tick)) {
            ci.cancel();
        }
    }

    @Inject(method = "hasScheduledTick", at = @At("HEAD"), cancellable = true)
    private void atelier$pending(BlockPos pos, Object type, CallbackInfoReturnable<Boolean> ci) {
        var scheduled = NbtTrial.scheduled(this, pos, type, false);
        if (scheduled != null) {
            ci.setReturnValue(scheduled);
        } else if (ScratchSpace.scheduled(this, pos, type)) {
            ci.setReturnValue(true);
        }
    }

    @Inject(method = "willTickThisTick", at = @At("HEAD"), cancellable = true)
    private void atelier$due(BlockPos pos, Object type, CallbackInfoReturnable<Boolean> ci) {
        var scheduled = NbtTrial.scheduled(this, pos, type, true);
        if (scheduled != null) {
            ci.setReturnValue(scheduled);
        }
    }

    @Inject(method = "count", at = @At("HEAD"), cancellable = true)
    private void atelier$count(CallbackInfoReturnable<Integer> ci) {
        var count = NbtTrial.scheduledCount(this);
        if (count != null) {
            ci.setReturnValue(count);
        }
    }

    @Inject(method = {"clearArea", "copyArea", "copyAreaFrom", "tick"}, at = @At("HEAD"), cancellable = true)
    private void atelier$bulkEdit(CallbackInfo ci) {
        if (NbtTrial.rejectSchedulerEdit()) {
            ci.cancel();
        }
    }
}
