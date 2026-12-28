package me.bluefunny.atelier.mixin;

import java.util.List;

import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import it.unimi.dsi.fastutil.longs.LongList;

import me.bluefunny.atelier.server.WorkOrigin;

@Mixin(targets = "com.moulberry.axiom.world_modification.ServerChunkLoadProvider$LoadTask", remap = false)
abstract class AxiomLoadTaskMixin {
    @Shadow
    @Final
    private ChunkProcessHandler handler;
    @Shadow
    @Final
    private LongList unstarted;
    @Shadow
    @Final
    private List<?> pendingLoads;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void atelier$checkOwner(CallbackInfo ci) {
        if (handler instanceof WorkOrigin.Queued work && !work.attached()) {
            // The provider still owns completion and accounting. Stop new loads and ticket
            // renewals for this task only, even if a new connection has reused the UUID.
            unstarted.clear();
            pendingLoads.clear();
            ci.cancel();
        }
    }
}
