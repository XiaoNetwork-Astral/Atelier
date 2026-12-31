package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashSet;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;

import me.bluefunny.atelier.protocol.Values;

/** Geometry over the selection's occupied cells, independent of the canvas block states. */
final class SelectionGeometry {
    private static final double GAUSSIAN_CUTOFF = Math.sqrt(-2 * Math.log(.01));

    private SelectionGeometry() {
    }

    static Set<BlockPos> smooth(Canvas c, JsonObject cfg, Set<BlockPos> input) {
        double sigma = Canvas.number(cfg, "sigma", 1, 0, 32);
        double threshold = Canvas.number(cfg, "threshold", .5, 0, 1);
        if (input.isEmpty()) {
            return input;
        }
        if (sigma == 0) {
            c.cost(input.size());
            input.forEach(c::inside);
            return input;
        }

        var kernel = gaussianKernel(sigma);
        int radius = kernel.length / 2;
        double targetWeight = threshold * sum(kernel);
        // Outside the input bounds, a one-dimensional tail bounds even a solid half-space's occupancy.
        int padding = radius;
        double tail = 0;
        for (; padding > 0; padding--) {
            tail += kernel[radius + padding];
            if (tail >= targetWeight) {
                break;
            }
        }

        var output = new LinkedHashSet<BlockPos>();
        gaussianOccupancy(c, input, kernel, padding, false, (x, y, z, occupancy) -> {
            if (occupancy > 0 && occupancy >= threshold) {
                requireInside(c, x, y, z);
                output.add(new BlockPos((int) x, (int) y, (int) z));
            }
        });
        return output;
    }

    static Set<BlockPos> transform(Canvas c, JsonObject cfg, Set<BlockPos> input) {
        var offset = cfg.has("offset") ? Values.point(cfg, "offset") : BlockPos.ZERO;
        var axis = Canvas.axis(cfg);
        int angle = Values.integer(cfg, "rotate", 0, -360, 360);
        if (angle % 90 != 0) {
            throw new IllegalArgumentException("rotate must be a multiple of 90 degrees");
        }
        int turns = Math.floorMod(angle / 90, 4);
        String mirror = Canvas.choice(cfg, "mirror", "none", "x", "y", "z");
        double scale = Canvas.number(cfg, "scale", 1, 0, Double.MAX_VALUE);
        if (scale == 0) {
            throw new IllegalArgumentException("Selection scale must be positive");
        }
        double[] center = cfg.has("center") ? center(cfg) : null;
        if (input.isEmpty()) {
            return input;
        }
        var bounds = sourceBounds(c, input);
        if (turns == 0 && mirror.equals("none") && scale == 1 && offset.equals(BlockPos.ZERO)) {
            return input;
        }
        int side = Math.min(c.area.sizeX(), Math.min(c.area.sizeY(), c.area.sizeZ()));
        if (scale >= side + 1d) {
            throw new IllegalArgumentException("A scaled selection cell cannot fit in from/to");
        }
        if (center == null) {
            var lo = bounds.min();
            var hi = bounds.max();
            center = new double[]{(lo.getX() + (double) hi.getX()) * .5, (lo.getY() + (double) hi.getY()) * .5,
                    (lo.getZ() + (double) hi.getZ()) * .5};
        }
        var basis = new Basis(mirror.equals("x") ? Direction.WEST : Direction.EAST,
                mirror.equals("y") ? Direction.DOWN : Direction.UP,
                mirror.equals("z") ? Direction.NORTH : Direction.SOUTH);
        for (int turn = 0; turn < turns; turn++) {
            basis = basis.rotate(axis);
        }
        // Mirror, rotate, and scale about a common pivot; translate last, with no intermediate rasterization.
        var x = Projection.of(basis.x, center, Axis.X, offset.getX(), scale);
        var y = Projection.of(basis.y, center, Axis.Y, offset.getY(), scale);
        var z = Projection.of(basis.z, center, Axis.Z, offset.getZ(), scale);
        c.cost(input.size());
        var output = new LinkedHashSet<BlockPos>();
        for (var source : input) {
            long x0 = x.edge(source, -.5), x1 = x.edge(source, .5);
            long y0 = y.edge(source, -.5), y1 = y.edge(source, .5);
            long z0 = z.edge(source, -.5), z1 = z.edge(source, .5);
            if (x0 >= x1 || y0 >= y1 || z0 >= z1) {
                continue;
            }
            requireInside(c, x0, y0, z0);
            requireInside(c, x1 - 1, y1 - 1, z1 - 1);
            c.cost((int) ((x1 - x0) * (y1 - y0) * (z1 - z0)));
            for (long iy = y0; iy < y1; iy++) {
                for (long iz = z0; iz < z1; iz++) {
                    for (long ix = x0; ix < x1; ix++) {
                        output.add(new BlockPos((int) ix, (int) iy, (int) iz));
                    }
                }
            }
        }
        return output;
    }

