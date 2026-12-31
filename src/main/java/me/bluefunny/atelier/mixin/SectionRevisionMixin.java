package me.bluefunny.atelier.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.ObservedBlock.Fields;

@Mixin(LevelChunkSection.class)
public abstract class SectionRevisionMixin implements BlockRevisions {
    @Unique
    private volatile Short2LongOpenHashMap atelier$revisions;

    // Oldest still-equivalent revision for each unaffected field. Only tracked mutations split this clock.
    @Unique
    private Short2LongOpenHashMap atelier$since;

    @Unique
    private volatile BlockRevisions.Listener atelier$listener;

    @Unique
    private Object[] atelier$biomes;

    @Unique
    private int atelier$biomeWrites;

    // Vanilla replaces the palette; Axiom can also modify it in place. Compare the actual
    // cells once per outer write, and only in sections with active reads or undo revisions.
    @Override
    public void atelier$beginBiomes() {
        if (atelier$biomeWrites == 0 && atelier$listener == null && atelier$revisions == null) {
            return;
        }
        if (atelier$biomeWrites++ != 0) {
            return;
        }
        var section = (LevelChunkSection) (Object) this;
        var previous = new Object[64];
        for (int i = 0; i < previous.length; i++) {
            previous[i] = section.getNoiseBiome(i & 3, i >> 4, i >> 2 & 3);
        }
        atelier$biomes = previous;
    }

    @Override
    public void atelier$endBiomes() {
        if (atelier$biomeWrites == 0 || --atelier$biomeWrites != 0) {
            return;
        }
        var section = (LevelChunkSection) (Object) this;
        var previous = atelier$biomes;
        atelier$biomes = null;
        for (int i = 0; i < previous.length; i++) {
            int x = i & 3;
            int y = i >> 4;
            int z = i >> 2 & 3;
            if (!previous[i].equals(section.getNoiseBiome(x, y, z))) {
                for (int cell = 0; cell < 64; cell++) {
                    atelier$changed(x * 4 + (cell & 3), y * 4 + (cell >> 4), z * 4 + (cell >> 2 & 3), Fields.BIOME);
                }
            }
        }
    }

    @WrapMethod(method = "fillBiomesFromNoise")
    private void atelier$fillBiomes(BiomeResolver resolver, Climate.Sampler sampler, int x, int y, int z,
            Operation<Void> original) {
        atelier$beginBiomes();
        try {
            original.call(resolver, sampler, x, y, z);
        } finally {
            atelier$endBiomes();
        }
    }

    @Override
    public void atelier$observe(@Nullable BlockRevisions.Listener listener) {
        atelier$listener = listener;
    }

    @Override
    public synchronized @Nullable Short2LongOpenHashMap atelier$detachRevisions() {
        var previous = atelier$revisions;
        atelier$revisions = null;
        atelier$since = null;
        atelier$listener = null;
        return previous;
    }

    @Override
    public synchronized void atelier$restoreRevisions(Short2LongOpenHashMap previous) {
        if (atelier$revisions == null) {
            atelier$revisions = previous;
            return;
        }

        for (var entry : previous.short2LongEntrySet()) {
            short key = entry.getShortKey();
            long revision = entry.getLongValue();
            if (revision > atelier$revisions.get(key)) {
                atelier$revisions.put(key, revision);
                if (atelier$since != null) {
                    atelier$split(key, revision, Fields.ALL);
                }
            }
        }
    }

    @Override
    public synchronized long atelier$revision(short key, int fields) {
        if (atelier$revisions == null) {
            atelier$revisions = new Short2LongOpenHashMap();
        }

        long revision = atelier$revisions.get(key);
        if (revision == 0L) {
            revision = BlockRevisions.Clock.next();
            atelier$revisions.put(key, revision);
        }

        return atelier$epoch(key, revision, fields);
    }

    @Override
    public synchronized boolean atelier$unchanged(short cell, long expected, int fields) {
        long current = atelier$revisions == null ? 0L : atelier$revisions.get(cell);
        return expected > 0L && expected <= current && expected >= atelier$epoch(cell, current, fields);
    }

    @Unique
    private long atelier$epoch(short cell, long current, int fields) {
        if (fields == Fields.ALL || atelier$since == null) {
            return current;
        }
        long start = 0;
        for (int field = 1; field <= Fields.ALL; field <<= 1) {
            if ((fields & field) != 0) {
                long since = atelier$since.get((short) (cell | (field << 12)));
                if (since == 0L) {
                    return current;
                }
                start = Math.max(start, since);
            }
        }
        return start;
    }

    @Unique
    private void atelier$split(short cell, long previous, int fields) {
        for (int field = 1; field <= Fields.ALL; field <<= 1) {
            short key = (short) (cell | (field << 12));
            if ((fields & field) != 0) {
                atelier$since.remove(key);
            } else {
                atelier$since.putIfAbsent(key, previous);
            }
        }
    }

    @Override
    public synchronized void atelier$changed(int x, int y, int z, int fields) {
        short key = atelier$key(x, y, z);
        var listener = atelier$listener;
        if (listener != null) {
            listener.changed(key, fields);
        }

        long previous = atelier$revisions == null ? 0L : atelier$revisions.get(key);
        if (previous != 0L) {
            if (atelier$since == null) {
                atelier$since = new Short2LongOpenHashMap();
            }
            atelier$split(key, previous, fields);
            atelier$revisions.put(key, BlockRevisions.Clock.next());
        }
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)"
            + "Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private void atelier$recordRevision(int x, int y, int z, BlockState state, boolean lock,
            CallbackInfoReturnable<BlockState> callback) {
        if ((atelier$listener != null || atelier$revisions != null) && callback.getReturnValue() != state) {
            atelier$changed(x, y, z, Fields.BLOCK);
        }
    }

    @Unique
    private static short atelier$key(int x, int y, int z) {
        // SectionPos.sectionRelativePos layout.
        return (short) ((x << 8) | (z << 4) | y);
    }
}
