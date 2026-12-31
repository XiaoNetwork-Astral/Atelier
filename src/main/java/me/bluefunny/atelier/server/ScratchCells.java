package me.bluefunny.atelier.server;

import java.util.BitSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.function.IntConsumer;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/** Section-paged cell storage with copy-on-write snapshots. */
final class ScratchCells<T> implements Iterable<BlockPos> {
    static final class Positions implements Iterable<BlockPos> {
        private final ScratchCells<Boolean> cells;

        Positions(BlockBox bounds) {
            cells = new ScratchCells<>(bounds);
        }

        Positions(Positions source) {
            cells = new ScratchCells<>(source.cells);
        }

        boolean add(BlockPos pos) {
            return cells.set(pos, Boolean.TRUE);
        }

        boolean contains(BlockPos pos) {
            return cells.get(pos) != null;
        }

        boolean contains(BlockPos pos, BlockPos origin) {
            return cells.get(pos.getX() - origin.getX(), pos.getY() - origin.getY(),
                    pos.getZ() - origin.getZ()) != null;
        }

        boolean isEmpty() {
            return cells.isEmpty();
        }

        void clear() {
            cells.clear();
        }

        @Override
        public Iterator<BlockPos> iterator() {
            return cells.iterator();
        }
    }

    private static final class Page {
        final BitSet present;
        Object single;
        Object[] mixed;
        boolean shared;

        Page(Object value) {
            present = new BitSet();
            single = value;
        }

        Page(Page source) {
            present = (BitSet) source.present.clone();
            single = source.single;
            mixed = source.mixed == null ? null : source.mixed.clone();
        }

        void set(int index, Object value) {
            if (mixed == null && value != null && single != value) {
                mixed = new Object[4096];
                for (int i = present.nextSetBit(0); i >= 0; i = present.nextSetBit(i + 1)) {
                    mixed[i] = single;
                }

                single = null;
            }
            present.set(index, value != null);
            if (mixed != null) {
                mixed[index] = value;
            }
        }

        Object get(int index) {
            return mixed != null ? mixed[index] : present.get(index) ? single : null;
        }
    }

    private final BlockBox bounds;
    private final TreeMap<Long, Page> sections;

    ScratchCells(BlockBox bounds) {
        this.bounds = bounds;
        sections = new TreeMap<>();
    }

    // Each side owns its section map. Copy a shared page only when either side actually edits it.
    ScratchCells(ScratchCells<T> source) {
        bounds = source.bounds;
        sections = new TreeMap<>(source.sections);
        sections.values().forEach(page -> page.shared = true);
    }

    private static long key(int x, int y, int z) {
        return SectionPos.asLong(x >> 4, y >> 4, z >> 4);
    }

    private static int index(int x, int y, int z) {
        return (y & 15) << 8 | (z & 15) << 4 | (x & 15);
    }

    T get(BlockPos p) {
        return get(p.getX(), p.getY(), p.getZ());
    }

    @SuppressWarnings("unchecked")
    T get(int x, int y, int z) {
        var page = sections.get(key(x, y, z));
        return page == null ? null : (T) page.get(index(x, y, z));
    }

    T getOrDefault(BlockPos p, T fallback) {
        var value = get(p);
        return value == null ? fallback : value;
    }

    void put(BlockPos pos, T value) {
        set(pos, value);
    }

    private boolean set(BlockPos pos, T value) {
        long key = key(pos.getX(), pos.getY(), pos.getZ());
        int index = index(pos.getX(), pos.getY(), pos.getZ());
        var page = sections.get(key);
        if ((page == null ? null : page.get(index)) == value) {
            return false;
        }

        if (page == null) {
            page = new Page(value);
            sections.put(key, page);
        } else if (page.shared) {
            page = new Page(page);
            sections.put(key, page);
        }

        page.set(index, value);
        if (value == null && page.present.isEmpty()) {
            sections.remove(key);
        }

        return true;
    }

    boolean isEmpty() {
        return sections.isEmpty();
    }

    void clear() {
        sections.clear();
    }

    void forEachSectionY(int x, int z, IntConsumer visit) {
        if (sections.isEmpty()) {
            return;
        }
        // Local Y starts at zero and occupies the low bits of the section key.
        long bottom = SectionPos.asLong(x, 0, z);
        long top = SectionPos.asLong(x, bounds.max().getY() >> 4, z);
        for (long key : sections.subMap(bottom, true, top, true).keySet()) {
            visit.accept(SectionPos.y(key));
        }
    }

    Iterable<BlockPos> matching(BlockBox area, long offset) {
        return () -> new Iterator<>() {
            private final Iterator<Map.Entry<Long, Page>> pages = sections.entrySet().iterator();
            private long skip = offset;
            private BitSet present;
            private BlockPos origin;
            private int index;
            private BlockPos next = find();

            private BlockPos find() {
                for (;;) {
                    while (present != null && (index = present.nextSetBit(index)) >= 0) {
                        int i = index++;
                        var pos = origin.offset(i & 15, i >> 8, i >> 4 & 15);
                        if (area.contains(pos)) {
                            if (skip == 0) {
                                return pos;
                            }

                            skip--;
                        }
                    }
                    present = null;
                    if (!pages.hasNext()) {
                        return null;
                    }

                    var entry = pages.next();
                    origin = SectionPos.of(entry.getKey().longValue()).origin();
                    if (origin.getX() > area.max().getX() || origin.getX() + 15 < area.min().getX()
                            || origin.getY() > area.max().getY() || origin.getY() + 15 < area.min().getY()
                            || origin.getZ() > area.max().getZ() || origin.getZ() + 15 < area.min().getZ()) {
                        continue;
                    }

                    var cells = entry.getValue().present;
                    if (skip > 0 && (area.equals(bounds)
                            || area.contains(origin) && area.contains(origin.offset(15, 15, 15)))) {
                        int count = cells.cardinality();
                        if (skip >= count) {
                            skip -= count;
                            continue;
                        }
                    }

                    present = cells;
                    index = 0;
                }
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public BlockPos next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }

                var result = next;
                next = find();
                return result;
            }
        };
    }

    @Override
    public Iterator<BlockPos> iterator() {
        return matching(bounds, 0).iterator();
    }
}
