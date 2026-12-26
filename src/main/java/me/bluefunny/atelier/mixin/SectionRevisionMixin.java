package me.bluefunny.atelier.mixin;

import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;

import me.bluefunny.atelier.edit.BlockRevisions;

@Mixin(LevelChunkSection.class)
public abstract class SectionRevisionMixin implements BlockRevisions {
    @Unique
    private static final AtomicLong ATELIER$NEXT_REVISION = new AtomicLong();

    @Unique
    private volatile Short2LongOpenHashMap atelier$revisions;

    @Unique
    private volatile BlockRevisions.Listener atelier$listener;

    @Override
    public void atelier$observe(@Nullable BlockRevisions.Listener listener) {
        atelier$listener = listener;
    }

    @Override
    public synchronized @Nullable Short2LongOpenHashMap atelier$detachRevisions() {
        var previous = atelier$revisions;
        atelier$revisions = null;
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
            }
        }
    }

    @Override
    public synchronized long atelier$revision(int x, int y, int z) {
        short key = atelier$key(x, y, z);
        if (atelier$revisions == null) {
            atelier$revisions = new Short2LongOpenHashMap();
        }

        long revision = atelier$revisions.get(key);
        if (revision == 0L) {
            revision = ATELIER$NEXT_REVISION.incrementAndGet();
            atelier$revisions.put(key, revision);
        }

        return revision;
    }

    @Override
    public synchronized void atelier$changed(int x, int y, int z, boolean stateChanged) {
        short key = atelier$key(x, y, z);
        var listener = atelier$listener;
        if (listener != null) {
            listener.changed(key, stateChanged);
        }

        if (atelier$revisions != null && atelier$revisions.containsKey(key)) {
            atelier$revisions.put(key, ATELIER$NEXT_REVISION.incrementAndGet());
        }
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)"
            + "Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private void atelier$recordRevision(int x, int y, int z, BlockState state, boolean lock,
            CallbackInfoReturnable<BlockState> callback) {
        if ((atelier$listener != null || atelier$revisions != null) && callback.getReturnValue() != state) {
            atelier$changed(x, y, z, true);
        }
    }

    @Unique
    private static short atelier$key(int x, int y, int z) {
        // SectionPos.sectionRelativePos layout.
        return (short) ((x << 8) | (z << 4) | y);
    }
}
