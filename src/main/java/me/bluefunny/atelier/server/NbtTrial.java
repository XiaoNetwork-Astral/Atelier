package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.edit.NbtBatch.Sample;
import me.bluefunny.atelier.edit.NbtPatch;

/** Validate a bounded set of actual placements in one private chunk. Never return evolved data for construction. */
final class NbtTrial {
    static final int MIN_TICKS = 100;
    private static final int SILENT = Block.UPDATE_SKIP_ALL_SIDEEFFECTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS;
    private static final ChunkPos CHUNK = new ChunkPos(0, 0);
    private static final ThreadLocal<NbtTrial> CURRENT = new ThreadLocal<>();
    private final TicketType ticket = new TicketType(0, false, TicketType.TicketUse.LOADING);
    private final ScratchBudget budget = new ScratchBudget();
    private final List<Sample> samples;
    private final ArrayList<BlockPos> installed = new ArrayList<>();
    private final int requested;
    private final Runnable guard;
    private final ServerPlayer player;
    private final ScratchLevel level;
    private final boolean diagnostic;
    private final JsonObject report = new JsonObject();
    private int elapsed;
    private int chunkWaitTicks;
    private int index;
    private boolean held;
    private String phase = "initialize";
    private BlockPos writing;
    private BlockState placing;
    final CompletableFuture<JsonObject> receipt = new CompletableFuture<>();

    NbtTrial(ScratchLevel level, ServerPlayer player, List<Sample> samples, int ticks, boolean diagnostic,
            Runnable guard) {
        if (ticks < MIN_TICKS || ticks > 600 || samples.isEmpty() || samples.size() > 16) {
            throw new IllegalArgumentException("Use 1 to 16 NBT samples and 100 to 600 ticks");
        }

        this.level = level;
        this.player = player;
        this.samples = samples;
        this.guard = guard;
        this.requested = ticks;
        this.diagnostic = diagnostic;
    }

    // The one authorized placement is consumed at the first setBlock call, before any mod callbacks run.
    static boolean permit(Level world, BlockPos pos, BlockState state) {
        var job = CURRENT.get();
        if (job == null || job.level != world) {
            return false;
        }
        if (pos.equals(job.writing) && state == job.placing) {
            job.writing = null;
            return true;
        }
        if (job.cleaning) {
            return false;
        }

        job.countUpdate();
        if (job.phase.equals("tick") && job.sameSample(pos, state.getBlock())) {
            return true;
        }
        throw new NbtCodec.Invalid("Trial attempted to change another block or replace its own block type");
    }

    private record Event(int sample, int kind, int data) {
    }

    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final Map<Integer, Long> scheduled = new HashMap<>();
    private int updates;
    private int executed;
    private int tickerCalls;
    private boolean cleaning;
    private boolean cancelled;

    static void checkChunk(ScratchLevel level, int x, int z) {
        var job = CURRENT.get();
        if (job != null && job.level == level && (x < -1 || x > 1 || z < -1 || z > 1)) {
            throw new NbtCodec.Invalid("Trial requested chunks outside its test area");
        }
    }

    private boolean sameSample(BlockPos pos, Block block) {
        return index >= 0 && index < installed.size() && pos.equals(installed.get(index))
                && samples.get(index).image().state().is(block);
    }

    private void countUpdate() {
        if (++updates > 256) {
            throw new NbtCodec.Invalid("Trial update limit exceeded");
        }
    }

    // Do not register work in the live level scheduler. Run self-updates inside this job's guard instead.
    static boolean schedule(Object scheduler, ScheduledTick<?> tick) {
        var job = CURRENT.get();
        if (job == null || scheduler != job.level.getBlockTicks() && scheduler != job.level.getFluidTicks()) {
            return false;
        }
        if (job.cleaning) {
            return true;
        }

        job.countUpdate();
        if (!(tick.type() instanceof Block block) || !job.sameSample(tick.pos(), block)) {
            throw new NbtCodec.Invalid("Trial requires a fluid or another block's scheduled update");
        }
        long due = job.elapsed + Math.clamp(tick.triggerTick() - job.level.getGameTime(), 1L, 601L);
        job.scheduled.putIfAbsent(job.index, due);
        return true;
    }

