package me.bluefunny.atelier.server;

import java.lang.ref.WeakReference;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.packets.AxiomClientboundEnable;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.network.AtelierPackets;

/** A visit changes the camera. Only the server that admitted the visitor can resolve the original work world. */
public final class WorkOrigin {
    // Axiom re-enables a visitor after the next handshake. Do not invalidate ongoing Atelier
    // work while that round trip is pending. This map is used only on the server thread.
    private static final Map<ServerPlayer, Handoff> RETURNS = new WeakHashMap<>();
    // Positive compensation belongs to one world. Revocation follows this connection across worlds.
    private static final Map<ServerPlayer, Revocation> NEEDS_ACTIVATION = new WeakHashMap<>();

    private enum Revocation {
        PENDING_STOP,
        STOPPED,
        REACTIVATED
    }

    private static final Map<ServerPlayer, WeakReference<ScratchLevel>> CAMERAS = new WeakHashMap<>();

    private static final AxiomPermission[] PERMISSIONS = AxiomPermission.values();

    private record Handoff(WeakReference<ServerLevel> world, Set<AxiomPermission> ceiling, long started) {
        boolean compensating() {
            return System.nanoTime() - started < AtelierPackets.REPLY_TIMEOUT_NANOS;
        }

        boolean ready(ServerPlayer player) {
            if (!AxiomServer.canUseAxiom(player, AxiomPermission.USE)) {
                return false;
            }
            // A revoked home grant can still agree with both the entry and camera snapshots.
            // Compare the cache with live home permissions before trusting it again.
            var context = AtelierPermission.capture(player);
            boolean waiting = compensating();
            for (var permission : PERMISSIONS) {
                boolean cached = AxiomServer.hasPermission(player, permission);
                if ((cached || waiting && ceiling.contains(permission))
                        && cached != AtelierPermission.allowsOriginal(player, permission, context)) {
                    return false;
                }
            }
            return true;
        }
    }

    private final WeakReference<ServerPlayer> visitor;
    private final ServerLevel world;
    private final ScratchVisits visits;
    private final Vec3 eye;
    private final boolean creative;
    private final boolean gameMaster;
    private final boolean activeAtEntry;
    private boolean awaitingHandshake;
    private final Object permissionContext;
    private final Set<AtelierPermission> grants = EnumSet.noneOf(AtelierPermission.class);
    private final Set<AxiomPermission> axiom = EnumSet.noneOf(AxiomPermission.class);

    WorkOrigin(ServerPlayer player, ScratchVisits visits) {
        this.visits = visits;
        visitor = new WeakReference<>(player);
        world = player.serverLevel();
        eye = player.getEyePosition();
        creative = player.isCreative();
        gameMaster = player.canUseGameMasterBlocks();
        var handoff = returning(player);
        activeAtEntry = !NEEDS_ACTIVATION.containsKey(player) && (handoff == null
                ? AxiomServer.canUseAxiom(player)
                : authorized(player, handoff, AxiomPermission.USE));
        awaitingHandshake = handoff != null && activeAtEntry;
        permissionContext = AtelierPermission.capture(player);
        // A permission granted only in the spectator dimension must never expand original-world access.
        // These sets are ceilings. The live permission checks still run on every operation and dispatch.
        for (var permission : AtelierPermission.values()) {
            if (permission.allowed(player)) {
                grants.add(permission);
            }
        }
        boolean waiting = handoff != null && handoff.compensating();
        for (var permission : PERMISSIONS) {
            if ((handoff == null || handoff.ceiling().contains(permission))
                    && (waiting || AxiomServer.hasPermission(player, permission))
                    && AtelierPermission.allowsOriginal(player, permission, permissionContext)) {
                axiom.add(permission);
            }
        }
    }

    private static WorkOrigin find(ServerPlayer player) {
        return player.isSpectator() && player.serverLevel() instanceof ScratchLevel camera
                ? recorded(player, camera)
                : null;
    }

    // Losing spectator mode forces a return. Only the departure path may use this
    // record without spectator mode; all work requests still go through find().
    private static WorkOrigin recorded(ServerPlayer player, ScratchLevel scratch) {
        if (scratch == null || player.hasDisconnected()) {
            return null;
        }
        var saved = scratch.origins.get(player.getUUID());
        if (saved == null) {
            return null;
        }
        var origin = saved.work();
        return origin.visitor.get() == player && origin.visits.watching(player)
                && !ScratchSpace.isScratch(origin.world.dimension())
                && scratch.getServer().getLevel(origin.world.dimension()) == origin.world ? origin : null;
    }

    static void entered(ServerPlayer player, ScratchLevel camera) {
        RETURNS.remove(player);
        CAMERAS.put(player, new WeakReference<>(camera));
    }

    static void departed(ServerPlayer player) {
        CAMERAS.remove(player);
    }

