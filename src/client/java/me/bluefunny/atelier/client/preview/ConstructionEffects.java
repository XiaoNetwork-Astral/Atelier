package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.function.Predicate;

import com.google.gson.JsonArray;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** A single visual budget covers all actions. The server never waits for this queue. */
final class ConstructionEffects {
    private static final int LIMIT = 96;
    private static final long WAIT = 550_000_000L;

    private record Sample(Preview.Cell cell, long time) {
    }

    private final LinkedHashMap<BlockPos, Sample> pending = new LinkedHashMap<>();
    private final ArrayList<Sample> playing = new ArrayList<>();
    private long frame;

    void clear() {
        pending.clear();
        playing.clear();
    }

    void receive(JsonArray items, long now) {
        int index = 0;
        for (var item : items) {
            var point = item.getAsJsonArray();
            var pos = new BlockPos(point.get(0).getAsInt(), point.get(1).getAsInt(), point.get(2).getAsInt());
            var cell = new Preview.Cell(pos, Block.stateById(point.get(3).getAsInt()), index++);
            cell.replacing = point.size() > 4 && point.get(4).getAsBoolean();
            pending.putLast(pos, new Sample(cell, now));
            if (pending.size() > LIMIT * 2) {
                pending.pollFirstEntry();
            }
        }
    }

    void advance(long now, Vec3 camera, Predicate<Preview.Cell> visible, Predicate<Preview.Cell> observed) {
        frame = now;
        if (!playing.isEmpty()) {
            playing.removeIf(p -> now - p.time >= AssemblyWave.DURATION || pending.containsKey(p.cell.pos));
        }

        if (pending.isEmpty()) {
            return;
        }
        var ready = new ArrayList<Preview.Cell>();
        pending.values().removeIf(sample -> {
            if (now - sample.time > WAIT || !visible.test(sample.cell)) {
                return true;
            }
            if (!observed.test(sample.cell)) {
                return false;
            }

            ready.add(sample.cell);
            return true;
        });
        int available = Math.min(ready.size(), LIMIT - playing.size());
        if (available <= 0) {
            return;
        }
        // Large updates are sampled once. Never queue them behind an older animation.
        if (ready.size() > 16) {
            ready.sort(Comparator.comparingDouble(cell -> cell.box.distanceToSqr(camera)));
            available = Math.min(16, available);
        }
        var cells = ready.subList(0, available);
        AABB bounds = cells.getFirst().box;
        for (int i = 1; i < cells.size(); i++) {
            bounds = bounds.minmax(cells.get(i).box);
        }

        var wave = new AssemblyWave(cells, bounds, now);
        for (var cell : cells) {
            cell.wave = wave;
            playing.add(new Sample(cell, wave.start(cell.pos)));
        }
    }

    boolean isEmpty() {
        return pending.isEmpty() && playing.isEmpty();
    }

    int size() {
        return playing.size();
    }

    void visit(Preview.PlacementVisitor visitor) {
        for (var p : playing) {
            if (frame >= p.time) {
                visitor.draw(p.cell, (frame - p.time) / (double) AssemblyWave.DURATION);
            }
        }
    }
}
