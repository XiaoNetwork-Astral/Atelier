package me.bluefunny.atelier.edit;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.collections.PositionSet;
import com.moulberry.axiom.packets.AxiomServerboundSetBuffer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;
import com.moulberry.axiom.world_modification.ServerChunkLoadProvider.ChunkProcessHandler;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/**
 * One server-side edit group, possibly spanning a chunk boundary. Axiom can defer a loaded chunk until a later tick, so
 * authorization and comparisons must run inside its queue immediately before mutation.
 */
public final class NativeBatch implements Consumer<PositionSet> {
    static final String CHANGED_SINCE_READ = "changed since read";
    static final String LINKED_BLOCK_CHANGED = "linked block changed";

    public record Support(BlockPos pos, ObservedBlock observed) {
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
            return changesBiome() && target.sameBlock(before.image());
        }

        boolean guard() {
            return target.matches(before.image()) && BlockLinks.partner(pos, target.state()) != null;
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

    public record Result(List<Change> changes, Map<BlockPos, String> skipped) {
    }

    private final ServerLevel level;
    private final ServerPlayer owner;
    private final BooleanSupplier active;
    private final boolean hasSupports;
    private final Map<BlockPos, Edit> pending = new LinkedHashMap<>();
    private final BlockBuffer buffer = new BlockBuffer();
    private final List<Change> changes = new ArrayList<>();
    private final Map<BlockPos, String> skipped = new LinkedHashMap<>();
    private final CompletableFuture<Result> result = new CompletableFuture<>();

    private final Consumer<Change> verified;
    private boolean strict;

    NativeBatch(ServerPlayer player, List<Edit> edits, BooleanSupplier active, Consumer<Change> verified) {
        this.verified = verified;
        this.level = WorkOrigin.level(player);
        this.owner = player;
        this.active = active;

        var bytes = new ByteArrayOutputStream();
        boolean supported = false;
        for (var edit : edits) {
            var pos = edit.pos;
            if (pending.put(pos, edit) != null) {
                throw new IllegalArgumentException("Expected distinct positions");
            }

            var target = edit.target;
            buffer.set(pos.getX(), pos.getY(), pos.getZ(), target.state());
            if (target.data() != null && !edit.onlyBiome() && !edit.guard()) {
                buffer.putBlockEntity(pos.getX(), pos.getY(), pos.getZ(),
                        CompressedBlockEntity.compress(target.data(), bytes));
            }

            supported |= edit.support != null;
        }
        hasSupports = supported;
    }

    public static CompletableFuture<Result> submit(ServerPlayer player, List<Edit> edits, BooleanSupplier active) {
        return submit(player, edits, active, null, false);
    }

    static CompletableFuture<Result> submit(ServerPlayer player, List<Edit> edits, BooleanSupplier active,
            Consumer<Change> verified, boolean strict) {
        if (edits.isEmpty()) {
            return CompletableFuture.completedFuture(new Result(List.of(), Map.of()));
        }

        var batch = new NativeBatch(player, edits, active, verified);
        batch.strict = strict;
        if (!canBuild(player) || !active.getAsBoolean()) {
            batch.reject("not authorized or stopped");
        } else {
            if (batch.hasSupports) {
                var supportChecks = new HashMap<Support, Boolean>();
                batch.prune(edit -> batch.supportConflict(edit, supportChecks));
            }

            if (batch.pending.isEmpty()) {
                batch.complete();
            } else if (!AxiomServer.consumeDispatchSends(player, batch.buffer.getSectionCount(), 1024)) {
                batch.reject("Axiom dispatch limit");
            } else {
                AxiomServerboundSetBuffer.applyBlockBufferServer(batch.buffer, batch.level, batch, player);
            }
        }

        return batch.result;
    }

    public static boolean canBuild(ServerPlayer player) {
        return AtelierPermission.BUILD.allowed(player) && canEdit(player);
    }

    public static boolean canEdit(ServerPlayer player) {
        return WorldSurvey.canRead(player) && WorkOrigin.canUseAxiom(player, AxiomPermission.BUILD_SECTION);
    }

    public static boolean mayEdit(ServerPlayer player, BlockPos pos) {
        var level = WorkOrigin.level(player);
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)
                && level.mayInteract(player, pos);
    }

