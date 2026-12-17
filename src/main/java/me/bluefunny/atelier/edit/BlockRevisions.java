package me.bluefunny.atelier.edit;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

public interface BlockRevisions {
    @FunctionalInterface
    interface Listener {
        void changed(int cell, boolean stateChanged);
    }

    long atelier$revision(int x, int y, int z);

    void atelier$changed(int x, int y, int z, boolean stateChanged);

    void atelier$observe(@Nullable Listener listener);

    @Nullable
    Short2LongOpenHashMap atelier$detachRevisions();

    void atelier$restoreRevisions(Short2LongOpenHashMap previous);

    static long at(LevelChunk chunk, BlockPos pos) {
        int sectionIndex = chunk.getSectionIndex(pos.getY());
        LevelChunkSection section = chunk.getSection(sectionIndex);
        return ((BlockRevisions) section).atelier$revision(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    static void contentsChanged(ServerLevel level, BlockPos pos) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return;
        }

        int sectionIndex = chunk.getSectionIndex(pos.getY());
        LevelChunkSection section = chunk.getSection(sectionIndex);
        ((BlockRevisions) section).atelier$changed(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, false);
    }
}
