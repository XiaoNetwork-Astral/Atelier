package me.bluefunny.atelier.client.axiom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;

import com.google.gson.JsonObject;
import com.moulberry.axiom.operations.RebuildOperation.RebuildParameters;

import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.preview.PreviewFrame;
import me.bluefunny.atelier.client.preview.PreviewGeometry;

/** Derive arrival times locally. A native rebuild would clear the user's blocks before replaying. */
final class RebuildPlayback {
    private record Arrival(BlockPos pos, double seconds) {
    }

    private final List<Arrival> path = new ArrayList<>();
    private final BlockBox area;
    private final long epoch;
    private int first;
    private static final double FLASH = .65;

    private static float time(JsonObject cfg, String key, double fallback) {
        return (float) Canvas.number(cfg, key, fallback, 0, 120);
    }

    RebuildPlayback(Canvas canvas, JsonObject cfg) {
        var parameters = new RebuildParameters(time(cfg, "startDelay", .1), time(cfg, "maxDelay", 30),
                time(cfg, "airDelay", .12),
                time(cfg, "sameBlockDelay", .04), time(cfg, "differentBlockDelay", .075),
                time(cfg, "randomExtraDelay", .025),
                time(cfg, "horizontalDelayMultiplier", 1), time(cfg, "verticalDelayMultiplier", 1.25));
        area = canvas.area;
        var seed = cfg.has("at")
                ? canvas.point(cfg, "at")
                : canvas.source.keySet().stream()
                        .filter(canvas::selected).min(BlockPos::compareTo)
                        .orElseThrow(() -> new IllegalArgumentException("Empty playback"));
        var queue = new PriorityQueue<>(Comparator.comparingDouble(Arrival::seconds).thenComparing(Arrival::pos));
        var times = new HashMap<BlockPos, Double>();
        var random = Canvas.random(cfg);
        queue.add(new Arrival(seed, parameters.startDelay()));
        times.put(seed, (double) parameters.startDelay());

        double end = parameters.startDelay() + parameters.maxDelay();
        while (!queue.isEmpty()) {
            var current = queue.remove();
            var p = current.pos;
            if (times.get(p) < current.seconds) {
                continue;
            }

            var state = canvas.at(p);
            if (!state.isAir() && canvas.selected(p)) {
                path.add(current);
            }
            for (var d : Direction.values()) {
                var next = p.relative(d);
                if (!area.contains(next)) {
                    continue;
                }

                var other = canvas.at(next);
                double delay = other.isAir()
                        ? parameters.airDelay()
                        : other.is(state.getBlock()) ? parameters.sameBlockDelay() : parameters.differentBlockDelay();
                double weight = d.getAxis().isVertical()
                        ? parameters.verticalDelayMultiplier()
                        : parameters.horizontalDelayMultiplier();
                double arrival = Math.min(end,
                        current.seconds + delay * weight + random.nextDouble() * parameters.randomExtraDelay());
                if (arrival < times.getOrDefault(next, Double.POSITIVE_INFINITY)) {
                    times.put(next, arrival);
                    queue.add(new Arrival(next, arrival));
                }
            }
        }

        if (path.isEmpty()) {
            throw new IllegalArgumentException("Empty playback");
        }
        epoch = System.nanoTime();
    }

    int count() {
        return path.size();
    }

    BlockBox bounds() {
        return area;
    }

    double duration() {
        return path.getLast().seconds + FLASH;
    }

    boolean finished(long now) {
        return (now - epoch) * 1e-9 >= duration();
    }

    void draw(PreviewFrame context, long now) {
        double time = (now - epoch) * 1e-9;
        while (first < path.size() && time - path.get(first).seconds > FLASH) {
            first++;
        }

        int last = first;
        while (last < path.size() && path.get(last).seconds <= time) {
            last++;
        }
        if (first >= last) {
            return;
        }

        var lines = context.buffer(RenderTypes.linesTranslucentNoDepthWrite());
        var eye = context.camera.pos;
        for (int i = first; i < last; i += Math.max(1, (last - first + 511) / 512)) {
            var cell = path.get(i);
            if (eye.distanceToSqr(Vec3.atCenterOf(cell.pos)) > 96 * 96) {
                continue;
            }

            float a = (float) (1 - (time - cell.seconds) / FLASH);
            PreviewGeometry.lineBox(context.poses, lines, new AABB(cell.pos).inflate(.003), .6f + .4f * a,
                    .9f, 1f, a);
        }
    }
}
