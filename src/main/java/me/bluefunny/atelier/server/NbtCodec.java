package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import me.bluefunny.atelier.edit.NbtPatch;

/** Do not send arbitrary exception messages or codec diagnostics containing player data to logs. */
final class NbtCodec {
    private NbtCodec() {
    }

    static final class Invalid extends IllegalArgumentException {
        Invalid(String reason) {
            super(reason);
        }
    }

    static void check(ServerPlayer player, BlockState state) {
        if (!(state.getBlock() instanceof EntityBlock) || !state.hasBlockEntity()) {
            throw new Invalid("Expected a block with a block entity");
        }
        if (state.getBlock() instanceof GameMasterBlock && !WorkOrigin.canUseGameMasterBlocks(player)) {
            throw new Invalid("Restricted block");
        }
    }

    static void verify(BlockEntity entity, BlockPos pos, BlockState state) {
        if (entity == null || entity.isRemoved() || !entity.getBlockPos().equals(pos)
                || !entity.getType().isValid(state)
                || entity.getBlockState().getBlock() != state.getBlock()) {
            throw new Invalid("Missing or incompatible block entity");
        }
    }

    static BlockEntity create(BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof EntityBlock block)) {
            throw new Invalid("Expected a block entity");
        }
        var entity = block.newBlockEntity(pos, state);
        verify(entity, pos, state);
        return entity;
    }

    static CompoundTag save(BlockEntity entity, HolderLookup.Provider lookup) {
        var problems = new ProblemReporter.Collector();
        var output = TagValueOutput.createWithContext(problems, lookup);
        entity.saveWithoutMetadata(output);
        if (!problems.isEmpty()) {
            throw new Invalid("Block entity could not be serialized");
        }

        var tag = output.buildResult();
        try {
            NbtPatch.check(tag);
        } catch (IllegalArgumentException invalid) {
            throw new Invalid("Saved NBT exceeds size or nesting limits");
        }

        return tag;
    }

    static void load(BlockEntity entity, CompoundTag tag, HolderLookup.Provider lookup) {
        var problems = new ProblemReporter.Collector();
        entity.loadWithComponents(TagValueInput.create(problems, lookup, tag.copy()));
        if (!problems.isEmpty()) {
            throw new Invalid("Block entity decoder rejected NBT fields or types");
        }
    }

    static JsonObject describe(BlockEntity entity, CompoundTag tag) {
        var result = new JsonObject();
        result.addProperty("block", BlockStateParser.serialize(entity.getBlockState()));
        result.addProperty("id", BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString());
        result.addProperty("snbt", tag.toString());
        return result;
    }

    static JsonObject inspect(ServerPlayer player, BlockState state) {
        check(player, state);
        var lookup = player.registryAccess();
        try {
            var entity = create(BlockPos.ZERO, state);
            var data = save(entity, lookup);
            var result = describe(entity, data);
            var problems = new ProblemReporter.Collector();
            var probe = new NbtFields(TagValueInput.create(problems, lookup, data.copy()));
            entity.loadWithComponents(probe);
            result.add("observedFields", probe.fields());
            result.addProperty("defaultDecoded", problems.isEmpty());
            result.addProperty("partial", true);
            return result;
        } catch (Invalid failure) {
            throw failure;
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError failure) {
            throw new Invalid("Default introspection failed (" + failure.getClass().getSimpleName() + ")");
        }
    }
}
