package me.bluefunny.atelier.edit;

import java.nio.ByteBuffer;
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
    private record Material(BlockImage before, BlockImage after, Set<String> pins, ObservedBlock companion) {
    }

    private static final int PAGE = 1024;
    private final ArrayList<HistoryStorage.Block> pages = new ArrayList<>();
    private final ArrayList<Material> materials = new ArrayList<>();
    private final HashMap<Material, Integer> palette = new HashMap<>();
    private HistoryStorage storage;
    private ByteBuffer current;
    private int length;
    private boolean linked;

    boolean hasLinkedChanges() {
        return linked;
    }

    void storage(HistoryStorage storage) {
        this.storage = storage;
    }

    private void flush() {
        if (current == null) {
            return;
        }
        if (storage == null) {
            storage = new HistoryStorage();
        }

        var bytes = current.flip();
        if (bytes.remaining() < bytes.capacity()) {
            bytes = ByteBuffer.allocate(bytes.remaining()).put(bytes).flip();
        }
        pages.add(storage.store(bytes));
        current = null;
    }

    void seal() {
        flush();
        palette.clear();
    }

    @Override
    public boolean add(Change change) {
        int index = length % PAGE;
        if (index == 0) {
            flush();
            current = ByteBuffer.allocate(32 * (length == 0 ? 16 : PAGE));
        }

        if (!current.hasRemaining()) {
            current = ByteBuffer.allocate(current.capacity() * 2).put(current.flip());
        }
        var material = new Material(change.before().image(), change.after().image(), change.pinned(),
                change.companion());
        int id = palette.computeIfAbsent(material, key -> {
            materials.add(key);
            return materials.size() - 1;
        });
        current.putLong(change.pos().asLong()).putLong(id)
                .putLong(change.before().revision()).putLong(change.after().revision());
        if (!linked) {
            linked = BlockLinks.linked(change);
        }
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
        var data = index / PAGE == pages.size() ? current : pages.get(index / PAGE).read();
        int offset = index % PAGE * 32;
        var material = materials.get((int) data.getLong(offset + 8));
        return new Change(BlockPos.of(data.getLong(offset)),
                new ObservedBlock(material.before(), data.getLong(offset + 16)),
                new ObservedBlock(material.after(), data.getLong(offset + 24)), material.pins(), material.companion());
    }
}
