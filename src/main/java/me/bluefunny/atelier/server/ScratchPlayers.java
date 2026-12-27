package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;

import net.fabricmc.fabric.api.entity.FakePlayer;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.mixin.ScratchPlayerData;
import me.bluefunny.atelier.protocol.Values;

/** Transient feet paths in local coordinates. Collision, plates and piston transport are vanilla. */
final class ScratchPlayers {
    private static final class Probe extends FakePlayer {
        Probe(ServerLevel world) {
            super(world, new GameProfile(UUID.randomUUID(), "AtelierProbe"));
            // ServerPlayer builds these caches even without logging in. Never retain a simulated identity.
            var data = (ScratchPlayerData) world.getServer().getPlayerList();
            data.atelier$stats().remove(getUUID());
            var progress = data.atelier$advancements().remove(getUUID());
            if (progress != null) {
                progress.stopListening();
            }

            setSilent(true);
        }

        void contacts() {
            applyEffectsFromBlocks();
        }
    }

    static void interact(ServerLevel level, BlockPos pos, Direction face,
            ItemStack held) {
        var probe = new Probe(level);
        probe.setPos(Vec3.atBottomCenterOf(pos.relative(face)));
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false);
        var hand = InteractionHand.MAIN_HAND;
        probe.setItemInHand(hand, held);
        probe.gameMode.useItemOn(probe, level, held, hand, hit);
    }

    private static final class Route {
        final Vec3 target;
        int start;
        int end;
        Vec3 feet;
        Vec3 velocity = Vec3.ZERO;
        Probe probe;
        double low;
        double high;
        boolean blocked;

        Route(JsonObject item, BlockBox box, int ticks) {
            if (!Set.of("at", "to", "tick", "until").containsAll(item.keySet())) {
                throw new IllegalArgumentException("Use only at, to, tick and until in players");
            }
            start = Values.integer(item, "tick", 0, 0, ticks - 1);
            end = Values.integer(item, "until", ticks, start + 1, ticks);
            feet = point(item, "at", box);
            target = item.has("to") ? point(item, "to", box) : null;
            low = high = feet.y;
        }

        private static Vec3 point(JsonObject item, String key, BlockBox box) {
            var p = Values.point(item, key);
            if (!box.contains(p) || !box.contains(p.above())) {
                throw new IllegalArgumentException("Keep player feet and head in scratch bounds");
            }

            return Vec3.atBottomCenterOf(p);
        }

        void move(ServerLevel world, Vec3 origin) {
            if (probe == null) {
                probe = new Probe(world);
                probe.setPos(origin.add(feet));
                if (!world.noCollision(probe, probe.getBoundingBox())) {
                    throw new ScratchInput.Invalid("Player starts inside a solid block");
                }

                probe.setDeltaMovement(velocity);
            }
            var direction = target == null ? Vec3.ZERO : target.subtract(feet).multiply(1, 0, 1);
            var step = direction.scale(1 / Math.max(1, direction.length() / 0.2));
            var motion = probe.getDeltaMovement();
            boolean jump = target != null && target.y > feet.y + 0.1 && probe.onGround();
            var delta = step.add(motion.x, jump ? 0.42 : Math.max(-3.9, motion.y - 0.08), motion.z);
            probe.setDeltaMovement(delta);
            probe.move(MoverType.SELF, delta);
            blocked |= probe.horizontalCollision;
            probe.setDeltaMovement(0, probe.verticalCollision ? 0 : delta.y * 0.98, 0);
            probe.contacts();
        }

        void sample(Vec3 origin, BlockBox box) {
            feet = probe.position().subtract(origin);
            low = Math.min(low, feet.y);
            high = Math.max(high, feet.y);
            velocity = probe.getDeltaMovement();
            var bounds = probe.getBoundingBox().move(origin.scale(-1));
            if (bounds.minX < 0 || bounds.minY < 0 || bounds.minZ < 0 ||
                    bounds.maxX > box.sizeX() || bounds.maxY > box.sizeY() || bounds.maxZ > box.sizeZ()) {
                throw new ScratchInput.Invalid(
                        "Player crossed scratch boundary at " + BlockPos.containing(feet).toShortString());
            }
        }

        JsonObject result() {
            var item = new JsonObject();
            var pos = new JsonArray();
            for (var n : new double[]{feet.x, feet.y, feet.z}) {
                pos.add(Math.round(n * 1000) / 1000.0);
            }

            item.add("feet", pos);
            item.addProperty("minY", low);
            item.addProperty("maxY", high);
            item.addProperty("blocked", blocked);
            if (target != null) {
                item.addProperty("arrived", feet.distanceTo(target) < 0.01);
            }

            return item;
        }
    }

    private final List<Route> routes = new ArrayList<>();
    private final BlockBox box;

    ScratchPlayers(JsonObject args, BlockBox box, int ticks) {
        this.box = box;
        if (args.has("players")) {
            var list = args.getAsJsonArray("players");
            list.forEach(v -> routes.add(new Route(v.getAsJsonObject(), box, ticks)));
        }
    }

    void prepare(Consumer<BlockPos> hold) {
        for (var route : routes) {
            hold.accept(BlockPos.containing(route.feet));
        }
    }

    void step(ServerLevel world, BlockPos base, int frame) {
        var origin = Vec3.atLowerCornerOf(base);
        for (var r : routes) {
            if (r.start <= frame && frame < r.end) {
                r.move(world, origin);
                r.sample(origin, box);
            }
        }
    }

    void afterPistons(BlockPos base, int frame) {
        for (var r : routes) {
            if (r.probe != null) {
                r.sample(Vec3.atLowerCornerOf(base), box);
                if (frame + 1 >= r.end) {
                    r.probe = null;
                }
            }
        }
    }

    void detach(int frames) {
        for (var r : routes) {
            r.probe = null;
            r.start -= frames;
            r.end -= frames;
        }
    }

    void collect(AABB area, List<Entity> result) {
        for (var r : routes) {
            if (r.probe != null && r.probe.getBoundingBox().intersects(area)) {
                result.add(r.probe);
            }
        }
    }

    JsonArray visible() {
        var result = new JsonArray();
        for (var route : routes) {
            if (route.probe != null) {
                result.add(route.result().get("feet"));
            }
        }

        return result;
    }

    JsonArray results() {
        var result = new JsonArray();
        routes.forEach(r -> result.add(r.result()));
        return result;
    }
}
