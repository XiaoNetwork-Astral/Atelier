package me.bluefunny.atelier.geometry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import net.minecraft.core.BlockPos;

/** Connected strokes shared by immediate build operations and incremental scratch writes. */
final class Strokes {
    private Strokes() {
    }

    static Iterator<BlockPos> line(BlockPos a, BlockPos b, int width, int height, boolean immediate) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Width and height must be positive");
        }
        boolean reverse = compare(a, b) > 0;
        var start = reverse ? b : a;
        var end = reverse ? a : b;
        long dx = (long) end.getX() - start.getX();
        long dy = (long) end.getY() - start.getY();
        long dz = (long) end.getZ() - start.getZ();
        long steps = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        if (immediate) {
            Shapes.ensureBudget(1 + 3 * steps, width, height);
        }

        double length = Math.hypot(dx, dz);
        double perpendicularX = length == 0 ? 1 : -dz / length;
        double perpendicularZ = length == 0 ? 0 : dx / length;
        long first = -((long) width - 1) / 2;
        long last = first + width - 1L;
        checkRange(start.getX(), end.getX(), first, last, perpendicularX);
        checkRange(start.getZ(), end.getZ(), first, last, perpendicularZ);
        Shapes.ensureInt((long) Math.max(start.getY(), end.getY()) + height - 1L);

        return new Iterator<>() {
            private int x = a.getX();
            private int y = a.getY();
            private int z = a.getZ();
            private int nextX = x;
            private int nextY = y;
            private int nextZ = z;
            private long sample;
            private long offset = first;
            private int vertical;
            private boolean done;

            @Override
            public boolean hasNext() {
                return !done;
            }

            @Override
            public BlockPos next() {
                if (done) {
                    throw new NoSuchElementException();
                }

                int px = (int) (x + Math.round(offset * perpendicularX));
                int pz = (int) (z + Math.round(offset * perpendicularZ));
                var result = new BlockPos(px, y + vertical, pz);
                if (++vertical == height) {
                    vertical = 0;
                    if (++offset > last) {
                        offset = first;
                        move();
                    }
                }

                return result;
            }

            // Resolve one differing axis at a time. Reversing the stroke must also reverse the axis order.
            private void move() {
                if (x == nextX && y == nextY && z == nextZ) {
                    if (sample == steps) {
                        done = true;
                        return;
                    }

                    sample++;
                    double fraction = (reverse ? steps - sample : sample) / (double) steps;
                    nextX = (int) (start.getX() + Math.round(dx * fraction));
                    nextY = (int) (start.getY() + Math.round(dy * fraction));
                    nextZ = (int) (start.getZ() + Math.round(dz * fraction));
                }

                if (!reverse && x != nextX) {
                    x = nextX;
                } else if (reverse && z != nextZ) {
                    z = nextZ;
                } else if (y != nextY) {
                    y = nextY;
                } else if (reverse) {
                    x = nextX;
                } else {
                    z = nextZ;
                }
            }
        };
    }

    private static void checkRange(int start, int end, long first, long last, double step) {
        long a = Math.round(first * step);
        long b = Math.round(last * step);
        Shapes.ensureInt(Math.min(start, end) + Math.min(a, b));
        Shapes.ensureInt(Math.max(start, end) + Math.max(a, b));
    }

    static Iterator<BlockPos> bezier(List<BlockPos> points, int width, int height, boolean immediate) {
        if (points.size() != 3 && points.size() != 4) {
            throw new IllegalArgumentException("A quadratic or cubic curve needs three or four control points");
        }
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Width and height must be positive");
        }

        int minX = points.stream().mapToInt(BlockPos::getX).min().orElseThrow();
        int maxX = points.stream().mapToInt(BlockPos::getX).max().orElseThrow();
        int maxY = points.stream().mapToInt(BlockPos::getY).max().orElseThrow();
        int minZ = points.stream().mapToInt(BlockPos::getZ).min().orElseThrow();
        int maxZ = points.stream().mapToInt(BlockPos::getZ).max().orElseThrow();
        long lateralMargin = width / 2L;
        Shapes.ensureInt((long) minX - lateralMargin);
        Shapes.ensureInt((long) maxX + lateralMargin);
        Shapes.ensureInt((long) minZ - lateralMargin);
        Shapes.ensureInt((long) maxZ + lateralMargin);
        Shapes.ensureInt((long) maxY + height - 1L);

        boolean reverse = shouldReverse(points);
        List<BlockPos> controls = new ArrayList<>(points);
        if (reverse) {
            Collections.reverse(controls);
        }

        long segments = 1;
        for (int i = 1; i < controls.size(); i++) {
            BlockPos previous = controls.get(i - 1);
            BlockPos current = controls.get(i);
            segments += Math.max(Math.abs((long) current.getX() - previous.getX()),
                    Math.max(Math.abs((long) current.getY() - previous.getY()),
                            Math.abs((long) current.getZ() - previous.getZ())));
        }

        if (immediate) {
            Shapes.ensureBudget(1 + 8 * segments, width, height);
        }
        long count = segments;
        return new Iterator<>() {
            private long index;
            private BlockPos previous = evaluate(controls, reverse ? 1 : 0);
            private Iterator<BlockPos> line = Collections.emptyIterator();

            @Override
            public boolean hasNext() {
                return line.hasNext() || index < count;
            }

            @Override
            public BlockPos next() {
                if (!line.hasNext() && index < count) {
                    index++;
                    long sample = reverse ? count - index : index;
                    var current = evaluate(controls, sample / (double) count);
                    line = Strokes.line(previous, current, width, height, immediate);
                    previous = current;
                }

                return line.next();
            }
        };
    }

    static Iterator<BlockPos> brushPath(List<BlockPos> points) {
        var controls = points.iterator();
        if (!controls.hasNext()) {
            return Collections.emptyIterator();
        }

        var first = controls.next().immutable();
        return new Iterator<>() {
            private int x = first.getX();
            private int y = first.getY();
            private int z = first.getZ();
            private int toX = x;
            private int toY = y;
            private int toZ = z;
            private long dx;
            private long dy;
            private long dz;
            private long edgeX;
            private long edgeY;
            private long edgeZ;
            private boolean initial = true;

            @Override
            public boolean hasNext() {
                if (initial) {
                    return true;
                }
                while (x == toX && y == toY && z == toZ) {
                    if (!controls.hasNext()) {
                        return false;
                    }
                    var end = controls.next();
                    toX = end.getX();
                    toY = end.getY();
                    toZ = end.getZ();
                    dx = Math.abs((long) toX - x);
                    dy = Math.abs((long) toY - y);
                    dz = Math.abs((long) toZ - z);
                    edgeX = edgeY = edgeZ = 1;
                }
                return true;
            }

            @Override
            public BlockPos next() {
                if (initial) {
                    initial = false;
                    return first;
                }
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                // From cell centers, boundary times on an axis are 1, 3, 5, ... divided by twice its length.
                if (x != toX && (y == toY || crossesFirst(edgeX, dx, edgeY, dy))
                        && (z == toZ || crossesFirst(edgeX, dx, edgeZ, dz))) {
                    x += Integer.compare(toX, x);
                    edgeX += 2;
                } else if (y != toY && (z == toZ || crossesFirst(edgeY, dy, edgeZ, dz))) {
                    y += Integer.compare(toY, y);
                    edgeY += 2;
                } else {
                    z += Integer.compare(toZ, z);
                    edgeZ += 2;
                }
                return new BlockPos(x, y, z);
            }
        };
    }

    private static boolean crossesFirst(long edgeA, long distanceA, long edgeB, long distanceB) {
        // Exact cross products preserve ties, including paths spanning the full signed int coordinate range.
        long highA = Math.multiplyHigh(edgeA, distanceB);
        long highB = Math.multiplyHigh(edgeB, distanceA);
        return highA == highB
                ? Long.compareUnsigned(edgeA * distanceB, edgeB * distanceA) <= 0
                : highA < highB;
    }

    static Iterator<BlockPos> polyline(List<BlockPos> points) {
        if (points.size() < 2) {
            throw new IllegalArgumentException("Provide at least two path points");
        }
        return new Iterator<>() {
            private int index = 1;
            private Iterator<BlockPos> line = Collections.emptyIterator();

            @Override
            public boolean hasNext() {
                return line.hasNext() || index < points.size();
            }

            @Override
            public BlockPos next() {
                if (!line.hasNext() && index < points.size()) {
                    line = Strokes.line(points.get(index - 1), points.get(index), 1, 1, false);
                    index++;
                }

                return line.next();
            }
        };
    }

    private static BlockPos evaluate(List<BlockPos> points, double t) {
        double[] xs = new double[points.size()];
        double[] ys = new double[points.size()];
        double[] zs = new double[points.size()];
        for (int i = 0; i < points.size(); i++) {
            xs[i] = points.get(i).getX();
            ys[i] = points.get(i).getY();
            zs[i] = points.get(i).getZ();
        }

        for (int level = points.size() - 1; level > 0; level--) {
            for (int i = 0; i < level; i++) {
                xs[i] += (xs[i + 1] - xs[i]) * t;
                ys[i] += (ys[i + 1] - ys[i]) * t;
                zs[i] += (zs[i + 1] - zs[i]) * t;
            }
        }

        return new BlockPos((int) Math.round(xs[0]), (int) Math.round(ys[0]), (int) Math.round(zs[0]));
    }

    private static int compare(BlockPos a, BlockPos b) {
        int x = Integer.compare(a.getX(), b.getX());
        if (x != 0) {
            return x;
        }

        int y = Integer.compare(a.getY(), b.getY());
        return y != 0 ? y : Integer.compare(a.getZ(), b.getZ());
    }

    private static boolean shouldReverse(List<BlockPos> points) {
        for (int i = 0; i < points.size() / 2; i++) {
            int comparison = compare(points.get(i), points.get(points.size() - 1 - i));
            if (comparison != 0) {
                return comparison > 0;
            }
        }

        return false;
    }

}