    // Commands may change mode or teleport the visitor between server ticks. Complete the
    // departure before a request, a queued delivery or lease maintenance samples permissions.
    static boolean finishDeparture(ServerPlayer player) {
        var reference = CAMERAS.get(player);
        if (reference == null) {
            return true;
        }
        var camera = reference.get();
        if (camera == null || player.isSpectator() && player.serverLevel() == camera) {
            return true;
        }
        var saved = camera.origins.get(player.getUUID());
        if (saved == null || saved.work().visitor.get() != player || player.hasDisconnected()) {
            return false;
        }
        saved.work().visits.back(player);
        return !CAMERAS.containsKey(player);
    }

    // Axiom's level-local lookup misses spectators in the camera world. Bind both the task
    // lifetime and every callback to the original online object, never just its UUID.
    public abstract static class Queued implements ChunkProcessHandler {
        private final ServerPlayer actor;
        private final ServerLevel target;

        protected Queued(ServerPlayer actor, ServerLevel target) {
            this.actor = actor;
            this.target = target;
        }

        public boolean attached() {
            return !actor.hasDisconnected() && !actor.isRemoved()
                    && target.getServer().getPlayerList().getPlayer(actor.getUUID()) == actor
                    && finishDeparture(actor) && level(actor) == target;
        }

        protected final ServerPlayer resolve(ServerPlayer source) {
            if (source != null && source != actor || !attached()) {
                return null;
            }
            // A task may have captured null just before an automatic return in this same tick.
            return source != null || actor.serverLevel() != target || returning(actor) != null ? actor : null;
        }
    }

    static WorkOrigin leaving(ServerPlayer player, ScratchLevel camera) {
        var origin = recorded(player, camera);
        if (origin != null && !origin.active(player)) {
            requireActivation(player, origin.axiom);
        }
        return origin;
    }

    void arrived(ServerPlayer player) {
        if (visitor.get() == player && player.serverLevel() == world && !player.hasDisconnected()) {
            RETURNS.put(player, new Handoff(new WeakReference<>(world), axiom, System.nanoTime()));
        }
    }

    // Poll for a settled cache once per server tick, not once per permission or edited cell.
    static void reconcile(ServerPlayer player) {
        var handoff = returning(player);
        if (NEEDS_ACTIVATION.containsKey(player)) {
            // A camera grant may have kept native USE active throughout a home revocation.
            // Retire that stale activation once a real dimension can receive a fresh hello.
            if (NEEDS_ACTIVATION.get(player) != Revocation.REACTIVATED && outsideVisit(player)
                    && AxiomServer.canUseAxiom(player) && liveUse(player)) {
                var server = ((MinecraftServerExt) player.serverLevel().getServer()).axiom$getAxiomServer();
                if (server.activeAxiomPlayers.remove(player.getUUID())) {
                    new AxiomClientboundEnable(false, null).send(player);
                }
            }
        } else if (handoff != null && handoff.ready(player)) {
            RETURNS.remove(player);
        }
    }

    static void revoke(ServerPlayer player) {
        // Revoking atelier.use alone must not disrupt the player's native Axiom session.
        var origin = find(player);
        if (origin != null && !origin.active(player)) {
            requireActivation(player, origin.axiom);
        }
        var handoff = returning(player);
        if (handoff != null && !authorized(player, handoff, AxiomPermission.USE)) {
            requireActivation(player, handoff.ceiling());
        }
    }

    private static void requireActivation(ServerPlayer player, Set<AxiomPermission> ceiling) {
        ceiling.remove(AxiomPermission.USE);
        if (NEEDS_ACTIVATION.get(player) != Revocation.STOPPED) {
            NEEDS_ACTIVATION.put(player, Revocation.PENDING_STOP);
        }
    }

    private static boolean liveUse(ServerPlayer player) {
        return AtelierPermission.allowsOriginal(player, AxiomPermission.USE, AtelierPermission.capture(player));
    }

    public static void activated(ServerPlayer player) {
        if (NEEDS_ACTIVATION.containsKey(player) && outsideVisit(player) && !player.hasDisconnected()
                && AxiomServer.canUseAxiom(player, AxiomPermission.USE) && liveUse(player)) {
            // A hello may finish between observing a revocation and the next access poll. Keep
            // denying requests until the previous generation and its actions have been retired.
            if (!NEEDS_ACTIVATION.remove(player, Revocation.STOPPED)) {
                NEEDS_ACTIVATION.put(player, Revocation.REACTIVATED);
            }
            var handoff = returning(player);
            if (handoff != null) {
                handoff.ceiling().add(AxiomPermission.USE);
            }
        }
    }

    static void stopped(ServerPlayer player) {
        if (!NEEDS_ACTIVATION.replace(player, Revocation.PENDING_STOP, Revocation.STOPPED)) {
            NEEDS_ACTIVATION.remove(player, Revocation.REACTIVATED);
        }
    }

    public static void cameraDenied(ServerPlayer player) {
        var origin = find(player);
        if (origin != null && !AxiomServer.hasPermission(player, AxiomPermission.USE)) {
            origin.awaitingHandshake = true;
        }
    }

    static void disconnect(ServerPlayer player) {
        RETURNS.remove(player);
        NEEDS_ACTIVATION.remove(player);
        departed(player);
    }

