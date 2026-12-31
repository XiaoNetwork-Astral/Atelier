package me.bluefunny.atelier.test.mixin;

import java.util.function.LongSupplier;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.bluefunny.atelier.server.CpuProbe;

@Mixin(targets = "me.bluefunny.atelier.server.ScratchBudget", remap = false)
abstract class CpuClockMixin {
    @Inject(method = "readCpu", at = @At("HEAD"), cancellable = true)
    private static void atelier$validationClock(LongSupplier clock, CallbackInfoReturnable<Long> cir) {
        var nanos = CpuProbe.validationNanos();
        if (nanos != null) {
            cir.setReturnValue(nanos);
        }
    }

    @Inject(method = "begin", at = @At("HEAD"))
    private void atelier$beginFrame(boolean loading, CallbackInfo ci) {
        CpuProbe.begin(loading);
    }

    @ModifyArg(method = "<init>(Ljava/util/function/LongSupplier;Ljava/util/function/LongSupplier;)V", index = 0, at = @At(value = "INVOKE", target = "Lme/bluefunny/atelier/server/ScratchBudget$Window;<init>(Ljava/util/function/LongSupplier;Ljava/util/function/LongSupplier;)V"))
    private LongSupplier atelier$clock(LongSupplier cpu) {
        return () -> CpuProbe.sample(cpu);
    }
}
