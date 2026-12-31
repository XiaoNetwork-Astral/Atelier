package me.bluefunny.atelier.geometry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.brush_shapes.CapsuleBrushShape;
import com.moulberry.axiom.brush_shapes.ConeBrushShape;
import com.moulberry.axiom.brush_shapes.CubeBrushShape;
import com.moulberry.axiom.brush_shapes.CylinderBrushShape;
import com.moulberry.axiom.brush_shapes.FlatDiskBrushShape;
import com.moulberry.axiom.brush_shapes.OctahedronBrushShape;
import com.moulberry.axiom.brush_shapes.SphereBrushShape;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

/** Emits explicit brush cells without using Axiom's editor or player state. */
public final class NativeBrush {
    private static final int MAX_RADIUS = 128;
    private static final int MAX_HEIGHT = 128;
    private static final int MAX_PATH_POINTS = 64;
    private static final int MAX_PATH_CENTERS = 32_768;
    private static final int MAX_EMITTED_BLOCKS = 32_768;
    private static final long MAX_CANDIDATE_CELLS = 2_000_000;

    private NativeBrush() {
    }

    /**
     * Emits one native brush around center or along a connected points path. The optional height defaults to radius;
     * Axiom treats it as a vertical half-height. This synchronous entry point stages a bounded result before emitting.
     */
    public static void emit(JsonObject part, Consumer<BlockPos> sink) {
        Objects.requireNonNull(part, "part");
        Objects.requireNonNull(sink, "sink");

        String name = Values.required(part, "brush").toLowerCase(Locale.ROOT);
        if (!part.has("radius")) {
            throw new IllegalArgumentException("A brush radius is required");
        }
        int radius = Values.integer(part, "radius", 0, 0, MAX_RADIUS);
        int height = Values.integer(part, "height", radius, 0, MAX_HEIGHT);
        var shape = footprint(name, radius, height);
        var centers = centers(part);
        var min = shape.bounds().min();
        var max = shape.bounds().max();

        long sizeX = (long) max.getX() - min.getX() + 1;
        long sizeY = (long) max.getY() - min.getY() + 1;
        long sizeZ = (long) max.getZ() - min.getZ() + 1;
        long workPerCenter = sizeX * sizeY * sizeZ;
        if (workPerCenter <= 0 || workPerCenter > MAX_CANDIDATE_CELLS
                || workPerCenter > MAX_CANDIDATE_CELLS / centers.size()) {
            throw new IllegalArgumentException("Synchronous brush needs more than " + MAX_CANDIDATE_CELLS
                    + " candidate checks; use a scheduled build for larger strokes");
        }

        Set<BlockPos> emitted = new LinkedHashSet<>();
        for (BlockPos center : centers) {
            ensureCoordinate((long) center.getX() + min.getX());
            ensureCoordinate((long) center.getX() + max.getX());
            ensureCoordinate((long) center.getY() + min.getY());
            ensureCoordinate((long) center.getY() + max.getY());
            ensureCoordinate((long) center.getZ() + min.getZ());
            ensureCoordinate((long) center.getZ() + max.getZ());

            for (int y = min.getY(); y <= max.getY(); y++) {
                for (int z = min.getZ(); z <= max.getZ(); z++) {
                    for (int x = min.getX(); x <= max.getX(); x++) {
                        if (shape.contains(x, y, z)) {
                            emitted.add(center.offset(x, y, z));
                            if (emitted.size() > MAX_EMITTED_BLOCKS) {
                                throw new IllegalArgumentException("Synchronous brush output exceeds "
                                        + MAX_EMITTED_BLOCKS + " distinct blocks; use a scheduled build");
                            }
                        }
                    }
                }
            }
        }

        emitted.forEach(sink);
    }

    private static boolean overflows(String name, int radius, int height) {
        long squared = (long) radius * radius;
        return switch (name) {
            case "sphere" -> squared > Integer.MAX_VALUE / 3;
            case "capsule" -> squared > Integer.MAX_VALUE / 3 || (long) height + radius > 46_340;
            case "cylinder" -> squared + radius > Integer.MAX_VALUE || height > 46_340
                    || height == 0 && squared > Integer.MAX_VALUE / 2;
            case "disk", "cone" -> squared > Integer.MAX_VALUE / 2;
            case "cube" -> squared > Integer.MAX_VALUE;
            case "octahedron" -> radius > Integer.MAX_VALUE / 3;
            default -> false;
        };
    }

