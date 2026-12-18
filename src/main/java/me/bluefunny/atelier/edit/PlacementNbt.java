package me.bluefunny.atelier.edit;

import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;

/** A player-authored SNBT overlay on a new block entity. The game owns its identity and position. */
public final class PlacementNbt {
    public static final String KEY = "$nbt";

    private PlacementNbt() {
    }

    public static CompoundTag parse(String text) throws CommandSyntaxException {
        return text.isBlank() ? new CompoundTag() : TagParser.parseCompoundFully(text);
    }

    public static CompoundTag apply(HolderLookup.Provider registry, BlockState state, CompoundTag base,
            CompoundTag overlay) {
        if (!(state.getBlock() instanceof EntityBlock factory))
            throw new IllegalArgumentException("This block has no block entity");
        var entity = factory.newBlockEntity(BlockPos.ZERO, state);
        if (entity == null)
            throw new IllegalArgumentException("Block entity unavailable");
        var tag = base == null ? entity.saveWithoutMetadata(registry) : base.copy();
        tag.merge(overlay);
        var problems = new ProblemReporter.Collector();
        entity.loadWithComponents(TagValueInput.create(problems, registry, tag));
        if (!problems.isEmpty())
            throw new IllegalArgumentException("Invalid block entity data");
        return entity.saveWithoutMetadata(registry);
    }
}
