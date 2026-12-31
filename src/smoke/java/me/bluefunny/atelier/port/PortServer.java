package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.WEST;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.mojang.authlib.GameProfile;
import com.moulberry.axiom.AxiomServer;

import org.slf4j.LoggerFactory;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.ServerOpListEntry;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.CinemaNoteFixture;
import me.bluefunny.atelier.server.LinkProbe;
import me.bluefunny.atelier.server.RewindProbe;
import me.bluefunny.atelier.server.ScratchFaultProbe;
import me.bluefunny.atelier.server.ScratchQueueProbe;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;

/** The test mod never starts a server or accepts a license. The isolated test runner owns its lifetime. */
public final class PortServer implements DedicatedServerModInitializer {
    private final RoundTrip trip = new RoundTrip();
    private final PeerOutlineFixture outlines = new PeerOutlineFixture();
    private final RewindProbe observerRewind = new RewindProbe();
    private final CinemaServer cinema = Boolean.getBoolean("atelier.cinema") ? new CinemaServer() : null;
    private RewindProbe builderRewind;
    private GameProfile grantedObserver;
    private boolean done;
    private int ticks;
    private int grantedAt;
    private int nextNote = -1;
    private long movedNoteRevision;
    private Runnable restoreNoteReceiver;
    private ServerPlayer deniedNoteRead;
    private ServerPlayer deniedNoteBuild;
    private int syncStep;
    private long blueprintRevision;
    private boolean blueprintReplaced;
    private ServerPlayer deniedContents;

