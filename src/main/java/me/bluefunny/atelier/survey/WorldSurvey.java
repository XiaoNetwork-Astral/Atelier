package me.bluefunny.atelier.survey;

import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.hooks.ServerLevelExt;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;

/** A short-lived view of authorized chunks, used only on the server thread. */
public final class WorldSurvey {
    static final int MAX_CHUNKS = 64;
    private static final int MAX_BUILD_CHUNKS = 256;
    private static final int MAX_WAIT_TICKS = 1200;

    record Dimensions(long x, long y, long z) {
        Dimensions(BlockBox bounds) {
            this((long) bounds.max().getX() - bounds.min().getX() + 1,
                    (long) bounds.max().getY() - bounds.min().getY() + 1,
                    (long) bounds.max().getZ() - bounds.min().getZ() + 1);
        }

        boolean exceeds(int limit) {
            return x > limit / y / z;
        }
    }

    private final ServerLevel level;
    private final Map<Long, LevelChunk> chunks = new HashMap<>();

    private final ServerPlayer viewer;
    private Map<BlockPos, BlockState> projection = Map.of();
    private BiConsumer<LevelChunk, BlockPos> inspection;

    public WorldSurvey inspect(BiConsumer<LevelChunk, BlockPos> observer) {
        inspection = observer;
        return this;
    }

    public interface PlannedEdits {
        NativeBatch.Edit find(BlockPos pos);

        boolean requiresNbt(BlockPos pos);
    }

    public boolean plannedNbt(BlockPos pos) {
        return projection instanceof PlannedEdits edits && edits.requiresNbt(pos);
    }

    public NativeBatch.Edit planned(BlockPos pos) {
        return projection instanceof PlannedEdits edits ? edits.find(pos) : null;
    }

    /** Apply only to read results. Chunk permissions and revision checks always use live blocks. */
    public WorldSurvey withProjection(Map<BlockPos, BlockState> states) {
        projection = states;
        return this;
    }

    private WorldSurvey(ServerPlayer player) {
        this.level = WorkOrigin.level(player);
        this.viewer = player;
    }

    public static boolean canRead(ServerPlayer player) {
        return Atelier.canUse(player) && AtelierPermission.READ.allowed(player)
                && WorkOrigin.canUseAxiom(player, AxiomPermission.CHUNK_REQUEST);
    }

    public static CompletableFuture<JsonObject> measure(ServerPlayer player, JsonObject args) {
        return measure(player, args, null);
    }

    public static CompletableFuture<JsonObject> measure(ServerPlayer player, JsonObject args,
            BiConsumer<WorldSurvey, Long2ObjectMap<BitSet>> observed) {
        return measure(player, args, observed, Map.of());
    }

    public static CompletableFuture<JsonObject> measure(ServerPlayer player, JsonObject args,
            BiConsumer<WorldSurvey, Long2ObjectMap<BitSet>> observed, Map<BlockPos, BlockState> projection) {
        String mode = Values.text(args, "mode", "summary");
        var bounds = mode.equals("walk") ? Walkability.bounds(WorkOrigin.level(player), args) : Values.box(args);
        boolean load = Values.flag(args, "load", true);
        boolean match = mode.equals("match");
        int step = match ? 1 : Values.integer(args, "step", 1, 1, Survey.MAX_STEP);
        return measure(player, bounds, mode, step, load, args, observed, match, projection);
    }

    private static CompletableFuture<JsonObject> measure(ServerPlayer player, BlockBox bounds, String mode, int step,
            boolean load, JsonObject args, BiConsumer<WorldSurvey, Long2ObjectMap<BitSet>> observed, boolean match,
            Map<BlockPos, BlockState> projection) {
        var size = new Dimensions(bounds);
        var sampling = Survey.sampling(bounds, size, mode, step);
        var sizeError = Survey.checkSize(bounds, size, mode, step, sampling);
        if (sizeError != null) {
            if (!inBounds(WorkOrigin.level(player), bounds.min())
                    || !inBounds(WorkOrigin.level(player), bounds.max())) {
                sizeError.remove("suggestedFirstPart");
            }

            return CompletableFuture.completedFuture(sizeError);
        }
        String spec = match ? Values.required(args, "block") : null;
        var target = match ? Values.state(WorkOrigin.level(player), spec) : null;
        return read(player, bounds, load, sampling).thenApply(view -> {
            view.withProjection(projection);
            var cells = new Long2ObjectOpenHashMap<BitSet>();
            Consumer<BlockPos> known = observed == null
                    ? null
                    : pos -> {
                        if (!projection.containsKey(pos)) {
                            cells.computeIfAbsent(SectionPos.asLong(pos), key -> new BitSet())
                                    .set(SectionPos.sectionRelativePos(pos));
                        }
                    };

            var result = match
                    ? match(bounds, spec, target, Survey.observing(view::state, known))
                    : Survey.measure(bounds, size, mode, sampling, view::state, args, known);
            if (observed != null && !result.has("error")) {
                observed.accept(view, cells);
            }

            return result;
        });
    }

