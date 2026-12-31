package me.bluefunny.atelier.edit;

import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

/** Sparse world coordinates. Occupied sections use the same local bit order as Minecraft packets. */
public final class SectionCells extends AbstractSet<BlockPos> {
    private final Long2ObjectLinkedOpenHashMap<BitSet> sections = new Long2ObjectLinkedOpenHashMap<>();
    private int count;

    @Override
    public int size() {
        return count;
    }

    @Override
    public void clear() {
        sections.clear();
        count = 0;
    }

    /** Transfer one section to a staged receipt without allocating a list of every position. */
    public void drainSection(BiConsumer<Long, BitSet> recipient) {
        long id = sections.firstLongKey();
        var bits = sections.removeFirst();
        count -= bits.cardinality();
        recipient.accept(id, bits);
    }

    public boolean intersects(EditPages.Page page) {
        var cells = sections.get(page.section());
        return cells != null && cells.intersects(page.cells());
    }

    void copyIntersection(EditPages.Page page, SectionCells target) {
        var cells = sections.get(page.section());
        if (cells != null && cells.intersects(page.cells())) {
            var kept = (BitSet) cells.clone();
            kept.and(page.cells());
            target.add(page.section(), kept);
        }
    }

    boolean covers(EditPages.Page page) {
        var cells = sections.get(page.section());
        if (cells == null) {
            return false;
        }

        var rest = (BitSet) page.cells().clone();
        rest.andNot(cells);
        return rest.isEmpty();
    }

    public boolean intersects(EditPages other) {
        for (var page : other.pages()) {
            if (intersects(page)) {
                return true;
            }
        }

        return false;
    }

    /** Remove cells section by section without materializing large edits as positions. */
    public boolean subtract(SectionCells other) {
        int previous = count;
        if (other == this) {
            clear();
        } else {
            other.sections((id, removed) -> {
                var cells = sections.get(id);
                if (cells == null) {
                    return;
                }

                int before = cells.cardinality();
                cells.andNot(removed);
                count -= before - cells.cardinality();
                if (cells.isEmpty()) {
                    sections.remove(id);
                }
            });
        }

        return count != previous;
    }

    public void add(long id, BitSet subset) {
        var cells = sections.computeIfAbsent(id, k -> new BitSet());
        int previous = cells.cardinality();
        cells.or(subset);
        count = Math.addExact(count, cells.cardinality() - previous);
    }

    @Override
    public boolean add(BlockPos pos) {
        var cells = sections.computeIfAbsent(SectionPos.asLong(pos), k -> new BitSet());
        int index = SectionPos.sectionRelativePos(pos);
        if (cells.get(index)) {
            return false;
        }

        cells.set(index);
        count++;
        return true;
    }

    @Override
    public boolean contains(Object key) {
        if (!(key instanceof BlockPos pos)) {
            return false;
        }

        var cells = sections.get(SectionPos.asLong(pos));
        return cells != null && cells.get(SectionPos.sectionRelativePos(pos));
    }

    @Override
    public boolean remove(Object key) {
        if (!(key instanceof BlockPos pos)) {
            return false;
        }

        var cells = sections.get(SectionPos.asLong(pos));
        int index = SectionPos.sectionRelativePos(pos);
        if (cells == null || !cells.get(index)) {
            return false;
        }

        cells.clear(index);
        count--;
        return true;
    }

    public void sections(BiConsumer<Long, BitSet> visit) {
        sections.long2ObjectEntrySet().forEach(e -> {
            if (!e.getValue().isEmpty()) {
                visit.accept(e.getLongKey(), e.getValue());
            }
        });
    }

    public static void each(long id, BitSet bits, Consumer<BlockPos> consumer) {
        var section = SectionPos.of(id);
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
            consumer.accept(section.relativeToBlockPos((short) i));
        }
    }

    public void page(int offset, int limit, Consumer<BlockPos> consume) {
        for (var entry : sections.long2ObjectEntrySet()) {
            var cells = entry.getValue();
            int size = cells.cardinality();
            if (offset >= size) {
                offset -= size;
                continue;
            }
            var section = SectionPos.of(entry.getLongKey());
            for (int cell = cells.nextSetBit(0); cell >= 0; cell = cells.nextSetBit(cell + 1)) {
                if (offset > 0) {
                    offset--;
                } else {
                    consume.accept(section.relativeToBlockPos((short) cell));
                    if (--limit == 0) {
                        return;
                    }
                }
            }
        }
    }

    public boolean coveredBy(List<BlockBox> areas) {
        for (var entry : sections.long2ObjectEntrySet()) {
            var section = SectionPos.of(entry.getLongKey());
            if (areas.stream().anyMatch(area -> area.contains(section.origin())
                    && area.contains(section.origin().offset(15, 15, 15)))) {
                continue;
            }

            var bits = entry.getValue();
            for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
                var pos = section.relativeToBlockPos((short) i);
                if (areas.stream().noneMatch(area -> area.contains(pos))) {
                    return false;
                }
            }
        }

        return true;
    }

    public boolean overlaps(BlockBox box) {
        for (var entry : sections.long2ObjectEntrySet()) {
            if (overlaps(entry.getLongKey(), entry.getValue(), box)) {
                return true;
            }
        }

        return false;
    }

    public static boolean overlaps(long id, BitSet bits, BlockBox box) {
        var min = box.min();
        var max = box.max();
        var section = SectionPos.of(id);
        if (section.minBlockX() > max.getX() || section.maxBlockX() < min.getX()
                || section.minBlockY() > max.getY() || section.maxBlockY() < min.getY()
                || section.minBlockZ() > max.getZ() || section.maxBlockZ() < min.getZ()) {
            return false;
        }

        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
            if (box.contains(section.relativeToBlockPos((short) i))) {
                return true;
            }
        }

        return false;
    }

    @Override
    public Iterator<BlockPos> iterator() {
        var entries = sections.long2ObjectEntrySet().iterator();
        return new Iterator<>() {
            private BitSet current;
            private SectionPos section;
            private int next = -1;
            private BlockPos previous;

            @Override
            public boolean hasNext() {
                while (next < 0 && entries.hasNext()) {
                    var entry = entries.next();
                    current = entry.getValue();
                    section = SectionPos.of(entry.getLongKey());
                    next = current.nextSetBit(0);
                }

                return next >= 0;
            }

            @Override
            public BlockPos next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                previous = section.relativeToBlockPos((short) next);
                next = current.nextSetBit(next + 1);
                return previous;
            }

            @Override
            public void remove() {
                if (previous == null) {
                    throw new IllegalStateException();
                }

                SectionCells.this.remove(previous);
                previous = null;
            }
        };
    }
}
