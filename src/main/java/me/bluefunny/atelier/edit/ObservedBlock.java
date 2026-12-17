package me.bluefunny.atelier.edit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;

/** Comparing the image alone misses a later edit that restored the same material. */
public record ObservedBlock(BlockImage image, long revision) {
    public static ObservedBlock read(LevelChunk chunk, BlockPos pos) {
        return new ObservedBlock(BlockImage.read(chunk, pos), BlockRevisions.at(chunk, pos));
    }
}
