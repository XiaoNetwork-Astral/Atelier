package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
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
import net.minecraft.world.level.chunk.LevelChunk;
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

    /** Keep one bit per candidate. Only the section being resolved needs expanded edits. */
    public static final class Plan implements AutoCloseable {
        private final Connections view;
        private final Function<BlockPos, Edit> prior;
        private final BiFunction<BlockPos, BlockState, Edit> neighbor;
        private final TreeMap<Long, BitSet> sections = new TreeMap<>(
                Comparator.<Long>comparingInt(id -> SectionPos.of(id).y()).reversed()
                        .thenComparingLong(Long::longValue));
        private final Map<BlockPos, Edit> older = new HashMap<>();
        private final Updates updates = new Updates();
        private SectionPos section;
        private BitSet candidates;
        private int index;
        private List<BlockPos> window = List.of();

        public Plan(ServerLevel level, Predicate<BlockPos> readable, Function<BlockPos, Edit> prior,
                BiFunction<BlockPos, BlockState, Edit> neighbor, BiConsumer<LevelChunk, BlockPos> observed) {
            view = new Connections(level, readable);
            view.observed = observed;
            this.prior = prior;
            this.neighbor = neighbor;
        }

        private void schedule(BlockPos pos) {
            long key = SectionPos.asLong(pos);
            var mask = candidates != null && section.asLong() == key
                    ? candidates
                    : sections.computeIfAbsent(key, ignored -> new BitSet());
            // A wall needs the final shape immediately above it. All vertical dependencies share x and z.
            mask.set((15 - (pos.getY() & 15)) << 8 | (pos.getZ() & 15) << 4 | pos.getX() & 15);
        }

        private Edit projected(BlockPos pos) {
            var edit = prior.apply(pos);
            // A physical change under a projected input invalidates this proposal even if a
            // separate survey acknowledges it before the next resolution slice.
            if (edit != null && view.observed != null && view.observe(pos) == null) {
                throw new IllegalStateException("Missing chunk for the previous preview. Retry.");
            }
            return edit;
        }

        public void collect(List<Edit> added, Set<BlockPos> local, Set<BlockPos> replaced) {
            for (var edit : added) {
                if (shaped(edit)) {
                    schedule(edit.pos());
                }
            }

            for (var pos : local) {
                for (var dir : AFFECTED) {
                    var other = pos.relative(dir);
                    if (local.contains(other) || replaced.contains(other) || !view.readable.test(other)) {
                        continue;
                    }

                    var old = projected(other);
                    if (old != null && !old.onlyBiome()) {
                        if (shaped(old)) {
                            schedule(other);
                        }
                        continue;
                    }
                    var state = view.visible(other);
                    if (state != null && PlacementRules.connected(state.getBlock())
                            && (dir != Direction.DOWN || state.getBlock() instanceof WallBlock)
                            && neighbor.apply(other, state) != null) {
                        schedule(other);
                    }
                }
            }
        }

        public Updates updates() {
            return updates;
        }

        public boolean pending() {
            return candidates != null || !sections.isEmpty();
        }

        private BlockPos cell(int i) {
            return new BlockPos(section.minBlockX() + (i & 15), section.minBlockY() + 15 - (i >> 8),
                    section.minBlockZ() + (i >> 4 & 15));
        }

        // The survey which found a candidate may have released its chunks many ticks ago.
        public List<BlockPos> window() {
            if (candidates == null) {
                var group = sections.pollFirstEntry();
                section = SectionPos.of(group.getKey());
                candidates = group.getValue();
                index = candidates.nextSetBit(0);
                var cells = new ArrayList<BlockPos>();
                cells.add(cell(index));
                for (var dir : SIDES) {
                    for (int i = index; i >= 0; i = candidates.nextSetBit(i + 1)) {
                        var other = cell(i).relative(dir);
                        if ((other.getX() >> 4 != section.x() || other.getZ() >> 4 != section.z())
                                && view.level.isInWorldBounds(other) && view.readable.test(other)) {
                            cells.add(other);
                            break;
                        }
                    }
                }
                window = List.copyOf(cells);
            }
            return window;
        }

        public void resolve(Function<BlockPos, Edit> added, SectionCells replaced, Set<BlockPos> excluded,
                Consumer<BlockPos> observed, BiConsumer<Long, Map<BlockPos, Edit>> write) {
            view.lookup = pos -> {
                if (replaced.contains(pos)) {
                    return added.apply(pos);
                }
                var old = older.get(pos);
                if (old == null) {
                    old = updates.find(pos);
                }
                return old == null ? projected(pos) : old;
            };

            long end = System.nanoTime() + 500_000L;
            do {
                var pos = cell(index);
                resolve(pos, added, replaced, excluded, observed);
                index = candidates.nextSetBit(index + 1);
            } while (index >= 0 && System.nanoTime() < end);
            if (index >= 0) {
                return;
            }

            if (!view.cells.isEmpty()) {
                write.accept(section.asLong(), view.cells);
                view.cells.clear();
            }
            if (!older.isEmpty()) {
                updates.append(older);
                older.clear();
            }
            candidates = null;
        }

        private void resolve(BlockPos pos, Function<BlockPos, Edit> added, SectionCells replaced,
                Set<BlockPos> excluded, Consumer<BlockPos> observed) {
            boolean current = replaced.contains(pos);
            var edit = current ? added.apply(pos) : prior.apply(pos);
            boolean extra = !current && edit == null;
            boolean painted = !current && edit != null && edit.onlyBiome();
            if (extra || painted) {
                // A candidate may have been collected before the page that filtered it out.
                if (excluded.contains(pos)) {
                    return;
                }
                var state = view.visible(pos);
                if (state == null || !PlacementRules.connected(state.getBlock())) {
                    return;
                }
                var placement = neighbor.apply(pos, state);
                if (placement == null) {
                    return;
                }
                if (painted) {
                    if (!edit.before().equals(placement.before())) {
                        throw new IllegalStateException("The painted neighbor changed. Read it again.");
                    }
                    edit = new Edit(pos, edit.before(), placement.target().withBiome(edit.target().biome()),
                            placement.support(), placement.pinned());
                } else {
                    edit = placement;
                }
            }
            if (edit == null || !shaped(edit)) {
                return;
            }

            var state = view.resolveAt(edit);
            if (state == edit.target().state()) {
                return;
            }
            var next = new Edit(pos, edit.before(), new BlockImage(state, edit.target().data(), edit.target().biome()),
                    edit.support(), edit.pinned());
            if (!current) {
                // A projected neighbor belongs to an earlier action. It must pass this request's
                // write checks too, even though the agent never named the cell explicitly.
                if (!extra && !painted
                        && (excluded.contains(pos) || neighbor.apply(pos, edit.target().state()) == null)) {
                    throw new IllegalStateException("Connecting to the previous preview at " + pos.toShortString()
                            + " would change a protected or unassigned block. Keep that connection fixed.");
                }
                observed.accept(pos);
            }
            if (current || extra) {
                view.cells.put(pos, next);
                replaced.add(pos);
            } else {
                older.put(pos, next);
            }
            // The cap of a lower wall uses the final collision shape above it. Its horizontal
            // loading window is identical, and its index always follows the current position.
            if (state.getBlock() instanceof WallBlock) {
                var below = pos.below();
                var lower = view.visible(below);
                if (lower != null && lower.getBlock() instanceof WallBlock) {
                    schedule(below);
                }
            }
        }

        @Override
        public void close() {
            updates.close();
        }
    }

    /** Changes to older, still previewed actions remain private to this proposal until acceptance. */
    public static final class Updates implements AutoCloseable {
        private final SectionCells positions = new SectionCells();
        private EditPages.Writer pages;

        private void append(Map<BlockPos, Edit> edits) {
            if (pages == null) {
                pages = new EditPages.Writer();
            }
            positions.addAll(edits.keySet());
            pages.append(new ArrayList<>(edits.values()));
        }

        SectionCells positions() {
            return positions;
        }

        Edit find(BlockPos pos) {
            return pages == null || !positions.contains(pos) ? null : pages.find(pos);
        }

        @Override
        public void close() {
            if (pages != null) {
                pages.close();
            }
        }
    }

    private BiConsumer<LevelChunk, BlockPos> observed;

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

        // Painting owns the biome, not the block. Approval must resolve against the same
        // live neighbor the paint will preserve when rebased.
        if (edit != null && !edit.onlyBiome()) {
            return edit.target().state();
        }
        if (level.isOutsideBuildHeight(pos)) {
            return Blocks.AIR.defaultBlockState();
        }

        var chunk = observe(pos);
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    private LevelChunk observe(BlockPos pos) {
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk != null && observed != null) {
            observed.accept(chunk, pos);
        }
        return chunk;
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
