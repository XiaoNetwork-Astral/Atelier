package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/** Preserve part order, including overlaps, without constructing a map of the whole volume. */
final class ShapePages<T> {
    private final LinkedHashMap<Long, Map<T, BitSet>> pages = new LinkedHashMap<>();
    // Bound the in-memory raster index, including intentionally fragmented shapes.
    private static final int MAX_MASKS = 65_536;
    private int masks;
    private long upperBound;

    private BitSet bits(long id, T part) {
        return pages.computeIfAbsent(id, k -> new LinkedHashMap<>()).computeIfAbsent(part, k -> {
            if (++masks > MAX_MASKS) {
                throw new IllegalArgumentException("Shape exceeds the available section index budget");
            }

            return new BitSet();
        });
    }

    private static void check(BlockPos p) {
        if (!BlockPos.of(p.asLong()).equals(p)) {
            throw new IllegalArgumentException("Coordinates outside the Minecraft world");
        }
    }

    void add(T part, BlockPos pos) {
        check(pos);
        bits(SectionPos.asLong(pos), part).set(SectionPos.sectionRelativePos(pos));
        upperBound++;
    }

    void add(T part, BlockBox box) {
        var a = box.min();
        var b = box.max();
        check(a);
        check(b);
        for (int x = a.getX() >> 4; x <= b.getX() >> 4; x++) {
            for (int z = a.getZ() >> 4; z <= b.getZ() >> 4; z++) {
                for (int y = a.getY() >> 4; y <= b.getY() >> 4; y++) {
                    var section = SectionPos.of(x, y, z);
                    var mask = bits(section.asLong(), part);
                    int low = Math.max(a.getY(), section.minBlockY());
                    int high = Math.min(b.getY(), section.maxBlockY());
                    if (low == section.minBlockY() && high == section.maxBlockY()
                            && a.getX() <= section.minBlockX() && b.getX() >= section.maxBlockX()
                            && a.getZ() <= section.minBlockZ() && b.getZ() >= section.maxBlockZ()) {
                        mask.set(0, 4096);
                        upperBound += 4096;
                        continue;
                    }

                    var point = new BlockPos.MutableBlockPos();
                    for (int i = Math.max(a.getX(), section.minBlockX()); i <= Math.min(b.getX(),
                            section.maxBlockX()); i++) {
                        for (int j = Math.max(a.getZ(), section.minBlockZ()); j <= Math.min(b.getZ(),
                                section.maxBlockZ()); j++) {
                            int from = SectionPos.sectionRelativePos(point.set(i, low, j));
                            mask.set(from, from + high - low + 1);
                            upperBound += high - low + 1;
                        }
                    }
                }
            }
        }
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

    void next(BiConsumer<BlockPos, T> out) {
        var entry = pages.pollFirstEntry();
        entry.getValue()
                .forEach((part, cells) -> SectionCells.each(entry.getKey(), cells, pos -> out.accept(pos, part)));
    }
}
