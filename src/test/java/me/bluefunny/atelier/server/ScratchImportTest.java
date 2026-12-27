package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.geometry.Shapes;

final class ScratchImportTest {
    @Test
    void pagesCoverMisalignedNegativeCoordinatesExactlyOnce() {
        var area = BlockBox.of(new BlockPos(-147, 85, -33), new BlockPos(2, 87, 35));
        var windows = new ScratchImport(area);
        var seen = new HashSet<BlockPos>();
        while (windows.hasNext()) {
            var box = windows.next();
            assertTrue(area.contains(box.min()) && area.contains(box.max()));
            assertTrue(box.sizeX() * box.sizeY() * box.sizeZ() <= 4096);
            Shapes.positions(box).forEachRemaining(pos -> assertTrue(seen.add(pos)));
        }

        assertEquals(150 * 3 * 69, seen.size());
        assertThrows(NoSuchElementException.class, windows::next);
    }

    @Test
    void firstSliceDoesNotExpandTheWorldAndIterationHandlesLargeCoordinates() {
        var start = new BlockPos(0, -64, 0);
        var area = BlockBox.of(start, new BlockPos(16_777_215, 319, 16_777_215));
        var windows = new ScratchImport(area);
        var first = windows.next();
        assertEquals(start, first.min());
        assertEquals(start.above(), windows.next().min());

        var cells = Shapes.positions(area);
        assertEquals(start, cells.next());
        assertEquals(start.east(), cells.next());

        var last = Shapes.positions(BlockBox.of(area.max()));
        assertEquals(area.max(), last.next());
        assertFalse(last.hasNext());
        assertThrows(NoSuchElementException.class, last::next);
    }
}
