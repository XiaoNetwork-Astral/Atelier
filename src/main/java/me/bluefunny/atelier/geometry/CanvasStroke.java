package me.bluefunny.atelier.geometry;

import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;

/** A clipped editor stroke. Keep the first visit order because random paints consume it in order. */
public final class CanvasStroke extends AbstractSet<BlockPos> {
    private final BlockBox area;
    private final IntLinkedOpenHashSet cells = new IntLinkedOpenHashSet();

    public CanvasStroke(BlockBox area, List<BlockPos> points, String brush, int radius, int height, int budget) {
        this.area = area;
        if (points.isEmpty() || points.size() > 64 || points.stream().anyMatch(p -> !area.contains(p))) {
            throw new IllegalArgumentException("Expected 1..64 points inside the workspace");
        }
        long width = (long) area.max().getX() - area.min().getX() + 1;
        long heightInBlocks = (long) area.max().getY() - area.min().getY() + 1;
        long depth = (long) area.max().getZ() - area.min().getZ() + 1;
        if (width > budget / heightInBlocks / depth) {
            throw new IllegalArgumentException("The complete brush workspace exceeds the processing budget");
        }
        var shape = NativeBrush.footprint(brush.toLowerCase(Locale.ROOT), radius, height);
        var min = shape.bounds().min();
        var max = shape.bounds().max();

        var centers = path(points);
        var visited = new BitSet();
        int visits = 0;
        int tested = 0;
        while (centers.hasNext()) {
            if (visits++ == budget) {
                throw new IllegalArgumentException("The stroke path exceeds the processing budget. "
                        + "Separate strokes would repeat shared cells and reset paint order.");
            }
            var center = centers.next();
            int key = index(center);
            if (visited.get(key)) {
                continue;
            }
            visited.set(key);

            // Visit X fastest, then Z, then Y, matching the unclipped brush.
            int x0 = Math.max(min.getX(), area.min().getX() - center.getX());
            int x1 = Math.min(max.getX(), area.max().getX() - center.getX());
            int y0 = Math.max(min.getY(), area.min().getY() - center.getY());
            int y1 = Math.min(max.getY(), area.max().getY() - center.getY());
            int z0 = Math.max(min.getZ(), area.min().getZ() - center.getZ());
            int z1 = Math.min(max.getZ(), area.max().getZ() - center.getZ());
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        if (tested++ == budget) {
                            throw new IllegalArgumentException("Brush membership exceeds the processing budget. "
                                    + "Independent strokes would reset overlap and paint order.");
                        }
                        if (shape.contains(x, y, z)) {
                            cells.add(key + index(x, y, z));
                        }
                    }
                }
            }
        }
    }

    /**
     * Walks a cell-center path in input order, returning the first point once and then one cell per boundary crossing.
     * Ties cross X, Y, then Z in either direction. Empty input yields no cells; later revisits are not filtered.
     */
    public static Iterator<BlockPos> path(List<BlockPos> points) {
        return Strokes.brushPath(points);
    }

    private int index(BlockPos pos) {
        return index(pos.getX() - area.min().getX(), pos.getY() - area.min().getY(), pos.getZ() - area.min().getZ());
    }

    private int index(int x, int y, int z) {
        return x + area.sizeX() * (z + area.sizeZ() * y);
    }

    @Override
    public boolean contains(Object value) {
        return value instanceof BlockPos pos && area.contains(pos) && cells.contains(index(pos));
    }

    @Override
    public boolean add(BlockPos pos) {
        if (!area.contains(pos)) {
            throw new IllegalArgumentException("Selection cell lies outside the brush workspace");
        }
        return cells.add(index(pos));
    }

    @Override
    public boolean remove(Object value) {
        return value instanceof BlockPos pos && area.contains(pos) && cells.remove(index(pos));
    }

    @Override
    public int size() {
        return cells.size();
    }

    @Override
    public Iterator<BlockPos> iterator() {
        var indices = cells.iterator();
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return indices.hasNext();
            }

            @Override
            public BlockPos next() {
                int id = indices.nextInt();
                int row = id / area.sizeX();
                return area.min().offset(id % area.sizeX(), row / area.sizeZ(), row % area.sizeZ());
            }

            @Override
            public void remove() {
                indices.remove();
            }
        };
    }
}