    private static double[] center(JsonObject cfg) {
        var raw = cfg.get("center");
        if (!raw.isJsonArray() || raw.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Expected center as [x,y,z]");
        }
        var point = raw.getAsJsonArray();
        return new double[]{Canvas.number(point.get(0), "center", Integer.MIN_VALUE, Integer.MAX_VALUE),
                Canvas.number(point.get(1), "center", Integer.MIN_VALUE, Integer.MAX_VALUE),
                Canvas.number(point.get(2), "center", Integer.MIN_VALUE, Integer.MAX_VALUE)};
    }

    private record Basis(Direction x, Direction y, Direction z) {
        Basis rotate(Axis axis) {
            return switch (axis) {
                case X -> new Basis(x, z.getOpposite(), y);
                case Y -> new Basis(z, y, x.getOpposite());
                case Z -> new Basis(y.getOpposite(), x, z);
            };
        }
    }

    private record Projection(Axis sourceAxis, double sourceCenter, double targetBase, double targetFraction,
            double signedScale) {
        static Projection of(Direction source, double[] center, Axis target, int offset, double scale) {
            double pivot = center[target.ordinal()];
            double base = Math.floor(pivot);
            return new Projection(source.getAxis(), center[source.getAxis().ordinal()], base + offset, pivot - base,
                    source.getAxisDirection() == Direction.AxisDirection.POSITIVE ? scale : -scale);
        }

        long edge(BlockPos p, double side) {
            // Integer coordinates are voxel centers. Sample [lower, upper) so adjacent cells share the same edge.
            double delta = p.get(sourceAxis) + (signedScale > 0 ? side : -side) - sourceCenter;
            double relative = Math.fma(delta, signedScale, targetFraction);
            if (relative == 0 && targetFraction == 0 && delta != 0 && (delta > 0) == (signedScale > 0)) {
                // A positive scaled edge may underflow but still excludes the next lattice site.
                return (long) targetBase + 1;
            }
            return (long) (Math.ceil(relative) + targetBase);
        }
    }

    static double[] gaussianKernel(double sigma) {
        int radius = (int) Math.ceil(sigma * GAUSSIAN_CUTOFF);
        var kernel = new double[2 * radius + 1];
        kernel[radius] = 1;
        for (int i = 1; i <= radius; i++) {
            double offset = i / sigma;
            kernel[radius - i] = kernel[radius + i] = Math.exp(-.5 * offset * offset);
        }
        return kernel;
    }

    @FunctionalInterface
    interface OccupancySink {
        void accept(long x, long y, long z, double value);
    }

    static void gaussianOccupancy(Canvas c, Set<BlockPos> input, double[] kernel, int padding,
            boolean clipToCanvas, OccupancySink sink) {
        if (input.isEmpty()) {
            return;
        }
        var grid = Grid.around(sourceBounds(c, input), c.area, padding, clipToCanvas);
        long work = grid.work(kernel.length / 2) + input.size();
        c.requireCost(work);
        c.cost((int) work);
        grid.blur(input, kernel, sink);
    }

