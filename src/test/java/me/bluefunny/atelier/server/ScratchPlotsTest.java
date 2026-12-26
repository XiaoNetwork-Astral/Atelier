package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

final class ScratchPlotsTest {
    @Test
    void reserveEveryFaceAndAvoidReusingUnloadingChunks() {
        var plots = new ScratchPlots();
        int last = 0;
        for (int size : new int[]{8, 16, 32, 64, 128, 256, 512, 1024, 4095, 8206, 8207, 8208}) {
            var box = BlockBox.of(BlockPos.ZERO, new BlockPos(size - 1, 381, size - 1));
            var base = plots.allocate(box, -64, 384);
            var shell = plots.shells().iterator().next();
            assertEquals(base.offset(-1, -1, -1), shell.min());
            assertEquals(base.offset(size, 382, size), shell.max());
            assertEquals(-64, shell.min().getY());
            assertEquals(319, shell.max().getY());
            assertTrue(shell.min().getX() > last + 64);
            assertEquals(shell.min().getX() >> 4, base.getX() >> 4);
            assertEquals(shell.max().getZ() >> 4, (base.getZ() + size - 1) >> 4);

            var display = ScratchPlots.display(base, box);
            assertEquals(base.getX(), display.getX());
            assertEquals(-base.getZ(), display.getZ() + size - 1);
            last = shell.max().getX();
            plots.free(base);
        }
    }

    @Test
    void startsANewRowAndRejectsOverflow() {
        var plots = new ScratchPlots();
        var box = BlockBox.of(BlockPos.ZERO, new BlockPos(20_000_000, 30, 15));
        var first = plots.allocate(box, 0, 128);
        var next = plots.allocate(box, 0, 128);
        assertEquals(first.getX(), next.getX());
        assertTrue(next.getZ() - first.getZ() > box.sizeZ());
        assertThrows(IllegalArgumentException.class, () -> ScratchPlots.check(new BlockPos(Integer.MAX_VALUE, 1, 1)));
    }
}
