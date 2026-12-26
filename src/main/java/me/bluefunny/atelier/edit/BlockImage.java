package me.bluefunny.atelier.edit;

import java.util.Objects;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** Server-side block state and, when present, its contents without world coordinates. */
public record BlockImage(BlockState state, @Nullable CompoundTag data, @Nullable ResourceKey<Biome> biome) {
    public BlockImage(BlockState state, @Nullable CompoundTag data) {
        this(state, data, null);
    }

    public BlockImage withBiome(ResourceKey<Biome> value) {
        return new BlockImage(state, data, value);
    }

    public boolean sameBlock(BlockImage other) {
        return state == other.state && Objects.equals(data, other.data);
    }

    public static BlockImage of(BlockState state) {
        return new BlockImage(state, null);
    }

    public static BlockImage read(LevelChunk chunk, BlockPos pos) {
        var state = chunk.getBlockState(pos);
        var entity = state.hasBlockEntity() ? chunk.getBlockEntity(pos) : null;
        var biome = chunk.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2).unwrapKey().orElse(null);
        return new BlockImage(state,
                entity == null ? null : entity.saveWithoutMetadata(chunk.getLevel().registryAccess()), biome);
    }

    /** A plain placement leaves the contents of an existing block alone. */
    public boolean matches(BlockImage actual) {
        return state == actual.state && (biome == null || biome == actual.biome)
                && (data == null || data.equals(actual.data));
    }
}
