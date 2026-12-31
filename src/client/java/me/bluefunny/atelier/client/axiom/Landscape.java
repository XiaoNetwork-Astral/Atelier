package me.bluefunny.atelier.client.axiom;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.protocol.Values;

/** Local terrain kernels for brushes whose interactive paths depend on the live editor. */
final class Landscape {
    private static final Direction[] FACES = Direction.values();

    private Landscape() {
    }

    static void apply(Canvas c, AxiomTool tool, JsonObject cfg) {
        if (tool == AxiomTool.SMOOTH) {
            ContourKernels.smooth(c, cfg);
            return;
        }
        if ((tool == AxiomTool.SCULPT_DRAW || tool == AxiomTool.ROCK) && !cfg.has("radius")) {
            cfg = cfg.deepCopy();
            cfg.addProperty("radius", 5);
        }
        if (tool == AxiomTool.SCULPT_DRAW) {
            SculptDraw.apply(c, cfg);
            return;
        }
        var stroke = c.stroke(cfg);
        var cells = stroke.cells();
        switch (tool) {
            case ROCK -> rock(c, cfg, stroke);
            case WELD -> ContourKernels.diffuse(c, cfg, cells, true);
            case MELT -> ContourKernels.diffuse(c, cfg, cells, false);
            case ELEVATION, SLOPE -> ReliefKernel.apply(c, tool, cfg, stroke);
            case DISTORT -> ContourKernels.distort(c, cfg, stroke);
            case ROUGHEN -> TerrainTopology.roughen(c, cfg, cells);
            case BLEND -> TerrainTopology.blend(c, cfg, stroke);
            case FLUID_BALL -> FluidBrush.apply(c, cfg, cells);
            default -> throw new IllegalArgumentException("Not a terrain brush");
        }
    }

    private static void rock(Canvas c, JsonObject cfg, Canvas.Stroke stroke) {
        var material = Canvas.block(cfg);
        if (material.is(Blocks.VOID_AIR) || material.hasBlockEntity()) {
            throw new IllegalArgumentException("Rock material must not be void air or require a block entity");
        }
        boolean replace = Values.flag(cfg, "replaceSolidBlocks", false);
        boolean extend = Values.flag(cfg, "extendToGround", false);
        double amount = Canvas.number(cfg, "noisiness", .5, 0, 1);
        double influence = Canvas.number(cfg, "solidBlockInfluence", 2, 0, 3);
        double sigma = Canvas.number(cfg, "smoothingStddev", 2, 0, 4);
        var noiseConfig = new JsonObject();
        noiseConfig.addProperty("scale", Values.integer(cfg, "noiseRadius", 5, 1, 128));
        noiseConfig.addProperty("seed", Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE));
        var field = amount == 0 ? null : Paint.noise(noiseConfig);
        var distance = new StrokeDistance(stroke);
        var nearest = stroke.path().size() == 1 ? null : rockDistances(c, stroke, distance);
        var occupied = new LinkedHashSet<BlockPos>();
        for (var p : stroke.cells()) {
            c.cost(1);
            if (c.at(p).is(Blocks.VOID_AIR)) {
                continue;
            }
            double threshold = 1;
            if (field != null) {
                threshold += amount * (2 * Canvas.unit(field.evaluate(p.getX(), p.getY(), p.getZ())) - 1);
            }
            if (influence != 0) {
                c.cost(FACES.length);
                int faces = 0;
                for (var d : FACES) {
                    if (c.collision(c.inside(p.relative(d)))) {
                        faces++;
                    }
                }
                threshold += influence * faces / FACES.length;
            }
            double normalized = nearest == null
                    ? distance.fromCenter(p, stroke.path().getFirst(), 0)
                    : nearest.get(p.asLong());
            if (normalized < threshold) {
                occupied.add(p);
            }
        }
        if (occupied.isEmpty()) {
            return;
        }

