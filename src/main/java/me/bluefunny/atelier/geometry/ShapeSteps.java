package me.bluefunny.atelier.geometry;

import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

/** Each step examines at most one candidate. A failed plan discards all staged masks before any world write. */
public final class ShapeSteps {
    private ShapeSteps() {
    }

    public static BooleanSupplier plan(JsonObject part, Consumer<BlockPos> sink,
            Consumer<Shapes.RevolutionReport> report) {
        if ("native".equals(Values.text(part, "shape", ""))) {
            return ShapeMask.steps(part.getAsJsonObject("mask"), sink);
        }

        return prepare(part, null, sink, report);
    }

    static BooleanSupplier prepare(JsonObject part, BlockBox bounds, Consumer<BlockPos> sink,
            Consumer<Shapes.RevolutionReport> report) {
        String shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
        int shell = Values.integer(part, "shell", 0, 0, Integer.MAX_VALUE);
        int width = Values.integer(part, "width", 1, 1, Integer.MAX_VALUE);
        if (shape.equals("brush")) {
            return brush(part, bounds, sink);
        }

        int height = Values.integer(part, "height", 1, 1, Integer.MAX_VALUE);
        return switch (shape) {
            case "box" -> {
                var box = Values.box(part);
                if (bounds != null && (!bounds.contains(box.min()) || !bounds.contains(box.max()))) {
                    throw new IllegalArgumentException("Outside scratch area");
                }

                var regions = Shapes.boxRegions(box.min(), box.max(), shell, null).iterator();
                yield new BooleanSupplier() {
                    private Iterator<BlockPos> cells = Collections.emptyIterator();

                    @Override
                    public boolean getAsBoolean() {
                        if (!cells.hasNext()) {
                            if (!regions.hasNext()) {
                                return false;
                            }

                            cells = Shapes.positions(regions.next());
                        }
                        sink.accept(cells.next());
                        return true;
                    }
                };
            }

            case "line" -> take(Strokes.line(Values.point(part, "from"), Values.point(part, "to"), width,
                    height, false), sink);
            case "bezier" -> take(Strokes.bezier(Values.points(part, "points"), width, height, false), sink);
            case "sweep" -> {
                var points = Values.points(part, "points");
                var section = Values.points(part, "section");
                if (section.isEmpty()) {
                    throw new IllegalArgumentException("A sweep section needs offsets");
                }

                var centers = Values.flag(part, "bezier", false)
                        ? Strokes.bezier(points, 1, 1, false)
                        : Strokes.polyline(points);
                yield sweep(centers, section::iterator, offset -> true, sink);
            }

            case "ellipsoid", "dome" -> ellipsoid(Values.point(part, "center"), Values.point(part, "radii"),
                    shell, shape.equals("dome"), bounds, sink);
            case "revolve" -> revolve(part, shell, bounds, sink, report);
            default -> throw new IllegalArgumentException("Unknown shape: " + shape);
        };
    }

    private static BooleanSupplier take(Iterator<BlockPos> cells, Consumer<BlockPos> sink) {
        return () -> {
            if (!cells.hasNext()) {
                return false;
            }

            sink.accept(cells.next());
            return true;
        };
    }

    private static BooleanSupplier sweep(Iterator<BlockPos> centers, Supplier<Iterator<BlockPos>> section,
            Predicate<BlockPos> include, Consumer<BlockPos> sink) {
        return new BooleanSupplier() {
            private Iterator<BlockPos> offsets = Collections.emptyIterator();
            private BlockPos center;

            @Override
            public boolean getAsBoolean() {
                if (!offsets.hasNext()) {
                    if (!centers.hasNext()) {
                        return false;
                    }

                    center = centers.next();
                    offsets = section.get();
                }
                var offset = offsets.next();
                if (include.test(offset)) {
                    Shapes.ensureInt((long) center.getX() + offset.getX());
                    Shapes.ensureInt((long) center.getY() + offset.getY());
                    Shapes.ensureInt((long) center.getZ() + offset.getZ());
                    sink.accept(center.offset(offset));
                }

                return true;
            }
        };
    }

