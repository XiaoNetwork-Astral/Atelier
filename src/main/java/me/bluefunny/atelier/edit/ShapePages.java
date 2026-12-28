package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/** Preserve part order, including overlaps, without constructing a map of the whole volume. */
final class ShapePages<T> {
    private final LinkedHashMap<Long, Map<T, BitSet>> pages = new LinkedHashMap<>();
    // Bound the in-memory raster index, including intentionally fragmented shapes.
    private static final int MAX_MASKS = 65_536;
    private final LinkedHashMap<Long, ArrayDeque<Long>> columns;
    private final Map<Long, Object[]> mixed = new LinkedHashMap<>();
    private final Map<Long, Map<T, BitSet>> order = new LinkedHashMap<>();
    private int masks;
    private long upperBound;

    ShapePages() {
        this(false);
    }

    ShapePages(boolean groupColumns) {
        columns = groupColumns ? new LinkedHashMap<>() : null;
    }

    private Map<T, BitSet> page(long key) {
        if (columns != null) {
            var section = SectionPos.of(key);
            long column = SectionPos.asLong(section.x(), 0, section.z());
            columns.computeIfAbsent(column, k -> new ArrayDeque<>()).add(key);
        }
        return new LinkedHashMap<>();
    }

    private BitSet newMask() {
        if (++masks > MAX_MASKS) {
            throw new IllegalArgumentException("This plan needs more than " + MAX_MASKS
                    + " section masks in memory at once to preserve overlaps and a single approval.");
        }
        return new BitSet();
    }

    private BitSet bits(long id, T part) {
        return pages.computeIfAbsent(id, this::page).computeIfAbsent(part, k -> newMask());
    }

    // Only an overlap needs separate first-visit and final-material masks. A part which adds
    // no new positions never needs a place in the first-visit order.
    private void remember(long id, Map<T, BitSet> parts) {
        order.computeIfAbsent(id, key -> {
            var initial = new LinkedHashMap<T, BitSet>();
            parts.forEach((part, mask) -> {
                var copy = newMask();
                copy.or(mask);
                initial.put(part, copy);
            });
            return initial;
        });
    }

    private static void check(BlockPos p) {
        if (!BlockPos.of(p.asLong()).equals(p)) {
            throw new IllegalArgumentException("Coordinates outside the Minecraft world");
        }
    }

    void add(T part, BlockPos pos) {
        check(pos);
        var mask = bits(SectionPos.asLong(pos), part);
        int bit = SectionPos.sectionRelativePos(pos);
        if (!mask.get(bit)) {
            mask.set(bit);
            upperBound++;
        }
    }

    void overlay(T item, BlockPos pos) {
        merge(item, pos, null);
    }

