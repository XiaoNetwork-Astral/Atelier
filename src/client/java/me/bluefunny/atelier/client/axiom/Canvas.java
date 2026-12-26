package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

/** Independent input snapshot and local output layer for one editor operation. No world writes. */
final class Canvas implements BlockGetter {
    static final BlockState AIR = Blocks.AIR.defaultBlockState();
    final BlockBox area;
    private final JsonArray biomes;
    private final JsonObject biomeNames;

    String biome(BlockPos p) {
        if (biomes == null || biomeNames == null) {
            return null;
        }
        // BlockPos.betweenClosed iterates x first, then y, then z. Each quart appears once.
        var min = area.min();
        int width = (area.max().getX() >> 2) - (min.getX() >> 2) + 1;
        int height = (area.max().getY() >> 2) - (min.getY() >> 2) + 1;
        int x = (p.getX() >> 2) - (min.getX() >> 2);
        int y = (p.getY() >> 2) - (min.getY() >> 2);
        int z = (p.getZ() >> 2) - (min.getZ() >> 2);
        var id = biomes.get(x + width * (y + height * z));
        var key = biomeNames.get(id.getAsString());
        return key == null ? null : key.getAsString();
    }

    final Map<BlockPos, BlockState> source;
    final Map<BlockPos, BlockState> changes = new LinkedHashMap<>();
    private Predicate<BlockPos> filter = p -> true;
    private int remaining = 3_000_000;

    Canvas(JsonObject scene) {
        if (Values.integer(scene, "unknown", 0, 0, Integer.MAX_VALUE) != 0) {
            throw new IllegalStateException("The Axiom workspace needs fully loaded chunks");
        }
        area = Values.box(scene);
        biomes = scene.getAsJsonArray("biomes");
        biomeNames = scene.getAsJsonObject("biomeNames");
        source = SceneData.decode(scene);
    }

    void cost(int operations) {
        if (operations < 0 || operations > remaining) {
            throw new IllegalArgumentException("Reduce the Axiom stroke length, size or iterations.");
        }
        remaining -= operations;
    }

    void filter(Predicate<BlockPos> mask) {
        filter = mask;
    }

    boolean selected(BlockPos pos) {
        return area.contains(pos) && filter.test(pos);
    }

    @Override
    public BlockState getBlockState(BlockPos p) {
        return at(p);
    }

    @Override
    public FluidState getFluidState(BlockPos p) {
        return at(p).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos p) {
        return null;
    }

    @Override
    public int getMinBuildHeight() {
        return area.min().getY();
    }

    @Override
    public int getHeight() {
        return area.max().getY() - area.min().getY() + 1;
    }

    BlockState at(BlockPos pos) {
        return source.getOrDefault(pos, AIR);
    }

    BlockState result(BlockPos pos) {
        return changes.getOrDefault(pos, at(pos));
    }

    void put(BlockPos pos, BlockState state) {
        cost(1);
        if (!area.contains(pos)) {
            throw new IllegalArgumentException("Include " + pos.toShortString() + " in from/to. No edit submitted.");
        }
        if (!filter.test(pos)) {
            return;
        }
        if (state == at(pos)) {
            changes.remove(pos);
        } else {
            changes.put(pos.immutable(), Objects.requireNonNull(state));
        }
    }

    boolean surface(BlockPos pos) {
        if (at(pos).isAir()) {
            return false;
        }
        for (var d : Direction.values()) {
            if (at(pos.relative(d)).isAir()) {
                return true;
            }
        }

        return false;
    }

    void each(Consumer<BlockPos> sink) {
        each(area, sink);
    }

    void each(BlockBox box, Consumer<BlockPos> sink) {
        inside(box);
        for (var pos : BlockPos.betweenClosed(box.min(), box.max())) {
            cost(1);
            sink.accept(pos.immutable());
        }
    }

