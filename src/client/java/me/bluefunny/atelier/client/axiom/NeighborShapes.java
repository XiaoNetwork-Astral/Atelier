package me.bluefunny.atelier.client.axiom;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;

/** One native shape pass over the original canvas states; no simulated world ticks. */
final class NeighborShapes {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Class<?>[] UPDATE_PARAMETERS = {
            BlockState.class, LevelReader.class, ScheduledTickAccess.class, BlockPos.class,
            Direction.class, BlockPos.class, BlockState.class, RandomSource.class
    };
    private static final ClassValue<Boolean> UPDATES_SHAPE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            // BlockBehaviour's base implementation returns the incoming state without reading neighbors.
            // Match the descriptor so this is independent of whether method names are remapped.
            if (type == BlockBehaviour.class) {
                return false;
            }
            for (var method : type.getDeclaredMethods()) {
                if (method.getReturnType() == BlockState.class
                        && Arrays.equals(method.getParameterTypes(), UPDATE_PARAMETERS)) {
                    return true;
                }
            }
            return get(type.getSuperclass());
        }
    };

    private NeighborShapes() {
    }

    static void apply(Canvas c) {
        var source = new Snapshot(c);
        var changes = new ArrayList<Change>();
        var area = c.area;
        c.cost(area.sizeX() * area.sizeY() * area.sizeZ());
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            if (!c.selected(pos)) {
                continue;
            }
            var before = source.getBlockState(pos);
            var after = source.update(pos, before);
            if (after != before) {
                source.requireNoBlockEntity(pos, before);
                changes.add(new Change(pos.immutable(), after));
            }
        }

        // An unknown dependency or exhausted budget must not leave a partial output layer.
        c.requireCost(changes.size());
        for (var change : changes) {
            c.put(change.pos(), change.state(), false);
        }
    }

    private record Change(BlockPos pos, BlockState state) {
    }

    private static final class Snapshot {
        private final Canvas canvas;
        private final LevelReader level = proxy(LevelReader.class, this::read);
        private final ScheduledTickAccess ticks = proxy(ScheduledTickAccess.class, this::schedule);
        private final RandomSource random = proxy(RandomSource.class, (proxy, method, args) -> {
            throw unsupported("requires random input unavailable in the snapshot");
        });
        private final BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();
        private BlockPos origin;
        private BlockState before;

        Snapshot(Canvas canvas) {
            this.canvas = canvas;
        }

        BlockState update(BlockPos pos, BlockState state) {
            if (!UPDATES_SHAPE.get(state.getBlock().getClass())) {
                return state;
            }
            origin = pos;
            before = state;
            for (var direction : DIRECTIONS) {
                neighbor.set(pos).move(direction);
                var next = state.updateShape(level, ticks, pos, direction, neighbor, getBlockState(neighbor), random);
                if (next.getBlock() != state.getBlock() && !UPDATES_SHAPE.get(next.getBlock().getClass())) {
                    return next;
                }
                state = next;
            }
            return state;
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
        }

        // Use native read-only derived queries when they can be computed from captured block and fluid states.
        private Object read(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            if (args != null && args.length == 1 && args[0] instanceof BlockPos pos) {
                var result = method.getReturnType();
                if (result == BlockState.class) {
                    return getBlockState(pos);
                }
                if (result == FluidState.class) {
                    return getBlockState(pos).getFluidState();
                }
                if (result == BlockEntity.class) {
                    requireNoBlockEntity(pos, getBlockState(pos));
                    return null;
                }
            }
            throw unsupported("requires world data unavailable in the snapshot");
        }

        private Object schedule(Object proxy, Method method, Object[] args) {
            // Enqueuing work is outside this pass. Do not emulate or expose a tick queue for reads.
            if (method.getReturnType() == void.class && args != null && args.length >= 3
                    && args[0] instanceof BlockPos && (args[1] instanceof Block || args[1] instanceof Fluid)) {
                return null;
            }
            throw unsupported("requires a tick queue unavailable in the snapshot");
        }

        private IllegalArgumentException unsupported(String reason) {
            return new IllegalArgumentException("Shape update for " + BuiltInRegistries.BLOCK.getKey(before.getBlock())
                    + " at " + origin.toShortString() + " " + reason + ". No edit submitted.");
        }

        private BlockState getBlockState(BlockPos pos) {
            canvas.cost(1);
            if (canvas.known(pos)) {
                var state = canvas.at(pos);
                if (!state.is(Blocks.VOID_AIR)) {
                    return state;
                }
            }
            throw new IllegalArgumentException("Shape input is unknown at " + pos.toShortString()
                    + ". Expand from/to by one block to include the required readable neighbors, "
                    + "and use a selector to retain the original write area. No edit submitted.");
        }

        private void requireNoBlockEntity(BlockPos pos, BlockState state) {
            if (state.hasBlockEntity() || canvas.entity(pos) == Canvas.ENTITY_PRESENT) {
                throw new IllegalArgumentException("Shape update requires unavailable block entity contents at "
                        + pos.toShortString() + ". No edit submitted.");
            }
        }
    }
}
