package me.bluefunny.atelier.geometry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

public final class Shapes {
    private static final long MAX_GEOMETRY_CELLS = 2_000_000;
    private static final int MAX_PROFILE_SAMPLES = 100_000;
    private static final int CHUNK_SHIFT = 4;
    private static final int CHUNK_LAST_OFFSET = (1 << CHUNK_SHIFT) - 1;
    private static final int SMALL_BUILD_BOX_CELLS = 32;

    private record ChunkColumn(int x, int z) {
    }

    private Shapes() {
    }

    public static void line(BlockPos a, BlockPos b, int width, int height, Consumer<BlockPos> out) {
        Strokes.line(a, b, width, height, true).forEachRemaining(out);
    }

    public static void bezier(List<BlockPos> points, int width, int height, Consumer<BlockPos> out) {
        Strokes.bezier(points, width, height, true).forEachRemaining(out);
    }

    /** Translates a world-aligned section along a connected polyline or Bezier curve. */
    public static void sweep(List<BlockPos> points, List<BlockPos> section, boolean bezier, Consumer<BlockPos> sink) {
        Objects.requireNonNull(points, "points");
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(sink, "sink");
        if (points.size() < 2 || points.size() > 64) {
            throw new IllegalArgumentException("A sweep path needs between 2 and 64 points");
        }
        if (section.isEmpty() || section.size() > 256) {
            throw new IllegalArgumentException("A sweep section needs between 1 and 256 offsets");
        }

        Set<BlockPos> offsets = new LinkedHashSet<>(section);
        Set<BlockPos> centers = new LinkedHashSet<>();
        long[] visits = {0};
        Consumer<BlockPos> collect = center -> {
            ensureBudget(++visits[0], 1, 1);
            if (centers.add(center)) {
                ensureBudget(centers.size(), offsets.size(), 1);
            }
        };

        if (bezier) {
            bezier(points, 1, 1, collect);
        } else {
            for (int i = 1; i < points.size(); i++) {
                line(points.get(i - 1), points.get(i), 1, 1, collect);
            }
        }

        Set<BlockPos> result = new LinkedHashSet<>();
        for (BlockPos center : centers) {
            for (BlockPos offset : offsets) {
                long x = (long) center.getX() + offset.getX();
                long y = (long) center.getY() + offset.getY();
                long z = (long) center.getZ() + offset.getZ();
                ensureInt(x);
                ensureInt(y);
                ensureInt(z);
                result.add(new BlockPos((int) x, (int) y, (int) z));
            }
        }

        result.forEach(sink);
    }

