package me.bluefunny.atelier.client.axiom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.utils.GaussianBlurTable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** Local terrain kernels for brushes whose interactive paths depend on the live editor. */
final class Landscape {
    private Landscape() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        var cells = c.stroke(cfg);
        switch (tool) {
            case ROCK -> rock(c, cfg, cells);
            case WELD, MELT, SMOOTH, SCULPT_DRAW -> contour(c, tool, cfg, cells);
            case ELEVATION, SLOPE -> relief(c, tool, cfg, cells);
            case DISTORT -> distort(c, cfg, cells);
            case ROUGHEN -> roughen(c, cfg, cells);
            case BLEND -> blend(c, cfg, cells);
            case FLUID_BALL -> fluid(c, cfg, cells);
            default -> throw new IllegalArgumentException("Not a terrain brush");
        }
    }

    private static void rock(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var state = Canvas.block(cfg);
        var noiseConfig = cfg.deepCopy();
        noiseConfig.addProperty("scale", Values.integer(cfg, "noiseRadius", 3, 1, 128));
        var field = Paint.noise(noiseConfig);
        var amount = Canvas.number(cfg, "noisiness", .4, 0, 1);
        var influence = Canvas.number(cfg, "solidBlockInfluence", 0, 0, 1);
        boolean replace = Values.flag(cfg, "replaceSolidBlocks", false);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        var sigma = Canvas.number(cfg, "smoothingStddev", .3, 0, 4);
        var rock = new HashSet<BlockPos>();

        for (var p : cells) {
            if (!replace && !c.at(p).isAir()) {
                continue;
            }
            int faces = 0;
            double solids = 0;
            for (var dir : Direction.values()) {
                var q = p.relative(dir);
                if (cells.contains(q)) {
                    faces++;
                }

                if (!c.at(q).isAir()) {
                    solids++;
                }
            }
            double t = field.evaluate(p.getX(), p.getY(), p.getZ());
            if (amount * (1 - t) <= .1 + faces * .105 + solids * influence / 6) {
                rock.add(p);
            }
        }

        var blur = new GaussianBlurTable((float) sigma, .01f).getTable();
        for (var p : cells) {
            if (!replace && !c.at(p).isAir()) {
                continue;
            }
            if (blur.length == 1 ? !rock.contains(p) : weight(c, p, blur, rock::contains) < .45) {
                continue;
            }

            c.put(p, state);
            if (extend) {
                for (var q = p.below(); c.selected(q) && c.result(q).isAir(); q = q.below()) {
                    c.put(q, state);
                }
            }
        }
    }

    private static double weight(Canvas c, BlockPos p, float[] kernel, Predicate<BlockPos> solid) {
        int r = kernel.length / 2;
        c.cost(kernel.length * kernel.length * kernel.length);
        double amount = 0;
        double total = 0;
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    var q = p.offset(x, y, z);
                    if (!c.area.contains(q)) {
                        continue;
                    }

                    double w = kernel[r + x] * kernel[r + y] * kernel[r + z];
                    if (solid.test(q)) {
                        amount += w;
                    }
                    total += w;
                }
            }
        }

        return total == 0 ? 0 : amount / total;
    }

    private static void contour(Canvas c, AxiomTool tool, JsonObject cfg, Set<BlockPos> cells) {
        var kernel = new GaussianBlurTable((float) Canvas.number(cfg, "smoothStrength", .8, .1, 5), .01f).getTable();
        var threshold = Canvas.number(cfg, "smoothThreshold", tool == AxiomTool.WELD ? .28 : .5, 0, 1);
        var ratio = Canvas.number(cfg, "blockRatio", 1, 0, 2);
        var mode = Canvas.choice(cfg, "meltStableGrowMode", "stable", "melt", "grow");
        boolean replace = Values.flag(cfg, "replaceSolidBlocks", false);
        boolean fix = Values.flag(cfg, "fixEdges", true);
        boolean invert = Values.flag(cfg, "invert", false);
        boolean maskY = Values.flag(cfg, "maskY", false);
        boolean denoise = Values.flag(cfg, "denoise", false);
        var strength = Canvas.number(cfg, "strength", 1, 0, 32);
        if (tool == AxiomTool.SMOOTH) {
            var ordered = new ArrayList<BlockPos>();
            var weights = new HashMap<BlockPos, Double>();

            for (var p : cells) {
                if (c.selected(p)) {
                    var density = weight(c, p, kernel, q -> !c.at(q).isAir() && (fix || cells.contains(q)));
                    weights.put(p, density);
                    ordered.add(p);
                }
            }

            int solids = (int) ordered.stream().filter(p -> !c.at(p).isAir()).count();
            int target = (int) Math
                    .round(ratio <= 1 ? solids * ratio : solids + (ordered.size() - solids) * (ratio - 1));
            ordered.sort(Comparator.comparingDouble((BlockPos p) -> weights.get(p)).reversed());
            for (int i = 0; i < ordered.size(); i++) {
                var p = ordered.get(i);
                if (i >= target && !mode.equals("grow")) {
                    c.put(p, Canvas.AIR);
                }

                if (i < target && c.at(p).isAir() && !mode.equals("melt")) {
                    var near = closest(c, p, kernel.length / 2);
                    if (near != null) {
                        c.put(p, near);
                    }
                }
            }

            return;
        }
        for (var p : cells) {
            boolean empty = c.at(p).isAir();
            if (tool == AxiomTool.SCULPT_DRAW) {
                if (invert == empty || strength == 0) {
                    continue;
                }

                int depth = (int) Math.ceil(strength);
                int touches = 0;
                BlockState next = null;
                for (var dir : Direction.values()) {
                    if (maskY && dir.getAxis() != Direction.Axis.Y) {
                        continue;
                    }

                    for (int i = 1; i <= depth; i++) {
                        c.cost(1);
                        var q = p.relative(dir, i);
                        if (!c.area.contains(q)) {
                            break;
                        }
                        if (c.at(q).isAir() != empty) {
                            touches++;
                            next = c.at(q);
                            break;
                        }
                    }
                }

                if (next != null && (!denoise || touches >= 2)) {
                    c.put(p, next);
                }
            } else if (tool == AxiomTool.WELD) {
                if ((empty || replace) && weight(c, p, kernel, q -> !c.at(q).isAir()) >= threshold) {
                    var near = closest(c, p, kernel.length / 2);
                    if (near != null) {
                        c.put(p, near);
                    }
                }
            } else if (!empty && weight(c, p, kernel, q -> !c.at(q).isAir()) < threshold) {
                c.put(p, Canvas.AIR);
            }
        }
    }

    private static BlockState closest(Canvas c, BlockPos p, int radius) {
        for (var q : BlockPos.withinBoxByManhattanDistance(p, radius, radius, radius)) {
            c.cost(1);
            if (!p.equals(q) && !c.at(q).isAir()) {
                return c.at(q);
            }
        }

        return null;
    }

    static void distort(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var field = Paint.noise(cfg);
        var raw = cfg.get("distance");
        double[] distances = new double[3];
        if (raw != null && raw.isJsonArray() && raw.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Use distance or [x,y,z]");
        }

        for (int i = 0; i < 3; i++) {
            distances[i] = raw == null
                    ? 3
                    : Canvas.number(raw.isJsonArray() ? raw.getAsJsonArray().get(i) : raw, "distance", 0, 64);
        }

        int iterations = Values.integer(cfg, "iterations", 1, 1, 16);
        boolean smooth = Values.flag(cfg, "smoothEdges", false);
        for (var p : cells) {
            double amplitude = 1;
            if (smooth) {
                for (var dir : Direction.values()) {
                    if (!cells.contains(p.relative(dir))) {
                        amplitude *= .5;
                        break;
                    }
                }
            }

            var q = p;
            for (int i = 0; i < iterations; i++) {
                c.cost(3);
                var x = q.getX();
                var y = q.getY();
                var z = q.getZ();
                q = q.offset((int) Math.round((field.evaluate(x, y, z) - .5) * 2 * amplitude * distances[0]),
                        (int) Math.round((field.evaluate(x + 921, y - 77, z) - .5) * 2 * amplitude * distances[1]),
                        (int) Math.round((field.evaluate(x - 128, y, z + 151) - .5) * 2 * amplitude * distances[2]));
            }

            if (c.area.contains(q)) {
                c.put(p, c.at(q));
            }
        }
    }

    private static void roughen(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var rng = Canvas.random(cfg);
        boolean add = Values.flag(cfg, "addBlocks", true);
        boolean remove = Values.flag(cfg, "removeBlocks", true);
        int min = Values.integer(cfg, "minFaces", 1, 1, 6);
        var ratio = Canvas.number(cfg, "ratio", .35, 0, 1);
        for (var p : cells) {
            boolean empty = c.at(p).isAir();
            if ((empty ? !add : !remove) || rng.nextDouble() >= ratio) {
                continue;
            }

            var candidates = new ArrayList<BlockState>();
            for (var d : Direction.values()) {
                var q = p.relative(d);
                if (c.area.contains(q) && c.at(q).isAir() != empty) {
                    candidates.add(c.at(q));
                }
            }

            if (candidates.size() >= min) {
                c.put(p, candidates.get(rng.nextInt(candidates.size())));
            }
        }
    }

    private static void blend(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var rng = Canvas.random(cfg);
        var mode = Canvas.choice(cfg, "mode", "spread", "warp");
        boolean surface = Values.flag(cfg, "surface", false);
        var distance = Values.integer(cfg, "distance", 3, 1, 64);
        var power = Canvas.number(cfg, "spreadPower", 1, .01, 16);
        var falloff = Canvas.number(cfg, "falloff", 0, 0, 1);
        var field = Paint.noise(cfg);

        for (var p : cells) {
            if (c.at(p).isAir() || surface && !c.surface(p)) {
                continue;
            }
            double t = mode.equals("warp") ? field.evaluate(p.getX(), p.getY(), p.getZ()) : rng.nextDouble();
            int span = (int) Math.ceil(distance * Math.pow(Canvas.unit(t), power));
            if (span == 0 || rng.nextDouble() < falloff * span / distance) {
                continue;
            }

            for (int i = 0; i < 8; i++) {
                var q = p.offset(rng.nextInt(-span, span + 1), rng.nextInt(-span, span + 1),
                        rng.nextInt(-span, span + 1));
                if (!c.at(q).isAir() && (!surface || c.surface(q))) {
                    c.put(p, c.at(q));
                    break;
                }
            }
        }
    }

    private static void relief(Canvas c, AxiomTool tool, JsonObject cfg, Set<BlockPos> cells) {
        var samples = c.path(cfg);
        var start = samples.getFirst();
        var end = samples.getLast();
        var radius = Canvas.radius(cfg);
        var height = Values.integer(cfg, "height", 1, -256, 256);
        var rate = Canvas.number(cfg, "rate", 1, 0, 32);
        var smoothing = Canvas.number(cfg, "smoothing", 0, 0, 1);
        var control = Canvas.choice(cfg, "raiseLowerMode", "both", "raise", "lower");
        var mode = Canvas.choice(cfg, "mode", "relative", "absolute", "level");
        var apply = Canvas.choice(cfg, "applyMode", "fill", "move");
        var falloff = Canvas.choice(cfg, "falloffType", "linear", "smooth", "none");
        var shape = Canvas.choice(cfg, "shape", "linear", "smooth", "stairs");
        var map = cfg.getAsJsonArray("heightmap");
        if (map != null && (map.isEmpty() || map.size() > 512)) {
            throw new IllegalArgumentException("Use 1..512 heightmap rows");
        }

        var tops = new LinkedHashMap<BlockPos, BlockPos>();
        for (var p : cells) {
            if (!c.at(p).isAir() && c.selected(p)) {
                tops.merge(p.atY(0), p, (a, b) -> a.getY() > b.getY() ? a : b);
            }
        }

        double dx = end.getX() - start.getX();
        double dz = end.getZ() - start.getZ();
        for (var entry : tops.entrySet()) {
            var top = entry.getValue();
            var flat = entry.getKey();
            double t = Canvas.unit(((top.getX() - start.getX()) * dx + (top.getZ() - start.getZ()) * dz)
                    / Math.max(1, dx * dx + dz * dz));
            var dist = Math.hypot(top.getX() - start.getX() - t * dx, top.getZ() - start.getZ() - t * dz);
            double weight = falloff.equals("none") ? 1 : 1 - Canvas.unit(dist / (radius + 1));
            if (falloff.equals("smooth")) {
                weight = weight * weight * (3 - 2 * weight);
            }

            double desired;
            if (tool == AxiomTool.SLOPE) {
                if (shape.equals("smooth")) {
                    t = t * t * (3 - 2 * t);
                }

                if (shape.equals("stairs")) {
                    t = Math.round(t * 8) / 8d;
                }
                desired = start.getY() + t * (cfg.has("height") ? height : end.getY() - start.getY());
            } else {
                if (map != null) {
                    var row = map.get(Math.floorMod(top.getZ() - c.area.min().getZ(), map.size())).getAsJsonArray();
                    if (row.isEmpty() || row.size() > 512) {
                        throw new IllegalArgumentException("Use 1..512 heightmap columns");
                    }

                    weight *= Canvas.number(row.get(Math.floorMod(top.getX() - c.area.min().getX(), row.size())),
                            "heightmap", 0, 1);
                }
                desired = mode.equals("absolute")
                        ? height
                        : mode.equals("level") ? start.getY() : top.getY() + rate * height;
            }

            double target = top.getY() + (desired - top.getY()) * weight;
            if (smoothing > 0) {
                int sum = 0;
                int n = 0;
                for (var side : Direction.Plane.HORIZONTAL) {
                    var near = tops.get(flat.relative(side));
                    if (near != null) {
                        sum += near.getY();
                        n++;
                    }
                }

                if (n > 0) {
                    target += (sum / (double) n - top.getY()) * smoothing;
                }
            }
            int delta = (int) Math.round(target) - top.getY();
            if (delta == 0 || delta < 0 && control.equals("raise") || delta > 0 && control.equals("lower")) {
                continue;
            }

            c.inside(top.above(delta));
            if (apply.equals("move")) {
                for (int y = c.getMinY(); y <= c.area.max().getY(); y++) {
                    var p = top.atY(y);
                    c.put(p, c.at(p.below(delta)));
                }
            } else if (delta > 0) {
                for (int i = 1; i <= delta; i++) {
                    c.put(top.above(i), c.at(top));
                }
            } else {
                for (int i = 0; i > delta; i--) {
                    c.put(top.above(i), Canvas.AIR);
                }
            }
        }
    }

    private static void fluid(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        var state = Canvas.block(cfg);
        int length = Values.integer(cfg, "flowLength", 7, 0, 32);
        int quality = Values.integer(cfg, "quality", 4, 1, 16);
        boolean edges = Values.flag(cfg, "fillEdges", true);
        boolean sources = Values.flag(cfg, "infiniteSources", false);
        boolean support = Values.flag(cfg, "requireSupportToFlow", true);
        boolean remove = Values.flag(cfg, "removeFluidsWithoutSource", false);
        var depth = new HashMap<BlockPos, Integer>();
        var queue = new ArrayDeque<BlockPos>();

        for (var p : cells) {
            if (!c.selected(p)) {
                continue;
            }
            if (!c.at(p).isAir() && c.at(p).getFluidState().isEmpty()) {
                continue;
            }
            if (!edges && !sources && c.at(p.below()).isAir()) {
                continue;
            }

            depth.put(p, 0);
            queue.add(p);
        }
        while (!queue.isEmpty()) {
            var p = queue.remove();
            c.cost(1);
            var d = depth.get(p);
            var value = state;
            var level = BlockStateProperties.LEVEL;
            if (state.hasProperty(level) && !sources && d > 0) {
                value = state.setValue(level, Math.clamp(d, 1, 7));
            }

            c.put(p, value);
            boolean falls = c.at(p.below()).isAir() && c.selected(p.below());
            for (var direction : Direction.values()) {
                if (direction == Direction.UP || falls && support && direction != Direction.DOWN) {
                    continue;
                }

                var q = p.relative(direction);
                if (!c.selected(q) || !c.at(q).isAir()) {
                    continue;
                }
                int next = direction == Direction.DOWN ? 0 : d + 1;
                if (next > length || next > quality * 2 || next >= depth.getOrDefault(q, Integer.MAX_VALUE)) {
                    continue;
                }

                depth.put(q, next);
                queue.add(q);
            }
        }
        if (remove) {
            c.each(p -> {
                var fluid = c.at(p).getFluidState();
                if (!fluid.isEmpty() && !fluid.isSource() && !depth.containsKey(p)
                        && fluid.getType().isSame(state.getFluidState().getType())) {
                    c.put(p, Canvas.AIR);
                }
            });
        }
    }
}