    public void reject(String reason) {
        pending.keySet().forEach(pos -> skipped.put(pos, reason));
        pending.clear();
        complete();
    }

    public ChunkProcessHandler guard(ChunkProcessHandler nativeHandler) {
        // Axiom can deliver these chunks on different ticks. Hold the write until the whole
        // group is present, then recheck identity, permissions and observations on this tick.
        return new WorkOrigin.Queued(owner, level) {
            final Map<Long, LevelChunk> ready = new LinkedHashMap<>();
            private TicketType<Long> hold;

            @Override
            public boolean attached() {
                return !pending.isEmpty() && super.attached();
            }

            @Override
            public void processChunk(ServerPlayer player, long now, ChunkPos pos, LevelChunk chunk) {
                if (chunk == null || chunk.getLevel() != level) {
                    reject("chunk unavailable");
                } else if (resolve(player) == null) {
                    reject("owner changed");
                } else {
                    ready.put(pos.toLong(), chunk);
                }
            }

            @Override
            public void beforeWait(ServerPlayer source, long now) {
                var player = resolve(source);
                if (!pending.isEmpty() && (player == null || !canBuild(player) || !active.getAsBoolean())) {
                    reject("owner, permission or action changed");
                }
                // Axiom stops renewing each column when it delivers it. Only a batch that
                // actually crosses ticks needs its own tickets for already delivered chunks.
                if (!ready.isEmpty() && !pending.isEmpty()) {
                    if (hold == null) {
                        hold = TicketType.<Long>create("atelier_nativebatch", Long::compare, 1200);
                    }
                    for (var chunk : ready.values()) {
                        level.getChunkSource().addRegionTicket(hold, chunk.getPos(), 0, chunk.getPos().toLong());
                    }
                }

                nativeHandler.beforeWait(player, now);
            }

            @Override
            public void done(ServerPlayer source, long now) {
                var player = resolve(source);
                try {
                    if (pending.isEmpty()) {
                        return;
                    }
                    if (player == null || !canBuild(player)) {
                        reject("owner or permission changed");
                        return;
                    }

                    for (var chunk : ready.values()) {
                        var pos = chunk.getPos();
                        if (level.getChunkSource().getChunkNow(pos.x, pos.z) != chunk) {
                            reject("chunk unloaded before dispatch");
                            return;
                        }
                    }

                    if (pending.keySet().stream().anyMatch(pos -> !ready.containsKey(ChunkPos.asLong(pos)))) {
                        reject("chunk not processed");
                        return;
                    }
                    if (!active.getAsBoolean()) {
                        reject("stopped");
                        return;
                    }

                    apply(player, ready, () -> ready.values()
                            .forEach(chunk -> nativeHandler.processChunk(player, now, chunk.getPos(), chunk)));
                } finally {
                    try {
                        nativeHandler.done(player, now);
                    } finally {
                        if (hold != null) {
                            for (var chunk : ready.values()) {
                                level.getChunkSource().removeRegionTicket(hold, chunk.getPos(), 0,
                                        chunk.getPos().toLong());
                            }
                        }
                    }
                }
            }
        };
    }

