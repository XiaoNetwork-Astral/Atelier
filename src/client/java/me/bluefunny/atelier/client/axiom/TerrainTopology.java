package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;

/** Discrete terrain edits with explicitly bounded sources and destinations. */
final class TerrainTopology {
    private static final Direction[] FACES = Direction.values();

    private TerrainTopology() {
    }

    static void roughen(Canvas c, JsonObject cfg, Set<BlockPos> cells) {
        boolean add = Values.flag(cfg, "addBlocks", true);
        boolean remove = Values.flag(cfg, "removeBlocks", true);
        int minimum = Values.integer(cfg, "minFaces", 1, 1, 6);
        double ratio = Canvas.number(cfg, "ratio", .2, 0, 1);
        var rng = Canvas.random(cfg);
        var source = c.source(cfg);
        if ((!add && !remove) || ratio == 0) {
            return;
        }

        var field = new RoughField(c, minimum, rng, source);
        for (var p : cells) {
            c.cost(1);
            if (!source.test(p) || !c.collision(p)) {
                continue;
            }
            boolean exposed = false;
            for (var d : FACES) {
                c.cost(1);
                var q = c.inside(p.relative(d));
                if (!vacant(c, q)) {
                    continue;
                }
                exposed = true;
                if (add && c.selected(q)) {
                    field.candidate(q, true);
                }
            }
            if (remove && exposed && c.selected(p)) {
                field.candidate(p, false);
            }
        }
        field.finish(ratio / (add && remove ? 2 : 1));
    }

    private static final class Candidate {
        final BlockPos position;
        final boolean add;
        int slot = -1;
        boolean used;

        Candidate(BlockPos position, boolean add) {
            this.position = position;
            this.add = add;
        }
    }

    private static final class RoughField {
        private final Canvas canvas;
        private final int minimum;
        private final Random rng;
        private final Predicate<BlockPos> source;
        private final Map<BlockPos, Candidate> candidates = new LinkedHashMap<>();
        private final ArrayList<Candidate> additions = new ArrayList<>();
        private final ArrayList<Candidate> removals = new ArrayList<>();
        private final Map<BlockPos, BlockState> writes = new LinkedHashMap<>();
        private int addCount;

        RoughField(Canvas canvas, int minimum, Random rng, Predicate<BlockPos> source) {
            this.canvas = canvas;
            this.minimum = minimum;
            this.rng = rng;
            this.source = source;
        }

        void candidate(BlockPos p, boolean add) {
            if (!candidates.containsKey(p)) {
                candidates.put(p, new Candidate(p, add));
                if (add) {
                    addCount++;
                }
            }
        }

        void finish(double ratio) {
            int grow = (int) Math.round(addCount * ratio);
            int erode = (int) Math.round((candidates.size() - addCount) * ratio);
            if (grow == 0 && erode == 0) {
                return;
            }
            for (var candidate : candidates.values()) {
                if (candidate.add ? grow > 0 : erode > 0) {
                    refresh(candidate);
                }
            }
            while (true) {
                boolean canAdd = grow > 0 && !additions.isEmpty();
                boolean canRemove = erode > 0 && !removals.isEmpty();
                if (!canAdd && !canRemove) {
                    break;
                }
                boolean add = canAdd && (!canRemove || rng.nextBoolean());
                var pool = add ? additions : removals;
                var candidate = pool.get(rng.nextInt(pool.size()));
                var p = candidate.position;
                var state = add ? material(p) : Canvas.AIR;
                Landscape.stage(canvas, writes, p, state);
                candidate.used = true;
                drop(pool, candidate);
                if (add) {
                    grow--;
                } else {
                    erode--;
                }
                // Toggling this cell can only change the face counts of its direct neighbours.
                canvas.cost(FACES.length);
                for (var d : FACES) {
                    var neighbour = candidates.get(p.relative(d));
                    if (neighbour != null && !neighbour.used && (neighbour.add ? grow > 0 : erode > 0)) {
                        refresh(neighbour);
                    }
                }
            }
            Landscape.commit(canvas, writes);
        }

