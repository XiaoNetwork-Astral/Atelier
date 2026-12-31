package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** A single leased plot, with its own simulation clock and atomically staged edits. */
final class ScratchTrial {
    private static final ThreadLocal<ScratchTrial> ACTIVE = new ThreadLocal<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    record Owner(UUID player, String session) {
    }

    record Source(ResourceKey<Level> dimension, BlockPos delta, BlockImage original, BlockImage design,
            BlockImage imported) {
        Source(ResourceKey<Level> dimension, BlockPos delta, BlockImage original, BlockImage design) {
            this(dimension, delta, original, design, original);
        }

        boolean sameLocation(ResourceKey<Level> world, BlockPos translation) {
            return dimension == world && delta.equals(translation);
        }

        Source refresh(BlockImage current) {
            // The new observation is not the inventory the draft was edited against.
            return new Source(dimension, delta, current, design, imported);
        }

        boolean canReplaceContents(BlockImage current) {
            return current.entityIssue() == null && (current.data() == null
                    || imported.state().is(current.state().getBlock()) && current.data().equals(imported.data()));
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
    private final int sourceMinY;
    BlockPos base;
    BlockPos offset;
    long expiresAt;
    int number;
    int group;
    int worker;
    String title;
    String agent = "";
    private boolean adminFrozen;
    private boolean accessRevoked;
    private ScratchInput inputs;
    ScratchPlayers players;

    private boolean overBudget;
    private boolean correction;
    private boolean designRequired;
    private boolean resetUsed;
    private boolean expired;
    private boolean modelFrozen;
    private final ScratchBudget budget;
    private final TicketType ticket = new TicketType(0, TicketType.FLAG_LOADING);

    private ScratchCells<BlockState> plan;
    private PonderLesson ponder;
    private int ponderStep;
    ScratchCells.Positions edits;
    ScratchCells<Source> sources;
    ScratchCells<CompoundTag> data;
    private ScratchCells<ResourceKey<Level>> protectedData;
    private Map<ResourceKey<Level>, Long> protectedDimensions = new HashMap<>();
    private final Set<ResourceKey<Level>> liveProtectedDimensions = new HashSet<>();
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
    private long destroyVersion;
    private long elapsed;
    private long updates;
    private int frames;
    private int remaining;
    private int overloads;
    private Object loading;

    private boolean quiet;
    private String issue = "";
    private String phase = "idle";
    private String timedPhase;
    private String reason = "";
    private String operation = "";
    private BlockPos operationAt;
    private String observation = "not_run";
    private boolean frameAttempted;
    private boolean remounted;
    private CompletableFuture<JsonObject> run;
    private Runnable runAccess;
    private ScratchCells<BlockState> snapshot;

    ScratchTrial(Owner owner, MinecraftServer server, BlockPos size, int sourceMinY, long expiresAt) {
        this(owner, server, size, sourceMinY, expiresAt, new ScratchBudget());
    }

    ScratchTrial(Owner owner, MinecraftServer server, BlockPos size, int sourceMinY, long expiresAt,
            ScratchBudget budget) {
        this.expiresAt = expiresAt;
        this.owner = owner;
        this.server = server;
        this.sourceMinY = sourceMinY;
        this.budget = budget;
        box = BlockBox.of(BlockPos.ZERO, size.offset(-1, -1, -1));
        report = new ScratchReport(box);
        plan = new ScratchCells<>(box);
        edits = new ScratchCells.Positions(box);
        data = new ScratchCells<>(box);
        sources = new ScratchCells<>(box);
        protectedData = new ScratchCells<>(box);
    }

    boolean unavailable(ScratchLevel.Unavailable failure) {
        boolean first = issue.isEmpty();
        issue = failure.getMessage();
        return first;
    }

    void allocate(ScratchLevel level) {
        base = level.allocate(box, sourceMinY);
        destroyVersion++;
        world = level;
        offset = ScratchPlots.display(base, box);
        issue = "";
        if (reason.equals("world_reset")) {
            phase = "recovered";
        } else {
            reason = "";
        }
    }

    // Nested writes and neighbor callbacks count work without cutting a callback's cascade in half.
    boolean count() {
        if (!issue.isEmpty()) {
            return false;
        }
        updates++;
        return true;
    }

    private void working(BlockPos pos, String kind) {
        operation = kind;
        operationAt = pos;
    }

    boolean beginCallback(BlockPos pos, String kind) {
        if (!count()) {
            return false;
        }

        working(pos, kind);
        return true;
    }

    boolean endCallback() {
        if (budget.overTime() && issue.isEmpty()) {
            overBudget = true;
            reason = "thread_cpu".equals(budget.timingSource()) ? "cpu_budget" : "elapsed_budget";
            issue = "Trial time budget exceeded during " + operation;
        }
        return issue.isEmpty();
    }

    void check(BlockBox area) {
        if (!box.contains(area.min()) || !box.contains(area.max())) {
            throw new IllegalArgumentException("Outside scratch area");
        }
    }

    boolean initialized() {
        return initialized && !observation.equals("not_run") && !(mounting != null && correction);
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

    boolean hasProtectedData() {
        return !liveProtectedDimensions.isEmpty() || !protectedDimensions.isEmpty();
    }

    boolean protectedDataIn(ResourceKey<Level> dimension) {
        return (protectedDimensions.isEmpty()
                || protectedDimensions.size() == 1 && protectedDimensions.containsKey(dimension))
                && (liveProtectedDimensions.isEmpty()
                        || liveProtectedDimensions.size() == 1 && liveProtectedDimensions.contains(dimension));
    }

    boolean hasProtectedData(BlockPos pos, boolean live) {
        return live && !liveProtectedDimensions.isEmpty() || protectedData.get(pos) != null;
    }

    ScratchCells<BlockState> blocks(boolean live) {
        return live ? snapshot : plan;
    }

    CompoundTag liveData(BlockPos pos, BlockState state) {
        var p = base.offset(pos);
        try {
            var chunk = world.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4);
            if (chunk == null) {
                throw new NbtCodec.Invalid("Scratch block data unavailable; run the draft again");
            }
            var entity = BlockImage.liveEntity(chunk, p, state);
            return entity == null ? null : NbtCodec.saveForRead(entity, world.registryAccess());
        } catch (NbtCodec.Invalid | BlockImage.EntityUnavailable invalid) {
            throw invalid;
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            world.fault("block entity read", failure);
            throw new ScratchLevel.Reset(world);
        }
    }

    ScratchCells<BlockState> visible() {
        return initialized() ? snapshot : plan;
    }

    boolean resultReady() {
        return initialized() && mounting == null && run == null && issue.isEmpty() && edits.isEmpty()
                && observation.equals("current");
    }

    String resultState() {
        if (initialized() && !edits.isEmpty()) {
            return "mixed";
        }
        if (mounting != null) {
            return run != null && issue.isEmpty() ? "initializing" : "partial";
        }
        if (run != null && observation.equals("not_run")) {
            return "initializing";
        }
        return remounted ? "partial" : observation;
    }

    JsonObject info() {
        return info(new JsonObject(), box, true);
    }

    JsonObject info(JsonObject args, BlockBox area, boolean includeDetails) {
        var result = includeDetails ? Values.box(box) : new JsonObject();
        result.addProperty("resultReady", resultReady());
        result.addProperty("resultState", resultState());
        result.addProperty("lease", id.toString());
        result.addProperty("ticks", frames);
        if (run != null) {
            result.addProperty("remaining", remaining);
        }

        result.addProperty("elapsed", elapsed);
        result.addProperty("state", state());
        result.addProperty("queued", base == null);
        describeHolds(result);
        if (expired) {
            result.addProperty("next", "Request renew for this lease. Each renewal needs player approval.");
        } else if (frozen) {
            result.addProperty("next", "Ask the player to restore access and resume the draft, or release it.");
        } else if (modelFrozen) {
            result.addProperty("next", "Use resume to lift the model freeze, or release the draft.");
        } else if (inspectionRequired()) {
            result.addProperty("next", "Wait for the player to inspect and resume this trial.");
        } else if (resetRequired()) {
            result.addProperty("next", "Use the one reset, then change the design before running again.");
        } else if (correction) {
            result.addProperty("next",
                    "Make a design change before retrying. Repeated overloads require a reset or player review.");
        } else if (base == null) {
            result.addProperty("next", "Use read to check for a plot, or release this lease.");
        } else if (reason.equals("invalid_input")) {
            result.addProperty("next", "Correct the scripted inputs before running again, or release.");
        }

        if (!issue.isEmpty()) {
            result.addProperty(base == null ? "queueReason" : "halted",
                    includeDetails ? issue : base == null ? "Plot unavailable" : "Trial halted");
        }
        String freeze = freezeReason();
        if (!freeze.isEmpty()) {
            result.addProperty("freezeReason", freeze);
        }
        var diagnostics = new JsonObject();
        diagnostics.addProperty("phase", phase);
        if (frames == 0) {
            diagnostics.add("lastValidFrame", JsonNull.INSTANCE);
        } else {
            diagnostics.addProperty("lastValidFrame", frames - 1);
        }
        diagnostics.addProperty("updates", updates);
        if (!reason.isEmpty()) {
            diagnostics.addProperty("reason", reason);
        }
        var timingSource = budget.timingSource();
        if (timingSource != null) {
            diagnostics.addProperty("timingSource", timingSource);
            diagnostics.addProperty("timedPhase", timedPhase);
            diagnostics.addProperty("workNanos", budget.elapsedNanos());
            diagnostics.addProperty("slowFrames", budget.slowFrames());
        }
        if (includeDetails && !operation.isEmpty()) {
            diagnostics.addProperty("operation", operation);
            if (operationAt != null && base != null) {
                diagnostics.add("at", Values.point(operationAt.subtract(base)));
            }
        }
        result.add("diagnostics", diagnostics);
        if (!includeDetails) {
            return result;
        }

        if (ponder != null) {
            result.add("ponder", ponder.info(ponderStep));
        }
        report.updates(result, area, ScratchReport.offset(args, "updateOffset"));
        if (!observation.equals("not_run")) {
            String history = edits.isEmpty() ? observation : "previous";
            result.addProperty("updatesSource", history);
            boolean live = initialized();
            long entityOffset = live ? ScratchReport.offset(args, "entityOffset") : 0;
            try {
                if (live) {
                    result.addProperty("entitiesSource", remounted ? "partial" : history);
                    ScratchReport.actors(result, entities, base, area, entityOffset);
                }
                if (players != null && frameAttempted && edits.isEmpty()) {
                    result.add("players", players.results());
                }
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                world.fault("trial report", failure);
                throw new ScratchLevel.Reset(world);
            }
        }

        return result;
    }

    void freeze(boolean byAdmin) {
        freezeLease(byAdmin, false);
        // Release the pending response, but keep the simulation on its current frame until explicit resume.
        progress();
    }

    void revokeAccess() {
        var pending = run;
        revokeRun();
        if (pending != null && !pending.isDone()) {
            pending.completeExceptionally(new IllegalStateException("Scratch permissions changed"));
        }
    }

    private void revokeRun() {
        freezeLease(false, true);
        if (run == null) {
            return;
        }

        runAccess = null;
        reason = "permissions_changed";
        // Only an interrupted mount needs rebuilding. A complete frame can resume with fresh permission.
        if (mounting == null) {
            return;
        }

        run = null;
        inputs = null;
        correction = true;
        if (players != null) {
            try {
                players.detach();
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                world.fault("trial revocation", failure);
            } finally {
                players = null;
            }
        }
    }

    private void freezeLease(boolean byAdmin, boolean revokeAccess) {
        if (!frozen || byAdmin && !adminFrozen || revokeAccess && !accessRevoked) {
            destroyVersion++;
        }
        accessRevoked |= revokeAccess;
        adminFrozen |= byAdmin;
        frozen = true;
        loading = null;
    }

    long destroyVersion() {
        return destroyVersion;
    }

    boolean requiresAdministrator() {
        return adminFrozen;
    }

    void checkResume(boolean admin) {
        if (requiresAdministrator() && !admin) {
            throw new IllegalStateException("An administrator froze this trial");
        }
    }

    private static final int OVERLOAD_LIMIT = 3;

    boolean expired() {
        return expired;
    }

    void expire(long now) {
        if (!expired && now >= expiresAt) {
            expired = true;
            destroyVersion++;
            loading = null;
            progress();
        }
    }

    void renew(long deadline) {
        if (!expired) {
            throw new IllegalStateException("Only an expired draft can be renewed");
        }
        expiresAt = deadline;
        expired = false;
        destroyVersion++;
    }

    void modelFreeze(boolean hold) {
        if (expired || frozen || correction || inspectionRequired()) {
            throw new IllegalStateException("Cannot change a protected freeze. Read the draft and follow next.");
        }
        if (modelFrozen != hold) {
            modelFrozen = hold;
            destroyVersion++;
            if (hold) {
                loading = null;
                progress();
            }
        }
    }

    private boolean inspectionRequired() {
        return resetUsed && overloads >= OVERLOAD_LIMIT;
    }

    boolean needsDesignChange() {
        return designRequired;
    }

    private boolean resetRequired() {
        return !resetUsed && overloads >= OVERLOAD_LIMIT;
    }

    boolean mayResumeManually() {
        return frozen || modelFrozen || inspectionRequired() || correction && !designRequired;
    }

    void resume() {
        boolean inspect = inspectionRequired();
        boolean restart = correction && (inspect || !designRequired);
        if (restart && snapshot != null) {
            reset();
        } else if (paused() || restart) {
            destroyVersion++;
        }
        if (inspect) {
            overloads = 0;
            designRequired = false;
        }
        if (restart) {
            correction = false;
        }
        adminFrozen = false;
        accessRevoked = false;
        frozen = false;
        modelFrozen = false;
    }

    boolean paused() {
        return frozen || modelFrozen || expired || inspectionRequired();
    }

    String freezeReason() {
        if (accessRevoked) {
            return "permissions_changed";
        }
        if (adminFrozen) {
            return "administrator";
        }
        if (frozen) {
            return "player";
        }
        return expired ? "expired" : trialHold();
    }

    String trialHold() {
        if (inspectionRequired()) {
            return "inspection";
        }
        if (resetRequired()) {
            return "reset_required";
        }
        if (modelFrozen) {
            return "model";
        }
        return correction ? "correction" : "";
    }

    private void describeHolds(JsonObject entry) {
        entry.addProperty("expired", expired);
        entry.addProperty("overloads", overloads);
        entry.addProperty("resetUsed", resetUsed);
    }

    void describeState(JsonObject entry) {
        describeHolds(entry);
        entry.addProperty("adminFrozen", adminFrozen);
        entry.addProperty("state", state());
        String freeze = freezeReason();
        if (!freeze.isEmpty()) {
            entry.addProperty("freezeReason", freeze);
        }
    }

    private String announcedState;

    void publishControl() {
        publishControl(state());
    }

    private void publishControl(String current) {
        if (current.equals(announcedState) || "released".equals(announcedState)) {
            return;
        }
        var player = server.getPlayerList().getPlayer(owner.player);
        if (player == null || !ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            return;
        }
        // Only the owning conversation gets the display state, never the lease or contents.
        var event = new JsonObject();
        event.addProperty("agent", "scratch@" + owner.session);
        event.addProperty("number", number);
        event.addProperty("scratchState", current);
        event.addProperty("created", announcedState == null);
        ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
        announcedState = current;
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
        if (expired) {
            throw new IllegalStateException("Draft expired. Ask the player to renew, or release it.");
        }
        if (frozen || modelFrozen && !op.equals("stop") && !op.equals("ponder")) {
            throw new IllegalStateException("Draft frozen: " + freezeReason() + ". Read its status before continuing.");
        }
        if (inspectionRequired()) {
            throw new IllegalStateException("Repeated overload. Wait for the player to inspect this trial.");
        }
        if (op.equals("stop") && (!correction || designRequired)) {
            return;
        }
        if (resetRequired() && !op.equals("reset")) {
            throw new IllegalStateException("Three overloads. Reset and redesign this draft before retrying.");
        }
        if (op.equals("reset")) {
            if (resetUsed) {
                throw new IllegalStateException("This draft has already used its one autonomous reset.");
            }
        } else if (correction && !op.equals("write") && !op.equals("import")) {
            throw new IllegalStateException("Inspect and revise this trial before retrying, or release.");
        }
    }

    void consumeReset() {
        resetUsed = true;
        overloads = 0;
        correction = designRequired;
    }

    void endTrial() {
        if (loading != null || base == null) {
            throw new IllegalStateException("Cannot stop a transfer or a queued draft");
        }
        if (run != null) {
            ACTIVE.set(this);
            try {
                finish("Trial ended by request");
            } finally {
                ACTIVE.remove();
            }
            if (world.failed()) {
                throw new ScratchLevel.Reset(world);
            }
        }
        if (snapshot != null || !issue.isEmpty()) {
            reset();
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
        private ScratchCells<BlockState> nextPlan;
        private ScratchCells<CompoundTag> nextData;
        private ScratchCells<ResourceKey<Level>> nextProtectedData;
        private Map<ResourceKey<Level>, Long> nextProtectedDimensions;
        private ScratchCells<Boolean> changed;
        private long changedData;

        BlockState stateAt(BlockPos pos) {
            return (nextPlan == null ? plan : nextPlan).getOrDefault(pos, AIR);
        }

        CompoundTag dataAt(BlockPos pos) {
            return (nextData == null ? data : nextData).get(pos);
        }

        private ResourceKey<Level> protectedAt(BlockPos pos) {
            return (nextProtectedData == null ? protectedData : nextProtectedData).get(pos);
        }

        boolean changesData() {
            return changedData != 0;
        }

        void importCell(BlockPos pos, Source source, boolean protectedProjection) {
            remember(pos, source);
            var design = source.design();
            boolean protectedTag = design.data() != null && (protectedProjection || source.imported().data() != null);
            put(pos, design.state(), design.data(), protectedTag ? source.dimension() : null, true);
        }

        void remember(BlockPos pos, Source source) {
            if (nextSources == null) {
                nextSources = new ScratchCells<>(sources);
            }
            nextSources.put(pos, source);
        }

        void put(BlockPos pos, BlockState state, CompoundTag tag) {
            ResourceKey<Level> dimension = null;
            if (tag != null) {
                dimension = state.is(stateAt(pos).getBlock()) ? protectedAt(pos) : null;
                if (dimension == null) {
                    var originalDimension = protectedData.get(pos);
                    // An intermediate removal does not make the original contents independent.
                    if (originalDimension != null && !differentData(plan.getOrDefault(pos, AIR), data.get(pos),
                            state, tag)) {
                        dimension = originalDimension;
                    }
                }
            }
            put(pos, state, tag, dimension, false);
        }

        private void put(BlockPos pos, BlockState state, CompoundTag tag, ResourceKey<Level> protectedDimension,
                boolean replaceContents) {
            var formerDimension = protectedAt(pos);
            if (protectedDimension != formerDimension) {
                if (nextProtectedData == null) {
                    nextProtectedData = new ScratchCells<>(protectedData);
                    nextProtectedDimensions = new HashMap<>(protectedDimensions);
                }
                if (formerDimension != null) {
                    nextProtectedDimensions.compute(formerDimension, (key, count) -> count == 1 ? null : count - 1);
                }
                if (protectedDimension != null) {
                    nextProtectedDimensions.merge(protectedDimension, 1L, Long::sum);
                }
                nextProtectedData.put(pos, protectedDimension);
            }

            var previous = stateAt(pos);
            var previousTag = dataAt(pos);
            var target = state.isAir() ? AIR : state;
            boolean sameDesign = target == previous && Objects.equals(tag, previousTag);
            // Only an explicit contents import can replace live data without a design change.
            boolean liveChanged = initialized() && (target != snapshot.getOrDefault(pos, AIR)
                    || replaceContents && sameDesign && tag != null && !edits.contains(pos)
                            && !tag.equals(liveData(pos, target)));
            if (sameDesign && !liveChanged) {
                return;
            }

            var original = plan.getOrDefault(pos, AIR);
            var originalTag = data.get(pos);
            boolean designChanged = target != original || !Objects.equals(tag, originalTag);
            if (designChanged || liveChanged || changed != null) {
                if (changed == null) {
                    changed = new ScratchCells<>(box);
                }
                changed.put(pos, designChanged || liveChanged ? Boolean.TRUE : null);
            }

            if (sameDesign) {
                return;
            }
            if (nextPlan == null) {
                nextPlan = new ScratchCells<>(plan);
                nextData = new ScratchCells<>(data);
            }

            boolean before = differentData(original, originalTag, previous, previousTag);
            boolean after = differentData(original, originalTag, target, tag);
            if (before != after) {
                changedData += after ? 1 : -1;
            }
            store(nextPlan, pos, target);
            nextData.put(pos, tag);
        }

        private boolean differentData(BlockState original, CompoundTag originalTag, BlockState state,
                CompoundTag tag) {
            return !Objects.equals(originalTag, tag) || tag != null && !state.is(original.getBlock());
        }

        JsonObject commit() {
            publish();
            return info();
        }

        private boolean designChanged() {
            if (nextPlan != null) {
                for (var pos : changed) {
                    if (stateAt(pos) != plan.getOrDefault(pos, AIR) || !Objects.equals(dataAt(pos), data.get(pos))) {
                        return true;
                    }
                }
            }
            return false;
        }

        void publish() {
            if (changed != null && !changed.isEmpty()) {
                if (correction) {
                    if (designRequired && !designChanged()) {
                        throw new IllegalStateException("Change the static design, not just the trial result.");
                    }
                    if (snapshot != null) {
                        reset();
                    }
                    designRequired = false;
                    correction = false;
                }
                if (snapshot != null) {
                    var nextSnapshot = new ScratchCells<>(snapshot);
                    var nextEdits = new ScratchCells.Positions(edits);
                    for (var pos : changed) {
                        nextEdits.add(pos);
                        store(nextSnapshot, pos, stateAt(pos));
                    }
                    queue.removeEdited(base, changed);
                    snapshot = nextSnapshot;
                    edits = nextEdits;
                }
                if (nextPlan != null) {
                    plan = nextPlan;
                    data = nextData;
                }
            }

            if (changed != null && !changed.isEmpty() || nextSources != null || nextProtectedData != null) {
                destroyVersion++;
            }
            // Publish the source snapshot with the edit so a later export can detect external changes.
            if (nextSources != null) {
                sources = nextSources;
            }
            if (nextProtectedData != null) {
                protectedData = nextProtectedData;
                protectedDimensions = nextProtectedDimensions;
            }
        }
    }

    void ponder(JsonObject args, Function<String, BlockState> parseState) {
        String action = Values.required(args, "action");
        checkOperation("ponder");
        if (base == null) {
            throw new IllegalStateException("Lease waiting for a plot. Check read later.");
        }
        if (loading != null) {
            throw new IllegalStateException("Scratch busy");
        }

        PonderLesson next;
        int step;
        switch (action) {
            case "load" -> {
                next = PonderLesson.read(args, box, parseState);
                step = Values.integer(args, "step", 1, 1, next.steps());
            }
            case "next", "previous", "jump", "reset" -> {
                if (args.has("lesson")) {
                    throw new IllegalArgumentException("Only Ponder load accepts lesson data");
                }
                next = ponder;
                if (next == null) {
                    throw new IllegalStateException("No Ponder lesson is loaded in this draft");
                }
                step = switch (action) {
                    case "next" -> ponderStep + 1;
                    case "previous" -> ponderStep - 1;
                    case "jump" -> Values.integer(args, "step", 0, 1, next.steps());
                    default -> ponderStep; // Reload the current recorded step.
                };
                if (step < 1 || step > next.steps()) {
                    throw new IllegalArgumentException("Ponder step must be between 1 and " + next.steps());
                }
            }
            default -> throw new IllegalArgumentException("Unsupported server Ponder action");
        }

        var replacement = next.design(box, step);
        // Do not use modelFreeze(): its progress receipt may publish the obsolete trial.
        modelFrozen = true;
        destroyVersion++;
        var pending = run;
        run = null;
        runAccess = null;
        boolean usedPlot = !tickets.isEmpty();
        try {
            try {
                if (players != null) {
                    players.detach();
                }
                // Simulation columns are never reused or shown to visitors. Retire them like a reset:
                // detach actors, queued updates and chunk tickets rather than rewriting the old world.
                detach();
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                world.fault("Ponder draft replacement", failure);
                throw new ScratchLevel.Reset(world);
            }
            clearLive();
            sources.clear();
            data.clear();
            protectedData.clear();
            protectedDimensions.clear();
            plan = replacement;
            ponder = next;
            ponderStep = step;
            issue = reason = "";
            if (usedPlot) {
                // Use the ordinary fresh-plot path, including retirement if the dimension is full.
                base = world.allocate(box, sourceMinY);
            }
        } finally {
            if (pending != null) {
                pending.completeExceptionally(new IllegalStateException("Trial replaced by a Ponder step"));
            }
        }
    }

    void reset() {
        var fresh = world.allocate(box, sourceMinY);
        try {
            detach();
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            world.fault("trial reset", failure);
            throw new ScratchLevel.Reset(world);
        }

        base = fresh;
        destroyVersion++;
        clearLive();
        issue = "";
        reason = "";
    }

    private void clearLive() {
        correction = designRequired;
        overBudget = false;
        snapshot = null;
        liveProtectedDimensions.clear();
        inputs = null;
        players = null;
        elapsed = 0;
        frames = remaining = 0;
        updates = 0;
        edits.clear();
        report.clear();
        observation = "not_run";
        frameAttempted = false;
        remounted = false;
        budget.resetRun();
        phase = "idle";
        timedPhase = null;
        working(null, "");
    }

    private void detach() {
        try {
            for (var entity : entities) {
                entity.discard();
            }
            for (var chunk : tickets) {
                world.getChunkSource().removeTicketWithRadius(ticket, chunk, 0);
            }
        } finally {
            queue.clear();
            machines.clear();
            dirty.clear();
            entities.clear();
            tickets.clear();
            arriving.clear();
            randomSections.clear();
            mounting = null;
            pendingCell = null;
            activating = false;
            initialized = false;
        }
    }

    private void finish(String problem) {
        if (run == null) {
            return;
        }
        var pending = run;
        var checkAccess = runAccess;
        try {
            stop(problem);
            run = null;
            runAccess = null;
            inputs = null;
            if (!pending.isDone()) {
                completeReceipt(pending, checkAccess);
            }
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            run = null;
            runAccess = null;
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
            completeReceipt(pending, runAccess);
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            world.fault("trial progress", failure);
            pending.completeExceptionally(new ScratchLevel.Reset(world));
        }
    }

    private void completeReceipt(CompletableFuture<JsonObject> pending, Runnable checkAccess) {
        try {
            checkAccess.run();
        } catch (IllegalStateException failure) {
            revokeRun();
            pending.completeExceptionally(failure);
            return;
        }
        pending.complete(info());
    }

    private void stop(String problem) {
        if (!problem.isEmpty()) {
            issue = problem;
        }
        if (players != null) {
            players.detach();
        }

        if (overBudget) {
            overBudget = false;
            correction = designRequired = true;
            overloads++;
            destroyVersion++;
            var player = server.getPlayerList().getPlayer(owner.player);
            if (player != null) {
                String action = inspectionRequired() ? "inspect" : resetRequired() ? "reset_required" : "revise";
                player.sendSystemMessage(Component.literal("[Atelier] ")
                        .append(Component.translatable("atelier.scratch.overload", number, overloads,
                                OVERLOAD_LIMIT, Component.translatable("atelier.scratch.overload." + action)))
                        .withStyle(ChatFormatting.GOLD));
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
            if (!overBudget && !correction && (state.hasBlockEntity() || machines.contains(p))) {
                try {
                    if (BlockImage.liveEntity(world.getChunkAt(p), p, state) != null) {
                        machines.add(p);
                    } else {
                        machines.remove(p);
                    }
                } catch (BlockImage.EntityUnavailable failure) {
                    working(p, "block entity lookup");
                    badCell("unavailable_block_entity", failure.issue().message(local));
                }
            }
        }

        dirty.clear();
    }

    private void tickMachines() {
        for (var pos : machines) {
            if (!issue.isEmpty()) {
                return;
            }
            working(pos, "block entity lookup");
            var state = world.getBlockState(pos);
            try {
                var entity = BlockImage.liveEntity(world.getChunkAt(pos), pos, state);
                if (entity != null) {
                    tickMachine(entity.getType(), entity, pos, state);
                }
            } catch (BlockImage.EntityUnavailable failure) {
                badCell("unavailable_block_entity", failure.issue().message(pos.subtract(base)));
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
                badCell("block_entity_tick_failed",
                        "Block entity tick failed at " + pos.subtract(base).toShortString());
            }
            if (!endCallback()) {
                return;
            }
        }
    }

    private <T extends BlockEntity> void tickMachine(BlockEntityType<T> type,
            BlockEntity be, BlockPos pos, BlockState state) {
        var ticker = state.getTicker(world, type);
        if (ticker != null && beginCallback(pos, "block entity ticker")) {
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
            if (!beginCallback(entity.blockPosition(), "entity ticker")) {
                break;
            }

            world.tickNonPassenger(entity);
            if (!box.contains(entity.blockPosition().subtract(base))) {
                entity.discard();
            } else {
                hold(entity.blockPosition());
            }
            if (!endCallback()) {
                break;
            }
        }

        entities.removeIf(Entity::isRemoved);
    }

    private void randomTicks() {
        int speed = world.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
        if (speed <= 0) {
            return;
        }

        for (var it = randomSections.iterator(); it.hasNext();) {
            var section = it.next();
            var origin = section.origin();
            var column = world.getChunkAt(origin);
            if (!column.getSection(world.getSectionIndex(origin.getY())).isRandomlyTicking()) {
                it.remove();
                working(null, "random tick sampling");
                if (!endCallback()) {
                    return;
                }
                continue;
            }

            for (int i = 0; i < speed; ++i) {
                // Long runs of misses still consume frame time even though no update is counted.
                if ((i & 31) == 31) {
                    working(null, "random tick sampling");
                    if (!endCallback()) {
                        return;
                    }
                }
                var p = world.getBlockRandomPos(origin.getX(), origin.getY(), origin.getZ(), 15);
                if (!box.contains(p.subtract(base))) {
                    continue;
                }

                var state = world.getBlockState(p);
                if (state.isRandomlyTicking() && beginCallback(p, "random block tick")) {
                    state.randomTick(world, p, world.getRandom());
                    if (!endCallback()) {
                        return;
                    }
                }
                var fluid = state.getFluidState();
                if (fluid.isRandomlyTicking() && beginCallback(p, "random fluid tick")) {
                    fluid.randomTick(world, p, world.getRandom());
                    if (!endCallback()) {
                        return;
                    }
                }
            }
            if (!endCallback()) {
                return;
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
            arriving.removeIf(chunk -> world.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null);
            if (!arriving.isEmpty()) {
                reason = "waiting_chunks";
                return;
            }
            updates = 0;
            reason = "";
            if (mounting != null) {
                mount();
                if (!issue.isEmpty()) {
                    finish("");
                }
                return;
            }

            simulateFrame();
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
            world.fault(phase + ": " + operation, ex);
        } finally {
            ACTIVE.remove();
        }
    }

    private void simulateFrame() {
        phase = "trial";
        timedPhase = phase;
        working(null, "frame setup");
        budget.begin(false);
        if (!frameAttempted) {
            frameAttempted = true;
            remounted = false;
            observation = "partial";
            report.clear();
        }
        elapsed++;

        try {
            if (players != null && beginCallback(null, "player probes")) {
                players.step(world, base, frames);
                endCallback();
            }
            if (issue.isEmpty()) {
                inputs.apply(this, frames);
            }
        } catch (ScratchInput.Invalid badInput) {
            budget.overTime();
            invalidInput(badInput);
        }

        if (issue.isEmpty()) {
            queue.tick(this, elapsed);
        }
        if (issue.isEmpty()) {
            working(null, "random tick sampling");
            randomTicks();
        }
        if (issue.isEmpty()) {
            queue.events(this);
        }
        if (issue.isEmpty()) {
            tickEntities();
        }
        refreshFrame();
        if (issue.isEmpty()) {
            tickMachines();
        }
        refreshFrame();
        if (players != null && beginCallback(null, "player probes after pistons")) {
            try {
                players.afterPistons(base, frames);
            } catch (ScratchInput.Invalid badInput) {
                invalidInput(badInput);
            }
        }
        if (!endCallback()) {
            finish("");
            return;
        }

        frames++;
        if (budget.slowFrames() > 0) {
            reason = "slow_frame";
        }
        if (--remaining == 0) {
            observation = "current";
            phase = "complete";
            finish("");
        }
    }

    private void invalidInput(ScratchInput.Invalid failure) {
        reason = "invalid_input";
        issue = failure.getMessage();
    }

    private void refreshFrame() {
        if (!dirty.isEmpty()) {
            if (issue.isEmpty()) {
                working(null, "snapshot refresh");
            }
            refresh();
            endCallback();
        }
    }

    CompletableFuture<JsonObject> start(JsonObject args, Runnable checkAccess) {
        int ticks = Values.integer(args, "ticks", 20, 1, Integer.MAX_VALUE);
        boolean async = Values.flag(args, "async", false);
        var scheduled = new ScratchInput(args, box, ticks);
        var probes = args.has("players") ? new ScratchPlayers(args.getAsJsonArray("players"), box, ticks) : null;
        inputs = scheduled;
        players = probes;
        issue = "";
        frames = 0;
        remaining = ticks;
        updates = 0;
        waiting = 0;
        frameAttempted = false;
        budget.resetReceipt();
        if (!observation.equals("not_run")) {
            observation = "previous";
        }
        phase = "preparing";
        timedPhase = null;
        reason = "";
        working(null, "");
        var f = new CompletableFuture<JsonObject>();
        run = f;
        destroyVersion++;
        runAccess = checkAccess;
        if (snapshot == null) {
            snapshot = new ScratchCells<>(box);
        }

        if (mounting == null && (!initialized || !edits.isEmpty())) {
            mounting = mountPositions();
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
        var chunk = ChunkPos.containing(pos);
        if (tickets.add(chunk)) {
            world.getChunkSource().addTicketWithRadius(ticket, chunk, 0);
            if (world.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) {
                arriving.add(chunk);
            }
        }
    }

    private Iterator<BlockPos> mountPositions() {
        return initialized ? edits.iterator() : plan.iterator();
    }

    // A neighbor cascade must finish as a unit. Only the next cell is deferred when the slice is spent.
    private void mount() {
        phase = activating ? "activating" : "mounting";
        timedPhase = phase;
        working(null, "");
        quiet = true;
        budget.begin(true);
        try {
            boolean worked = false;
            while (issue.isEmpty() && (pendingCell != null || mounting.hasNext())) {
                if (worked && !budget.canLoad()) {
                    reason = "initialization_timeslice";
                    break;
                }
                var pos = pendingCell == null ? mounting.next() : pendingCell;
                var p = base.offset(pos);
                hold(p);
                if (!arriving.isEmpty()) {
                    pendingCell = pos;
                    reason = "waiting_chunks";
                    break;
                }

                pendingCell = null;
                working(p, activating ? "neighbor activation" : "block installation");
                var state = plan.getOrDefault(pos, AIR);
                if (activating) {
                    activateBlock(pos, p, state);
                } else {
                    mountBlock(pos, p, state);
                }
                worked = true;
            }

            refresh();
            if (!budget.canLoad() && reason.isEmpty()) {
                reason = "initialization_timeslice";
            }
            if (pendingCell != null || mounting.hasNext() || !issue.isEmpty()) {
                return;
            }
            if (!activating) {
                activating = true;
                mounting = mountPositions();
                return;
            }

            activating = false;
            mounting = null;
            initialized = true;
            remounted = !edits.isEmpty();
            edits.clear();
        } finally {
            quiet = false;
        }
    }

    private void activateBlock(BlockPos local, BlockPos pos, BlockState state) {
        try {
            world.updateNeighborsAt(pos, state.getBlock());
            world.neighborChanged(pos, state.getBlock(), null);
            var fluid = world.getFluidState(pos);
            if (!fluid.isEmpty()) {
                world.scheduleTick(pos, fluid.getType(), fluid.getType().getTickDelay(world));
            }
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            badCell("neighbor_activation_failed", "Block could not be activated near " + local.toShortString());
        }
    }

    private void mountBlock(BlockPos local, BlockPos pos, BlockState state) {
        var tag = data.get(local);
        try {
            var current = world.getBlockState(pos);
            var chunk = world.getChunkAt(pos);
            BlockEntity replacement = null;
            if (initialized && state.hasBlockEntity() && current.is(state.getBlock())
                    && BlockImage.liveEntity(chunk, pos, current) != null) {
                // A same-state write is a no-op, but an edited cell still needs its staged contents.
                if (current == state) {
                    replacement = BlockImage.createEntity(pos, state);
                }
                world.removeBlockEntity(pos);
            }
            world.setBlock(pos, state, Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS, 0);
            if (!issue.isEmpty()) {
                return;
            }
            if (replacement != null && chunk.getBlockEntities().get(pos) == null) {
                world.setBlockEntity(replacement);
            }
            dirty.add(pos);
            if (tag == null) {
                return;
            }

            working(pos, "block entity decoding");
            var entity = BlockImage.liveEntity(chunk, pos, state);
            if (entity == null) {
                badCell("invalid_block_data", "No block entity for NBT at " + local.toShortString());
                return;
            }
            // Live machines can copy or move imported contents away from their original cell.
            var sourceDimension = protectedData.get(local);
            if (sourceDimension != null) {
                liveProtectedDimensions.add(sourceDimension);
            }
            NbtCodec.load(entity, tag, world.registryAccess());
            entity.setChanged();
        } catch (BlockImage.EntityUnavailable failure) {
            badCell("unavailable_block_entity", failure.issue().message(local));
        } catch (NbtCodec.Invalid failure) {
            badCell("invalid_block_data", failure.getMessage() + " at " + local.toShortString());
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            badCell("block_mount_failed", "Block could not be mounted at " + local.toShortString());
        }
    }

    private void badCell(String code, String message) {
        if (issue.isEmpty()) {
            reason = code;
            issue = message;
            correction = true;
        }
    }

    void abort() {
        var reset = new ScratchLevel.Reset(world);
        leaveWorld("world_reset", "Scratch world reset; waiting for a new plot", reset);
        // An asynchronous failure may arrive long after its tool request returned.
        reset.notifyLead(server.getPlayerList().getPlayer(owner.player), owner.session);
    }

    void detachForSpace() {
        String message = "No fresh plot in the current scratch world";
        leaveWorld("waiting_space", message, new IllegalStateException(message));
    }

    private void leaveWorld(String code, String message, IllegalStateException failure) {
        var pending = run;
        run = null;
        runAccess = null;
        loading = null;
        try {
            try {
                if (players != null) {
                    players.detach();
                }
            } finally {
                detach();
            }
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError cleanup) {
            world.fault("trial disposal", cleanup);
        } finally {
            world = null;
            base = null;
            offset = null;
            destroyVersion++;
            clearLive();
            reason = code;
            issue = message;
        }

        if (pending != null) {
            pending.completeExceptionally(failure);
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
        if (announcedState != null) {
            publishControl("released");
        }
    }
}