    static JsonObject match(BlockBox bounds, String spec, BlockState target,
            Function<BlockPos, BlockState> read) {
        var result = new JsonObject();
        var samples = new JsonArray();
        boolean exact = spec.contains("[");
        int matched = 0;
        int unknown = 0;
        int different = 0;

        for (var pos : bounds) {
            var actual = read.apply(pos);
            if (actual == null) {
                unknown++;
            } else if (exact ? actual == target : actual.is(target.getBlock())) {
                matched++;
            } else {
                different++;
                if (samples.size() < 32) {
                    var cell = new JsonObject();
                    cell.add("at", Values.point(pos));
                    cell.addProperty("block", BlockStateParser.serialize(actual));
                    samples.add(cell);
                }
            }
        }

        result.addProperty("ok", true);
        result.addProperty("block", spec);
        result.addProperty("matched", matched);
        result.addProperty("unknown", unknown);
        result.addProperty("different", different);
        result.add("differences", samples);
        return result;
    }

    public static CompletableFuture<JsonObject> measure(ServerPlayer player, BlockBox bounds, String mode, int step,
            boolean requestMissing) {
        return measure(player, bounds, mode, step, requestMissing, new JsonObject(), null, false, Map.of());
    }

    public static void validateVolume(BlockBox bounds, int limit) {
        var size = new Dimensions(bounds);
        if (size.exceeds(limit)) {
            throw new IllegalArgumentException("Requested size " + size.x() + " x " + size.y() + " x " + size.z()
                    + " (XYZ, inclusive). Narrow or split the region into parts of at most " + limit + " blocks.");
        }
    }

    // Large paths can cross many chunks while leaving most of their bounding box untouched.
    @SafeVarargs
    public static CompletableFuture<WorldSurvey> readForBuild(ServerPlayer player, BlockBox bounds,
            BooleanSupplier cancelled, Collection<BlockPos>... parts) {
        return readWindow(player, bounds, cancelled, null, parts);
    }

    @SafeVarargs
    public static CompletableFuture<WorldSurvey> readWindow(ServerPlayer player, BlockBox bounds,
            BooleanSupplier cancelled, Supplier<List<BlockPos>> upcoming,
            Collection<BlockPos>... parts) {
        var level = WorkOrigin.level(player);
        if (!canRead(player) || !inBounds(level, bounds.min()) || !inBounds(level, bounds.max())) {
            throw new IllegalArgumentException("Check the requested bounds and Axiom chunk permissions");
        }

        var access = SelectionAccess.current(player);
        var chunks = new LongOpenHashSet();
        for (var part : parts) {
            for (var pos : part) {
                access.checkRead(pos);
                chunks.add(ChunkPos.asLong(pos));
                if (chunks.size() > MAX_BUILD_CHUNKS) {
                    throw new IllegalArgumentException("Use options.tile to work in sections of at most 256 chunks");
                }
            }
        }

        var view = new WorldSurvey(player);
        var missing = new LongArrayList();
        var cache = level.getChunkSource();
        var iterator = chunks.iterator();
        while (iterator.hasNext()) {
            var pos = new ChunkPos(iterator.nextLong());
            var chunk = cache.getChunkNow(pos.x, pos.z);
            if (chunk == null) {
                missing.add(pos.toLong());
            } else {
                view.chunks.put(pos.toLong(), chunk);
            }
        }

        if (missing.isEmpty()) {
            return CompletableFuture.completedFuture(view);
        }

        // Fill unused space in a native request with upcoming columns. They confer no read receipts.
        if (upcoming != null && missing.size() < MAX_CHUNKS) {
            for (var pos : upcoming.get()) {
                if (missing.size() >= MAX_CHUNKS) {
                    break;
                }

                for (int i = 0; i < 5 && missing.size() < MAX_CHUNKS; i++) {
                    var cell = switch (i) {
                        case 1 -> pos.west(16);
                        case 2 -> pos.east(16);
                        case 3 -> pos.north(16);
                        case 4 -> pos.south(16);
                        default -> pos;
                    };

                    if (access.hiddenCell(cell) || !inBounds(level, cell)) {
                        continue;
                    }
                    long column = ChunkPos.asLong(cell);
                    if (chunks.add(column) && cache.getChunkNow(cell.getX() >> 4, cell.getZ() >> 4) == null) {
                        missing.add(column);
                    }
                }
            }
        }

        return loadWindow(player, view, missing, cancelled);
    }

