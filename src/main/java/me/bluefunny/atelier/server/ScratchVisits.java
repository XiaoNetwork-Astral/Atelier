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
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** The viewing copy is sent only to the visitor. It cannot tick or affect an adjacent test. */
final class ScratchVisits {
    record Scene(Map<BlockPos, BlockState> states, JsonObject layout) {
    }

    private record Return(ResourceKey<Level> level, Vec3 pos, float yaw, float pitch, GameType mode, boolean flying) {
        static Return capture(ServerPlayer p) {
            return new Return(p.level().dimension(), p.position(), p.getYRot(), p.getXRot(), p.gameMode(),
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

    record Origin(Return home, GameType previous, Abilities.Packed abilities) {
        void write(ValueOutput out) {
            out.putString("Dimension", home.level.location().toString());
            out.store("Pos", Vec3.CODEC, home.pos);
            out.store("Motion", Vec3.CODEC, Vec3.ZERO);
            out.store("Rotation", Vec2.CODEC, new Vec2(home.yaw, home.pitch));
            out.store("playerGameType", GameType.LEGACY_ID_CODEC, home.mode);
            out.discard("previousPlayerGameType");
            out.storeNullable("previousPlayerGameType", GameType.LEGACY_ID_CODEC, previous);
            out.store("abilities", Abilities.Packed.CODEC, abilities);
        }
    }

    private static final class View {
        final Return home;
        final UUID lease;
        final BlockPos base;
        final Map<BlockPos, BlockState> shown = new HashMap<>();
        int ticks;
        String sent = "";

        View(Return home, UUID lease, BlockPos base) {
            this.home = home;
            this.lease = lease;
            this.base = base;
        }
    }

    private final Map<UUID, View> visitors = new HashMap<>();

    private static Path ticket(ServerPlayer p) {
        return p.level().getServer().getWorldPath(LevelResource.ROOT).resolve("data/atelier-visits")
                .resolve(p.getUUID() + ".txt");
    }

    boolean active(UUID player) {
        return visitors.containsKey(player);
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

        visitors.put(p.getUUID(), new View(home, null, BlockPos.ZERO));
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

    void enter(ServerPlayer p, ScratchLevel world, UUID lease, int slot, BlockPos offset, BlockPos size) {
        if (world != null && p.level() == world && watching(p)) {
            var previous = visitors.get(p.getUUID());
            var view = new View(previous.home, lease, previous.base);
            view.shown.putAll(previous.shown);
            visitors.put(p.getUUID(), view);
            if (!teleport(p, world, view.base.offset(offset), size)) {
                visitors.put(p.getUUID(), previous);
                throw new IllegalStateException("Cannot teleport");
            }

            return;
        }
        if (world == null || p.level() == world || watching(p) || !p.isAlive() || p.isPassenger() || p.isSleeping()
                || !p.canTeleport(p.level(), world)) {
            throw new IllegalStateException("Visit unavailable");
        }

        var base = new BlockPos(-4094 - slot * 2048, 64, -4094);
        var home = Return.capture(p);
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
                new Origin(home, p.gameMode.getPreviousGameModeForPlayer(), p.getAbilities().pack()));
        visitors.put(p.getUUID(), new View(home, lease, base));
        try {
            if (!p.isSpectator() && !p.setGameMode(GameType.SPECTATOR)) {
                throw new IllegalStateException("Spectator unavailable");
            }
            if (!teleport(p, world, base.offset(offset), size)) {
                throw new IllegalStateException("Cannot teleport");
            }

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
        double distance = Math.max(6, Math.max(size.getX() * .75, size.getY() * .9));
        double height = size.getY() * .75 + 2;
        float pitch = (float) Math.toDegrees(Math.atan2(height + p.getEyeHeight() - size.getY() * .5,
                distance + size.getZ() * .5));
        return p.teleportTo(world, at.getX() + size.getX() * .5, at.getY() + height,
                at.getZ() - distance, Set.of(), 0, pitch, true);
    }

    void back(ServerPlayer p) {
        var v = visitors.get(p.getUUID());
        if (v == null) {
            return;
        }

        var home = v.home;
        if (ScratchSpace.isScratch(home.level) || p.level().getServer().getLevel(home.level) == null) {
            home = fallback(p, home.mode);
        }
        var from = p.level();
        var level = from.getServer().getLevel(home.level);
        if (level == null
                || !p.teleportTo(level, home.pos.x, home.pos.y, home.pos.z, Set.of(), home.yaw, home.pitch, true)) {
            return;
        }
        if (from instanceof ScratchLevel scratch) {
            scratch.origins.remove(p.getUUID());
        }

        p.setGameMode(home.mode);
        p.getAbilities().flying = home.flying && p.getAbilities().mayfly;
        p.onUpdateAbilities();
        p.resetFallDistance();
        p.setDeltaMovement(Vec3.ZERO);
        visitors.remove(p.getUUID());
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
            if (!ScratchSpace.temporary(p.level()) || !p.isSpectator() || !p.blockPosition().closerThan(view.base, 1200)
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

            var states = scene.states();
            var layout = scene.layout();
            layout.add("scratchPlot", Values.point(view.base));
            String json = layout.toString();
            if (!view.sent.equals(json) || view.ticks == 12) {
                ServerPlayNetworking.send(p, new AtelierPackets.Display(json));
                view.sent = json;
            }

            for (var pos : Set.copyOf(view.shown.keySet())) {
                if (!states.containsKey(pos)) {
                    p.connection.send(
                            new ClientboundBlockUpdatePacket(view.base.offset(pos), Blocks.AIR.defaultBlockState()));
                    view.shown.remove(pos);
                }
            }

            for (var entry : states.entrySet()) {
                var state = entry.getValue();
                var pos = entry.getKey();
                if (state.isAir() && !view.shown.containsKey(pos)) {
                    continue;
                }

                var prior = view.shown.put(pos, state);
                if (state != prior || view.ticks == 12 || view.ticks % 80 == 0) {
                    p.connection.send(new ClientboundBlockUpdatePacket(view.base.offset(pos), state));
                }
            }
        }
    }
}
