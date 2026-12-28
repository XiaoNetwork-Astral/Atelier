package me.bluefunny.atelier.geometry;

import java.util.ArrayList;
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
import com.moulberry.axiom.utils.Box;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

/** Emits explicit brush cells without using Axiom's editor or player state. */
public final class NativeBrush {
    static final int MAX_RADIUS = 128;
    private static final int MAX_HEIGHT = 128;
    private static final int MAX_PATH_POINTS = 64;
    private static final int MAX_PATH_CENTERS = 32_768;
    private static final int MAX_EMITTED_BLOCKS = 32_768;
    private static final long MAX_CANDIDATE_CELLS = 2_000_000;

    private NativeBrush() {
    }

    /**
     * Emits one native brush around center or along a connected points path. The optional height defaults to radius;
     * Axiom treats it as a vertical half-height.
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
        BrushShape shape = create(name, radius, height);
        List<BlockPos> centers = centers(part);
        Box bounds = shape.boundingBox();
        BlockPos min = bounds.pos1();
        BlockPos max = bounds.pos2();
        if (min == null || max == null) {
            throw new IllegalStateException("Axiom brush returned an unbounded shape");
        }

        long sizeX = (long) max.getX() - min.getX() + 1;
        long sizeY = (long) max.getY() - min.getY() + 1;
        long sizeZ = (long) max.getZ() - min.getZ() + 1;
        long workPerCenter = sizeX * sizeY * sizeZ;
        if (workPerCenter <= 0 || workPerCenter > MAX_CANDIDATE_CELLS
                || workPerCenter > MAX_CANDIDATE_CELLS / centers.size()) {
            throw new IllegalArgumentException("Brush exceeds the geometry work limit");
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
                        if (shape.isInsideShape(x, y, z)) {
                            emitted.add(center.offset(x, y, z));
                            if (emitted.size() > MAX_EMITTED_BLOCKS) {
                                throw new IllegalArgumentException("Brush emits too many blocks");
                            }
                        }
                    }
                }
            }
        }

        emitted.forEach(sink);
    }

    /** Runs a representative sample to probe native brush linkage and membership behavior. */
    public static void verify() {
        JsonObject sample = new JsonObject();
        sample.addProperty("brush", "sphere");
        sample.addProperty("radius", 1);
        JsonArray center = new JsonArray(3);
        center.add(0);
        center.add(0);
        center.add(0);
        sample.add("center", center);

        Set<BlockPos> cells = new LinkedHashSet<>();
        emit(sample, cells::add);
        if (cells.size() != 19 || !cells.contains(BlockPos.ZERO) || !cells.contains(new BlockPos(1, 1, 0))
                || cells.contains(new BlockPos(1, 1, 1))) {
            throw new IllegalStateException("Axiom sphere brush self-check failed");
        }
    }

    static boolean overflows(String name, int radius, int height) {
        long squared = (long) radius * radius;
        return switch (name) {
            case "sphere" -> squared > Integer.MAX_VALUE / 3;
            case "capsule" -> squared > Integer.MAX_VALUE / 3 || (long) height + radius > 46_340;
            case "cylinder" -> squared + radius > Integer.MAX_VALUE || height > 46_340
                    || height == 0 && squared > Integer.MAX_VALUE / 2;
            case "disk" -> squared > Integer.MAX_VALUE / 2;
            case "octahedron" -> radius > Integer.MAX_VALUE / 3;
            default -> false;
        };
    }

    public static BrushShape create(String name, int radius, int height) {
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

    private static List<BlockPos> centers(JsonObject part) {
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
        if (array.size() < 2 || array.size() > MAX_PATH_POINTS) {
            throw new IllegalArgumentException("A brush path needs between 2 and " + MAX_PATH_POINTS + " points");
        }

        List<BlockPos> points = new ArrayList<>(array.size());
        for (JsonElement point : array) {
            points.add(Values.point(point, "points"));
        }

        Set<BlockPos> path = new LinkedHashSet<>();
        long[] visits = {0};
        for (int i = 1; i < points.size(); i++) {
            Shapes.line(points.get(i - 1), points.get(i), 1, 1, position -> {
                if (++visits[0] > MAX_CANDIDATE_CELLS || path.add(position) && path.size() > MAX_PATH_CENTERS) {
                    throw new IllegalArgumentException("Brush path exceeds the geometry work limit");
                }
            });
        }

        return List.copyOf(path);
    }

    private static void ensureCoordinate(long coordinate) {
        if (coordinate < Integer.MIN_VALUE || coordinate > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Brush exceeds the BlockPos coordinate range");
        }
    }
}
