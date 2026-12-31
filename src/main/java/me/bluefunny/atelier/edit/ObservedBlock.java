package me.bluefunny.atelier.edit;

import java.util.Objects;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

/** Comparing the image alone misses a later edit that restored the same material. */
public record ObservedBlock(BlockImage image, long revision) {
    public static final class Fields {
        public static final int STATE = 1;
        public static final int CONTENTS = 2;
        public static final int BIOME = 4;
        public static final int BLOCK = STATE | CONTENTS;
        public static final int ALL = BLOCK | BIOME;

        private Fields() {
        }
    }

    public record Version(LevelChunk chunk, long revision) {
        public boolean current(BlockPos pos) {
            return chunk.getLevel() instanceof ServerLevel level
                    && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == chunk
                    && BlockRevisions.at(chunk, pos) == revision;
        }
    }

    public static Version version(LevelChunk chunk, BlockPos pos) {
        return new Version(chunk, BlockRevisions.at(chunk, pos));
    }

    public static ObservedBlock read(LevelChunk chunk, BlockPos pos) {
        long revision = BlockRevisions.at(chunk, pos);
        return new ObservedBlock(BlockImage.read(chunk, pos), revision);
    }

    public boolean matches(LevelChunk chunk, BlockPos pos, int fields) {
        try {
            return matchesKnown(chunk, pos, fields);
        } catch (BlockImage.EntityUnavailable failure) {
            return false;
        }
    }

    boolean matchesKnown(LevelChunk chunk, BlockPos pos, int fields) {
        if (!BlockRevisions.unchanged(chunk, pos, revision, fields)) {
            return false;
        }

        if ((fields & Fields.BIOME) != 0
                && !Objects.equals(image.biome(), chunk.getNoiseBiome(
                        pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2).unwrapKey().orElse(null))) {
            return false;
        }

        if ((fields & Fields.BLOCK) == 0) {
            return true;
        }

        var state = chunk.getBlockState(pos);
        if ((fields & Fields.STATE) != 0 && image.state() != state) {
            return false;
        }
        if ((fields & Fields.CONTENTS) == 0) {
            return true;
        }

        image.requireValidEntity(pos);
        return Objects.equals(image.data(), BlockImage.readContents(chunk, pos, state))
                && BlockRevisions.unchanged(chunk, pos, revision, fields);
    }
}
