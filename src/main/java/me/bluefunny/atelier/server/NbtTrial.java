package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.edit.NbtBatch.Sample;
import me.bluefunny.atelier.edit.NbtPatch;

/** Validate actual placements without applying evolved data to the proposed edit. */
public final class NbtTrial {
    static final int MIN_TICKS = 100;
    private static final int SILENT = Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int CHUNK_RADIUS = 1;
    private static final int CHUNK_WAIT_TICKS = 200;
    private static final int MAX_SAMPLE_ACTIONS = 4096;
    private static final ThreadLocal<NbtTrial> CURRENT = new ThreadLocal<>();

    private record Event(BlockPos pos, int kind, int data) {
    }

    private static final class Run {
        final Sample sample;
        final ChunkPos chunk;
        final BlockPos pos;
        final BlockPos companion;
        final BlockState companionState;
        final LevelChunkTicks<Block> scheduled = new LevelChunkTicks<>();
        final ArrayDeque<ScheduledTick<Block>> due = new ArrayDeque<>(2);
        final LinkedHashSet<Event> events = new LinkedHashSet<>();
        CompoundTag companionData;
        long gameTime;
        int requestedAt;
        int clockTick;
        int ticks;
        int slowTicks;
        boolean started;
        boolean primaryTicked;
        boolean companionTicked;
        boolean primaryEvent;
        boolean companionEvent;
        boolean held;
        boolean mounted;
        boolean companionMounted;
        boolean done;

        Run(Sample sample, int index, int y) {
            this.sample = sample;
            int stride = 2 * CHUNK_RADIUS + 1;
            chunk = new ChunkPos(index % 4 * stride, index / 4 * stride);
            pos = new BlockPos(chunk.getMinBlockX() + 2, y, chunk.getMinBlockZ() + 2);
            var state = sample.image().state();
            if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                var type = state.getValue(ChestBlock.TYPE);
                companion = pos.relative(ChestBlock.getConnectedDirection(state));
                companionState = state.setValue(ChestBlock.TYPE,
                        type == ChestType.LEFT ? ChestType.RIGHT : ChestType.LEFT);
            } else {
                companion = null;
                companionState = null;
            }
        }

        boolean containsChunk(int x, int z) {
            return x >= chunk.x - CHUNK_RADIUS && x <= chunk.x + CHUNK_RADIUS
                    && z >= chunk.z - CHUNK_RADIUS && z <= chunk.z + CHUNK_RADIUS;
        }