    private static CompletableFuture<WorldSurvey> loadWindow(ServerPlayer player, WorldSurvey view,
            LongArrayList missing, BooleanSupplier cancelled) {
        // A precise reread may mix nearby, already-loaded columns with remote ones.
        // Hold both until the last delivery, including when earlier native work is queued.
        var retention = new Retention(view, cancelled);
        var loading = CompletableFuture.completedFuture(view);
        try {
            retention.check();
            view.chunks.values().forEach(retention::keep);
            for (int start = 0; start < missing.size(); start += MAX_CHUNKS) {
                var batch = missing.subList(start, Math.min(start + MAX_CHUNKS, missing.size()));
                loading = loading.thenCompose(data -> load(player, data, batch, retention));
            }
        } catch (RuntimeException failure) {
            loading = CompletableFuture.failedFuture(failure);
        }

        var ready = new CompletableFuture<WorldSurvey>();
        loading.whenComplete((data, failure) -> {
            try {
                if (failure == null) {
                    // Run dependent server-thread observations before removing the tickets.
                    ready.complete(data);
                } else {
                    ready.completeExceptionally(failure);
                }
            } finally {
                retention.release();
            }
        });
        return ready;
    }

    public static CompletableFuture<WorldSurvey> read(ServerPlayer player, BlockBox bounds, boolean requestMissing) {
        return read(player, bounds, requestMissing, null);
    }

    static boolean exceedsChunkLimit(BlockBox bounds) {
        long x = (bounds.max().getX() >> 4) - (bounds.min().getX() >> 4) + 1L;
        long z = (bounds.max().getZ() >> 4) - (bounds.min().getZ() >> 4) + 1L;
        return x * z > MAX_CHUNKS;
    }

    public static void checkRegion(ServerPlayer player, BlockBox bounds) {
        if (!canRead(player)) {
            throw new IllegalArgumentException("Axiom chunk access is unavailable for this player");
        }

        var level = WorkOrigin.level(player);
        if (!inBounds(level, bounds.min()) || !inBounds(level, bounds.max())) {
            throw new IllegalArgumentException("Requested region exceeds the world border or build height");
        }
        SelectionAccess.current(player).checkRead(bounds);
    }

    public static boolean fitsWindow(BlockBox bounds, int blocks) {
        return !new Dimensions(bounds).exceeds(blocks) && !exceedsChunkLimit(bounds);
    }

    private static CompletableFuture<WorldSurvey> read(ServerPlayer player, BlockBox bounds, boolean requestMissing,
            Survey.Sampling sampling) {
        return read(player, bounds, requestMissing, sampling, () -> false);
    }

    public static CompletableFuture<WorldSurvey> readPage(ServerPlayer player, BlockBox bounds,
            BooleanSupplier cancelled) {
        return read(player, bounds, true, null, cancelled);
    }

    static CompletableFuture<WorldSurvey> read(ServerPlayer player, BlockBox bounds, boolean requestMissing,
            Survey.Sampling sampling, BooleanSupplier cancelled) {
        checkRegion(player, bounds);
        var level = WorkOrigin.level(player);
        Stream<ChunkPos> positions;
        if (sampling == null) {
            if (exceedsChunkLimit(bounds)) {
                throw new IllegalArgumentException(
                        "Split this view into regions covering at most " + MAX_CHUNKS + " chunks");
            }

            positions = ChunkPos.rangeClosed(new ChunkPos(bounds.min()), new ChunkPos(bounds.max()));
        } else {
            positions = sampling.chunkXs().stream()
                    .flatMap(x -> sampling.chunkZs().stream().map(z -> new ChunkPos(x, z)));
        }

        var view = new WorldSurvey(player);
        var missing = new LongArrayList();
        positions.forEach(pos -> {
            var chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk != null) {
                view.chunks.put(pos.toLong(), chunk);
            } else if (requestMissing) {
                missing.add(pos.toLong());
            }
        });

        if (missing.isEmpty()) {
            return CompletableFuture.completedFuture(view);
        }

