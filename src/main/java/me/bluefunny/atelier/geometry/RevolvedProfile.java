package me.bluefunny.atelier.geometry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

final class RevolvedProfile {
    private static final int MAX_CELLS = 2_000_000;
    private static final long MAX_DISTANCE_TESTS = 40_000_000;
    private static final int MAX_SEGMENTS = 4096;
    private static final double PROFILE_ERROR = 1.0 / 4096;
    private static final double ROUNDING_MARGIN = 0.00001;
    private static final double MAX_DISTANCE_ERROR = 2 * PROFILE_ERROR + ROUNDING_MARGIN;
    private static final double HALF_BLOCK_DIAGONAL = Math.sqrt(0.75);
    private static final int FACE_REFINEMENTS = 4;
    private static final byte MATERIAL = 1;
    private static final byte CAVITY = 2;
    private static final Direction[] FACES = Direction.values();

    private RevolvedProfile() {
    }

    static Shapes.RevolutionReport emit(BlockPos center, BlockPos axis, List<BlockPos> points, int shell,
            double tolerance, Consumer<BlockPos> sink) {
        Objects.requireNonNull(center, "center");
        Objects.requireNonNull(axis, "axisDirection");
        Objects.requireNonNull(points, "points");
        Objects.requireNonNull(sink, "sink");
        if (points.size() != 3 && points.size() != 4) {
            throw new IllegalArgumentException("A quadratic or cubic profile needs three or four control points");
        }
        if (shell < 0 || tolerance < 0 || !Double.isFinite(tolerance)) {
            throw new IllegalArgumentException("Shell and tolerance must be finite and non-negative");
        }

        var frame = Frame.along(center, axis);
        List<Point> controls = new ArrayList<>(points.size());
        for (var point : points) {
            controls.add(frame.projectControl(point, axis));
        }

        if (controls.getFirst().axial > controls.getLast().axial) {
            Collections.reverse(controls);
        }
        for (int i = 1; i < controls.size(); i++) {
            if (controls.get(i).axial < controls.get(i - 1).axial) {
                throw new IllegalArgumentException("Profile control projections along axisDirection must be monotone");
            }
        }

        if (controls.getLast().axial <= controls.getFirst().axial
                || controls.stream().allMatch(point -> point.radius <= ROUNDING_MARGIN)) {
            throw new IllegalArgumentException("Revolution requires a profile with axial length and positive radius");
        }

        Grid grid = frame.bounds(controls);
        var polyline = new ArrayList<Point>();
        polyline.add(controls.getFirst());
        flatten(controls.toArray(Point[]::new), polyline);
        var profile = new DistanceProfile(frame, polyline);
        if (grid.cells() > MAX_DISTANCE_TESTS / profile.testsPerQuery()) {
            throw new IllegalArgumentException("Revolved profile and raster bounds exceed the distance-test limit of "
                    + MAX_DISTANCE_TESTS);
        }

        var raster = new Raster(grid, new byte[grid.cells()]);
        for (int y = grid.minY; y <= grid.maxY; y++) {
            for (int z = grid.minZ; z <= grid.maxZ; z++) {
                for (int x = grid.minX; x <= grid.maxX; x++) {
                    double depth = profile.depth(x, y, z);
                    if (depth >= -ROUNDING_MARGIN) {
                        raster.cells[grid.index(x, y, z)] = shell == 0 || depth <= shell + ROUNDING_MARGIN
                                ? MATERIAL
                                : CAVITY;
                    }
                }
            }
        }

        var outer = new Deviation();
        var inner = new Deviation();
        int count = 0;
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        for (int y = grid.minY; y <= grid.maxY; y++) {
            for (int z = grid.minZ; z <= grid.maxZ; z++) {
                for (int x = grid.minX; x <= grid.maxX; x++) {
                    if (raster.cell(x, y, z) != MATERIAL) {
                        continue;
                    }

                    count++;
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    minZ = Math.min(minZ, z);
                    maxX = Math.max(maxX, x);
                    maxY = Math.max(maxY, y);
                    maxZ = Math.max(maxZ, z);
                    checkFaces(profile, raster, x, y, z, shell, tolerance, outer, inner);
                }
            }
        }

        if (count == 0) {
            throw new IllegalArgumentException("The revolution contains no block centers in its requested shell");
        }
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    if (raster.cell(x, y, z) == MATERIAL) {
                        sink.accept(new BlockPos(x, y, z));
                    }
                }
            }
        }

        return new Shapes.RevolutionReport(new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ), count,
                outer.bound, outer.pos, inner.pos == null ? null : inner.bound, inner.pos);
    }

    private static void flatten(Point[] controls, List<Point> out) {
        Point start = controls[0];
        Point end = controls[controls.length - 1];
        double error = 0;
        // The convex hull of the control differences bounds the curve-to-chord error at matching parameters.
        for (int i = 1; i < controls.length - 1; i++) {
            double t = (double) i / (controls.length - 1);
            double axial = start.axial + t * (end.axial - start.axial);
            double radius = start.radius + t * (end.radius - start.radius);
            error = Math.max(error, Math.hypot(controls[i].axial - axial, controls[i].radius - radius));
        }

        if (error <= PROFILE_ERROR) {
            if (out.size() > MAX_SEGMENTS) {
                throw new IllegalArgumentException("Profile needs more than " + MAX_SEGMENTS + " curve segments");
            }
            out.add(end);
            return;
        }

        Point[] left = new Point[controls.length];
        Point[] right = new Point[controls.length];
        Point[] work = controls.clone();
        left[0] = start;
        right[controls.length - 1] = end;
        for (int level = 1; level < controls.length; level++) {
            for (int i = 0; i < controls.length - level; i++) {
                work[i] = new Point((work[i].axial + work[i + 1].axial) / 2,
                        (work[i].radius + work[i + 1].radius) / 2);
            }

            left[level] = work[0];
            right[controls.length - 1 - level] = work[controls.length - 1 - level];
        }
        flatten(left, out);
        flatten(right, out);
    }

    private static void checkFaces(DistanceProfile profile, Raster raster, int x, int y, int z,
            int shell, double tolerance, Deviation outer, Deviation inner) {
        for (Direction face : FACES) {
            int dx = face.getStepX();
            int dy = face.getStepY();
            int dz = face.getStepZ();
            byte neighbor = raster.cell(x + dx, y + dy, z + dz);
            if (neighbor == MATERIAL) {
                continue;
            }

            boolean cavity = neighbor == CAVITY;
            double level = cavity ? shell : 0;
            double faceX = x + 0.5 * dx;
            double faceY = y + 0.5 * dy;
            double faceZ = z + 0.5 * dz;
            double error = Math.abs(profile.depth(faceX, faceY, faceZ) - level);
            // The neighboring centers straddle the raster threshold. Every point of their shared face is
            // within half a block diagonal of the crossing, even when the profile cuts a face corner.
            double upper = Math.min(error + Math.sqrt(0.5), HALF_BLOCK_DIAGONAL + ROUNDING_MARGIN)
                    + MAX_DISTANCE_ERROR;
            if (upper > tolerance) {
                int u = dx == 0 ? 0 : 1;
                int v = dz == 0 ? 2 : 1;
                upper = measureFace(profile, faceX, faceY, faceZ, u, v, 0.5, level, tolerance, FACE_REFINEMENTS);
            }

            (cavity ? inner : outer).accept(upper, x, y, z);
        }
    }

    private static double measureFace(DistanceProfile profile, double x, double y, double z, int u, int v,
            double halfSide, double level, double tolerance, int refinements) {
        double deviation = Math.abs(profile.depth(x, y, z) - level);
        double low = Math.max(0, deviation - MAX_DISTANCE_ERROR);
        double high = deviation + MAX_DISTANCE_ERROR + Math.sqrt(2) * halfSide;
        if (high <= tolerance) {
            return high;
        }

        if (low > tolerance || refinements == 0) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "Revolution %s face at (%.4f, %.4f, %.4f): %s %.6f blocks against tolerance %.6f",
                    level == 0 ? "outer" : "inner", x, y, z,
                    low > tolerance ? "deviation is at least" : "could not certify deviation, upper bound is",
                    low > tolerance ? low : high, tolerance));
        }

        double measured = 0;
        double quarterSide = halfSide / 2;
        for (int a = -1; a <= 1; a += 2) {
            for (int b = -1; b <= 1; b += 2) {
                double offsetX = u == 0 ? a * quarterSide : 0;
                double offsetY = (u == 1 ? a : v == 1 ? b : 0) * quarterSide;
                double offsetZ = v == 2 ? b * quarterSide : 0;
                measured = Math.max(measured, measureFace(profile, x + offsetX, y + offsetY, z + offsetZ,
                        u, v, quarterSide, level, tolerance, refinements - 1));
            }
        }

        return measured;
    }

    private record Point(double axial, double radius) {
    }

    private record Frame(BlockPos center, double x, double y, double z, double signedLength) {
        static Frame along(BlockPos center, BlockPos axis) {
            double x = axis.getX();
            double y = axis.getY();
            double z = axis.getZ();
            double length = Math.hypot(Math.hypot(x, y), z);
            if (length == 0) {
                throw new IllegalArgumentException("axisDirection must be non-zero");
            }
            // The same axis expressed with the opposite sign must have the same raster ordering and thresholds.
            double signedLength = Math.copySign(length, x != 0 ? x : y != 0 ? y : z);
            return new Frame(center, x / signedLength, y / signedLength, z / signedLength, signedLength);
        }

        Point projectControl(BlockPos point, BlockPos axis) {
            long dx = (long) point.getX() - center.getX();
            long dy = (long) point.getY() - center.getY();
            long dz = (long) point.getZ() - center.getZ();
            // Equal integer dot products describe controls in the same cross-section even on an oblique axis.
            double axial = BigInteger.valueOf(dx * axis.getX()).add(BigInteger.valueOf(dy * axis.getY()))
                    .add(BigInteger.valueOf(dz * axis.getZ())).doubleValue() / signedLength;
            return new Point(axial, radialDistance(dx, dy, dz));
        }

        Point project(double px, double py, double pz) {
            double dx = px - center.getX();
            double dy = py - center.getY();
            double dz = pz - center.getZ();
            double axial = dx * x + dy * y + dz * z;
            return new Point(axial, radialDistance(dx, dy, dz));
        }

        private double radialDistance(double dx, double dy, double dz) {
            return Math.hypot(Math.hypot(dy * z - dz * y, dz * x - dx * z), dx * y - dy * x);
        }

        Grid bounds(List<Point> controls) {
            return new Grid(limit(controls, center.getX(), x, false), limit(controls, center.getY(), y, false),
                    limit(controls, center.getZ(), z, false), limit(controls, center.getX(), x, true),
                    limit(controls, center.getY(), y, true), limit(controls, center.getZ(), z, true));
        }

        private static int limit(List<Point> controls, int origin, double direction, boolean upper) {
            double bound = upper ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            double radialProjection = Math.sqrt(Math.max(0, 1 - direction * direction));
            for (Point point : controls) {
                double axial = point.axial * direction;
                double radial = point.radius * radialProjection;
                bound = upper ? Math.max(bound, axial + radial) : Math.min(bound, axial - radial);
            }
            // Include an empty border around the raster for neighbor queries and numerical margin.
            double coordinate = origin + (upper ? Math.ceil(bound) + 1 : Math.floor(bound) - 1);
            if (coordinate >= Integer.MAX_VALUE || coordinate <= Integer.MIN_VALUE) {
                throw new IllegalArgumentException("Revolution exceeds the BlockPos coordinate range");
            }
            return (int) coordinate;
        }
    }

    private record Grid(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int cells() {
            long width = (long) maxX - minX + 1;
            long height = (long) maxY - minY + 1;
            long depth = (long) maxZ - minZ + 1;
            if (width > MAX_CELLS || height > MAX_CELLS / width || depth > MAX_CELLS / (width * height)) {
                throw new IllegalArgumentException("Revolution raster bounds exceed " + MAX_CELLS + " candidate cells");
            }

            return (int) (width * height * depth);
        }

        int index(int x, int y, int z) {
            return ((y - minY) * (maxZ - minZ + 1) + (z - minZ)) * (maxX - minX + 1) + (x - minX);
        }
    }

    private record Raster(Grid grid, byte[] cells) {
        byte cell(int x, int y, int z) {
            if (x < grid.minX || x > grid.maxX || y < grid.minY || y > grid.maxY || z < grid.minZ || z > grid.maxZ) {
                return 0;
            }

            return cells[grid.index(x, y, z)];
        }
    }

    private static final class DistanceProfile {
        private final Frame frame;
        private final List<Point> vertices;
        private long distanceTests;

        DistanceProfile(Frame frame, List<Point> vertices) {
            this.frame = frame;
            this.vertices = vertices;
        }

        int testsPerQuery() {
            return vertices.size() + 1;
        }

        double depth(double x, double y, double z) {
            distanceTests += testsPerQuery();
            if (distanceTests > MAX_DISTANCE_TESTS) {
                throw new IllegalArgumentException(
                        "Revolution exceeds the distance-test limit of " + MAX_DISTANCE_TESTS);
            }

            Point sample = frame.project(x, y, z);
            Point first = vertices.getFirst();
            Point last = vertices.getLast();
            // The nearest point on any circle of revolution has the same polar angle as the query.
            // Its three-dimensional distance is the Euclidean distance in this radial/axial plane.
            double closestSquared = Math.min(capDistanceSquared(sample, first), capDistanceSquared(sample, last));
            boolean inside = false;
            for (int i = 1; i < vertices.size(); i++) {
                Point a = vertices.get(i - 1);
                Point b = vertices.get(i);
                double dh = b.axial - a.axial;
                double dr = b.radius - a.radius;
                double ah = sample.axial - a.axial;
                double ar = sample.radius - a.radius;
                double lengthSquared = dh * dh + dr * dr;
                double t = lengthSquared > 0 ? Math.clamp((ah * dh + ar * dr) / lengthSquared, 0, 1) : 0;
                closestSquared = Math.min(closestSquared, square(ah - t * dh) + square(ar - t * dr));
                if (dh > 0 && sample.axial >= a.axial && sample.axial <= b.axial) {
                    inside = sample.radius <= a.radius + ah / dh * dr;
                }
            }

            return Math.copySign(Math.sqrt(closestSquared), inside ? 1 : -1);
        }

        private static double capDistanceSquared(Point sample, Point cap) {
            return square(sample.axial - cap.axial) + square(Math.max(0, sample.radius - cap.radius));
        }

        private static double square(double value) {
            return value * value;
        }
    }

    private static final class Deviation {
        private double bound;
        private BlockPos pos;

        void accept(double value, int x, int y, int z) {
            if (pos == null || value > bound) {
                bound = value;
                pos = new BlockPos(x, y, z);
            }
        }
    }
}
