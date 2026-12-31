package me.bluefunny.atelier.edit;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;

/** Per proposal only. Equal final block configurations share a trial, never a previous authorization. */
public final class NbtBatch {
    private static final int MAX_CACHED_SOURCES = 64;

    public record Sample(BlockPos reference, BlockImage image) {
    }

    private record Source(BlockState state, CompoundTag base, NbtPatch patch) {
    }

    private enum Origin {
        NEW_TRIAL,
        VERIFIED_TRIAL,
        VERIFIED_IMPORT
    }

    private record Intent(BlockImage image, Origin origin) {
    }

    record Result(SectionCells targets, List<Sample> samples) {
    }

    private final LinkedHashMap<Source, BlockImage> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<BlockPos, Intent> intents = new HashMap<>();
    private final Map<BlockState, CompoundTag> defaults = new HashMap<>();
    private Function<BlockState, CompoundTag> factory;
    private Source recentSource;
    private BlockImage recentResult;

    void bind(Function<BlockState, CompoundTag> factory) {
        this.factory = factory;
    }

    BlockImage apply(BlockPos pos, BlockState state, BlockImage previous, NbtPatch patch) {
        if (!state.hasBlockEntity()) {
            throw new IllegalArgumentException("NBT requires a block entity at " + pos.toShortString());
        }

        var base = previous != null && state.getBlock() == previous.state().getBlock() ? previous.data() : null;
        if (base == null) {
            if (factory == null) {
                throw new IllegalStateException("Block entity template unavailable at " + pos.toShortString());
            }
            base = defaults.computeIfAbsent(state, factory);
            if (base == null) {
                throw new IllegalArgumentException("No block entity template at " + pos.toShortString());
            }
        }

        // Dense ranges often read the same template and patch. Do not hash a large tag at every cell.
        if (recentSource != null && recentSource.state() == state && recentSource.base() == base
                && recentSource.patch() == patch) {
            return recentResult;
        }

        var source = new Source(state, base, patch);
        var result = cache.get(source);
        if (result == null) {
            NbtPatch.checkReadable(base);
            result = new BlockImage(state, patch.applyToCheckedBase(base));
            cache.put(source, result);
            if (cache.size() > MAX_CACHED_SOURCES) {
                cache.pollFirstEntry();
            }
        }
        recentSource = source;
        recentResult = result;
        return result;
    }

    BlockImage track(BlockPos pos, BlockImage result) {
        intents.put(pos.immutable(), new Intent(result, Origin.NEW_TRIAL));
        return result;
    }

    /** The caller retains the source's authorization; only its unchanged block contents bypass a new trial. */
    void inheritVerified(BlockPos pos, BlockImage result) {
        intents.putIfAbsent(pos.immutable(), new Intent(result, Origin.VERIFIED_IMPORT));
    }

    void inheritTrial(BlockPos pos, BlockImage result) {
        intents.put(pos.immutable(), new Intent(result, Origin.VERIFIED_TRIAL));
    }

    Result resolve(List<NativeBatch.Edit> edits) {
        var targets = new SectionCells();
        var distinct = new LinkedHashMap<BlockImage, Sample>();
        BlockImage recentSample = null;
        for (var edit : edits) {
            var target = edit.target();
            if (edit.onlyBiome() || target.matches(edit.before().image())) {
                continue;
            }

            var intent = intents.get(edit.pos());
            if (target.data() == null && intent == null) {
                continue;
            }
            boolean sameConfiguration = intent != null && intent.image().sameBlock(target);
            if (!sameConfiguration && (intent == null || intent.origin() == Origin.VERIFIED_IMPORT
                    || intent.image().state().getBlock() != target.state().getBlock()
                    || !Objects.equals(intent.image().data(), target.data()) || target.entityIssue() != null)) {
                throw new IllegalStateException("Block entity changed while assembling NBT at "
                        + edit.pos().toShortString());
            }
            if (intent.origin() != Origin.VERIFIED_IMPORT) {
                targets.add(edit.pos());
            }
            if (intent.origin() == Origin.NEW_TRIAL || !sameConfiguration) {
                if (recentSample != null && recentSample.state() == target.state()
                        && recentSample.data() == target.data() && recentSample.entityIssue() == target.entityIssue()) {
                    continue;
                }
                var key = target.biome() == null ? target : new BlockImage(target.state(), target.data());
                recentSample = target;
                distinct.computeIfAbsent(key, k -> {
                    NbtPatch.check(k.data());
                    return new Sample(edit.pos(), k);
                });
            }
        }
        return new Result(targets, List.copyOf(distinct.values()));
    }
}
