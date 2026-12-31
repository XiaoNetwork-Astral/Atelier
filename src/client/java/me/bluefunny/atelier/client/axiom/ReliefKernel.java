package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.protocol.Values;

/** Plans a height change from the snapshot before writing any selected layer. */
final class ReliefKernel {
    private ReliefKernel() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg, Canvas.Stroke stroke) {
        boolean slope = tool == AxiomTool.SLOPE;
        var direction = slope
                ? Canvas.choice(cfg, "raiseLowerMode", "raise", "both", "lower")
                : Canvas.choice(cfg, "raiseLowerMode", "both", "raise", "lower");
        var falloff = Canvas.choice(cfg, "falloffType", "linear", "smooth", "none");
        int search = Values.integer(cfg, "verticalSearch", 63, 0, 256);
        double smoothing = Canvas.number(cfg, "smoothing", 0, 0, 1);
        boolean move = !slope && Canvas.choice(cfg, "applyMode", "fill", "move").equals("move");
        var path = stroke.path();
        var first = path.getFirst();
        var last = path.getLast();
        var face = slope ? slope(cfg, first, last) : null;
        var goal = slope ? null : elevation(cfg, first.getY(), direction);
        var heightmap = slope ? null : heightmap(c, cfg);
        var source = c.source(cfg);

        var cells = stroke.cells();
        c.cost(cells.size());
        var columns = new LinkedHashMap<BlockPos, Column>();
        var cursor = new BlockPos.MutableBlockPos();
        for (var cell : cells) {
            cursor.set(cell.getX(), 0, cell.getZ());
            if (!columns.containsKey(cursor)) {
                double mapWeight = 1;
                if (heightmap != null) {
                    var row = heightmap[Math.floorMod(cell.getZ() - c.area.min().getZ(), heightmap.length)];
                    mapWeight = row[Math.floorMod(cell.getX() - c.area.min().getX(), row.length)];
                }
                columns.put(cursor.immutable(), new Column(mapWeight));
            }
        }
        traceCenters(c, source, path, columns, cursor, search, slope);

        int radius = stroke.radius();
        // A zero-radius stroke has no shoulders: only traced centers supply search windows.
        Segment[] segments = null;
        if (radius > 0) {
            segments = new Segment[Math.max(1, path.size() - 1)];
            for (int i = 0; i < segments.length; i++) {
                segments[i] = new Segment(path.get(i), path.get(Math.min(i + 1, path.size() - 1)));
            }
        }
        for (var entry : columns.entrySet()) {
            var column = entry.getValue();
            var flat = entry.getKey();
            if (column.mapWeight == 0) {
                continue;
            }
            // Slope visits share a search window. Elevation must also try nearby visits at other heights.
            double nearestWeight = column.slopeCenter ? 1 : 0;
            if (!column.slopeCenter && segments != null) {
                nearestWeight = sampleFalloff(c, source, cursor, flat, column, segments, radius, search, falloff,
                        slope);
            }
            if (face != null && nearestWeight > 0) {
                double surface = face.height(flat);
                // The slope footprint is horizontal; its reference face supplies the search Y.
                double centerY = Math.floor(surface + .5);
                sample(c, source, cursor, flat, centerY - search, centerY + search, column, nearestWeight);
                if (column.found()) {
                    column.propose(surface, direction);
                }
            } else if (goal != null && column.found()) {
                column.weight *= column.mapWeight;
                column.propose(goal.height(column.top), direction);
            }
        }

        long writes = 0;
        for (var entry : columns.entrySet()) {
            var column = entry.getValue();
            if (!column.found() || column.proposed == column.top) {
                continue;
            }
            var flat = entry.getKey();
            double height = column.proposed;
            if (smoothing > 0) {
                double sum = 0;
                int count = 0;
                c.cost(4);
                for (var side : Direction.Plane.HORIZONTAL) {
                    cursor.set(flat.getX() + side.getStepX(), 0, flat.getZ() + side.getStepZ());
                    var neighbor = columns.get(cursor);
                    if (neighbor != null && neighbor.found()) {
                        sum += neighbor.proposed;
                        count++;
                    }
                }
                if (count > 0) {
                    double average = sum / count;
                    double retreat = Math.clamp(average, Math.min(column.top, height), Math.max(column.top, height));
                    height += (retreat - height) * smoothing;
                }
            }
            double rounded = Math.floor(height + (slope ? 0 : .5));
            if (rounded == column.top) {
                continue;
            }
            if (rounded < c.getMinBuildHeight() || rounded > c.area.max().getY()) {
                throw new IllegalArgumentException("Include relief target Y=" + rounded + " at x=" + flat.getX()
                        + ", z=" + flat.getZ() + " in from/to. No edit submitted.");
            }
            column.target = (int) rounded;
            int layers = move ? c.getHeight() : Math.abs(column.target - column.top) + 1;
            c.cost(layers);
            if (move) {
                checkMove(c, flat, column, cursor);
            } else {
                checkFill(c, flat, column, cursor);
            }
            writes += layers;
        }
        c.requireCost(writes);
        for (var entry : columns.entrySet()) {
            var column = entry.getValue();
            if (!column.found() || column.target == column.top) {
                continue;
            }
            var flat = entry.getKey();
            if (move) {
                int delta = column.target - column.top;
                for (int y = c.getMinBuildHeight(); y <= c.area.max().getY(); y++) {
                    var state = shifted(c, flat, y, delta, cursor);
                    c.put(cursor.set(flat.getX(), y, flat.getZ()), state);
                }
            } else {
                for (int y = Math.min(column.top, column.target); y <= Math.max(column.top, column.target); y++) {
                    c.put(cursor.set(flat.getX(), y, flat.getZ()), column.fill(y));
                }
            }
        }
    }

    private static void traceCenters(Canvas c, Predicate<BlockPos> source, List<BlockPos> path,
            Map<BlockPos, Column> columns, BlockPos.MutableBlockPos cursor, int search, boolean slope) {
        var centers = CanvasStroke.path(path);
        var start = centers.next();
        while (true) {
            c.cost(1);
            int low = start.getY();
            int high = low;
            BlockPos next;
            // Coalesce consecutive vertical steps so that their overlapping search windows are read once.
            while ((next = centers.hasNext() ? centers.next() : null) != null
                    && next.getX() == start.getX() && next.getZ() == start.getZ()) {
                c.cost(1);
                low = Math.min(low, next.getY());
                high = Math.max(high, next.getY());
            }
            var column = columns.get(cursor.set(start.getX(), 0, start.getZ()));
            if (column != null && column.mapWeight != 0) {
                if (slope) {
                    column.slopeCenter = true;
                } else {
                    sample(c, source, cursor, start, (double) low - search, (double) high + search, column, 1);
                }
            }
            if (next == null) {
                return;
            }
            start = next;
        }
    }

    private static double sampleFalloff(Canvas c, Predicate<BlockPos> source, BlockPos.MutableBlockPos cursor,
            BlockPos flat, Column column, Segment[] segments, int radius, int search, String falloff, boolean slope) {
        c.cost(segments.length);
        double limitSq = square(radius + 1d);
        double distanceSq = Double.POSITIVE_INFINITY;
        Segment closest = null;
        double closestT = 0;
        for (var segment : segments) {
            double t = segment.project(flat);
            double d2 = segment.distanceSq(flat, t);
            if (d2 < distanceSq) {
                closest = segment;
                closestT = t;
                distanceSq = d2;
            }
            if (!slope && d2 <= limitSq) {
                double weight = weight(d2, radius, falloff);
                if (weight > 0) {
                    segment.sample(c, source, cursor, flat, t, search, column, weight);
                }
            }
        }
        double nearestWeight = weight(distanceSq, radius, falloff);
        if (!slope && distanceSq > limitSq && nearestWeight > 0) {
            closest.sample(c, source, cursor, flat, closestT, search, column, nearestWeight);
        }
        return nearestWeight;
    }

    private static double weight(double distanceSq, int radius, String falloff) {
        if (falloff.equals("none")) {
            return 1;
        }
        double w = 1 - Canvas.unit(Math.sqrt(distanceSq) / (radius + 1));
        return falloff.equals("smooth") ? w * w * (3 - 2 * w) : w;
    }

    private static double square(double n) {
        return n * n;
    }

    private record Segment(int x, int y, int z, double dx, double dy, double dz, double lengthSq) {
        Segment(BlockPos a, BlockPos b) {
            this(a.getX(), a.getY(), a.getZ(), (double) b.getX() - a.getX(), (double) b.getY() - a.getY(),
                    (double) b.getZ() - a.getZ(), square((double) b.getX() - a.getX())
                            + square((double) b.getZ() - a.getZ()));
        }

        double project(BlockPos flat) {
            return lengthSq == 0
                    ? 0
                    : Canvas.unit(((flat.getX() - (double) x) * dx
                            + (flat.getZ() - (double) z) * dz) / lengthSq);
        }

        double distanceSq(BlockPos flat, double t) {
            return square(flat.getX() - (double) x - t * dx) + square(flat.getZ() - (double) z - t * dz);
        }

        void sample(Canvas c, Predicate<BlockPos> source, BlockPos.MutableBlockPos cursor, BlockPos flat,
                double t, int search, Column column, double weight) {
            // A vertical stroke searches along its entire height, not only at its starting cell.
            double low = lengthSq == 0 ? y + Math.min(0, dy) : Math.floor(y + t * dy + .5);
            double high = lengthSq == 0 ? y + Math.max(0, dy) : low;
            ReliefKernel.sample(c, source, cursor, flat, low - search, high + search, column, weight);
        }
    }

    private static void sample(Canvas c, Predicate<BlockPos> source, BlockPos.MutableBlockPos cursor, BlockPos flat,
            double low, double high, Column column, double weight) {
        // Search only the explicitly captured sample domain, and never sample a void marker as air.
        int min = (int) Math.max(c.getMinBuildHeight(), Math.ceil(low));
        int max = (int) Math.min(c.area.max().getY(), Math.floor(high));
        for (int y = max; y >= min && y >= column.top; y--) {
            if (y == column.top) {
                column.weight = Math.max(column.weight, weight);
                return;
            }
            c.cost(1);
            cursor.set(flat.getX(), y, flat.getZ());
            var state = c.at(cursor);
            requireReadable(cursor, state);
            if (!state.isAir() && source.test(cursor) && c.collision(cursor)) {
                column.top = y;
                column.target = y;
                column.weight = weight;
                return;
            }
        }
    }

    private static final class Column {
        private final double mapWeight;
        private boolean slopeCenter;
        private int top = Integer.MIN_VALUE;
        private int target;
        private double weight;
        private double proposed;
        private BlockState cap;
        private BlockState core;

        Column(double mapWeight) {
            this.mapWeight = mapWeight;
        }

        boolean found() {
            return top != Integer.MIN_VALUE;
        }

        void propose(double desired, String direction) {
            proposed = top + (desired - top) * weight;
            if (direction.equals("raise")) {
                proposed = Math.max(top, proposed);
            } else if (direction.equals("lower")) {
                proposed = Math.min(top, proposed);
            }
        }

        BlockState fill(int y) {
            return y == target ? cap : y < target ? core : Canvas.AIR;
        }
    }

    private static void checkFill(Canvas c, BlockPos flat, Column column, BlockPos.MutableBlockPos cursor) {
        cursor.set(flat.getX(), column.top, flat.getZ());
        column.cap = c.at(cursor);
        column.core = core(column.cap);
        boolean needsCap = false;
        for (int y = Math.min(column.top, column.target); y <= Math.max(column.top, column.target); y++) {
            cursor.set(flat.getX(), y, flat.getZ());
            if (!c.selected(cursor)) {
                continue;
            }
            var before = c.at(cursor);
            requireReadable(cursor, before);
            var after = column.fill(y);
            if (before != after) {
                requireNoEntity(c, cursor, before);
                needsCap |= !after.isAir();
            }
        }
        if (needsCap) {
            requireNoEntity(c, cursor.set(flat.getX(), column.top, flat.getZ()), column.cap);
        }
    }

    private static BlockState core(BlockState cap) {
        if (cap.is(Blocks.GRASS_BLOCK) || cap.is(Blocks.MYCELIUM) || cap.is(Blocks.PODZOL)
                || cap.is(Blocks.FARMLAND) || cap.is(Blocks.DIRT_PATH)) {
            return Blocks.DIRT.defaultBlockState();
        }
        return cap;
    }

    private static void checkMove(Canvas c, BlockPos flat, Column column, BlockPos.MutableBlockPos cursor) {
        int delta = column.target - column.top;
        int min = c.getMinBuildHeight();
        int max = c.area.max().getY();
        for (int y = min; y <= max; y++) {
            cursor.set(flat.getX(), y, flat.getZ());
            var before = c.at(cursor);
            requireReadable(cursor, before);
            requireNoEntity(c, cursor, before);
            if ((y + delta < min || y + delta > max) && before != Canvas.AIR) {
                throw new IllegalArgumentException("Moving the column would lose a block outside from/to at "
                        + cursor.toShortString());
            }
            var after = shifted(c, flat, y, delta, cursor);
            if (before != after && !c.selected(cursor.set(flat.getX(), y, flat.getZ()))) {
                throw new IllegalArgumentException("Selector excludes a column move at " + cursor.toShortString());
            }
        }
    }

    private static BlockState shifted(Canvas c, BlockPos flat, int y, int delta, BlockPos.MutableBlockPos cursor) {
        int fromY = y - delta;
        // Incoming cells are vacated by this finite move, not reads of uncaptured world positions.
        return fromY < c.getMinBuildHeight() || fromY > c.area.max().getY()
                ? Canvas.AIR
                : c.at(cursor.set(flat.getX(), fromY, flat.getZ()));
    }

    private static void requireReadable(BlockPos pos, BlockState state) {
        if (state.is(Blocks.VOID_AIR)) {
            throw new IllegalArgumentException("Relief cannot use void air at " + pos.toShortString());
        }
    }

    private static void requireNoEntity(Canvas c, BlockPos pos, BlockState state) {
        int presence = c.entity(pos);
        if (state.hasBlockEntity() || presence != Canvas.ENTITY_NONE) {
            var issue = switch (presence) {
                case Canvas.ENTITY_MISSING -> "is missing its block entity";
                case Canvas.ENTITY_UNKNOWN -> "has unverified block entity data";
                default -> "has a block entity";
            };
            throw new IllegalArgumentException("Relief cannot transfer block entity contents: " + pos.toShortString()
                    + " " + issue);
        }
    }

    private static double[][] heightmap(Canvas c, JsonObject cfg) {
        if (!cfg.has("heightmap")) {
            return null;
        }
        var raw = cfg.get("heightmap");
        if (!raw.isJsonArray() || raw.getAsJsonArray().isEmpty() || raw.getAsJsonArray().size() > 512) {
            throw new IllegalArgumentException("Use 1..512 heightmap rows");
        }
        var rows = raw.getAsJsonArray();
        var map = new double[rows.size()][];
        for (int z = 0; z < rows.size(); z++) {
            var row = rows.get(z);
            if (!row.isJsonArray() || row.getAsJsonArray().isEmpty() || row.getAsJsonArray().size() > 512) {
                throw new IllegalArgumentException("Use 1..512 heightmap columns per row");
            }
            var values = row.getAsJsonArray();
            c.cost(values.size());
            var weights = map[z] = new double[values.size()];
            for (int x = 0; x < values.size(); x++) {
                weights[x] = Canvas.number(values.get(x), "heightmap", 0, 1);
            }
        }
        return map;
    }

    private record Goal(double value, double limit, boolean relative) {
        double height(int top) {
            return top + (relative ? value : Math.clamp(value - top, -limit, limit));
        }
    }

    private static Goal elevation(JsonObject cfg, int firstY, String direction) {
        boolean absoluteTarget = cfg.has("targetY");
        String mode = absoluteTarget
                ? Canvas.choice(cfg, "mode", "absolute", "relative", "level")
                : Canvas.choice(cfg, "mode", "relative", "absolute", "level");
        boolean amount = cfg.has("amount");
        boolean legacy = cfg.has("height");
        if (absoluteTarget && (!mode.equals("absolute") || legacy)) {
            throw new IllegalArgumentException("targetY requires mode=absolute and cannot be combined with height");
        }
        if (amount && (!mode.equals("relative") || legacy || cfg.has("rate") || cfg.has("duration"))) {
            throw new IllegalArgumentException("amount requires mode=relative without height, rate or duration");
        }
        boolean timed = cfg.has("duration");
        double duration = Canvas.number(cfg, "duration", 1, 0, 60);
        if (duration == 0) {
            throw new IllegalArgumentException("duration must be greater than zero");
        }
        if (mode.equals("relative")) {
            if (legacy && timed) {
                throw new IllegalArgumentException(
                        "Relative height is a legacy one-shot amount and cannot use duration");
            }
            double displacement;
            if (timed) {
                displacement = Canvas.number(cfg, "rate", 8, 0, 32) * duration;
                if (direction.equals("lower")) {
                    displacement = -displacement;
                }
            } else if (amount) {
                displacement = Canvas.number(cfg, "amount", 0, -256, 256);
            } else {
                int height = Values.integer(cfg, "height", direction.equals("lower") ? -1 : 1, -256, 256);
                displacement = height * Canvas.number(cfg, "rate", 1, 0, 32);
            }
            return new Goal(displacement, 0, true);
        }
        int target;
        if (mode.equals("level")) {
            if (legacy) {
                throw new IllegalArgumentException("mode=level uses the first point's Y instead of height");
            }
            target = firstY;
        } else {
            var dimension = AtelierClient.workLevel();
            target = Values.integer(cfg, absoluteTarget ? "targetY" : "height", 1,
                    dimension.getMinBuildHeight(), dimension.getMaxBuildHeight() - 1);
        }
        double limit = timed || cfg.has("rate")
                ? Canvas.number(cfg, "rate", 8, 0, 32) * duration
                : Double.POSITIVE_INFINITY;
        return new Goal(target, limit, false);
    }

    private record Face(BlockPos start, double dx, double dz, double lengthSq, double rise, String shape) {
        double height(BlockPos flat) {
            if (lengthSq == 0 || rise == 0) {
                return start.getY();
            }
            double x = (double) flat.getX() - start.getX();
            double z = (double) flat.getZ() - start.getZ();
            double dot = x * dx + z * dz;
            double riseHere = switch (shape) {
                case "cone" -> Math.sqrt((square(x) + square(z)) / lengthSq) * rise;
                case "smooth" -> {
                    double t = Canvas.unit(dot / lengthSq);
                    yield t * t * (3 - 2 * t) * rise;
                }
                case "stairs" -> Math.round(Canvas.unit(dot / lengthSq) * 8) / 8d * rise;
                // Planes are not clamped at their reference endpoints.
                default -> dot * rise / lengthSq;
            };
            return start.getY() + riseHere;
        }
    }

    private static Face slope(JsonObject cfg, BlockPos first, BlockPos last) {
        boolean references = cfg.has("start") || cfg.has("end");
        boolean legacy = cfg.has("height");
        String shape = Canvas.choice(cfg, "shape", "plane", "cone", "linear", "smooth", "stairs");
        if (legacy && (references || shape.equals("cone"))) {
            throw new IllegalArgumentException("Slope height cannot be combined with start/end or shape=cone");
        }
        if (references && (shape.equals("smooth") || shape.equals("stairs"))) {
            throw new IllegalArgumentException("Explicit slope references require shape=plane or cone");
        }
        var start = cfg.has("start") ? reference(cfg, "start") : first;
        var end = cfg.has("end") ? reference(cfg, "end") : last;
        double dx = (double) end.getX() - start.getX();
        double dz = (double) end.getZ() - start.getZ();
        double lengthSq = square(dx) + square(dz);
        double rise = legacy ? Values.integer(cfg, "height", 1, -256, 256) : (double) end.getY() - start.getY();
        if (lengthSq == 0 && rise != 0 && !legacy) {
            throw new IllegalArgumentException("A nonhorizontal slope needs start/end with different X or Z");
        }
        return new Face(start, dx, dz, lengthSq, rise, shape);
    }

    private static BlockPos reference(JsonObject cfg, String key) {
        var p = Values.point(cfg, key);
        var dimension = AtelierClient.workLevel();
        if (Math.abs((long) p.getX()) > 30_000_000 || Math.abs((long) p.getZ()) > 30_000_000
                || p.getY() < dimension.getMinBuildHeight() || p.getY() > dimension.getMaxBuildHeight() - 1) {
            throw new IllegalArgumentException(key + " must be a world coordinate in the current dimension bounds");
        }
        return p;
    }
}