    static boolean event(Level level, BlockPos pos, Block block, int kind, int data) {
        var job = CURRENT.get();
        if (job == null || level != job.level) {
            return false;
        }
        if (job.cleaning) {
            return true;
        }

        job.countUpdate();
        if (!job.sameSample(pos, block) || job.events.size() >= 64) {
            throw new NbtCodec.Invalid("Trial requires unsupported block events");
        }
        var event = new Event(job.index, kind, data);
        if (!job.events.contains(event)) {
            job.events.addLast(event);
        }

        return true;
    }

    private void advanceEvents() {
        for (int i = events.size(); i > 0; i--) {
            var event = events.removeFirst();
            index = event.sample;
            var pos = installed.get(index);
            var state = level.getBlockState(pos);
            if (!sameSample(pos, state.getBlock())) {
                throw new NbtCodec.Invalid("Event target changed");
            }

            state.triggerEvent(level, pos, event.kind, event.data);
            executed++;
        }
    }

    private void put(BlockPos pos, BlockState state) {
        writing = pos;
        placing = state;
        try {
            level.setBlock(pos, state, SILENT, 0);
            if (level.getBlockState(pos) != state) {
                throw new NbtCodec.Invalid("Scratch placement failed");
            }
        } finally {
            writing = null;
            placing = null;
        }
    }

    private BlockEntity sample(BlockPos pos, BlockState state) {
        if (level.getBlockState(pos) != state) {
            throw new NbtCodec.Invalid("Scratch state changed");
        }
        var entity = level.getBlockEntity(pos);
        NbtCodec.verify(entity, pos, state);
        return entity;
    }

    private BlockEntity reload(BlockPos pos, BlockState state, CompoundTag data) {
        var previous = sample(pos, state);
        put(pos, Blocks.AIR.defaultBlockState());
        put(pos, state);
        var fresh = sample(pos, state);
        if (fresh == previous || fresh.getType() != previous.getType()) {
            throw new NbtCodec.Invalid("Block entity was not recreated");
        }

        NbtCodec.load(fresh, data, level.registryAccess());
        return fresh;
    }

    // Loading a cold chunk synchronously can stall the main level, especially with tall terrain packs.
    private boolean ready() {
        var chunks = level.getChunkSource();
        if (!held) {
            held = true;
            chunks.addTicketWithRadius(ticket, CHUNK, 0);
        }

        if (chunks.getChunkNow(CHUNK.x, CHUNK.z) != null) {
            return true;
        }
        if (chunkWaitTicks >= 200) {
            throw new NbtCodec.Invalid("Timed out loading the trial chunk");
        }

        chunkWaitTicks++;
        return false;
    }

    private void install() {
        phase = "decode";
        for (index = 0; index < samples.size(); index++) {
            var entry = samples.get(index);
            var pos = new BlockPos(2 + (index % 4) * 4, 64, 2 + (index / 4) * 4);
            var state = entry.image().state();
            NbtCodec.check(player, state);
            if (!level.getBlockState(pos).isAir()) {
                throw new IllegalStateException("Dirty trial");
            }

            installed.add(pos);
            put(pos, state);
            var entity = sample(pos, state);
            var data = entry.image().data();
            NbtCodec.load(entity, data, level.registryAccess());
            var first = NbtCodec.save(entity, level.registryAccess());
            entity = reload(pos, state, first);
            var second = NbtCodec.save(entity, level.registryAccess());
            boolean stable = first.equals(second);
            boolean retained = NbtPatch.retained(data, first);
            if (diagnostic) {
                report.addProperty("input", data.toString());
                report.addProperty("decoded", first.toString());
                report.addProperty("reloaded", second.toString());
                report.addProperty("stable", stable);
                report.addProperty("retained", retained);
            }

            if (!stable || !retained) {
                throw new NbtCodec.Invalid(stable
                        ? "Block data changed on decode. Simulate and compare input with decoded, including nested defaults"
                        : "Block entity did not round-trip consistently");
            }
        }
    }

    private <T extends BlockEntity> void tick(BlockEntityType<T> type, BlockEntity entity, BlockPos pos,
            BlockState state) {
        var ticker = ((EntityBlock) state.getBlock()).getTicker(level, state, type);
        if (ticker != null) {
            // The type comes directly from this entity.
            @SuppressWarnings("unchecked")
            T target = (T) entity;
            ticker.tick(level, pos, state, target);
            tickerCalls++;
        }
    }

