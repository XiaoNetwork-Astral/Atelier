package me.bluefunny.atelier.client.axiom;

import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.FamilyMap;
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
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.mixin.GradientPainterAccess;
import me.bluefunny.atelier.client.mixin.PainterAccess;
import me.bluefunny.atelier.client.mixin.ShatterAccess;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.protocol.Values;

final class Paint {
    private Paint() {
    }

    static void apply(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        var cells = canvas.stroke(cfg);
        if (tool == AxiomTool.FREEHAND_DRAW) {
            var block = Canvas.block(cfg);
            cells.forEach(p -> canvas.put(p, block));
            return;
        }
        if (tool == AxiomTool.SCRIPT_BRUSH) {
            ScriptPaint.run(canvas, cfg, cells);
            return;
        }

        cells.removeIf(p -> canvas.at(p).isAir() || Values.flag(cfg, "surface", false) && !canvas.surface(p));
        var mode = Canvas.choice(cfg, "mode", "solid", "random", "gradient", "clipboard");
        if (mode.equals("clipboard")) {
            var box = canvas.inside(Values.box(cfg.getAsJsonObject("source")));
            var d = box.max().subtract(box.min()).offset(1, 1, 1);
            for (var p : cells) {
                var q = box.min().offset(Math.floorMod(p.getX(), d.getX()), Math.floorMod(p.getY(), d.getY()),
                        Math.floorMod(p.getZ(), d.getZ()));
                var value = canvas.at(q);
                if (!value.isAir()) {
                    paint(canvas, p, value, cfg);
                }
            }

            return;
        }
        if (tool == AxiomTool.SHATTER) {
            nativeStroke(canvas, tool, cfg, cells, List.of(cfg.has("block") ? Canvas.block(cfg) : Canvas.AIR));
            return;
        }

        var palette = Canvas.palette(cfg);
        if (tool == AxiomTool.NOISE_PAINTER) {
            noisePaint(canvas, cfg, cells, palette);
        } else if (mode.equals("random")) {
            var random = Canvas.random(cfg);
            var ratios = cfg.getAsJsonArray("probabilities");
            if (ratios != null && ratios.size() != palette.size()) {
                throw new IllegalArgumentException("Supply one weight per palette entry");
            }

            double[] weights = new double[palette.size()];
            double sum = 0;
            for (int i = 0; i < weights.length; i++) {
                sum += ratios == null ? 1 : Canvas.number(ratios.get(i), "probabilities", 0, 1e6);
                weights[i] = sum;
            }

            if (sum <= 0) {
                throw new IllegalArgumentException("There must be a positive palette weight");
            }
            for (var p : cells) {
                double target = random.nextDouble() * sum;
                int i = 0;
                while (i < weights.length - 1 && target >= weights[i]) {
                    i++;
                }

                paint(canvas, p, palette.get(i), cfg);
            }
        } else if (palette.size() == 1 && palette.getFirst().isAir()) {
            cells.forEach(p -> canvas.put(p, Canvas.AIR));
        } else {
            nativeStroke(canvas, tool, cfg, cells, palette);
        }
    }

