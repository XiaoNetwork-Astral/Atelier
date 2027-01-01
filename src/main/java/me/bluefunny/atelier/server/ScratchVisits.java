package me.bluefunny.atelier.server;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.RelativeMovement;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.mixin.ScratchGameMode;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** The viewing copy is sent only to the visitor. It cannot tick or affect an adjacent test. */
final class ScratchVisits {
    private static final Set<RelativeMovement> KEEP_Y = Set.of(RelativeMovement.Y);
    private static final Set<RelativeMovement> KEEP_XY = Set.of(RelativeMovement.X, RelativeMovement.Y);
    private static final Set<RelativeMovement> KEEP_YZ = Set.of(RelativeMovement.Y, RelativeMovement.Z);

    record Scene(ScratchDisplay.Plot plot, JsonObject layout) {
        static final Scene PAUSED = new Scene(null, null);
    }

    private record Return(ResourceKey<Level> level, Vec3 pos, float yaw, float pitch, GameType mode, boolean flying) {
        static Return capture(ServerPlayer p) {
            return new Return(p.level().dimension(), p.position(), p.getYRot(), p.getXRot(),
                    p.gameMode.getGameModeForPlayer(),
                    p.getAbilities().flying);
        }

        String encode() {
            return level.location() + " " + pos.x + " " + pos.y + " " + pos.z + " " + yaw + " " + pitch + " "
                    + mode.getName() + " " + flying;
        }

        static Return decode(String row) {
            var v = row.split(" ");
            var pos = new Vec3(Double.parseDouble(v[1]), Double.parseDouble(v[2]), Double.parseDouble(v[3]));
            float yaw = Float.parseFloat(v[4]);
            float pitch = Float.parseFloat(v[5]);
            if (!Double.isFinite(pos.x) || !Double.isFinite(pos.y) || !Double.isFinite(pos.z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                throw new IllegalArgumentException("Invalid return position");
            }
            return new Return(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(v[0])),
                    pos, yaw, pitch, GameType.byName(v[6]), Boolean.parseBoolean(v[7]));
        }
    }

    record Origin(WorkOrigin work, Return home, GameType previous, CompoundTag abilities) {
        static CompoundTag abilitiesOf(ServerPlayer player) {
            var data = new CompoundTag();
            player.getAbilities().addSaveData(data);
            return data.getCompound("abilities");
        }

        boolean hovering() {
            return abilities.getBoolean("mayfly") && abilities.getBoolean("flying");
        }

        void restore(ServerPlayer player) {
            ((ScratchGameMode) player.gameMode).atelier$previous(previous);
            var data = new CompoundTag();
            data.put("abilities", abilities);
            player.getAbilities().loadSaveData(data);
        }

        void write(ServerPlayer player, CompoundTag out) {
            var dest = work.homeAvailable(player) ? home : fallback(player, home.mode);
            out.putString("Dimension", dest.level.location().toString());
            out.put("Pos", Vec3.CODEC.encodeStart(NbtOps.INSTANCE, dest.pos).getOrThrow());
            out.put("Motion", Vec3.CODEC.encodeStart(NbtOps.INSTANCE, Vec3.ZERO).getOrThrow());
            var rotation = new ListTag();
            rotation.add(FloatTag.valueOf(dest.yaw));
            rotation.add(FloatTag.valueOf(dest.pitch));
            out.put("Rotation", rotation);
            out.putInt("playerGameType", dest.mode.getId());
            if (previous == null) {
                out.remove("previousPlayerGameType");
            } else {
                out.putInt("previousPlayerGameType", previous.getId());
            }
            out.put("abilities", abilities.copy());
        }
    }

    private static final class View {
        final WeakReference<ServerPlayer> visitor;
        final Return home;
        final UUID lease;
        final ScratchLevel camera;
        final Origin origin;
        final ScratchDisplay display;
        final BlockBox bounds;
        boolean returning;
        int ticks;
        String sent;

