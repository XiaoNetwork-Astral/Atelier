package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.protocol.Values;

/** A single leased plot, with its own simulation clock and atomically staged edits. */
final class ScratchTrial {
    private static final ThreadLocal<ScratchTrial> ACTIVE = new ThreadLocal<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    record Owner(UUID player, String session) {
    }

    // One translation and palette entry can describe an entire solid section, including imported air.
    record Source(ResourceKey<Level> dimension, BlockPos delta, BlockImage original, BlockImage design) {
        boolean sameLocation(ResourceKey<Level> world, BlockPos translation) {
            return dimension == world && delta.equals(translation);
        }
    }

    // World callbacks need the trial only for the duration of a simulation or its final flush.
    static ScratchTrial active() {
        return ACTIVE.get();
    }

    final Owner owner;
    final MinecraftServer server;
    ScratchLevel world;
    private final Set<ChunkPos> tickets = new LinkedHashSet<>();
    final UUID id = UUID.randomUUID();
    final BlockBox box;
    BlockPos base;
    BlockPos offset;
    long expiresAt;
    int number;
    int group;
    int worker;
    String title;
    String agent = "";
    private boolean adminFrozen;
    private ScratchInput inputs;
    ScratchPlayers players;

    private boolean overBudget;
    private boolean correction;
    private boolean inspect;
    private final ScratchBudget budget = new ScratchBudget();
    private final TicketType<Long> ticket = TicketType
            .create("atelier_scratchspace", Long::compare, 0);

    private ScratchCells<BlockState> plan;
    ScratchCells<BlockState> edits;
    private ScratchCells<Source> sources;
    ScratchCells<CompoundTag> data;
    final ScratchUpdates queue = new ScratchUpdates();
    private final Set<BlockPos> machines = new LinkedHashSet<>();
    final Set<BlockPos> dirty = new LinkedHashSet<>();
    final List<Entity> entities = new ArrayList<>();
    private final ScratchReport report;
    private Iterator<BlockPos> mounting;
    private BlockPos pendingCell;
    private final Set<SectionPos> randomSections = new LinkedHashSet<>();
    private final Set<ChunkPos> arriving = new LinkedHashSet<>();
    private boolean activating;
    private boolean initialized;
    private int waiting;
    private boolean frozen;
    private long elapsed;
    private int updates;
    private int frames;
    private int remaining;
    private int overloads;
    private Object loading;

    private boolean quiet;
    private String issue = "";
    private CompletableFuture<JsonObject> run;
    private ScratchCells<BlockState> snapshot;

    ScratchTrial(Owner owner, MinecraftServer server, BlockPos size, long expiresAt) {
        this.expiresAt = expiresAt;
        this.owner = owner;
        this.server = server;
        box = BlockBox.of(BlockPos.ZERO, size.offset(-1, -1, -1));
        report = new ScratchReport(box);
        plan = new ScratchCells<>(box);
        edits = new ScratchCells<>(box);
        data = new ScratchCells<>(box);
        sources = new ScratchCells<>(box);
    }

    boolean unavailable(ScratchLevel.Unavailable failure) {
        boolean first = issue.isEmpty();
        issue = failure.getMessage();
        return first;
    }

    boolean allocate(ScratchLevel level) {
        try {
            base = level.allocate(box);
            world = level;
            offset = ScratchPlots.display(base, box);
            issue = "";
            return true;
        } catch (IllegalStateException failure) {
            issue = failure.getMessage();
            return false;
        }
    }

    boolean count(BlockPos p, String kind) {
        if (!issue.isEmpty()) {
            return false;
        }
        if (budget.exceeded(++updates, quiet)) {
            overBudget = true;
            issue = kind + " budget at " + p.subtract(base).toShortString() + " after " + updates + " updates";
            return false;
        }

        return true;
    }

    void check(BlockBox area) {
        if (!box.contains(area.min()) || !box.contains(area.max())) {
            throw new IllegalArgumentException("Outside scratch area");
        }
    }

    boolean initialized() {
        return initialized;
    }

    boolean running() {
        return run != null;
    }

    long elapsed() {
        return elapsed;
    }

    Source sourceAt(BlockPos pos) {
        return sources.get(pos);
    }

    ScratchCells<BlockState> blocks(boolean live) {
        return live ? snapshot : plan;
    }

    ScratchCells<BlockState> visible() {
        return snapshot == null || !initialized ? plan : snapshot;
    }

    boolean resultReady() {
        return initialized && mounting == null && run == null && issue.isEmpty() && edits.isEmpty();
    }