    private void apply(ServerPlayer player, Map<Long, LevelChunk> chunks, Runnable write) {
        var supportChecks = hasSupports ? new HashMap<Support, Boolean>() : null;
        prune(edit -> BlockLinks.complete(edit, pending)
                ? conflict(player, chunks.get(ChunkPos.asLong(edit.pos)), edit, supportChecks)
                : "incomplete linked structure");
        try {
            if (strict && !skipped.isEmpty()) {
                pending.keySet().forEach(pos -> skipped.putIfAbsent(pos, "rewind batch cancelled"));
                pending.clear();
            } else if (!pending.isEmpty()) {
                // Remove placeholder palette entries only once the guarded chunks have arrived.
                for (var edit : pending.values()) {
                    if (edit.onlyBiome() || edit.guard()) {
                        var p = edit.pos();
                        buffer.remove(p.getX(), p.getY(), p.getZ());
                    }
                }

                write.run();
                BiomePatch.apply(player, chunks, pending.values());
            }
        } finally {
            for (var edit : pending.values()) {
                var after = ObservedBlock.read(chunks.get(ChunkPos.asLong(edit.pos)), edit.pos);
                if (!edit.before.image().equals(after.image())) {
                    var change = new Change(edit.pos, edit.before, after, edit.pinned,
                            companion(edit, after, chunks));
                    changes.add(change);
                    if (verified != null && edit.target.matches(after.image())) {
                        verified.accept(change);
                    }
                }

                if (!edit.target.matches(after.image())) {
                    skipped.put(edit.pos, "readback differs");
                }
            }
            pending.clear();
        }
    }

    private ObservedBlock companion(Edit edit, ObservedBlock after, Map<Long, LevelChunk> chunks) {
        var before = edit.before.image();
        if (before.state() != after.image().state() || before.sameBlock(after.image())) {
            return null;
        }
        var pos = BlockLinks.partner(edit.pos, before.state());
        var other = pos == null ? null : pending.get(pos);
        if (other == null || !other.guard()) {
            return null;
        }
        var current = ObservedBlock.read(chunks.get(ChunkPos.asLong(pos)), pos);
        return other.before.equals(current) ? current : null;
    }

    private void prune(Function<Edit, String> conflict) {
        int previous = skipped.size();
        for (var edit : pending.values()) {
            var reason = conflict.apply(edit);
            if (reason != null) {
                skipped.put(edit.pos, reason);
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
                BlockLinks.visit(edit, p -> pending.containsKey(p) && !pending.get(p).onlyBiome(), reject);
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
        return denied(player, edit) == null && BlockLinks.complete(edit, group);
    }

    static String denied(ServerPlayer player, Edit edit) {
        if (edit.changesBiome() && (!WorkOrigin.canUseAxiom(player, AxiomPermission.TOOL_BIOMEPAINTER)
                || !player.registryAccess().registryOrThrow(Registries.BIOME)
                        .containsKey(edit.target().biome()))) {
            return "biome not authorized or unavailable";
        }

        if (edit.before.image().state().hasBlockEntity() && edit.before.image().data() == null) {
            return "missing block entity";
        }
        if (!mayEdit(player, edit.pos) || edit.target.state() == BlockBuffer.EMPTY_STATE) {
            return "outside build limits";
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

    private String conflict(ServerPlayer player, LevelChunk chunk, Edit edit, Map<Support, Boolean> supportChecks) {
        var denied = denied(player, edit);
        if (denied != null) {
            return denied;
        }

        var supportFailure = supportConflict(edit, supportChecks);
        if (supportFailure != null) {
            return supportFailure;
        }
        return edit.before.equals(ObservedBlock.read(chunk, edit.pos)) ? null : CHANGED_SINCE_READ;
    }

    private String supportConflict(Edit edit, Map<Support, Boolean> checked) {
        if (edit.support == null) {
            return null;
        }
        boolean unchanged = checked.computeIfAbsent(edit.support, support -> {
            var pos = support.pos();
            if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                return false;
            }

            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            return chunk != null && support.observed().equals(ObservedBlock.read(chunk, pos));
        });
        return unchanged ? null : "terrain support changed since read";
    }

    @Override
    public void accept(PositionSet candidates) {
        // Axiom includes unchanged positions in this set. Only server readback counts.
        if (!pending.isEmpty()) {
            reject("chunk not processed");
        } else {
            complete();
        }
    }

    private void complete() {
        result.complete(new Result(List.copyOf(changes), Map.copyOf(skipped)));
    }
}
