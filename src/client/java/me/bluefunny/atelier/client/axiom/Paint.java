package me.bluefunny.atelier.client.axiom;

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.FamilyMap;
import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.noise.NoiseInterface;
import com.moulberry.axiom.pather.async.AsyncToolPather;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.gradient_painter.GradientPainterTool;
import com.moulberry.axiom.tools.noise_painter.NoiseState;
import com.moulberry.axiom.tools.painter.PainterTool;
import com.moulberry.axiom.tools.shatter.ShatterTool;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.mixin.GradientPainterAccess;
import me.bluefunny.atelier.client.mixin.PainterAccess;
import me.bluefunny.atelier.client.mixin.ShatterAccess;
import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.protocol.Values;

final class Paint {
    private static final int NOISE_CALIBRATION_SIZE = 4096;

    private Paint() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        switch (tool) {
            case FREEHAND_DRAW -> {
                var block = Canvas.block(cfg);
                boolean erase = block.isAir();
                c.stroke(cfg).cells().forEach(p -> {
                    if (!erase || !c.at(p).isAir()) {
                        c.put(p, block);
                    }
                });
            }
            case SCRIPT_BRUSH -> ScriptPaint.run(c, cfg);
            case PAINTER -> painter(c, cfg);
            case NOISE_PAINTER -> {
                boolean full = Values.flag(cfg, "threeDimensional", true);
                var mode = Canvas.choice(cfg, "noiseMode", "quantity", "threshold", "white");
                Samples field;
                if (mode.equals("white")) {
                    validateWhite(cfg);
                    long seed = seed(cfg);
                    field = (x, y, z) -> white(x, y, z, seed);
                } else {
                    var nativeField = noise(cfg, !full);
                    field = nativeField::evaluate;
                }
                noisePaint(c, cfg, field);
            }
            case GRADIENT_PAINTER -> gradient(c, cfg);
            case SHATTER -> shatter(c, cfg);
            default -> throw new IllegalArgumentException("Not a paint tool: " + tool);
        }
    }

    private static Predicate<BlockPos> paintable(Canvas c, JsonObject cfg) {
        return Values.flag(cfg, "surface", true) ? p -> c.selected(p) && c.surface(p) : c::collision;
    }

    private static void painter(Canvas c, JsonObject cfg) {
        var mode = Canvas.choice(cfg, "mode", "solid", "random", "gradient", "clipboard");
        var target = paintable(c, cfg);
        var source = c.source(cfg);
        if (mode.equals("clipboard")) {
            var box = c.inside(Values.box(cfg.getAsJsonObject("source")));
            var d = box.max().subtract(box.min()).offset(1, 1, 1);
            each(c, c.stroke(cfg).cells(), target, p -> {
                var q = box.min().offset(Math.floorMod(p.getX(), d.getX()), Math.floorMod(p.getY(), d.getY()),
                        Math.floorMod(p.getZ(), d.getZ()));
                if (source.test(q)) {
                    var value = c.at(q);
                    if (!value.isAir()) {
                        paint(c, p, value, cfg);
                    }
                }
            });
            return;
        }

        var palette = Canvas.palette(cfg);
        if (mode.equals("random")) {
            var weights = weights(cfg, "probabilities", palette.size());
            var random = Canvas.random(cfg);
            each(c, c.stroke(cfg).cells(), target.and(source), p -> {
                double sample = random.nextDouble() * weights[weights.length - 1];
                paint(c, p, palette.get(band(weights, sample)), cfg);
            });
            return;
        }

        boolean gradient = mode.equals("gradient");
        if (gradient && palette.size() < 2) {
            throw new IllegalArgumentException("Painter gradient requires at least two materials");
        }
        var active = palette.getFirst();
        if (!gradient && active.isAir()) {
            each(c, c.stroke(cfg).cells(), target.and(source), p -> paint(c, p, active, cfg));
            return;
        }
        var settings = settings(cfg);
        settings.putInt("Mode", 0);
        settings.putBoolean("MaskSurface", false);
        settings.putBoolean("SoftEdge", Values.flag(cfg, "softEdge", false));
        settings.putBoolean("MergeStrokes", Values.flag(cfg, "mergeStrokes", true));
        settings.putFloat("MinimumRadius", (float) Canvas.number(cfg, "minimumRadius", 0, 0, 1));
        settings.putInt("GradientInterpolation", Values.integer(cfg, "gradientInterpolation", 0, 0, 2));
        var result = nativeStroke(c, cfg, active, target.and(source), () -> {
            var painter = new PainterTool();
            painter.loadSettings(settings);
            if (gradient) {
                painter.setGradientBlocks(palette.stream().map(state -> (CustomBlockState) (Object) state).toList());
            }
            var access = (PainterAccess) painter;
            return new NativePaint(access::atelier$pather, access::atelier$output);
        });
        result.forEachEntry((x, y, z, state) -> paint(c, new BlockPos(x, y, z), state, cfg));
    }

    private static void shatter(Canvas c, JsonObject cfg) {
        var settings = settings(cfg);
        settings.putInt("ShatterScale", Values.integer(cfg, "scale", 8, 1, 256));
        settings.putInt("ShatterWidth", Values.integer(cfg, "width", 1, 1, 100));
        settings.putBoolean("UseActiveBlock", true);
        settings.putInt("Axis", switch (Canvas.choice(cfg, "axis", "all", "x", "y", "z")) {
            case "x" -> 1;
            case "y" -> 2;
            case "z" -> 3;
            default -> 0;
        });
        var active = cfg.has("block") ? Canvas.block(cfg) : Canvas.AIR;
        var source = c.source(cfg);
        var result = nativeStroke(c, cfg, active, p -> source.test(p) && !c.at(p).isAir(), () -> {
            var shatter = new ShatterTool();
            shatter.loadSettings(settings);
            var access = (ShatterAccess) shatter;
            return new NativePaint(access::atelier$pather, access::atelier$output);
        });
        result.forEachEntry((x, y, z, state) -> c.put(new BlockPos(x, y, z), active.isAir() ? active : state));
    }

    private record NativePaint(Function<BrushShape, AsyncToolPather> pather, Supplier<ChunkedBlockRegion> output) {
    }

    private static ChunkedBlockRegion nativeStroke(Canvas c, JsonObject cfg, BlockState active,
            Predicate<BlockPos> accepts, Supplier<NativePaint> kernel) {
        int radius = Canvas.radius(cfg);
        int height = Values.integer(cfg, "brushHeight", radius, 0, 32);
        var shape = NativeBrush.create(Values.text(cfg, "brush", "sphere").toLowerCase(Locale.ROOT), radius, height);
        Iterator<BlockPos> path = CanvasStroke.path(c.path(cfg));
        var box = shape.boundingBox();
        var min = box.pos1();
        var max = box.pos2();
        if (min == null || max == null) {
            throw new IllegalArgumentException("The brush has no finite boundary");
        }
        var size = max.subtract(min).offset(1, 1, 1);
        int work = size.getX() * size.getY() * size.getZ();
        MaskElement mask = ctx -> {
            var p = new BlockPos(ctx.getX(), ctx.getY(), ctx.getZ());
            return c.area.contains(p) && accepts.test(p);
        };
        // Air uses the same placement kernel, without the player's cutout renderer.
        return EditorInput.run(c, active.isAir() ? Blocks.BARRIER.defaultBlockState() : active, mask, () -> {
            c.cost(work);
            var paint = kernel.get();
            var brush = paint.pather().apply(shape);
            brush.acceptInitial(path.next().asLong());
            brush.update();
            while (path.hasNext()) {
                c.cost(work);
                brush.accept(new long[]{path.next().asLong()});
                // Drain after each face-adjacent move: the native producer queue is bounded.
                brush.update();
            }
            return paint.output().get();
        });
    }

    private static CompoundTag settings(JsonObject cfg) {
        var settings = new CompoundTag();
        settings.putString("NoiseSeed", Integer.toString(seed(cfg)));
        return settings;
    }

    private static int seed(JsonObject cfg) {
        return Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static void each(Canvas c, Set<BlockPos> cells, Predicate<BlockPos> eligible, Consumer<BlockPos> next) {
        c.cost(cells.size());
        for (var p : cells) {
            if (eligible.test(p)) {
                next.accept(p);
            }
        }
    }

    static void paint(Canvas c, BlockPos p, BlockState value, JsonObject cfg) {
        if (Values.flag(cfg, "typeReplace", false)) {
            if (!c.selected(p)) {
                return;
            }
            var family = FamilyMap.getFamilyForBase(value.getBlock());
            var replacement = family == null ? null : FamilyMap.typeReplace(c.at(p), family, p, c);
            if (replacement != null) {
                c.put(p, replacement, false);
            } else {
                c.unmappedVariant();
            }
            return;
        }

        if (Values.flag(cfg, "copyProperties", false)) {
            var old = c.at(p);
            for (var key : old.getProperties()) {
                value = copy(key, old, value);
            }
        }
        c.put(p, value);
    }

    private static <T extends Comparable<T>> BlockState copy(Property<T> property, BlockState old, BlockState value) {
        return value.hasProperty(property) ? value.setValue(property, old.getValue(property)) : value;
    }

    private static double[] weights(JsonObject cfg, String key, int size) {
        var raw = cfg.getAsJsonArray(key);
        if (raw != null && raw.size() != size) {
            throw new IllegalArgumentException("Supply one " + key + " weight per palette entry");
        }
        double[] weights = new double[size];
        double sum = 0;
        for (int i = 0; i < size; i++) {
            sum += raw == null ? 1 : Canvas.number(raw.get(i), key, 0, 1e6);
            weights[i] = sum;
        }
        if (sum <= 0) {
            throw new IllegalArgumentException("There must be a positive palette weight");
        }
        return weights;
    }

    private static int band(double[] weights, double sample) {
        int i = 0;
        while (i < weights.length - 1 && sample >= weights[i]) {
            i++;
        }
        return i;
    }

    private static void gradient(Canvas c, JsonObject cfg) {
        var start = c.point(cfg, "start");
        var end = c.point(cfg, "end");
        if (start.equals(end)) {
            throw new IllegalArgumentException("Provide two different gradient endpoints");
        }
        var colors = Canvas.palette(cfg);
        var palette = colors.size() == 1 ? List.of(colors.getFirst(), Blocks.GRANITE.defaultBlockState()) : colors;
        String shape = Canvas.choice(cfg, "gradientShape", "linear", "radial", "cylinder");
        boolean skipOutside = Values.flag(cfg, "clampToEdge", false);
        int interpolation = Values.integer(cfg, "gradientInterpolation", 0, 0, 2);
        var eligible = paintable(c, cfg).and(c.source(cfg));
        if (interpolation != 0 && !shape.equals("cylinder") && !cfg.has("gradientWeights")) {
            var settings = settings(cfg);
            settings.putInt("GradientInterpolation", interpolation);
            settings.putInt("GradientShape", shape.equals("radial") ? 1 : 0);
            settings.putBoolean("ClampToEdge", skipOutside);
            settings.putBoolean("MaskSurface", false);
            var result = nativeStroke(c, cfg, palette.getFirst(), eligible, () -> {
                var gradient = new GradientPainterTool();
                gradient.loadSettings(settings);
                gradient.setBlocks(palette.stream().map(state -> (CustomBlockState) (Object) state).toList());
                var access = (GradientPainterAccess) gradient;
                var from = Vec3.atCenterOf(start);
                var to = Vec3.atCenterOf(end);
                access.atelier$start(from);
                access.atelier$end(to);
                access.atelier$direction(to.subtract(from).normalize());
                return new NativePaint(access::atelier$pather, access::atelier$output);
            });
            result.forEachEntry((x, y, z, state) -> paint(c, new BlockPos(x, y, z), state, cfg));
            return;
        }

        var cuts = weights(cfg, "gradientWeights", palette.size());
        double total = cuts[cuts.length - 1];
        for (int i = 0; i < cuts.length; i++) {
            cuts[i] /= total;
        }
        var random = interpolation == 0 ? null : Canvas.random(cfg);
        double dx = (double) end.getX() - start.getX();
        double dy = (double) end.getY() - start.getY();
        double dz = (double) end.getZ() - start.getZ();
        double lengthSquared = dx * dx + dy * dy + dz * dz;
        each(c, c.stroke(cfg).cells(), eligible, p -> {
            // Integer coordinate differences are also the differences between the two block centers.
            double x = (double) p.getX() - start.getX();
            double y = (double) p.getY() - start.getY();
            double z = (double) p.getZ() - start.getZ();
            double t;
            if (shape.equals("radial")) {
                t = Math.sqrt((x * x + y * y + z * z) / lengthSquared);
            } else {
                t = (x * dx + y * dy + z * dz) / lengthSquared;
                if (shape.equals("cylinder")) {
                    x -= t * dx;
                    y -= t * dy;
                    z -= t * dz;
                    t = Math.sqrt((x * x + y * y + z * z) / lengthSquared);
                }
            }
            if (!skipOutside || t >= 0 && t <= 1) {
                paint(c, p, palette.get(gradientIndex(cuts, Canvas.unit(t), interpolation, random)), cfg);
            }
        });
    }

    private static int gradientIndex(double[] cuts, double t, int interpolation, Random random) {
        int previous = -1;
        double center = 0;
        for (int i = 0; i < cuts.length; i++) {
            double lower = i == 0 ? 0 : cuts[i - 1];
            if (cuts[i] <= lower) {
                continue;
            }
            if (interpolation == 0) {
                if (t < cuts[i]) {
                    return i;
                }
            } else {
                double nextCenter = (lower + cuts[i]) / 2;
                if (t <= nextCenter) {
                    if (previous < 0) {
                        return i;
                    }
                    double p = (t - center) / (nextCenter - center);
                    if (interpolation == 2) {
                        p = p * p * (3 - 2 * p);
                    }
                    return random.nextDouble() < p ? i : previous;
                }
                center = nextCenter;
            }
            previous = i;
        }
        return previous;
    }

    @FunctionalInterface
    interface Samples {
        float at(float x, float y, float z);
    }

    static void noisePaint(Canvas c, JsonObject cfg, Samples field) {
        var cells = c.stroke(cfg).cells();
        var palette = Canvas.palette(cfg);
        boolean full = Values.flag(cfg, "threeDimensional", true);
        String mode = Canvas.choice(cfg, "noiseMode", "quantity", "threshold", "white");
        double[] cuts = noiseCuts(c, cfg, field, full, mode, palette.size());
        each(c, cells, paintable(c, cfg).and(c.source(cfg)), p -> {
            // The three-argument API keeps the second horizontal coordinate on the Z input.
            float sample = field.at(p.getX() + .5f, full ? p.getY() + .5f : 0, p.getZ() + .5f);
            for (int i = 0; i < cuts.length; i++) {
                if (sample <= cuts[i]) {
                    paint(c, p, palette.get(i), cfg);
                    break;
                }
            }
        });
    }

    private static double[] noiseCuts(Canvas c, JsonObject cfg, Samples field, boolean full, String mode, int size) {
        var requested = cfg.getAsJsonArray("thresholds");
        boolean estimate = mode.equals("quantity");
        if (cfg.has("coverage") && (requested != null || !estimate)) {
            throw new IllegalArgumentException("Use coverage only with quantity mode and no explicit thresholds");
        }
        if (requested != null) {
            if (cfg.has("probabilities") || requested.size() != size - 1 && requested.size() != size) {
                throw new IllegalArgumentException("Supply thresholds per palette entry or boundary, not weights");
            }
            double[] cuts = new double[size];
            for (int i = 0; i < requested.size(); i++) {
                cuts[i] = Canvas.number(requested.get(i), "thresholds", 0, 1);
                if (i > 0 && cuts[i] <= cuts[i - 1]) {
                    throw new IllegalArgumentException("Use ascending thresholds");
                }
            }
            if (requested.size() < size) {
                cuts[size - 1] = Double.POSITIVE_INFINITY;
            }
            return cuts;
        }

        double[] cuts;
        if (cfg.has("probabilities") && !estimate) {
            var raw = cfg.getAsJsonArray("probabilities");
            if (raw.size() != size) {
                throw new IllegalArgumentException("Supply one probabilities weight per palette entry");
            }
            cuts = new double[size];
            double sum = 0;
            for (int i = 0; i < size; i++) {
                sum += Canvas.number(raw.get(i), "probabilities", 0, 1);
                cuts[i] = sum;
            }
            if (sum <= 0 || sum > 1 + 1e-12) {
                throw new IllegalArgumentException("Threshold probabilities must total more than zero and at most one");
            }
        } else {
            cuts = weights(cfg, "probabilities", size);
            double total = cuts[size - 1];
            double defaultCoverage = cfg.has("probabilities") || size > 1 ? 1 : .5;
            double coverage = Canvas.number(cfg, "coverage", defaultCoverage, 0, 1);
            for (int i = 0; i < size; i++) {
                cuts[i] = cuts[i] / total * coverage;
            }
        }
        if (estimate && cuts[size - 1] == 0) {
            Arrays.fill(cuts, Double.NEGATIVE_INFINITY);
        } else if (estimate && cuts[0] < 1) {
            c.cost(NOISE_CALIBRATION_SIZE);
            float[] samples = new float[NOISE_CALIBRATION_SIZE];
            // A fixed world-space sample, independent of stroke extent, target masks and paint order.
            var random = new Random(0);
            for (int i = 0; i < samples.length; i++) {
                float x = random.nextInt(-8192, 8192) + .5f;
                float y = full ? random.nextInt(-8192, 8192) + .5f : 0;
                float z = random.nextInt(-8192, 8192) + .5f;
                samples[i] = field.at(x, y, z);
            }
            Arrays.sort(samples);
            for (int i = 0; i < cuts.length; i++) {
                double t = cuts[i];
                cuts[i] = t <= 0
                        ? Double.NEGATIVE_INFINITY
                        : t >= 1
                                ? Double.POSITIVE_INFINITY
                                : samples[(int) Math.ceil(t * samples.length) - 1];
            }
        } else if (estimate) {
            Arrays.fill(cuts, Double.POSITIVE_INFINITY);
        } else {
            for (int i = 0; i < cuts.length && cuts[i] == 0; i++) {
                cuts[i] = Double.NEGATIVE_INFINITY;
            }
        }
        return cuts;
    }

    private static void validateWhite(JsonObject cfg) {
        for (String key : List.of("noiseType", "scale", "octaves", "lacunarity", "gain", "jitter", "metaballRange",
                "weights")) {
            if (cfg.has(key)) {
                throw new IllegalArgumentException("White noise does not use " + key);
            }
        }
    }

    private static float white(float x, float y, float z, long seed) {
        long value = seed ^ (long) Math.floor(x) * 0x9e3779b97f4a7c15L
                ^ (long) Math.floor(y) * 0xc2b2ae3d27d4eb4fL ^ (long) Math.floor(z) * 0x165667b19e3779f9L;
        value = (value ^ value >>> 30) * 0xbf58476d1ce4e5b9L;
        value = (value ^ value >>> 27) * 0x94d049bb133111ebL;
        return ((value ^ value >>> 31) >>> 40) * 0x1p-24f;
    }

    static NoiseInterface noise(JsonObject cfg) {
        return noise(cfg, false);
    }

    private static NoiseInterface noise(JsonObject cfg, boolean projected) {
        var settings = settings(cfg);
        settings.putInt("NoiseType", Values.integer(cfg, "noiseType", 0, 0, 5));
        var scale = cfg.get("scale");
        if (scale != null && scale.isJsonArray() && scale.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Use scale or [x,y,z] scales");
        }

        settings.putBoolean("Anisotropic", scale != null && scale.isJsonArray());
        for (int i = 0, planarZ = 8; i < 3; i++) {
            int n = scale == null
                    ? 8
                    : (int) Canvas.number(scale.isJsonArray() ? scale.getAsJsonArray().get(i) : scale, "scale", 1, 512);
            if (i == 1) {
                planarZ = n;
            }
            settings.putInt("NoiseScale" + "XYZ".charAt(i), projected && i == 2 ? planarZ : n);
        }

        settings.putBoolean("ThreeDimensional", Values.flag(cfg, "threeDimensional", true));
        settings.putInt("Octaves", Values.integer(cfg, "octaves", 1, 1, 8));
        settings.putFloat("Lacunarity", (float) Canvas.number(cfg, "lacunarity", 2, .1, 5));
        settings.putFloat("Gain", (float) Canvas.number(cfg, "gain", .5, 0, 2));
        settings.putFloat("Jitter", (float) Canvas.number(cfg, "jitter", 1, 0, 1));
        settings.putFloat("MetaballRange", (float) Canvas.number(cfg, "metaballRange", 1, .01, 4));
        if (cfg.has("weights")) {
            var weights = cfg.getAsJsonArray("weights");
            if (weights.size() != 3) {
                throw new IllegalArgumentException("Use three Worley weights");
            }

            for (int i = 0; i < 3; i++) {
                settings.putFloat("W" + (i + 1), (float) Canvas.number(weights.get(i), "weights", -4, 4));
            }
        }
        var state = new NoiseState();
        state.loadSettings(settings);
        return state.createScaledNoiseInterface();
    }
}
