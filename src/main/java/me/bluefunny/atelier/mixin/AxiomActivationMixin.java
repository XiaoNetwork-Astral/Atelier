package me.bluefunny.atelier.mixin;

import java.util.Collection;
import java.util.HashSet;
import java.util.UUID;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.hooks.ServerLevelExt;
import com.moulberry.axiom.packets.AxiomClientboundUpdateAvailableDispatchSends;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.WorkOrigin;

@Mixin(value = AxiomServer.class, remap = false)
abstract class AxiomActivationMixin {
    @Shadow
    @Final
    private Object2IntOpenHashMap<UUID> availableDispatchSends;

    // Changing the spectator camera must not mint a new allowance. Ordinary dimension
    // changes and native packet authorization are still handled entirely by Axiom.
    @WrapOperation(method = "lambda$register$1", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;removeInt(Ljava/lang/Object;)I"))
    private static int atelier$keepDispatch(Object2IntOpenHashMap<UUID> credits, Object id, Operation<Integer> remove,
            ServerPlayer player, ServerLevel from, ServerLevel to) {
        if (ScratchSpace.temporary(from) || ScratchSpace.temporary(to) || WorkOrigin.keepsBudget(player)) {
            atelier$sync(player, credits);
            return credits.getInt(id);
        }
        return remove.call(credits, id);
    }

    @WrapOperation(method = "tickPlayer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;hasPendingTasks(Ljava/util/UUID;)Z"))
    private static boolean atelier$pending(ServerChunkLoadProvider queue, UUID id, Operation<Boolean> pending,
            ServerPlayer player) {
        return pending.call(queue, id) || atelier$workPending(player, id);
    }

    @Unique
    private static boolean atelier$workPending(ServerPlayer player, UUID id) {
        var site = WorkOrigin.level(player);
        return site != player.serverLevel() && ((ServerLevelExt) site).axiom$getChunkLoadProvider().hasPendingTasks(id);
    }

    @Unique
    private static void atelier$sync(ServerPlayer player, Object2IntOpenHashMap<UUID> credits) {
        // Dispatcher resets on a dimension change or a hello. Its packet adds, then clamps;
        // use the retained balance as the cap without crediting the server a second time.
        var id = player.getUUID();
        if (credits.containsKey(id) && AxiomServer.canUseAxiom(player, AxiomPermission.USE)) {
            int sends = Math.max(0, credits.getInt(id) / 20);
            new AxiomClientboundUpdateAvailableDispatchSends(1024, sends).send(player);
        }
    }

    // Extend just the two accounting retainAll calls. Never add a visitor to the active,
    // tunnel or permission sets when the camera is denied native USE.
    @ModifyArg(method = "lambda$register$0", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectSet;retainAll(Ljava/util/Collection;)Z"), slice = @Slice(from = @At(value = "FIELD", target = "Lcom/moulberry/axiom/AxiomServer;"
            + "availableDispatchSends:Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;")))
    private static Collection<UUID> atelier$dispatch(Collection<UUID> active,
            @Local(argsOnly = true) MinecraftServer game) {
        var axiom = ((MinecraftServerExt) game).axiom$getAxiomServer();
        return atelier$budgetOwners(active, game, ((AxiomActivationMixin) (Object) axiom).availableDispatchSends);
    }

    @ModifyArg(method = "lambda$register$0", at = @At(value = "INVOKE", target = "Ljava/util/Set;retainAll(Ljava/util/Collection;)Z"), slice = @Slice(from = @At(value = "FIELD", target = "Lcom/moulberry/axiom/AxiomServer;"
            + "blockEntityDecompressionLimiters:Ljava/util/Map;")))
    private static Collection<UUID> atelier$decompression(Collection<UUID> active,
            @Local(argsOnly = true) MinecraftServer game) {
        return atelier$budgetOwners(active, game, null);
    }

    @Unique
    private static Collection<UUID> atelier$budgetOwners(Collection<UUID> active, MinecraftServer game,
            Object2IntOpenHashMap<UUID> credits) {
        Collection<UUID> retained = active;
        for (var player : game.getPlayerList().getPlayers()) {
            var id = player.getUUID();
            if (active.contains(id) || !WorkOrigin.keepsBudget(player)) {
                continue;
            }
            if (retained == active) {
                retained = new HashSet<>(active);
            }
            retained.add(id);
            // Inactive visitors miss tickPlayer. Match Axiom's 1/20-send units and pending-load pause.
            if (credits != null) {
                WorkOrigin.cameraDenied(player);
                if (credits.containsKey(id)
                        && !((ServerLevelExt) player.serverLevel()).axiom$getChunkLoadProvider().hasPendingTasks(id)
                        && !atelier$workPending(player, id)) {
                    credits.put(id, Math.min(20480, credits.getInt(id) + 1024));
                }
            }
        }
        return retained;
    }

    @Inject(method = "onAxiomActive", at = @At("TAIL"))
    private static void atelier$activated(MinecraftServer server, ServerPlayer player, CallbackInfo ci) {
        if (WorkOrigin.visitBudget(player)) {
            var axiom = ((MinecraftServerExt) server).axiom$getAxiomServer();
            atelier$sync(player, ((AxiomActivationMixin) (Object) axiom).availableDispatchSends);
        }
        WorkOrigin.activated(player);
    }
}