    public static BrushShape create(String name, int radius, int height) {
        if (radius < 0 || height < 0) {
            throw new IllegalArgumentException("Brush radius and half-height must be non-negative");
        }
        if (overflows(name, radius, height)) {
            throw new IllegalArgumentException("Brush dimensions overflow Axiom's geometry arithmetic; "
                    + "splitting the same brush cannot preserve its boundary");
        }

        return switch (name) {
            case "sphere" -> SphereBrushShape.create(radius);
            case "cube" -> CubeBrushShape.create(radius);
            case "cylinder" -> CylinderBrushShape.create(radius, height);
            case "cone" -> ConeBrushShape.create(radius, height, 0.0f, ConeBrushShape.CONE_DIRECTION_BOTH);
            case "capsule" -> CapsuleBrushShape.create(radius, height);
            case "disk" -> FlatDiskBrushShape.create(radius);
            case "octahedron" -> OctahedronBrushShape.create(radius);
            default -> throw new IllegalArgumentException("Unknown brush: " + name);
        };
    }

    static Footprint footprint(String name, int radius, int height) {
        if (name.equals("cuboid")) {
            if (radius < 0 || height < 0) {
                throw new IllegalArgumentException("Brush radius and half-height must be non-negative");
            }
            var bounds = BlockBox.of(new BlockPos(-radius, -height, -radius), new BlockPos(radius, height, radius));
            return new Footprint(bounds, (x, y, z) -> x >= -radius && x <= radius && y >= -height && y <= height
                    && z >= -radius && z <= radius);
        }
        var shape = create(name, radius, height);
        var box = shape.boundingBox();
        if (box.pos1() == null || box.pos2() == null) {
            throw new IllegalArgumentException("The brush has no finite boundary");
        }
        return new Footprint(BlockBox.of(box.pos1(), box.pos2()), shape::isInsideShape);
    }

    record Footprint(BlockBox bounds, Membership membership) {
        boolean contains(int x, int y, int z) {
            return membership.contains(x, y, z);
        }
    }

    @FunctionalInterface
    private interface Membership {
        boolean contains(int x, int y, int z);
    }

    private static Collection<BlockPos> centers(JsonObject part) {
        boolean hasCenter = part.has("center");
        boolean hasPoints = part.has("points");
        if (hasCenter == hasPoints) {
            throw new IllegalArgumentException("Provide either center or points");
        }
        if (hasCenter) {
            return List.of(Values.point(part, "center"));
        }

        JsonElement value = part.get("points");
        if (value == null || !value.isJsonArray()) {
            throw new IllegalArgumentException("Expected points as a path of [x,y,z] coordinates");
        }
        JsonArray array = value.getAsJsonArray();
        if (array.size() == 0 || array.size() > MAX_PATH_POINTS) {
            throw new IllegalArgumentException("A brush path needs between 1 and " + MAX_PATH_POINTS + " points");
        }

        List<BlockPos> points = new ArrayList<>(array.size());
        for (JsonElement point : array) {
            points.add(Values.point(point, "points"));
        }

        Set<BlockPos> path = new LinkedHashSet<>();
        var samples = CanvasStroke.path(points);
        for (long visits = 0; samples.hasNext(); visits++) {
            if (visits == MAX_CANDIDATE_CELLS) {
                throw new IllegalArgumentException("Synchronous brush path exceeds " + MAX_CANDIDATE_CELLS
                        + " path visits; use a scheduled build");
            }
            path.add(samples.next());
            if (path.size() > MAX_PATH_CENTERS) {
                throw new IllegalArgumentException("Synchronous brush path exceeds " + MAX_PATH_CENTERS
                        + " distinct centers; use a scheduled build");
            }
        }

        return path;
    }

    private static void ensureCoordinate(long coordinate) {
        if (coordinate < Integer.MIN_VALUE || coordinate > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Brush exceeds the BlockPos coordinate range");
        }
    }
}
