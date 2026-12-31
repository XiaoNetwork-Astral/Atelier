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
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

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

    private static final Map<ServerGamePacketListenerImpl, ScratchVisits.Origin> VISITS = new WeakHashMap<>();

    private static final AxiomPermission[] PERMISSIONS = AxiomPermission.values();

    private record Handoff(WeakReference<ServerPlayer> owner, WeakReference<ServerLevel> world,
            Set<AxiomPermission> ceiling, long started) {
        boolean compensating() {
            return System.nanoTime() - started < AtelierPackets.REPLY_TIMEOUT_NANOS;
        }

        boolean ready(ServerPlayer player) {
            if (nativeDecision(player, AxiomPermission.USE, true) != Decision.ALLOWED) {
                return false;
            }
            // A revoked home grant can still agree with both the entry and camera snapshots.
            // Compare the cache with live home permissions before trusting it again.
            var context = AtelierPermission.capture(player);
            for (var permission : PERMISSIONS) {
                var cached = nativeDecision(player, permission, false);
                if (cached == Decision.UNAVAILABLE || (cached == Decision.ALLOWED || ceiling.contains(permission))
                        && cached != AtelierPermission.originalAxiomDecision(player, permission, context)) {
                    return false;
                }
            }
            return true;
        }
    }

    private final WeakReference<ServerPlayer> visitor;
    private final WeakReference<ScratchLevel> camera;
    private final ServerLevel world;
    private final ScratchVisits visits;
    private final Vec3 eye;
    private final boolean gameMaster;
    private final boolean activeAtEntry;
    private boolean awaitingHandshake;
    private final Object permissionContext;
    private final Set<AtelierPermission> grants = EnumSet.noneOf(AtelierPermission.class);
    private final Set<AxiomPermission> axiom = EnumSet.noneOf(AxiomPermission.class);

    WorkOrigin(ServerPlayer player, ScratchLevel camera, ScratchVisits visits) {
        this.visits = visits;
        this.camera = new WeakReference<>(camera);
        visitor = new WeakReference<>(player);
        world = player.serverLevel();
        eye = player.getEyePosition();
        gameMaster = player.canUseGameMasterBlocks();
        var handoff = returning(player);
        activeAtEntry = !NEEDS_ACTIVATION.containsKey(player) && (handoff == null
                ? AxiomServer.canUseAxiom(player)
                : entryGrant(authorized(player, handoff, AxiomPermission.USE)));
        awaitingHandshake = handoff != null && activeAtEntry;
        permissionContext = AtelierPermission.capture(player);
        // A permission granted only in the spectator dimension must never expand original-world access.
        // These sets are ceilings. The live permission checks still run on every operation and dispatch.
        for (var permission : AtelierPermission.values()) {
            if (entryGrant(permission.decisionAt(player, permissionContext))) {
                grants.add(permission);
            }
        }
        boolean waiting = handoff != null && handoff.compensating();
        for (var permission : PERMISSIONS) {
            if ((handoff == null || handoff.ceiling().contains(permission))
                    && (waiting || entryGrant(nativeDecision(player, permission, false)))
                    && entryGrant(AtelierPermission.originalAxiomDecision(player, permission, permissionContext))) {
                axiom.add(permission);
            }
        }
    }

    private static boolean entryGrant(Decision decision) {
        if (decision == Decision.UNAVAILABLE) {
            throw new IllegalStateException("Cannot verify work permissions for this visit");
        }
        return decision == Decision.ALLOWED;
    }

    private static boolean connected(ServerPlayer player) {
        return player != null && !player.hasDisconnected() && !player.isRemoved()
                && player.serverLevel().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static WorkOrigin find(ServerPlayer player) {
        return player.isSpectator() && player.serverLevel() instanceof ScratchLevel camera
                ? recorded(player, camera)
                : null;
    }

    private static ScratchVisits.Origin visit(ServerPlayer player) {
        var origin = VISITS.get(player.connection);
        if (origin != null && origin.work().visitor.get() != player) {
            if (player.connection.player == player) {
                VISITS.remove(player.connection, origin);
            }
            return null;
        }
        return origin;
    }

    // The vanilla logout save runs after the Fabric disconnect event and may run in an
    // intermediate dimension after an external teleport.
    static ScratchVisits.Origin saved(ServerPlayer player) {
        var saved = visit(player);
        if (saved != null && player.hasDisconnected()) {
            VISITS.remove(player.connection, saved);
        }
        return saved;
    }

    boolean homeAvailable(ServerPlayer player) {
        return !ScratchSpace.isScratch(world.dimension())
                && player.serverLevel().getServer().getLevel(world.dimension()) == world;
    }

    private static WorkOrigin recorded(ServerPlayer player, ScratchLevel camera) {
        var saved = visit(player);
        if (saved == null || player.hasDisconnected()) {
            return null;
        }
        var origin = saved.work();
        return origin.camera.get() == camera && origin.visits.watching(player) && origin.homeAvailable(player)
                ? origin
                : null;
    }

    static void entered(ServerPlayer player, ScratchVisits.Origin origin) {
        RETURNS.remove(player);
        VISITS.put(player.connection, origin);
    }

    static void departed(ScratchVisits.Origin origin) {
        var player = origin.work().visitor.get();
        if (player != null) {
            VISITS.remove(player.connection, origin);
        }
    }

    // Commands may change mode or teleport the visitor between server ticks. Complete the
    // departure before a request, a queued delivery or lease maintenance samples permissions.
    static boolean finishDeparture(ServerPlayer player) {
        var saved = visit(player);
        if (saved == null) {
            return true;
        }
        var work = saved.work();
        if (player.isSpectator() && player.serverLevel() == work.camera.get()) {
            return true;
        }
        if (player.hasDisconnected()) {
            return false;
        }
        work.visits.back(player);
        return visit(player) == null;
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
            return connected(actor) && target.getServer().getLevel(target.dimension()) == target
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
        if (origin != null && origin.active(player) == Decision.DENIED) {
            requireActivation(player, origin.axiom);
        }
        return origin;
    }

    void arrived(ServerPlayer player) {
        if (visitor.get() == player && player.serverLevel() == world && !player.hasDisconnected()) {
            RETURNS.put(player, new Handoff(visitor, new WeakReference<>(world), axiom, System.nanoTime()));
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
        if (origin != null && origin.active(player) == Decision.DENIED) {
            requireActivation(player, origin.axiom);
        }
        var handoff = returning(player);
        if (handoff != null && authorized(player, handoff, AxiomPermission.USE) == Decision.DENIED) {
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
        return AtelierPermission.originalAxiomDecision(player, AxiomPermission.USE,
                AtelierPermission.capture(player)) == Decision.ALLOWED;
    }

    public static void activated(ServerPlayer player) {
        if (NEEDS_ACTIVATION.containsKey(player) && outsideVisit(player) && connected(player)
                && nativeDecision(player, AxiomPermission.USE, true) == Decision.ALLOWED && liveUse(player)) {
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
        if (origin != null && nativeDecision(player, AxiomPermission.USE, false) == Decision.DENIED) {
            origin.awaitingHandshake = true;
        }
    }

    static void disconnect(ServerPlayer player) {
        RETURNS.remove(player);
        NEEDS_ACTIVATION.remove(player);
        // The visit snapshot is still needed for the terminal vanilla save.
    }

    private static Handoff returning(ServerPlayer player) {
        var handoff = RETURNS.get(player);
        if (handoff == null) {
            return null;
        }

        if (handoff.owner().get() != player || player.hasDisconnected()
                || handoff.world().get() != player.serverLevel()) {
            RETURNS.remove(player);
            return null;
        }
        return handoff;
    }

    private static Decision authorized(ServerPlayer player, Handoff handoff, AxiomPermission permission) {
        if (!handoff.ceiling().contains(AxiomPermission.USE) || !handoff.ceiling().contains(permission)) {
            return Decision.DENIED;
        }
        var context = AtelierPermission.capture(player);
        var use = AtelierPermission.originalAxiomDecision(player, AxiomPermission.USE, context);
        if (use == Decision.DENIED) {
            requireActivation(player, handoff.ceiling());
        }
        if (use != Decision.ALLOWED) {
            return use;
        }
        if (permission != AxiomPermission.USE) {
            var grant = AtelierPermission.originalAxiomDecision(player, permission, context);
            if (grant != Decision.ALLOWED) {
                return grant;
            }
        }
        // After the grace period an unsettled native cache cannot authorize work or revoke a live grant.
        if (!handoff.compensating() && (nativeDecision(player, AxiomPermission.USE, true) != Decision.ALLOWED
                || permission != AxiomPermission.USE
                        && nativeDecision(player, permission, false) != Decision.ALLOWED)) {
            return Decision.UNAVAILABLE;
        }
        return Decision.ALLOWED;
    }

    public static void limitFlight(ServerPlayer player) {
        if (player.serverLevel() instanceof ScratchLevel && player.isSpectator()) {
            var origin = visit(player);
            if (origin != null) {
                origin.work().visits.limitFlight(player);
            }
        }
    }

    public static boolean refillsVisitBudget(ServerPlayer player) {
        if (player.hasDisconnected() || NEEDS_ACTIVATION.containsKey(player)) {
            return false;
        }
        var saved = visit(player);
        if (saved != null) {
            var work = saved.work();
            return work.activeAtEntry && work.visits.watching(player) && work.homeAvailable(player);
        }
        var handoff = returning(player);
        return handoff != null && handoff.compensating() && handoff.ceiling().contains(AxiomPermission.USE);
    }

    // A pending departure can already be in another world or game mode. Accounting must not
    // use the spectator-only authorization lookup.
    public static ServerLevel budgetLevel(ServerPlayer player) {
        var saved = visit(player);
        return saved != null && saved.work().homeAvailable(player) ? saved.work().world : player.serverLevel();
    }

    public static ServerLevel level(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? player.serverLevel() : origin.world;
    }

    static void beforeTeleport(ServerPlayer player) {
        var origin = find(player);
        if (origin != null) {
            origin.visits.back(player);
            if (player.serverLevel() != origin.world) {
                throw new IllegalStateException("Could not return the visitor to the original world");
            }
        }
    }

    static Vec3 eye(ServerPlayer player) {
        var origin = find(player);
        return origin == null ? player.getEyePosition() : origin.eye;
    }

    private static boolean outsideVisit(ServerPlayer player) {
        return visit(player) == null && !ScratchSpace.isScratch(player.serverLevel().dimension());
    }

    public static Decision atelierDecision(ServerPlayer player, AtelierPermission permission) {
        if (!connected(player)) {
            return Decision.DENIED;
        }
        var origin = find(player);
        if (origin == null) {
            return outsideVisit(player) ? permission.decisionAt(player, null) : Decision.DENIED;
        }
        return origin.grants.contains(permission)
                ? permission.decisionAt(player, origin.permissionContext)
                : Decision.DENIED;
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
        return axiomPermissionDecision(player, permission) == Decision.ALLOWED;
    }

    public static Decision axiomPermissionDecision(ServerPlayer player, AxiomPermission permission) {
        return axiomDecision(player, permission, false);
    }

    public static boolean canUseAxiom(ServerPlayer player, AxiomPermission permission) {
        return axiomDecision(player, permission) == Decision.ALLOWED;
    }

    public static Decision axiomDecision(ServerPlayer player, AxiomPermission permission) {
        return axiomDecision(player, permission, true);
    }

    private static Decision axiomDecision(ServerPlayer player, AxiomPermission permission, boolean active) {
        if (!connected(player) || NEEDS_ACTIVATION.containsKey(player)) {
            return Decision.DENIED;
        }
        var origin = find(player);
        if (origin == null) {
            var handoff = returning(player);
            if (handoff != null) {
                return authorized(player, handoff, permission);
            }
            return outsideVisit(player) ? nativeDecision(player, permission, active) : Decision.DENIED;
        }
        if (!active) {
            return origin.axiomGrant(player, permission);
        }
        var use = origin.active(player);
        return permission == AxiomPermission.USE ? use : use.and(origin.axiomGrant(player, permission));
    }

    private static Decision nativeDecision(ServerPlayer player, AxiomPermission permission, boolean active) {
        try {
            return Decision.of(active
                    ? AxiomServer.canUseAxiom(player, permission)
                    : AxiomServer.hasPermission(player, permission));
        } catch (RuntimeException | LinkageError error) {
            return AtelierPermission.unavailable(permission.getPermissionNode(), error);
        }
    }

    private Decision axiomGrant(ServerPlayer player, AxiomPermission permission) {
        if (!axiom.contains(permission)) {
            return Decision.DENIED;
        }
        var grant = AtelierPermission.originalAxiomDecision(player, permission, permissionContext);
        // A queued callback can see a home revocation before the next server permission poll.
        if (permission == AxiomPermission.USE && grant == Decision.DENIED) {
            requireActivation(player, axiom);
        }
        return grant;
    }

    private Decision active(ServerPlayer player) {
        // Axiom drops the active flag each tick when the camera dimension denies USE. The same
        // connected visitor may work only at the original site, with the original and live grants.
        if (!activeAtEntry) {
            return Decision.DENIED;
        }
        var use = axiomGrant(player, AxiomPermission.USE);
        if (use != Decision.ALLOWED) {
            return use;
        }
        boolean active = AxiomServer.canUseAxiom(player);
        var camera = nativeDecision(player, AxiomPermission.USE, false);
        if (camera == Decision.DENIED) {
            awaitingHandshake = true;
        } else if (camera == Decision.ALLOWED && active) {
            awaitingHandshake = false;
        }
        if (active || awaitingHandshake) {
            return Decision.ALLOWED;
        }
        return camera == Decision.UNAVAILABLE ? camera : Decision.DENIED;
    }
}
