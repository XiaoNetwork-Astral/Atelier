package me.bluefunny.atelier.client.axiom;

import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.SceneData;

/** Independent input snapshot and local output layer for one editor operation. No world writes. */
final class Canvas implements BlockGetter {
    private static final Direction[] FACES = Direction.values();
    static final BlockState AIR = Blocks.AIR.defaultBlockState();
    static final int ENTITY_NONE = 0;
    static final int ENTITY_PRESENT = 1;
    static final int ENTITY_MISSING = 2;
    static final int ENTITY_UNKNOWN = 3;
    final BlockBox area;
    private final BlockState[] source;
    private boolean complete;
    private BitSet received;
    private final int width;
    private final int depth;
    private final int quartWidth;
    private final int quartHeight;
    private BlockState[] changes;
    private byte[] entities;
    private String[] biomes;
    private Predicate<BlockPos> filter = p -> true;
    private int remaining = CanvasPages.OPERATIONS;
    private BlockBox selection;
    private boolean selectionKnown = true;
    private boolean rectangular = true;
    private JsonObject report;
    private ScriptPaint.Meter scripts;

    ScriptPaint.Meter scriptMeter() {
        if (scripts == null) {
            scripts = new ScriptPaint.Meter();
        }
        return scripts;
    }

    void report(String key, int value) {
        if (report == null) {
            report = new JsonObject();
        }
        report.addProperty(key, value);
    }

    void unmappedVariant() {
        var count = report == null ? null : report.get("unmappedVariants");
        report("unmappedVariants", count == null ? 1 : count.getAsInt() + 1);
    }

    JsonObject report() {
        return report;
    }

    BlockBox selectionBounds() {
        if (!selectionKnown) {
            int count = 0;
            cost(source.length);
            BlockBox bounds = null;
            for (var p : BlockPos.betweenClosed(area.min(), area.max())) {
                if (selected(p)) {
                    bounds = bounds == null ? BlockBox.of(p.immutable()) : bounds.include(p.immutable());
                    count++;
                }
            }
            selection = bounds;
            rectangular = bounds != null && count == bounds.sizeX() * bounds.sizeY() * bounds.sizeZ();
            selectionKnown = true;
        }
        return selection;
    }

    boolean rectangularSelection() {
        selectionBounds();
        return rectangular;
    }

    Canvas(JsonObject scene) {
        this(Values.box(scene));
        append(area, scene);
    }

    Canvas(BlockBox area) {
        this.area = area;
        selection = area;
        int cells = CanvasPages.workspaceCells(area);
        width = area.sizeX();
        depth = area.sizeZ();
        quartWidth = (area.max().getX() >> 2) - (area.min().getX() >> 2) + 1;
        quartHeight = (area.max().getY() >> 2) - (area.min().getY() >> 2) + 1;
        source = new BlockState[cells];
    }

    int index(BlockPos p) {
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
        SceneData.snapshotWithAirVariants(scene).blocks().forEach((pos, state) -> source[index(pos)] = state);
        recordPage(page);
        if (scene.has("entityPresence")) {
            appendEntities(page, Values.text(scene, "entityPresence", ""));
        }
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

    private void appendEntities(BlockBox page, String encoded) {
        var flags = Base64.getDecoder().decode(encoded);
        int cells = page.sizeX() * page.sizeY() * page.sizeZ();
        if (flags.length > (cells + 3) / 4) {
            throw new IllegalStateException("Unexpected block entity flags in the Axiom scene");
        }
        if (entities == null) {
            entities = new byte[(source.length + 3) / 4];
            Arrays.fill(entities, (byte) 0xff);
        }

        // Unencoded trailing entries within this page are verified absent; other pages stay unknown.
        int offset = 0;
        for (var pos : BlockPos.betweenClosed(page.min(), page.max())) {
            int presence = offset / 4 < flags.length ? flags[offset / 4] >>> (offset % 4 * 2) & 3 : ENTITY_NONE;
            int index = index(pos);
            int shift = index % 4 * 2;
            entities[index / 4] = (byte) ((entities[index / 4] & ~(3 << shift)) | (presence << shift));
            offset++;
        }
    }

    int entity(BlockPos pos) {
        if (entities == null || !area.contains(pos)) {
            return ENTITY_UNKNOWN;
        }
        int index = index(pos);
        return entities[index / 4] >>> (index % 4 * 2) & 3;
    }

    boolean known(BlockPos pos) {
        return area.contains(pos) && (complete || received != null && received.get(index(pos)));
    }

    private void recordPage(BlockBox page) {
        if (page.equals(area)) {
            complete = true;
            received = null;
            return;
        }
        if (!complete) {
            if (received == null) {
                received = new BitSet(source.length);
            }
            for (int z = page.min().getZ(); z <= page.max().getZ(); z++) {
                for (int y = page.min().getY(); y <= page.max().getY(); y++) {
                    int start = index(new BlockPos(page.min().getX(), y, z));
                    received.set(start, start + page.sizeX());
                }
            }
        }
    }

    Map<BlockPos, BlockState> changed(BlockBox page) {
        if (changes == null) {
            return Map.of();
        }
        var result = new LinkedHashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(page.min(), page.max())) {
            var change = changes[index(pos)];
            if (change != null) {
                result.put(pos.immutable(), change);
            }
        }
        return result;
    }