    private static BlockBox sourceBounds(Canvas c, Set<BlockPos> input) {
        c.cost(input.size());
        var first = input.iterator().next();
        int x0 = first.getX(), x1 = x0, y0 = first.getY(), y1 = y0, z0 = first.getZ(), z1 = z0;
        for (var p : input) {
            c.inside(p);
            x0 = Math.min(x0, p.getX());
            x1 = Math.max(x1, p.getX());
            y0 = Math.min(y0, p.getY());
            y1 = Math.max(y1, p.getY());
            z0 = Math.min(z0, p.getZ());
            z1 = Math.max(z1, p.getZ());
        }
        return BlockBox.of(new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1));
    }

    private static void requireInside(Canvas c, long x, long y, long z) {
        var min = c.area.min();
        var max = c.area.max();
        if (x < min.getX() || x > max.getX() || y < min.getY() || y > max.getY()
                || z < min.getZ() || z > max.getZ()) {
            throw new IllegalArgumentException("Include " + x + ", " + y + ", " + z
                    + " in from/to. Selection result was not clipped.");
        }
    }

    private static double sum(double[] kernel) {
        int radius = kernel.length / 2;
        double total = kernel[radius];
        for (int delta = 1; delta <= radius; delta++) {
            total += 2 * kernel[radius + delta];
        }
        return total;
    }

    private record Grid(long x, long y, long z, int width, int height, int depth) {
        static Grid around(BlockBox bounds, BlockBox canvas, int pad, boolean clip) {
            var min = bounds.min();
            var max = bounds.max();
            long x0 = (long) min.getX() - pad, y0 = (long) min.getY() - pad, z0 = (long) min.getZ() - pad;
            long x1 = (long) max.getX() + pad, y1 = (long) max.getY() + pad, z1 = (long) max.getZ() + pad;
            if (clip) {
                var lo = canvas.min();
                var hi = canvas.max();
                x0 = Math.max(x0, lo.getX());
                y0 = Math.max(y0, lo.getY());
                z0 = Math.max(z0, lo.getZ());
                x1 = Math.min(x1, hi.getX());
                y1 = Math.min(y1, hi.getY());
                z1 = Math.min(z1, hi.getZ());
            }
            return new Grid(x0, y0, z0, (int) (x1 - x0 + 1), (int) (y1 - y0 + 1), (int) (z1 - z0 + 1));
        }

        long work(int radius) {
            long volume = (long) width * height * depth;
            // Three copies from line scratch, one output scan, and all in-range taps.
            return 4 * volume + volume / width * taps(width, radius) + volume / height * taps(height, radius)
                    + volume / depth * taps(depth, radius);
        }

        private static long taps(int size, int radius) {
            int r = Math.min(size - 1, radius);
            return (2L * r + 1) * size - (long) r * (r + 1);
        }

        void blur(Set<BlockPos> input, double[] kernel, OccupancySink sink) {
            int layer = width * depth;
            var field = new double[layer * height];
            for (var p : input) {
                int index = (int) (p.getX() - x) + width * (int) (p.getZ() - z) + layer * (int) (p.getY() - y);
                field[index] = 1;
            }
            var scratch = new double[Math.max(width, Math.max(height, depth))];
            double total = sum(kernel);
            for (int iy = 0; iy < height; iy++) {
                int base = iy * layer;
                for (int iz = 0; iz < depth; iz++) {
                    blurLine(field, scratch, kernel, total, base + iz * width, 1, width);
                }
                for (int ix = 0; ix < width; ix++) {
                    blurLine(field, scratch, kernel, total, base + ix, width, depth);
                }
            }
            for (int i = 0; i < layer; i++) {
                blurLine(field, scratch, kernel, total, i, layer, height);
            }
            int index = 0;
            for (int iy = 0; iy < height; iy++) {
                for (int iz = 0; iz < depth; iz++) {
                    for (int ix = 0; ix < width; ix++) {
                        sink.accept(x + ix, y + iy, z + iz, field[index++]);
                    }
                }
            }
        }

        private static void blurLine(double[] field, double[] scratch, double[] kernel, double total,
                int base, int stride, int size) {
            int radius = kernel.length / 2;
            for (int i = 0; i < size; i++) {
                int index = base + i * stride;
                int left = Math.min(i, radius);
                int right = Math.min(size - 1 - i, radius);
                int paired = Math.min(left, right);
                double weight = field[index] * kernel[radius];
                // Pair symmetric taps so reflected inputs give identical scores, including at a threshold tie.
                for (int delta = 1; delta <= paired; delta++) {
                    int step = delta * stride;
                    weight += (field[index - step] + field[index + step]) * kernel[radius + delta];
                }
                int sign = left < right ? 1 : -1;
                for (int delta = paired + 1; delta <= Math.max(left, right); delta++) {
                    weight += field[index + sign * delta * stride] * kernel[radius + delta];
                }
                scratch[i] = weight / total;
            }
            for (int i = 0; i < size; i++) {
                field[base + i * stride] = scratch[i];
            }
        }
    }
}
