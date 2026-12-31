package me.bluefunny.atelier.server;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** Simulations and visitor copies occupy disjoint, chunk-aligned halves of one private level. */
final class ScratchPlots {
    private static final int FIRST = 2048;
    private static final int GAP = 96;
    private static final int END = Level.MAX_LEVEL_SIZE - 16;

    private int nextX = FIRST;
    private int rowZ = FIRST;
    private int nextRow = FIRST;

    static final class Exhausted extends IllegalStateException {
        Exhausted() {
            super("No fresh plot fits in this temporary dimension");
        }
    }

    static void check(BlockPos size) {
        if (size.getX() > END - FIRST || size.getZ() > END - FIRST) {
            throw new IllegalArgumentException("Draft and visitor space must fit within the dimension border");
        }
    }

    BlockPos allocate(BlockBox box, int sourceMinY, int bottom, int height) {
        int x = nextX;
        int z = rowZ;
        if (x + box.sizeX() > END) {
            x = FIRST;
            z = nextRow;
        }
        if (z + box.sizeZ() > END || box.sizeY() > height) {
            throw new Exhausted();
        }

        // Never reuse released columns: their unmounted chunks may still contain live state.
        rowZ = z;
        nextX = x + box.sizeX() + GAP;
        nextRow = Math.max(nextRow, z + box.sizeZ() + GAP);
        int y = Math.clamp(sourceMinY, bottom, bottom + height - box.sizeY());
        return new BlockPos(x, y, z);
    }

    static BlockPos display(BlockPos base, BlockBox box) {
        return new BlockPos(base.getX(), base.getY(), -base.getZ() - box.sizeZ());
    }
}
