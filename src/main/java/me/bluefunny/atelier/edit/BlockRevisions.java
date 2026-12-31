package me.bluefunny.atelier.edit;

import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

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
        void changed(int cell, int fields);
    }

    long atelier$revision(short cell, int fields);

    void atelier$changed(int x, int y, int z, int fields);

    boolean atelier$unchanged(short cell, long expected, int fields);

    void atelier$beginBiomes();

    void atelier$endBiomes();

    void atelier$observe(@Nullable Listener listener);

    @Nullable
    Short2LongOpenHashMap atelier$detachRevisions();

    void atelier$restoreRevisions(Short2LongOpenHashMap previous);

    static long at(LevelChunk chunk, BlockPos pos) {
        return at(chunk, pos, ObservedBlock.Fields.ALL);
    }

    static long at(LevelChunk chunk, BlockPos pos, int fields) {
        var section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
        return ((BlockRevisions) section).atelier$revision(SectionPos.sectionRelativePos(pos), fields);
    }

    static boolean unchanged(LevelChunk chunk, BlockPos pos, long expected, int fields) {
        var section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
        return ((BlockRevisions) section).atelier$unchanged(SectionPos.sectionRelativePos(pos),
                expected, fields);
    }

    static void contentsChanged(ServerLevel level, BlockPos pos) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return;
        }

        int sectionIndex = chunk.getSectionIndex(pos.getY());
        var section = chunk.getSection(sectionIndex);
        ((BlockRevisions) section).atelier$changed(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15,
                ObservedBlock.Fields.CONTENTS);
    }
}
