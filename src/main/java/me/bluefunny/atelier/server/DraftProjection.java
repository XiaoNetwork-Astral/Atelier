package me.bluefunny.atelier.server;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;

/** A read-only overlay. Surveys typically touch only a small fraction of a staged design. */
final class DraftProjection extends AbstractMap<BlockPos, BlockState> {
    private final Map<BlockPos, BlockState> small = new HashMap<>();
    private final Map<Long, java.util.List<EditPages>> large = new HashMap<>();
    private int size;
    void include(BuildAction action) {
        var pages = action.pages();
        if (pages == null) {
            for (var edit : action.edits())
                small.put(edit.pos(), edit.target().state());
        } else {
            for (var page : pages.pages())
                large.computeIfAbsent(page.section(), k -> new java.util.ArrayList<>()).add(pages);
        }
        size = Math.addExact(size, action.edits().size());
    }
    @Override
    public BlockState get(Object key) {
        if (!(key instanceof BlockPos pos))
            return null;
        var state = small.get(pos);
        if (state != null)
            return state;
        var candidates = large.get(SectionPos.asLong(pos));
        if (candidates != null)
            for (var pages : candidates) {
                var hit = pages.find(pos);
                if (hit != null)
                    return hit.target().state();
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
        var all = new HashMap<>(small);
        var unique = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<EditPages, Boolean>());
        large.values().forEach(unique::addAll);
        unique.forEach(pages -> {
            for (var edit : pages)
                all.put(edit.pos(), edit.target().state());
        });
        return java.util.Collections.unmodifiableMap(all).entrySet();
    }
}
