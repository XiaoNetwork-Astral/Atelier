package me.bluefunny.atelier.geometry;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.minecraft.core.BlockBox;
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

    private record Geometry(Grid grid, DistanceProfile profile, ArrayDeque<Point[]> pending) {
        // Keep the unfinished right half on the stack so even very large profiles can yield between subdivisions.
        boolean refine() {
            if (pending.isEmpty()) {
                return false;
            }
            subdivide(pending.removeFirst(), profile.vertices, pending);
            return true;
        }
    }

    private static Geometry prepare(BlockPos center, BlockPos axis, List<BlockPos> points, int shell,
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
        var pending = new ArrayDeque<Point[]>();
        pending.add(controls.toArray(Point[]::new));
        return new Geometry(grid, new DistanceProfile(frame, polyline), pending);
    }

    private enum Sample {
        CENTER,
        NEIGHBOR,
        FACE
    }

    // Neither the surface refinement tree nor a long polyline may occupy a whole server tick.
    // Keep only the current sample and the unvisited siblings on the path to its face.
    static BooleanSupplier incremental(BlockPos center, BlockPos axis, List<BlockPos> points, int shell,
            double tolerance, Consumer<BlockPos> sink, Consumer<Shapes.RevolutionReport> report) {
        var geometry = prepare(center, axis, points, shell, tolerance, sink);
        var grid = geometry.grid;
        var profile = geometry.profile;
        var surfaces = report == null ? null : new Surfaces();
        var checks = report != null || tolerance < HALF_BLOCK_DIAGONAL + ROUNDING_MARGIN + MAX_DISTANCE_ERROR
                ? new FaceChecks(tolerance)
                : null;
        // Match the immediate raster's X, Z, Y traversal for deterministic ties in the deviation report.
        var positions = Shapes.positions(BlockBox.of(new BlockPos(grid.minX, grid.minZ, grid.minY),
                new BlockPos(grid.maxX, grid.maxZ, grid.maxY)));
        return new BooleanSupplier() {
            private final ArrayDeque<FacePatch> patches = new ArrayDeque<>();
            private boolean finished;
            private int count;
            private int x;
            private int y;
            private int z;
            private int face;
            private boolean cavity;
            private Sample sample;
            private double largest;

            @Override
            public boolean getAsBoolean() {
                if (geometry.refine()) {
                    return true;
                }
                if (sample == null) {
                    if (!positions.hasNext()) {
                        if (!finished) {
                            if (checks != null) {
                                checks.requireCertified();
                            }
                            if (report == null) {
                                requireCells(count);
                            } else {
                                report.accept(surfaces.report(count));
                            }
                            finished = true;
                        }
                        return false;
                    }

                    var next = positions.next();
                    x = next.getX();
                    y = next.getZ();
                    z = next.getY();
                    sample = Sample.CENTER;
                    profile.begin(x, y, z, shell + ROUNDING_MARGIN);
                }

                if (profile.advance()) {
                    return true;
                }
                double depth = profile.signedDepth();
                switch (sample) {
                    case CENTER -> {
                        if (material(depth, shell) == MATERIAL) {
                            face = 0;
                            neighbor();
                        } else {
                            sample = null;
                        }
                    }
                    case NEIGHBOR -> {
                        byte other = material(depth, shell);
                        if (other == MATERIAL) {
                            face++;
                            neighbor();
                        } else {
                            cavity = other == CAVITY;
                            if (surfaces != null) {
                                largest = 0;
                            }
                            patches.addFirst(FacePatch.root(x, y, z, FACES[face]));
                            startPatch();
                        }
                    }
                    case FACE -> {
                        double upper = checks.assess(patches.removeFirst(), depth, cavity ? shell : 0, patches);
                        if (surfaces != null) {
                            largest = Math.max(largest, upper);
                        }

                        if (patches.isEmpty()) {
                            if (surfaces != null) {
                                (cavity ? surfaces.inner : surfaces.outer).accept(largest, x, y, z);
                            }
                            face++;
                            neighbor();
                        } else {
                            startPatch();
                        }
                    }
                }
                return true;
            }

            private void neighbor() {
                if (checks == null || face == FACES.length) {
                    count = Math.incrementExact(count);
                    if (surfaces != null) {
                        surfaces.include(x, y, z);
                    }
                    sink.accept(new BlockPos(x, y, z));
                    sample = null;
                    return;
                }

                var direction = FACES[face];
                sample = Sample.NEIGHBOR;
                profile.begin(x + direction.getStepX(), y + direction.getStepY(), z + direction.getStepZ(),
                        shell + ROUNDING_MARGIN);
            }

            private void startPatch() {
                var patch = patches.getFirst();
                sample = Sample.FACE;
                profile.begin(patch.x, patch.y, patch.z, Double.POSITIVE_INFINITY);
            }
        };
    }

    private static byte material(double depth, int shell) {
        if (depth < -ROUNDING_MARGIN) {
            return 0;
        }
        return shell == 0 || depth <= shell + ROUNDING_MARGIN ? MATERIAL : CAVITY;
    }

    static Shapes.RevolutionReport emit(BlockPos center, BlockPos axis, List<BlockPos> points, int shell,
            double tolerance, Consumer<BlockPos> sink) {
        var geometry = prepare(center, axis, points, shell, tolerance, sink);
        var grid = geometry.grid;
        var profile = geometry.profile;
        while (geometry.refine()) {
            if (profile.vertices.size() > MAX_SEGMENTS + 1) {
                throw new IllegalArgumentException("Profile needs more than " + MAX_SEGMENTS + " curve segments");
            }
        }

        if (grid.cells() > MAX_DISTANCE_TESTS / profile.testsPerQuery()) {
            throw new IllegalArgumentException("Revolved profile and raster bounds exceed the distance-test limit of "
                    + MAX_DISTANCE_TESTS);
        }
        var raster = new Raster(grid, new byte[grid.cells()]);
        for (int y = grid.minY; y <= grid.maxY; y++) {
            for (int z = grid.minZ; z <= grid.maxZ; z++) {
                for (int x = grid.minX; x <= grid.maxX; x++) {
                    raster.cells[grid.index(x, y, z)] = material(profile.depth(x, y, z), shell);
                }
            }
        }

        var surfaces = new Surfaces();
        var checks = new FaceChecks(tolerance);
        int count = 0;
        for (int y = grid.minY; y <= grid.maxY; y++) {
            for (int z = grid.minZ; z <= grid.maxZ; z++) {
                for (int x = grid.minX; x <= grid.maxX; x++) {
                    if (raster.cell(x, y, z) == MATERIAL) {
                        count = Math.incrementExact(count);
                        surfaces.include(x, y, z);
                        checkFaces(profile, raster, x, y, z, shell, checks, surfaces);
                    }
                }
            }
        }

        // Finish all face checks before invoking the sink. A rejected shell must emit no partial geometry.
        checks.requireCertified();
        var report = surfaces.report(count);
        for (int y = report.min().getY(); y <= report.max().getY(); y++) {
            for (int z = report.min().getZ(); z <= report.max().getZ(); z++) {
                for (int x = report.min().getX(); x <= report.max().getX(); x++) {
                    if (raster.cell(x, y, z) == MATERIAL) {
                        sink.accept(new BlockPos(x, y, z));
                    }
                }
            }
        }

        return report;
    }

    private static void subdivide(Point[] controls, List<Point> out, ArrayDeque<Point[]> pending) {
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
        pending.addFirst(right);
        pending.addFirst(left);
    }

    private static void checkFaces(DistanceProfile profile, Cells raster, int x, int y, int z,
            int shell, FaceChecks checks, Surfaces surfaces) {
        for (Direction face : FACES) {
            int dx = face.getStepX();
            int dy = face.getStepY();
            int dz = face.getStepZ();
            byte neighbor = raster.cell(x + dx, y + dy, z + dz);
            if (neighbor == MATERIAL) {
                continue;
            }

            boolean cavity = neighbor == CAVITY;
            var patches = new ArrayDeque<FacePatch>();
            patches.add(FacePatch.root(x, y, z, face));
            double largest = 0;
            while (!patches.isEmpty()) {
                var patch = patches.removeFirst();
                double depth = profile.depth(patch.x, patch.y, patch.z);
                largest = Math.max(largest, checks.assess(patch, depth, cavity ? shell : 0, patches));
            }
            (cavity ? surfaces.inner : surfaces.outer).accept(largest, x, y, z);
        }
    }

    private record FacePatch(double x, double y, double z, int u, int v, double halfSide, int refinements) {
        static FacePatch root(int x, int y, int z, Direction face) {
            int dx = face.getStepX();
            int dy = face.getStepY();
            int dz = face.getStepZ();
            return new FacePatch(x + 0.5 * dx, y + 0.5 * dy, z + 0.5 * dz,
                    dx == 0 ? 0 : 1, dz == 0 ? 2 : 1, 0.5, FACE_REFINEMENTS);
        }

        String location(double level) {
            return String.format(Locale.ROOT, "Revolution %s face at (%.5f, %.5f, %.5f)",
                    level == 0 ? "outer" : "inner", x, y, z);
        }

        void divide(ArrayDeque<FacePatch> patches) {
            double half = halfSide / 2;
            // Prepend in reverse order to preserve the first failing coordinate of a depth-first traversal.
            for (int a = 1; a >= -1; a -= 2) {
                for (int b = 1; b >= -1; b -= 2) {
                    double offsetX = u == 0 ? a * half : 0;
                    double offsetY = (u == 1 ? a : v == 1 ? b : 0) * half;
                    double offsetZ = v == 2 ? b * half : 0;
                    patches.addFirst(new FacePatch(x + offsetX, y + offsetY, z + offsetZ,
                            u, v, half, refinements - 1));
                }
            }
        }
    }

    private record Uncertified(FacePatch patch, double level, double low, double high) {
    }

    private static final class FaceChecks {
        private final double tolerance;
        private Uncertified unresolved;

        FaceChecks(double tolerance) {
            this.tolerance = tolerance;
        }

        double assess(FacePatch patch, double depth, double level, ArrayDeque<FacePatch> patches) {
            double deviation = Math.abs(depth - level);
            double low = Math.max(0, deviation - MAX_DISTANCE_ERROR);
            if (low > tolerance) {
                throw new IllegalArgumentException(patch.location(level) + ": deviation exceeds tolerance "
                        + tolerance + " blocks (proven lower bound " + low + ")");
            }

            double high = deviation + MAX_DISTANCE_ERROR + Math.sqrt(2) * patch.halfSide;
            if (patch.refinements == FACE_REFINEMENTS) {
                // The centers straddle the threshold, so the face is within half a diagonal of a crossing.
                high = Math.min(high, HALF_BLOCK_DIAGONAL + ROUNDING_MARGIN + MAX_DISTANCE_ERROR);
            }
            if (high <= tolerance) {
                return high;
            }
            if (patch.refinements > 0) {
                patch.divide(patches);
            } else if (unresolved == null) {
                // Keep looking for a proved violation; an inconclusive patch cannot rule one out elsewhere.
                unresolved = new Uncertified(patch, level, low, high);
            }
            return 0;
        }

        void requireCertified() {
            if (unresolved != null) {
                throw new IllegalArgumentException(unresolved.patch.location(unresolved.level)
                        + ": cannot certify tolerance " + tolerance + " blocks (sample lower bound "
                        + unresolved.low + ", patch upper bound " + unresolved.high + ")");
            }
        }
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

    @FunctionalInterface
    private interface Cells {
        byte cell(int x, int y, int z);
    }

    private record Raster(Grid grid, byte[] cells) implements Cells {
        @Override
        public byte cell(int x, int y, int z) {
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
        private Point sample;
        private int next;
        private double endAxial;
        private double closestSquared;
        private boolean inside;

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

            begin(x, y, z, Double.POSITIVE_INFINITY);
            while (advance()) {
                // The immediate API has a separate total distance-test bound.
            }
            return signedDepth();
        }

        // For membership alone, segments farther along the axis than the shell cannot change the answer.
        // Use the monotone profile to skip them without sacrificing the signed distance used for face checks.
        void begin(double x, double y, double z, double window) {
            sample = frame.project(x, y, z);
            endAxial = sample.axial + window;
            Point first = vertices.getFirst();
            Point last = vertices.getLast();
            // The nearest point on any circle of revolution has the same polar angle as the query.
            // Its three-dimensional distance is the Euclidean distance in this radial/axial plane.
            closestSquared = Math.min(capDistanceSquared(sample, first), capDistanceSquared(sample, last));
            inside = false;
            int start = 1;
            if (Double.isFinite(window)) {
                int end = vertices.size();
                while (start < end) {
                    int middle = (start + end) >>> 1;
                    if (vertices.get(middle).axial < sample.axial - window) {
                        start = middle + 1;
                    } else {
                        end = middle;
                    }
                }
            }

            next = start;
        }

        boolean advance() {
            int end = Math.min(vertices.size(), next + 128);
            while (next < end) {
                Point a = vertices.get(next - 1);
                if (a.axial > endAxial) {
                    return false;
                }

                Point b = vertices.get(next++);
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

            return next < vertices.size();
        }

        double signedDepth() {
            return Math.copySign(Math.sqrt(closestSquared), inside ? 1 : -1);
        }

        private static double capDistanceSquared(Point sample, Point cap) {
            return square(sample.axial - cap.axial) + square(Math.max(0, sample.radius - cap.radius));
        }

        private static double square(double value) {
            return value * value;
        }
    }

    private static void requireCells(int count) {
        if (count == 0) {
            throw new IllegalArgumentException("The revolution contains no block centers in its requested shell");
        }
    }

    private static final class Surfaces {
        final Deviation outer = new Deviation();
        final Deviation inner = new Deviation();
        private int minX = Integer.MAX_VALUE;
        private int minY = Integer.MAX_VALUE;
        private int minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE;
        private int maxY = Integer.MIN_VALUE;
        private int maxZ = Integer.MIN_VALUE;

        void include(int x, int y, int z) {
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            maxZ = Math.max(maxZ, z);
        }

        Shapes.RevolutionReport report(int count) {
            requireCells(count);

            // Solid or fully filled shells have no cavity. Keep the inner location and bound absent together.
            Double innerBound = inner.pos == null ? null : inner.bound;
            return new Shapes.RevolutionReport(new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ),
                    count, outer.bound, outer.pos, innerBound, inner.pos);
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
