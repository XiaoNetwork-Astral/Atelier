package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.Set;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;

final class PeerOutlineFixture {
    static final BlockBox BOX = BlockBox.of(new BlockPos(15, 147, 2), new BlockPos(20, 151, 6));
    static final BlockPos STATION = new BlockPos(17, 146, -11);
    private static final Vec3 VIEW = Vec3.atBottomCenterOf(STATION);
    private Stage stage = Stage.STATION;
    private boolean denied;
    private ServerPlayer deniedReader;
    private BlockState support;
    private Vec3 home;
    private float yaw;
    private float pitch;

    private enum Stage {
        STATION,
        REVOKE_READ,
        RESTORE_READ,
        LEAVE_DIMENSION,
        RETURN,
        DELETED,
        DONE
    }

    boolean deniesRead(Entity entity) {
        return entity != null && entity == deniedReader;
    }

    void restoreRead() {
        deniedReader = null;
    }

    boolean tick(MinecraftServer server, ServerPlayer builder, ServerPlayer observer) {
        if (stage == Stage.DONE) {
            return true;
        }
        if (builder == null || observer == null) {
            return false;
        }
        var level = server.overworld();
        if (!denied && reached(BUILDER, "deny-published") && SelectionAccess.current(builder).hiddenCell(BOX.min())) {
            signal(OBSERVER, "denied");
            denied = true;
        }
        switch (stage) {
            case STATION -> {
                if (builder.serverLevel() != level || observer.serverLevel() != level || !level.hasChunkAt(STATION)) {
                    return false;
                }
                require(!AtelierPermission.SELECTION_CONFIGURE.allowed(observer)
                        && AtelierPermission.USE.allowed(observer) && AtelierPermission.READ.allowed(observer),
                        "Expected a guest with ordinary Atelier access");
                home = observer.position();
                yaw = observer.getYRot();
                pitch = observer.getXRot();
                support = level.getBlockState(STATION.below());
                level.setBlock(STATION.below(), Blocks.GLASS.defaultBlockState(), 2);
                move(observer, level, VIEW, 0, -8);
                signal(OBSERVER, "station");
                stage = Stage.REVOKE_READ;
            }
            case REVOKE_READ -> {
                if (!reached(OBSERVER, "access-ready")) {
                    return false;
                }
                require(AtelierPermission.READ.allowed(observer), "Guest lacks ordinary read access");
                deniedReader = observer;
                require(!AtelierPermission.READ.allowed(observer), "Guest read access was not revoked");
                signal(OBSERVER, "read-revoked");
                stage = Stage.RESTORE_READ;
            }
            case RESTORE_READ -> {
                if (!reached(OBSERVER, "access-hidden")) {
                    return false;
                }
                restoreRead();
                require(AtelierPermission.READ.allowed(observer), "Guest read access was not restored");
                signal(OBSERVER, "read-restored");
                stage = Stage.LEAVE_DIMENSION;
            }
            case LEAVE_DIMENSION -> {
                if (!reached(OBSERVER, "dimension-ready")) {
                    return false;
                }
                // Leave the Nether unvisited for the offline management exercise that follows.
                move(observer, server.getLevel(Level.END), new Vec3(.5, 160, .5), 0, 0);
                stage = Stage.RETURN;
            }
            case RETURN -> {
                if (!reached(OBSERVER, "dimension-hidden")) {
                    return false;
                }
                move(observer, level, VIEW, 0, -8);
                stage = Stage.DELETED;
            }
            case DELETED -> {
                if (!reached(OBSERVER, "deleted")) {
                    return false;
                }
                require(denied && !SelectionAccess.current(builder).hiddenCell(BOX.min()),
                        "Deleting the selection did not withdraw the DENY mask");
                SelectionRestrictionChecks.checkPersistence(builder, STATION.above(4));
                move(observer, level, home, yaw, pitch);
                level.setBlock(STATION.below(), support, 2);
                signal(BUILDER, "finished");
                signal(OBSERVER, "finished");
                LoggerFactory.getLogger("AtelierPortServer").info(
                        "Atelier peer outlines passed: guest drawing, independent visibility, DENY privacy, persistence, revocation, dimension and deletion");
                stage = Stage.DONE;
            }
        }
        return stage == Stage.DONE;
    }

    private static void move(ServerPlayer player, ServerLevel level, Vec3 pos, float yaw, float pitch) {
        require(player.teleportTo(level, pos.x, pos.y, pos.z, Set.of(), yaw, pitch),
                "Could not move the peer outline observer");
    }

    private static boolean reached(String peer, String phase) {
        return CinemaSite.reached(peer, "outline-" + phase);
    }

    private static void signal(String peer, String phase) {
        CinemaSite.signal(peer, "outline-" + phase);
    }
}
