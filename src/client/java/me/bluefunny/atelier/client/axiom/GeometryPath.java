package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.tools.path.CatmullRomSpline;

import org.joml.Vector3d;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

final class GeometryPath {
    private static final double EPSILON = 1e-9;

    private GeometryPath() {
    }

    static void apply(Canvas canvas, JsonObject cfg, BlockState block) {
        var raw = cfg.get("points");
        var controls = canvas.points(raw != null && raw.isJsonArray() ? raw.getAsJsonArray() : null, 1);
        boolean loop = Values.flag(cfg, "looped", false);
        if (loop && controls.stream().distinct().count() < 3) {
            throw new IllegalArgumentException("A closed path needs at least three distinct points");
        }
        boolean close = loop && !controls.getFirst().equals(controls.getLast());
        var points = new ArrayList<Vector3d>(controls.size() + (close ? 1 : 0));
        controls.forEach(p -> points.add(new Vector3d(p.getX(), p.getY(), p.getZ())));
        if (close) {
            points.add(points.getFirst());
        }
        var curve = Canvas.choice(cfg, "curveType", "linear", "spline", "bezier", "catenary");
        boolean bresenham = Canvas.choice(cfg, "rasterization", "dda", "bresenham").equals("bresenham");
        boolean pixels = bresenham && points.size() > 1;
        var section = PathSection.read(canvas, cfg, bresenham);
        double radius = Canvas.number(cfg, "radius", 0, 0, 16);
        double end = Canvas.number(cfg, "endRadius", radius, 0, 16);
        double slack = Canvas.number(cfg, "catenarySlack", .1, 0, 1);
        boolean inverted = Values.flag(cfg, "catenaryInverted", false);
        boolean keep = Values.flag(cfg, "keepExisting", false);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        if (pixels && extend) {
            throw new IllegalArgumentException("Bresenham draws a centerline only; extendToGround requires DDA");
        }
        var easing = cfg.get("radiusEasing");
        if (easing != null && (pixels || points.size() == 1)) {
            throw new IllegalArgumentException("radiusEasing needs a multi-point DDA path");
        }
        var pointRadii = pointValues(cfg, "pointRadii", controls.size());
        var pointBlocks = pointValues(cfg, "pointBlocks", controls.size());
        double length = 0;
        for (int i = 1; i < points.size(); i++) {
            double distance = points.get(i - 1).distance(points.get(i));
            if (distance == 0) {
                throw new IllegalArgumentException("Remove coincident path points");
            }
            length += distance;
        }
        if (length > 4096) {
            throw new IllegalArgumentException("Path length exceeds 4096");
        }
        if (curve.equals("bezier") && points.size() > 16 && !pixels) {
            throw new IllegalArgumentException("Use at most 16 Bezier controls including closure");
        }
        if (pixels) {
            var raster = new Raster(canvas, false);
            for (int i = 1; i < points.size(); i++) {
                pixelLine(raster, controls.get(i - 1), i == controls.size() ? controls.getFirst() : controls.get(i),
                        block);
            }
            Geometry.place(canvas, raster.cells, keep ? BlockState::isAir : null, false);
            return;
        }

        var samples = sample(points, curve, loop, length, slack, inverted);
        canvas.cost(samples.size());
        double[] arc = new double[samples.size()];
        for (int i = 1; i < arc.length; i++) {
            double distance = samples.get(i - 1).distance(samples.get(i));
            if (!Double.isFinite(distance)) {
                throw new IllegalArgumentException("Degenerate path");
            }
            arc[i] = arc[i - 1] + distance;
        }
        if (section.template()) {
            section.repeat(canvas, samples, arc, loop, keep);
            return;
        }
        var profile = profile(points, curve, arc, radius, end, block, pointRadii, pointBlocks, close, easing);
        var raster = new Raster(canvas, pointBlocks != null || section.treads());
        if (!section.sphere()) {
            section.sweep(raster, samples, arc, profile, loop);
        } else if (samples.size() == 1) {
            var p = samples.getFirst();
            sweep(raster, p, p, 0, 0, profile, true, true);
        } else {
            for (int i = 1; i < samples.size(); i++) {
                var a = samples.get(i - 1);
                var b = samples.get(i);
                if (arc[i] == arc[i - 1]) {
                    continue;
                }
                centerline(raster, a, b, arc[i - 1], arc[i], profile);
                if (profile.maxRadius(arc[i - 1], arc[i]) > 0) {
                    sweep(raster, a, b, arc[i - 1], arc[i], profile,
                            cap(samples, i - 1, loop), cap(samples, i, loop));
                }
            }
        }
        Geometry.place(canvas, raster.cells, keep ? BlockState::isAir : null, extend);
    }

