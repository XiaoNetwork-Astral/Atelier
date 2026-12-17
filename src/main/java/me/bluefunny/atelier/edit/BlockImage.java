package me.bluefunny.atelier.edit;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** Server-side block state and, when present, its contents without world coordinates. */
public record BlockImage(BlockState state, @Nullable CompoundTag data) {
    public static BlockImage of(BlockState state) {
        return new BlockImage(state, null);
    }

    public static BlockImage read(LevelChunk chunk, BlockPos pos) {
        var state = chunk.getBlockState(pos);
        var entity = state.hasBlockEntity() ? chunk.getBlockEntity(pos) : null;
        return entity == null
                ? of(state)
                : new BlockImage(state, entity.saveWithoutMetadata(chunk.getLevel().registryAccess()));
    }

    /** A plain placement leaves the contents of an existing block alone. */
    public boolean matches(BlockImage actual) {
        return state == actual.state && (data == null || data.equals(actual.data));
    }
}
