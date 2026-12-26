package me.bluefunny.atelier.edit;

import java.nio.ByteBuffer;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

/** Lookup by reason stays in section bitmaps. The exact report order shares the level history budget. */
final class HistoryExceptions extends AbstractMap<BlockPos, String> {
    private static final int PAGE = 1024;
    private final Map<String, SectionCells> groups = new LinkedHashMap<>();
    private final List<HistoryStorage.Block> order = new ArrayList<>();
    private final int size;

    static Map<BlockPos, String> pack(Map<BlockPos, String> source, HistoryStorage storage) {
        if (source.isEmpty()) {
            return Map.of();
        }
        if (storage == null || source.size() < PAGE) {
            return source;
        }

        return new HistoryExceptions(source, storage);
    }

    private HistoryExceptions(Map<BlockPos, String> source, HistoryStorage storage) {
        size = source.size();
        var entries = source.entrySet().iterator();
        for (int start = 0; start < size; start += PAGE) {
            var data = ByteBuffer.allocate(Math.min(PAGE, size - start) * Long.BYTES);
            while (data.hasRemaining()) {
                var entry = entries.next();
                groups.computeIfAbsent(entry.getValue(), ignored -> new SectionCells()).add(entry.getKey());
                data.putLong(entry.getKey().asLong());
            }

            order.add(storage.store(data.flip()));
        }
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean containsValue(Object reason) {
        return groups.containsKey(reason);
    }

    @Override
    public boolean containsKey(Object pos) {
        return get(pos) != null;
    }

    @Override
    public String get(Object pos) {
        for (var group : groups.entrySet()) {
            if (group.getValue().contains(pos)) {
                return group.getKey();
            }
        }

        return null;
    }

    boolean overlaps(List<BlockBox> areas) {
        for (var cells : groups.values()) {
            if (areas.stream().anyMatch(cells::overlaps)) {
                return true;
            }
        }

        return false;
    }

    Iterator<Entry<BlockPos, String>> from(int offset) {
        return new Iterator<>() {
            int index = Math.max(0, offset);
            ByteBuffer data;

            @Override
            public boolean hasNext() {
                return index < size;
            }

            @Override
            public Entry<BlockPos, String> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                if (data == null || index % PAGE == 0) {
                    data = order.get(index / PAGE).read();
                }

                var pos = BlockPos.of(data.getLong(index++ % PAGE * Long.BYTES));
                return Map.entry(pos, get(pos));
            }
        };
    }

    @Override
    public Set<Entry<BlockPos, String>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public Iterator<Entry<BlockPos, String>> iterator() {
                return from(0);
            }
        };
    }
}