    private static boolean cap(List<Vector3d> samples, int i, boolean loop) {
        if (!loop && (i == 0 || i == samples.size() - 1)) {
            return true;
        }
        var p = samples.get(i);
        var a = samples.get(i == 0 ? samples.size() - 2 : i - 1);
        var b = samples.get(i == samples.size() - 1 ? 1 : i + 1);
        double ax = p.x - a.x, ay = p.y - a.y, az = p.z - a.z;
        double bx = b.x - p.x, by = b.y - p.y, bz = b.z - p.z;
        double dot = ax * bx + ay * by + az * bz;
        return dot <= 0 || dot < (1 - EPSILON) * p.distance(a) * p.distance(b);
    }

    private static JsonArray pointValues(JsonObject cfg, String key, int size) {
        if (!cfg.has(key)) {
            return null;
        }
        var value = cfg.get(key);
        if (!value.isJsonArray() || value.getAsJsonArray().size() != size) {
            throw new IllegalArgumentException(key + " needs one entry per point (null uses the default)");
        }
        return value.getAsJsonArray();
    }

    private static Profile profile(List<Vector3d> points, String curve, double[] arc, double start, double end,
            BlockState block, JsonArray pointRadii, JsonArray pointBlocks, boolean close, JsonElement easing) {
        Easing global = Easing.LINEAR;
        Easing[] segments = null;
        if (easing != null) {
            int count = points.size() - 1;
            if (easing.isJsonArray()) {
                var configured = easing.getAsJsonArray();
                if (configured.size() != count) {
                    throw new IllegalArgumentException("radiusEasing needs one value per segment, including closure");
                }
                segments = new Easing[count];
                for (int i = 0; i < count; i++) {
                    segments[i] = Easing.read(configured.get(i));
                }
            } else {
                var curveEasing = Easing.read(easing);
                if (pointRadii == null) {
                    global = curveEasing;
                } else if (curveEasing != Easing.LINEAR) {
                    segments = new Easing[count];
                    Arrays.fill(segments, curveEasing);
                }
            }
        }
        double[] stops = new double[points.size()];
        double[] radii = new double[stops.length];
        var blocks = new BlockState[stops.length];
        double length = arc[arc.length - 1];
        int offset = 0;
        for (int i = 0; i < stops.length; i++) {
            if (i > 0) {
                if (arc.length == stops.length) {
                    stops[i] = arc[i];
                } else if (curve.equals("bezier")) {
                    double t = i * (arc.length - 1d) / (stops.length - 1);
                    int j = (int) t;
                    stops[i] = j == arc.length - 1 ? length : lerp(arc[j], arc[j + 1], t - j);
                } else {
                    offset += steps(points.get(i - 1).distance(points.get(i)));
                    stops[i] = arc[offset];
                }
            }
            int index = close && i == stops.length - 1 ? 0 : i;
            var r = pointRadii == null ? null : pointRadii.get(index);
            radii[i] = r == null || r.isJsonNull()
                    ? lerp(start, end, length == 0 ? 0 : stops[i] / length)
                    : Canvas.number(r, "pointRadii", 0, 16);
            var material = pointBlocks == null ? null : pointBlocks.get(index);
            if (material == null || material.isJsonNull()) {
                blocks[i] = block;
            } else if (!material.isJsonPrimitive() || !material.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("pointBlocks entries must be block state strings or null");
            } else {
                blocks[i] = Canvas.state(material.getAsString());
                if (blocks[i].is(Blocks.VOID_AIR)) {
                    throw new IllegalArgumentException("VOID_AIR is not a path material");
                }
            }
        }
        return new Profile(stops, radii, blocks, global, segments);
    }

