package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;

final class BeltInitializationTest {
    @Test
    void aLiveChainNeedsTheApprovedLengthIndexAndController() {
        var start = new BlockPos(325, 67, -1040);
        int length = 19;
        int index = 9;
        var part = new CompoundTag();
        part.putInt("Length", length);
        part.putInt("Index", index);
        part.putBoolean("IsController", false);
        part.put("Controller", BlockPos.CODEC.encodeStart(NbtOps.INSTANCE, start).getOrThrow());
        assertTrue(BlockLinks.beltData(part, start, length, index));
        assertFalse(BlockLinks.beltData(null, start, length, index));
        assertFalse(BlockLinks.beltData(part, start, length - 1, index));
        assertFalse(BlockLinks.beltData(part, start, length, index + 1));
        assertFalse(BlockLinks.beltData(part, start.east(), length, index));

        part.remove("Controller");
        assertFalse(BlockLinks.beltData(part, start, length, index));
        part.put("Controller", BlockPos.CODEC.encodeStart(NbtOps.INSTANCE, start).getOrThrow());
        part.putBoolean("IsController", true);
        assertFalse(BlockLinks.beltData(part, start, length, index));
        part.putInt("Index", 0);
        assertTrue(BlockLinks.beltData(part, start, length, 0));
        part.putBoolean("IsController", false);
        assertFalse(BlockLinks.beltData(part, start, length, 0));
    }
}
