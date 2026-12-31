package me.bluefunny.atelier.server;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.PriorityQueue;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.ScheduledTick;

/** Keep both vanilla schedulers on the lease clock, including across a pause or a second run. */
final class ScratchUpdates {
    private record Key(BlockPos pos, Object type) {
    }

    private record Event(BlockPos pos, Block block, int type, int data) {
    }

    private final PriorityQueue<ScheduledTick<Block>> blocks = new PriorityQueue<>(ScheduledTick.DRAIN_ORDER);
    private final PriorityQueue<ScheduledTick<Fluid>> fluids = new PriorityQueue<>(ScheduledTick.DRAIN_ORDER);
    private final Set<Key> queued = new HashSet<>();
    private final LinkedHashSet<Event> events = new LinkedHashSet<>();

    void clear() {
        blocks.clear();
        fluids.clear();
        queued.clear();
        events.clear();
    }

    void removeEdited(BlockPos base, ScratchCells<Boolean> changes) {
        blocks.removeIf(t -> edited(changes, base, t.pos()));
        fluids.removeIf(t -> edited(changes, base, t.pos()));
        queued.removeIf(k -> edited(changes, base, k.pos));
        events.removeIf(e -> edited(changes, base, e.pos));
    }

    private static boolean edited(ScratchCells<Boolean> changes, BlockPos base, BlockPos pos) {
        return changes.get(pos.getX() - base.getX(), pos.getY() - base.getY(), pos.getZ() - base.getZ()) != null;
    }

    boolean contains(BlockPos pos, Object type) {
        return queued.contains(new Key(pos, type));
    }

    void schedule(ScheduledTick<?> tick, long due) {
        var p = tick.pos().immutable();
        if (!queued.add(new Key(p, tick.type()))) {
            return;
        }
        if (tick.type() instanceof Block block) {
            blocks.add(new ScheduledTick<>(block, p, due, tick.priority(), tick.subTickOrder()));
        } else if (tick.type() instanceof Fluid fluid) {
            fluids.add(new ScheduledTick<>(fluid, p, due, tick.priority(), tick.subTickOrder()));
        }
    }

    void tick(ScratchTrial trial, long elapsed) {
        var level = trial.world;
        while (!blocks.isEmpty() && blocks.peek().triggerTick() <= elapsed) {
            var next = blocks.peek();
            if (!trial.beginCallback(next.pos(), "scheduled block tick")) {
                return;
            }
            blocks.remove();
            queued.remove(new Key(next.pos(), next.type()));

            var state = level.getBlockState(next.pos());
            if (state.is(next.type())) {
                state.tick(level, next.pos(), level.getRandom());
            }
            if (!trial.endCallback()) {
                return;
            }
        }

        while (!fluids.isEmpty() && fluids.peek().triggerTick() <= elapsed) {
            var next = fluids.peek();
            if (!trial.beginCallback(next.pos(), "scheduled fluid tick")) {
                return;
            }
            fluids.remove();
            queued.remove(new Key(next.pos(), next.type()));

            var state = level.getBlockState(next.pos());
            var fluid = state.getFluidState();
            if (fluid.getType() == next.type()) {
                fluid.tick(level, next.pos(), state);
            }
            if (!trial.endCallback()) {
                return;
            }
        }
    }

    void event(BlockPos pos, Block block, int type, int data) {
        events.add(new Event(pos.immutable(), block, type, data));
    }

    void events(ScratchTrial trial) {
        var level = trial.world;
        while (!events.isEmpty()) {
            var event = events.getFirst();
            if (!trial.beginCallback(event.pos, "block event")) {
                return;
            }
            events.removeFirst();

            var state = level.getBlockState(event.pos);
            if (state.is(event.block)) {
                state.triggerEvent(level, event.pos, event.type, event.data);
            }
            if (!trial.endCallback()) {
                return;
            }
        }
    }
}
