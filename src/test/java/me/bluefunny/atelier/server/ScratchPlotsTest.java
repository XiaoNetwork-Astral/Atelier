package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

final class ScratchPlotsTest {
    @Test
    void simulatedAndDisplayedPlotsReserveOnlyTheirWholeColumns() {
        var plots = new ScratchPlots();
        int previousEnd = 0;
        for (int width : new int[]{16, 32, 128, 256, 1024, 4096, 8208}) {
            var box = BlockBox.of(BlockPos.ZERO, new BlockPos(width - 1, 383, 31));
            var base = plots.allocate(box, -64, -64, 384);
            assertEquals(-64, base.getY());
            assertEquals(319, base.getY() + box.max().getY());
            assertTrue(base.getX() >= previousEnd + 96);
            assertEquals(0, base.getX() & 15);
            assertEquals(0, base.getZ() & 15);
            assertEquals(width / 16, ((base.getX() + width - 1) >> 4) - (base.getX() >> 4) + 1);

            var display = ScratchPlots.display(base, box);
            assertEquals(base.getX(), display.getX());
            assertEquals(base.getY(), display.getY());
            assertEquals(0, display.getZ() & 15);
            assertEquals(-base.getZ() - 1, display.getZ() + box.max().getZ());
            previousEnd = base.getX() + width;
        }
    }

    @Test
    void fullHeightOfEachSourceFitsWithoutReservingAFloorOrRoof() {
        var plots = new ScratchPlots();
        var nether = BlockBox.of(BlockPos.ZERO, new BlockPos(15, 255, 15));
        assertEquals(0, plots.allocate(nether, 0, -64, 384).getY());
        assertEquals(-64, plots.allocate(nether, -128, -64, 384).getY());
        assertEquals(64, plots.allocate(nether, 256, -64, 384).getY());
        var tall = BlockBox.of(BlockPos.ZERO, new BlockPos(15, 4063, 15));
        assertThrows(ScratchPlots.Exhausted.class, () -> plots.allocate(tall, -2032, -64, 384));
        assertEquals(-2032, plots.allocate(tall, -2032, -2032, 4064).getY());
    }

    @Test
    void startsANewRowAndRejectsOverflow() {
        var plots = new ScratchPlots();
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(19_999_999, 127, 15));
        var first = plots.allocate(box, 0, 0, 128);
        var next = plots.allocate(box, 0, 0, 128);
        assertEquals(first.getX(), next.getX());
        assertTrue(next.getZ() - first.getZ() >= box.sizeZ() + 96);
        assertThrows(IllegalArgumentException.class, () -> ScratchPlots.check(new BlockPos(Integer.MAX_VALUE, 1, 1)));
    }

    @Test
    void aBorderFillingPlotRequiresAnotherWorldEvenAfterRelease() {
        var plots = new ScratchPlots();
        int size = Level.MAX_LEVEL_SIZE - 16 - 2048;
        ScratchPlots.check(new BlockPos(size, 128, size));
        assertThrows(IllegalArgumentException.class, () -> ScratchPlots.check(new BlockPos(16, 128, size + 16)));
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(size - 1, 127, size - 1));
        var base = plots.allocate(box, 0, 0, 128);
        assertEquals(Level.MAX_LEVEL_SIZE - 16, base.getX() + size);
        assertEquals(-Level.MAX_LEVEL_SIZE + 16, ScratchPlots.display(base, box).getZ());
        assertThrows(ScratchPlots.Exhausted.class, () -> plots.allocate(box, 0, 0, 128));
        assertEquals(base, new ScratchPlots().allocate(box, 0, 0, 128));
    }
}