    BlockBox inside(BlockBox box) {
        inside(box.min());
        inside(box.max());
        return box;
    }

    BlockPos inside(BlockPos pos) {
        if (!area.contains(pos)) {
            throw new IllegalArgumentException("Include " + pos.toShortString() + " in from/to");
        }
        return pos;
    }

    BlockPos point(JsonObject cfg, String key) {
        return inside(Values.point(cfg, key));
    }

    List<BlockPos> points(JsonArray list, int min) {
        if (list == null || list.size() < min || list.size() > 64) {
            throw new IllegalArgumentException("Provide " + min + "..64 absolute points");
        }
        return list.asList().stream().map(raw -> inside(Values.point(raw, "point"))).toList();
    }

    List<BlockPos> path(JsonObject cfg) {
        return points(cfg.getAsJsonArray("points"), 1);
    }

    static BlockState state(String text) {
        return Values.state(Minecraft.getInstance().level, text);
    }

    static BlockState block(JsonObject cfg) {
        return state(Values.required(cfg, "block"));
    }

    static List<BlockState> palette(JsonObject cfg) {
        if (!cfg.has("palette")) {
            return List.of(block(cfg));
        }
        var colors = cfg.getAsJsonArray("palette");
        if (colors.isEmpty() || colors.size() > 64) {
            throw new IllegalArgumentException("Expected 1..64 palette entries");
        }

        return colors.asList().stream().map(c -> state(c.getAsString())).toList();
    }

    static int radius(JsonObject cfg) {
        return Values.integer(cfg, "radius", 1, 0, 32);
    }

    Set<BlockPos> stroke(JsonObject cfg) {
        path(cfg);
        var part = new JsonObject();
        part.addProperty("brush", Values.text(cfg, "brush", "sphere"));
        part.addProperty("radius", radius(cfg));
        part.addProperty("height", Values.integer(cfg, "brushHeight", radius(cfg), 0, 32));
        var path = cfg.getAsJsonArray("points");
        if (path.size() == 1) {
            part.add("center", path.get(0));
        } else {
            part.add("points", path);
        }

        var targets = new LinkedHashSet<BlockPos>();
        NativeBrush.emit(part, p -> {
            if (area.contains(p)) {
                targets.add(p);
            }
        });
        return targets;
    }

    static String choice(JsonObject cfg, String key, String fallback, String... others) {
        String value = Values.text(cfg, key, fallback);
        if (value.equals(fallback) || List.of(others).contains(value)) {
            return value;
        }

        throw new IllegalArgumentException("Expected " + key + "=" + fallback + " or " + String.join("/", others));
    }

    static Direction direction(JsonObject cfg) {
        var direction = Direction.byName(Values.text(cfg, "direction", "up"));
        if (direction == null) {
            throw new IllegalArgumentException("Unknown direction");
        }

        return direction;
    }

    static Direction.Axis axis(JsonObject cfg) {
        return Direction.Axis.valueOf(choice(cfg, "axis", "y", "x", "z").toUpperCase(Locale.ROOT));
    }

    static double number(JsonObject cfg, String key, double fallback, double lo, double hi) {
        if (!cfg.has(key)) {
            return fallback;
        }
        return number(cfg.get(key), key, lo, hi);
    }

    static double number(JsonElement raw, String key, double lo, double hi) {
        if (!raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isNumber() || !Double.isFinite(raw.getAsDouble())
                || raw.getAsDouble() < lo || raw.getAsDouble() > hi) {
            throw new IllegalArgumentException(key + " must be " + lo + ".." + hi);
        }

        return raw.getAsDouble();
    }

    static Random random(JsonObject cfg) {
        return new Random(Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE));
    }

    static double unit(double t) {
        return Math.clamp(t, 0d, 1d);
    }

    static BlockState mix(List<BlockState> palette, double value) {
        return palette.get((int) Math.round(unit(value) * (palette.size() - 1)));
    }
}