    public static void ellipsoid(BlockPos center, int rx, int ry, int rz, int shell, boolean dome,
            Consumer<BlockPos> out) {
        Objects.requireNonNull(center, "center");
        Objects.requireNonNull(out, "out");
        if (rx < 0 || ry < 0 || rz < 0 || shell < 0) {
            throw new IllegalArgumentException("Radii and shell thickness must be non-negative");
        }

        long minX = (long) center.getX() - rx;
        long maxX = (long) center.getX() + rx;
        long minY = (long) center.getY() - ry;
        long maxY = (long) center.getY() + ry;
        long minZ = (long) center.getZ() - rz;
        long maxZ = (long) center.getZ() + rz;
        ensureInt(minX);
        ensureInt(maxX);
        ensureInt(minY);
        ensureInt(maxY);
        ensureInt(minZ);
        ensureInt(maxZ);
        if (dome) {
            minY = center.getY();
        }

        boolean hasInterior = shell > 0 && rx > shell && ry > shell && rz > shell;
        int innerX = Math.max(0, rx - shell);
        int innerY = Math.max(0, ry - shell);
        int innerZ = Math.max(0, rz - shell);
        ensureBudget((maxY - minY + 1), (maxZ - minZ + 1), 1);
        long estimatedCells = 0;
        for (long y = minY; y <= maxY; y++) {
            for (long z = minZ; z <= maxZ; z++) {
                int outerSpan = xSpan(rx, y - center.getY(), ry, z - center.getZ(), rz);
                if (outerSpan < 0) {
                    continue;
                }

                int innerSpan = hasInterior
                        ? xSpan(innerX, y - center.getY(), innerY, z - center.getZ(), innerZ)
                        : -1;
                long rowCells = innerSpan < 0 ? 2L * outerSpan + 1 : 2L * Math.max(0, outerSpan - innerSpan);
                estimatedCells += rowCells;
                if (estimatedCells > MAX_GEOMETRY_CELLS) {
                    throw new IllegalArgumentException("Ellipsoid exceeds the geometry work limit");
                }
            }
        }

        for (long y = minY; y <= maxY; y++) {
            for (long z = minZ; z <= maxZ; z++) {
                long dy = y - center.getY();
                long dz = z - center.getZ();
                int outerSpan = xSpan(rx, dy, ry, dz, rz);
                if (outerSpan < 0) {
                    continue;
                }

                int innerSpan = hasInterior ? xSpan(innerX, dy, innerY, dz, innerZ) : -1;
                long leftEnd = center.getX() - (long) Math.max(innerSpan + 1, 0);
                long rightStart = center.getX() + (long) Math.max(innerSpan + 1, 0);
                long outerLeft = center.getX() - outerSpan;
                long outerRight = center.getX() + outerSpan;
                if (innerSpan < 0) {
                    leftEnd = outerRight;
                    rightStart = outerRight + 1;
                }

                for (long x = outerLeft; x <= Math.min(outerRight, leftEnd); x++) {
                    if (inside(x - center.getX(), dy, dz, rx, ry, rz)) {
                        out.accept(new BlockPos((int) x, (int) y, (int) z));
                    }
                }

                for (long x = Math.max(outerLeft, rightStart); x <= outerRight; x++) {
                    if (inside(x - center.getX(), dy, dz, rx, ry, rz)) {
                        out.accept(new BlockPos((int) x, (int) y, (int) z));
                    }
                }
            }
        }
    }

    public static void box(BlockPos a, BlockPos b, int shell, Consumer<BlockPos> out) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        Objects.requireNonNull(out, "out");
        if (shell < 0) {
            throw new IllegalArgumentException("Shell thickness must be non-negative");
        }

        long minX = Math.min(a.getX(), b.getX());
        long minY = Math.min(a.getY(), b.getY());
        long minZ = Math.min(a.getZ(), b.getZ());
        long maxX = Math.max(a.getX(), b.getX());
        long maxY = Math.max(a.getY(), b.getY());
        long maxZ = Math.max(a.getZ(), b.getZ());
        long sizeX = maxX - minX + 1;
        long sizeY = maxY - minY + 1;
        long sizeZ = maxZ - minZ + 1;
        if (shell == 0) {
            if (cappedProduct(sizeX, sizeY, sizeZ) > MAX_GEOMETRY_CELLS) {
                throw new IllegalArgumentException("Box exceeds the geometry work limit; use a smaller tile");
            }
        } else {
            long innerX = Math.max(0, sizeX - 2L * shell);
            long innerY = Math.max(0, sizeY - 2L * shell);
            long innerZ = Math.max(0, sizeZ - 2L * shell);
            long count = cappedProduct(sizeX - innerX, sizeY, sizeZ);
            count = cappedAdd(count, cappedProduct(innerX, sizeY - innerY, sizeZ));
            count = cappedAdd(count, cappedProduct(innerX, innerY, sizeZ - innerZ));
            if (count > MAX_GEOMETRY_CELLS) {
                throw new IllegalArgumentException("Box exceeds the geometry work limit; use a smaller tile");
            }
        }

