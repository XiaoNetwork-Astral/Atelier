package me.bluefunny.atelier.edit;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.packets.AxiomServerboundSetBuffer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import org.jetbrains.annotations.Nullable;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.edit.ObservedBlock.Fields;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/**
 * One server-side edit group, possibly spanning a chunk boundary. Axiom can defer a loaded chunk until a later tick, so
 * authorization and comparisons must run inside its queue immediately before mutation.
 */
public final class NativeBatch implements Consumer<PositionSet> {
    static final String CHANGED_SINCE_READ = "changed since read";
    static final String LINKED_BLOCK_CHANGED = "linked block changed";
    static final String LINKED_READBACK_DIFFERS = "linked block readback differs";
    public static final String WRITE_OUTCOME_UNKNOWN = "write outcome unknown";

    public enum Failure {
        NONE,
        WORLD_CHANGED,
        ACCESS_CHANGED,
        INTERRUPTED
    }

    private record Conflict(Failure failure, String reason) {
    }

    private static final Conflict CHANGED = new Conflict(Failure.WORLD_CHANGED, CHANGED_SINCE_READ);
    private static final Conflict SUPPORT_CHANGED = new Conflict(Failure.WORLD_CHANGED,
            "terrain support changed since read");
    private static final Conflict SUPPORT_UNKNOWN = new Conflict(Failure.INTERRUPTED, "terrain support unknown");
    private static final Conflict SUPPORT_DENIED = new Conflict(Failure.ACCESS_CHANGED,
            "terrain support access changed");
    private static final Conflict CHUNK_UNKNOWN = new Conflict(Failure.INTERRUPTED, "write chunk unavailable");
    private static final Conflict INCOMPLETE = new Conflict(Failure.INTERRUPTED, "incomplete linked structure");
    private static final Conflict BELT_UNCONFIRMED = new Conflict(Failure.INTERRUPTED,
            "belt initialization could not be confirmed");
    private static final String CREATE_KINETICS = "com.zurrtum.create.content.kinetics.";
    private static final int MAX_DISPATCH_SECTIONS = 1024;

    public interface DispatchBudget {
        boolean atelier$canDispatch(UUID owner, int sections);
    }

    public record Support(BlockPos pos, ObservedBlock observed, @Nullable BlockState projectedState) {
        public Support(BlockPos pos, ObservedBlock observed) {
            this(pos, observed, null);
        }

        public Support {
            pos = pos.immutable();
            Objects.requireNonNull(observed, "observed");
        }
    }

    public record Edit(BlockPos pos, ObservedBlock before, BlockImage target, Support support,
            Set<String> pinned) {
        public Edit(BlockPos pos, ObservedBlock before, BlockImage target, Support support) {
            this(pos, before, target, support, null);
        }

        public Edit(BlockPos pos, ObservedBlock before, BlockImage target) {
            this(pos, before, target, null);
        }

        public boolean changesBiome() {
            return target.biome() != null && target.biome() != before.image().biome();
        }

        public boolean onlyBiome() {
            return changesBiome() && target.state() == before.image().state()
                    && (target.data() == null || target.sameBlock(before.image()));
        }

        public boolean guard() {
            return target.matches(before.image()) && BlockLinks.linked(target.state());
        }

        private boolean writesBlock() {
            return !onlyBiome() && !target.matches(before.image());
        }

        public Edit {
            pos = pos.immutable();
        }
    }

    public record Change(BlockPos pos, ObservedBlock before, ObservedBlock after, Set<String> pinned,
            ObservedBlock companion) {
        public Change(BlockPos pos, ObservedBlock before, ObservedBlock after, Set<String> pinned) {
            this(pos, before, after, pinned, null);
        }

        // An observed, unchanged partner is a dispatch precondition, never a written cell.
        public BlockPos companionPos() {
            return BlockLinks.partner(pos, before.image().state());
        }
    }

    public record Result(List<Change> changes, Map<BlockPos, String> skipped, Failure failure, int conflicts) {
        public Result(List<Change> changes, Map<BlockPos, String> skipped) {
            this(changes, skipped, skipped.isEmpty() ? Failure.NONE : Failure.INTERRUPTED, 0);
        }
    }

    private record NativeWrite(ChunkProcessHandler handler, NativeBatch batch, BlockPos.MutableBlockPos cursor) {
    }

    private record Belt(List<BlockPos> cells, boolean fresh) {
    }

    // Identity-only receipt: an ordinary slice was never started and may be reselected at a smaller size.
    static final Result RETRY_SMALLER = new Result(List.of(), Map.of());
    private static final ThreadLocal<NativeWrite> WRITING = new ThreadLocal<>();
    private static final Map<MinecraftServer, ArrayDeque<NativeBatch>> WAITING = new HashMap<>();

