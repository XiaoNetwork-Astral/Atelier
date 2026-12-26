package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

/** Keep simulations south of the validation area and their read-only displays to the north. */
final class ScratchPlots {
    private static final int FIRST = 2048;
    private static final int GAP = 96;
    private static final int BORDER = Level.MAX_LEVEL_SIZE - 16;

    private final Map<BlockPos, BlockBox> shells = new LinkedHashMap<>();
    private int nextX = FIRST;
    private int rowZ = FIRST;
    private int nextRow = FIRST;

    // Leave the first and last barrier in the same chunk as the adjacent usable cell.
    private static int interior(int start, int length) {
        return ((start + 15) & ~15) + (length % 16 == 15 ? 2 : 1);
    }

    static void check(BlockPos size) {
        if ((long) size.getX() + FIRST + 2 >= BORDER || (long) size.getZ() + FIRST + 32 >= BORDER) {
            throw new IllegalArgumentException("Draft and visitor space must fit within the dimension border");
        }
    }

    BlockPos allocate(BlockBox box, int bottom, int height) {
        int x = interior(nextX, box.sizeX());
        int row = rowZ;
        if ((long) x + box.sizeX() >= BORDER) {
            x = interior(FIRST, box.sizeX());
            row = nextRow;
        }

        int z = interior(row, box.sizeZ());
        if ((long) z + box.sizeZ() + 24 >= BORDER) {
            throw new IllegalStateException("No remaining land in this temporary dimension");
        }

        int y = Math.max(bottom + 1, Math.min(64, bottom + height - box.sizeY() - 1));
        var base = new BlockPos(x, y, z);
        shells.put(base, BlockBox.of(base.offset(-1, -1, -1), base.offset(box.sizeX(), box.sizeY(), box.sizeZ())));

        // Reusing unloading chunks could expose the previous circuit to a new lease.
        rowZ = row;
        nextX = x + box.sizeX() + GAP;
        nextRow = Math.max(nextRow, z + box.sizeZ() + GAP);
        return base;
    }

    static BlockPos display(BlockPos base, BlockBox box) {
        return new BlockPos(base.getX(), base.getY(), -base.getZ() - box.sizeZ() + 1);
    }

    void free(BlockPos base) {
        shells.remove(base);
    }

    Iterable<BlockBox> shells() {
        return shells.values();
    }

    // Only touch the chunk being loaded. A largely empty plot must never force its entire perimeter into memory.
    void enclose(LevelChunk chunk) {
        var pos = chunk.getPos();
        var cursor = new BlockPos.MutableBlockPos();
        var barrier = Blocks.BARRIER.defaultBlockState();
        for (var shell : shells.values()) {
            var min = shell.min();
            var max = shell.max();
            int x1 = Math.max(min.getX(), pos.getMinBlockX());
            int x2 = Math.min(max.getX(), pos.getMaxBlockX());
            int z1 = Math.max(min.getZ(), pos.getMinBlockZ());
            int z2 = Math.min(max.getZ(), pos.getMaxBlockZ());

            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    boolean wall = x == min.getX() || x == max.getX() || z == min.getZ() || z == max.getZ();
                    int step = wall ? 1 : max.getY() - min.getY();
                    for (int y = min.getY(); y <= max.getY(); y += step) {
                        chunk.setBlockState(cursor.set(x, y, z), barrier,
                                Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
                    }
                }
            }
        }
    }
}