        var blur = sigma == 0 ? null : new RockBlur(c, occupied, sigma);
        var writes = new LinkedHashMap<BlockPos, BlockState>();
        int floor = extend ? AtelierClient.workLevel().getMinBuildHeight() : 0;
        for (var p : stroke.cells()) {
            c.cost(1);
            if (!c.selected(p) || c.at(p).is(Blocks.VOID_AIR) || !replace && c.collision(p)
                    || (blur == null ? !occupied.contains(p) : blur.at(p) < .5)) {
                continue;
            }
            stage(c, writes, p, material);
            if (extend) {
                for (int i = 1; i <= 255 && p.getY() - i >= floor; i++) {
                    c.cost(1);
                    var q = c.inside(p.below(i));
                    var ground = c.at(q);
                    if (!c.selected(q) || ground.is(Blocks.VOID_AIR) || !ground.canBeReplaced()) {
                        break;
                    }
                    stage(c, writes, q, material);
                }
            }
        }
        commit(c, writes);
    }

    private static Long2DoubleOpenHashMap rockDistances(Canvas c, Canvas.Stroke stroke, StrokeDistance distance) {
        var nearest = new Long2DoubleOpenHashMap();
        nearest.defaultReturnValue(Double.POSITIVE_INFINITY);
        var stamp = new BrushStamp(c, stroke);
        var seen = new HashSet<BlockPos>();
        var centers = CanvasStroke.path(stroke.path());
        while (centers.hasNext()) {
            var center = centers.next();
            c.cost(1);
            if (!seen.add(center)) {
                continue;
            }
            stamp.visit(center, p -> {
                c.cost(1);
                long key = p.asLong();
                double next = distance.fromCenter(p, center, 0);
                if (next < nearest.get(key)) {
                    nearest.put(key, next);
                }
            });
        }
        return nearest;
    }

    private static final class BrushStamp {
        private final Canvas canvas;
        private final BlockPos min;
        private final BlockPos max;
        private final Membership includes;
        private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        BrushStamp(Canvas canvas, Canvas.Stroke stroke) {
            this.canvas = canvas;
            String brush = stroke.brush().toLowerCase(Locale.ROOT);
            if (brush.equals("cuboid")) {
                int r = stroke.radius();
                int h = stroke.height();
                min = new BlockPos(-r, -h, -r);
                max = new BlockPos(r, h, r);
                includes = (x, y, z) -> true;
            } else {
                var shape = NativeBrush.create(brush, stroke.radius(), stroke.height());
                var bounds = shape.boundingBox();
                var box = BlockBox.of(bounds.pos1(), bounds.pos2());
                min = box.min();
                max = box.max();
                includes = shape::isInsideShape;
            }
        }

        // Reuse the footprint and coordinates as the traced center moves through the snapshot.
        void visit(BlockPos center, Consumer<BlockPos> visitor) {
            var from = canvas.area.min();
            var to = canvas.area.max();
            int x0 = Math.max(min.getX(), from.getX() - center.getX());
            int y0 = Math.max(min.getY(), from.getY() - center.getY());
            int z0 = Math.max(min.getZ(), from.getZ() - center.getZ());
            int x1 = Math.min(max.getX(), to.getX() - center.getX());
            int y1 = Math.min(max.getY(), to.getY() - center.getY());
            int z1 = Math.min(max.getZ(), to.getZ() - center.getZ());
            if (x1 < x0 || y1 < y0 || z1 < z0) {
                return;
            }
            canvas.cost((x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1));
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        if (includes.test(x, y, z)) {
                            visitor.accept(probe.set(center.getX() + x, center.getY() + y, center.getZ() + z));
                        }
                    }
                }
            }
        }

        @FunctionalInterface
        private interface Membership {
            boolean test(int x, int y, int z);
        }
    }

    private static final class RockBlur {
        private final Canvas canvas;
        private final double[] kernel;
        private final int radius;
        private final Long2DoubleOpenHashMap xy = new Long2DoubleOpenHashMap();

        RockBlur(Canvas canvas, Set<BlockPos> occupied, double sigma) {
            this.canvas = canvas;
            radius = (int) Math.ceil(sigma * Math.sqrt(-2 * Math.log(.01)));
            kernel = new double[2 * radius + 1];
            double total = 0;
            for (int i = -radius; i <= radius; i++) {
                double scaled = i / sigma;
                kernel[i + radius] = Math.exp(-.5 * scaled * scaled);
                total += kernel[i + radius];
            }
            for (int i = 0; i < kernel.length; i++) {
                kernel[i] /= total;
            }

            // Blur the proposed occupancy, not world blocks. Terms outside its support are zero.
            var min = canvas.area.min();
            var max = canvas.area.max();
            var xPass = new Long2DoubleOpenHashMap();
            for (var p : occupied) {
                int start = Math.max(-radius, min.getX() - p.getX());
                int end = Math.min(radius, max.getX() - p.getX());
                canvas.cost(end - start + 1);
                for (int i = start; i <= end; i++) {
                    xPass.addTo(BlockPos.asLong(p.getX() + i, p.getY(), p.getZ()), kernel[i + radius]);
                }
            }
            var iter = xPass.long2DoubleEntrySet().fastIterator();
            while (iter.hasNext()) {
                var entry = iter.next();
                var p = BlockPos.of(entry.getLongKey());
                double weight = entry.getDoubleValue();
                int start = Math.max(-radius, min.getY() - p.getY());
                int end = Math.min(radius, max.getY() - p.getY());
                canvas.cost(end - start + 1);
                for (int i = start; i <= end; i++) {
                    xy.addTo(BlockPos.asLong(p.getX(), p.getY() + i, p.getZ()), weight * kernel[i + radius]);
                }
            }
        }

        double at(BlockPos p) {
            int start = Math.max(-radius, canvas.area.min().getZ() - p.getZ());
            int end = Math.min(radius, canvas.area.max().getZ() - p.getZ());
            canvas.cost(end - start + 1);
            double value = 0;
            for (int i = start; i <= end; i++) {
                value += kernel[i + radius] * xy.get(BlockPos.asLong(p.getX(), p.getY(), p.getZ() + i));
            }
            return value;
        }
    }

    static final class StrokeDistance {
        private final List<BlockPos> path;
        private final String brush;
        private final double radius;
        private final double height;
        private final double halfHeight;

        StrokeDistance(Canvas.Stroke stroke) {
            path = stroke.path();
            brush = stroke.brush().toLowerCase(Locale.ROOT);
            radius = Math.max(1, stroke.radius());
            halfHeight = stroke.height();
            height = switch (brush) {
                case "capsule" -> radius + halfHeight;
                case "cylinder", "cone", "cuboid" -> Math.max(1, halfHeight);
                case "disk" -> 1;
                default -> radius;
            };
        }

        double at(Canvas c, BlockPos p) {
            return at(c, p, 0);
        }

        // Callers with a flat falloff below a threshold need not find the exact minimum there.
        double at(Canvas c, BlockPos p, double stopAt) {
            double closest = Double.POSITIVE_INFINITY;
            var a = path.getFirst();
            for (var b : path) {
                c.cost(1);
                double x = (p.getX() - (double) a.getX()) / radius;
                double y = (p.getY() - (double) a.getY()) / height;
                double z = (p.getZ() - (double) a.getZ()) / radius;
                double vx = (b.getX() - (double) a.getX()) / radius;
                double vy = (b.getY() - (double) a.getY()) / height;
                double vz = (b.getZ() - (double) a.getZ()) / radius;
                double squared = vx * vx + vy * vy + vz * vz;
                double t = squared == 0 ? 0 : Canvas.unit((x * vx + y * vy + z * vz) / squared);
                closest = Math.min(closest, norm(x - t * vx, y - t * vy, z - t * vz));
                if (closest <= stopAt) {
                    break;
                }
                a = b;
            }
            return closest;
        }

        double fromCenter(BlockPos p, BlockPos center, int padding) {
            return norm((p.getX() - center.getX()) / (radius + padding),
                    (p.getY() - center.getY()) / (height + padding),
                    (p.getZ() - center.getZ()) / (radius + padding));
        }

        private double norm(double x, double y, double z) {
            y = Math.abs(y);
            return switch (brush) {
                case "cube", "cuboid" -> Math.max(y, Math.max(Math.abs(x), Math.abs(z)));
                case "cylinder", "disk" -> Math.max(Math.hypot(x, z), y);
                case "cone" -> Math.hypot(x, z) + y;
                case "capsule" -> Math.hypot(Math.hypot(x, z), Math.max(0, y * height - halfHeight) / radius);
                case "octahedron" -> Math.abs(x) + y + Math.abs(z);
                default -> Math.sqrt(x * x + y * y + z * z);
            };
        }
    }

    static void noEntity(Canvas c, BlockPos p) {
        if (c.at(p).hasBlockEntity() || c.entity(p) != Canvas.ENTITY_NONE) {
            throw new IllegalArgumentException("Cannot preserve block entity data at " + p.toShortString());
        }
    }

    static void stage(Canvas c, Map<BlockPos, BlockState> writes, BlockPos p, BlockState state) {
        if (state != c.at(p) && !writes.containsKey(p)) {
            noEntity(c, p);
            writes.put(p, state);
        }
    }

    static void commit(Canvas c, Map<BlockPos, BlockState> writes) {
        c.requireCost(writes.size());
        writes.forEach(c::put);
    }
}