    private static BooleanSupplier brush(JsonObject part, BlockBox bounds, Consumer<BlockPos> sink) {
        if (part.has("center") == part.has("points") || !part.has("radius")) {
            throw new IllegalArgumentException("Provide either center or points and a brush radius");
        }
        var points = part.has("center") ? List.of(Values.point(part, "center")) : Values.points(part, "points");
        if (points.isEmpty()) {
            throw new IllegalArgumentException("A brush path needs at least one point");
        }
        var centers = CanvasStroke.path(points);
        int size = bounds == null
                ? Integer.MAX_VALUE
                : Math.max(bounds.sizeX(), Math.max(bounds.sizeY(), bounds.sizeZ()));
        int radius = Values.integer(part, "radius", 0, 0, size);
        int height = Values.integer(part, "height", radius, 0, size);
        var name = Values.required(part, "brush").toLowerCase(Locale.ROOT);
        var brush = NativeBrush.footprint(name, radius, height);
        var min = brush.bounds().min();
        var max = brush.bounds().max();
        return new BooleanSupplier() {
            private final HashSet<BlockPos> stamped = new HashSet<>();
            private final HashSet<BlockPos> emitted = new HashSet<>();
            private BlockPos center;
            private int x;
            private int y;
            private int z;

            @Override
            public boolean getAsBoolean() {
                if (center == null) {
                    if (!centers.hasNext()) {
                        return false;
                    }
                    var next = centers.next();
                    if (!stamped.add(next)) {
                        return true;
                    }
                    center = next;
                    x = min.getX();
                    y = min.getY();
                    z = min.getZ();
                }

                if (brush.contains(x, y, z)) {
                    Shapes.ensureInt((long) center.getX() + x);
                    Shapes.ensureInt((long) center.getY() + y);
                    Shapes.ensureInt((long) center.getZ() + z);
                    var pos = center.offset(x, y, z);
                    if (emitted.add(pos)) {
                        sink.accept(pos);
                    }
                }

                if (x < max.getX()) {
                    x++;
                } else if (z < max.getZ()) {
                    x = min.getX();
                    z++;
                } else if (y < max.getY()) {
                    x = min.getX();
                    z = min.getZ();
                    y++;
                } else {
                    center = null;
                }
                return true;
            }
        };
    }

    private static BooleanSupplier ellipsoid(BlockPos center, BlockPos radii, int shell, boolean dome, BlockBox bounds,
            Consumer<BlockPos> sink) {
        int rx = radii.getX();
        int ry = radii.getY();
        int rz = radii.getZ();
        if (rx < 0 || ry < 0 || rz < 0) {
            throw new IllegalArgumentException("Radii must be non-negative");
        }

        int firstY = dome ? 0 : -ry;
        if (bounds == null) {
            Shapes.ensureInt((long) center.getX() - rx);
            Shapes.ensureInt((long) center.getX() + rx);
            Shapes.ensureInt((long) center.getY() + firstY);
            Shapes.ensureInt((long) center.getY() + ry);
            Shapes.ensureInt((long) center.getZ() - rz);
            Shapes.ensureInt((long) center.getZ() + rz);
        } else if ((long) center.getX() - rx < bounds.min().getX() || (long) center.getX() + rx > bounds.max().getX()
                || (long) center.getY() + firstY < bounds.min().getY()
                || (long) center.getY() + ry > bounds.max().getY()
                || (long) center.getZ() - rz < bounds.min().getZ() || (long) center.getZ() + rz > bounds.max().getZ()) {
            throw new IllegalArgumentException("Shape crosses scratch boundary");
        }

        boolean hollow = shell > 0 && rx > shell && ry > shell && rz > shell;
        return new BooleanSupplier() {
            private long y = firstY;
            private long z = -rz;
            private long x;
            private int outer = -1;
            private int inner;

            @Override
            public boolean getAsBoolean() {
                if (y > ry) {
                    return false;
                }
                if (outer < 0) {
                    outer = Shapes.xSpan(rx, y, ry, z, rz);
                    inner = hollow ? Shapes.xSpan(rx - shell, y, ry - shell, z, rz - shell) : -1;
                    x = -outer;
                }

                if (inner >= 0 && x >= -inner && x <= inner) {
                    x = inner + 1L;
                }
                if (x <= outer && Shapes.inside(x, y, z, rx, ry, rz)) {
                    sink.accept(center.offset((int) x, (int) y, (int) z));
                }

                if (++x > outer) {
                    outer = -1;
                    if (++z > rz) {
                        z = -rz;
                        y++;
                    }
                }

                return true;
            }
        };
    }

    private static BooleanSupplier revolve(JsonObject part, int shell, BlockBox bounds, Consumer<BlockPos> sink,
            Consumer<Shapes.RevolutionReport> report) {
        var center = Values.point(part, "center");
        var points = Values.points(part, "points");
        if (!part.has("axisDirection") && !part.has("tolerance")) {
            // The vertical slice sampler does not certify a surface tolerance.
            var limits = bounds == null ? BlockBox.of(new BlockPos(0, -2048, 0), new BlockPos(0, 2047, 0)) : bounds;
            return Shapes.vertical(center, points, shell, limits, sink);
        }

        var axis = part.has("axisDirection") ? Values.point(part, "axisDirection") : new BlockPos(0, 1, 0);
        if (part.has("tolerance") && (!part.get("tolerance").isJsonPrimitive()
                || !part.getAsJsonPrimitive("tolerance").isNumber())) {
            throw new IllegalArgumentException("tolerance must be a number");
        }

        double tolerance = part.has("tolerance")
                ? part.get("tolerance").getAsDouble()
                : Shapes.DEFAULT_REVOLUTION_TOLERANCE;
        return RevolvedProfile.incremental(center, axis, points, shell, tolerance, sink, report);
    }
}