    private static void nativeStroke(Canvas c, AxiomTool tool, JsonObject cfg, Set<BlockPos> cells,
            List<BlockState> palette) {
        var path = c.path(cfg);
        int radius = Canvas.radius(cfg);
        var shape = NativeBrush.create(Values.text(cfg, "brush", "sphere"), radius,
                Values.integer(cfg, "brushHeight", radius, 0, 32));
        var nativeBlocks = palette.stream().map(state -> (CustomBlockState) (Object) state).toList();
        MaskElement mask = ctx -> cells.contains(new BlockPos(ctx.getX(), ctx.getY(), ctx.getZ()));
        var settings = new CompoundTag();
        settings.putString("NoiseSeed",
                Integer.toString(Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE)));
        settings.putBoolean("MaskSurface", Values.flag(cfg, "surface", false));
        settings.putInt("GradientInterpolation", Values.integer(cfg, "gradientInterpolation", 0, 0, 2));
        var active = palette.getFirst();
        // An air shatter uses the same placement kernel with a local sentinel, never the editor cutout renderer.
        var result = EditorInput.run(c, active.isAir() ? Blocks.BARRIER.defaultBlockState() : active, mask, () -> {
            AsyncToolPather brush;
            ChunkedBlockRegion region;
            if (tool == AxiomTool.GRADIENT_PAINTER) {
                var start = c.point(cfg, "start");
                var end = c.point(cfg, "end");
                if (start.equals(end)) {
                    throw new IllegalArgumentException("Provide two different gradient endpoints");
                }

                var gradient = new GradientPainterTool();
                settings.putBoolean("ClampToEdge", Values.flag(cfg, "clampToEdge", true));
                settings.putInt("GradientShape",
                        switch (Canvas.choice(cfg, "gradientShape", "linear", "radial", "cylinder")) {
                            case "radial" -> 1;
                            case "cylinder" -> 2;
                            default -> 0;
                        });
                gradient.loadSettings(settings);
                gradient.setBlocks(nativeBlocks);
                var access = (GradientPainterAccess) gradient;
                access.atelier$start(Vec3.atCenterOf(start));
                access.atelier$end(Vec3.atCenterOf(end));
                access.atelier$direction(Vec3.atCenterOf(end)
                        .subtract(Vec3.atCenterOf(start)).normalize());
                brush = access.atelier$pather(shape);
                region = access.atelier$output();
            } else if (tool == AxiomTool.SHATTER) {
                var shatter = new ShatterTool();
                settings.putInt("ShatterScale", Values.integer(cfg, "scale", 6, 1, 256));
                settings.putInt("ShatterWidth", Values.integer(cfg, "width", 15, 1, 100));
                settings.putBoolean("UseActiveBlock", true);
                settings.putInt("Axis", switch (Canvas.choice(cfg, "axis", "all", "x", "y", "z")) {
                    case "x" -> 1;
                    case "y" -> 2;
                    case "z" -> 3;
                    default -> 0;
                });

                shatter.loadSettings(settings);
                var access = (ShatterAccess) shatter;
                brush = access.atelier$pather(shape);
                region = access.atelier$output();
            } else {
                var painter = new PainterTool();
                settings.putInt("Mode", 0);
                settings.putBoolean("SoftEdge", Values.flag(cfg, "softEdge", false));
                settings.putBoolean("MergeStrokes", Values.flag(cfg, "mergeStrokes", true));
                settings.putFloat("MinimumRadius", (float) Canvas.number(cfg, "minimumRadius", 0, 0, 1));
                painter.loadSettings(settings);
                if (nativeBlocks.size() > 1) {
                    painter.setGradientBlocks(nativeBlocks);
                }

                var access = (PainterAccess) painter;
                brush = access.atelier$pather(shape);
                region = access.atelier$output();
            }
            // Drain after each segment. These producers have a bounded output queue.
            brush.acceptInitial(path.getFirst().asLong());
            brush.update();
            // The native pather only accepts face-adjacent moves, including on diagonals.
            var current = path.getFirst();
            for (int i = 1; i < path.size(); i++) {
                var to = path.get(i);
                var origin = current;
                var delta = to.subtract(origin);
                int steps = Math.max(Math.abs(delta.getX()), Math.max(Math.abs(delta.getY()), Math.abs(delta.getZ())));
                double perStep = 1.0 / Math.max(1, steps);

                for (int j = 1; j <= steps; j++) {
                    int x = (int) Math.round(delta.getX() * (j * perStep));
                    int y = (int) Math.round(delta.getY() * (j * perStep));
                    int z = (int) Math.round(delta.getZ() * (j * perStep));
                    var target = origin.offset(x, y, z);
                    for (var axis : Direction.Axis.values()) {
                        int gap = target.get(axis) - current.get(axis);
                        if (gap == 0) {
                            continue;
                        }

                        c.cost(1);
                        current = current.relative(Direction.fromAxisAndDirection(axis,
                                Direction.AxisDirection.POSITIVE), gap);
                        brush.accept(new long[]{current.asLong()});
                        brush.update();
                    }
                }
            }

            return region;
        });
        result.forEachEntry((x, y, z, state) -> paint(c, new BlockPos(x, y, z),
                tool == AxiomTool.SHATTER && active.isAir() ? Canvas.AIR : state, cfg));
    }

    static void paint(Canvas c, BlockPos p, BlockState value, JsonObject cfg) {
        var old = c.at(p);
        if (Values.flag(cfg, "typeReplace", false)) {
            var family = FamilyMap.getFamilyForBase(value.getBlock());
            if (family != null) {
                var replacement = FamilyMap.typeReplace(old, family, p, c);
                if (replacement != null) {
                    value = replacement;
                }
            }
        }

        if (Values.flag(cfg, "copyProperties", false)) {
            for (var key : old.getProperties()) {
                value = copy(key, old, value);
            }
        }

        c.put(p, value);
    }

    private static <T extends Comparable<T>> BlockState copy(Property<T> property, BlockState old, BlockState value) {
        return value.hasProperty(property) ? value.setValue(property, old.getValue(property)) : value;
    }

    private static void noisePaint(Canvas c, JsonObject cfg, Set<BlockPos> cells, List<BlockState> palette) {
        var field = noise(cfg);
        boolean full = Values.flag(cfg, "threeDimensional", true);
        var thresholds = new double[palette.size() - 1];
        var requested = cfg.getAsJsonArray("thresholds");
        if (cfg.has("probabilities")) {
            var raw = cfg.getAsJsonArray("probabilities");
            if (requested != null || raw.size() != palette.size()) {
                throw new IllegalArgumentException("Use thresholds or one weight per palette entry");
            }

            double sum = 0;
            for (int i = 0; i < raw.size(); i++) {
                sum += Canvas.number(raw.get(i), "probabilities", 0, 1e6);
                if (i < thresholds.length) {
                    thresholds[i] = sum;
                }
            }

            if (sum <= 0) {
                throw new IllegalArgumentException("There must be a positive palette weight");
            }
            for (int i = 0; i < thresholds.length; i++) {
                thresholds[i] /= sum;
            }
        } else {
            if (requested != null && requested.size() != thresholds.length) {
                throw new IllegalArgumentException("Provide one ascending threshold per palette boundary");
            }

            for (int i = 0; i < thresholds.length; i++) {
                thresholds[i] = requested == null
                        ? (i + 1.0) / palette.size()
                        : Canvas.number(requested.get(i), "thresholds", 0, 1);
                if (i > 0 && thresholds[i] <= thresholds[i - 1]) {
                    throw new IllegalArgumentException("Use ascending thresholds");
                }
            }
        }

        for (var p : cells) {
            float value = full ? field.evaluate(p.getX(), p.getY(), p.getZ()) : field.evaluate(p.getX(), p.getZ());
            int i = 0;
            while (i < thresholds.length && value >= thresholds[i]) {
                i++;
            }

            paint(c, p, palette.get(i), cfg);
        }
    }

    static NoiseInterface noise(JsonObject cfg) {
        var settings = new CompoundTag();
        settings.putString("NoiseSeed",
                Integer.toString(Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE)));
        settings.putInt("NoiseType", Values.integer(cfg, "noiseType", 0, 0, 5));
        var scale = cfg.get("scale");
        if (scale != null && scale.isJsonArray() && scale.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Use scale or [x,y,z] scales");
        }

        settings.putBoolean("Anisotropic", scale != null && scale.isJsonArray());
        for (int i = 0; i < 3; i++) {
            int n = scale == null
                    ? 8
                    : (int) Canvas.number(scale.isJsonArray() ? scale.getAsJsonArray().get(i) : scale, "scale", 1, 512);
            settings.putInt("NoiseScale" + "XYZ".charAt(i), n);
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
