package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Random;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

final class ScratchCellsTest {
    @Test
    void pagesRespectSubBoxRowsAndOffsetsAfterRemovals() {
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(36, 10, 25));
        var cells = new ScratchCells<Integer>(box);
        var random = new Random(123);
        for (var p : BlockPos.betweenClosed(box.min(), box.max())) {
            cells.put(p, p.getY());
            if (random.nextInt(5) == 0) {
                cells.put(p, null);
            }
        }

        for (int i = 0; i < 80; i++) {
            var first = new BlockPos(random.nextInt(37), random.nextInt(11), random.nextInt(26));
            var last = new BlockPos(random.nextInt(37), random.nextInt(11), random.nextInt(26));
            var slice = i == 0 ? box : BlockBox.of(first, last);
            var expected = new ArrayList<BlockPos>();
            for (var p : cells) {
                if (slice.contains(p)) {
                    expected.add(p);
                }
            }

            for (int offset : new int[]{0, 1, 256, 1024, expected.size(), Integer.MAX_VALUE}) {
                var found = new ArrayList<BlockPos>();
                cells.matching(slice, offset).forEach(found::add);
                assertEquals(expected.subList(Math.min(offset, expected.size()), expected.size()), found);
            }
        }

        cells.clear();
        assertTrue(cells.isEmpty());
        assertFalse(cells.matching(box, 0).iterator().hasNext());
    }

    @Test
    void partialDraftDoesNotChangeTheCurrentViewOrItsSiblings() {
        var bounds = BlockBox.of(BlockPos.ZERO, new BlockPos(35, 32, 35));
        var first = new ScratchCells<String>(bounds);
        first.put(BlockPos.ZERO, "old");
        var pending = new ScratchCells<>(first);
        var other = new ScratchCells<>(first);
        pending.put(BlockPos.ZERO, "new");
        pending.put(bounds.max(), "far");
        first.put(BlockPos.ZERO, null);
        assertTrue(first.isEmpty());
        assertEquals("old", other.get(BlockPos.ZERO));
        assertEquals("new", pending.get(BlockPos.ZERO));
        assertEquals("far", pending.get(bounds.max()));
        assertEquals(null, other.get(bounds.max()));
    }

    @Test
    void sparsePlotsCanAddressCellsBeyondTheIntegerVolumeRange() {
        var far = new BlockPos(18_000_001, 381, 16_000_007);
        var box = BlockBox.of(BlockPos.ZERO, far);
        var cells = new ScratchCells<String>(box);
        cells.put(far, "last");
        cells.put(BlockPos.ZERO, "first");
        assertEquals("last", cells.get(18_000_001, 381, 16_000_007));
        assertEquals(far, cells.matching(box, 1).iterator().next());
        assertEquals(far, cells.matching(BlockBox.of(far), 0).iterator().next());
        assertFalse(cells.matching(box, 1L << 32).iterator().hasNext());
        assertTrue(cells.overlapsSection(far.offset(-15, -13, -1)));
        assertFalse(cells.overlapsSection(new BlockPos(4096, 0, 8192)));
    }
}
