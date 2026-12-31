package me.bluefunny.atelier.mixin;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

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
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.server.WorkOrigin;

@Mixin(value = AxiomServer.class, remap = false)
abstract class AxiomActivationMixin implements NativeBatch.DispatchBudget {
    @Shadow
    @Final
    private Object2IntOpenHashMap<UUID> availableDispatchSends;

    // Native consumption tolerates overdrafts; Atelier admits a batch only against its current balance.
    @Override
    public boolean atelier$canDispatch(UUID owner, int sections) {
        return availableDispatchSends.getOrDefault(owner, 20480) >= sections * 20;
    }

    @Unique
    private static final Map<ServerGamePacketListenerImpl, List<WeakReference<ServerLevel>>> atelier$oldQueues = new WeakHashMap<>();

    @WrapOperation(method = "lambda$register$3", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;removeInt(Ljava/lang/Object;)I"))
    private static int atelier$keepDispatch(Object2IntOpenHashMap<UUID> credits, Object id, Operation<Integer> remove,
            ServerPlayer player, ServerLevel from, ServerLevel to) {
        if (player.hasDisconnected()) {
            return remove.call(credits, id);
        }
        // The queue remains with its level; only its effect on dispatch refill follows the connection.
        if (atelier$pendingIn(from, player.getUUID())) {
            var queues = atelier$oldQueues.computeIfAbsent(player.connection, ignored -> new ArrayList<>());
            if (queues.stream().noneMatch(ref -> ref.get() == from)) {
                queues.add(new WeakReference<>(from));
            }
        }
        atelier$sync(player, credits);
        return credits.getInt(id);
    }

    @WrapOperation(method = "tickPlayer", at = @At(value = "INVOKE", target = "Lcom/moulberry/axiom/world_modification/ServerChunkLoadProvider;hasPendingTasks(Ljava/util/UUID;)Z"))
    private static boolean atelier$pending(ServerChunkLoadProvider queue, UUID id, Operation<Boolean> pending,
            ServerPlayer player) {
        return pending.call(queue, id) || atelier$workPending(player, id);
    }

    @Unique
    private static boolean atelier$workPending(ServerPlayer player, UUID id) {
        var site = WorkOrigin.budgetLevel(player);
        boolean pending = site != player.level() && atelier$pendingIn(site, id);
        var queues = atelier$oldQueues.get(player.connection);
        if (queues == null) {
            return pending;
        }
        var iter = queues.iterator();
        while (iter.hasNext()) {
            var previous = iter.next().get();
            if (previous != null && player.level().getServer().getLevel(previous.dimension()) == previous
                    && atelier$pendingIn(previous, id)) {
                pending = true;
            } else {
                iter.remove();
            }
        }
        if (queues.isEmpty()) {
            atelier$oldQueues.remove(player.connection);
        }
        return pending;
    }

    @Unique
    private static boolean atelier$pendingIn(ServerLevel level, UUID id) {
        return ((ServerLevelExt) level).axiom$getChunkLoadProvider().hasPendingTasks(id);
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

    // Retain accounting for online players only. Native activation and tunnel state still use the active set.
    @ModifyArg(method = "lambda$register$0", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectSet;retainAll(Ljava/util/Collection;)Z"), slice = @Slice(from = @At(value = "FIELD", target = "Lcom/moulberry/axiom/AxiomServer;"
            + "availableDispatchSends:Lit/unimi/dsi/fastutil/objects/Object2IntOpenHashMap;")))
    private static Collection<UUID> atelier$dispatch(Collection<UUID> active, @Local(ordinal = 1) Set<UUID> online,
            @Local(argsOnly = true) MinecraftServer game) {
        var axiom = ((MinecraftServerExt) game).axiom$getAxiomServer();
        var credits = ((AxiomActivationMixin) (Object) axiom).availableDispatchSends;
        for (var player : game.getPlayerList().getPlayers()) {
            var id = player.getUUID();
            if (!active.contains(id) && WorkOrigin.refillsVisitBudget(player)) {
                WorkOrigin.cameraDenied(player);
                // Inactive visitors miss tickPlayer; use its units, refill and pending-load pause.
                if (credits.containsKey(id) && !atelier$pendingIn(player.level(), id)
                        && !atelier$workPending(player, id)) {
                    credits.put(id, Math.min(20480, credits.getInt(id) + 1024));
                }
            }
        }
        return online;
    }

    @ModifyArg(method = "lambda$register$0", at = @At(value = "INVOKE", target = "Ljava/util/Set;retainAll(Ljava/util/Collection;)Z"), slice = @Slice(from = @At(value = "FIELD", target = "Lcom/moulberry/axiom/AxiomServer;"
            + "blockEntityDecompressionLimiters:Ljava/util/Map;")))
    private static Collection<UUID> atelier$decompression(Collection<UUID> active,
            @Local(ordinal = 1) Set<UUID> online) {
        return online;
    }

    @Inject(method = "onAxiomActive", at = @At("TAIL"))
    private static void atelier$activated(MinecraftServer server, ServerPlayer player, CallbackInfo ci) {
        var axiom = ((MinecraftServerExt) server).axiom$getAxiomServer();
        atelier$sync(player, ((AxiomActivationMixin) (Object) axiom).availableDispatchSends);
        WorkOrigin.activated(player);
    }
}