    /** Resolve competing stamp placements now, without retaining one mask for each losing placement. */
    void merge(T item, BlockPos pos, BinaryOperator<T> choose) {
        check(pos);
        long id = SectionPos.asLong(pos);
        int bit = SectionPos.sectionRelativePos(pos);
        var byType = pages.get(id);
        if (byType == null) {
            bits(id, item).set(bit);
            upperBound++;
            return;
        }
        var same = byType.get(item);
        if (same != null && same.get(bit)) {
            return;
        }

        var index = mixed.get(id);
        if (index == null && byType.size() >= 32) {
            index = new Object[4096];
            for (var entry : byType.entrySet()) {
                var mask = entry.getValue();
                for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1)) {
                    index[i] = entry.getKey();
                }
            }
            mixed.put(id, index);
        }
        T old = prior(byType, index, bit);
        if (old == null) {
            upperBound++;
            var visits = order.get(id);
            if (visits != null) {
                visits.computeIfAbsent(item, key -> newMask()).set(bit);
            }
        } else {
            if (choose == null) {
                remember(id, byType);
            } else if (choose.apply(old, item) == old) {
                return;
            }

            var mask = byType.get(old);
            mask.clear(bit);
            if (mask.isEmpty()) {
                byType.remove(old);
                masks--;
            }
        }

        bits(id, item).set(bit);
        if (index != null) {
            index[bit] = item;
            if (byType.size() < 16) {
                mixed.remove(id);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private T prior(Map<T, BitSet> parts, Object[] index, int bit) {
        if (index != null) {
            return (T) index[bit];
        }
        for (var entry : parts.entrySet()) {
            if (entry.getValue().get(bit)) {
                return entry.getKey();
            }
        }
        return null;
    }

    boolean contains(BlockPos pos, T part) {
        var parts = pages.get(SectionPos.asLong(pos));
        var mask = parts == null ? null : parts.get(part);
        return mask != null && mask.get(SectionPos.sectionRelativePos(pos));
    }

    BooleanSupplier box(T part, BlockBox box) {
        var a = box.min();
        var b = box.max();
        check(a);
        check(b);
        return new BooleanSupplier() {
            private int x = a.getX() >> 4;
            private int z = a.getZ() >> 4;
            private int y = a.getY() >> 4;

            @Override
            public boolean getAsBoolean() {
                if (x > (b.getX() >> 4)) {
                    return false;
                }

                fill(part, SectionPos.of(x, y, z), a, b);
                if (++y > (b.getY() >> 4)) {
                    y = a.getY() >> 4;
                    if (++z > (b.getZ() >> 4)) {
                        z = a.getZ() >> 4;
                        x++;
                    }
                }
                return true;
            }
        };
    }

    private void fill(T part, SectionPos section, BlockPos a, BlockPos b) {
        var mask = new BitSet();
        int low = Math.max(a.getY(), section.minBlockY());
        int high = Math.min(b.getY(), section.maxBlockY());
        if (low == section.minBlockY() && high == section.maxBlockY()
                && a.getX() <= section.minBlockX() && b.getX() >= section.maxBlockX()
                && a.getZ() <= section.minBlockZ() && b.getZ() >= section.maxBlockZ()) {
            mask.set(0, 4096);
            cover(section.asLong(), part, mask);
            return;
        }

        var point = new BlockPos.MutableBlockPos();
        for (int x = Math.max(a.getX(), section.minBlockX()); x <= Math.min(b.getX(), section.maxBlockX()); x++) {
            for (int z = Math.max(a.getZ(), section.minBlockZ()); z <= Math.min(b.getZ(), section.maxBlockZ()); z++) {
                int from = SectionPos.sectionRelativePos(point.set(x, low, z));
                mask.set(from, from + high - low + 1);
            }
        }
        cover(section.asLong(), part, mask);
    }

    private void cover(long id, T part, BitSet mask) {
        var parts = pages.get(id);
        if (parts == null) {
            upperBound += mask.cardinality();
            bits(id, part).or(mask);
            return;
        }

        mixed.remove(id);
        if (parts.size() == 1 && parts.values().iterator().next().equals(mask)) {
            parts.clear();
            parts.put(part, mask);
            return;
        }

        if (parts.entrySet().stream().anyMatch(e -> !e.getKey().equals(part) && e.getValue().intersects(mask))) {
            remember(id, parts);
        }
        var fresh = (BitSet) mask.clone();
        for (var it = parts.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            var prior = entry.getValue();
            fresh.andNot(prior);
            if (!entry.getKey().equals(part)) {
                prior.andNot(mask);
                if (prior.isEmpty()) {
                    it.remove();
                    masks--;
                }
            }
        }

        upperBound += fresh.cardinality();
        var visits = order.get(id);
        if (visits != null && !fresh.isEmpty()) {
            visits.computeIfAbsent(part, key -> newMask()).or(fresh);
        }
        bits(id, part).or(mask);
    }

    boolean large() {
        return upperBound > EditPages.THRESHOLD || pages.size() > 32;
    }

    boolean hasNext() {
        return !pages.isEmpty();
    }

    List<BlockPos> upcoming() {
        var cells = new ArrayList<BlockPos>();
        for (var entry : pages.entrySet()) {
            var section = SectionPos.of(entry.getKey());
            cells.add(section.relativeToBlockPos((short) entry.getValue().values().iterator().next().nextSetBit(0)));
            if (cells.size() == 32) {
                break;
            }
        }

        return cells;
    }

    boolean next(BiConsumer<BlockPos, T> out) {
        long id;
        boolean last = true;
        if (columns == null) {
            id = pages.firstEntry().getKey();
        } else {
            var column = columns.firstEntry().getValue();
            id = column.remove();
            last = column.isEmpty();
            if (last) {
                columns.pollFirstEntry();
            }
        }
        mixed.remove(id);
        var parts = pages.remove(id);
        var visits = order.remove(id);
        if (visits == null && parts.size() == 1) {
            parts.forEach((part, cells) -> SectionCells.each(id, cells, pos -> out.accept(pos, part)));
        } else {
            emitWinners(id, parts, visits == null ? parts : visits, out);
        }
        return last;
    }

    @SuppressWarnings("unchecked")
    private void emitWinners(long id, Map<T, BitSet> parts, Map<T, BitSet> visits,
            BiConsumer<BlockPos, T> out) {
        // A later material wins, but the first encounter still determines the output order.
        var finalPart = new Object[4096];
        var claimed = new BitSet();
        var entries = new ArrayList<>(parts.entrySet());
        for (var entry : entries.reversed()) {
            var remaining = (BitSet) entry.getValue().clone();
            remaining.andNot(claimed);
            for (int bit = remaining.nextSetBit(0); bit >= 0; bit = remaining.nextSetBit(bit + 1)) {
                finalPart[bit] = entry.getKey();
            }
            claimed.or(remaining);
        }
        for (var cells : visits.values()) {
            cells.and(claimed);
            claimed.andNot(cells);
            SectionCells.each(id, cells, pos -> out.accept(pos, (T) finalPart[SectionPos.sectionRelativePos(pos)]));
        }
    }
}