        View(WeakReference<ServerPlayer> visitor, Return home, UUID lease, ScratchLevel camera, Origin origin,
                ScratchDisplay display, BlockBox bounds) {
            this.visitor = visitor;
            this.home = home;
            this.lease = lease;
            this.camera = camera;
            this.origin = origin;
            this.display = display;
            this.bounds = bounds;
        }
    }

    private final Map<UUID, View> visitors = new HashMap<>();

    private static Path ticket(ServerPlayer p) {
        return p.level().getServer().getWorldPath(LevelResource.ROOT).resolve("data/atelier-visits")
                .resolve(p.getUUID() + ".txt");
    }

    boolean watching(ServerPlayer player) {
        return view(player) != null;
    }

    private View view(ServerPlayer player) {
        var view = visitors.get(player.getUUID());
        return view != null && view.visitor.get() == player ? view : null;
    }

    private void discard(UUID id, View view) {
        if (visitors.remove(id, view) && view.origin != null) {
            WorkOrigin.departed(view.origin);
        }
    }

    void clear() {
        visitors.clear();
    }

    void disconnect(UUID id) {
        visitors.remove(id);
    }

    private static Return fallback(ServerPlayer p, GameType mode) {
        var world = p.level().getServer().overworld();
        var spawn = world.getSharedSpawnPos();
        var at = world.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                spawn);
        return new Return(world.dimension(), Vec3.atBottomCenterOf(at), world.getSharedSpawnAngle(), 0, mode, false);
    }

    void recover(ServerPlayer p) {
        var file = ticket(p);
        if (!ScratchSpace.isScratch(p.level().dimension())) {
            // Only retire the ticket after a login proves the player data was saved outside the test dimension.
            try {
                Files.deleteIfExists(file);
            } catch (IOException ex) {
                LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not retire visit ticket", ex);
            }

            return;
        }
        Return home;
        try {
            home = Return.decode(Files.readString(file));
        } catch (IOException | RuntimeException ex) {
            home = fallback(p, p.level().getServer().getDefaultGameType());
        }

        visitors.put(p.getUUID(), new View(new WeakReference<>(p), home, null, null, null, null, null));
        back(p);
    }

    boolean evacuate(ServerLevel world) {
        boolean returned = true;
        var players = world.getServer().getPlayerList();
        for (var view : List.copyOf(visitors.values())) {
            if (view.camera != world) {
                continue;
            }
            var player = view.visitor.get();
            if (player != null && players.getPlayer(player.getUUID()) == player && !player.hasDisconnected()) {
                back(player);
                returned &= !watching(player);
            }
        }
        for (var player : List.copyOf(world.players())) {
            if (player.hasDisconnected()) {
                continue;
            }
            var view = view(player);
            if (view == null) {
                recover(player);
            } else if (view.camera != world) {
                back(player);
            }
        }
        return returned && world.players().isEmpty();
    }

    void enter(ServerPlayer p, ScratchLevel world, UUID lease, BlockPos offset, BlockBox box, ScratchCells<?> cells) {
        var bounds = BlockBox.of(box.min().offset(offset), box.max().offset(offset));
        var previous = view(p);
        if (world != null && p.level() == world && previous != null && previous.camera == world
                && p.isSpectator() && !previous.returning) {
            boolean switching = !lease.equals(previous.lease) || !bounds.equals(previous.bounds);
            if (switching) {
                pause(p, previous);
            }
            if (!teleport(p, world, bounds, cells)) {
                throw new IllegalStateException("Cannot teleport");
            }
            if (switching) {
                visitors.put(p.getUUID(), new View(previous.visitor, previous.home, lease, world, previous.origin,
                        previous.display, bounds));
            }
            return;
        }
        if (world == null || ScratchSpace.isScratch(p.level().dimension()) || previous != null || !p.isAlive()
                || p.isPassenger() || p.isSleeping()
                || !p.canChangeDimensions(p.level(), world)) {
            throw new IllegalStateException("Visit unavailable");
        }

        var home = Return.capture(p);
        var work = new WorkOrigin(p, world, this);
        try {
            Files.createDirectories(ticket(p).getParent());
            var tmp = Files.createTempFile(ticket(p).getParent(), "visit-", ".tmp");
            try {
                Files.writeString(tmp, home.encode());
                Files.move(tmp, ticket(p), StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot record return position", e);
        }

        var stale = visitors.get(p.getUUID());
        if (stale != null) {
            discard(p.getUUID(), stale);
        }
        var origin = new Origin(work, home, p.gameMode.getPreviousGameModeForPlayer(), Origin.abilitiesOf(p));
        visitors.put(p.getUUID(), new View(new WeakReference<>(p), home, lease, world, origin,
                new ScratchDisplay(), bounds));
        WorkOrigin.entered(p, origin);
        try {
            if (!p.isSpectator() && !p.setGameMode(GameType.SPECTATOR)) {
                throw new IllegalStateException("Spectator unavailable");
            }
            if (!teleport(p, world, bounds, cells)) {
                throw new IllegalStateException("Cannot teleport");
            }

            p.resetFallDistance();
        } catch (RuntimeException ex) {
            back(p);
            throw ex;
        }
    }

    private static boolean teleport(ServerPlayer p, ServerLevel world, BlockBox bounds, ScratchCells<?> cells) {
        var min = bounds.min();
        var max = bounds.max();
        double x = min.getX() + bounds.sizeX() * .5;
        double z = min.getZ() + bounds.sizeZ() * .5;
        double y = min.getY() + 8;
        if (!cells.isEmpty()) {
            // Look down from above the first occupied column, not from inside a taller part of the build.
            var focus = cells.iterator().next();
            int localX = focus.getX();
            int localZ = focus.getZ();
            int[] top = {focus.getY()};
            cells.forEachSectionY(localX >> 4, localZ >> 4, sectionY -> {
                int bottom = sectionY << 4;
                for (int cellY = bottom + 15; cellY >= bottom && cellY > top[0]; --cellY) {
                    if (cells.get(localX, cellY, localZ) != null) {
                        top[0] = cellY;
                        break;
                    }
                }
            });
            x = min.getX() + localX + .5;
            y += top[0];
            z = min.getZ() + localZ + .5;
        }

        double halfWidth = p.getBbWidth() * .5;
        return p.teleportTo(world, ScratchSpace.clampToPlot(x, min.getX(), max.getX(), halfWidth), y,
                ScratchSpace.clampToPlot(z, min.getZ(), max.getZ(), halfWidth), Set.of(), p.getYRot(), 90);
    }

    void limitFlight(ServerPlayer player) {
        var view = view(player);
        if (view != null && view.camera == player.level()) {
            contain(player, view.bounds);
        }
    }

    private static void contain(ServerPlayer p, BlockBox bounds) {
        var min = bounds.min();
        var max = bounds.max();
        double halfWidth = p.getBbWidth() * .5;
        double currentX = p.getX();
        double currentZ = p.getZ();
        double x = ScratchSpace.clampToPlot(currentX, min.getX(), max.getX(), halfWidth);
        double z = ScratchSpace.clampToPlot(currentZ, min.getZ(), max.getZ(), halfWidth);
        boolean clampX = x != currentX;
        boolean clampZ = z != currentZ;
        if (clampX || clampZ) {
            // In this protocol, a relative position axis also keeps its client-side velocity.
            var relative = clampX && clampZ ? KEEP_Y : clampX ? KEEP_YZ : KEEP_XY;
            var movement = p.getDeltaMovement();
            p.setDeltaMovement(clampX ? 0 : movement.x, movement.y, clampZ ? 0 : movement.z);
            p.connection.teleport(x, p.getY(), z, p.getYRot(), p.getXRot(), relative);
        }
    }

    private static void pause(ServerPlayer p, View view) {
        if (view.sent == null) {
            return;
        }

        ServerPlayNetworking.send(p, new AtelierPackets.Display("{\"scratchHidden\":true}"));
        if (p.level() == view.camera) {
            view.display.clear(p);
        }
        view.sent = null;
        view.ticks = 0;
    }

    void back(ServerPlayer p) {
        var view = view(p);
        if (view == null || view.returning || p.hasDisconnected()) {
            return;
        }
        view.returning = true;
        try {
            back(p, view);
        } finally {
            view.returning = false;
        }
    }

    private void back(ServerPlayer p, View v) {
        pause(p, v);
        var home = v.home;
        var returning = WorkOrigin.leaving(p, v.camera);
        // A restart ticket has no live origin. A live visit, however, must return to the
        // identical server level, not a newly loaded world with the same dimension key.
        if (ScratchSpace.isScratch(home.level) || p.level().getServer().getLevel(home.level) == null
                || v.camera != null && returning == null) {
            home = fallback(p, home.mode);
        }
        var from = p.level();
        var level = from.getServer().getLevel(home.level);
        if (level == null
                || !p.teleportTo(level, home.pos.x, home.pos.y, home.pos.z, Set.of(), home.yaw, home.pitch)
                || p.level() != level) {
            return;
        }
        p.setGameMode(home.mode);
        if (returning != null && home == v.home && p.gameMode.getGameModeForPlayer() == home.mode) {
            v.origin.restore(p);
        } else {
            // A restart ticket has no full ability snapshot.
            p.getAbilities().flying = home.flying && p.getAbilities().mayfly;
        }
        discard(p.getUUID(), v);
        if (returning != null) {
            returning.arrived(p);
        }
        p.onUpdateAbilities();
        p.resetFallDistance();
        p.setDeltaMovement(Vec3.ZERO);
        if (v.camera != null && ServerPlayNetworking.canSend(p, AtelierPackets.DISPLAY_TYPE)) {
            // Intermediate teleports can cross the home dimension before the final return.
            ServerPlayNetworking.send(p, new AtelierPackets.Display("{\"scratchReturn\":" + (home == v.home) + "}"));
        }
    }

    void tick(ServerLevel world, BiFunction<ServerPlayer, UUID, Scene> snapshot) {
        if (visitors.isEmpty()) {
            return;
        }
        for (var id : List.copyOf(visitors.keySet())) {
            var view = visitors.get(id);
            if (view == null) {
                continue;
            }
            var p = world.getServer().getPlayerList().getPlayer(id);
            if (p == null || view.visitor.get() != p) {
                discard(id, view);
                continue;
            }
            if (p.hasDisconnected()) {
                continue;
            }
            if (p.level() != view.camera || !p.isSpectator() || view.lease == null) {
                back(p);
                continue;
            }
            var scene = snapshot.apply(p, view.lease);
            if (scene == null) {
                back(p);
                continue;
            }
            contain(p, view.bounds);
            if (scene == Scene.PAUSED) {
                pause(p, view);
                continue;
            }
            if (++view.ticks != 1 && view.ticks % 4 != 0) {
                continue;
            }

            var layout = scene.layout();
            layout.add("scratchPlot", Values.point(BlockPos.ZERO));
            var origin = new JsonObject();
            origin.add("position", Values.point(BlockPos.containing(view.home.pos)));
            origin.addProperty("yaw", view.home.yaw);
            origin.addProperty("pitch", view.home.pitch);
            layout.add("visitOrigin", origin);
            String json = layout.toString();
            if (!json.equals(view.sent) || view.ticks == 12) {
                ServerPlayNetworking.send(p, new AtelierPackets.Display(json));
                view.sent = json;
            }

            view.display.send(p, scene.plot(), view.ticks);
        }
    }
}