    private enum Easing {
        LINEAR,
        IN,
        OUT,
        SMOOTH;

        static Easing read(JsonElement raw) {
            if (raw != null && raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isString()) {
                switch (raw.getAsString()) {
                    case "linear" :
                        return LINEAR;
                    case "in" :
                        return IN;
                    case "out" :
                        return OUT;
                    case "smooth" :
                        return SMOOTH;
                }
            }
            throw new IllegalArgumentException("radiusEasing expects linear, in, out or smooth");
        }

        double apply(double t) {
            return switch (this) {
                case LINEAR -> t;
                case IN -> t * t;
                case OUT -> t * (2 - t);
                case SMOOTH -> t * t * (3 - 2 * t);
            };
        }
    }

    record Profile(double[] stops, double[] radii, BlockState[] blocks, Easing global, Easing[] segments) {
        private int segment(double distance) {
            int i = Arrays.binarySearch(stops, distance);
            return i >= 0 ? i : -i - 2;
        }

        double radius(double distance) {
            if (global != Easing.LINEAR) {
                // Intermediate controls bend the centerline, not the end-to-end width profile.
                int last = stops.length - 1;
                return quantizeRadius(lerp(radii[0], radii[last], global.apply(distance / stops[last])));
            }
            int i = segment(distance);
            if (i == stops.length - 1) {
                return quantizeRadius(radii[i]);
            }
            double t = (distance - stops[i]) / (stops[i + 1] - stops[i]);
            return quantizeRadius(lerp(radii[i], radii[i + 1], segments == null ? t : segments[i].apply(t)));
        }

        double maxRadius(double from, double to) {
            double max = Math.max(radius(from), radius(to));
            if (global != Easing.LINEAR) {
                return max;
            }
            for (int i = segment(from) + 1; i < stops.length && stops[i] < to; i++) {
                max = Math.max(max, quantizeRadius(radii[i]));
            }
            return max;
        }

        private static double quantizeRadius(double value) {
            return Math.round(value * 8) / 8d;
        }

        BlockState block(double distance) {
            int i = segment(distance);
            return i < stops.length - 1 && distance > (stops[i] + stops[i + 1]) / 2 ? blocks[i + 1] : blocks[i];
        }
    }

    static final class Raster {
        final Canvas canvas;
        final Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
        final Map<BlockPos, Double> distances;

        Raster(Canvas canvas, boolean usePointBlocks) {
            this.canvas = canvas;
            distances = usePointBlocks ? new HashMap<>() : null;
        }

        void add(int x, int y, int z, double squared, BlockState state) {
            var p = new BlockPos(x, y, z);
            if (distances != null) {
                var previous = distances.get(p);
                if (previous != null && previous <= squared) {
                    return;
                }
                distances.put(p, squared);
            }
            cells.put(p, state);
        }
    }

    private static int cell(double center) {
        return (int) Math.floor(center + .5);
    }

    static void centerline(Raster raster, Vector3d a, Vector3d b, double from, double to, Profile profile) {
        walk(raster.canvas, a, b,
                (x, y, z, t, distance) -> raster.add(x, y, z, distance, profile.block(lerp(from, to, t))));
    }

    @FunctionalInterface
    interface PathCell {
        void visit(int x, int y, int z, double fraction, double squaredDistance);
    }

