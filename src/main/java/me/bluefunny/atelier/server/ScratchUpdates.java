package me.bluefunny.atelier.server;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.PriorityQueue;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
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

    void removeEdited(BlockPos base, ScratchCells<?> changes) {
        blocks.removeIf(t -> changes.get(t.pos().subtract(base)) != null);
        fluids.removeIf(t -> changes.get(t.pos().subtract(base)) != null);
        queued.removeIf(k -> changes.get(k.pos.subtract(base)) != null);
        events.removeIf(e -> changes.get(e.pos.subtract(base)) != null);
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

    void tick(ServerLevel level, long elapsed) {
        while (!blocks.isEmpty() && blocks.peek().triggerTick() <= elapsed) {
            var t = blocks.remove();
            queued.remove(new Key(t.pos(), t.type()));
            if (!ScratchSpace.neighbor(level, t.pos())) {
                return;
            }

            var state = level.getBlockState(t.pos());
            if (state.is(t.type())) {
                state.tick(level, t.pos(), level.getRandom());
            }
        }

        while (!fluids.isEmpty() && fluids.peek().triggerTick() <= elapsed) {
            var t = fluids.remove();
            queued.remove(new Key(t.pos(), t.type()));
            if (!ScratchSpace.neighbor(level, t.pos())) {
                return;
            }

            var state = level.getBlockState(t.pos());
            var fluid = state.getFluidState();
            if (fluid.getType() == t.type()) {
                fluid.tick(level, t.pos(), state);
            }
        }
    }

    void event(BlockPos pos, Block block, int type, int data) {
        events.add(new Event(pos.immutable(), block, type, data));
    }

    void events(ServerLevel level) {
        while (!events.isEmpty()) {
            var event = events.removeFirst();
            if (!ScratchSpace.neighbor(level, event.pos)) {
                return;
            }

            var state = level.getBlockState(event.pos);
            if (state.is(event.block)) {
                state.triggerEvent(level, event.pos, event.type, event.data);
            }
        }
    }
}
