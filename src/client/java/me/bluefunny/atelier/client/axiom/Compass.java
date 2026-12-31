package me.bluefunny.atelier.client.axiom;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;

import me.bluefunny.atelier.protocol.Values;

final class Compass {
    private static final int MAX_RADIUS = 4096;
    private static final int PAGE_SIZE = 64;

    private Compass() {
    }

    static JsonObject measure(JsonObject cfg, BlockBox area) {
        for (String key : cfg.keySet()) {
            switch (key) {
                case "mode", "points", "direction", "offset" -> {
                }
                default -> throw new IllegalArgumentException("Unknown compass parameter: " + key);
            }
        }
        if (!Values.text(cfg, "mode", "").equals("compass")) {
            throw new IllegalArgumentException("Expected mode=compass");
        }
        if (!(cfg.get("points") instanceof JsonArray points) || points.size() != 2) {
            throw new IllegalArgumentException("Provide exactly two compass points: [center,radiusPoint]");
        }
        var center = Values.point(points.get(0), "center");
        var radiusPoint = Values.point(points.get(1), "radiusPoint");
        var direction = Direction.byName(Values.required(cfg, "direction"));
        if (direction == null) {
            throw new IllegalArgumentException("Unknown direction");
        }
        var axis = direction.getAxis();
        int offset = Values.integer(cfg, "offset", 0, 0, Integer.MAX_VALUE);

        long dx = (long) radiusPoint.getX() - center.getX();
        long dy = (long) radiusPoint.getY() - center.getY();
        long dz = (long) radiusPoint.getZ() - center.getZ();
        // Project the second point onto the plane of the first hit face.
        int radius = (int) (Math.hypot(axis == Axis.X ? dy : dx, axis == Axis.Z ? dy : dz) + 0.35);
        if (radius > MAX_RADIUS) {
            throw new IllegalArgumentException("Compass radius exceeds " + MAX_RADIUS + " blocks");
        }
        if (area != null && !area.contains(radiusPoint)) {
            throw new IllegalArgumentException("Include radiusPoint in from/to");
        }
        checkExtent(center, axis, radius, area);

        var page = new Page(center, axis, offset);
        // Walk one octant using the integer midpoint rule; reflect it without retaining prior cells.
        int x = radius;
        int y = 0;
        int error = 1 - radius;
        while (y <= x) {
            page.reflect(x, y);
            y++;
            if (error < 0) {
                error += 2 * y + 1;
            } else {
                x--;
                error += 2 * (y - x) + 1;
            }
        }
        if (offset > page.count) {
            throw new IllegalArgumentException("Compass offset exceeds perimeterBlocks (" + page.count + ")");
        }

        var result = new JsonObject();
        result.addProperty("mode", "compass");
        result.add("center", Values.point(center));
        result.addProperty("unit", "block");
        result.addProperty("radius", radius);
        result.addProperty("perimeterBlocks", page.count);
        result.add("perimeter", page.cells);
        int end = offset + page.cells.size();
        if (end < page.count) {
            result.addProperty("nextOffset", end);
        }
        return result;
    }

    private static void checkExtent(BlockPos center, Axis axis, int radius, BlockBox area) {
        var min = area == null ? null : area.min();
        var max = area == null ? null : area.max();
        // The rim contains all four cardinal extrema, so this checks the entire raster before emitting it.
        if (!fits(center.getX(), axis == Axis.X ? 0 : radius,
                min == null ? Integer.MIN_VALUE : min.getX(), max == null ? Integer.MAX_VALUE : max.getX())
                || !fits(center.getY(), axis == Axis.Y ? 0 : radius,
                        min == null ? Integer.MIN_VALUE : min.getY(), max == null ? Integer.MAX_VALUE : max.getY())
                || !fits(center.getZ(), axis == Axis.Z ? 0 : radius,
                        min == null ? Integer.MIN_VALUE : min.getZ(), max == null ? Integer.MAX_VALUE : max.getZ())) {
            throw new IllegalArgumentException(area == null
                    ? "Compass exceeds the coordinate range"
                    : "Include the entire compass in from/to");
        }
    }

    private static boolean fits(int center, int radius, int min, int max) {
        return (long) center - radius >= min && (long) center + radius <= max;
    }

    private static final class Page {
        private final BlockPos center;
        private final Axis axis;
        private final int offset;
        private final JsonArray cells = new JsonArray(PAGE_SIZE);
        private int count;

        Page(BlockPos center, Axis axis, int offset) {
            this.center = center;
            this.axis = axis;
            this.offset = offset;
        }

        void reflect(int x, int y) {
            if (y == 0) {
                add(x, 0);
                if (x != 0) {
                    add(0, x);
                    add(-x, 0);
                    add(0, -x);
                }
                return;
            }
            add(x, y);
            add(-x, y);
            add(-x, -y);
            add(x, -y);
            if (x != y) {
                add(y, x);
                add(-y, x);
                add(-y, -x);
                add(y, -x);
            }
        }

        private void add(int u, int v) {
            if (count++ >= offset && cells.size() < PAGE_SIZE) {
                cells.add(Values.point(switch (axis) {
                    case X -> center.offset(0, u, v);
                    case Y -> center.offset(u, 0, v);
                    case Z -> center.offset(u, v, 0);
                }));
            }
        }
    }
}
