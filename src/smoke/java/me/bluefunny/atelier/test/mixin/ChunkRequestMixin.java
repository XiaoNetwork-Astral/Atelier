package me.bluefunny.atelier.test.mixin;

import com.moulberry.axiom.restrictions.AxiomPermission;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.client.StructureProbe;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.EntityScenarios;
import me.bluefunny.atelier.server.WorkOrigin;

/** Restrict only the probe under test, after the live permission check. */
@Mixin(value = WorkOrigin.class, remap = false)
abstract class ChunkRequestMixin {
    @Inject(method = "nativeDecision", at = @At("RETURN"), cancellable = true)
    private static void restrictChunkRequests(ServerPlayer player, AxiomPermission permission, boolean active,
            CallbackInfoReturnable<Decision> result) {
        if (result.getReturnValue() == Decision.ALLOWED
                && (permission == AxiomPermission.CHUNK_REQUEST && StructureProbe.chunkRequestsDenied(player.getUUID())
                        || EntityScenarios.nativeDenied(player, permission))) {
            result.setReturnValue(Decision.DENIED);
        }
    }
}
