package me.bluefunny.atelier.test.mixin;

import java.util.function.LongSupplier;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.bluefunny.atelier.server.NbtLoadProbe;
import me.bluefunny.atelier.server.ScratchLeaseTest;
import me.bluefunny.atelier.test.ProbeTest;

@Mixin(targets = "me.bluefunny.atelier.server.ScratchBudget", remap = false)
abstract class TestScratchBudgetMixin {
    @Shadow
    private boolean initial;
    @Unique
    private long atelier$nanos;
    @Unique
    private int atelier$reads;

    @Inject(method = "readCpu", at = @At("HEAD"), cancellable = true)
    private static void atelier$validationClock(LongSupplier clock, CallbackInfoReturnable<Long> cir) {
        var nanos = NbtLoadProbe.cpuNanos();
        if (nanos != null) {
            cir.setReturnValue(nanos);
        }
    }

    @Inject(method = "begin", at = @At("HEAD"))
    private void atelier$begin(boolean mounting, CallbackInfo ci) {
        atelier$reads = 0;
    }

    @ModifyArg(method = "<init>(Ljava/util/function/LongSupplier;Ljava/util/function/LongSupplier;)V", index = 0, at = @At(value = "INVOKE", target = "Lme/bluefunny/atelier/server/ScratchBudget$Window;<init>(Ljava/util/function/LongSupplier;Ljava/util/function/LongSupplier;)V"))
    private LongSupplier atelier$clock(LongSupplier cpu) {
        var spent = ScratchLeaseTest.takeFrameTime();
        if (spent != null) {
            return () -> {
                // Only the first sample after the baseline advances the clock.
                if (atelier$reads++ == 1 && !initial) {
                    atelier$nanos += spent.getAsLong();
                }
                return atelier$nanos;
            };
        }

        var clock = ProbeTest.takeClock();
        return clock == null ? cpu : () -> atelier$nanos += clock.step(initial);
    }
}
