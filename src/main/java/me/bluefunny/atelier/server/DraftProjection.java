package me.bluefunny.atelier.server;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch.Edit;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** A read-only overlay. Surveys typically touch only a small fraction of a staged design. */
final class DraftProjection extends AbstractMap<BlockPos, BlockState>
        implements
            WorldSurvey.PlannedEdits {
    private final Map<BlockPos, Edit> small = new HashMap<>();
    private final Map<Long, List<EditPages>> large = new HashMap<>();
    private final SectionCells nbt = new SectionCells();
    private int size;

    @Override
    public boolean requiresNbt(BlockPos pos) {
        return nbt.contains(pos);
    }

    void include(BuildAction action) {
        if (action.requiresNbt()) {
            action.targetsFrom(0).sections(nbt::add);
        }
        var pages = action.pages();
        if (pages == null) {
            for (var edit : action.edits()) {
                small.put(edit.pos(), edit);
            }
        } else {
            for (var page : pages.pages()) {
                large.computeIfAbsent(page.section(), k -> new ArrayList<>()).add(pages);
            }

            var all = action.edits();
            for (int i = pages.size(); i < all.size(); i++) {
                small.put(all.get(i).pos(), all.get(i));
            }
        }

        size = Math.addExact(size, action.edits().size());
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
        var state = small.get(pos);
        if (state != null) {
            return state;
        }

        var candidates = large.get(SectionPos.asLong(pos));
        if (candidates != null) {
            for (var pages : candidates) {
                var hit = pages.find(pos);
                if (hit != null) {
                    return hit;
                }
            }
        }

        return null;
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
        small.forEach((pos, edit) -> all.put(pos, edit.target().state()));
        var unique = Collections.newSetFromMap(new IdentityHashMap<EditPages, Boolean>());
        large.values().forEach(unique::addAll);
        unique.forEach(pages -> {
            for (var edit : pages) {
                all.put(edit.pos(), edit.target().state());
            }
        });

        return Collections.unmodifiableMap(all).entrySet();
    }
}
