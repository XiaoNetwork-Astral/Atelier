package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.JsonObject;
import com.moulberry.axiom.funcinterfaces.IntIntIntFloatConsumer;
import com.moulberry.axiom.rasterization.Rasterization3D;
import com.moulberry.axiom.utils.GaussianBlurTable;

import org.joml.Vector3f;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import me.bluefunny.atelier.geometry.CanvasStroke;
import me.bluefunny.atelier.protocol.Values;

/** Computes sculpt influence against the canvas input before staging any edits. */
final class SculptDraw {
    private final Canvas canvas;
    private final Predicate<BlockPos> source;
    private final boolean invert;
    private final boolean maskY;
    private final int radius;
    private final float radiusSquared;
    private final float strength;
    private final float[] blur;
    private final BlockPos min;
    private final BlockPos max;
    private final Field influence = new Field();
    private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
    private final IntArrayList seeds = new IntArrayList();
    private final List<BlockState> materials;
    private final Vector3f start = new Vector3f(.5F, .5F, .5F);
    private final Vector3f end = new Vector3f();
    private final IntIntIntFloatConsumer accumulate = this::accumulate;
    private int seedX;
    private int seedY;
    private int seedZ;
    private BlockState material;
    private long materialSource;

    static void apply(Canvas canvas, JsonObject cfg) {
        int radius = Canvas.radius(cfg);
        boolean invert = Values.flag(cfg, "invert", false);
        boolean maskY = Values.flag(cfg, "maskY", false);
        boolean denoise = Values.flag(cfg, "denoise", true);
        float strength = (float) Canvas.number(cfg, "strength", .5, 0, 32);
        var source = canvas.source(cfg);
        String brush = Values.text(cfg, "brush", "sphere");
        List<BlockPos> path;
        Set<BlockPos> footprint = null;
        if (brush.equalsIgnoreCase("sphere")) {
            Values.integer(cfg, "brushHeight", radius, 0, 32);
            path = canvas.path(cfg);
        } else {
            // Non-spherical Atelier brushes constrain the destination, not the normal samples.
            var stroke = canvas.stroke(cfg);
            path = stroke.path();
            footprint = stroke.cells();
            canvas.cost(footprint.size());
        }
        if (strength == 0 || radius == 0) {
            return;
        }
        new SculptDraw(canvas, source, radius, strength, invert, maskY, denoise).trace(path, footprint);
    }

    private SculptDraw(Canvas canvas, Predicate<BlockPos> source, int radius, float strength,
            boolean invert, boolean maskY, boolean denoise) {
        this.canvas = canvas;
        this.source = source;
        this.invert = invert;
        this.maskY = maskY;
        this.radius = radius;
        radiusSquared = (radius + .5F) * (radius + .5F);
        this.strength = strength;
        blur = new GaussianBlurTable(denoise ? .5F : 0, .1F).getTable();
        min = canvas.area.min();
        max = canvas.area.max();
        materials = invert ? null : new ArrayList<>();
    }

