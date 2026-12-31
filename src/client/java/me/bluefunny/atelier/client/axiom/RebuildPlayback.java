package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.LongSupplier;

import com.google.gson.JsonObject;

import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.preview.PreviewFrame;
import me.bluefunny.atelier.client.preview.PreviewGeometry;

/** Derive arrival times locally. A native rebuild would clear the user's blocks before replaying. */
final class RebuildPlayback {
    record Arrival(BlockPos pos, double seconds) {
    }

    private static final double FLASH = .65;
    private final List<Arrival> path = new ArrayList<>();
    private final BlockBox area;
    private final double speed;
    private final long epoch;
    private int first;

    private static double time(JsonObject cfg, String key, double fallback) {
        return Canvas.number(cfg, key, fallback, 0, 120);
    }

    RebuildPlayback(Canvas canvas, JsonObject cfg, LongSupplier clock) {
        double start = time(cfg, "startDelay", .5);
        double maxWait = time(cfg, "maxDelay", .25);
        double air = time(cfg, "airDelay", 2);
        double same = time(cfg, "sameBlockDelay", .2);
        double different = time(cfg, "differentBlockDelay", .5);
        double jitter = time(cfg, "randomExtraDelay", .1);
        double horizontal = time(cfg, "horizontalDelayMultiplier", 1);
        double vertical = time(cfg, "verticalDelayMultiplier", 1);
        speed = Canvas.number(cfg, "speed", 1, .05, 20);
        area = canvas.area;
        var explicit = cfg.has("at") ? canvas.point(cfg, "at") : null;
        var random = Canvas.random(cfg);
        var queue = new PriorityQueue<>(Comparator.comparingDouble(Arrival::seconds).thenComparing(Arrival::pos));
        var center = new Vec3((area.min().getX() + (double) area.max().getX()) / 2,
                (area.min().getY() + (double) area.max().getY()) / 2,
                (area.min().getZ() + (double) area.max().getZ()) / 2);
        var byCenter = Comparator.<BlockPos>comparingDouble(
                p -> center.distanceToSqr(p.getX(), p.getY(), p.getZ())).thenComparing(p -> p);
        int size = area.sizeX() * area.sizeY() * area.sizeZ();
        canvas.cost(size);
        var traversable = new BitSet(size);
        var pending = new BitSet(size);
        var times = new double[size];
        Arrays.fill(times, Double.POSITIVE_INFINITY);
        BlockPos nearest = null;
        for (var p : BlockPos.betweenClosed(area.min(), area.max())) {
            if (!canvas.selected(p)) {
                continue;
            }
            var state = canvas.at(p);
            if (state.is(Blocks.VOID_AIR)) {
                continue;
            }
            int i = canvas.index(p);
            traversable.set(i);
            if (explicit != null ? explicit.equals(p) : state.is(Blocks.STRUCTURE_BLOCK)) {
                times[i] = start;
                queue.add(new Arrival(p.immutable(), start));
            }
            if (!state.isAir() && !state.is(Blocks.STRUCTURE_BLOCK)) {
                pending.set(i);
                if (nearest == null || byCenter.compare(p, nearest) < 0) {
                    nearest = p.immutable();
                }
            }
        }
        if (explicit != null && queue.isEmpty()) {
            throw new IllegalArgumentException("Playback start must be in the readable selection");
        }
        if (nearest == null) {
            throw new IllegalArgumentException("Empty playback");
        }
        if (queue.isEmpty()) {
            times[canvas.index(nearest)] = start;
            queue.add(new Arrival(nearest, start));
        }

        // Keep the diffusion order; maxDelay caps the wait between visible arrivals, not the whole playback.
        double previous = start;
        double visible = start;
        List<BlockPos> fallback = null;
        int nextFallback = 0;
        var directions = Direction.values();
        while (!pending.isEmpty()) {
            if (queue.isEmpty()) {
                if (fallback == null) {
                    fallback = new ArrayList<>(pending.cardinality());
                    for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(i + 1)) {
                        fallback.add(position(i));
                    }
                    canvas.cost(fallback.size());
                    fallback.sort(byCenter);
                }
                BlockPos seed;
                do {
                    seed = fallback.get(nextFallback++);
                } while (!pending.get(canvas.index(seed)));
                double restart = path.isEmpty() ? start : previous + maxWait;
                times[canvas.index(seed)] = restart;
                queue.add(new Arrival(seed, restart));
            }

            var current = queue.remove();
            var p = current.pos;
            int index = canvas.index(p);
            canvas.cost(1);
            if (times[index] < current.seconds) {
                continue;
            }

            if (pending.get(index)) {
                pending.clear(index);
                visible += Math.min(maxWait, current.seconds - previous);
                previous = current.seconds;
                path.add(new Arrival(p, visible));
                if (pending.isEmpty()) {
                    break;
                }
            }

            var state = canvas.at(p);
            canvas.cost(directions.length);
            for (var d : directions) {
                var next = p.relative(d);
                if (!area.contains(next)) {
                    continue;
                }
                int i = canvas.index(next);
                if (!traversable.get(i) || times[i] <= current.seconds) {
                    continue;
                }

                var other = canvas.at(next);
                double delay = other.isAir() ? air : other.is(state.getBlock()) ? same : different;
                double weight = d.getAxis().isVertical() ? vertical : horizontal;
                double arrival = current.seconds + delay * weight + random.nextDouble() * jitter;
                if (arrival < times[i]) {
                    times[i] = arrival;
                    queue.add(new Arrival(next, arrival));
                }
            }
        }
        epoch = clock.getAsLong();
    }

    private BlockPos position(int index) {
        int width = area.sizeX();
        int depth = area.sizeZ();
        return area.min().offset(index % width, index / width / depth, index / width % depth);
    }

    Arrival arrival(int index) {
        return path.get(index);
    }

    int count() {
        return path.size();
    }

    BlockBox bounds() {
        return area;
    }

    double duration() {
        return (path.getLast().seconds + FLASH) / speed;
    }

    boolean finished(long now) {
        return (now - epoch) * 1e-9 >= duration();
    }

    void draw(PreviewFrame context, long now) {
        double time = (now - epoch) * 1e-9 * speed;
        while (first < path.size() && time >= path.get(first).seconds + FLASH) {
            first++;
        }
        if (first == path.size() || path.get(first).seconds > time) {
            return;
        }

        var lines = context.buffer(RenderTypes.linesTranslucentNoDepthWrite());
        var eye = context.camera.pos;
        for (int i = first; i < path.size(); i++) {
            var cell = path.get(i);
            if (cell.seconds > time) {
                break;
            }
            if (eye.distanceToSqr(Vec3.atCenterOf(cell.pos)) > 96 * 96) {
                continue;
            }

            float a = (float) (1 - (time - cell.seconds) / FLASH);
            PreviewGeometry.lineBox(context.poses, lines, new AABB(cell.pos).inflate(.003), .6f + .4f * a,
                    .9f, 1f, a);
        }
    }
}