    private static Handoff returning(ServerPlayer player) {
        var handoff = RETURNS.get(player);
        if (handoff == null) {
            return null;
        }

        if (player.hasDisconnected() || handoff.world().get() != player.serverLevel()) {
            RETURNS.remove(player);
            return null;
        }
        return handoff;
    }

    private static boolean authorized(ServerPlayer player, Handoff handoff, AxiomPermission permission) {
        if (!handoff.ceiling().contains(AxiomPermission.USE) || !handoff.ceiling().contains(permission)) {
            return false;
        }
        // A stale, unrelated camera grant must not disable a settled home permission.
        // After the grace period require the native grant as well as the live home check.
        if (!handoff.compensating() && (!AxiomServer.canUseAxiom(player, AxiomPermission.USE)
                || permission != AxiomPermission.USE && !AxiomServer.hasPermission(player, permission))) {
            return false;
        }
        var context = AtelierPermission.capture(player);
        if (!AtelierPermission.allowsOriginal(player, AxiomPermission.USE, context)) {
            requireActivation(player, handoff.ceiling());
            return false;
        }
        return permission == AxiomPermission.USE || AtelierPermission.allowsOriginal(player, permission, context);
    }

    public static boolean keepsBudget(ServerPlayer player) {
        return !NEEDS_ACTIVATION.containsKey(player) && visitBudget(player);
    }

    // A native hello can reset the client before Atelier retires the revoked generation.
    // Synchronizing an existing balance must neither replenish it nor enable work.
    public static boolean visitBudget(ServerPlayer player) {
        if (player.hasDisconnected()) {
            return false;
        }
        if (CAMERAS.containsKey(player)) {
            return true;
        }
        var handoff = returning(player);
        return handoff != null && handoff.compensating();
    }

    public static ServerLevel level(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? player.serverLevel() : origin.world;
    }

    static void beforeTeleport(ServerPlayer player) {
        var origin = find(player);
        if (origin != null) {
            origin.visits.back(player);
            if (player.level() != origin.world) {
                throw new IllegalStateException("Could not return the visitor to the original world");
            }
        }
    }

    static Vec3 eye(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? player.getEyePosition() : origin.eye;
    }

    public static boolean creative(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? player.isCreative() : origin.creative;
    }

    private static boolean outsideVisit(ServerPlayer player) {
        return !CAMERAS.containsKey(player) && !ScratchSpace.isScratch(player.serverLevel().dimension());
    }

    static boolean permits(ServerPlayer player, AtelierPermission permission) {
        var origin = find(player);
        return origin == null
                ? outsideVisit(player)
                : origin.grants.contains(permission);
    }

    static Object permissionContext(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? null : origin.permissionContext;
    }

    public static boolean canUseGameMasterBlocks(ServerPlayer player) {
        var origin = find(player);
        if (origin == null) {
            return outsideVisit(player) && player.canUseGameMasterBlocks();
        }
        // Spectator mode clears instabuild. Keep the original ceiling and require current command authority.
        return origin.gameMaster && AtelierPermission.gameMaster(player);
    }

    public static boolean hasPermission(ServerPlayer player, AxiomPermission permission) {
        if (NEEDS_ACTIVATION.containsKey(player)) {
            return false;
        }
        var origin = find(player);
        if (origin == null) {
            var handoff = returning(player);
            if (handoff != null) {
                return authorized(player, handoff, permission);
            }
            return outsideVisit(player)
                    && AxiomServer.hasPermission(player, permission);
        }
        return origin.allowed(player, permission);
    }

    private boolean allowed(ServerPlayer player, AxiomPermission permission) {
        if (!axiom.contains(permission)) {
            return false;
        }
        if (AtelierPermission.allowsOriginal(player, permission, permissionContext)) {
            return true;
        }
        // A queued callback can see a home revocation before the next server permission poll.
        if (permission == AxiomPermission.USE) {
            requireActivation(player, axiom);
        }
        return false;
    }

    public static boolean canUseAxiom(ServerPlayer player, AxiomPermission permission) {
        if (NEEDS_ACTIVATION.containsKey(player)) {
            return false;
        }
        var origin = find(player);
        if (origin == null) {
            var handoff = returning(player);
            if (handoff != null) {
                return authorized(player, handoff, permission);
            }
            return outsideVisit(player)
                    && AxiomServer.canUseAxiom(player, permission);
        }

        return origin.active(player) && (permission == AxiomPermission.USE || origin.allowed(player, permission));
    }

    private boolean active(ServerPlayer player) {
        // Axiom drops the active flag each tick when the camera dimension denies USE. The same
        // connected visitor may work only at the original site, with the original and live grants.
        if (!activeAtEntry || !allowed(player, AxiomPermission.USE)) {
            return false;
        }
        boolean active = AxiomServer.canUseAxiom(player);
        if (!AxiomServer.hasPermission(player, AxiomPermission.USE)) {
            awaitingHandshake = true;
        } else if (active) {
            awaitingHandshake = false;
        }
        return active || awaitingHandshake;
    }
}
