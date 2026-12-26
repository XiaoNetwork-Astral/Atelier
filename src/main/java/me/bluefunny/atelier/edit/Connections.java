package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.material.FluidState;

import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.mixin.WallShape;

/** Resolve local shapes against the assembled design without notifying neighbors. */
public final class Connections implements BlockGetter {
    private static final Direction[] SIDES = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
    private static final Direction[] AFFECTED = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST,
            Direction.DOWN};
    private final ServerLevel level;
    private final Predicate<BlockPos> readable;
    private final Map<BlockPos, Edit> cells = new HashMap<>();

    private Connections(ServerLevel level, Predicate<BlockPos> readable) {
        this.level = level;
        this.readable = readable;
    }

    /** Accumulate only the cells whose shapes depend on this revision, even for distant pages. */
    public static final class Plan {
        private final Connections view;
        private final Function<BlockPos, Edit> prior;
        private final BiFunction<BlockPos, BlockState, Edit> neighbor;
        private final Map<BlockPos, Edit> affected = new HashMap<>();
        private final Map<BlockPos, Edit> surface = new HashMap<>();
        private final ArrayList<Edit> shapes = new ArrayList<>();

        public Plan(ServerLevel level, Predicate<BlockPos> readable, Function<BlockPos, Edit> prior,
                BiFunction<BlockPos, BlockState, Edit> neighbor) {
            view = new Connections(level, readable);
            this.prior = prior;
            this.neighbor = neighbor;
        }

        public void collect(List<Edit> added, Set<BlockPos> local, Set<BlockPos> replaced) {
            for (var edit : added) {
                if (shaped(edit)) {
                    shapes.add(edit);
                }
            }

            for (var pos : local) {
                for (var dir : AFFECTED) {
                    var other = pos.relative(dir);
                    if (local.contains(other) || replaced.contains(other) || !view.readable.test(other)) {
                        continue;
                    }

                    var old = prior.apply(other);
                    if (old != null) {
                        if (shaped(old)) {
                            affected.put(other, old);
                        }

                        continue;
                    }
                    var state = view.visible(other);
                    if (state == null || !PlacementRules.connected(state.getBlock())
                            || dir == Direction.DOWN && !(state.getBlock() instanceof WallBlock)) {
                        continue;
                    }

                    var edit = neighbor.apply(other, state);
                    if (edit != null) {
                        surface.put(other, edit);
                    }
                }
            }
        }

        public record Changes(Map<BlockPos, Edit> older, Map<BlockPos, Edit> current, Map<BlockPos, Edit> extra) {
        }

        public Changes finish(Function<BlockPos, Edit> added, Set<BlockPos> replaced) {
            affected.keySet().removeIf(replaced::contains);
            surface.keySet().removeIf(replaced::contains);
            shapes.addAll(affected.values());
            shapes.addAll(surface.values());
            var updates = new HashMap<BlockPos, Edit>();
            var changes = new HashMap<BlockPos, Edit>();
            var extra = new HashMap<BlockPos, Edit>();
            if (!shapes.isEmpty()) {
                view.lookup = pos -> replaced.contains(pos) ? added.apply(pos) : prior.apply(pos);
                // The wall below depends on the finalized shape of the block above.
                shapes.sort(Comparator.comparingInt((Edit e) -> e.pos().getY()).reversed());
                for (var edit : shapes) {
                    var state = view.resolveAt(edit);
                    if (state == edit.target().state()) {
                        continue;
                    }

                    var pos = edit.pos();
                    var next = new Edit(pos, edit.before(),
                            new BlockImage(state, edit.target().data(), edit.target().biome()),
                            edit.support(), edit.pinned());
                    view.cells.put(pos, next);
                    if (affected.containsKey(pos)) {
                        updates.put(pos, next);
                    } else if (surface.containsKey(pos)) {
                        extra.put(pos, next);
                    } else {
                        changes.put(pos, next);
                    }
                }
            }

            return new Changes(updates, changes, extra);
        }
    }

    private Function<BlockPos, Edit> lookup;

    /** Load a one-cell margin for rechecks. A hidden side is never added to the read set. */
    public static void fringe(Set<BlockPos> positions, Collection<BuildAction> actions, Predicate<BlockPos> readable) {
        for (var action : actions) {
            if (action.hasShapes()) {
                for (var edit : action.edits()) {
                    if (shaped(edit)) {
                        for (var side : Direction.values()) {
                            var pos = edit.pos().relative(side);
                            if (readable.test(pos)) {
                                positions.add(pos);
                            }
                        }
                    }
                }
            }
        }
    }

    public static Set<BlockPos> changedIn(ServerLevel level, List<Edit> edits,
            Function<BlockPos, Edit> snapshot, Predicate<BlockPos> readable) {
        var view = new Connections(level, readable);
        view.lookup = snapshot;
        var changed = new LinkedHashSet<BlockPos>();
        for (var edit : edits) {
            if (shaped(edit) && view.resolveAt(edit) != edit.target().state()) {
                changed.add(edit.pos());
            }
        }

        return changed;
    }

    /** Check both the projected connections and the actual external supports of this design. */
    public static Set<BlockPos> changed(ServerLevel level, Collection<BuildAction> actions,
            Predicate<BlockPos> readable) {
        if (actions.stream().noneMatch(BuildAction::hasShapes)) {
            return Set.of();
        }

        var view = new Connections(level, readable);
        var shapes = new ArrayList<Edit>();
        var nearby = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (var action : actions) {
            if (action.hasShapes()) {
                for (var edit : action.edits()) {
                    if (shaped(edit)) {
                        shapes.add(edit);
                        view.cells.put(edit.pos(), edit);

                        for (var side : Direction.values()) {
                            nearby.add(edit.pos().relative(side).asLong());
                        }
                    }
                }
            }
        }

        for (var action : actions) {
            for (var edit : action.edits()) {
                if (nearby.contains(edit.pos().asLong())) {
                    view.cells.put(edit.pos(), edit);
                }
            }
        }

        var changed = new LinkedHashSet<BlockPos>();
        for (var edit : shapes) {
            if (view.resolveAt(edit) != edit.target().state()) {
                changed.add(edit.pos());
            }
        }

        return changed;
    }

    public static boolean shaped(Edit edit) {
        return edit.pinned() != null && PlacementRules.connected(edit.target().state().getBlock());
    }

    private BlockState visible(BlockPos pos) {
        if (!readable.test(pos)) {
            return null;
        }
        var edit = cells.get(pos);
        if (edit == null && lookup != null) {
            edit = lookup.apply(pos);
        }

        if (edit != null) {
            return edit.target().state();
        }
        if (level.isOutsideBuildHeight(pos)) {
            return Blocks.AIR.defaultBlockState();
        }

        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    private BlockState resolveAt(Edit edit) {
        var pos = edit.pos();
        return resolve(this, pos, edit.target().state(), this::visible, edit.pinned());
    }

    public static BlockState update(BlockGetter view, BlockPos pos) {
        var state = view.getBlockState(pos);
        if (!PlacementRules.connected(state.getBlock())) {
            return state;
        }

        return resolve(view, pos, state, view::getBlockState, Set.of());
    }

    private static BlockState resolve(BlockGetter access, BlockPos pos, BlockState initial,
            Function<BlockPos, BlockState> neighbors, Set<String> pinned) {
        var state = initial;
        var block = state.getBlock();
        if (block instanceof FenceGateBlock) {
            if (pinned.contains(FenceGateBlock.IN_WALL.getName())) {
                return state;
            }

            var side = state.getValue(FenceGateBlock.FACING).getClockWise();
            var a = neighbors.apply(pos.relative(side));
            var b = neighbors.apply(pos.relative(side.getOpposite()));
            return a == null || b == null
                    ? state
                    : state.setValue(FenceGateBlock.IN_WALL, a.is(BlockTags.WALLS) || b.is(BlockTags.WALLS));
        }

        var wall = block instanceof WallBlock ? (WallShape) block : null;
        var sides = wall == null ? null : new boolean[4];
        for (int i = 0; i < SIDES.length; i++) {
            var dir = SIDES[i];
            var neighbor = pos.relative(dir);
            var other = neighbors.apply(neighbor);
            var name = dir.getName();
            var property = block.getStateDefinition().getProperty(name);
            if (property == null) {
                continue;
            }
            if (other == null || pinned.contains(name)) {
                if (wall != null) {
                    if (other == null) {
                        return initial;
                    }

                    sides[i] = state
                            .getValue(property) != WallSide.NONE;
                }
                continue;
            }

            var face = dir.getOpposite();
            boolean solid = other.isFaceSturdy(access, neighbor, face);
            if (wall != null) {
                sides[i] = wall.atelier$connects(other, solid, face);
                continue;
            }

            boolean joins = block instanceof FenceBlock fence
                    ? fence.connectsTo(other, solid, face)
                    : ((IronBarsBlock) block).attachsTo(other, solid);
            if (property instanceof BooleanProperty prop) {
                state = state.setValue(prop, joins);
            }
        }

        if (wall != null) {
            var above = neighbors.apply(pos.above());
            if (above == null) {
                return initial;
            }

            var cap = above.getCollisionShape(access, pos.above()).getFaceShape(Direction.DOWN);
            state = wall.atelier$sides(initial, sides[0], sides[1], sides[2], sides[3], cap);
            for (var key : state.getProperties()) {
                if (pinned.contains(key.getName())) {
                    state = restore(state, initial, key);
                }
            }

            if (!pinned.contains("up")) {
                state = state.setValue(WallBlock.UP, wall.atelier$post(state, above, cap));
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState restore(BlockState state, BlockState original,
            Property<T> property) {
        return state.setValue(property, original.getValue(property));
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        var state = visible(pos);
        return state == null ? Blocks.AIR.defaultBlockState() : state;
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public int getHeight() {
        return level.getHeight();
    }

    @Override
    public int getMinBuildHeight() {
        return level.getMinBuildHeight();
    }
}
