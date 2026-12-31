package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

final class ColourRegion {
    private static final Direction[] SIDES = Direction.values();
    private static final int FIELD_SEARCH = 3;
    private static final int FIELD_SIDE = 2 * FIELD_SEARCH + 1;
    private static final int[] FIELD_OFFSETS = fieldOffsets();

    private ColourRegion() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.GENERATE_COLOUR_FIELD) {
            field(c, cfg);
        } else if (tool == AxiomTool.AUTOSHADE) {
            shade(c, cfg);
        } else {
            throw new IllegalArgumentException("Not a colour operation: " + tool);
        }
    }

    private static boolean custom(JsonObject cfg) {
        return cfg.has("palette") || cfg.has("block");
    }

    private static void field(Canvas c, JsonObject cfg) {
        var colours = materials(c, cfg);
        // An explicit legacy axis is an Atelier override, not the automatic axis rule.
        var axis = cfg.has("axis") ? Canvas.axis(cfg) : null;
        var cells = new BitSet();
        var min = new BlockPos.MutableBlockPos(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
        var max = new BlockPos.MutableBlockPos(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE);
        chargeArea(c);
        for (var p : BlockPos.betweenClosed(c.area.min(), c.area.max())) {
            if (!c.selected(p)) {
                continue;
            }
            if (c.at(p).is(Blocks.VOID_AIR)) {
                throw new IllegalArgumentException("Unknown colour field cell at " + p.toShortString());
            }
            cells.set(c.index(p));
            min.set(Math.min(min.getX(), p.getX()), Math.min(min.getY(), p.getY()), Math.min(min.getZ(), p.getZ()));
            max.set(Math.max(max.getX(), p.getX()), Math.max(max.getY(), p.getY()), Math.max(max.getZ(), p.getZ()));
        }
        if (cells.isEmpty()) {
            c.report("unplacedColours", colours.size());
            return;
        }

        var bounds = BlockBox.of(min.immutable(), max.immutable());
        if (axis == null) {
            axis = bounds.sizeX() > bounds.sizeZ() ? Direction.Axis.X : Direction.Axis.Z;
        }
        var range = new LabRange(colours);
        var assigned = new HashMap<BlockPos, BlockState>();
        var slots = new HashMap<BlockPos, Vacancy>();
        var probe = new BlockPos.MutableBlockPos();
        for (var colour : colours) {
            c.cost(1);
            range.project(bounds, axis, colour.lab, probe);
            var slot = slots.get(probe);
            if (slot == null) {
                var ideal = probe.immutable();
                slot = new Vacancy(ideal);
                slots.put(ideal, slot);
            }
            var free = slot.next(c, bounds, cells, assigned, probe);
            if (free != null) {
                assigned.put(free, colour.state);
            }
        }

        var plan = new ArrayList<Change>();
        c.cost(cells.cardinality());
        var start = c.area.min();
        int width = c.area.sizeX();
        int depth = c.area.sizeZ();
        for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
            int row = i / width;
            probe.set(start.getX() + i % width, start.getY() + row / depth, start.getZ() + row % depth);
            stage(c, plan, probe, c.at(probe), assigned.getOrDefault(probe, Canvas.AIR));
        }
        publish(c, plan);
        c.report("unplacedColours", colours.size() - assigned.size());
    }

    private static int[] fieldOffsets() {
        var offsets = new int[FIELD_SIDE * FIELD_SIDE * FIELD_SIDE];
        int index = 0;
        // Sort by squared distance, then by the canvas traversal order (Y, Z, then X).
        for (int y = -FIELD_SEARCH; y <= FIELD_SEARCH; y++) {
            for (int z = -FIELD_SEARCH; z <= FIELD_SEARCH; z++) {
                for (int x = -FIELD_SEARCH; x <= FIELD_SEARCH; x++) {
                    offsets[index] = (x * x + y * y + z * z) * offsets.length + index;
                    index++;
                }
            }
        }
        Arrays.sort(offsets);
        return offsets;
    }

    private static List<Material> materials(Canvas c, JsonObject cfg) {
        var result = new ArrayList<Material>();
        var labs = new HashMap<Integer, Lab>();
        if (custom(cfg)) {
            var seen = new HashSet<BlockState>();
            for (var state : explicitPalette(cfg)) {
                c.cost(1);
                int rgb = materialRgb(state);
                if (rgb < 0) {
                    throw new IllegalArgumentException(
                            "Colour field palette needs coloured, opaque, full blocks without"
                                    + " block entities or fluid: " + state);
                }
                if (seen.add(state)) {
                    result.add(new Material(state, labs.computeIfAbsent(rgb, Lab::of)));
                }
            }
        } else {
            registryMaterials(c, (state, rgb) -> result.add(new Material(state, labs.computeIfAbsent(rgb, Lab::of))));
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("No usable colour field materials");
        }
        return result;
    }

    private static List<BlockState> explicitPalette(JsonObject cfg) {
        if (cfg.has("palette")) {
            var entries = cfg.get("palette");
            if (!entries.isJsonArray()) {
                throw new IllegalArgumentException("Expected palette as a list of block states");
            }
            var array = entries.getAsJsonArray();
            if (array.isEmpty() || array.size() > 64) {
                throw new IllegalArgumentException("Expected 1..64 palette entries");
            }
            for (var entry : array) {
                if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("Expected palette entries to be block state strings");
                }
            }
        }
        return Canvas.palette(cfg);
    }

    private static void registryMaterials(Canvas c, MaterialSink sink) {
        for (var block : BuiltInRegistries.BLOCK) {
            var base = block.defaultBlockState();
            visitMaterial(c, sink, base);
            if (BuiltInRegistries.BLOCK.getKey(block).getNamespace().equals("minecraft")) {
                for (var state : block.getStateDefinition().getPossibleStates()) {
                    if (state != base) {
                        visitMaterial(c, sink, state);
                    }
                }
            }
        }
    }

    private static void visitMaterial(Canvas c, MaterialSink sink, BlockState state) {
        c.cost(1);
        int rgb = materialRgb(state);
        if (rgb >= 0) {
            sink.accept(state, rgb);
        }
    }

    private static int materialRgb(BlockState state) {
        var world = EmptyBlockGetter.INSTANCE;
        var origin = BlockPos.ZERO;
        return state.isAir() || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                || !state.isSolidRender(world, origin) || !state.isCollisionShapeFullBlock(world, origin)
                        ? -1
                        : rgb(state.getMapColor(world, origin));
    }

    private static int rgb(MapColor colour) {
        return colour == MapColor.NONE ? -1 : colour.col;
    }

    private static void shade(Canvas c, JsonObject cfg) {
        var settings = Shading.read(cfg);
        var palette = custom(cfg) ? new WeightedPalette(c, cfg) : null;
        if (palette == null && cfg.has("paletteWeights")) {
            throw new IllegalArgumentException("paletteWeights requires palette or block");
        }
        var source = c.source(cfg);
        var plan = new ArrayList<Change>();
        var automatic = palette == null ? new AutomaticPalette(c) : null;
        var probe = new BlockPos.MutableBlockPos();
        chargeArea(c);
        for (var p : BlockPos.betweenClosed(c.area.min(), c.area.max())) {
            if (!c.selected(p) || !source.test(p)) {
                continue;
            }
            var before = c.at(p);
            if (before.is(Blocks.VOID_AIR)) {
                throw new IllegalArgumentException("Unknown autoshade source at " + p.toShortString());
            }
            int rgb = rgb(before.getMapColor(c, p));
            c.cost(1);
            if (rgb < 0 || !c.collision(p)) {
                continue;
            }
            int exposed = 0;
            for (var side : SIDES) {
                probe.set(p.getX() + side.getStepX(), p.getY() + side.getStepY(), p.getZ() + side.getStepZ());
                if (!occluded(c, probe)) {
                    exposed |= 1 << side.ordinal();
                }
            }
            if (exposed == 0) {
                continue;
            }

            // Atelier uses the exposed faces for direct light and the full local 3x3x3 shell for ambient light.
            double direct = !settings.sunlight
                    ? 1d
                    : settings.strength == 0d ? 0d : settings.strength * exposedLight(p, exposed, settings);
            double global = palette == null ? settings.global : 0d;
            double ambient = settings.ambient ? ambientLight(c, p, probe, Integer.bitCount(exposed)) : 1d;
            double amount = (global + (1 - global) * direct) * ambient;
            if (settings.dither > 0.01) {
                c.cost(7);
                amount += settings.dither * noise(p, settings.seed);
            }
            amount = Canvas.unit(amount);
            var after = palette == null ? automatic.closest(before, rgb, amount) : palette.at(amount);
            stage(c, plan, p, before, after);
        }
        publish(c, plan);
    }

    private static boolean occluded(Canvas c, BlockPos p) {
        c.cost(1);
        if (!c.area.contains(p) || c.at(p).is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Autoshade needs a one-cell snapshot halo; unknown neighbour at "
                    + p.toShortString());
        }
        return c.collision(p);
    }

    private static double ambientLight(Canvas c, BlockPos origin, BlockPos.MutableBlockPos probe, int openFaces) {
        int open = openFaces;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) < 2) {
                        continue;
                    }
                    probe.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!occluded(c, probe)) {
                        open++;
                    }
                }
            }
        }
        return open / 26d;
    }

    private static double exposedLight(BlockPos p, int exposed, Shading settings) {
        double x, y, z, length;
        if (settings.position == null) {
            x = settings.direction.x;
            y = settings.direction.y;
            z = settings.direction.z;
            length = 1d;
        } else {
            x = (double) settings.position.getX() - p.getX();
            y = (double) settings.position.getY() - p.getY();
            z = (double) settings.position.getZ() - p.getZ();
            length = Math.sqrt(x * x + y * y + z * z);
            if (length == 0d) {
                return 1d;
            }
        }
        double best = 0;
        for (var side : SIDES) {
            if ((exposed & (1 << side.ordinal())) != 0) {
                best = Math.max(best, x * side.getStepX() + y * side.getStepY() + z * side.getStepZ());
            }
        }
        return best / length;
    }

    private static double noise(BlockPos p, int seed) {
        int x = p.getX(), y = p.getY(), z = p.getZ();
        // Subtract the neighbouring mean to suppress low spatial frequencies without order-dependent draws.
        return sample(x, y, z, seed) - (sample(x - 1, y, z, seed) + sample(x + 1, y, z, seed)
                + sample(x, y - 1, z, seed) + sample(x, y + 1, z, seed)
                + sample(x, y, z - 1, seed) + sample(x, y, z + 1, seed)) / 6;
    }

    private static double sample(int x, int y, int z, int seed) {
        long value = x * 0x9e3779b97f4a7c15L ^ y * 0xd1b54a32d192ed03L ^ z * 0xabc98388fb8fac03L ^ seed;
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return ((value ^ value >>> 31) >>> 11) * 0x1.0p-53;
    }

    private static void stage(Canvas c, List<Change> plan, BlockPos pos, BlockState before, BlockState after) {
        if (before == after) {
            return;
        }
        if (before.hasBlockEntity() || c.entity(pos) != Canvas.ENTITY_NONE) {
            throw new IllegalArgumentException("Colour operation cannot replace a block entity or unverified cell at "
                    + pos.toShortString());
        }
        plan.add(new Change(pos.immutable(), after));
    }

    private static void publish(Canvas c, List<Change> plan) {
        c.requireCost(plan.size());
        for (var edit : plan) {
            c.put(edit.pos, edit.state);
        }
    }

    private static void chargeArea(Canvas c) {
        c.cost(c.area.sizeX() * c.area.sizeY() * c.area.sizeZ());
    }

    private static double distance(double l, double a, double b, Lab lab) {
        double dl = l - lab.l, da = a - lab.a, db = b - lab.b;
        return dl * dl + da * da + db * db;
    }

    private record Change(BlockPos pos, BlockState state) {
    }

    private record Material(BlockState state, Lab lab) {
    }

    private interface MaterialSink {
        void accept(BlockState state, int rgb);
    }

    private static final class Vacancy {
        private final BlockPos ideal;
        private int cursor;

        Vacancy(BlockPos ideal) {
            this.ideal = ideal;
        }

        BlockPos next(Canvas c, BlockBox bounds, BitSet cells, Map<BlockPos, BlockState> assigned,
                BlockPos.MutableBlockPos probe) {
            // Once passed, a cell cannot become available to a later candidate at this same projection.
            while (cursor < FIELD_OFFSETS.length) {
                c.cost(1);
                int offset = FIELD_OFFSETS[cursor++] % FIELD_OFFSETS.length;
                int row = offset / FIELD_SIDE;
                probe.set(ideal.getX() + offset % FIELD_SIDE - FIELD_SEARCH,
                        ideal.getY() + row / FIELD_SIDE - FIELD_SEARCH,
                        ideal.getZ() + row % FIELD_SIDE - FIELD_SEARCH);
                if (bounds.contains(probe) && cells.get(c.index(probe)) && !assigned.containsKey(probe)) {
                    return probe.immutable();
                }
            }
            return null;
        }
    }

    private record Lab(double l, double a, double b) {
        private static Lab of(int rgb) {
            double r = linear(rgb >> 16 & 255), g = linear(rgb >> 8 & 255), b = linear(rgb & 255);
            double l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
            double m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
            double s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
            return new Lab(0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
                    1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
                    0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s);
        }

        private static double linear(int srgb) {
            double value = srgb / 255d;
            return value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4);
        }
    }

    private static final class LabRange {
        private double minL = Double.POSITIVE_INFINITY, minA = minL, minB = minL;
        private double maxL = Double.NEGATIVE_INFINITY, maxA = maxL, maxB = maxL;

        LabRange(List<Material> colours) {
            for (var colour : colours) {
                var lab = colour.lab;
                minL = Math.min(minL, lab.l);
                maxL = Math.max(maxL, lab.l);
                minA = Math.min(minA, lab.a);
                maxA = Math.max(maxA, lab.a);
                minB = Math.min(minB, lab.b);
                maxB = Math.max(maxB, lab.b);
            }
        }

        void project(BlockBox bounds, Direction.Axis lightAxis, Lab lab, BlockPos.MutableBlockPos out) {
            double l = fraction(lab.l, minL, maxL), a = fraction(lab.a, minA, maxA), b = fraction(lab.b, minB, maxB);
            double x = lightAxis == Direction.Axis.X ? l : lightAxis == Direction.Axis.Y ? a : b;
            double y = lightAxis == Direction.Axis.Y ? l : a;
            double z = lightAxis == Direction.Axis.Z ? l : b;
            var min = bounds.min();
            out.set(min.getX() + (int) Math.round(x * (bounds.sizeX() - 1)),
                    min.getY() + (int) Math.round(y * (bounds.sizeY() - 1)),
                    min.getZ() + (int) Math.round(z * (bounds.sizeZ() - 1)));
        }

        private static double fraction(double value, double low, double high) {
            // A flat component belongs at the centre; ignore matrix residuals on neutral colours.
            double span = high - low;
            return span < 1e-7 ? 0.5 : (value - low) / span;
        }
    }

    private record Light(double x, double y, double z) {
        private static Light normalized(double x, double y, double z) {
            double length = Math.hypot(Math.hypot(x, y), z);
            if (length == 0d) {
                throw new IllegalArgumentException("lightDirection must not be zero");
            }
            return new Light(x / length, y / length, z / length);
        }
    }

    private record Shading(boolean sunlight, boolean ambient, double strength, double global, double dither, int seed,
            Light direction, BlockPos position) {
        static Shading read(JsonObject cfg) {
            BlockPos point = cfg.has("lightPosition") ? Values.point(cfg, "lightPosition") : null;
            Light light = null;
            if (cfg.has("lightDirection")) {
                if (point != null) {
                    throw new IllegalArgumentException("Use either lightDirection or lightPosition");
                }
                var raw = cfg.get("lightDirection");
                if (!raw.isJsonArray() || raw.getAsJsonArray().size() != 3) {
                    throw new IllegalArgumentException("Expected lightDirection as [x,y,z]");
                }
                var vector = raw.getAsJsonArray();
                light = Light.normalized(Canvas.number(vector.get(0), "lightDirection", -1e6, 1e6),
                        Canvas.number(vector.get(1), "lightDirection", -1e6, 1e6),
                        Canvas.number(vector.get(2), "lightDirection", -1e6, 1e6));
            } else if (point == null) {
                var side = Canvas.direction(cfg);
                light = new Light(side.getStepX(), side.getStepY(), side.getStepZ());
            }
            return new Shading(Values.flag(cfg, "sunlight", true), Values.flag(cfg, "ambientOcclusion", true),
                    Canvas.number(cfg, "lightStrength", 1, 0, 1), Canvas.number(cfg, "globalLight", 0.5, 0, 1),
                    Canvas.number(cfg, "dither", 0.1, 0, 1),
                    Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE), light, point);
        }
    }

    private static final class WeightedPalette {
        private final BlockState[] states;
        private final double[] ends;
        private final BlockState last;

        WeightedPalette(Canvas c, JsonObject cfg) {
            var palette = explicitPalette(cfg);
            states = new BlockState[palette.size()];
            ends = new double[palette.size()];
            var weights = cfg.get("paletteWeights");
            if (weights != null && (!weights.isJsonArray() || weights.getAsJsonArray().size() != palette.size())) {
                throw new IllegalArgumentException("paletteWeights must have one weight per material");
            }
            double total = 0;
            int lastPositive = 0;
            for (int i = 0; i < states.length; i++) {
                c.cost(1);
                var state = palette.get(i);
                if (state.is(Blocks.VOID_AIR) || state.hasBlockEntity()) {
                    throw new IllegalArgumentException("Autoshade palette cannot contain void air or block entities");
                }
                double weight = weights == null
                        ? 1d
                        : Canvas.number(weights.getAsJsonArray().get(i), "paletteWeights", 0, 1);
                if (weight > 0d) {
                    lastPositive = i;
                }
                states[i] = state;
                total += weight;
                ends[i] = total;
            }
            if (total == 0d) {
                throw new IllegalArgumentException("paletteWeights must contain a positive weight");
            }
            last = states[lastPositive];
            for (int i = 0; i < ends.length; i++) {
                ends[i] /= total;
            }
        }

        BlockState at(double amount) {
            if (amount == 1d) {
                return last;
            }
            // Upper bound gives an exact breakpoint to the next nonempty segment, including weights of zero.
            int low = 0, high = ends.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (amount < ends[middle]) {
                    high = middle;
                } else {
                    low = middle + 1;
                }
            }
            return states[low];
        }
    }

    private static final class AutomaticPalette {
        private final Canvas canvas;
        private final Map<Integer, Lab> labs = new HashMap<>();
        private List<Material> candidates;

        AutomaticPalette(Canvas canvas) {
            this.canvas = canvas;
        }

        BlockState closest(BlockState source, int rgb, double amount) {
            if (amount == 1d) {
                return source;
            }
            if (candidates == null) {
                candidates = new ArrayList<>();
                // Only the first state for each map colour is needed for nearest-colour lookup.
                registryMaterials(canvas, (state, colour) -> {
                    if (!labs.containsKey(colour)) {
                        var lab = Lab.of(colour);
                        labs.put(colour, lab);
                        candidates.add(new Material(state, lab));
                    }
                });
            }
            var original = labs.computeIfAbsent(rgb, Lab::of);
            double l = original.l * amount;
            double best = distance(l, original.a, original.b, original);
            var selected = source;
            canvas.cost(candidates.size());
            for (var candidate : candidates) {
                double d = distance(l, original.a, original.b, candidate.lab);
                if (d < best) {
                    best = d;
                    selected = candidate.state;
                }
            }
            return selected;
        }
    }
}
