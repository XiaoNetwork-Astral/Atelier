package me.bluefunny.atelier.edit;

import java.util.Comparator;

import net.minecraft.core.BlockPos;

/** Walk neighboring sections in alternating directions, then snake through each section one layer at a time. */
final class BuildOrder {
    private BuildOrder() {
    }

    static final Comparator<BlockPos> POSITIONS = (a, b) -> {
        int section = compareSections(a, b);
        return section != 0 ? section : Integer.compare(cell(a), cell(b));
    };

    static int compareSections(BlockPos a, BlockPos b) {
        int x = a.getX() >> 4;
        int result = Integer.compare(x, b.getX() >> 4);
        if (result != 0) {
            return result;
        }

        int z = a.getZ() >> 4;
        result = Integer.compare(z, b.getZ() >> 4);
        if (result != 0) {
            return (x & 1) == 0 ? result : -result;
        }

        result = Integer.compare(a.getY() >> 4, b.getY() >> 4);
        return ((x ^ z) & 1) == 0 ? result : -result;
    }

    static int cell(BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        int layer = (y & 15) ^ (((x ^ z) >> 4 & 1) * 15);
        int row = (z & 15) ^ (((layer ^ (x >> 4)) & 1) * 15);
        int column = (x & 15) ^ ((row & 1) * 15);
        return layer << 8 | row << 4 | column;
    }
}
