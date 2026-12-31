package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.utils.GaussianBlurTable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.objects.Object2DoubleLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleMaps;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;

import me.bluefunny.atelier.protocol.Values;

final class ContourKernels {
    private ContourKernels() {
    }

    private static boolean readable(Canvas c, BlockPos p, BlockState state) {
        return !state.is(Blocks.VOID_AIR) && c.known(p);
    }

    private static void requireReadable(Canvas c, BlockPos p, BlockState state) {
        if (!readable(c, p, state)) {
            throw new IllegalArgumentException("Cannot sample unknown or void air at " + p.toShortString());
        }
    }

    private static double[] gaussian(JsonObject cfg) {
        float sigma = (float) Canvas.number(cfg, "smoothStrength", 2, .1, 5);
        var table = new GaussianBlurTable(sigma, .01f).getTable();
        double total = 0;
        for (float weight : table) {
            total += weight;
        }
        var kernel = new double[table.length];
        for (int i = 0; i < kernel.length; i++) {
            kernel[i] = table[i] / total;
        }
        return kernel;
    }

    static void diffuse(Canvas c, JsonObject cfg, Set<BlockPos> cells, boolean weld) {
        var material = weld ? Canvas.block(cfg) : Canvas.AIR;
        boolean replace = weld && Values.flag(cfg, "replaceSolidBlocks", false);
        double threshold = Canvas.number(cfg, "smoothThreshold", .1, 0, 1);
        var source = c.source(cfg);
        var kernel = gaussian(cfg);
        int radius = kernel.length / 2;
        var weights = new Object2DoubleLinkedOpenHashMap<BlockPos>();
        for (var p : cells) {
            c.cost(1);
            var state = c.at(p);
            if (readable(c, p, state) && source.test(p) && state.getCollisionShape(c, p).isEmpty() != weld) {
                weights.put(p, 1);
            }
        }
        if (weights.isEmpty()) {
            return;
        }

        // The workspace clips the diffusion's support, not its mass or its source mask.
        for (var axis : new Direction[]{Direction.EAST, Direction.UP, Direction.SOUTH}) {
            var next = new Object2DoubleLinkedOpenHashMap<BlockPos>();
            for (var entry : Object2DoubleMaps.fastIterable(weights)) {
                c.cost(kernel.length);
                for (int i = 0; i < kernel.length; i++) {
                    var q = entry.getKey().relative(axis, i - radius);
                    if (c.area.contains(q)) {
                        next.addTo(q, entry.getDoubleValue() * kernel[i]);
                    }
                }
            }
            weights = next;
        }
        for (var entry : Object2DoubleMaps.fastIterable(weights)) {
            c.cost(1);
            var p = entry.getKey();
            if (entry.getDoubleValue() < threshold || !c.selected(p)) {
                continue;
            }
            var original = c.at(p);
            if (readable(c, p, original) && (weld ? replace || original.canBeReplaced() : !original.isAir())) {
                c.put(p, material);
            }
        }
    }

