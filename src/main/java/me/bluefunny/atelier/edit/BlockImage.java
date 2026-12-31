package me.bluefunny.atelier.edit;

import java.util.Objects;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueOutput;

/** Server-side block state and, when present, its contents without world coordinates. */
public record BlockImage(BlockState state, @Nullable CompoundTag data, @Nullable ResourceKey<Biome> biome,
        @Nullable EntityIssue entityIssue) {
    public enum EntityIssue {
        MISSING("Missing block entity"),
        UNKNOWN("Block entity could not be verified");

        private final String reason;

        EntityIssue(String reason) {
            this.reason = reason;
        }

        public String message(BlockPos pos) {
            return reason + " at " + pos.toShortString();
        }
    }

    public static final class EntityUnavailable extends IllegalArgumentException {
        private final EntityIssue issue;

        private EntityUnavailable(EntityIssue issue, BlockPos pos) {
            super(issue.message(pos));
            this.issue = issue;
        }

        public EntityIssue issue() {
            return issue;
        }
    }

    public BlockImage(BlockState state, @Nullable CompoundTag data) {
        this(state, data, null);
    }

    public BlockImage(BlockState state, @Nullable CompoundTag data, @Nullable ResourceKey<Biome> biome) {
        this(state, data, biome, null);
    }

    public BlockImage withBiome(ResourceKey<Biome> value) {
        return new BlockImage(state, data, value, entityIssue);
    }

    public boolean sameBlock(BlockImage other) {
        return state == other.state && entityIssue == other.entityIssue && Objects.equals(data, other.data);
    }

    public void requireValidEntity(BlockPos pos) {
        if (entityIssue != null) {
            throw new EntityUnavailable(entityIssue, pos);
        }
    }

    public static boolean compatibleEntity(BlockEntity entity, BlockPos pos, BlockState state) {
        return state.hasBlockEntity() && !entity.isRemoved() && entity.getBlockPos().equals(pos)
                && entity.getType().isValid(state) && entity.getBlockState().getBlock() == state.getBlock();
    }

    public static @Nullable BlockEntity createEntity(BlockPos pos, BlockState state) {
        if (!state.hasBlockEntity()) {
            return null;
        }
        // Vanilla installs a moving piston's entity from the moving block and motion context, not this factory.
        if (!(state.getBlock() instanceof EntityBlock block) || state.getBlock() instanceof MovingPistonBlock) {
            throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
        }
        try {
            var entity = block.newBlockEntity(pos.immutable(), state);
            if (entity == null || entity.getLevel() == null && compatibleEntity(entity, pos, state)) {
                return entity;
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError failure) {
            // Modded factory exceptions may include private data.
        }
        throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
    }

    public static @Nullable BlockEntity liveEntity(LevelChunk chunk, BlockPos pos, BlockState state) {
        if (chunk.getBlockState(pos) != state) {
            throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
        }
        return entityAt(chunk, pos, state);
    }

    private static @Nullable BlockEntity entityAt(LevelChunk chunk, BlockPos pos, BlockState state) {
        var column = chunk.getPos();
        if (column.x() != (pos.getX() >> 4) || column.z() != (pos.getZ() >> 4)) {
            throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
        }
        // The vanilla getter can promote or discard packed NBT even with CHECK. Do not mutate during observation.
        var entity = chunk.getBlockEntities().get(pos);
        if (chunk.getBlockEntityNbt(pos) != null) {
            throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
        }
        if (entity != null) {
            if (entity.getLevel() == chunk.getLevel() && compatibleEntity(entity, pos, state)) {
                return entity;
            }
            throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
        }
        if (state.getBlock() instanceof MovingPistonBlock || createEntity(pos, state) != null) {
            throw new EntityUnavailable(EntityIssue.MISSING, pos);
        }
        return null;
    }

    static @Nullable CompoundTag readContents(LevelChunk chunk, BlockPos pos, BlockState state) {
        var entity = entityAt(chunk, pos, state);
        if (entity == null) {
            return null;
        }
        try {
            var problems = new ProblemReporter.Collector();
            var output = TagValueOutput.createWithContext(problems, chunk.getLevel().registryAccess());
            entity.saveWithoutMetadata(output);
            if (problems.isEmpty()) {
                return output.buildResult();
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError failure) {
            // Do not treat a partially serialized entity as an empty one.
        }
        throw new EntityUnavailable(EntityIssue.UNKNOWN, pos);
    }

    /** Compare only structural initialization, without exposing any of the entity's contents. */
    public static boolean initializedBelt(LevelChunk chunk, BlockPos pos, BlockState expected,
            BlockPos controller, int length, int index) {
        if (chunk.getBlockState(pos) != expected) {
            return false;
        }
        try {
            return BlockLinks.beltData(readContents(chunk, pos, expected), controller, length, index);
        } catch (EntityUnavailable unavailable) {
            return false;
        }
    }

    public static BlockImage of(BlockState state) {
        return new BlockImage(state, null);
    }

    public static BlockImage read(LevelChunk chunk, BlockPos pos) {
        var state = chunk.getBlockState(pos);
        var biome = chunk.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2).unwrapKey().orElse(null);
        try {
            return new BlockImage(state, readContents(chunk, pos, state), biome);
        } catch (EntityUnavailable failure) {
            return new BlockImage(state, null, biome, failure.issue());
        }
    }

    /** A plain placement leaves the contents of an existing block alone. */
    public boolean matches(BlockImage actual) {
        return entityIssue == null && actual.entityIssue == null && state == actual.state
                && (biome == null || biome == actual.biome) && (data == null || data.equals(actual.data));
    }
}
