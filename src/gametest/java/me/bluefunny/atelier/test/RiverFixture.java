package me.bluefunny.atelier.test;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

final class RiverFixture {
    public static final BlockPos WEST = new BlockPos(15, 80, 8);
    public static final BlockPos EAST = new BlockPos(16, 80, 8);
    public static final BlockPos PROTECTED = new BlockPos(15, 80, 9);
    public static final BlockPos NORTH = new BlockPos(15, 79, 0);
    public static final BlockPos SOUTH = new BlockPos(15, 79, 16);
    public static final BlockState TARGET = Blocks.OAK_PLANKS.defaultBlockState();

    private static final int MIN_X = 10;
    private static final int MAX_X = 21;
    private static final int MIN_Y = 64;
    private static final int MAX_Y = 82;
    private static final int MIN_Z = -3;
    private static final int MAX_Z = 19;
    private static final int WATER_BOTTOM_Y = 70;
    private static final int WATER_TOP_Y = 72;

    private RiverFixture() {
    }

    static void reset(ServerLevel level, boolean swapped) {
        BlockState air = Blocks.AIR.defaultBlockState();
        for (int x = MIN_X; x <= MAX_X; x++) {
            for (int z = MIN_Z; z <= MAX_Z; z++) {
                for (int y = MIN_Y; y <= MAX_Y; y++) {
                    level.setBlock(new BlockPos(x, y, z), air, 2);
                }
            }
        }

        buildBanksAndChannel(level);
        carveTunnel(level);

        level.setBlock(WEST, swapped ? air : TARGET, 2);
        level.setBlock(EAST, swapped ? TARGET : air, 2);
        level.setBlock(PROTECTED, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
    }

    private static void buildBanksAndChannel(ServerLevel level) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        for (int x = MIN_X; x <= MAX_X; x++) {
            for (int z = MIN_Z; z <= MAX_Z; z++) {
                boolean bank = z <= 0 || z >= 16 || x == MIN_X || x == MAX_X;
                if (bank) {
                    for (int y = MIN_Y; y < 77; y++) {
                        level.setBlock(new BlockPos(x, y, z), stone, 2);
                    }

                    level.setBlock(new BlockPos(x, 77, z), dirt, 2);
                    level.setBlock(new BlockPos(x, 78, z), dirt, 2);
                    level.setBlock(new BlockPos(x, 79, z), grass, 2);
                } else {
                    level.setBlock(new BlockPos(x, 69, z), stone, 2);
                    for (int y = WATER_BOTTOM_Y; y <= WATER_TOP_Y; y++) {
                        level.setBlock(new BlockPos(x, y, z), water, 2);
                    }
                }
            }
        }
    }

    private static void carveTunnel(ServerLevel level) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();

        // Keep a five-wide, three-high passage below the riverbed and through both banks.
        for (int z = -2; z <= 18; z++) {
            for (int x = 12; x <= 18; x++) {
                level.setBlock(new BlockPos(x, 64, z), stone, 2);
                level.setBlock(new BlockPos(x, 68, z), stone, 2);
            }

            for (int y = 65; y <= 67; y++) {
                level.setBlock(new BlockPos(12, y, z), stone, 2);
                level.setBlock(new BlockPos(18, y, z), stone, 2);
                for (int x = 13; x <= 17; x++) {
                    level.setBlock(new BlockPos(x, y, z), air, 2);
                }
            }
        }
    }
}
