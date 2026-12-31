package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.geometry.ShapeSteps;
import me.bluefunny.atelier.protocol.Values;

/** A union of spatial selectors. Boxes stay analytical and native masks use their existing rasterizers. */
final class BuildSelection {
    private static final int MAX_RASTERS = 16;
    private static final Set<String> POSITIONS = Set.of("positions");
    private static final Set<String> BOX = Set.of("shape", "from", "to");
    private static final Set<String> BRUSH = Set.of("shape", "brush", "center", "points", "radius", "height");
    private static final Set<String> NATIVE = Set.of("shape", "mask");
    private static final Set<String> MASK = Set.of("from", "to", "data");

    private final List<BlockBox> boxes = new ArrayList<>();
    private final ShapePages<Boolean> cells = new ShapePages<>();
    private BlockBox cellBounds;
    private int rasters;
    private int visits;

    void add(JsonObject selector, Consumer<Supplier<BooleanSupplier>> schedule) {
        if (selector.has("positions")) {
            requireFields(selector, POSITIONS);
            var points = selector.get("positions");
            if (!points.isJsonArray() || points.getAsJsonArray().isEmpty()) {
                throw new IllegalArgumentException("A positions selector needs a non-empty array of points");
            }

            if (schedule == null) {
                for (var point : points.getAsJsonArray()) {
                    addImmediate(Values.point(point, "positions"));
                }
                return;
            }

            schedule.accept(() -> {
                var input = points.getAsJsonArray().iterator();
                return () -> {
                    if (!input.hasNext()) {
                        return false;
                    }
                    add(Values.point(input.next(), "positions"));
                    return true;
                };
            });
            return;
        }

        var shape = Values.text(selector, "shape", "box");
        switch (shape) {
            case "box" -> {
                requireFields(selector, BOX);
                boxes.add(Values.box(selector));
                return;
            }
            case "brush" -> requireFields(selector, BRUSH);
            case "native" -> {
                requireFields(selector, NATIVE);
                if (!selector.has("mask") || !selector.get("mask").isJsonObject()) {
                    throw new IllegalArgumentException("A native selection requires a mask");
                }
                requireFields(selector.getAsJsonObject("mask"), MASK);
            }
            default -> throw new IllegalArgumentException("Unknown selection shape: " + shape);
        }
        if (++rasters > MAX_RASTERS) {
            throw new IllegalArgumentException("Use at most " + MAX_RASTERS + " rasterized shapes in one selection");
        }
        if (schedule != null) {
            schedule.accept(() -> ShapeSteps.plan(selector, this::add, null));
        } else if (shape.equals("brush")) {
            NativeBrush.emit(selector, this::addImmediate);
        } else {
            ShapeMask.emit(selector.getAsJsonObject("mask"), this::addImmediate);
        }
    }

    boolean isEmpty() {
        return boxes.isEmpty() && cellBounds == null;
    }

    private static void requireFields(JsonObject selector, Set<String> fields) {
        for (var key : selector.keySet()) {
            if (!fields.contains(key)) {
                throw new IllegalArgumentException("Unsupported spatial selection field: " + key);
            }
        }
    }

    boolean contains(BlockPos pos) {
        if (cells.contains(pos, true)) {
            return true;
        }
        for (var box : boxes) {
            if (box.contains(pos)) {
                return true;
            }
        }

        return false;
    }

    boolean intersectsColumn(int x, long minY, long maxY, int z) {
        for (var box : boxes) {
            if (intersectsColumn(box, x, minY, maxY, z)) {
                return true;
            }
        }

        if (cellBounds == null || !intersectsColumn(cellBounds, x, minY, maxY, z)) {
            return false;
        }
        var pos = new BlockPos.MutableBlockPos();
        for (long y = Math.max(minY, cellBounds.min().getY()); y <= Math.min(maxY, cellBounds.max().getY()); y++) {
            if (cells.contains(pos.set(x, (int) y, z), true)) {
                return true;
            }
        }

        return false;
    }

    private static boolean intersectsColumn(BlockBox box, int x, long minY, long maxY, int z) {
        return x >= box.min().getX() && x <= box.max().getX() && z >= box.min().getZ() && z <= box.max().getZ()
                && minY <= box.max().getY() && maxY >= box.min().getY();
    }

    private void addImmediate(BlockPos pos) {
        if (++visits > BuildPlan.MAX_TARGETS) {
            throw new IllegalArgumentException("Selection exceeds " + BuildPlan.MAX_TARGETS + " rasterized positions");
        }
        add(pos);
    }

    private void add(BlockPos pos) {
        cells.add(true, pos);
        if (cellBounds == null || !cellBounds.contains(pos)) {
            cellBounds = cellBounds == null ? BlockBox.of(pos) : cellBounds.include(pos);
        }
    }
}