    JsonObject info() {
        return info(new JsonObject(), box);
    }

    JsonObject info(JsonObject args, BlockBox area) {
        var result = Values.box(box);
        result.addProperty("resultReady", resultReady());
        result.addProperty("lease", id.toString());
        result.addProperty("ticks", frames);
        if (run != null) {
            result.addProperty("remaining", remaining);
        }

        result.addProperty("elapsed", elapsed);
        result.addProperty("state", state());
        result.addProperty("queued", base == null);
        result.addProperty("leaseTicks", Math.max(0, expiresAt - server.overworld().getGameTime()));
        if (base == null) {
            result.addProperty("next", paused()
                    ? "Queue paused. Wait for the player to resume, or release this lease."
                    : "Queued. Use read to check for a plot, or release this lease.");
        }
        result.addProperty("overloads", overloads);
        if (inspect || correction) {
            result.addProperty("next", inspect
                    ? "Wait for the player to inspect and resume this trial."
                    : "Inspect the snapshot and revise the design before running again, or release.");
        }

        if (!issue.isEmpty()) {
            result.addProperty(base == null ? "queueReason" : "halted", issue);
        }
        if (edits.isEmpty()) {
            report.updates(result, area, ScratchReport.offset(args, "updateOffset"));
            long offset = ScratchReport.offset(args, "entityOffset");
            try {
                if (base != null) {
                    ScratchReport.actors(result, entities, base, area, offset);
                }

                if (players != null) {
                    result.add("players", players.results());
                }
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                world.fault("trial report", failure);
                throw new ScratchLevel.Reset(world);
            }
        } else {
            result.add("updates", new JsonArray());
        }

        return result;
    }

    void freeze(boolean byAdmin) {
        adminFrozen |= byAdmin;
        frozen = true;
        loading = null;
        // Release the pending response, but keep the simulation on its current frame until explicit resume.
        progress();
    }

    void checkResume(boolean admin) {
        if (adminFrozen && !admin) {
            throw new IllegalStateException("An administrator froze this trial");
        }
    }

    void resume() {
        if (correction) {
            reset();
        }

        inspect = false;
        adminFrozen = false;
        frozen = false;
    }

    boolean paused() {
        return frozen || inspect;
    }

    void describeState(JsonObject entry) {
        entry.addProperty("adminFrozen", adminFrozen);
        entry.addProperty("inspection", inspect);
        entry.addProperty("state", state());
    }

    private String state() {
        if (paused() || correction) {
            return "frozen";
        }
        if (base == null) {
            return "waiting_space";
        }

        if (run != null) {
            return "running";
        }
        return issue.isEmpty() ? "ready" : "halted";
    }

    void checkOperation(String op) {
        if (inspect && !op.equals("read") && !op.equals("release")) {
            throw new IllegalStateException("Repeated overload. Wait for the player to inspect this trial.");
        }
        if (correction && !Set.of("read", "write", "import", "release").contains(op)) {
            throw new IllegalStateException("Inspect and revise this overloaded trial before retrying, or release.");
        }
    }

    void requireIdle() {
        if (base == null || paused()) {
            throw new IllegalStateException("Lease " + state() + ". Check read later.");
        }
        if (run != null) {
            throw new IllegalStateException("Trial pending. Check read or release.");
        }
        if (loading != null) {
            throw new IllegalStateException("Scratch busy");
        }
    }

    boolean transferring() {
        return loading != null && run == null && !paused();
    }

    // A delayed completion after freeze or release must never unlock a subsequent transfer.
    CompletableFuture<JsonObject> transfer(Function<BooleanSupplier, CompletableFuture<JsonObject>> operation) {
        var token = new Object();
        loading = token;
        try {
            var pending = operation.apply(() -> loading != token);
            return pending.whenComplete((reply, failure) -> endTransfer(token));
        } catch (RuntimeException | Error failure) {
            endTransfer(token);
            throw failure;
        }
    }

    private void endTransfer(Object token) {
        if (loading == token) {
            loading = null;
        }
    }

    private static void store(ScratchCells<BlockState> states, BlockPos pos, BlockState state) {
        states.put(pos, state.isAir() ? null : state);
    }