        private void refresh(Candidate candidate) {
            var pool = candidate.add ? additions : removals;
            int faces = 0;
            boolean usable = !candidate.add;
            for (var d : FACES) {
                canvas.cost(1);
                var q = canvas.inside(candidate.position.relative(d));
                var next = writes.get(q);
                boolean solid = next == null ? canvas.collision(q) : !next.isAir();
                if (candidate.add ? solid : !solid && !canvas.at(q).is(Blocks.VOID_AIR)) {
                    faces++;
                    usable |= candidate.add && (next != null || source.test(q));
                    if (faces >= minimum && usable) {
                        if (candidate.slot < 0) {
                            candidate.slot = pool.size();
                            pool.add(candidate);
                        }
                        return;
                    }
                }
            }
            if (candidate.slot >= 0) {
                drop(pool, candidate);
            }
        }

        private BlockState material(BlockPos p) {
            int seen = 0;
            BlockState picked = null;
            BlockPos origin = null;
            for (var d : FACES) {
                canvas.cost(1);
                var q = canvas.inside(p.relative(d));
                var next = writes.get(q);
                if (next == null ? source.test(q) && canvas.collision(q) : !next.isAir()) {
                    if (++seen == 1 || rng.nextInt(seen) == 0) {
                        picked = next != null ? next : canvas.at(q);
                        origin = next != null ? null : q;
                    }
                }
            }
            if (origin != null) {
                Landscape.noEntity(canvas, origin);
            }
            return picked;
        }

        private static void drop(ArrayList<Candidate> pool, Candidate candidate) {
            var last = pool.removeLast();
            if (last != candidate) {
                pool.set(candidate.slot, last);
                last.slot = candidate.slot;
            }
            candidate.slot = -1;
        }
    }

    static void blend(Canvas c, JsonObject cfg, Canvas.Stroke stroke) {
        boolean spread = Canvas.choice(cfg, "mode", "spread", "warp").equals("spread");
        boolean surface = Values.flag(cfg, "surface", true);
        int distance = Values.integer(cfg, "distance", 4, 1, 64);
        double power = Canvas.number(cfg, "spreadPower", .75, 0, 16);
        var edge = cfg.get("falloff");
        double falloff = edge == null
                ? 0
                : edge.isJsonPrimitive() && edge.getAsJsonPrimitive().isBoolean()
                        ? (edge.getAsBoolean() ? 1 : 0)
                        : Canvas.number(edge, "falloff", 0, 1);
        var rng = Canvas.random(cfg);
        var source = c.source(cfg);
        if (spread && power < .01) {
            return;
        }

        var index = new BlendIndex(distance, rng);
        var targets = new ArrayList<BlendCell>();
        for (var p : stroke.cells()) {
            c.cost(1);
            var state = c.at(p);
            if (state.isAir()) {
                continue;
            }
            boolean target = c.selected(p);
            boolean from = source.test(p);
            if ((spread ? !target || !from : !target && !from) || surface && !surface(c, p)) {
                continue;
            }
            var cell = new BlendCell(p, state);
            if (from) {
                index.add(cell);
            }
            if (target) {
                targets.add(cell);
            }
        }
        if (index.bins.isEmpty() || targets.isEmpty()) {
            return;
        }

        var edgeDistance = falloff == 0 ? null : new Landscape.StrokeDistance(stroke);
        var field = spread ? null : Paint.noise(cfg);
        var writes = new LinkedHashMap<BlockPos, BlockState>();
        for (var cell : targets) {
            c.cost(1);
            if (cell.paired) {
                continue;
            }
            var p = cell.position;
            int span = edgeDistance == null
                    ? distance
                    : Math.max(1, (int) Math.round(distance * (1 - falloff * Canvas.unit(edgeDistance.at(c, p)))));
            int x = p.getX();
            int y = p.getY();
            int z = p.getZ();
            if (spread) {
                double desired = Math.round(span * Math.pow(rng.nextDouble(), 1 / power));
                var peer = index.pick(c, x, y, z, desired, span);
                cell.paired = true;
                peer.paired = true;
                if (cell.state != peer.state) {
                    Landscape.stage(c, writes, p, peer.state);
                    Landscape.stage(c, writes, peer.position, cell.state);
                }
            } else {
                double step = span / Math.sqrt(3);
                double sx = x + step * signed(field.evaluate(x, y, z));
                double sy = y + step * signed(field.evaluate(x + 921, y - 77, z));
                double sz = z + step * signed(field.evaluate(x - 128, y, z + 151));
                var peer = index.pick(c, sx, sy, sz, 0, span * 2);
                if (peer != null && peer.state != cell.state) {
                    Landscape.noEntity(c, peer.position);
                    Landscape.stage(c, writes, p, peer.state);
                }
            }
        }
        Landscape.commit(c, writes);
    }

