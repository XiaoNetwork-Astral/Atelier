package me.bluefunny.atelier.server;

import java.io.IOException;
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
    record Scene(List<ScratchDisplay.Plot> plots, JsonObject layout) {
        boolean inRange(Vec3 position) {
            // A large plot can extend beyond the old distance from the entry point.
            return plots.stream().anyMatch(plot -> plot.bounds().aabb().distanceToSqr(position) < 1200 * 1200);
        }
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
            return new Return(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(v[0])),
                    new Vec3(Double.parseDouble(v[1]), Double.parseDouble(v[2]), Double.parseDouble(v[3])),
                    Float.parseFloat(v[4]), Float.parseFloat(v[5]), GameType.byName(v[6]), Boolean.parseBoolean(v[7]));
        }
    }

    record Origin(WorkOrigin work, Return home, GameType previous, CompoundTag abilities) {
        static CompoundTag abilitiesOf(ServerPlayer player) {
            var data = new CompoundTag();
            player.getAbilities().addSaveData(data);
            return data.getCompound("abilities");
        }

        void restore(ServerPlayer player) {
            ((ScratchGameMode) player.gameMode).atelier$previous(previous);
            var data = new CompoundTag();
            data.put("abilities", abilities);
            player.getAbilities().loadSaveData(data);
        }

        void write(CompoundTag out) {
            out.putString("Dimension", home.level.location().toString());
            out.put("Pos", Vec3.CODEC.encodeStart(NbtOps.INSTANCE, home.pos).getOrThrow());
            out.put("Motion", Vec3.CODEC.encodeStart(NbtOps.INSTANCE, Vec3.ZERO).getOrThrow());
            var rotation = new ListTag();
            rotation.add(FloatTag.valueOf(home.yaw));
            rotation.add(FloatTag.valueOf(home.pitch));
            out.put("Rotation", rotation);
            out.putInt("playerGameType", home.mode.getId());
            out.remove("previousPlayerGameType");
            if (previous != null) {
                out.putInt("previousPlayerGameType", previous.getId());
            }

            out.put("abilities", abilities.copy());
        }
    }

    private static final class View {
        final Return home;
        final UUID lease;
        final ScratchLevel camera;
        boolean returning;
        ScratchDisplay display = new ScratchDisplay();
        int ticks;
        String sent = "";

        View(Return home, UUID lease, ScratchLevel camera) {
            this.home = home;
            this.lease = lease;
            this.camera = camera;
        }
    }

    private final Map<UUID, View> visitors = new HashMap<>();

    private static Path ticket(ServerPlayer p) {
        return p.level().getServer().getWorldPath(LevelResource.ROOT).resolve("data/atelier-visits")
                .resolve(p.getUUID() + ".txt");
    }

    boolean watching(ServerPlayer player) {
        return visitors.containsKey(player.getUUID());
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
                LoggerFactory.getLogger("Atelier").warn("Could not retire visit ticket", ex);
            }

            return;
        }
        Return home;
        try {
            home = Return.decode(Files.readString(file));
        } catch (IOException | RuntimeException ex) {
            home = fallback(p, p.level().getServer().getDefaultGameType());
        }

        visitors.put(p.getUUID(), new View(home, null, null));
        back(p);
    }

    void evacuate(ServerLevel world) {
        for (var player : List.copyOf(world.players())) {
            if (watching(player)) {
                back(player);
            } else {
                recover(player);
            }
        }
    }

    void enter(ServerPlayer p, ScratchLevel world, UUID lease, BlockPos offset, BlockBox box, ScratchCells<?> cells) {
        var size = new BlockPos(box.sizeX(), box.sizeY(), box.sizeZ());
        // Start near actual work instead of aiming at the empty centre of a large plot.
        if (box.sizeX() > 48 || box.sizeZ() > 48 || box.sizeY() > 48) {
            var focus = cells.isEmpty() ? BlockPos.ZERO : cells.iterator().next();
            offset = offset.offset(focus).offset(-8, -8, -4);
            size = new BlockPos(16, 16, 16);
        }

        if (world != null && p.level() == world && watching(p)) {
            var previous = visitors.get(p.getUUID());
            var view = new View(previous.home, lease, previous.camera);
            view.display = previous.display;
            visitors.put(p.getUUID(), view);
            if (!teleport(p, world, offset, size)) {
                visitors.put(p.getUUID(), previous);
                throw new IllegalStateException("Cannot teleport");
            }

            return;
        }
        if (world == null || ScratchSpace.isScratch(p.level().dimension()) || watching(p) || !p.isAlive()
                || p.isPassenger() || p.isSleeping()
                || !p.canChangeDimensions(p.level(), world)) {
            throw new IllegalStateException("Visit unavailable");
        }

        var home = Return.capture(p);
        var work = new WorkOrigin(p, this);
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

        world.origins.put(p.getUUID(),
                new Origin(work, home, p.gameMode.getPreviousGameModeForPlayer(),
                        Origin.abilitiesOf(p)));
        visitors.put(p.getUUID(), new View(home, lease, world));
        try {
            if (!p.isSpectator() && !p.setGameMode(GameType.SPECTATOR)) {
                throw new IllegalStateException("Spectator unavailable");
            }
            if (!teleport(p, world, offset, size)) {
                throw new IllegalStateException("Cannot teleport");
            }

            WorkOrigin.entered(p, world);
            p.resetFallDistance();
        } catch (RuntimeException ex) {
            back(p);
            if (p.level() != world) {
                world.origins.remove(p.getUUID());
            }

            throw ex;
        }
    }

    private static boolean teleport(ServerPlayer p, ServerLevel world, BlockPos at, BlockPos size) {
        double distance = Math.min(24, Math.max(6, Math.max(size.getX() * .75, size.getY() * .9)));
        double height = size.getY() * .75 + 2;
        float pitch = (float) Math.toDegrees(Math.atan2(height + p.getEyeHeight() - size.getY() * .5,
                distance + size.getZ() * .5));
        return p.teleportTo(world, at.getX() + size.getX() * .5, at.getY() + height,
                at.getZ() - distance, Set.of(), 0, pitch);
    }

    void back(ServerPlayer p) {
        var view = visitors.get(p.getUUID());
        if (view == null || view.returning) {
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
                || !p.teleportTo(level, home.pos.x, home.pos.y, home.pos.z, Set.of(), home.yaw, home.pitch)) {
            return;
        }
        var saved = v.camera == null ? null : v.camera.origins.remove(p.getUUID());
        WorkOrigin.departed(p);
        p.setGameMode(home.mode);
        if (saved != null && saved.work() == returning && saved.home() == home
                && p.gameMode.getGameModeForPlayer() == home.mode) {
            saved.restore(p);
        } else {
            // A restart ticket has no full ability snapshot.
            p.getAbilities().flying = home.flying && p.getAbilities().mayfly;
        }
        if (returning != null) {
            returning.arrived(p);
        }
        p.onUpdateAbilities();
        p.resetFallDistance();
        p.setDeltaMovement(Vec3.ZERO);
        visitors.remove(p.getUUID());
        if (v.camera != null && ServerPlayNetworking.canSend(p, AtelierPackets.DISPLAY_TYPE)) {
            // Intermediate teleports can cross the home dimension before the final return.
            ServerPlayNetworking.send(p, new AtelierPackets.Display("{\"scratchReturn\":" + (home == v.home) + "}"));
        }
    }

    void tick(ServerLevel world, BiFunction<ServerPlayer, UUID, Scene> snapshot) {
        if (visitors.isEmpty()) {
            return;
        }
        for (var id : Set.copyOf(visitors.keySet())) {
            var view = visitors.get(id);
            var p = world.getServer().getPlayerList().getPlayer(id);
            if (p == null) {
                visitors.remove(id);
                continue;
            }
            if (!ScratchSpace.temporary(p.serverLevel()) || !p.isSpectator()
                    || view.lease == null) {
                back(p);
                continue;
            }
            if (++view.ticks % 4 != 0) {
                continue;
            }

            var scene = snapshot.apply(p, view.lease);
            if (scene == null) {
                back(p);
                continue;
            }

            var layout = scene.layout();
            // Live simulations, validation samples and their block entity packets stay outside visitor range.
            if (p.getZ() > -512 || !scene.inRange(p.position())) {
                back(p);
                continue;
            }
            layout.add("scratchPlot", Values.point(BlockPos.ZERO));
            var origin = new JsonObject();
            origin.add("position", Values.point(BlockPos.containing(view.home.pos)));
            origin.addProperty("yaw", view.home.yaw);
            origin.addProperty("pitch", view.home.pitch);
            layout.add("visitOrigin", origin);
            String json = layout.toString();
            if (!view.sent.equals(json) || view.ticks == 12) {
                ServerPlayNetworking.send(p, new AtelierPackets.Display(json));
                view.sent = json;
            }

            view.display.send(p, scene.plots(), view.ticks);
        }
    }
}