    static void smooth(Canvas c, JsonObject cfg) {
        double ratio = Canvas.number(cfg, "blockRatio", 1, -Double.MAX_VALUE, Double.MAX_VALUE);
        if (ratio <= 0) {
            return;
        }
        var cells = c.stroke(cfg).cells();
        String mode = Canvas.choice(cfg, "meltStableGrowMode", "stable", "melt", "grow");
        boolean melt = !mode.equals("grow");
        boolean grow = !mode.equals("melt");
        var source = c.source(cfg);
        var kernel = gaussian(cfg);
        var footprint = Values.flag(cfg, "fixEdges", true) ? null : cells;
        var field = new SmoothField(c, kernel, source, footprint, grow);
        var ordered = new ArrayList<Ranked>();
        int solids = 0;
        for (var p : cells) {
            c.cost(1);
            var state = c.at(p);
            if (!readable(c, p, state)) {
                continue;
            }
            if (c.selected(p)) {
                ordered.add(new Ranked(p, field.weight(p, 3)));
                if (!state.canBeReplaced()) {
                    solids++;
                }
            } else if (grow && !state.canBeReplaced() && source.test(p)) {
                field.donors.add(p);
            }
        }
        int target = ratio <= 1
                ? (int) Math.ceil(solids * ratio)
                : solids + (int) Math.floor((ordered.size() - solids) * (Math.min(ratio, 2) - 1));
        ordered.sort(Comparator.comparingDouble(Ranked::weight).reversed().thenComparing(Ranked::pos));
        var writes = new LinkedHashMap<BlockPos, BlockState>();
        for (int i = 0; i < ordered.size(); i++) {
            c.cost(1);
            var p = ordered.get(i).pos();
            boolean replaceable = c.at(p).canBeReplaced();
            if (i < target && grow && replaceable) {
                Landscape.stage(c, writes, p, field.material(p));
            } else if (i >= target && melt && !replaceable) {
                var near = field.nearby(p, true);
                Landscape.stage(c, writes, p, near == null ? Canvas.AIR : near);
            }
        }
        Landscape.commit(c, writes);
    }

    private record Ranked(BlockPos pos, double weight) {
    }

    private static final class SmoothField {
        private final Canvas c;
        private final double[] kernel;
        private final Predicate<BlockPos> source;
        private final Set<BlockPos> footprint;
        private final Object2DoubleOpenHashMap<BlockPos> alongX = new Object2DoubleOpenHashMap<>();
        private final Object2DoubleOpenHashMap<BlockPos> alongXY = new Object2DoubleOpenHashMap<>();
        private final Set<BlockPos> donors;
        private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        SmoothField(Canvas c, double[] kernel, Predicate<BlockPos> source, Set<BlockPos> footprint, boolean grow) {
            this.c = c;
            this.kernel = kernel;
            this.source = source;
            this.footprint = footprint;
            donors = grow ? new HashSet<>() : null;
            alongX.defaultReturnValue(-1);
            alongXY.defaultReturnValue(-1);
        }

        double weight(BlockPos p, int axes) {
            if (axes == 0) {
                if (footprint != null && !footprint.contains(p)) {
                    return 0;
                }
                var state = c.at(p);
                requireReadable(c, p, state);
                if (state.canBeReplaced() || !source.test(p)) {
                    return 0;
                }
                if (donors != null) {
                    donors.add(p);
                }
                return 1;
            }
            var cache = axes == 1 ? alongX : axes == 2 ? alongXY : null;
            if (cache != null) {
                double cached = cache.getDouble(p);
                if (cached >= 0) {
                    return cached;
                }
            }
            var axis = axes == 1 ? Direction.EAST : axes == 2 ? Direction.UP : Direction.SOUTH;
            c.cost(kernel.length);
            int radius = kernel.length / 2;
            double mass = kernel[radius];
            double weighted = mass * weight(p, axes - 1);
            // Sum symmetric taps together so mirror-equal scores remain equal before the positional tie-break.
            for (int i = 1; i <= radius; i++) {
                var before = p.relative(axis, -i);
                var after = p.relative(axis, i);
                double tap = kernel[radius + i];
                double pair = 0;
                if (c.area.contains(before)) {
                    pair += weight(before, axes - 1);
                    mass += tap;
                }
                if (c.area.contains(after)) {
                    pair += weight(after, axes - 1);
                    mass += tap;
                }
                weighted += tap * pair;
            }
            double result = weighted / mass;
            if (cache != null) {
                cache.put(p, result);
            }
            return result;
        }

        BlockState material(BlockPos p) {
            var near = nearby(p, false);
            if (near != null) {
                return near;
            }
            BlockPos nearest = null;
            int distance = Integer.MAX_VALUE;
            for (var q : donors) {
                c.cost(1);
                int d = Math.abs(p.getX() - q.getX()) + Math.abs(p.getY() - q.getY())
                        + Math.abs(p.getZ() - q.getZ());
                if (d < distance || d == distance && q.compareTo(nearest) < 0) {
                    nearest = q;
                    distance = d;
                }
            }
            if (nearest == null) {
                throw new IllegalArgumentException("Smoothing cannot grow without an eligible solid source");
            }
            Landscape.noEntity(c, nearest);
            return c.at(nearest);
        }