    private void trace(List<BlockPos> path, Set<BlockPos> footprint) {
        var centers = CanvasStroke.path(path);
        while (centers.hasNext()) {
            canvas.cost(1);
            stamp(centers.next());
        }
        if (influence.isEmpty()) {
            return;
        }

        var field = influence;
        if (blur.length > 1) {
            field = blur(blur(blur(field, 0), 2), 1);
        }
        float threshold = .08F + blur[blur.length / 2] * .87F;
        var writes = new LinkedHashMap<BlockPos, BlockState>();
        field.forEach((x, y, z, weight) -> {
            canvas.cost(1);
            if (weight.total < threshold) {
                return;
            }
            probe.set(x, y, z);
            if (!canvas.selected(probe) || footprint != null && !footprint.contains(probe)) {
                return;
            }
            if (!canvas.known(probe)) {
                throw new IllegalArgumentException("Unknown sculpt target at " + probe.toShortString());
            }
            var before = canvas.at(probe);
            var after = invert ? Canvas.AIR : weight.material;
            if (before.is(Blocks.VOID_AIR) || before == after) {
                return;
            }
            var destination = probe.immutable();
            if (!invert) {
                long key = weight.source;
                probe.set(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key));
                Landscape.noEntity(canvas, probe);
            }
            Landscape.stage(canvas, writes, destination, after);
        });
        Landscape.commit(canvas, writes);
    }

    private void stamp(BlockPos center) {
        int width = 2 * radius + 1;
        canvas.cost(width * width * width);
        seeds.clear();
        if (!invert) {
            materials.clear();
        }
        long nx = 0, ny = 0, nz = 0;
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    if (x * x + y * y + z * z >= radiusSquared) {
                        continue;
                    }
                    probe.set(center.getX() + x, center.getY() + y, center.getZ() + z);
                    canvas.inside(probe);
                    var state = canvas.known(probe) ? canvas.at(probe) : null;
                    if (state == null || state.is(Blocks.VOID_AIR)) {
                        throw new IllegalArgumentException("Unknown sculpt sample at " + probe.toShortString());
                    }
                    boolean seed;
                    if (invert) {
                        seed = !canvas.collision(probe) || !source.test(probe);
                        if (!seed) {
                            continue;
                        }
                    } else {
                        boolean matches = source.test(probe);
                        seed = matches && canvas.collision(probe);
                        if (matches && !seed) {
                            continue;
                        }
                    }
                    // Rejected sources affect the normal in either mode but only seed removal.
                    nx -= x;
                    ny -= y;
                    nz -= z;
                    if (seed) {
                        seeds.add(x);
                        seeds.add(y);
                        seeds.add(z);
                        if (!invert) {
                            materials.add(state);
                        }
                    }
                }
            }
        }
        if (seeds.isEmpty() || maskY && ny == 0) {
            return;
        }
        long lengthSquared = nx * nx + ny * ny + nz * nz;
        if (lengthSquared == 0) {
            return;
        }
        double length = Math.sqrt(lengthSquared);
        float dx = maskY ? 0 : (float) (nx / length);
        float dy = (float) (ny / length);
        float dz = maskY ? 0 : (float) (nz / length);
        canvas.cost(seeds.size() / 3);
        for (int i = 0; i < seeds.size(); i += 3) {
            int x = seeds.getInt(i), y = seeds.getInt(i + 1), z = seeds.getInt(i + 2);
            float reach = (float) Math.sqrt(radiusSquared - (x * x + y * y + z * z)) * strength;
            seedX = center.getX() + x;
            seedY = center.getY() + y;
            seedZ = center.getZ() + z;
            if (!invert) {
                material = materials.get(i / 3);
                materialSource = BlockPos.asLong(seedX, seedY, seedZ);
            }
            // Rasterize relative to the seed so fractional weights survive large world coordinates.
            end.set(start.x + dx * reach, start.y + dy * reach, start.z + dz * reach);
            Rasterization3D.xiaolinWu(start, end, accumulate);
        }
    }

    private void accumulate(int x, int y, int z, float amount) {
        canvas.cost(1);
        int px = seedX + x, py = seedY + y, pz = seedZ + z;
        int pad = blur.length / 2;
        if (amount < .01 || px < min.getX() - pad || px > max.getX() + pad
                || py < min.getY() - pad || py > max.getY() + pad
                || pz < min.getZ() - pad || pz > max.getZ() + pad) {
            return;
        }
        var weight = influence.at(px, py, pz);
        weight.total += amount;
        if (!invert) {
            weight.vote(material, materialSource, amount / (x * x + y * y + z * z + .25F));
        }
    }

    // Clip only the axis being blurred; its out-of-bounds inputs may still affect an in-bounds output.
    private Field blur(Field input, int axis) {
        var output = new Field();
        int pad = blur.length / 2;
        input.forEach((x, y, z, from) -> {
            canvas.cost(blur.length);
            for (int i = -pad; i <= pad; i++) {
                int px = axis == 0 ? x + i : x;
                int py = axis == 1 ? y + i : y;
                int pz = axis == 2 ? z + i : z;
                if (axis == 0 && (px < min.getX() || px > max.getX())
                        || axis == 1 && (py < min.getY() || py > max.getY())
                        || axis == 2 && (pz < min.getZ() || pz > max.getZ())) {
                    continue;
                }
                var to = output.at(px, py, pz);
                float multiplier = blur[i + pad];
                to.total += from.total * multiplier;
                if (!invert) {
                    to.vote(from.material, from.source, from.balance * multiplier);
                }
            }
        });
        return output;
    }

    // Traverse by section and then in local z/y/x order, as the native blur does.
    private static final class Field {
        private final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
        private Section last;
        private long lastKey;

        boolean isEmpty() {
            return sections.isEmpty();
        }

        Weight at(int x, int y, int z) {
            long key = BlockPos.asLong(x >> 4, y >> 4, z >> 4);
            if (last == null || lastKey != key) {
                last = sections.get(key);
                if (last == null) {
                    last = new Section();
                    sections.put(key, last);
                }
                lastKey = key;
            }
            int index = (x & 15) | (y & 15) << 4 | (z & 15) << 8;
            var weight = last.weights.get(index);
            if (weight == null) {
                weight = new Weight();
                last.weights.put(index, weight);
                last.occupied.set(index);
            }
            return weight;
        }

        void forEach(WeightedCell consumer) {
            var entries = sections.long2ObjectEntrySet().fastIterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                long key = entry.getLongKey();
                int x = BlockPos.getX(key) << 4, y = BlockPos.getY(key) << 4, z = BlockPos.getZ(key) << 4;
                var section = entry.getValue();
                for (int i = section.occupied.nextSetBit(0); i >= 0; i = section.occupied.nextSetBit(i + 1)) {
                    consumer.accept(x + (i & 15), y + (i >> 4 & 15), z + (i >> 8), section.weights.get(i));
                }
            }
        }

        private static final class Section {
            private final Int2ObjectOpenHashMap<Weight> weights = new Int2ObjectOpenHashMap<>();
            private final BitSet occupied = new BitSet();
        }

        @FunctionalInterface
        private interface WeightedCell {
            void accept(int x, int y, int z, Weight weight);
        }
    }

    // Density and the distance-weighted native majority vote are independent.
    private static final class Weight {
        private float total;
        private float balance;
        private BlockState material;
        private long source;

        void vote(BlockState candidate, long at, float amount) {
            if (material == candidate) {
                balance += amount;
            } else {
                balance -= amount;
                if (balance <= 0) {
                    material = candidate;
                    source = at;
                    balance = -balance;
                }
            }
        }
    }
}