    /** Stage on private pages, then publish the full edit together or leave the lease unchanged. */
    final class Edit {
        private ScratchCells<Source> nextSources;
        private long revisedCells;
        private final ScratchCells<BlockState> nextPlan = new ScratchCells<>(plan);
        private final ScratchCells<CompoundTag> nextData = new ScratchCells<>(data);
        private final ScratchCells<BlockState> nextSnapshot = snapshot == null || correction
                ? null
                : new ScratchCells<>(snapshot);
        private final ScratchCells<BlockState> nextEdits = nextSnapshot == null
                ? null
                : new ScratchCells<>(edits);

        BlockState stateAt(BlockPos pos) {
            return nextPlan.getOrDefault(pos, AIR);
        }

        CompoundTag dataAt(BlockPos pos) {
            return nextData.get(pos);
        }

        void importCell(BlockPos pos, Source source) {
            if (nextSources == null) {
                nextSources = new ScratchCells<>(sources);
            }

            nextSources.put(pos, source);
            put(pos, source.design().state(), source.design().data());
        }

        void put(BlockPos pos, BlockState state, CompoundTag tag) {
            if (correction) {
                // Count net changes while staging. A second stroke can revert the first in the same request.
                var original = plan.getOrDefault(pos, AIR);
                var originalTag = data.get(pos);
                boolean before = stateAt(pos) != original || !Objects.equals(dataAt(pos), originalTag);
                boolean after = (state.isAir() ? AIR : state) != original || !Objects.equals(tag, originalTag);
                if (before != after) {
                    revisedCells += after ? 1 : -1;
                }
            }
            store(nextPlan, pos, state);
            nextData.put(pos, tag);
            if (nextSnapshot != null) {
                if (nextEdits.get(pos) == null) {
                    nextEdits.put(pos, snapshot.getOrDefault(pos, AIR));
                }

                store(nextSnapshot, pos, state);
            }
        }

        JsonObject commit() {
            if (correction && revisedCells > 0) {
                reset();
            }
            if (nextSnapshot != null) {
                queue.removeEdited(base, nextEdits);
                snapshot = nextSnapshot;
                edits = nextEdits;
            }

            // Publish the source snapshot with the edit so a later export can detect external changes.
            if (nextSources != null) {
                sources = nextSources;
            }
            plan = nextPlan;
            data = nextData;
            return info();
        }
    }

    void reset() {
        var fresh = world.allocate(box);
        try {
            detach();
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            world.fault("trial reset", failure);
            throw new ScratchLevel.Reset(world);
        }

        base = fresh;
        correction = false;
        snapshot = null;
        players = null;
        elapsed = frames = 0;
        edits.clear();
        issue = "";
        report.clear();
    }

    private void detach() {
        world.plots.free(base);
        queue.clear();
        machines.clear();
        dirty.clear();
        for (var entity : entities) {
            entity.discard();
        }

        entities.clear();
        for (var chunk : tickets) {
            world.getChunkSource().removeRegionTicket(ticket, chunk, 0, chunk.toLong());
        }
        tickets.clear();
        arriving.clear();
        randomSections.clear();
        mounting = null;
        pendingCell = null;
        activating = false;
        initialized = false;
    }

    private void finish(String problem) {
        if (run == null) {
            return;
        }
        var pending = run;
        try {
            stop(problem);
            run = null;
            inputs = null;
            if (!pending.isDone()) {
                pending.complete(info());
            }
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            run = null;
            world.fault("trial completion", failure);
            pending.completeExceptionally(new ScratchLevel.Reset(world));
        }
    }

    // A progress receipt can be requested from the tick loop, a control packet or the initial tool call.
    private void progress() {
        var pending = run;
        if (pending == null || pending.isDone()) {
            return;
        }

        try {
            if (world.failed()) {
                throw new ScratchLevel.Reset(world);
            }
            pending.complete(info());
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            world.fault("trial progress", failure);
            pending.completeExceptionally(new ScratchLevel.Reset(world));
        }
    }

    private void stop(String problem) {
        if (!problem.isEmpty()) {
            issue = problem;
        }
        if (players != null) {
            players.detach(frames);
        }

        if (overBudget) {
            overBudget = false;
            correction = true;
            if (++overloads >= 2) {
                inspect = true;
                var player = world.getServer().getPlayerList().getPlayer(owner.player);
                if (player != null) {
                    player.sendSystemMessage(Component.translatable(
                            "atelier.scratch.inspect", number).withStyle(ChatFormatting.GOLD));
                }
            }
        }
    }