        BlockState nearby(BlockPos p, boolean vacancy) {
            // A local Manhattan search resolves common cases without scanning the full donor set.
            for (int d = 1; d <= kernel.length / 2; d++) {
                for (int y = -d; y <= d; y++) {
                    int xz = d - Math.abs(y);
                    for (int z = -xz; z <= xz; z++) {
                        int x = xz - Math.abs(z);
                        var state = donor(p, -x, y, z, vacancy);
                        if (state == null && x != 0) {
                            state = donor(p, x, y, z, vacancy);
                        }
                        if (state != null) {
                            Landscape.noEntity(c, probe);
                            return state;
                        }
                    }
                }
            }
            return null;
        }

        private BlockState donor(BlockPos p, int x, int y, int z, boolean vacancy) {
            c.cost(1);
            probe.set(p.getX() + x, p.getY() + y, p.getZ() + z);
            var state = c.at(probe);
            if (!readable(c, probe, state) || footprint != null && !footprint.contains(probe) || !source.test(probe)) {
                return null;
            }
            if (vacancy) {
                return state.canBeReplaced() && (state.isAir() || !state.getFluidState().isEmpty()) ? state : null;
            }
            return state.canBeReplaced() ? null : state;
        }
    }

    static void distort(Canvas c, JsonObject cfg, Canvas.Stroke stroke) {
        var raw = cfg.get("distance");
        double dx = 2;
        double dy = 2;
        double dz = 2;
        if (raw != null) {
            if (raw.isJsonArray()) {
                var values = raw.getAsJsonArray();
                if (values.size() != 3) {
                    throw new IllegalArgumentException("Use distance or [x,y,z]");
                }
                dx = Canvas.number(values.get(0), "distance", 0, 64);
                dy = Canvas.number(values.get(1), "distance", 0, 64);
                dz = Canvas.number(values.get(2), "distance", 0, 64);
            } else {
                dx = dy = dz = Canvas.number(raw, "distance", 0, 64);
            }
        }
        int iterations = Values.integer(cfg, "iterations", 2, 1, 16);
        boolean smooth = Values.flag(cfg, "smoothEdges", true);
        var noiseConfig = cfg;
        if (!cfg.has("scale")) {
            noiseConfig = new JsonObject();
            for (var entry : cfg.entrySet()) {
                noiseConfig.add(entry.getKey(), entry.getValue());
            }
            noiseConfig.addProperty("scale", 16);
        }
        var field = Paint.noise(noiseConfig);
        distort(c, stroke, c.source(cfg), (x, y, z) -> field.evaluate((float) x, (float) y, (float) z),
                dx, dy, dz, iterations, smooth);
    }

    @FunctionalInterface
    interface Noise {
        double evaluate(double x, double y, double z);
    }

