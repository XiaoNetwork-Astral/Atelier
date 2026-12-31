package me.bluefunny.atelier.server;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.Connections;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.survey.WorldSurvey;

/** A read-only overlay. Surveys typically touch only a small fraction of a staged design. */
final class DraftProjection extends AbstractMap<BlockPos, BlockState>
        implements
            WorldSurvey.PlannedEdits {
    private static final int CHECK_NBT = 1;
    private static final int CHECK_LIVE_NBT = 2;

    private record ProjectedEdit(Edit edit, BuildAction action, int order) {
    }

    private record ProjectedPages(EditPages pages, BuildAction action, int order) {
    }

    private final Map<BlockPos, ProjectedEdit> small = new HashMap<>();
    private final Map<Long, List<ProjectedPages>> large = new HashMap<>();
    private final List<ProjectedPages> pageActions = new ArrayList<>();
    private SectionCells checkedTargets;
    private Map<BuildAction, Integer> dataSources;
    private int size;
    private int order;

    @Override
    public boolean requiresNbt(BlockPos pos) {
        return lookup(pos, (edit, action) -> action.requiresNbt(edit.pos()), false);
    }

    boolean protectedContents(BlockPos pos) {
        return lookup(pos, (edit, action) -> action.protectedContents(edit), false);
    }

    Decision inheritedDataDecision(ServerPlayer player, SectionCells positions) {
        if (positions.isEmpty()) {
            return Decision.ALLOWED;
        }

        if (checkedTargets != positions) {
            var sources = new IdentityHashMap<BuildAction, Integer>();
            for (var pos : positions) {
                var source = lookup(pos, (edit, action) -> edit.target().data() == null ? null : action, null);
                if (source == null) {
                    throw new IllegalStateException("Projected block entity source changed at " + pos.toShortString());
                }

                int checks = (source.requiresNbt(pos) ? CHECK_NBT : 0)
                        | (source.requiresNbtRead(pos) ? CHECK_LIVE_NBT : 0);
                sources.merge(source, checks, (first, next) -> first | next);
            }
            dataSources = sources;
            checkedTargets = positions;
        }

        var result = Decision.ALLOWED;
        for (var entry : dataSources.entrySet()) {
            int checks = entry.getValue();
            result = result.and(entry.getKey().instrumentDecision(player, (checks & CHECK_NBT) != 0,
                    (checks & CHECK_LIVE_NBT) != 0));
            if (result == Decision.DENIED) {
                break;
            }
        }
        return result;
    }

    void include(BuildAction action) {
        checkedTargets = null;
        dataSources = null;
        var pages = action.pages();
        var all = action.edits();
        int from = 0;
        int current = ++order;
        if (pages != null) {
            var projected = new ProjectedPages(pages, action, current);
            pageActions.add(projected);
            for (var page : pages.pages()) {
                large.computeIfAbsent(page.section(), k -> new ArrayList<>()).add(projected);
            }
            from = pages.size();
        }

        for (int i = from; i < all.size(); i++) {
            var edit = all.get(i);
            if (!edit.guard()) {
                small.put(edit.pos(), new ProjectedEdit(edit, action, current));
            }
        }

        size = Math.addExact(size, action.plannedWrites());
    }

    @Override
    public BlockState get(Object key) {
        if (!(key instanceof BlockPos pos)) {
            return null;
        }

        var hit = find(pos);
        return hit == null ? null : hit.target().state();
    }

    @Override
    public Edit find(BlockPos pos) {
        return lookup(pos, (edit, action) -> edit, null);
    }

    private <T> T lookup(BlockPos pos, BiFunction<Edit, BuildAction, T> select, T missing) {
        var local = small.get(pos);
        var candidates = large.get(SectionPos.asLong(pos));
        if (candidates != null) {
            for (int i = candidates.size() - 1; i >= 0; i--) {
                var candidate = candidates.get(i);
                if (local != null && candidate.order() <= local.order()) {
                    break;
                }
                var hit = candidate.pages().find(pos);
                if (hit != null && !hit.guard()) {
                    return select.apply(hit, candidate.action());
                }
            }
        }
        return local == null ? missing : select.apply(local.edit(), local.action());
    }

    static boolean matchesConnection(ServerLevel level, Edit approved, BlockState actual,
            Function<BlockPos, Edit> planned, Predicate<BlockPos> readable, BiConsumer<LevelChunk, BlockPos> observed) {
        var target = approved.target().state();
        if (target == actual || target.getBlock() != actual.getBlock() || !Connections.shaped(approved)
                || approved.changesBiome() || actual.hasBlockEntity()) {
            return false;
        }

        var block = target.getBlock();
        for (var property : target.getProperties()) {
            if (target.getValue(property).equals(actual.getValue(property))) {
                continue;
            }
            var name = property.getName();
            boolean connection = block instanceof FenceGateBlock
                    ? property == FenceGateBlock.IN_WALL
                    : switch (name) {
                        case "north", "east", "south", "west" -> true;
                        case "up" -> block instanceof WallBlock;
                        default -> false;
                    };
            if (!connection || approved.pinned().contains(name)) {
                return false;
            }
        }

        // A missing input can leave a property unchanged rather than solving it.
        boolean[] missing = {false};
        Connections.inputs(approved, pos -> {
            if (!readable.test(pos)) {
                missing[0] = true;
            }
        });
        if (missing[0]) {
            return false;
        }

        var candidate = new Edit(approved.pos(), approved.before(), new BlockImage(actual, null),
                approved.support(), approved.pinned());
        return Connections.changedIn(level, List.of(candidate), planned, readable, observed).isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
        return get(key) != null;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public Set<Entry<BlockPos, BlockState>> entrySet() {
        var all = new HashMap<BlockPos, BlockState>();
        small.forEach((pos, edit) -> all.put(pos, edit.edit().target().state()));
        for (var projected : pageActions) {
            for (var edit : projected.pages()) {
                if (!edit.guard()) {
                    var local = small.get(edit.pos());
                    if (local == null || projected.order() > local.order()) {
                        all.put(edit.pos(), edit.target().state());
                    }
                }
            }
        }
        return Collections.unmodifiableMap(all).entrySet();
    }
}