    private void refresh() {
        for (var p : dirty) {
            var state = world.getBlockState(p);
            var local = p.subtract(base);
            if (!quiet && state != snapshot.getOrDefault(local, AIR)) {
                report.changed(local, frames, state);
            }

            store(snapshot, local, state);
            if (state.isRandomlyTicking() || state.getFluidState().isRandomlyTicking()) {
                randomSections.add(SectionPos.of(p));
            }
            if (state.hasBlockEntity()) {
                machines.add(p);
            } else {
                machines.remove(p);
            }
        }

        dirty.clear();
    }

    private void tickMachines() {
        for (var pos : machines) {
            var be = world.getBlockEntity(pos);
            if (be == null || be.isRemoved()) {
                continue;
            }

            var state = world.getBlockState(pos);
            if (!state.hasBlockEntity() || !be.getType().isValid(state)) {
                continue;
            }
            tickMachine(be.getType(), be, pos, state);
            if (!issue.isEmpty()) {
                return;
            }
        }
    }

    private <T extends BlockEntity> void tickMachine(BlockEntityType<T> type,
            BlockEntity be, BlockPos pos, BlockState state) {
        var ticker = state.getTicker(world, type);
        if (ticker != null && count(pos, "block entity")) {
            // The ticker type is obtained from the entity at this exact position.
            @SuppressWarnings("unchecked")
            T target = (T) be;
            ticker.tick(world, pos, state, target);
        }
    }

    private void tickEntities() {
        int size = entities.size();
        for (int i = 0; i < size; i++) {
            var entity = entities.get(i);
            if (entity.isRemoved() || entity.isPassenger()) {
                continue;
            }
            if (!count(entity.blockPosition(), "entity")) {
                break;
            }

            world.tickNonPassenger(entity);
            if (!box.contains(entity.blockPosition().subtract(base))) {
                entity.discard();
            } else {
                hold(entity.blockPosition());
            }
        }

        entities.removeIf(Entity::isRemoved);
    }

    private void randomTicks() {
        int speed = world.getGameRules().getInt(GameRules.RULE_RANDOMTICKING);
        if (speed <= 0) {
            return;
        }

        for (var it = randomSections.iterator(); it.hasNext();) {
            var section = it.next();
            var origin = section.origin();
            var column = world.getChunkAt(origin);
            if (!column.getSection(world.getSectionIndex(origin.getY())).isRandomlyTicking()) {
                it.remove();
                continue;
            }

            for (int i = 0; i < speed; ++i) {
                var p = world.getBlockRandomPos(origin.getX(), origin.getY(), origin.getZ(), 15);
                if (!count(p, "random tick")) {
                    return;
                }
                if (!box.contains(p.subtract(base))) {
                    continue;
                }

                var state = world.getBlockState(p);
                if (state.isRandomlyTicking()) {
                    state.randomTick(world, p, world.random);
                }
                var fluid = state.getFluidState();
                if (fluid.isRandomlyTicking()) {
                    fluid.randomTick(world, p, world.random);
                }
            }
        }
    }

    void tick(ScratchLimits limits) {
        if (run == null || paused()) {
            return;
        }

        budget.configure(limits);
        step();

        // Unblock a synchronous tool request even if a large draft is still loading.
        if (run != null && !run.isDone() && ++waiting >= 200) {
            progress();
        }
    }

    private void step() {
        ACTIVE.set(this);
        try {
            updates = 0;
            arriving.removeIf(chunk -> world.getChunkSource().getChunkNow(chunk.x, chunk.z) != null);
            if (!arriving.isEmpty()) {
                return;
            }
            if (mounting != null) {
                mount();
                if (!issue.isEmpty()) {
                    finish("");
                }

                return;
            }
            budget.begin(false);
            elapsed++;
            if (players != null) {
                players.step(world, base, frames);
            }

            inputs.apply(world, base, frames);
            queue.tick(world, elapsed);
            randomTicks();
            queue.events(world);
            tickEntities();
            refresh();
            tickMachines();
            refresh();
            if (players != null) {
                players.afterPistons(base, frames);
            }
            // A single modded ticker can dominate a frame without generating many neighbor updates.
            if (issue.isEmpty() && budget.overTime()) {
                overBudget = true;
                issue = "CPU budget after " + updates + " updates";
            }
            frames++;
            if (--remaining <= 0 || !issue.isEmpty()) {
                finish("");
            }
        } catch (ScratchInput.Invalid badInput) {
            finish(badInput.getMessage());
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
            world.fault("simulation", ex);
        } finally {
            ACTIVE.remove();
        }
    }