    private static double signed(double noise) {
        return 2 * Canvas.unit(noise) - 1;
    }

    private static boolean vacant(Canvas c, BlockPos p) {
        return !c.at(p).is(Blocks.VOID_AIR) && !c.collision(p);
    }

    private static boolean surface(Canvas c, BlockPos p) {
        if (!c.collision(p)) {
            return false;
        }
        BlockPos unread = null;
        for (var d : FACES) {
            c.cost(1);
            var q = p.relative(d);
            if (!c.area.contains(q)) {
                unread = q;
            } else if (vacant(c, q)) {
                return true;
            }
        }
        if (unread != null) {
            c.inside(unread);
        }
        return false;
    }

    private static final class BlendCell {
        final BlockPos position;
        final BlockState state;
        boolean paired;

        BlendCell(BlockPos position, BlockState state) {
            this.position = position;
            this.state = state;
        }
    }

    private static final class BlendIndex {
        private final int width;
        private final Random rng;
        private final Map<BlockPos, List<BlendCell>> bins = new HashMap<>();
        private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        BlendIndex(int width, Random rng) {
            this.width = width;
            this.rng = rng;
        }

        void add(BlendCell cell) {
            var p = cell.position;
            var bin = new BlockPos(Math.floorDiv(p.getX(), width), Math.floorDiv(p.getY(), width),
                    Math.floorDiv(p.getZ(), width));
            bins.computeIfAbsent(bin, key -> new ArrayList<>()).add(cell);
        }

        BlendCell pick(Canvas c, double x, double y, double z, double desired, int limit) {
            int x0 = (int) Math.floor((x - limit) / width);
            int y0 = (int) Math.floor((y - limit) / width);
            int z0 = (int) Math.floor((z - limit) / width);
            int x1 = (int) Math.floor((x + limit) / width);
            int y1 = (int) Math.floor((y + limit) / width);
            int z1 = (int) Math.floor((z + limit) / width);
            c.cost((x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1));
            double best = Double.POSITIVE_INFINITY;
            BlendCell picked = null;
            int tied = 0;
            for (int by = y0; by <= y1; by++) {
                for (int bz = z0; bz <= z1; bz++) {
                    for (int bx = x0; bx <= x1; bx++) {
                        var bin = bins.get(probe.set(bx, by, bz));
                        if (bin == null) {
                            continue;
                        }
                        c.cost(bin.size());
                        for (var entry : bin) {
                            if (entry.paired) {
                                continue;
                            }
                            double dx = entry.position.getX() - x;
                            double dy = entry.position.getY() - y;
                            double dz = entry.position.getZ() - z;
                            double squared = dx * dx + dy * dy + dz * dz;
                            if (squared > limit * limit) {
                                continue;
                            }
                            double score = desired == 0 ? squared : Math.abs(Math.sqrt(squared) - desired);
                            if (score < best) {
                                tied = 1;
                                best = score;
                                picked = entry;
                            } else if (score == best && rng.nextInt(++tied) == 0) {
                                picked = entry;
                            }
                        }
                    }
                }
            }
            return picked;
        }
    }
}
