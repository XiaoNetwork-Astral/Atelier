package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.google.gson.JsonObject;
import com.moulberry.axiom.block_maps.HDVoxelMap;
import com.moulberry.axiom.mask.MaskContext;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.path.CatmullRomSpline;
import com.moulberry.axiom.tools.path.PathRasterizer;
import com.moulberry.axiom.tools.text.TextDrawing;

import org.joml.Vector3d;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.NativeShape;
import me.bluefunny.atelier.client.mixin.ModelSurfaceInvoker;
import me.bluefunny.atelier.protocol.Values;

final class Geometry {
    private Geometry() {
    }

    static void apply(Canvas canvas, AxiomTool tool, JsonObject cfg) {
        var block = Canvas.block(cfg);
        switch (tool) {
            case SHAPE -> NativeShape.calculate(cfg).forEach(p -> canvas.put(p, block));
            case MODELLING -> surface(canvas, cfg, block);
            case TEXT -> text(canvas, cfg, block);
            case PATH -> path(canvas, cfg, block);
            default -> throw new IllegalArgumentException(tool.id());
        }
    }

    private static void surface(Canvas canvas, JsonObject cfg, BlockState block) {
        var sections = cfg.getAsJsonArray("sections");
        if (sections == null || sections.isEmpty() || sections.size() > 16) {
            throw new IllegalArgumentException("Provide 1..16 modelling sections");
        }

        var rows = new ArrayList<List<BlockPos>>();
        int mode = Values.integer(cfg, "mode", 0, 0, 6);
        int thickness = Values.integer(cfg, "thickness", 1, 1, 4);
        for (var row : sections) {
            var points = canvas.points(row.getAsJsonArray(), 2);
            if (!rows.isEmpty() && points.size() != rows.getFirst().size() || points.size() > 32) {
                throw new IllegalArgumentException("Use equal length rows of 2..32 control points");
            }

            rows.add(points);
        }
        if ((mode <= 2 && rows.size() < 2)
                || (mode >= 3 && (rows.size() != 1 || rows.getFirst().size() < (mode == 3 ? 4 : 3)))) {
            throw new IllegalArgumentException(
                    "Grid modes need at least two rows; hull and polygon modes need one row with 3+ points (4+ for hull)");
        }

        if (rows.stream().flatMap(List::stream).anyMatch(p -> p.distSqr(rows.getFirst().getFirst()) > 128 * 128)) {
            throw new IllegalArgumentException("Reduce the span of the control grid");
        }
        var region = ModelSurfaceInvoker.atelier$calculate(mode, rows, block, Values.flag(cfg, "hollow", false),
                thickness);
        if (region == null || region.isEmpty()) {
            throw new IllegalArgumentException("Invalid modelling grid for mode " + mode);
        }

        region.forEachEntry((x, y, z, state) -> canvas.put(new BlockPos(x, y, z), state));
    }

    private static void text(Canvas canvas, JsonObject cfg, BlockState block) {
        var at = canvas.point(cfg, "at");
        var value = Values.required(cfg, "text");
        int size = Values.integer(cfg, "size", 16, 8, 256);
        if (value.length() > 128 || (long) size * size * value.length() > 524288) {
            throw new IllegalArgumentException("Use shorter text or a smaller font");
        }

        int direction = switch (Canvas.choice(cfg, "direction", "south", "west", "north", "east")) {
            case "west" -> 1;
            case "north" -> 2;
            case "east" -> 3;
            default -> 0;
        };
        var region = new ChunkedBlockRegion();
        // Only the built-in font is accessible. No model-provided local paths.
        var fancy = Values.flag(cfg, "useFullBlocks", true) ? null : HDVoxelMap.getAssociatedBlocks(block.getBlock());
        if (fancy != null) {
            TextDrawing.drawFancy(region, null, fancy, value, direction, size);
        } else {
            TextDrawing.drawSimple(region, null, block, value, direction, size / 2f);
        }

        if (region.isEmpty()) {
            throw new IllegalArgumentException("No supported glyphs in the Axiom font");
        }
        var offset = at.subtract(region.min());
        region.forEachEntry((x, y, z, state) -> canvas.put(offset.offset(x, y, z), state));
    }