    CompletableFuture<JsonObject> start(JsonObject args) {
        int ticks = Values.integer(args, "ticks", 20, 1, Integer.MAX_VALUE);
        boolean async = Values.flag(args, "async", false);
        var scheduled = new ScratchInput(args, box, ticks);
        var probes = args.has("players") ? new ScratchPlayers(args, box, ticks) : null;
        inputs = scheduled;
        players = probes;
        issue = "";
        frames = 0;
        remaining = ticks;
        updates = 0;
        waiting = 0;
        report.clear();
        var f = new CompletableFuture<JsonObject>();
        run = f;
        if (snapshot == null) {
            snapshot = new ScratchCells<>(box);
        }

        if (mounting == null && (!initialized || !edits.isEmpty())) {
            mounting = (initialized ? edits : plan).iterator();
        }
        try {
            scheduled.prepare(pos -> hold(base.offset(pos)));
            if (probes != null) {
                probes.prepare(pos -> hold(base.offset(pos)));
            }
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
            world.fault("initialization", ex);
        }
        // The transport need not stay open for the whole simulation. Read reports the live clock.
        if (ticks > 200 || async) {
            progress();
        }
        return f;
    }

    void hold(BlockPos pos) {
        var chunk = new ChunkPos(pos);
        if (tickets.add(chunk)) {
            world.getChunkSource().addRegionTicket(ticket, chunk, 0, chunk.toLong());
            if (world.getChunkSource().getChunkNow(chunk.x, chunk.z) == null) {
                arriving.add(chunk);
            }
        }
    }

    // Keep chunks loaded but not ticking between runs. A paused machine keeps its live state.
    private void mount() {
        quiet = true;
        budget.begin(true);
        try {
            var changed = initialized ? edits : plan;
            while ((pendingCell != null || mounting.hasNext()) && budget.canLoad(updates) && issue.isEmpty()) {
                var pos = pendingCell == null ? mounting.next() : pendingCell;
                var p = base.offset(pos);
                // Acquire only columns containing work. Yield instead of synchronously loading a distant chunk.
                hold(p);
                if (!arriving.isEmpty()) {
                    pendingCell = pos;
                    break;
                }

                pendingCell = null;
                var state = plan.getOrDefault(pos, AIR);
                if (!activating) {
                    mountBlock(pos, p, state);
                } else {
                    world.updateNeighborsAt(p, state.getBlock());
                    world.neighborChanged(p, state.getBlock(), p);
                    var fluid = world.getFluidState(p);
                    if (!fluid.isEmpty()) {
                        world.scheduleTick(p, fluid.getType(), fluid.getType().getTickDelay(world));
                    }
                }
            }

            refresh();
            if (pendingCell != null || mounting.hasNext() || !issue.isEmpty()) {
                return;
            }
            if (!activating) {
                activating = true;
                mounting = changed.iterator();
                return;
            }

            activating = false;
            mounting = null;
            initialized = true;
            edits.clear();
        } finally {
            quiet = false;
        }
    }

    private void mountBlock(BlockPos local, BlockPos pos, BlockState state) {
        // A same-block write can retain the previous entity even when the new design has no data.
        // Only edited positions are remounted, so neighboring machines keep their live inventories.
        if (initialized && state.hasBlockEntity() && world.getBlockState(pos).is(state.getBlock())) {
            world.removeBlockEntity(pos);
        }

        world.setBlock(pos, state, Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS, 0);
        dirty.add(pos);
        if (!state.hasBlockEntity()) {
            return;
        }

        // Materialize the default entity before neighbors run, even if setBlock was a no-op.
        var entity = world.getBlockEntity(pos);
        var tag = data.get(local);
        if (tag != null) {
            NbtCodec.verify(entity, pos, state);
            NbtCodec.load(entity, tag, world.registryAccess());
            entity.setChanged();
        }
    }

    void abort() {
        loading = null;
        var reset = new ScratchLevel.Reset(world);
        if (run != null) {
            var job = run;
            run = null;
            job.completeExceptionally(reset);
        }
        // An asynchronous failure may arrive long after its tool request returned.
        reset.notifyLead(server.getPlayerList().getPlayer(owner.player), owner.session);
        try {
            if (players != null) {
                players.detach(frames);
            }

            detach();
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ignored) {
            // Disposal of the failed level will release any remaining chunks.
        }
    }

    void close() {
        loading = null;
        if (run != null) {
            ACTIVE.set(this);
            try {
                finish("Lease closed");
            } finally {
                ACTIVE.remove();
            }
        }

        if (world != null && !world.failed()) {
            try {
                detach();
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                world.fault("lease release", failure);
            }
        }
    }
}