        return loadWindow(player, view, missing, cancelled);
    }

    private static CompletableFuture<WorldSurvey> load(ServerPlayer player, WorldSurvey view, LongCollection missing,
            Retention retention) {
        var level = view.level;
        if (WorkOrigin.level(player) != level || !canRead(player)) {
            throw new IllegalStateException("Player, world or chunk permission changed");
        }

        retention.check();
        var result = new CompletableFuture<WorldSurvey>();
        var provider = ((ServerLevelExt) level).axiom$getChunkLoadProvider();
        // A level-local lookup cannot see a visitor. Validate the original player on every delivery.
        boolean accepted = provider.request(player.getUUID(), false, missing, new WorkOrigin.Queued(player, level) {
            @Override
            public boolean attached() {
                return !result.isDone() && super.attached();
            }

            @Override
            public void processChunk(ServerPlayer source, long now, ChunkPos pos, LevelChunk chunk) {
                if (chunk != null && chunk.getLevel() == level) {
                    receive(source, () -> {
                        view.chunks.put(pos.toLong(), chunk);
                        retention.keep(chunk);
                    });
                }
            }

            @Override
            public void beforeWait(ServerPlayer source, long now) {
                receive(source, null);
            }

            @Override
            public void done(ServerPlayer source, long now) {
                receive(source, () -> {
                    // Even a forced unload must never grant a read receipt for a detached chunk.
                    var cache = level.getChunkSource();
                    view.chunks.values().removeIf(chunk -> {
                        var pos = chunk.getPos();
                        if (cache.getChunkNow(pos.x, pos.z) == chunk) {
                            return false;
                        }

                        retention.release(chunk);
                        return true;
                    });
                    result.complete(view);
                });
            }

            private void receive(ServerPlayer source, Runnable callback) {
                // Completion runs all dependent worksite continuations, including approval and verification.
                if (!level.getServer().isSameThread()) {
                    level.getServer().execute(() -> receive(source, callback));
                    return;
                }
                if (result.isDone()) {
                    return;
                }

                try {
                    if (resolve(source) == null || !canRead(player)) {
                        throw new IllegalStateException("Player, world or chunk permission changed");
                    }
                    retention.check();
                    if (callback != null) {
                        callback.run();
                    }
                } catch (RuntimeException failure) {
                    result.completeExceptionally(failure);
                }
            }
        });

        if (!accepted) {
            result.completeExceptionally(new IllegalStateException("Axiom chunk queue is full"));
        }
        return result;
    }

    private static final class Retention {
        private final WorldSurvey view;
        private final BooleanSupplier cancelled;
        private final long deadline;
        // TicketStorage matches the type by identity, so overlapping requests can release their own tickets.
        private final TicketType<Long> ticket = TicketType.<Long>create("atelier_worldsurvey", Long::compare,
                MAX_WAIT_TICKS);

        Retention(WorldSurvey view, BooleanSupplier cancelled) {
            this.view = view;
            this.cancelled = cancelled;
            this.deadline = view.level.getGameTime() + MAX_WAIT_TICKS;
        }

        void check() {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Stopped before preparation");
            }
            if (view.level.getGameTime() >= deadline) {
                throw new IllegalStateException("Chunk preparation timed out. Retry the affected area.");
            }
        }

        void keep(LevelChunk chunk) {
            view.level.getChunkSource().addRegionTicket(ticket, chunk.getPos(), 0, chunk.getPos().toLong());
        }

        void release(LevelChunk chunk) {
            view.level.getChunkSource().removeRegionTicket(ticket, chunk.getPos(), 0, chunk.getPos().toLong());
        }

        void release() {
            view.chunks.values().forEach(this::release);
        }
    }

    public static boolean inBounds(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos);
    }

    public BlockState state(BlockPos pos) {
        var chunk = chunk(pos);
        if (chunk == null) {
            return null;
        }

        if (inspection != null) {
            inspection.accept(chunk, pos);
        }
        var proposed = projection.get(pos);
        return proposed != null ? proposed : chunk.getBlockState(pos);
    }

    /** A walk can resume on another tick, after the window's chunk tickets have been released. */
    public boolean currentChunks() {
        var cache = level.getChunkSource();
        for (var chunk : chunks.values()) {
            var column = chunk.getPos();
            if (cache.getChunkNow(column.x, column.z) != chunk) {
                return false;
            }
        }
        return true;
    }

    public LevelChunk chunk(BlockPos pos) {
        SelectionAccess.current(viewer).checkRead(pos);
        return inBounds(level, pos) ? chunks.get(ChunkPos.asLong(pos)) : null;
    }
}
