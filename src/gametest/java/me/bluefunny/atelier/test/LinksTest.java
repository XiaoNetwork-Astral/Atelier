package me.bluefunny.atelier.test;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.BlockRevisions;

public final class LinksTest {
    private LinksTest() {
    }

    public static void run(ServerPlayer player) {
        checkStateLinks();
        checkBlockEntityRevision(player);
    }

    private static void checkStateLinks() {
        BlockPos base = new BlockPos(5, 103, 5);
        BlockState doorLower = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
        BlockState doorUpper = doorLower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        checkPair(base, doorLower, base.above(), doorUpper, "door");
        if (BlockLinks.paired(base, doorLower, base.above(), doorLower)) {
            throw new AssertionError("A door pair accepted a matching half instead of the opposite half");
        }

        BlockState bedFoot = Blocks.RED_BED.defaultBlockState()
                .setValue(BedBlock.PART, BedPart.FOOT)
                .setValue(BedBlock.FACING, Direction.NORTH);
        BlockPos bedHeadPos = base.north();
        BlockState bedHead = bedFoot.setValue(BedBlock.PART, BedPart.HEAD);
        checkPair(base, bedFoot, bedHeadPos, bedHead, "bed");
        if (BlockLinks.paired(base, bedFoot, bedHeadPos, bedHead.setValue(BedBlock.FACING, Direction.SOUTH))) {
            throw new AssertionError("A bed pair accepted mismatched facings");
        }

        BlockState plantLower = Blocks.SUNFLOWER.defaultBlockState()
                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
        BlockState plantUpper = plantLower.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
        checkPair(base, plantLower, base.above(), plantUpper, "double plant");

        BlockState chestLeft = Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.NORTH)
                .setValue(ChestBlock.TYPE, ChestType.LEFT);
        BlockPos chestRightPos = base.east();
        BlockState chestRight = chestLeft.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        checkPair(base, chestLeft, chestRightPos, chestRight, "double chest");
        if (BlockLinks.partner(base, Blocks.CHEST.defaultBlockState()) != null) {
            throw new AssertionError("A single chest reported a partner");
        }
    }

    private static void checkPair(BlockPos pos, BlockState state, BlockPos other, BlockState counterpart,
            String name) {
        if (!other.equals(BlockLinks.partner(pos, state)) || !pos.equals(BlockLinks.partner(other, counterpart))
                || !BlockLinks.paired(pos, state, other, counterpart)
                || !BlockLinks.paired(other, counterpart, pos, state)) {
            throw new AssertionError("Incorrect " + name + " partner relation");
        }
    }

    private static void checkBlockEntityRevision(ServerPlayer player) {
        ServerLevel level = player.level();
        BlockPos pos = findEmptyChestPosition(player, level);
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            throw new AssertionError("Player's chest test chunk is not loaded");
        }

        try {
            if (!level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3)) {
                throw new AssertionError("Could not place the revision test chest");
            }
            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
                throw new AssertionError("Chest block entity was not created");
            }

            long initialRevision = BlockRevisions.at(chunk, pos);
            var initialData = BlockImage.read(chunk, pos).data();
            if (initialData == null) {
                throw new AssertionError("Chest block entity data was not captured");
            }

            chest.setItem(0, new ItemStack(Items.DIAMOND));
            long insertedRevision = BlockRevisions.at(chunk, pos);
            chest.setItem(0, ItemStack.EMPTY);
            long restoredRevision = BlockRevisions.at(chunk, pos);
            var restoredData = BlockImage.read(chunk, pos).data();

            if (initialRevision == insertedRevision || insertedRevision == restoredRevision
                    || initialRevision == restoredRevision) {
                throw new AssertionError("Chest contents changed without advancing the observed revision");
            }
            if (!initialData.equals(restoredData)) {
                throw new AssertionError("Chest NBT did not return to its original contents");
            }
        } finally {
            if (chunk.getBlockState(pos).is(Blocks.CHEST)) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
        }
    }

    private static BlockPos findEmptyChestPosition(ServerPlayer player, ServerLevel level) {
        int chunkX = player.getBlockX() >> 4;
        int chunkZ = player.getBlockZ() >> 4;
        var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            throw new AssertionError("Player's current chunk is not loaded");
        }

        for (int z = 2; z < 14; z++) {
            for (int x = 2; x < 14; x++) {
                BlockPos pos = new BlockPos((chunkX << 4) + x, 103, (chunkZ << 4) + z);
                if (chunk.getBlockState(pos).isAir()
                        && chunk.getBlockState(pos.north()).isAir()
                        && chunk.getBlockState(pos.south()).isAir()
                        && chunk.getBlockState(pos.east()).isAir()
                        && chunk.getBlockState(pos.west()).isAir()) {
                    return pos;
                }
            }
        }

        throw new AssertionError("No isolated air position was available near y=103");
    }
}
