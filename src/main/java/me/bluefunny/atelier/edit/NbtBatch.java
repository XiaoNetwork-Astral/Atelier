package me.bluefunny.atelier.edit;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Per proposal only. Equal final block configurations share a trial, never a previous authorization. */
public final class NbtBatch {
    public record Sample(BlockPos reference, BlockImage image) {
    }

    private record Source(BlockState state, CompoundTag base, NbtPatch patch) {
    }

    private final Map<Source, BlockImage> cache = new HashMap<>();

    private record Intent(Block block, CompoundTag data) {
    }

    private final Set<Intent> intents = new HashSet<>();
    private final Map<BlockState, CompoundTag> defaults = new HashMap<>();
    private Function<BlockState, CompoundTag> factory;
    private long bytes;
    private int cells;

    public void bind(Function<BlockState, CompoundTag> factory) {
        this.factory = factory;
    }

    BlockImage apply(BlockState state, BlockImage previous, NbtPatch patch) {
        if (factory == null) {
            throw new IllegalStateException("NBT edits require a server trial");
        }
        if (!state.hasBlockEntity()) {
            throw new IllegalArgumentException("NBT requires a block entity at every target");
        }

        var base = state.getBlock() == previous.state().getBlock() ? previous.data() : null;
        if (base == null) {
            base = defaults.computeIfAbsent(state, factory);
        }
        NbtPatch.check(base);
        var result = cache.computeIfAbsent(new Source(state, base, patch), source -> {
            if (cache.size() >= 64) {
                throw new IllegalArgumentException("Split NBT changes into smaller batches");
            }

            var data = source.patch.apply(source.base);
            return new BlockImage(state, data);
        });
        return track(result);
    }

    BlockImage track(BlockImage result) {
        if (++cells > 65536) {
            throw new IllegalArgumentException("Split NBT changes into at most 65536 positions per proposal");
        }
        intents.add(new Intent(result.state().getBlock(), result.data()));
        bytes += result.data().sizeInBytes();
        if (bytes > 16L * 1024 * 1024) {
            throw new IllegalArgumentException("Split NBT changes to fit 16 MiB per proposal");
        }

        return result;
    }

    public List<Sample> samples(List<NativeBatch.Edit> edits) {
        var distinct = new LinkedHashMap<BlockImage, Sample>();
        for (var edit : edits) {
            var target = edit.target();
            if (target.data() == null || edit.onlyBiome()) {
                continue;
            }
            if (!intents.contains(new Intent(target.state().getBlock(), target.data()))) {
                throw new IllegalStateException("Block entity changed while assembling NBT samples");
            }

            var key = new BlockImage(target.state(), target.data());
            distinct.computeIfAbsent(key, k -> new Sample(edit.pos(), key));
            if (distinct.size() > 16) {
                throw new IllegalArgumentException("Split edits into at most 16 distinct block entity configurations");
            }
        }

        return List.copyOf(distinct.values());
    }
}