    void requireCost(long operations) {
        if (operations < 0 || operations > remaining) {
            throw new IllegalArgumentException("The Axiom operation has " + remaining + " of "
                    + CanvasPages.OPERATIONS + " steps left; the next work needs " + operations
                    + ". Traversal and write attempts are charged separately. Splitting a stroke, selector "
                    + "or iterative operation can change its result.");
        }
    }

    void cost(int operations) {
        requireCost(operations);
        remaining -= operations;
    }

    void filter(Predicate<BlockPos> mask) {
        filter = mask;
        selectionKnown = false;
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
        var state = changes != null && area.contains(pos) ? changes[index(pos)] : null;
        return state == null ? at(pos) : state;
    }

    void put(BlockPos pos, BlockState state) {
        put(pos, state, true);
    }

    void put(BlockPos pos, BlockState state, boolean filterTarget) {
        cost(1);
        if (!area.contains(pos)) {
            throw new IllegalArgumentException("Include " + pos.toShortString() + " in from/to. No edit submitted.");
        }
        if (filterTarget && !filter.test(pos)) {
            return;
        }
        var before = at(pos);
        if (before.is(Blocks.VOID_AIR) || state.is(Blocks.VOID_AIR)) {
            return;
        }
        var change = state == before ? null : state;
        if (changes == null) {
            if (change == null) {
                return;
            }
            changes = new BlockState[source.length];
        }
        changes[index(pos)] = change;
    }

    boolean collision(BlockPos pos) {
        return !at(pos).getCollisionShape(this, pos).isEmpty();
    }

    boolean surface(BlockPos pos) {
        if (!collision(pos)) {
            return false;
        }
        // One observed open face is conclusive, but a clipped snapshot cannot prove enclosure.
        BlockPos missing = null;
        for (var direction : FACES) {
            cost(1);
            var neighbor = pos.relative(direction);
            if (!known(neighbor) || at(neighbor).is(Blocks.VOID_AIR)) {
                missing = neighbor;
            } else if (!collision(neighbor)) {
                return true;
            }
        }
        if (missing != null) {
            throw new IllegalArgumentException("Unknown surface neighbor at " + missing.toShortString()
                    + "; include the surrounding cells in from/to and keep the target selector");
        }
        return false;
    }

    void each(Consumer<BlockPos> sink) {
        each(area, sink);
    }

    void each(BlockBox box, Consumer<BlockPos> sink) {
        inside(box);
        cost(box.sizeX() * box.sizeY() * box.sizeZ());
        for (var pos : BlockPos.betweenClosed(box.min(), box.max())) {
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

    Predicate<BlockPos> source(JsonObject cfg) {
        if (!cfg.has("sourceMatch")) {
            return area::contains;
        }
        return CellCondition.compile(this, cfg.get("sourceMatch"));
    }

    static Predicate<BlockState> match(String spec) {
        if (!spec.startsWith("#")) {
            return BuildMaterials.blockMatch(AtelierClient.workLevel(), spec);
        }
        var id = ResourceLocation.tryParse(spec.substring(1));
        if (id == null || id.getPath().isEmpty()) {
            throw new IllegalArgumentException("Expected a block tag such as #minecraft:logs");
        }
        var tag = TagKey.create(Registries.BLOCK, id);
        return state -> state.is(tag);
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

    record Stroke(List<BlockPos> path, String brush, int radius, int height, Set<BlockPos> cells) {
    }

    Stroke stroke(JsonObject cfg) {
        int radius = radius(cfg);
        int height = Values.integer(cfg, "brushHeight", radius, 0, 32);
        var path = path(cfg);
        var brush = Values.text(cfg, "brush", "sphere");
        var cells = new CanvasStroke(area, path, brush, radius, height, CanvasPages.OPERATIONS);
        return new Stroke(path, brush, radius, height, cells);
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
        if (raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isNumber()) {
            double value = raw.getAsDouble();
            if (Double.isFinite(value) && value >= lo && value <= hi) {
                return value;
            }
        }

        throw new IllegalArgumentException(key + " must be " + lo + ".." + hi);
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
