package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashMap;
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

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

/** Independent input snapshot and local output layer for one editor operation. No world writes. */
final class Canvas implements BlockGetter {
    static final BlockState AIR = Blocks.AIR.defaultBlockState();
    final BlockBox area;
    private final BlockState[] source;
    private final BlockState[] changes;
    private final int width;
    private final int depth;
    private final int quartWidth;
    private final int quartHeight;
    private String[] biomes;
    private Predicate<BlockPos> filter = p -> true;
    private int remaining = CanvasPages.OPERATIONS;

    Canvas(JsonObject scene) {
        this(Values.box(scene));
        append(area, scene);
    }

    Canvas(BlockBox area) {
        this.area = area;
        width = area.max().getX() - area.min().getX() + 1;
        depth = area.max().getZ() - area.min().getZ() + 1;
        quartWidth = (area.max().getX() >> 2) - (area.min().getX() >> 2) + 1;
        quartHeight = (area.max().getY() >> 2) - (area.min().getY() >> 2) + 1;
        int size = Math.multiplyExact(Math.multiplyExact(width, depth), getHeight());
        if (size > remaining) {
            throw new IllegalArgumentException("Axiom workspace exceeds the single-operation processing budget");
        }
        source = new BlockState[size];
        changes = new BlockState[size];
    }

    private int index(BlockPos p) {
        var min = area.min();
        return p.getX() - min.getX() + width * (p.getZ() - min.getZ() + depth * (p.getY() - min.getY()));
    }

    private int quart(int x, int y, int z) {
        var min = area.min();
        return x - (min.getX() >> 2)
                + quartWidth * (y - (min.getY() >> 2) + quartHeight * (z - (min.getZ() >> 2)));
    }

    String biome(BlockPos p) {
        if (biomes == null || !area.contains(p)) {
            return null;
        }
        return biomes[quart(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2)];
    }

    void append(BlockBox page, JsonObject scene) {
        inside(page);
        if (!Values.box(scene).equals(page) || Values.integer(scene, "unknown", 0, 0, Integer.MAX_VALUE) != 0) {
            throw new IllegalStateException("The Axiom workspace needs complete, ordered scene pages");
        }
        SceneData.decode(scene).forEach((pos, state) -> source[index(pos)] = state);
        if (scene.has("biomes")) {
            if (biomes == null) {
                int quartDepth = (area.max().getZ() >> 2) - (area.min().getZ() >> 2) + 1;
                biomes = new String[quartWidth * quartHeight * quartDepth];
            }

            var data = scene.getAsJsonArray("biomes");
            var names = scene.getAsJsonObject("biomeNames");
            int offset = 0;
            for (int z = page.min().getZ() >> 2; z <= page.max().getZ() >> 2; z++) {
                for (int y = page.min().getY() >> 2; y <= page.max().getY() >> 2; y++) {
                    for (int x = page.min().getX() >> 2; x <= page.max().getX() >> 2; x++) {
                        var key = names.get(data.get(offset++).getAsString());
                        biomes[quart(x, y, z)] = key == null ? null : key.getAsString();
                    }
                }
            }
            if (offset != data.size()) {
                throw new IllegalStateException("Unexpected biome data in the Axiom scene");
            }
        }
    }

    BlockPos firstSelectedBlock() {
        BlockPos first = null;
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            if (source[index(pos)] != null && selected(pos) && (first == null || first.compareTo(pos) > 0)) {
                first = pos.immutable();
            }
        }
        if (first == null) {
            throw new IllegalArgumentException("Empty playback");
        }
        return first;
    }

    Map<BlockPos, BlockState> changed(BlockBox page) {
        var result = new LinkedHashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(page.min(), page.max())) {
            var change = changes[index(pos)];
            if (change != null) {
                result.put(pos.immutable(), change);
            }
        }
        return result;
    }

    void cost(int operations) {
        if (operations < 0 || operations > remaining) {
            throw new IllegalArgumentException("The Axiom operation exceeds 3000000 steps. Splitting it would "
                    + "reset the stroke, selector or iteration state. Reduce the stroke size or iterations.");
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
        var state = area.contains(pos) ? source[index(pos)] : null;
        return state == null ? AIR : state;
    }

    BlockState result(BlockPos pos) {
        var state = area.contains(pos) ? changes[index(pos)] : null;
        return state == null ? at(pos) : state;
    }

    void put(BlockPos pos, BlockState state) {
        cost(1);
        if (!area.contains(pos)) {
            throw new IllegalArgumentException("Include " + pos.toShortString() + " in from/to. No edit submitted.");
        }
        if (!filter.test(pos)) {
            return;
        }
        changes[index(pos)] = state == at(pos) ? null : Objects.requireNonNull(state);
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
        return Values.state(AtelierClient.workLevel(), text);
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
        int size = radius(cfg);
        int height = Values.integer(cfg, "brushHeight", size, 0, 32);
        return new CanvasStroke(area, path(cfg), Values.text(cfg, "brush", "sphere"), size, height,
                CanvasPages.OPERATIONS);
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