    static {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var waiting = WAITING.get(server);
            if (waiting != null) {
                for (int remaining = waiting.size(); remaining > 0; remaining--) {
                    var batch = waiting.removeFirst();
                    if (!batch.tryDispatch()) {
                        waiting.addLast(batch);
                    }
                }
                if (waiting.isEmpty()) {
                    WAITING.remove(server);
                }
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var waiting = WAITING.remove(server);
            if (waiting != null) {
                waiting.forEach(batch -> batch.reject("server stopped before dispatch"));
            }
        });
    }

    private static final class Written {
        long state = -1;
        long contents = -1;
        boolean imported;
    }

    private final ServerLevel level;
    private final ServerPlayer owner;
    private final BooleanSupplier active;
    private Supplier<Decision> required = () -> Decision.ALLOWED;
    private final boolean hasSupports;
    private final boolean hasBelts;
    private final Map<BlockPos, Edit> pending = new LinkedHashMap<>();
    private final Map<BlockPos, Written> written = new HashMap<>();
    private final BlockBuffer buffer = new BlockBuffer();
    private final List<Change> changes = new ArrayList<>();
    private final Map<BlockPos, String> skipped = new LinkedHashMap<>();
    private final CompletableFuture<Result> result = new CompletableFuture<>();

    private final Consumer<Change> verified;
    private Failure failure = Failure.NONE;
    private int conflicts;
    private boolean strict;
    private boolean exact;
    private boolean ordinary;
    private boolean queueFull;
    private boolean awaitingDispatch;
    private boolean loadsReadColumns;
    private boolean encodedContents;
    private boolean painted;

    NativeBatch(ServerPlayer player, List<Edit> edits, BooleanSupplier active, Consumer<Change> verified) {
        this.verified = verified;
        this.level = WorkOrigin.level(player);
        this.owner = player;
        this.active = active;

        boolean supported = false;
        boolean belts = false;
        for (var edit : edits) {
            var pos = edit.pos;
            if (pending.put(pos, edit) != null) {
                throw new IllegalArgumentException("Expected distinct positions");
            }

            var target = edit.target;
            buffer.set(pos.getX(), pos.getY(), pos.getZ(), target.state());
            supported |= edit.support != null;
            belts |= BlockLinks.isBelt(target.state());
        }
        hasSupports = supported;
        hasBelts = belts;
    }

    public static CompletableFuture<Result> submit(ServerPlayer player, List<Edit> edits, BooleanSupplier active) {
        var batch = new NativeBatch(player, edits, active, null);
        if (!batch.tryDispatch()) {
            batch.waitForDispatch();
        }
        return batch.result;
    }

    /** Null means no dispatch was admitted. Linked groups are never split or replayed after admission. */
    static @Nullable CompletableFuture<Result> trySubmit(ServerPlayer player, List<Edit> edits,
            Supplier<Decision> required, BooleanSupplier active, Consumer<Change> verified, boolean strict,
            boolean exact) {
        return new NativeBatch(player, edits, active, verified).submit(required, strict, exact);
    }

    static @Nullable CompletableFuture<Result> trySubmitOrdinary(ServerPlayer player, List<Edit> edits,
            Supplier<Decision> required, BooleanSupplier active, Consumer<Change> verified, boolean strict,
            boolean exact) {
        var batch = new NativeBatch(player, edits, active, verified);
        batch.ordinary = true;
        return batch.submit(required, strict, exact);
    }

    private @Nullable CompletableFuture<Result> submit(Supplier<Decision> required, boolean strict, boolean exact) {
        this.required = required;
        this.strict = strict;
        this.exact = exact;
        return tryDispatch() ? result : null;
    }

    private boolean tryDispatch() {
        if (pending.isEmpty() || result.isDone()) {
            complete();
            return true;
        }
        var server = level.getServer();
        if (server.getPlayerList().getPlayer(owner.getUUID()) != owner || owner.hasDisconnected()
                || WorkOrigin.level(owner) != level) {
            reject(Failure.ACCESS_CHANGED, "owner or permission changed");
            return true;
        }
        var access = accessDecision(owner);
        if (access == Decision.UNAVAILABLE) {
            return false;
        }
        if (access == Decision.DENIED) {
            reject(Failure.ACCESS_CHANGED, "owner or permission changed");
        } else if (!active.getAsBoolean()) {
            reject("stopped");
        } else {
            int sections = buffer.getSectionCount();
            if (sections > MAX_DISPATCH_SECTIONS) {
                reject("linked group exceeds the Axiom dispatch budget");
                return true;
            }
            var axiom = ((MinecraftServerExt) server).axiom$getAxiomServer();
            if (!((DispatchBudget) axiom).atelier$canDispatch(owner.getUUID(), sections)) {
                return false;
            }

            encodeContents();
            awaitingDispatch = false;
            queueFull = false;
            if (!AxiomServer.consumeDispatchSends(owner, sections, MAX_DISPATCH_SECTIONS)) {
                reject(Failure.ACCESS_CHANGED, "Axiom dispatch authorization lost");
                return true;
            }
            try {
                AxiomServerboundSetBuffer.applyBlockBufferServer(buffer, level, this, owner);
            } catch (RuntimeException dispatchFailure) {
                LoggerFactory.getLogger("Atelier").warn("[Atelier] Axiom did not complete a guarded block dispatch");
                reject(WRITE_OUTCOME_UNKNOWN);
                return true;
            }
            if (queueFull) {
                // Axiom refused the request without adding a task or invoking the handler.
                AxiomServer.consumeDispatchSends(owner, -sections, MAX_DISPATCH_SECTIONS);
                return false;
            }
        }
        return true;
    }

    private Decision accessDecision(ServerPlayer player) {
        if (player == null) {
            return Decision.DENIED;
        }
        var decision = buildDecision(player).and(required.get());
        return loadsReadColumns ? decision.and(WorldSurvey.chunkRequestDecision(player)) : decision;
    }

    private void waitForDispatch() {
        awaitingDispatch = true;
        WAITING.computeIfAbsent(level.getServer(), server -> new ArrayDeque<>()).addLast(this);
    }

    private void encodeContents() {
        if (!encodedContents) {
            ByteArrayOutputStream bytes = null;
            for (var edit : pending.values()) {
                var data = edit.target.data();
                if (data != null && edit.writesBlock()) {
                    if (bytes == null) {
                        bytes = new ByteArrayOutputStream();
                    }
                    var pos = edit.pos;
                    buffer.putBlockEntity(pos.getX(), pos.getY(), pos.getZ(),
                            CompressedBlockEntity.compress(data, bytes));
                }
            }
            encodedContents = true;
        }
    }

    public void queueFull() {
        queueFull = true;
    }

    public LongCollection requestChunks(LongCollection writes) {
        loadsReadColumns = false;
        if ((!hasSupports && !hasBelts) || !WorldSurvey.canRequestChunks(owner)) {
            return writes;
        }

        var access = SelectionAccess.current(owner);
        var columns = new LongOpenHashSet(writes);
        var request = new LongArrayList(writes);
        for (var edit : pending.values()) {
            var support = edit.support();
            if (support != null) {
                requestColumn(support.pos(), access, columns, request);
            }
            if (hasBelts && BlockLinks.isBelt(edit.target.state())
                    && !BlockLinks.isBelt(edit.before.image().state()) && edit.target.data() == null) {
                var pos = edit.pos;
                int columnX = pos.getX() >> 4;
                int columnZ = pos.getZ() >> 4;
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) {
                        if ((pos.getX() + x) >> 4 != columnX || (pos.getZ() + z) >> 4 != columnZ) {
                            requestColumn(pos.offset(x, 0, z), access, columns, request);
                        }
                    }
                }
            }
        }
        loadsReadColumns = request.size() != writes.size();
        return loadsReadColumns ? request : writes;
    }

    private void requestColumn(BlockPos pos, SelectionAccess access, LongOpenHashSet columns, LongArrayList request) {
        if (mayReadSupport(pos, access)) {
            long column = ChunkPos.pack(pos);
            if (columns.add(column)) {
                request.add(column);
            }
        }
    }

    public static boolean canBuild(ServerPlayer player) {
        return buildDecision(player) == Decision.ALLOWED;
    }

    public static Decision buildDecision(ServerPlayer player) {
        var build = AtelierPermission.BUILD.decision(player);
        return build == Decision.DENIED ? build : build.and(editDecision(player));
    }

    public static boolean canEdit(ServerPlayer player) {
        return editDecision(player) == Decision.ALLOWED;
    }

    private static Decision editDecision(ServerPlayer player) {
        var read = WorldSurvey.readDecision(player);
        return read == Decision.DENIED
                ? read
                : read.and(WorkOrigin.axiomDecision(player, AxiomPermission.BUILD_SECTION));
    }

    public static boolean mayEdit(ServerPlayer player, BlockPos pos) {
        var level = WorkOrigin.level(player);
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)
                && level.mayInteract(player, pos);
    }

    private void reject(String reason) {
        reject(Failure.INTERRUPTED, reason);
    }

    private void reject(Failure cause, String reason) {
        fail(cause);
        pending.keySet().forEach(pos -> skipped.put(pos, reason));
        pending.clear();
        complete();
    }

    public ChunkProcessHandler guard(ChunkProcessHandler nativeHandler) {
        // Axiom can deliver these chunks on different ticks. Hold the write until the whole
        // group is present, then recheck identity, permissions and observations on this tick.
        class Guard extends WorkOrigin.Queued implements ConstructionWrites.Ready {
            private final Map<Long, LevelChunk> ready = new LinkedHashMap<>();
            private TicketType hold;
            private long completedAt;
            private int waitingTicks;

            Guard() {
                super(NativeBatch.this.owner, NativeBatch.this.level);
            }

            @Override
            public UUID owner() {
                return owner.getUUID();
            }

            @Override
            public int cells() {
                return pending.size();
            }

            @Override
            public boolean attached() {
                return !pending.isEmpty() && super.attached();
            }

            @Override
            public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
                if (resolve(player) == null) {
                    reject(Failure.ACCESS_CHANGED, "owner or chunk permission changed");
                } else if (chunk != null && chunk.getLevel() == level) {
                    ready.put(pos.pack(), chunk);
                }
            }

            @Override
            public void beforeWait(ServerPlayer source, long now) {
                var player = resolve(source);
                if (!pending.isEmpty()) {
                    var access = accessDecision(player);
                    if (access == Decision.DENIED) {
                        reject(Failure.ACCESS_CHANGED, "owner or permission changed");
                    } else if (access == Decision.ALLOWED && !active.getAsBoolean()) {
                        reject("action stopped");
                    }
                }
                retain();
                nativeHandler.beforeWait(player, now);
            }

            private void retain() {
                // Once the native loader is done, its tickets no longer keep deferred columns loaded.
                if (!ready.isEmpty() && !pending.isEmpty()) {
                    if (hold == null) {
                        hold = new TicketType(1200, TicketType.FLAG_LOADING);
                    }
                    for (var chunk : ready.values()) {
                        level.getChunkSource().addTicketWithRadius(hold, chunk.getPos(), 0);
                    }
                }
            }

            @Override
            public void done(ServerPlayer source, long now) {
                completedAt = now;
                if (resolve(source) == null) {
                    discard();
                } else {
                    ConstructionWrites.ready(level.getServer(), this);
                }
            }

            @Override
            public boolean defer() {
                var player = resolve(owner);
                var access = accessDecision(player);
                if (access == Decision.ALLOWED) {
                    retain();
                    return true;
                }
                if (access == Decision.UNAVAILABLE) {
                    waitForDispatch();
                    finish(player);
                } else {
                    discard();
                }
                return false;
            }

            @Override
            public boolean cancelled() {
                if (accessDecision(resolve(owner)) == Decision.DENIED) {
                    return true;
                }
                // Renew loaded targets even while the server is paused or only probing every few ticks.
                if (++waitingTicks == 600) {
                    waitingTicks = 0;
                    retain();
                }
                return false;
            }

            @Override
            public void discard() {
                var player = resolve(owner);
                try {
                    if (!pending.isEmpty()) {
                        reject(Failure.ACCESS_CHANGED, "owner or permission changed");
                    }
                } finally {
                    finish(player);
                }
            }

            @Override
            public int commit(int maximum) {
                var player = resolve(owner);
                try {
                    var access = accessDecision(player);
                    if (access == Decision.DENIED) {
                        reject(Failure.ACCESS_CHANGED, "owner or permission changed");
                        return 0;
                    }
                    if (access == Decision.UNAVAILABLE) {
                        // No block mutation has run. Retry this intact batch after the native callback releases its
                        // tickets.
                        waitForDispatch();
                        return 0;
                    }
                    if (!active.getAsBoolean()) {
                        reject("stopped");
                        return 0;
                    }
                    if (ordinary && cells() > maximum) {
                        // The server slowed down while the chunks loaded. No mutation or readback has occurred.
                        pending.clear();
                        result.complete(RETRY_SMALLER);
                        return 0;
                    }
                    boolean unloaded = ready.values().removeIf(chunk -> {
                        var pos = chunk.getPos();
                        if (level.getChunkSource().getChunkNow(pos.x(), pos.z()) == chunk) {
                            return false;
                        }
                        if (hold != null) {
                            level.getChunkSource().removeTicketWithRadius(hold, pos, 0);
                        }
                        return true;
                    });
                    if (unloaded) {
                        waitForDispatch();
                        return 0;
                    }

                    return apply(player, ready, () -> {
                        var previous = WRITING.get();
                        WRITING.set(new NativeWrite(nativeHandler, NativeBatch.this, new BlockPos.MutableBlockPos()));
                        try {
                            for (var chunk : ready.values()) {
                                nativeHandler.processChunk(player, completedAt, chunk.getPos(), chunk);
                            }
                        } finally {
                            if (previous == null) {
                                WRITING.remove();
                            } else {
                                WRITING.set(previous);
                            }
                        }
                    });
                } finally {
                    finish(player);
                }
            }

            private void finish(ServerPlayer player) {
                try {
                    nativeHandler.done(player, completedAt);
                } finally {
                    if (hold != null) {
                        for (var chunk : ready.values()) {
                            level.getChunkSource().removeTicketWithRadius(hold, chunk.getPos(), 0);
                        }
                    }
                }
            }
        }
        return new Guard();
    }

    private int apply(ServerPlayer player, Map<Long, LevelChunk> chunks, Runnable write) {
        var supportChecks = hasSupports ? new HashMap<Support, Conflict>() : null;
        var access = SelectionAccess.current(player);
        var complete = BlockLinks.completeness(pending);
        var beltConflicts = hasBelts ? new HashSet<BlockPos>() : Set.<BlockPos>of();
        var belts = hasBelts ? beltPlans(beltConflicts) : List.<Belt>of();
        prune(edit -> {
            if (!complete.test(edit)) {
                return INCOMPLETE;
            }
            if (beltConflicts.contains(edit.pos)) {
                return BELT_UNCONFIRMED;
            }
            var chunk = chunks.get(ChunkPos.pack(edit.pos));
            return chunk == null ? CHUNK_UNKNOWN : conflict(player, chunk, edit, supportChecks, access);
        });
        int attempted = 0;
        try {
            if (strict && !skipped.isEmpty()) {
                pending.keySet().forEach(pos -> skipped.putIfAbsent(pos, "rewind batch cancelled"));
                pending.clear();
            } else if (!pending.isEmpty()) {
                for (var entry : pending.entrySet()) {
                    var edit = entry.getValue();
                    var pos = edit.pos();
                    boolean block = edit.writesBlock();
                    if (block || edit.changesBiome()) {
                        attempted++;
                    }
                    if (!block) {
                        // Remove placeholder entries once the guarded chunks have arrived.
                        buffer.remove(pos.getX(), pos.getY(), pos.getZ());
                    }
                    if (!strict && !exact && !edit.changesBiome() && !edit.guard()) {
                        var chunk = chunks.get(ChunkPos.pack(pos));
                        if (edit.before().revision() != BlockRevisions.at(chunk, pos)) {
                            // An unrelated biome change must not become part of the receipt.
                            entry.setValue(new Edit(pos, ObservedBlock.read(chunk, pos), edit.target(), edit.support(),
                                    edit.pinned()));
                        }
                    }
                }

                try {
                    write.run();
                    BiomePatch.apply(player, chunks, pending.values());
                    painted = true;
                } catch (RuntimeException nativeFailure) {
                    LoggerFactory.getLogger("Atelier")
                            .warn("[Atelier] Axiom interrupted a guarded block write during dispatch");
                }

                for (var belt : belts) {
                    if (pending.containsKey(belt.cells().getFirst()) && !confirmBelt(player, belt, chunks)) {
                        fail(BELT_UNCONFIRMED.failure());
                        for (var pos : belt.cells()) {
                            skipped.put(pos, WRITE_OUTCOME_UNKNOWN);
                        }
                    }
                }
            }
        } finally {
            if (reconcileReadback(pending, edit -> ObservedBlock.read(chunks.get(ChunkPos.pack(edit.pos)), edit.pos),
                    changes, skipped, verified, this, chunks)) {
                fail(Failure.INTERRUPTED);
            }
            pending.clear();
        }
        return attempted;
    }

    private List<Belt> beltPlans(Set<BlockPos> conflicts) {
        var plans = new ArrayList<Belt>();
        var examined = new HashSet<BlockPos>();
        for (var edit : pending.values()) {
            if (!BlockLinks.isBelt(edit.target.state()) || !examined.add(edit.pos)) {
                continue;
            }
            var chain = BlockLinks.beltChain(edit.pos, edit.target.state(), pos -> {
                var member = pending.get(pos);
                return member == null ? BlockBuffer.EMPTY_STATE : member.target.state();
            });
            if (chain.status() != BlockLinks.BeltStatus.COMPLETE) {
                continue;
            }

            var cells = chain.positions();
            examined.addAll(cells);
            var start = cells.getFirst();
            boolean fresh = true;
            boolean initialized = true;
            for (int i = 0; i < cells.size(); i++) {
                var member = pending.get(cells.get(i));
                var target = member.target.data();
                boolean existing = BlockLinks.isBelt(member.before.image().state());
                fresh &= !existing && target == null;
                var expected = target != null ? target : existing ? member.before.image().data() : null;
                initialized &= BlockLinks.beltData(expected, start, cells.size(), i);
            }

            if (fresh || initialized) {
                plans.add(new Belt(cells, fresh));
            } else {
                conflicts.add(start);
            }
        }
        return plans;
    }

    private boolean confirmBelt(ServerPlayer player, Belt belt, Map<Long, LevelChunk> chunks) {
        var cells = belt.cells();
        var start = cells.getFirst();
        boolean initialized = false;
        if (belt.fresh()) {
            if (WorkOrigin.level(player) != level || !canBuild(player)) {
                return false;
            }
            for (var pos : cells) {
                var edit = pending.get(pos);
                var chunk = chunks.get(ChunkPos.pack(pos));
                if (chunk.getBlockState(pos) != edit.target.state() || denied(player, edit) != null
                        || !ownsState(chunk, pos)) {
                    return false;
                }
                try {
                    if (BlockImage.liveEntity(chunk, pos, edit.target.state()) == null) {
                        return false;
                    }
                } catch (BlockImage.EntityUnavailable failure) {
                    return false;
                }
            }
            initialized = initializeFreshBelt(belt, SelectionAccess.current(player));
        }

        for (int i = 0; i < cells.size(); i++) {
            var pos = cells.get(i);
            var chunk = chunks.get(ChunkPos.pack(pos));
            if (!BlockImage.initializedBelt(chunk, pos, pending.get(pos).target.state(), start, cells.size(), i)) {
                return false;
            }
        }
        if (initialized) {
            for (var pos : cells) {
                wroteEntity(chunks.get(ChunkPos.pack(pos)), pos);
            }
        }
        return true;
    }

    private boolean initializeFreshBelt(Belt belt, SelectionAccess access) {
        var start = belt.cells().getFirst();
        var type = pending.get(start).target.state().getBlock().getClass();
        if (!type.getName().equals(CREATE_KINETICS + "belt.BeltBlock")) {
            return false;
        }
        try {
            var init = type.getMethod("initBelt", Level.class, BlockPos.class);
            var kinetic = Class.forName(CREATE_KINETICS + "base.IRotate", false, type.getClassLoader());
            if (Modifier.isStatic(init.getModifiers()) && init.getReturnType() == void.class
                    && isolatedBelt(belt.cells(), access, kinetic)) {
                init.invoke(null, level, start);
                return true;
            }
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            // Leave ordinary Create initialization alone; only a live, initialized chain can verify.
        }
        return false;
    }

    // Create can attach to adjacent kinetic entities, including diagonally on sloped belts.
    // Leave such chains to normal world ticks rather than initiating that external propagation.
    private boolean isolatedBelt(List<BlockPos> cells, SelectionAccess access, Class<?> kinetic) {
        var members = new HashSet<>(cells);
        var seen = new LongOpenHashSet();
        var cursor = new BlockPos.MutableBlockPos();
        for (var pos : cells) {
            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    for (int z = -1; z <= 1; z++) {
                        cursor.set(pos.getX() + x, pos.getY() + y, pos.getZ() + z);
                        if (members.contains(cursor) || !seen.add(cursor.asLong())) {
                            continue;
                        }
                        if (!mayReadSupport(cursor, access)) {
                            return false;
                        }
                        var chunk = level.getChunkSource().getChunkNow(cursor.getX() >> 4, cursor.getZ() >> 4);
                        if (chunk == null) {
                            return false;
                        }
                        var state = chunk.getBlockState(cursor);
                        if (state.hasBlockEntity() && kinetic.isInstance(state.getBlock())) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    static boolean reconcileReadback(Map<BlockPos, Edit> pending, Function<Edit, ObservedBlock> read,
            List<Change> changes, Map<BlockPos, String> skipped, Consumer<Change> verified) {
        return reconcileReadback(pending, read, changes, skipped, verified, null, null);
    }

    private static boolean reconcileReadback(Map<BlockPos, Edit> pending, Function<Edit, ObservedBlock> read,
            List<Change> changes, Map<BlockPos, String> skipped, Consumer<Change> verified, NativeBatch batch,
            Map<Long, LevelChunk> chunks) {
        int first = changes.size();
        Map<BlockPos, String> unknown = null;
        boolean failed = false;
        for (var edit : pending.values()) {
            var after = read.apply(edit);
            boolean guard = edit.guard();
            var before = edit.before.image();
            var actual = after.image();
            int fields = batch == null || guard
                    ? Fields.ALL
                    : batch.writtenFields(chunks.get(ChunkPos.pack(edit.pos)), edit);
            boolean stateOwned = (fields & Fields.STATE) != 0;
            boolean contentsOwned = (fields & Fields.CONTENTS) != 0;
            boolean biomeOwned = (fields & Fields.BIOME) != 0;
            boolean removedEntity = stateOwned && !actual.state().hasBlockEntity() && actual.data() == null;
            boolean attributable = actual.entityIssue() == null && (before.state() == actual.state() || stateOwned)
                    && (Objects.equals(before.data(), actual.data()) || contentsOwned || removedEntity)
                    && (before.biome() == actual.biome() || biomeOwned);
            if (!guard && attributable && !before.equals(actual)) {
                changes.add(new Change(edit.pos, edit.before, after, edit.pinned, companion(edit, after, pending)));
            }
            var reason = skipped.get(edit.pos);
            if (reason == null) {
                var issue = actual.entityIssue();
                boolean received = (before.state() == edit.target.state() || stateOwned)
                        && (edit.target.data() == null || !edit.writesBlock()
                                || contentsOwned && (batch == null || batch.written.get(edit.pos).imported))
                        && (!edit.changesBiome() || biomeOwned);
                if (!guard && batch != null && (!received || !attributable)) {
                    reason = WRITE_OUTCOME_UNKNOWN;
                } else if (issue != null) {
                    reason = issue.message(edit.pos);
                } else if (guard ? !edit.before.equals(after) : !edit.target.matches(actual)) {
                    reason = "readback differs";
                }
                if (reason != null) {
                    skipped.put(edit.pos, reason);
                }
            }
            failed |= reason != null;
            if (WRITE_OUTCOME_UNKNOWN.equals(reason)) {
                if (unknown == null) {
                    unknown = new LinkedHashMap<>();
                }
                unknown.put(edit.pos, reason);
            }
        }

        // A linked group with uncertain effects must not replay any of its writes as a partial repair.
        if (unknown != null) {
            propagateConflicts(pending, unknown, reason -> reason);
            unknown.forEach((pos, reason) -> {
                if (!pending.get(pos).guard() || !skipped.containsKey(pos)) {
                    skipped.put(pos, reason);
                }
            });
        }
        // Keep actual effects, but do not publish a verified write until its whole group has been read back.
        if (failed) {
            propagateConflicts(pending, skipped, reason -> LINKED_READBACK_DIFFERS);
        }
        if (failed || verified != null) {
            for (int i = first; i < changes.size(); i++) {
                var change = changes.get(i);
                if (failed && change.companion() != null) {
                    var reason = skipped.get(change.companionPos());
                    // Propagation can reject a guard whose own exact observation is still valid for recovery.
                    if (reason != null && !LINKED_READBACK_DIFFERS.equals(reason)
                            && !WRITE_OUTCOME_UNKNOWN.equals(reason)) {
                        change = new Change(change.pos(), change.before(), change.after(), change.pinned());
                        changes.set(i, change);
                    }
                }
                if (verified != null && !skipped.containsKey(change.pos())) {
                    verified.accept(change);
                }
            }
        }
        return failed;
    }

    private static ObservedBlock companion(Edit edit, ObservedBlock after, Map<BlockPos, Edit> pending) {
        var before = edit.before.image();
        if (before.state() != after.image().state() || before.sameBlock(after.image())) {
            return null;
        }
        var pos = BlockLinks.partner(edit.pos, before.state());
        var other = pos == null ? null : pending.get(pos);
        return other != null && other.guard() ? other.before : null;
    }

    private void prune(Function<Edit, Conflict> conflict) {
        int previous = skipped.size();
        for (var edit : pending.values()) {
            var cause = conflict.apply(edit);
            if (cause != null) {
                fail(cause.failure());
                if (cause == CHANGED && !edit.guard()) {
                    conflicts++;
                }
                skipped.put(edit.pos, cause.reason());
            }
        }

        if (skipped.size() == previous) {
            return;
        }
        propagateConflicts(pending, skipped);
        // Axiom queues the section palettes by reference.
        pending.keySet().removeIf(pos -> {
            if (!skipped.containsKey(pos)) {
                return false;
            }
            buffer.remove(pos.getX(), pos.getY(), pos.getZ());
            return true;
        });
    }

    // Replacing a linked pair may join two old pairs. Propagate conflicts through both the
    // previous and the new links before handing any palette to Axiom.
    static void propagateConflicts(Map<BlockPos, Edit> pending, Map<BlockPos, String> skipped) {
        propagateConflicts(pending, skipped, reason -> LINKED_BLOCK_CHANGED);
    }

    static <T> void propagateConflicts(Map<BlockPos, Edit> pending, Map<BlockPos, T> skipped, Function<T, T> linked) {
        var queue = new ArrayDeque<>(skipped.keySet());
        while (!queue.isEmpty()) {
            var edit = pending.get(queue.remove());
            if (edit != null) {
                var cause = linked.apply(skipped.get(edit.pos()));
                Consumer<BlockPos> reject = pos -> {
                    if (pending.containsKey(pos) && skipped.putIfAbsent(pos, cause) == null) {
                        queue.add(pos);
                    }
                };
                BlockLinks.visitMembers(edit, pending::get, reject);
                if (edit.changesBiome()) {
                    // Area undo can cut the cycle into several runs. Each run ends at a missing
                    // successor; walk back to its start so the origin cannot paint a partial cell.
                    reject.accept(BiomePatch.previous(edit.pos()));
                }
            }
        }
    }

    /** Match the native guard before any part of a rewind is dispatched. */
    public static boolean canRestore(ServerPlayer player, Edit edit, Map<BlockPos, Edit> group) {
        return allowedRestore(player, edit) && BlockLinks.complete(edit, group);
    }

    public static boolean allowedRestore(ServerPlayer player, Edit edit) {
        return denied(player, edit) == null && entityProblem(edit, true) == null;
    }

    public static @Nullable String entityProblem(Edit edit) {
        return entityProblem(edit, false);
    }

    private static @Nullable String entityProblem(Edit edit, boolean restoring) {
        var before = edit.before().image();
        var target = edit.target();
        var pos = edit.pos();
        try {
            before.requireValidEntity(pos);
            target.requireValidEntity(pos);
            if (edit.writesBlock()
                    && (target.state() != before.state() || target.data() != null && before.data() == null)) {
                var entity = BlockImage.createEntity(pos, target.state());
                if (target.data() != null && entity == null) {
                    return "Target has no block entity at " + pos.toShortString();
                }
                if (restoring && target.data() == null && entity != null) {
                    return "Restore has no saved block entity data at " + pos.toShortString();
                }
            }
            return null;
        } catch (BlockImage.EntityUnavailable failure) {
            return failure.getMessage();
        }
    }

    static void verifyTargetData(ServerPlayer player, BlockPos pos, BlockImage target) {
        var entity = BlockImage.createEntity(pos, target.state());
        if (entity == null) {
            throw new IllegalArgumentException(
                    "Imported data has no compatible block entity at " + pos.toShortString());
        }
        try {
            var lookup = player.registryAccess();
            var problems = new ProblemReporter.Collector();
            var data = target.data();
            entity.loadWithComponents(TagValueInput.create(problems, lookup, data.copy()));
            var output = TagValueOutput.createWithContext(problems, lookup);
            entity.saveWithoutMetadata(output);
            if (problems.isEmpty() && data.equals(output.buildResult())) {
                return;
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError failure) {
            // Codec exceptions can contain private values.
        }

        throw new IllegalArgumentException("Imported block entity data could not be preserved at "
                + pos.toShortString());
    }

    static String denied(ServerPlayer player, Edit edit) {
        if (edit.changesBiome() && (!WorkOrigin.canUseAxiom(player, AxiomPermission.TOOL_BIOMEPAINTER)
                || !player.registryAccess().lookupOrThrow(Registries.BIOME)
                        .containsKey(edit.target().biome()))) {
            return "biome not authorized or unavailable";
        }

        if (!mayEdit(player, edit.pos) || edit.target.state() == BlockBuffer.EMPTY_STATE) {
            return "outside build limits";
        }
        var access = SelectionAccess.current(player);
        if (access.hiddenCell(edit.pos)) {
            return "selection access changed";
        }
        for (var area : access.readOnly()) {
            if (area.contains(edit.pos)) {
                return "selection access changed";
            }
        }

        if (edit.onlyBiome() || edit.guard()) {
            return null;
        }
        if (!WorkOrigin.canUseGameMasterBlocks(player) && (edit.target.state().getBlock() instanceof GameMasterBlock
                || edit.before.image().state().getBlock() instanceof GameMasterBlock)) {
            return "restricted block";
        }

        if ((edit.target.data() != null || edit.before.image().data() != null)
                && !WorkOrigin.hasPermission(player, AxiomPermission.BUILD_NBT)) {
            return "block entity not authorized";
        }
        return null;
    }

    private Conflict conflict(ServerPlayer player, LevelChunk chunk, Edit edit, Map<Support, Conflict> supportChecks,
            SelectionAccess access) {
        var denied = denied(player, edit);
        if (denied != null) {
            return new Conflict(Failure.ACCESS_CHANGED, denied);
        }

        var supportFailure = supportConflict(edit.support(), supportChecks, access);
        if (supportFailure != null) {
            return supportFailure;
        }

        int fields = strict || exact || edit.guard() || edit.changesBiome() ? Fields.ALL : Fields.BLOCK;
        try {
            edit.before().image().requireValidEntity(edit.pos);
            if (!edit.before.matchesKnown(chunk, edit.pos, fields)) {
                BlockImage.liveEntity(chunk, edit.pos, chunk.getBlockState(edit.pos));
                return CHANGED;
            }
        } catch (BlockImage.EntityUnavailable failure) {
            return new Conflict(Failure.WORLD_CHANGED, failure.getMessage());
        }

        var issue = entityProblem(edit, strict);
        return issue == null ? null : new Conflict(Failure.INTERRUPTED, issue);
    }

    private Conflict supportConflict(Support support, Map<Support, Conflict> checked, SelectionAccess access) {
        if (support == null) {
            return null;
        }
        if (checked.containsKey(support)) {
            return checked.get(support);
        }
        var pos = support.pos();
        Conflict result;
        if (!mayReadSupport(pos, access)) {
            result = SUPPORT_DENIED;
        } else {
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null || support.projectedState() != null) {
                result = SUPPORT_UNKNOWN;
            } else {
                var actual = ObservedBlock.read(chunk, pos);
                result = actual.image().entityIssue() != null
                        ? SUPPORT_UNKNOWN
                        : support.observed().equals(actual) ? null : SUPPORT_CHANGED;
            }
        }
        checked.put(support, result);
        return result;
    }

    private boolean mayReadSupport(BlockPos pos, SelectionAccess access) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos) && !access.hiddenCell(pos);
    }

    private void fail(Failure cause) {
        if (cause.ordinal() > failure.ordinal()) {
            failure = cause;
        }
    }

    public static @Nullable NativeBatch writer(Object handler) {
        var current = WRITING.get();
        return current != null && current.handler() == handler ? current.batch() : null;
    }

    public @Nullable Edit expectedState(LevelChunk chunk, int x, int y, int z, BlockState target) {
        var edit = pending.get(WRITING.get().cursor().set(x, y, z));
        return edit != null && edit.target.state() == target && edit.before.image().state() != target
                && chunk.getBlockState(edit.pos) == edit.before.image().state()
                && BlockRevisions.unchanged(chunk, edit.pos, edit.before.revision(), Fields.BLOCK) ? edit : null;
    }

    public void wroteState(LevelChunk chunk, Edit edit) {
        if (chunk.getBlockState(edit.pos) == edit.target.state()) {
            written.computeIfAbsent(edit.pos, p -> new Written()).state = BlockRevisions.at(chunk, edit.pos,
                    Fields.STATE);
        }
    }

    public boolean expectsContents(LevelChunk chunk, BlockPos pos) {
        var edit = pending.get(pos);
        if (edit == null || edit.target.data() == null || chunk.getBlockState(pos) != edit.target.state()) {
            return false;
        }
        if (edit.before.image().state() == edit.target.state()) {
            return edit.before.matches(chunk, pos, Fields.BLOCK);
        }
        return ownsState(chunk, pos);
    }

    private boolean ownsState(LevelChunk chunk, BlockPos pos) {
        var applied = written.get(pos);
        return applied != null && applied.state == BlockRevisions.at(chunk, pos, Fields.STATE);
    }

    public void wroteEntity(LevelChunk chunk, BlockPos pos) {
        var applied = written.get(pos);
        if (applied != null && applied.state == BlockRevisions.at(chunk, pos, Fields.STATE)) {
            applied.contents = BlockRevisions.at(chunk, pos, Fields.CONTENTS);
        }
    }

    public void wroteContents(LevelChunk chunk, BlockPos pos) {
        // Axiom loads components directly without going through BlockEntity.setChanged.
        BlockRevisions.contentsChanged(level, pos);
        var applied = written.computeIfAbsent(pos, p -> new Written());
        applied.contents = BlockRevisions.at(chunk, pos, Fields.CONTENTS);
        applied.imported = true;
    }

    private int writtenFields(LevelChunk chunk, Edit edit) {
        int fields = painted && edit.changesBiome() ? Fields.BIOME : 0;
        var applied = written.get(edit.pos);
        if (applied != null) {
            if (applied.state == BlockRevisions.at(chunk, edit.pos, Fields.STATE)) {
                fields |= Fields.STATE;
            }
            if (applied.contents == BlockRevisions.at(chunk, edit.pos, Fields.CONTENTS)) {
                fields |= Fields.CONTENTS;
            }
        }
        return fields;
    }

    @Override
    public void accept(PositionSet candidates) {
        // Finishing the old handler releases its tickets even when this batch was requeued.
        if (awaitingDispatch) {
            return;
        }
        // Axiom includes unchanged positions in this set. Only server readback counts.
        if (!pending.isEmpty()) {
            reject("chunk not processed");
        } else {
            complete();
        }
    }

    private void complete() {
        result.complete(new Result(List.copyOf(changes), Map.copyOf(skipped), failure, conflicts));
    }
}