    private void step() {
        phase = "tick";
        budget.begin(false);
        updates = 0;
        advanceEvents();
        for (index = 0; index < samples.size(); index++) {
            var pos = installed.get(index);
            var state = level.getBlockState(pos);
            if (!sameSample(pos, state.getBlock())) {
                throw new NbtCodec.Invalid("Sample block type changed");
            }
            if (scheduled.getOrDefault(index, Long.MAX_VALUE) <= elapsed + 1) {
                scheduled.remove(index);
                state.tick(level, pos, level.random);
                executed++;
                state = level.getBlockState(pos);
            }

            var entity = sample(pos, state);
            tick(entity.getType(), entity, pos, state);
            var actual = level.getBlockState(pos);
            if (!sameSample(pos, actual.getBlock())) {
                throw new NbtCodec.Invalid("Sample block type changed");
            }

            sample(pos, actual);
        }
        if (budget.overTime()) {
            throw new NbtCodec.Invalid("Trial CPU budget exceeded");
        }

        elapsed++;
        if (elapsed == requested - 20 || elapsed == requested) {
            phase = elapsed == requested ? "final save" : "reload";
            for (index = 0; index < samples.size(); index++) {
                var pos = installed.get(index);
                var state = level.getBlockState(pos);
                var saved = NbtCodec.save(sample(pos, state), level.registryAccess());
                if (elapsed != requested) {
                    var loaded = reload(pos, state, saved);
                    var restored = NbtCodec.save(loaded, level.registryAccess());
                    if (!saved.equals(restored)) {
                        if (diagnostic && saved.sizeInBytes() + restored.sizeInBytes() <= 8192) {
                            report.addProperty("beforeReload", saved.toString());
                            report.addProperty("afterReload", restored.toString());
                        }

                        var initial = samples.get(index).image().data();
                        if (!NbtPatch.preservesRunningData(initial, saved, restored)) {
                            throw new NbtCodec.Invalid("Running block entity lost or altered data on reload");
                        }
                        // Allow only a reproducible addition of original fields. Never copy runtime data back.
                        var again = reload(pos, state, restored);
                        if (!restored.equals(NbtCodec.save(again, level.registryAccess()))) {
                            throw new NbtCodec.Invalid("Running block entity did not stabilize on reload");
                        }
                    }
                }
            }
        }
    }

    void advance() {
        if (receipt.isDone()) {
            return;
        }
        if (level.failed()) {
            cancel("Scratch level reset after " + level.failure());
            return;
        }

        try {
            guard.run();
        } catch (RuntimeException denied) {
            cancel("NBT trial cancelled because the proposal or access changed");
            return;
        }

        String error = null;
        CURRENT.set(this);
        try {
            if (installed.isEmpty()) {
                if (ready()) {
                    install();
                }
            } else {
                step();
            }
        } catch (NbtCodec.Invalid rejected) {
            error = where() + rejected.getMessage();
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            level.fault(where(), ex);
            error = "Scratch level reset after " + level.failure();
        } finally {
            CURRENT.remove();
        }

        if (error != null || elapsed >= requested) {
            finish(error);
        }
    }

    private String where() {
        return "NBT sample " + (Math.min(index, samples.size() - 1) + 1) + " at "
                + samples.get(Math.min(index, samples.size() - 1)).reference().toShortString()
                + " during " + phase + " after " + elapsed + " ticks: ";
    }

    void cancel(String reason) {
        cancelled = true;
        if (!receipt.isDone()) {
            finish(reason);
        }
    }

    private void finish(String error) {
        cleaning = true;
        CURRENT.set(this);
        try {
            if (!level.failed()) {
                for (var pos : installed) {
                    put(pos, Blocks.AIR.defaultBlockState());
                }
            }

            if (held) {
                level.getChunkSource().removeTicketWithRadius(ticket, CHUNK, 0);
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            level.fault("trial cleanup", ex);
            error = "Scratch level reset after " + level.failure();
        } finally {
            CURRENT.remove();
        }

        if (error != null && (cancelled || !diagnostic || level.failed())) {
            receipt.completeExceptionally(
                    level.failed() ? new ScratchLevel.Reset(level.failure()) : new IllegalStateException(error));
            return;
        }

        report.addProperty("updates", executed);
        report.addProperty("pendingUpdates", scheduled.size() + events.size());
        report.addProperty("tickerCalls", tickerCalls);
        report.addProperty("samples", samples.size());
        report.addProperty("chunkWaitTicks", chunkWaitTicks);
        report.addProperty("ticks", elapsed);
        report.addProperty("accepted", error == null);
        if (error != null) {
            report.addProperty("reason", error);
        }

        receipt.complete(report);
    }
}