        for (long y = minY; y <= maxY; y++) {
            boolean cap = shell == 0 || y - minY < shell || maxY - y < shell;
            if (cap) {
                for (long z = minZ; z <= maxZ; z++) {
                    for (long x = minX; x <= maxX; x++) {
                        out.accept(new BlockPos((int) x, (int) y, (int) z));
                    }
                }

                continue;
            }

            long leftEnd = Math.min(maxX, minX + shell - 1L);
            long rightStart = Math.max(minX, maxX - shell + 1L);
            for (long z = minZ; z <= maxZ; z++) {
                for (long x = minX; x <= leftEnd; x++) {
                    out.accept(new BlockPos((int) x, (int) y, (int) z));
                }

                if (rightStart > leftEnd) {
                    for (long x = rightStart; x <= maxX; x++) {
                        out.accept(new BlockPos((int) x, (int) y, (int) z));
                    }
                }
            }

            long frontEnd = Math.min(maxZ, minZ + shell - 1L);
            long backStart = Math.max(minZ, maxZ - shell + 1L);
            long interiorMinX = Math.min(maxX + 1, minX + shell);
            long interiorMaxX = Math.max(minX - 1, maxX - shell);
            if (interiorMinX <= interiorMaxX) {
                for (long x = interiorMinX; x <= interiorMaxX; x++) {
                    for (long z = minZ; z <= frontEnd; z++) {
                        out.accept(new BlockPos((int) x, (int) y, (int) z));
                    }

                    if (backStart > frontEnd) {
                        for (long z = backStart; z <= maxZ; z++) {
                            out.accept(new BlockPos((int) x, (int) y, (int) z));
                        }
                    }
                }
            }
        }
    }

    /** Emits the intersection of a solid box or its original shell with an inclusive tile. */
    public static void box(BlockPos a, BlockPos b, int shell, BlockBox tile, Consumer<BlockPos> out) {
        Objects.requireNonNull(tile, "tile");
        Objects.requireNonNull(out, "out");
        var regions = boxRegions(a, b, shell, tile);
        boxCells(regions);
        emitBoxRegions(regions, out);
    }

    /** Emits large boxes one chunk at a time and groups eligible solid boxes for fast batches. */
    public static void boxForBuild(BlockPos from, BlockPos to, int shell, BlockBox tile, int directLimit,
            boolean fastBatches, Consumer<BlockPos> out) {
        var regions = boxRegions(from, to, shell, tile);
        long cells = boxCells(regions);
        boolean large = cells > directLimit;
        // Chunk-sized batches help when successive raster rows or layers return to an earlier chunk.
        boolean groupForPace = !large && fastBatches && shell == 0 && cells > SMALL_BUILD_BOX_CELLS
                && revisitsChunks(regions.getFirst());
        if (!large && !groupForPace) {
            if (tile == null) {
                box(from, to, shell, out);
            } else {
                emitBoxRegions(regions, out);
            }

            return;
        }

        // Boxes added to fast batching keep the original raster's ascending endpoints.
        boolean reverseX = large && from.getX() > to.getX();
        boolean reverseY = large && from.getY() > to.getY();
        boolean reverseZ = large && from.getZ() > to.getZ();
        var chunks = new TreeSet<>(Comparator.<ChunkColumn>comparingInt(chunk -> ordered(chunk.z, reverseZ))
                .thenComparingInt(chunk -> ordered(chunk.x, reverseX)));
        for (var region : regions) {
            int minX = region.min().getX() >> CHUNK_SHIFT;
            int minZ = region.min().getZ() >> CHUNK_SHIFT;
            int maxX = region.max().getX() >> CHUNK_SHIFT;
            int maxZ = region.max().getZ() >> CHUNK_SHIFT;

            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    chunks.add(new ChunkColumn(x, z));
                }
            }
        }

        var order = Comparator.<BlockBox>comparingInt(region -> ordered(
                reverseY ? region.max().getY() : region.min().getY(), reverseY))
                .thenComparingInt(region -> ordered(reverseZ ? region.max().getZ() : region.min().getZ(), reverseZ))
                .thenComparingInt(region -> ordered(reverseX ? region.max().getX() : region.min().getX(), reverseX));
        for (var chunk : chunks) {
            int minX = chunk.x << CHUNK_SHIFT;
            int minZ = chunk.z << CHUNK_SHIFT;
            var chunkBounds = BlockBox.of(new BlockPos(minX, Integer.MIN_VALUE, minZ),
                    new BlockPos(minX + CHUNK_LAST_OFFSET, Integer.MAX_VALUE, minZ + CHUNK_LAST_OFFSET));
            var local = new ArrayList<BlockBox>(regions.size());

            for (var region : regions) {
                var clipped = intersect(region, chunkBounds);
                if (clipped != null) {
                    local.add(clipped);
                }
            }

            local.sort(order);
            for (var region : local) {
                emitOrientedBox(region, reverseX, reverseY, reverseZ, out);
            }
        }
    }

    private static boolean revisitsChunks(BlockBox region) {
        var min = region.min();
        var max = region.max();
        boolean crossesX = (min.getX() >> CHUNK_SHIFT) != (max.getX() >> CHUNK_SHIFT);
        boolean crossesZ = (min.getZ() >> CHUNK_SHIFT) != (max.getZ() >> CHUNK_SHIFT);
        boolean repeatsAcrossRows = crossesX && min.getZ() != max.getZ();
        boolean repeatsAcrossLayers = (crossesX || crossesZ) && min.getY() != max.getY();
        return repeatsAcrossRows || repeatsAcrossLayers;
    }

    private static int ordered(int coordinate, boolean reverse) {
        return reverse ? ~coordinate : coordinate;
    }

    private static void emitOrientedBox(BlockBox region, boolean reverseX, boolean reverseY, boolean reverseZ,
            Consumer<BlockPos> out) {
        var min = region.min();
        var max = region.max();
        long startX = reverseX ? max.getX() : min.getX();
        long startY = reverseY ? max.getY() : min.getY();
        long startZ = reverseZ ? max.getZ() : min.getZ();
        int stepX = reverseX ? -1 : 1;
        int stepY = reverseY ? -1 : 1;
        int stepZ = reverseZ ? -1 : 1;

        for (long y = startY; y >= min.getY() && y <= max.getY(); y += stepY) {
            for (long z = startZ; z >= min.getZ() && z <= max.getZ(); z += stepZ) {
                for (long x = startX; x >= min.getX() && x <= max.getX(); x += stepX) {
                    out.accept(new BlockPos((int) x, (int) y, (int) z));
                }
            }
        }
    }

    /** Iterate without multiplying the side lengths. A sparse draft can address more than 2^31 cells. */
    public static Iterator<BlockPos> positions(BlockBox box) {
        return new Iterator<>() {
            private int x = box.min().getX();
            private int y = box.min().getY();
            private int z = box.min().getZ();
            private boolean finished;

            @Override
            public boolean hasNext() {
                return !finished;
            }

            @Override
            public BlockPos next() {
                if (finished) {
                    throw new NoSuchElementException();
                }

                var pos = new BlockPos(x, y, z);
                if (x < box.max().getX()) {
                    x++;
                } else if (y < box.max().getY()) {
                    x = box.min().getX();
                    y++;
                } else if (z < box.max().getZ()) {
                    x = box.min().getX();
                    y = box.min().getY();
                    z++;
                } else {
                    finished = true;
                }

                return pos;
            }
        };
    }

    public static List<BlockBox> boxRegions(BlockPos a, BlockPos b, int shell, BlockBox tile) {
        if (shell < 0) {
            throw new IllegalArgumentException("Shell thickness must be non-negative");
        }

        var outer = BlockBox.of(a, b);
        var min = outer.min();
        var max = outer.max();
        if (shell == 0 || (long) max.getX() - min.getX() < 2L * shell
                || (long) max.getY() - min.getY() < 2L * shell
                || (long) max.getZ() - min.getZ() < 2L * shell) {
            var clipped = tile == null ? outer : intersect(outer, tile);
            return clipped == null ? List.of() : List.of(clipped);
        }

        var innerMin = min.offset(shell, shell, shell);
        var innerMax = max.offset(-shell, -shell, -shell);
        // The six slabs partition the original shell. Clipping them after partitioning creates no tile caps.
        var slabs = List.of(
                BlockBox.of(min, new BlockPos(max.getX(), innerMin.getY() - 1, max.getZ())),
                BlockBox.of(new BlockPos(min.getX(), innerMax.getY() + 1, min.getZ()), max),
                BlockBox.of(new BlockPos(min.getX(), innerMin.getY(), min.getZ()),
                        new BlockPos(max.getX(), innerMax.getY(), innerMin.getZ() - 1)),
                BlockBox.of(new BlockPos(min.getX(), innerMin.getY(), innerMax.getZ() + 1),
                        new BlockPos(max.getX(), innerMax.getY(), max.getZ())),
                BlockBox.of(new BlockPos(min.getX(), innerMin.getY(), innerMin.getZ()),
                        new BlockPos(innerMin.getX() - 1, innerMax.getY(), innerMax.getZ())),
                BlockBox.of(new BlockPos(innerMax.getX() + 1, innerMin.getY(), innerMin.getZ()),
                        new BlockPos(max.getX(), innerMax.getY(), innerMax.getZ())));
        var clipped = new ArrayList<BlockBox>(6);

        for (var slab : slabs) {
            var region = tile == null ? slab : intersect(slab, tile);
            if (region != null) {
                clipped.add(region);
            }
        }

        return clipped;
    }

    private static long boxCells(List<BlockBox> regions) {
        long cells = 0;
        for (var region : regions) {
            var low = region.min();
            var high = region.max();
            cells = cappedAdd(cells, cappedProduct((long) high.getX() - low.getX() + 1,
                    (long) high.getY() - low.getY() + 1, (long) high.getZ() - low.getZ() + 1));
        }

        if (cells > MAX_GEOMETRY_CELLS) {
            throw new IllegalArgumentException("Box exceeds the geometry work limit; use a smaller tile");
        }
        return cells;
    }

    private static void emitBoxRegions(List<BlockBox> regions, Consumer<BlockPos> out) {
        for (var region : regions) {
            box(region.min(), region.max(), 0, out);
        }
    }

    private static BlockBox intersect(BlockBox first, BlockBox second) {
        var min = new BlockPos(Math.max(first.min().getX(), second.min().getX()),
                Math.max(first.min().getY(), second.min().getY()), Math.max(first.min().getZ(), second.min().getZ()));
        var max = new BlockPos(Math.min(first.max().getX(), second.max().getX()),
                Math.min(first.max().getY(), second.max().getY()), Math.min(first.max().getZ(), second.max().getZ()));
        return min.getX() <= max.getX() && min.getY() <= max.getY() && min.getZ() <= max.getZ()
                ? BlockBox.of(min, max)
                : null;
    }

    public static final double DEFAULT_REVOLUTION_TOLERANCE = 1.0;

    /** World-space voxel bounds and maximum exposed-face deviation bounds, in blocks. */
    public record RevolutionReport(BlockPos min, BlockPos max, int blocks, double maxOuterDeviation,
            BlockPos outerAt, Double maxInnerDeviation, BlockPos innerAt) {
    }

    /**
     * Revolves a profile around an axis through {@code center}. Controls are projected onto the axis and mapped to
     * their radial distances. The axial projections must be monotone. Closed end caps are included. Tolerance bounds
     * the outer face distance and the inner face depth error against the requested shell.
     */
    public static RevolutionReport revolve(BlockPos center, BlockPos axisDirection, List<BlockPos> points,
            int shell, double tolerance, Consumer<BlockPos> sink) {
        return RevolvedProfile.emit(center, axisDirection, points, shell, tolerance, sink);
    }

    /**
     * Revolves a quadratic or cubic radial profile around the vertical axis through {@code axis.x/z}. The control
     * points' horizontal distances from that axis are their radii; their Y coordinates describe the profile. A positive
     * shell is an inward Euclidean offset in the radius/Y profile, rounded to block centers. Sampling advances by at
     * most 0.75 profile blocks; voxel boundary measurements can differ by about two blocks. Y control points must be
     * monotone. Profiles are limited to 100,000 samples and 2,000,000 work/emission cells.
     */
    public static void revolve(BlockPos axis, List<BlockPos> points, int shell, Consumer<BlockPos> sink) {
        var work = vertical(axis, points, shell, null, sink);
        while (work.getAsBoolean()) {
            // Immediate builds require a complete, preflighted raster.
        }
    }

    static BooleanSupplier vertical(BlockPos axis, List<BlockPos> points, int shell, BlockBox bounds,
            Consumer<BlockPos> sink) {
        Objects.requireNonNull(axis, "axis");
        Objects.requireNonNull(points, "points");
        Objects.requireNonNull(sink, "sink");
        if (points.size() != 3 && points.size() != 4) {
            throw new IllegalArgumentException("A quadratic or cubic profile needs three or four control points");
        }
        if (shell < 0) {
            throw new IllegalArgumentException("Shell thickness must be non-negative");
        }

        double[] radii = new double[points.size()];
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        double maxRadius = 0;
        boolean increasingY = true;
        boolean decreasingY = true;
        double polygonLength = 0;

        for (int i = 0; i < points.size(); i++) {
            BlockPos point = Objects.requireNonNull(points.get(i), "control point");
            radii[i] = Math.hypot((double) point.getX() - axis.getX(), (double) point.getZ() - axis.getZ());
            maxRadius = Math.max(maxRadius, radii[i]);
            minY = Math.min(minY, point.getY());
            maxY = Math.max(maxY, point.getY());
            if (i > 0) {
                int previousY = points.get(i - 1).getY();
                increasingY &= point.getY() >= previousY;
                decreasingY &= point.getY() <= previousY;
                polygonLength += Math.hypot(radii[i] - radii[i - 1], (double) point.getY() - previousY);
            }
        }

        if (!increasingY && !decreasingY) {
            throw new IllegalArgumentException("Profile control point Y coordinates must be monotone");
        }

        long height = (long) maxY - minY + 1;
        boolean immediate = bounds == null;
        if (immediate && (height > MAX_PROFILE_SAMPLES || !Double.isFinite(polygonLength)
                || polygonLength > (MAX_PROFILE_SAMPLES - 1.0) / 4.0)) {
            throw new IllegalArgumentException("Profile exceeds the geometry work limit");
        }
        if (!immediate && (minY < bounds.min().getY() || maxY > bounds.max().getY())) {
            throw new IllegalArgumentException("Profile exceeds the available vertical range");
        }

        long radiusMargin = (long) Math.ceil(maxRadius);
        ensureInt((long) axis.getX() - radiusMargin);
        ensureInt((long) axis.getX() + radiusMargin);
        ensureInt((long) axis.getZ() - radiusMargin);
        ensureInt((long) axis.getZ() + radiusMargin);

        long sampleCount = Math.max(1, (long) Math.ceil(polygonLength * 4));
        int baseY = minY;
        double[] outer = new double[(int) height];
        Arrays.fill(outer, -1);
        double[] inner = new double[outer.length];
        if (immediate) {
            ensureBudget(height, 2 * radiusMargin + 1, 1);
            ensureBudget(height, Math.min(height, 2L * shell + 1), 1);
        }

        return new BooleanSupplier() {
            private long sample;
            private int prepared;
            private long estimated;
            private int row;
            private long dx;
            private long dz;
            private long outerSpan = -1;
            private long innerSpan;

            @Override
            public boolean getAsBoolean() {
                if (sample <= sampleCount) {
                    double t = sample++ / (double) sampleCount;
                    int index = (int) Math.round(evaluateProfileY(points, t)) - baseY;
                    outer[index] = Math.max(outer[index], evaluateProfile(radii, t));
                    return true;
                }
                if (prepared < outer.length) {
                    if (outer[prepared] < 0) {
                        throw new IllegalArgumentException("Profile sampling left an uncovered Y slice");
                    }

                    inner[prepared] = innerRadius(outer, prepared, shell);
                    if (immediate) {
                        estimated = countRevolveSlice(outer[prepared], inner[prepared], estimated);
                        if (estimated > MAX_GEOMETRY_CELLS) {
                            throw new IllegalArgumentException("Revolved shape exceeds the geometry emission limit");
                        }
                    }

                    if (++prepared == outer.length) {
                        dx = -radius();
                    }
                    return true;
                }
                if (row == outer.length) {
                    return false;
                }

                if (outerSpan < 0) {
                    outerSpan = circleSpan(outer[row], dx);
                    innerSpan = inner[row] < 0 ? -1 : strictCircleSpan(inner[row], dx);
                    dz = -outerSpan;
                }

                if (innerSpan >= 0 && dz >= -innerSpan && dz <= innerSpan) {
                    dz = innerSpan + 1;
                }
                if (dz <= outerSpan) {
                    sink.accept(new BlockPos((int) (axis.getX() + dx), baseY + row, (int) (axis.getZ() + dz)));
                }

                if (++dz > outerSpan) {
                    outerSpan = -1;
                    if (++dx > radius()) {
                        row++;
                        if (row < outer.length) {
                            dx = -radius();
                        }
                    }
                }

                return true;
            }

            private long radius() {
                return (long) Math.floor(outer[row] + 1.0e-12);
            }
        };
    }

    private static double innerRadius(double[] outer, int row, int shell) {
        if (shell == 0 || row < shell || outer.length - 1L - row < shell) {
            return -1;
        }
        double radius = Double.POSITIVE_INFINITY;
        for (int neighbor = row - shell; neighbor <= row + shell; neighbor++) {
            long dy = (long) row - neighbor;
            double remaining = (double) shell * shell - (double) dy * dy;
            radius = Math.min(radius, outer[neighbor] - Math.sqrt(remaining));
        }

        return radius;
    }

    static boolean inside(long dx, long dy, long dz, int rx, int ry, int rz) {
        return axisRatio(dx, rx) + axisRatio(dy, ry) + axisRatio(dz, rz) <= 1.0 + 1.0e-12;
    }

    private static double axisRatio(long offset, int radius) {
        if (radius == 0) {
            return offset == 0 ? 0 : Double.POSITIVE_INFINITY;
        }
        double ratio = offset / (double) radius;
        return ratio * ratio;
    }

    static int xSpan(int rx, long dy, int ry, long dz, int rz) {
        double remaining = 1.0 - axisRatio(dy, ry) - axisRatio(dz, rz);
        if (remaining < -1.0e-12) {
            return -1;
        }

        if (rx == 0) {
            return 0;
        }
        return Math.min(rx, (int) Math.floor(rx * Math.sqrt(Math.max(0, remaining + 1.0e-12))));
    }

    private static double evaluateProfile(double[] radii, double t) {
        double u = 1 - t;
        if (radii.length == 3) {
            return u * u * radii[0] + 2 * u * t * radii[1] + t * t * radii[2];
        }

        return u * u * u * radii[0] + 3 * u * u * t * radii[1]
                + 3 * u * t * t * radii[2] + t * t * t * radii[3];
    }

    private static double evaluateProfileY(List<BlockPos> points, double t) {
        double u = 1 - t;
        if (points.size() == 3) {
            return u * u * points.get(0).getY() + 2 * u * t * points.get(1).getY()
                    + t * t * points.get(2).getY();
        }

        return u * u * u * points.get(0).getY() + 3 * u * u * t * points.get(1).getY()
                + 3 * u * t * t * points.get(2).getY() + t * t * t * points.get(3).getY();
    }

    private static long countRevolveSlice(double radius, double innerRadius, long total) {
        long outerSpan = (long) Math.floor(radius + 1.0e-12);
        for (long dx = -outerSpan; dx <= outerSpan; dx++) {
            long outerZSpan = circleSpan(radius, dx);
            if (outerZSpan < 0) {
                continue;
            }

            long innerZSpan = innerRadius < 0 ? -1 : strictCircleSpan(innerRadius, dx);
            long sliceCells = innerZSpan < 0 ? 2 * outerZSpan + 1 : 2 * Math.max(0, outerZSpan - innerZSpan);
            total += sliceCells;
            if (total > MAX_GEOMETRY_CELLS) {
                return total;
            }
        }

        return total;
    }

    static long circleSpan(double radius, long dx) {
        double remaining = radius * radius - (double) dx * dx;
        if (remaining < -1.0e-9) {
            return -1;
        }

        return (long) Math.floor(Math.sqrt(Math.max(0, remaining) + 1.0e-9));
    }

    static long strictCircleSpan(double radius, long dx) {
        double remaining = radius * radius - (double) dx * dx;
        if (remaining <= 0) {
            return -1;
        }

        return (long) Math.ceil(Math.sqrt(remaining)) - 1;
    }

    static void ensureBudget(long a, long b, long c) {
        if (a <= 0 || b <= 0 || c <= 0 || a > MAX_GEOMETRY_CELLS / b
                || a * b > MAX_GEOMETRY_CELLS / c) {
            throw new IllegalArgumentException("Shape exceeds the geometry work limit");
        }
    }

    private static long cappedProduct(long a, long b, long c) {
        if (a == 0 || b == 0 || c == 0) {
            return 0;
        }
        if (a > MAX_GEOMETRY_CELLS / b || a * b > MAX_GEOMETRY_CELLS / c) {
            return MAX_GEOMETRY_CELLS + 1;
        }

        return a * b * c;
    }

    private static long cappedAdd(long a, long b) {
        return a > MAX_GEOMETRY_CELLS - b ? MAX_GEOMETRY_CELLS + 1 : a + b;
    }

    static void ensureInt(long value) {
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Shape exceeds the BlockPos coordinate range");
        }
    }
}
