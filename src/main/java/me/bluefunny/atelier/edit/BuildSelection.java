package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.protocol.Values;

/** A union of spatial selectors. Boxes stay analytical and native masks use their existing rasterizers. */
final class BuildSelection {
    private static final int MAX_RASTERS = 16;

    private final List<BlockBox> boxes = new ArrayList<>();
    private final Set<BlockPos> cells = new HashSet<>();
    private BlockBox cellBounds;
    private int rasters;
    private int visits;

    void add(JsonObject selector) {
        if (selector.has("positions")) {
            var points = selector.get("positions");
            if (selector.has("from") || selector.has("to") || selector.has("shape")
                    || !points.isJsonArray() || points.getAsJsonArray().isEmpty()) {
                throw new IllegalArgumentException("A positions selector needs a non-empty array of points");
            }

            for (var point : points.getAsJsonArray()) {
                add(Values.point(point, "positions"));
            }
            return;
        }

        var shape = Values.text(selector, "shape", "box");
        if (shape.equals("box")) {
            boxes.add(Values.box(selector));
            return;
        }
        if (++rasters > MAX_RASTERS) {
            throw new IllegalArgumentException("Use at most " + MAX_RASTERS + " rasterized shapes in one selection");
        }

        switch (shape) {
            case "brush" -> NativeBrush.emit(selector, this::add);
            case "native" -> {
                if (!selector.has("mask") || !selector.get("mask").isJsonObject()) {
                    throw new IllegalArgumentException("A native selection requires a mask");
                }

                ShapeMask.emit(selector.getAsJsonObject("mask"), this::add);
            }
            default -> throw new IllegalArgumentException("Unknown selection shape: " + shape);
        }
    }

    boolean contains(BlockPos pos) {
        if (cells.contains(pos)) {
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
            if (cells.contains(pos.set(x, (int) y, z))) {
                return true;
            }
        }

        return false;
    }

    private static boolean intersectsColumn(BlockBox box, int x, long minY, long maxY, int z) {
        return x >= box.min().getX() && x <= box.max().getX() && z >= box.min().getZ() && z <= box.max().getZ()
                && minY <= box.max().getY() && maxY >= box.min().getY();
    }

    private void add(BlockPos pos) {
        if (++visits > BuildPlan.MAX_TARGETS) {
            throw new IllegalArgumentException("Selection exceeds " + BuildPlan.MAX_TARGETS + " rasterized positions");
        }
        pos = pos.immutable();
        cells.add(pos);
        if (cellBounds == null || !cellBounds.contains(pos)) {
            cellBounds = cellBounds == null ? BlockBox.of(pos) : cellBounds.include(pos);
        }
    }
}