    private static void path(Canvas canvas, JsonObject cfg, BlockState block) {
        var points = canvas.points(cfg.getAsJsonArray("points"), 2).stream()
                .map(p -> new Vector3d(p.getX() + .5, p.getY() + .5, p.getZ() + .5))
                .collect(Collectors.toCollection(ArrayList::new));
        boolean loop = Values.flag(cfg, "looped", false);
        if (loop && !points.getFirst().equals(points.getLast())) {
            points.add(points.getFirst());
        }

        var curve = Canvas.choice(cfg, "curveType", "linear", "spline", "bezier", "catenary");
        double radius = Canvas.number(cfg, "radius", 0, 0, 16);
        double end = Canvas.number(cfg, "endRadius", radius, 0, 16);
        double slack = Canvas.number(cfg, "catenarySlack", .1, 0, 1);
        boolean inverted = Values.flag(cfg, "catenaryInverted", false);
        boolean keep = Values.flag(cfg, "keepExisting", false);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        var samples = interpolate(points, curve, loop, slack, inverted);
        var region = new ChunkedBlockRegion();
        MaskElement filter = mask -> {
            var pos = new BlockPos(mask.getX(), mask.getY(), mask.getZ());
            return canvas.area.contains(pos) && (!keep || canvas.at(pos).isAir());
        };

        EditorInput.run(canvas, block, filter, () -> {
            var ctx = new MaskContext(AtelierClient.workLevel());
            Map<Integer, PathRasterizer> brushes = new HashMap<>();
            for (int i = 1; i < samples.size(); i++) {
                var a = samples.get(i - 1);
                var b = samples.get(i);
                if (!b.isFinite()) {
                    throw new IllegalArgumentException("Degenerate path");
                }
                if (a.distanceSquared(b) < 1e-9) {
                    continue;
                }

                int step = (int) Math.round(8 * (radius + (end - radius) * i / (samples.size() - 1)));
                double work = (a.distance(b) + 1) * Math.pow(2 + step / 4d, 3);
                canvas.cost((int) Math.ceil(work));
                var brush = brushes.computeIfAbsent(step,
                        n -> n == 0
                                ? new PathRasterizer.ZeroRadiusConstantBlock(block)
                                : new PathRasterizer.ConstantRadiusConstantBlock(n / 8f, block));
                brush.rasterize(region, filter, ctx, a, b, 0, 0, 1);
            }

            brushes.values().forEach(b -> b.finish(region, filter, ctx));
            return null;
        });
        region.forEachEntry((x, y, z, state) -> {
            var p = new BlockPos(x, y, z);
            canvas.put(p, state);
            if (extend) {
                for (var down = p.below(); canvas.area.contains(down)
                        && canvas.result(down).isAir(); down = down.below()) {
                    canvas.put(down, state);
                }
            }
        });
    }

    static List<Vector3d> interpolate(List<Vector3d> points, String curve, boolean loop, double slack,
            boolean inverted) {
        double length = 0;
        for (int i = 1; i < points.size(); i++) {
            double delta = points.get(i).distance(points.get(i - 1));
            if (delta == 0) {
                throw new IllegalArgumentException("Remove coincident path points");
            }

            length += delta;
        }
        if (length > 4096) {
            throw new IllegalArgumentException("Path length exceeds 4096");
        }
        if (curve.equals("linear")) {
            return points;
        }

        var samples = new ArrayList<Vector3d>();
        samples.add(points.getFirst());
        if (curve.equals("bezier")) {
            if (points.size() > 16) {
                throw new IllegalArgumentException("Use at most 16 Bezier controls");
            }

            int steps = (int) Math.ceil(length * 2);
            for (int i = 1; i <= steps; i++) {
                var stack = points.stream().map(Vector3d::new).toArray(Vector3d[]::new);
                for (int n = stack.length - 1; n > 0; n--) {
                    for (int j = 0; j < n; j++) {
                        stack[j].lerp(stack[j + 1], (double) i / steps);
                    }
                }

                samples.add(stack[0]);
            }
            return samples;
        }
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            var before = i > 1
                    ? points.get(i - 2)
                    : loop ? points.get(points.size() - 2) : new Vector3d(a).mul(2).sub(b);
            var after = i + 1 < points.size()
                    ? points.get(i + 1)
                    : loop ? points.get(1) : new Vector3d(b).mul(2).sub(a);
            int steps = (int) Math.ceil(a.distance(b) * 2);

            for (int j = 1; j <= steps; j++) {
                float t = (float) j / steps;
                if (curve.equals("spline")) {
                    samples.add(CatmullRomSpline.position(before, a, b, after, t));
                } else {
                    samples.add(catenary(a, b, t, slack, inverted));
                }
            }
        }

        return samples;
    }

    private static Vector3d catenary(Vector3d a, Vector3d b, double t, double slack, boolean inverted) {
        var point = new Vector3d(a).lerp(b, t);
        double span = Math.hypot(b.x - a.x, b.z - a.z);
        if (span == 0 || slack == 0) {
            return point;
        }

        double rise = (b.y - a.y) * (inverted ? -1 : 1);
        double length = a.distance(b) * (1 + slack);
        double ratio = Math.sqrt(length * length - rise * rise) / span;
        double lower = 0;
        double upper = 20;
        for (int i = 0; i < 40; i++) {
            double mid = (lower + upper) / 2;
            if (Math.sinh(mid) / mid < ratio) {
                lower = mid;
            } else {
                upper = mid;
            }
        }

        double scale = span / (lower + upper);
        double center = span / 2 - scale * .5 * Math.log((length + rise) / (length - rise));
        point.y = a.y
                + (inverted ? -1 : 1) * scale * (Math.cosh((span * t - center) / scale) - Math.cosh(center / scale));
        return point;
    }
}
