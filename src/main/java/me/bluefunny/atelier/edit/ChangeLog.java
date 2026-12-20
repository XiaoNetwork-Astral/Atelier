package me.bluefunny.atelier.edit;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.NativeBatch.Change;

/** Append-only history. Keep the exact before/after revisions and order without a graph per cell. */
final class ChangeLog extends AbstractList<Change> implements RandomAccess {
    private record Material(BlockImage before, BlockImage after, Set<String> pins) {
    }
    private static final int PAGE = 1024;
    private final ArrayList<long[]> pages = new ArrayList<>();
    private final ArrayList<Material> materials = new ArrayList<>();
    private final HashMap<Material, Integer> palette = new HashMap<>();
    private int length;

    @Override
    public boolean add(Change change) {
        int index = length % PAGE;
        if (index == 0)
            pages.add(new long[4 * (length == 0 ? 16 : PAGE)]);
        var data = pages.getLast();
        if (index * 4 == data.length) {
            data = java.util.Arrays.copyOf(data, data.length * 2);
            pages.set(pages.size() - 1, data);
        }
        var material = new Material(change.before().image(), change.after().image(), change.pinned());
        int id = palette.computeIfAbsent(material, key -> {
            materials.add(key);
            return materials.size() - 1;
        });
        data[index * 4] = change.pos().asLong();
        data[index * 4 + 1] = id;
        data[index * 4 + 2] = change.before().revision();
        data[index * 4 + 3] = change.after().revision();
        length++;
        modCount++;
        return true;
    }

    @Override
    public int size() {
        return length;
    }

    @Override
    public Change get(int index) {
        Objects.checkIndex(index, length);
        var data = pages.get(index / PAGE);
        int offset = index % PAGE * 4;
        var material = materials.get((int) data[offset + 1]);
        return new Change(BlockPos.of(data[offset]), new ObservedBlock(material.before(), data[offset + 2]),
                new ObservedBlock(material.after(), data[offset + 3]), material.pins());
    }
}