        boolean matches(BlockPos target, Object type) {
            return (pos.equals(target) || target.equals(companion)) && sample.image().state().getBlock() == type;
        }
    }

    private final TicketType<Long> ticket = TicketType.<Long>create("atelier_nbttrial", Long::compare, 0);
    private final ScratchBudget.Trial budget;
    private final List<Run> runs;
    private final int requested;
    private final Runnable guard;
    private final ServerPlayer player;
    private final ScratchLevel level;
    private final boolean diagnostic;
    private final JsonObject report = new JsonObject();
    private int frame;
    private int next;
    private int completed;
    private int chunkWaitTicks;
    private int budgetYields;
    private int executed;
    private int tickerCalls;
    private int actions;
    private Run active;
    private String phase = "load chunks";
    private String category;
    private String blocked;
    private String cancellation;
    private BlockPos writing;
    private BlockState placing;
    private boolean ticking;
    private boolean cleaning;
    final CompletableFuture<JsonObject> receipt = new CompletableFuture<>();

    NbtTrial(ScratchLevel level, ServerPlayer player, List<Sample> samples, int ticks, boolean diagnostic,
            Runnable guard, ScratchLimits limits) {
        if (ticks < MIN_TICKS || ticks > 600 || samples.isEmpty() || samples.size() > 16) {
            throw new IllegalArgumentException("Use 1 to 16 NBT samples and 100 to 600 ticks");
        }

        this.level = level;
        this.player = player;
        this.guard = guard;
        requested = ticks;
        this.diagnostic = diagnostic;
        budget = new ScratchBudget.Trial(limits.cpuMillis());
        runs = new ArrayList<>(samples.size());
        int y = Math.clamp(64, level.getMinBuildHeight() + 1, level.getMaxBuildHeight() - 2);
        for (int i = 0; i < samples.size(); i++) {
            runs.add(new Run(samples.get(i), i, y));
        }
    }

    // Consume the authorized write before block callbacks can re-enter setBlock.
    static boolean permit(Level world, BlockPos pos, BlockState state) {
        var job = CURRENT.get();
        if (job == null) {
            return false;
        }
        if (job.level == world && pos.equals(job.writing) && state == job.placing) {
            job.writing = null;
            return true;
        }
        if (job.cleaning || job.blocked != null) {
            return false;
        }
        if (job.level == world && job.ticking && job.active.matches(pos, state.getBlock())) {
            return job.supports(pos, state) && job.countAction();
        }
        job.block("environment", "block write at " + pos.toShortString()
                + " outside the fixture or changing its block type");
        return false;
    }

    static long gameTime(ScratchLevel level, long actual) {
        var job = CURRENT.get();
        return job != null && job.level == level && job.active.started
                ? job.active.gameTime + job.active.clockTick
                : actual;
    }

    static void checkChunk(ScratchLevel level, int x, int z) {
        var job = CURRENT.get();
        if (job != null && (job.level != level || !job.active.containsChunk(x, z))) {
            job.block("environment", "chunk access outside the fixture: " + x + ", " + z);
            throw new NbtCodec.Invalid(job.blocked);
        }
    }

    private void block(String type, String reason) {
        if (blocked == null && !cleaning) {
            category = type;
            blocked = reason;
        }
    }

    private boolean supports(BlockPos pos, BlockState state) {
        if (!state.getFluidState().isEmpty()) {
            block("environment", "fluid state at " + pos.toShortString());
        } else if (state.isRandomlyTicking()) {
            block("environment", "random ticks at " + pos.toShortString());
        }
        return blocked == null;
    }

    private void checkBlocked() {
        if (blocked != null) {
            throw new NbtCodec.Invalid(blocked);
        }
    }

    private boolean countAction() {
        if (blocked != null) {
            return false;
        }
        if (++actions > MAX_SAMPLE_ACTIONS) {
            block("sampleBudget", "single sample exceeded the operation safety ceiling");
        } else if (actions % 32 == 0 && budget.sampleSpike(budget.sampleNanos())) {
            block("sampleBudget", "single sample exceeded the CPU allowance");
        }
        return blocked == null;
    }

    // A trial owns all scheduling on its call stack, including attempts through a foreign level's scheduler.
    static boolean schedule(Object scheduler, ScheduledTick<?> tick) {
        var job = CURRENT.get();
        if (job == null) {
            return false;
        }
        if (job.cleaning || job.blocked != null) {
            return true;
        }
        var run = job.active;
        if (scheduler == job.level.getFluidTicks()) {
            job.block("environment", "fluid tick at " + tick.pos().toShortString());
        } else if (scheduler != job.level.getBlockTicks()) {
            job.block("environment", "scheduled tick through another level's scheduler");
        } else if (!(tick.type() instanceof Block block) || !run.matches(tick.pos(), block)) {
            job.block("environment", "scheduled tick outside the fixture at " + tick.pos().toShortString());
        } else if (!run.scheduled.hasScheduledTick(tick.pos(), block) && job.countAction()) {
            long now = job.level.getGameTime();
            long delay = tick.triggerTick() <= now ? 1 : tick.triggerTick() - now;
            // Retain far-future ticks as pending, without overflow or running them early.
            long due = delay < 0 || delay > Long.MAX_VALUE - run.clockTick ? Long.MAX_VALUE : run.clockTick + delay;
            run.scheduled.schedule(new ScheduledTick<>(block, tick.pos().immutable(), due,
                    tick.priority(), tick.subTickOrder()));
        }
        return true;
    }

    public static Boolean scheduled(Object scheduler, BlockPos pos, Object type, boolean thisTick) {
        var job = CURRENT.get();
        if (job == null) {
            return null;
        }
        var run = job.active;
        if (job.cleaning || scheduler != job.level.getBlockTicks() || !(type instanceof Block block)
                || !run.matches(pos, block)) {
            return false;
        }
        if (!thisTick) {
            return run.scheduled.hasScheduledTick(pos, block);
        }
        for (var tick : run.due) {
            if (tick.type() == block && tick.pos().equals(pos)) {
                return true;
            }
        }
        return false;
    }

    public static Integer scheduledCount(Object scheduler) {
        var job = CURRENT.get();
        if (job == null) {
            return null;
        }
        return !job.cleaning && scheduler == job.level.getBlockTicks() ? job.active.scheduled.count() : 0;
    }

    public static boolean rejectSchedulerEdit() {
        var job = CURRENT.get();
        if (job == null) {
            return false;
        }
        job.block("environment", "bulk scheduler modification");
        return true;
    }

    public static boolean event(Level level, BlockPos pos, Block block, int kind, int data) {
        var job = CURRENT.get();
        if (job == null) {
            return false;
        }
        if (!job.cleaning && job.blocked == null) {
            if (level != job.level || !job.active.matches(pos, block)) {
                job.block("environment", "block event outside the fixture at " + pos.toShortString());
            } else {
                var event = new Event(pos.immutable(), kind, data);
                if (!job.active.events.contains(event) && job.countAction()) {
                    job.active.events.add(event);
                }
            }
        }
        return true;
    }

    public static boolean suppressSpawn(Entity entity) {
        var job = CURRENT.get();
        if (job == null) {
            return false;
        }
        job.block("environment", "entity spawn at " + entity.blockPosition().toShortString());
        return true;
    }

    public static Boolean neighbor(Level level, BlockPos pos, BlockState state) {
        var job = CURRENT.get();
        if (job == null) {
            return null;
        }
        if (job.cleaning || job.blocked != null) {
            return false;
        }
        var run = job.active;
        if (level == job.level && !level.isOutsideBuildHeight(pos)
                && run.containsChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
            if (state == null) {
                state = level.getBlockState(pos);
            }
            if (state.isAir() || run.matches(pos, state.getBlock())) {
                return job.countAction();
            }
        }
        job.block("environment", "neighbor update outside the fixture at " + pos.toShortString());
        return false;
    }

    private boolean ready(Run run) {
        var chunks = level.getChunkSource();
        if (!run.held) {
            run.held = true;
            run.requestedAt = frame;
            chunks.addRegionTicket(ticket, run.chunk, CHUNK_RADIUS, run.chunk.toLong());
        }
        for (int x = run.chunk.x - CHUNK_RADIUS; x <= run.chunk.x + CHUNK_RADIUS; x++) {
            for (int z = run.chunk.z - CHUNK_RADIUS; z <= run.chunk.z + CHUNK_RADIUS; z++) {
                if (chunks.getChunkNow(x, z) == null) {
                    int waiting = frame - run.requestedAt + 1;
                    chunkWaitTicks = Math.max(chunkWaitTicks, waiting);
                    if (waiting >= CHUNK_WAIT_TICKS) {
                        block("environment", "timed out loading fixture chunk " + x + ", " + z);
                        checkBlocked();
                    }
                    return false;
                }
            }
        }
        return true;
    }

    private void put(BlockPos pos, BlockState state) {
        writing = pos;
        placing = state;
        try {
            // 1.21.1 still runs container removal callbacks with UPDATE_SUPPRESS_DROPS.
            if (state.isAir()) {
                level.removeBlockEntity(pos);
            }
            level.setBlock(pos, state, SILENT, 0);
            if (level.getBlockState(pos) != state) {
                throw new NbtCodec.Invalid("Scratch placement failed");
            }
        } finally {
            writing = null;
            placing = null;
        }
    }

    private BlockEntity entity(BlockPos pos, BlockState state) {
        if (level.getBlockState(pos) != state) {
            throw new NbtCodec.Invalid("Scratch state changed");
        }
        var entity = level.getBlockEntity(pos);
        NbtCodec.verify(entity, pos, state);
        return entity;
    }

    private CompoundTag save(BlockPos pos, BlockState state) {
        return NbtCodec.save(entity(pos, state), level.registryAccess());
    }

    private CompoundTag reload(Run run, BlockState state, CompoundTag data) {
        var previous = entity(run.pos, state);
        put(run.pos, Blocks.AIR.defaultBlockState());
        put(run.pos, state);
        var fresh = entity(run.pos, state);
        if (fresh == previous || fresh.getType() != previous.getType()) {
            throw new NbtCodec.Invalid("Block entity was not recreated");
        }
        NbtCodec.load(fresh, data, level.registryAccess());
        var saved = NbtCodec.save(fresh, level.registryAccess());
        checkBlocked();
        return saved;
    }

    private void install(Run run) {
        phase = "decode";
        var state = run.sample.image().state();
        NbtCodec.check(player, state);
        supports(run.pos, state);
        checkBlocked();
        if (!level.getBlockState(run.pos).isAir()
                || run.companion != null && !level.getBlockState(run.companion).isAir()) {
            throw new IllegalStateException("Dirty trial fixture");
        }
        if (run.companion != null) {
            // Connect the shape without borrowing real contents from an unvalidated neighboring block.
            run.companionMounted = true;
            put(run.companion, run.companionState);
            run.companionData = save(run.companion, run.companionState);
        }
        run.mounted = true;
        put(run.pos, state);
        var data = run.sample.image().data();
        NbtCodec.load(entity(run.pos, state), data, level.registryAccess());
        var first = save(run.pos, state);
        var second = reload(run, state, first);
        boolean stable = first.equals(second);
        boolean retained = NbtPatch.retained(data, first);
        if (diagnostic) {
            snapshot(report, "input", data);
            snapshot(report, "decoded", first);
            snapshot(report, "reloaded", second);
            report.addProperty("stable", stable);
            report.addProperty("retained", retained);
            if (!retained) {
                report.addProperty("decodedIsCandidate", stable && preservesFields(data, first));
                if (!stable) {
                    describe("decodeChanges", data, first);
                }
            }
        }
        if (!stable) {
            difference("unstableFields", "Decoded block entity did not round-trip", first, second);
        }
        if (!retained) {
            difference("decodeChanges", "Input fields were lost, normalized or defaulted on decode", data, first);
        }
        phase = "activate fixture";
        ticking = true;
        level.updateNeighborsAt(run.pos, state.getBlock());
        level.neighborChanged(run.pos, state.getBlock(), run.pos);
        supports(run.pos, currentState(run, run.pos));
        ticking = false;
        checkBlocked();
    }

    static void snapshot(JsonObject report, String name, CompoundTag tag) {
        // Keep five snapshots plus six 16 KiB path summaries below 200,000 JSON characters.
        int limit = 12 * 1024;
        String snbt = tag.toString();
        if (snbt.length() <= limit) {
            var value = new JsonPrimitive(snbt);
            if (value.toString().length() <= limit) {
                report.add(name, value);
                return;
            }
        }

        int end = Math.min(snbt.length(), 2000);
        if (Character.isHighSurrogate(snbt.charAt(end - 1))) {
            end--;
        }
        report.addProperty(name + "Preview", snbt.substring(0, end));
        report.addProperty(name + "Characters", snbt.length());
    }

    private static boolean preservesFields(Tag expected, Tag actual) {
        if (expected.equals(actual)) {
            return true;
        }
        if (expected instanceof CompoundTag a && actual instanceof CompoundTag b) {
            for (var key : a.getAllKeys()) {
                if (!preservesFields(a.get(key), b.get(key))) {
                    return false;
                }
            }
            return true;
        }
        if (expected instanceof ListTag a && actual instanceof ListTag b && a.size() == b.size()) {
            for (int i = 0; i < a.size(); i++) {
                if (!preservesFields(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private JsonArray describe(String name, CompoundTag expected, CompoundTag actual) {
        var page = NbtDifferences.paths(expected, actual, List.of(), NbtDifferences.Cursor.START, 32);
        if (diagnostic) {
            var fields = new JsonObject();
            var lost = new JsonArray();
            var added = new JsonArray();
            var changed = new JsonArray();
            for (var path : page.fields()) {
                var keys = new ArrayList<String>(path.getAsJsonArray().size());
                for (var key : path.getAsJsonArray()) {
                    keys.add(key.getAsString());
                }
                if (NbtDifferences.select(actual, keys) == null) {
                    lost.add(path);
                } else if (NbtDifferences.select(expected, keys) == null) {
                    added.add(path);
                } else {
                    changed.add(path);
                }
            }
            fields.add("lost", lost);
            fields.add("added", added);
            fields.add("changed", changed);
            fields.addProperty("pathLimitReached", page.next() != null || page.omitted() > 0);
            report.add(name, fields);
        }
        return page.fields();
    }

    private void difference(String name, String message, CompoundTag expected, CompoundTag actual) {
        category = "integrity";
        var paths = describe(name, expected, actual);
        var text = new StringBuilder(message);
        if (!paths.isEmpty()) {
            text.append(": ");
            for (int i = 0; i < paths.size() && i < 6; i++) {
                if (i > 0) {
                    text.append(", ");
                }
                var path = paths.get(i).toString();
                text.append(path, 0, Math.min(path.length(), 120));
            }
        }
        throw new NbtCodec.Invalid(text.toString());
    }

    private BlockState currentState(Run run, BlockPos pos) {
        var state = level.getBlockState(pos);
        if (!run.matches(pos, state.getBlock())) {
            throw new NbtCodec.Invalid("Fixture block type changed at " + pos.toShortString());
        }
        return state;
    }

    private <T extends BlockEntity> void tickEntity(BlockEntityType<T> type, BlockEntity entity, BlockPos pos,
            BlockState state) {
        var ticker = state.getTicker(level, type);
        if (ticker != null) {
            // The type comes from the verified entity at this position.
            @SuppressWarnings("unchecked")
            T target = (T) entity;
            ticker.tick(level, pos, state, target);
            tickerCalls++;
        }
    }

    private void step(Run run) {
        phase = "tick";
        run.clockTick = run.ticks + 1;
        ticking = true;
        for (var tick = run.scheduled.peek(); tick != null
                && tick.triggerTick() <= run.clockTick; tick = run.scheduled.peek()) {
            run.due.addLast(run.scheduled.poll());
        }
        while (!run.due.isEmpty() && countAction()) {
            var tick = run.due.removeFirst();
            currentState(run, tick.pos()).tick(level, tick.pos(), level.random);
            if (tick.pos().equals(run.pos)) {
                run.primaryTicked = true;
            } else {
                run.companionTicked = true;
            }
            executed++;
        }
        while (!run.events.isEmpty() && countAction()) {
            var event = run.events.removeFirst();
            currentState(run, event.pos()).triggerEvent(level, event.pos(), event.kind(), event.data());
            if (event.pos().equals(run.pos)) {
                run.primaryEvent = true;
            } else {
                run.companionEvent = true;
            }
            executed++;
        }
        checkBlocked();
        var state = currentState(run, run.pos);
        var entity = entity(run.pos, state);
        tickEntity(entity.getType(), entity, run.pos, state);
        ticking = false;
        checkBlocked();
        entity(run.pos, currentState(run, run.pos));
        run.ticks++;
    }

    private void verifyReload(Run run) {
        phase = "reload after running";
        var state = currentState(run, run.pos);
        var initial = run.sample.image().data();
        var running = save(run.pos, state);
        var restored = reload(run, state, running);
        if (diagnostic) {
            describe("runtimeChanges", initial, running);
        }
        if (!running.equals(restored)) {
            if (diagnostic) {
                snapshot(report, "beforeReload", running);
                snapshot(report, "afterReload", restored);
            }
            if (!NbtPatch.preservesRunningData(initial, running, restored)) {
                difference("reloadChanges", "Running data was lost or altered on reload", running, restored);
            }
            var again = reload(run, state, restored);
            if (!restored.equals(again)) {
                difference("unstableFields", "Running block entity did not stabilize on reload", restored, again);
            }
            if (diagnostic) {
                describe("startupFields", running, restored);
            }
        }
        if (run.companion != null) {
            var companion = save(run.companion, run.companionState);
            if (!run.companionData.equals(companion)) {
                difference("companionChanges", "Linked sample changed the synthetic companion contents",
                        run.companionData, companion);
            }
        }
        checkBlocked();
    }

    private void advance(Run run) {
        if (!run.started) {
            phase = "load chunks";
            if (ready(run)) {
                run.gameTime = level.getGameTime();
                run.started = true;
                install(run);
            }
            return;
        }
        if (run.ticks < requested) {
            step(run);
            long cpu = budget.sampleNanos();
            run.slowTicks = budget.sampleOverTime(cpu) ? run.slowTicks + 1 : 0;
            if (budget.sampleSpike(cpu) || run.slowTicks >= 3) {
                block("sampleBudget", "single sample exceeded the CPU allowance");
                checkBlocked();
            }
            if (run.ticks == requested - 20 && run.ticks >= MIN_TICKS) {
                verifyReload(run);
            }
        } else {
            verifyReload(run);
            checkCoverage(run);
            phase = "cleanup";
            release(run);
            run.done = true;
            completed++;
        }
    }

    private void checkCoverage(Run run) {
        var block = run.sample.image().state().getBlock();
        if (!run.primaryTicked && run.scheduled.hasScheduledTick(run.pos, block)) {
            block("environment", "scheduled block update at " + run.pos.toShortString()
                    + " was not reached in the requested trial ticks");
        } else if (run.companion != null && !run.companionTicked
                && run.scheduled.hasScheduledTick(run.companion, block)) {
            block("environment", "scheduled companion update at " + run.companion.toShortString()
                    + " was not reached in the requested trial ticks");
        }
        for (var event : run.events) {
            if (event.pos().equals(run.pos) ? !run.primaryEvent : !run.companionEvent) {
                block("environment", "block event was not reached in the requested trial ticks");
                break;
            }
        }
        checkBlocked();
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

        frame++;
        budget.beginFrame();
        String error = null;
        var previous = CURRENT.get();
        CURRENT.set(this);
        try {
            boolean worked = false;
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(next);
                if (!run.done && worked && budget.frameSpent()) {
                    budgetYields++;
                    break;
                }
                next = (next + 1) % runs.size();
                if (run.done) {
                    continue;
                }
                worked = true;
                active = run;
                actions = 0;
                budget.beginSample();
                advance(run);
                checkBlocked();
                if (budget.sampleSpike(budget.sampleNanos())) {
                    block("sampleBudget", "single sample exceeded the CPU allowance");
                    checkBlocked();
                }
                if (cancellation != null || level.failed()) {
                    break;
                }
            }
        } catch (NbtCodec.Invalid rejected) {
            error = where() + (blocked == null ? rejected.getMessage() : blocked);
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            if (ex instanceof RuntimeException && blocked != null) {
                error = where() + blocked;
            } else {
                level.fault(where(), ex);
                error = "Scratch level reset after " + level.failure();
            }
        } finally {
            ticking = false;
            restoreScope(previous);
        }
        if (cancellation != null) {
            finish(cancellation, true);
        } else if (level.failed()) {
            finish("Scratch level reset after " + level.failure(), true);
        } else if (error != null || completed == runs.size()) {
            finish(error, false);
        }
    }

    private static void restoreScope(NbtTrial previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    private String where() {
        return "NBT sample " + (runs.indexOf(active) + 1) + " at " + active.sample.reference().toShortString()
                + " during " + phase + " after " + active.ticks + " ticks: ";
    }

    private void release(Run run) {
        cleaning = true;
        try {
            if (!level.failed()) {
                if (run.mounted) {
                    put(run.pos, Blocks.AIR.defaultBlockState());
                    run.mounted = false;
                }
                if (run.companionMounted) {
                    put(run.companion, Blocks.AIR.defaultBlockState());
                    run.companionMounted = false;
                }
            }
        } finally {
            if (run.held) {
                level.getChunkSource().removeRegionTicket(ticket, run.chunk, CHUNK_RADIUS, run.chunk.toLong());
                run.held = false;
            }
            cleaning = false;
        }
    }

    void cancel(String reason) {
        if (CURRENT.get() == this) {
            cancellation = reason;
        } else if (!receipt.isDone()) {
            finish(reason, true);
        }
    }

    private void finish(String error, boolean cancelled) {
        var last = active;
        var previous = CURRENT.get();
        CURRENT.set(this);
        try {
            for (var run : runs) {
                active = run;
                release(run);
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            level.fault("trial cleanup", ex);
            error = "Scratch level reset after " + level.failure();
        } finally {
            active = last;
            restoreScope(previous);
        }
        if (cancellation != null) {
            error = cancellation;
            cancelled = true;
        } else if (!cancelled && !level.failed()) {
            try {
                guard.run();
            } catch (RuntimeException denied) {
                error = "NBT trial cancelled because the proposal or access changed";
                cancelled = true;
            }
        }
        if (level.failed() || error != null && (cancelled || !diagnostic)) {
            receipt.completeExceptionally(
                    level.failed() ? new ScratchLevel.Reset(level) : new IllegalStateException(error));
            return;
        }

        int ticks = requested;
        int pending = 0;
        for (var run : runs) {
            ticks = Math.min(ticks, run.ticks);
            pending += run.scheduled.count() + run.due.size() + run.events.size();
        }
        report.addProperty("updates", executed);
        report.addProperty("pendingUpdates", pending);
        report.addProperty("tickerCalls", tickerCalls);
        report.addProperty("samples", runs.size());
        report.addProperty("chunkWaitTicks", chunkWaitTicks);
        report.addProperty("budgetYields", budgetYields);
        report.addProperty("ticks", ticks);
        report.addProperty("accepted", error == null);
        if (diagnostic) {
            report.addProperty("fixture", runs.getFirst().companion == null
                    ? "isolated block in air"
                    : "isolated chest pair with an empty synthetic companion");
        }
        if (error == null) {
            report.addProperty("reloadedAfterTicks", ticks);
            if (diagnostic) {
                report.addProperty("phase", "complete");
            }
        } else {
            report.addProperty("reason", error);
            report.addProperty("phase", phase);
            report.addProperty("category", category == null ? "data" : category);
        }
        receipt.complete(report);
    }
}
