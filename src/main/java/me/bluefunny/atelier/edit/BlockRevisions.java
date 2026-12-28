package me.bluefunny.atelier.edit;

import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

public interface BlockRevisions {
    // One clock orders changes across sections, including restored undo chains.
    final class Clock {
        private static final AtomicLong NEXT = new AtomicLong();

        private Clock() {
        }

        public static long next() {
            return NEXT.incrementAndGet();
        }

        public static void reserve(long through) {
            NEXT.accumulateAndGet(through, Math::max);
        }
    }

    @FunctionalInterface
    interface Listener {
        void changed(int cell, boolean stateChanged);
    }

    long atelier$revision(int x, int y, int z);

    void atelier$changed(int x, int y, int z, boolean stateChanged);

    void atelier$beginBiomes();

    void atelier$endBiomes();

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
