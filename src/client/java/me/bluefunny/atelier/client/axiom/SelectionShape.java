package me.bluefunny.atelier.client.axiom;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.utils.GaussianBlurTable;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** A transformation consumes the accumulated selection, not the blocks at its positions. */
final class SelectionShape {
    private SelectionShape() {
    }

    static int amount(JsonObject cfg) {
        return Values.integer(cfg, "amount", 2, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    static Set<BlockPos> apply(Canvas c, AxiomTool tool, JsonObject cfg, Set<BlockPos> input) {
        Set<BlockPos> output;
        if (tool == AxiomTool.EXPAND && cfg.has("axis")) {
            var box = source(c, cfg);
            int by = Math.clamp(amount(cfg), -1000, 1000);
            var axis = Canvas.axis(cfg);
            var direction = Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);
            var min = box.min().relative(direction, -by);
            var max = box.max().relative(direction, by);
            output = new LinkedHashSet<>();
            if (min.get(axis) <= max.get(axis)) {
                c.each(BlockBox.of(min, max), p -> {
                    if (ToolSelection.selectable(c, p)) {
                        output.add(p);
                    }
                });
            }
        } else {
            if (input == null) {
                var source = new LinkedHashSet<BlockPos>();
                c.each(source(c, cfg), p -> {
                    if (ToolSelection.selectable(c, p)) {
                        source.add(p);
                    }
                });
                input = source;
            }
            output = switch (tool) {
                case EXPAND -> expand(c, input, Math.clamp(amount(cfg), -1000, 1000));
                case DISTORT_SELECTION -> distort(c, input, cfg);
                case SMOOTH_SELECTION -> SelectionGeometry.smooth(c, cfg, input);
                case MOVE_SELECTION -> SelectionGeometry.transform(c, cfg, input);
                default -> throw new IllegalArgumentException("Expected a selection transform");
            };
            if (output != input) {
                output.removeIf(p -> !ToolSelection.selectable(c, p));
            }
        }
        if (cfg.has("members") && !Values.required(cfg, "members").equals(version(c, output))) {
            throw new IllegalArgumentException("Selection changed. Query it again before reusing this result.");
        }
        return output;
    }

    private static BlockBox source(Canvas c, JsonObject cfg) {
        if (!cfg.has("source") || !cfg.get("source").isJsonObject()) {
            throw new IllegalArgumentException("Provide an input selector or config.source:{from,to}");
        }
        return c.inside(Values.box(cfg.getAsJsonObject("source")));
    }

    // Bind a returned expression to its workspace and exact membership, independent of iteration order.
    static String version(Canvas c, Set<BlockPos> positions) {
        var bits = new BitSet();
        for (var p : positions) {
            bits.set(c.index(p));
        }
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            var box = c.area;
            hash.update(ByteBuffer.allocate(24).putInt(box.min().getX()).putInt(box.min().getY())
                    .putInt(box.min().getZ()).putInt(box.sizeX()).putInt(box.sizeY()).putInt(box.sizeZ()).array());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest(bits.toByteArray()));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static Set<BlockPos> expand(Canvas c, Set<BlockPos> input, int amount) {
        if (amount == 0 || input.isEmpty()) {
            return input;
        }
        var bounds = bounds(input);
        boolean grow = amount > 0;
        int r = Math.abs(amount);
        if (grow) {
            bounds = c.inside(BlockBox.of(bounds.min().offset(-r, -r, -r), bounds.max().offset(r, r, r)));
        } else if (Math.min(bounds.sizeX(), Math.min(bounds.sizeY(), bounds.sizeZ())) <= 2 * r) {
            return new LinkedHashSet<>();
        }

        var grid = new Grid(bounds);
        c.cost(4 * grid.volume());
        int limit = r * r + (grow ? r : 0);
        int[] distances = new int[grid.volume()];
        if (grow) {
            Arrays.fill(distances, limit + 1);
        }
        for (var p : input) {
            distances[grid.index(p)] = grow ? 0 : limit + 1;
        }
        var line = new DistanceLine(Math.max(bounds.sizeX(), Math.max(bounds.sizeY(), bounds.sizeZ())));
        grid.lines((base, stride, size) -> line.transform(distances, base, stride, size, limit));

        var result = new LinkedHashSet<BlockPos>();
        for (var pos : BlockPos.betweenClosed(bounds.min(), bounds.max())) {
            if (grow != (distances[grid.index(pos)] <= limit)) {
                continue;
            }
            if (grow || grid.interior(pos, r)) {
                result.add(pos.immutable());
            }
        }
        return result;
    }

    /** The lower envelope of parabolas gives exact squared distance in linear time per axis. */
    private static final class DistanceLine {
        private final int[] sites;
        private final int[] starts;
        private final int[] costs;

        DistanceLine(int size) {
            sites = new int[size];
            starts = new int[size];
            costs = new int[size];
        }

        void transform(int[] field, int base, int stride, int size, int limit) {
            int last = -1;
            for (int i = 0; i < size; i++) {
                int value = field[base + stride * i];
                if (value > limit) {
                    continue;
                }
                int start = 0;
                while (last >= 0) {
                    int site = sites[last];
                    long delta = (long) i * i - (long) site * site + value - costs[last];
                    start = (int) Math.floorDiv(delta, 2L * (i - site)) + 1;
                    if (start > starts[last]) {
                        break;
                    }
                    last--;
                }
                sites[++last] = i;
                starts[last] = last == 0 ? 0 : start;
                costs[last] = value;
            }
            if (last < 0) {
                return;
            }
            int chosen = 0;
            for (int i = 0; i < size; i++) {
                if (chosen < last && i >= starts[chosen + 1]) {
                    chosen++;
                }
                long delta = i - sites[chosen];
                field[base + stride * i] = (int) Math.min(limit + 1L, delta * delta + costs[chosen]);
            }
        }
    }

    private static Set<BlockPos> distort(Canvas c, Set<BlockPos> input, JsonObject cfg) {
        double scale = Canvas.number(cfg, "scale", 5, 0, 1024);
        if (scale <= 0) {
            throw new IllegalArgumentException("Selection noise scale must be positive");
        }
        double sigma = Math.max(1, Canvas.number(cfg, "distance", 2, 0, 32));
        int seed = Values.integer(cfg, "seed", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (input.isEmpty()) {
            return input;
        }
        var weights = new GaussianBlurTable((float) sigma, .01f).getTable();
        var kernel = new double[weights.length];
        for (int i = 0; i < kernel.length; i++) {
            kernel[i] = weights[i];
        }
        var noise = new Perlin(seed);
        var out = new LinkedHashSet<BlockPos>();
        SelectionGeometry.gaussianOccupancy(c, input, kernel, kernel.length / 2, true, (x, y, z, occupancy) -> {
            double sample = noise.noise((x + .5) / scale, (y + .5) / scale, (z + .5) / scale);
            if (includes(occupancy, sample)) {
                out.add(new BlockPos((int) x, (int) y, (int) z));
            }
        });
        return out;
    }

    static boolean includes(double occupancy, double noise) {
        return occupancy + noise * .5 >= .5;
    }

    // Classic 3D gradient noise. A fixed permutation scheme keeps returned selectors portable across game versions.
    private static final class Perlin {
        private final int[] permutation = new int[256];
        private final double xOffset;
        private final double yOffset;
        private final double zOffset;

        Perlin(int seed) {
            var random = new Random(seed);
            xOffset = random.nextDouble() * 256;
            yOffset = random.nextDouble() * 256;
            zOffset = random.nextDouble() * 256;
            for (int i = 0; i < permutation.length; i++) {
                permutation[i] = i;
            }
            for (int i = 0; i < permutation.length; i++) {
                int j = i + random.nextInt(permutation.length - i);
                int swap = permutation[i];
                permutation[i] = permutation[j];
                permutation[j] = swap;
            }
        }

        double noise(double x, double y, double z) {
            x += xOffset;
            y += yOffset;
            z += zOffset;
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Noise scale is too small for this selection");
            }
            double floorX = Math.floor(x), floorY = Math.floor(y), floorZ = Math.floor(z);
            int ix = (int) (floorX % 256);
            int iy = (int) (floorY % 256);
            int iz = (int) (floorZ % 256);
            x -= floorX;
            y -= floorY;
            z -= floorZ;
            double u = fade(x);
            double v = fade(y);
            double w = fade(z);
            int a = permutation[ix & 255] + iy;
            int b = permutation[(ix + 1) & 255] + iy;
            int aa = permutation[a & 255] + iz;
            int ab = permutation[(a + 1) & 255] + iz;
            int ba = permutation[b & 255] + iz;
            int bb = permutation[(b + 1) & 255] + iz;
            double low = mix(v, mix(u, dot(aa, x, y, z), dot(ba, x - 1, y, z)),
                    mix(u, dot(ab, x, y - 1, z), dot(bb, x - 1, y - 1, z)));
            double high = mix(v, mix(u, dot(aa + 1, x, y, z - 1), dot(ba + 1, x - 1, y, z - 1)),
                    mix(u, dot(ab + 1, x, y - 1, z - 1), dot(bb + 1, x - 1, y - 1, z - 1)));
            return mix(w, low, high);
        }

        private double dot(int index, double x, double y, double z) {
            int h = permutation[index & 255] & 15;
            double a = h < 8 ? x : y;
            double b = h < 4 ? y : h == 12 || h == 14 ? x : z;
            return ((h & 1) == 0 ? a : -a) + ((h & 2) == 0 ? b : -b);
        }

        private static double fade(double t) {
            return t * t * t * (t * (6 * t - 15) + 10);
        }

        private static double mix(double t, double from, double to) {
            return from + t * (to - from);
        }
    }

    private static BlockBox bounds(Set<BlockPos> input) {
        var box = BlockBox.of(input.iterator().next());
        for (var p : input) {
            box = box.include(p);
        }
        return box;
    }

    @FunctionalInterface
    private interface Line {
        void apply(int base, int stride, int size);
    }

    private record Grid(BlockBox box) {
        int volume() {
            return box.sizeX() * box.sizeZ() * box.sizeY();
        }

        int index(BlockPos p) {
            var min = box.min();
            return p.getX() - min.getX()
                    + box.sizeX() * (p.getZ() - min.getZ() + box.sizeZ() * (p.getY() - min.getY()));
        }

        boolean interior(BlockPos p, int radius) {
            return p.getX() - radius >= box.min().getX() && p.getX() + radius <= box.max().getX()
                    && p.getY() - radius >= box.min().getY() && p.getY() + radius <= box.max().getY()
                    && p.getZ() - radius >= box.min().getZ() && p.getZ() + radius <= box.max().getZ();
        }

        void lines(Line line) {
            int w = box.sizeX();
            int d = box.sizeZ();
            int h = box.sizeY();
            for (int y = 0; y < h; y++) {
                int start = w * d * y;
                for (int z = 0; z < d; z++) {
                    line.apply(start + w * z, 1, w);
                }
                for (int x = 0; x < w; x++) {
                    line.apply(start + x, w, d);
                }
            }
            for (int i = 0; i < w * d; i++) {
                line.apply(i, w * d, h);
            }
        }
    }
}