    static void distort(Canvas c, Canvas.Stroke stroke, Predicate<BlockPos> source, Noise noise,
            double dx, double dy, double dz, int iterations, boolean smoothEdges) {
        int activeAxes = (dx == 0 ? 0 : 1) + (dy == 0 ? 0 : 1) + (dz == 0 ? 0 : 1);
        var sampler = new Trilinear(c, source);
        var writes = new LinkedHashMap<BlockPos, BlockState>();
        var edge = activeAxes != 0 && smoothEdges ? new Landscape.StrokeDistance(stroke) : null;
        double fullStrengthDistance = .6;
        for (var p : stroke.cells()) {
            c.cost(1);
            if (!c.selected(p)) {
                continue;
            }
            var before = c.at(p);
            if (!readable(c, p, before)) {
                continue;
            }
            double amplitude = edge == null
                    ? 1
                    : Canvas.unit((1 - edge.at(c, p, fullStrengthDistance)) / (1 - fullStrengthDistance));
            double x = p.getX();
            double y = p.getY();
            double z = p.getZ();
            if (activeAxes != 0 && amplitude > 0) {
                for (int i = 0; i < iterations; i++) {
                    c.cost(activeAxes);
                    double sx = dx == 0 ? 0 : (noise.evaluate(x, y, z) - .5) * 2 * dx;
                    double sy = dy == 0 ? 0 : (noise.evaluate(x + 921, y - 77, z) - .5) * 2 * dy;
                    double sz = dz == 0 ? 0 : (noise.evaluate(x - 128, y, z + 151) - .5) * 2 * dz;
                    x -= sx * amplitude;
                    y -= sy * amplitude;
                    z -= sz * amplitude;
                }
            }
            Landscape.stage(c, writes, p, sampler.sample(x, y, z, before));
        }
        Landscape.commit(c, writes);
    }

    private static final class Trilinear {
        private final Canvas c;
        private final Predicate<BlockPos> source;
        private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        private final BlockState[] states = new BlockState[8];
        private final double[] votes = new double[8];
        private final int[] origins = new int[8];

        Trilinear(Canvas c, Predicate<BlockPos> source) {
            this.c = c;
            this.source = source;
        }

        BlockState sample(double x, double y, double z, BlockState before) {
            int bx = (int) Math.floor(x);
            int by = (int) Math.floor(y);
            int bz = (int) Math.floor(z);
            double fx = x - bx;
            double fy = y - by;
            double fz = z - bz;
            if (fx == 0 && fy == 0 && fz == 0) {
                var state = read(bx, by, bz);
                if (state == null) {
                    return Canvas.AIR;
                }
                if (state != before) {
                    Landscape.noEntity(c, probe);
                }
                return state;
            }
            double replaceable = 0;
            double solid = 0;
            int count = 0;
            for (int i = 0; i <= (fx == 0 ? 0 : 1); i++) {
                double wx = i == 0 ? 1 - fx : fx;
                for (int j = 0; j <= (fy == 0 ? 0 : 1); j++) {
                    double wxy = wx * (j == 0 ? 1 - fy : fy);
                    for (int k = 0; k <= (fz == 0 ? 0 : 1); k++) {
                        double vote = wxy * (k == 0 ? 1 - fz : fz);
                        if (vote == 0) {
                            continue;
                        }
                        var tap = read(bx + i, by + j, bz + k);
                        var state = tap != null ? tap : Canvas.AIR;
                        int origin = tap == null ? -1 : i | j << 1 | k << 2;
                        if (state.canBeReplaced()) {
                            replaceable += vote;
                        } else {
                            solid += vote;
                        }
                        int slot = 0;
                        while (slot < count && states[slot] != state) {
                            slot++;
                        }
                        if (slot == count) {
                            states[count] = state;
                            origins[count] = origin;
                            votes[count++] = vote;
                        } else {
                            votes[slot] += vote;
                            if (origins[slot] < 0) {
                                origins[slot] = origin;
                            }
                        }
                    }
                }
            }
            boolean useReplaceable = replaceable >= solid;
            int winner = -1;
            double best = 0;
            for (int i = 0; i < count; i++) {
                if (states[i].canBeReplaced() == useReplaceable && votes[i] > best) {
                    best = votes[i];
                    winner = i;
                }
            }
            var state = states[winner];
            int origin = origins[winner];
            if (state != before && origin >= 0) {
                Landscape.noEntity(c, probe.set(bx + (origin & 1), by + (origin >> 1 & 1), bz + (origin >> 2)));
            }
            return state;
        }

        private BlockState read(int x, int y, int z) {
            c.cost(1);
            probe.set(x, y, z);
            c.inside(probe);
            var state = c.at(probe);
            requireReadable(c, probe, state);
            return source.test(probe) ? state : null;
        }
    }
}