    @Override
    public void onInitializeServer() {
        require(Boolean.getBoolean("atelier.portSmoke"), "Expected an isolated server");
        var id = UUID.fromString(System.getProperty("atelier.portWorld"));
        PermissionCheckEvent.EVENT.register((source, node) -> {
            var entity = source instanceof CommandSourceStack stack ? stack.getEntity() : null;
            return (node.equals("atelier.read") && (outlines.deniesRead(entity)
                    || deniedNoteRead != null && entity == deniedNoteRead)
                    || node.equals("atelier.build") && deniedNoteBuild != null && entity == deniedNoteBuild
                    || node.equals("atelier.structure.contents") && deniedContents != null && entity == deniedContents)
                            ? TriState.FALSE
                            : TriState.DEFAULT;
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> tick(server, "atelier-port-" + id));
    }

    private void tick(MinecraftServer server, String name) {
        try {
            advance(server, name);
        } catch (RuntimeException | AssertionError failure) {
            outlines.restoreRead();
            deniedNoteRead = null;
            deniedNoteBuild = null;
            try {
                restoreNoteReceiver();
                revokeObserver(server);
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void advance(MinecraftServer server, String name) {
        if (done) {
            return;
        }
        if (++ticks > (cinema == null ? 4800 : 9600)) {
            throw new AssertionError("Local peer test timed out"
                    + (cinema == null ? "" : " (Atelier cinema: " + cinema.stage() + ")"));
        }
        require("127.0.0.1".equals(server.getLocalIp()) && name.equals(server.getWorldData().getLevelName()),
                "Expected a dedicated loopback test world");
        var builder = server.getPlayerList().getPlayerByName(BUILDER);
        var observer = server.getPlayerList().getPlayerByName(OBSERVER);
        if (!outlines.tick(server, builder, observer) || cinema != null && syncStep < 7 && !syncChecks(server)
                || !both("ready")) {
            return;
        }

        require(builder != null && observer != null, "Peer disconnected");
        require(AtelierPermission.SELECTION_CONFIGURE.allowed(builder)
                && !AtelierPermission.SELECTION_CONFIGURE.allowed(observer), "Unexpected operator grants");
        boolean observed = switch (trip.stage) {
            case 1 -> both("placed");
            case 2 -> both("reverted");
            case 3 -> both("redone");
            default -> trip.stage > 3;
        };
        var players = server.getPlayerList();
        if (grantedAt == 0) {
            if (!trip.step(server.overworld(), builder, WEST, observed)) {
                return;
            }
            PermissionProbe.dedicated(server, builder, observer);
            var profile = observer.getGameProfile();
            require(!players.isOp(profile), "Observer fixture unexpectedly has operator rights");
            grantedObserver = profile;
            // The older op command can only grant the server-wide level. Give this guest level 2, not level 4.
            players.getOps().add(new ServerOpListEntry(profile, 2, false));
            players.sendPlayerPermissionLevel(observer);
            require(observer.hasPermissions(2) && !observer.hasPermissions(4),
                    "Expected temporary game-master rights without settings authority");
            grantedAt = ticks;
            return;
        }

        if (builderRewind == null) {
            // Axiom exchanges the new editing permissions with the connected client asynchronously.
            if (!NativeBatch.canBuild(observer) && ticks - grantedAt < 160) {
                return;
            }
            require(NativeBatch.canBuild(observer), "Observer cannot build: "
                    + observer.gameMode.getGameModeForPlayer() + ", active=" + AxiomServer.canUseAxiom(observer)
                    + ", permissions=" + AxiomServer.getPermissions(observer));
            ScratchQueueProbe.check(builder, observer);
            ScratchFaultProbe.administratorFreeze(observer, builder);
            LoggerFactory.getLogger("AtelierPortServer").info(
                    "Remote freeze, access revocation, owner denial and administrator recovery passed");
            LinkProbe.peers(builder, observer);
            builderRewind = new RewindProbe();
        }
        var level = server.overworld();
        if (!builderRewind.stepPeers(level, builder, observer) || !observerRewind.stepPeers(level, observer, builder)) {
            return;
        }
        if (cinema != null && !notesObserved(level, builder, observer)) {
            return;
        }
        revokeObserver(server);
        if (cinema != null && !cinema.tick(level, builder, observer)) {
            return;
        }
        // Keep both clients online until the last receipt and both permission checks arrive.
        try {
            Files.createFile(Path.of(BUILDER, "verified"));
            Files.createFile(Path.of(OBSERVER, "verified"));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        done = true;
        var logger = LoggerFactory.getLogger("AtelierPortServer");
        logger.info("Dedicated server round trip and permissions passed");
        if (cinema != null) {
            logger.info("Atelier cinema passed");
        }
    }

    private boolean notesObserved(ServerLevel level, ServerPlayer builder, ServerPlayer observer) {
        if (nextNote == 4) {
            return true;
        }
        if (nextNote != -1 && !CinemaSite.reached(OBSERVER, "note-seen-" + nextNote)) {
            return false;
        }
        var id = CinemaSite.NOTE;
        switch (++nextNote) {
            case 0 -> {
                // Deliver the baseline after the request channel has been registered again.
                restoreNoteReceiver = CinemaNoteFixture.watchReads(observer, id, player -> deniedNoteRead = player);
                CinemaNoteFixture.apply(level, builder.getUUID(), id, WEST, 0);
            }
            case 1 -> {
                require(NativeBatch.canBuild(observer) && AtelierPermission.ANNOTATION_SHARE.allowed(observer),
                        "Expected an authorized observer before restricting annotation writes");
                deniedNoteBuild = observer;
                require(AtelierPermission.READ.allowed(observer) && !NativeBatch.canBuild(observer),
                        "The annotation observer is not read-only");
                CinemaNoteFixture.apply(level, builder.getUUID(), id, WEST, 1);
                movedNoteRevision = CinemaNoteFixture.revision(level, id);
            }
            case 2 -> deniedNoteBuild = null;
            case 3 -> {
                restoreNoteReceiver();
                require(CinemaNoteFixture.revision(level, id) == movedNoteRevision,
                        "The annotation ledger changed during read-only observation or read recovery");
                CinemaNoteFixture.apply(level, builder.getUUID(), id, WEST, 2);
            }
            case 4 -> {
                LoggerFactory.getLogger("AtelierPortServer").info(
                        "Atelier peer read-only annotation access and same-tick annotation read recovery passed");
                return true;
            }
        }
        CinemaSite.signal(OBSERVER, "note-" + nextNote);
        return false;
    }

    private void restoreNoteReceiver() {
        if (restoreNoteReceiver != null) {
            restoreNoteReceiver.run();
            restoreNoteReceiver = null;
        }
    }

    private boolean syncChecks(MinecraftServer server) {
        var players = server.getPlayerList();
        var builder = players.getPlayerByName(BUILDER);
        var observer = players.getPlayerByName(OBSERVER);
        if (builder == null) {
            return false;
        }
        switch (syncStep) {
            case 0 -> {
                if (observer != null && CinemaSite.reached(OBSERVER, "restricted")
                        && CinemaSite.reached(BUILDER, "listed")) {
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Administrator confirmed live selections after lost receipt without another owner edit");
                    PermissionProbe.dedicated(server, builder, observer);
                    SelectionRestrictionChecks.check(builder, true);
                    CinemaSite.signal(OBSERVER, "leave");
                    syncStep++;
                }
            }
            case 1 -> {
                if (observer == null) {
                    SelectionRestrictionChecks.check(builder, true);
                    if (!CinemaSite.reached(BUILDER, "outline-offline-check")) {
                        CinemaSite.signal(BUILDER, "outline-offline-check");
                    } else if (CinemaSite.reached(BUILDER, "outline-offline-observed")) {
                        CinemaSite.signal(OBSERVER, "return");
                        syncStep++;
                    }
                }
            }
            case 2 -> {
                if (observer != null && CinemaSite.reached(OBSERVER, "rejoined")) {
                    require(observer.serverLevel() == server.overworld(), "Expected an unvisited Nether");
                    SelectionRestrictionChecks.check(builder, true);
                    CinemaSite.signal(BUILDER, "manage");
                    syncStep++;
                }
            }
            case 3 -> {
                if (observer != null && CinemaSite.reached(BUILDER, "managed")) {
                    SelectionRestrictionChecks.check(builder, false);
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Reversed selection under lost acknowledgement, logout and unvisited dimension management passed");
                    grantedObserver = observer.getGameProfile();
                    require(!players.isOp(grantedObserver), "Observer already has operator rights");
                    players.op(grantedObserver);
                    require(AtelierPermission.SCRATCH_CONFIGURE.allowed(builder)
                            && AtelierPermission.SCRATCH_CONFIGURE.allowed(observer), "Expected two settings editors");
                    CinemaSite.signal(BUILDER, "settings");
                    CinemaSite.signal(OBSERVER, "settings");
                    syncStep++;
                }
            }
            case 4 -> {
                if (observer != null && CinemaSite.reached(BUILDER, "settings-done")
                        && CinemaSite.reached(OBSERVER, "settings-done") && blueprintsObserved(builder, observer)) {
                    // Dropping operator status would revoke Axiom itself, masking the contents check.
                    deniedContents = observer;
                    require(!AtelierPermission.STRUCTURE_CONTENTS.allowed(observer)
                            && AtelierPermission.STRUCTURE_CONTENTS.allowed(builder),
                            "Expected a scoped contents denial");
                    CinemaNoteFixture.apply(server.overworld(), builder.getUUID(), CinemaSite.RESTRICTED_NOTE, WEST, 0);
                    CinemaSite.signal(OBSERVER, "blueprint-restricted");
                    syncStep++;
                }
            }
            case 5 -> {
                if (observer != null && CinemaSite.reached(OBSERVER, "blueprint-contents-denied")) {
                    revokeObserver(server);
                    PermissionProbe.dedicated(server, builder, observer);
                    CinemaSite.signal(OBSERVER, "blueprint-revoked");
                    syncStep++;
                }
            }
            case 6 -> {
                if (observer != null && CinemaSite.reached(OBSERVER, "blueprint-denied")) {
                    CinemaNoteFixture.apply(server.overworld(), builder.getUUID(), CinemaSite.RESTRICTED_NOTE, WEST, 2);
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Observer lost the shared annotation on revocation before deletion");
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Atelier shared blueprint cross-client view, stale revisions and permissions passed");
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Two administrator scratch popup conflict, settings restore and guest demotion passed");
                    LoggerFactory.getLogger("AtelierPortServer").info(
                            "Atelier peer outline login lifecycle passed: temporary withdrawn, saved retained, rejoined and removed");
                    CinemaSite.signal(BUILDER, "guest-restored");
                    CinemaSite.signal(OBSERVER, "guest-restored");
                    syncStep++;
                }
            }
        }
        return syncStep == 7;
    }

    private boolean blueprintsObserved(ServerPlayer builder, ServerPlayer observer) {
        String path = BlueprintProbe.CINEMA;
        if (blueprintRevision == 0) {
            blueprintRevision = BlueprintProbe.publish(builder, path, 0, false);
            CinemaSite.signal(OBSERVER, "blueprint-ready");
        } else if (!blueprintReplaced && CinemaSite.reached(OBSERVER, "blueprint-seen")) {
            blueprintRevision = BlueprintProbe.publish(builder, path, blueprintRevision, true);
            BlueprintProbe.rejected(() -> BlueprintProbe.publish(observer, path, blueprintRevision, false),
                    BlueprintProbe.AUTHOR_ONLY);
            blueprintReplaced = true;
            CinemaSite.signal(OBSERVER, "blueprint-replaced");
        }
        return blueprintReplaced && CinemaSite.reached(OBSERVER, "blueprint-verified");
    }

    private void revokeObserver(MinecraftServer server) {
        deniedContents = null;
        if (grantedObserver != null) {
            var players = server.getPlayerList();
            players.deop(grantedObserver);
            require(!players.isOp(grantedObserver), "Observer fixture did not regain its original role");
            grantedObserver = null;
        }
    }

    private static boolean both(String state) {
        return Files.isRegularFile(Path.of(BUILDER, state)) && Files.isRegularFile(Path.of(OBSERVER, state));
    }
}