    static void walk(Canvas canvas, Vector3d a, Vector3d b, PathCell visit) {
        int x = cell(a.x), y = cell(a.y), z = cell(a.z);
        int ex = cell(b.x), ey = cell(b.y), ez = cell(b.z);
        int sx = Integer.compare(ex, x), sy = Integer.compare(ey, y), sz = Integer.compare(ez, z);
        double dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        double squared = dx * dx + dy * dy + dz * dz;
        canvas.cost(1 + Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z));
        while (true) {
            double t = Math.clamp(((x - a.x) * dx + (y - a.y) * dy + (z - a.z) * dz) / squared, 0d, 1d);
            double distance = distanceSquared(x, y, z, a, dx, dy, dz, t);
            visit.visit(x, y, z, t, distance);
            if (x == ex && y == ey && z == ez) {
                return;
            }
            double tx = x == ex ? Double.POSITIVE_INFINITY : (x + sx * .5 - a.x) / dx;
            double ty = y == ey ? Double.POSITIVE_INFINITY : (y + sy * .5 - a.y) / dy;
            double tz = z == ez ? Double.POSITIVE_INFINITY : (z + sz * .5 - a.z) / dz;
            // One face at a time, even at an exact edge or corner.
            if (tx <= ty + EPSILON && tx <= tz + EPSILON) {
                x += sx;
            } else if (ty <= tz + EPSILON) {
                y += sy;
            } else {
                z += sz;
            }
        }
    }

    private static void pixelLine(Raster raster, BlockPos a, BlockPos b, BlockState block) {
        int x = a.getX(), y = a.getY(), z = a.getZ();
        int dx = Math.abs(b.getX() - x), dy = Math.abs(b.getY() - y), dz = Math.abs(b.getZ() - z);
        int sx = Integer.compare(b.getX(), x), sy = Integer.compare(b.getY(), y), sz = Integer.compare(b.getZ(), z);
        int n = Math.max(dx, Math.max(dy, dz));
        raster.canvas.cost(n + 1);
        int px = n / 2, py = n / 2, pz = n / 2;
        for (int i = 0; i <= n; i++) {
            raster.add(x, y, z, 0, block);
            px += dx;
            py += dy;
            pz += dz;
            if (px >= n) {
                x += sx;
                px -= n;
            }
            if (py >= n) {
                y += sy;
                py -= n;
            }
            if (pz >= n) {
                z += sz;
                pz -= n;
            }
        }
    }

    private static void sweep(Raster raster, Vector3d a, Vector3d b, double from, double to, Profile profile,
            boolean startCap, boolean endCap) {
        double dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        double squared = dx * dx + dy * dy + dz * dz;
        int count = Math.max(1, (int) Math.ceil(Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)))));
        for (int i = 0; i < count; i++) {
            double t0 = (double) i / count, t1 = (double) (i + 1) / count;
            double r = profile.maxRadius(lerp(from, to, t0), lerp(from, to, t1));
            int loX = lower(a.x, dx, t0, t1, r), hiX = upper(a.x, dx, t0, t1, r);
            int loY = lower(a.y, dy, t0, t1, r), hiY = upper(a.y, dy, t0, t1, r);
            int loZ = lower(a.z, dz, t0, t1, r), hiZ = upper(a.z, dz, t0, t1, r);
            raster.canvas.cost((hiX - loX + 1) * (hiY - loY + 1) * (hiZ - loZ + 1));
            double min = i == 0 && startCap ? Double.NEGATIVE_INFINITY : t0 - EPSILON;
            double max = i == count - 1 && endCap ? Double.POSITIVE_INFINITY : t1 + EPSILON;
            for (int y = loY; y <= hiY; y++) {
                for (int z = loZ; z <= hiZ; z++) {
                    for (int x = loX; x <= hiX; x++) {
                        double t = squared == 0 ? 0 : ((x - a.x) * dx + (y - a.y) * dy + (z - a.z) * dz) / squared;
                        if (t < min || t > max) {
                            continue;
                        }
                        t = Math.clamp(t, 0d, 1d);
                        double d = distanceSquared(x, y, z, a, dx, dy, dz, t);
                        double distance = lerp(from, to, t);
                        double radius = profile.radius(distance);
                        if (d <= radius * radius + EPSILON) {
                            raster.add(x, y, z, d, profile.block(distance));
                        }
                    }
                }
            }
        }
    }

    private static int lower(double a, double d, double t0, double t1, double r) {
        return (int) Math.ceil(Math.min(a + d * t0, a + d * t1) - r - EPSILON);
    }

    private static int upper(double a, double d, double t0, double t1, double r) {
        return (int) Math.floor(Math.max(a + d * t0, a + d * t1) + r + EPSILON);
    }

    private static double distanceSquared(int x, int y, int z, Vector3d a, double dx, double dy, double dz, double t) {
        double rx = x - a.x - dx * t, ry = y - a.y - dy * t, rz = z - a.z - dz * t;
        return rx * rx + ry * ry + rz * rz;
    }

    private static int steps(double distance) {
        return (int) Math.ceil(distance * 2);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    private static List<Vector3d> sample(List<Vector3d> points, String curve, boolean loop, double length,
            double slack, boolean inverted) {
        if (curve.equals("linear") || points.size() <= 2 && !curve.equals("catenary")) {
            return points;
        }
        var samples = new ArrayList<Vector3d>();
        samples.add(points.getFirst());
        if (curve.equals("bezier")) {
            int size = steps(length);
            var stack = points.stream().map(Vector3d::new).toArray(Vector3d[]::new);
            for (int i = 1; i < size; i++) {
                double t = (double) i / size;
                for (int j = 0; j < stack.length; j++) {
                    stack[j].set(points.get(j));
                }
                for (int n = stack.length - 1; n > 0; n--) {
                    for (int j = 0; j < n; j++) {
                        stack[j].lerp(stack[j + 1], t);
                    }
                }
                samples.add(new Vector3d(stack[0]));
            }
            samples.add(points.getLast());
            return samples;
        }
        boolean spline = curve.equals("spline");
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            double distance = a.distance(b);
            int steps = steps(distance);
            if (spline) {
                var before = i > 1
                        ? points.get(i - 2)
                        : loop ? points.get(points.size() - 2) : new Vector3d(a).mul(2).sub(b);
                var after = i + 1 < points.size()
                        ? points.get(i + 1)
                        : loop ? points.get(1) : new Vector3d(b).mul(2).sub(a);
                for (int j = 1; j < steps; j++) {
                    samples.add(CatmullRomSpline.position(before, a, b, after, (float) j / steps));
                }
            } else {
                appendCatenary(samples, a, b, steps, distance, slack, inverted);
            }
            samples.add(b);
        }
        return samples;
    }

    private static void appendCatenary(List<Vector3d> samples, Vector3d a, Vector3d b, int steps, double distance,
            double slack, boolean inverted) {
        double span = Math.hypot(b.x - a.x, b.z - a.z);
        if (span == 0 || slack == 0) {
            for (int j = 1; j < steps; j++) {
                samples.add(new Vector3d(a).lerp(b, (double) j / steps));
            }
            return;
        }
        int sign = inverted ? -1 : 1;
        double rise = (b.y - a.y) * sign;
        double length = distance * (1 + slack);
        double ratio = Math.sqrt(length * length - rise * rise) / span;
        double lower = 0, upper = 20;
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
        double base = Math.cosh(center / scale);
        double amplitude = sign * scale;
        for (int j = 1; j < steps; j++) {
            double t = (double) j / steps;
            var point = new Vector3d(a).lerp(b, t);
            point.y = a.y + amplitude * (Math.cosh((span * t - center) / scale) - base);
            samples.add(point);
        }
    }
}
