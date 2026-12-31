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
import java.util.function.Predicate;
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
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;

/** A short-lived view of authorized chunks, used only on the server thread. */
public final class WorldSurvey {
    public static final class ChunkQueueFull extends IllegalStateException {
        private ChunkQueueFull() {
            super("Axiom chunk queue is full");
        }
    }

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
        return readDecision(player) == Decision.ALLOWED;
    }

    public static Decision readDecision(ServerPlayer player) {
        var use = Atelier.useDecision(player);
        return use == Decision.DENIED ? use : use.and(AtelierPermission.READ.decision(player));
    }

    public static boolean canRequestChunks(ServerPlayer player) {
        return chunkRequestDecision(player) == Decision.ALLOWED;
    }

    public static Decision chunkRequestDecision(ServerPlayer player) {
        var read = readDecision(player);
        return read == Decision.DENIED
                ? read
                : read.and(WorkOrigin.axiomDecision(player, AxiomPermission.CHUNK_REQUEST));
    }

    public static String readDenial(ServerPlayer player) {
        var use = Atelier.useDecision(player);
        if (use != Decision.ALLOWED) {
            if (AtelierPermission.USE.decision(player) == Decision.DENIED) {
                return "Atelier permission atelier.use is required";
            }
            if (use == Decision.UNAVAILABLE) {
                return "Could not verify Atelier or Axiom use permission";
            }
            if (!WorkOrigin.hasPermission(player, AxiomPermission.USE)) {
                return "Axiom USE permission is required";
            }
            return "Activate Axiom in the work world before reading";
        }
        return switch (AtelierPermission.READ.decision(player)) {
            case ALLOWED -> null;
            case DENIED -> "Atelier permission atelier.read is required";
            case UNAVAILABLE -> "Could not verify Atelier permission atelier.read";
        };
    }

    public static void requireRead(ServerPlayer player) {
        var denial = readDenial(player);
        if (denial != null) {
            throw new IllegalArgumentException(denial);
        }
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
        var walk = mode.equals("walk") ? Walkability.scope(player, args) : null;
        var bounds = walk == null ? Values.box(args) : walk.bounds();
        boolean load = Values.flag(args, "load", true);
        boolean match = mode.equals("match");
        int step = match ? 1 : Values.integer(args, "step", 1, 1, Survey.MAX_STEP);
        var result = measure(player, bounds, mode, step, load, args, observed, match, projection);
        return walk == null ? result : result.thenApply(walk::describe);
    }

    private static CompletableFuture<JsonObject> measure(ServerPlayer player, BlockBox bounds, String mode, int step,
            boolean load, JsonObject args, BiConsumer<WorldSurvey, Long2ObjectMap<BitSet>> observed, boolean match,
            Map<BlockPos, BlockState> projection) {
        boolean worldMode = switch (mode) {
            case "summary", "map", "heightmap", "clearance", "corridor", "terrain", "connectivity", "cavities",
                    "walk" ->
                true;
            case "match" -> match;
            default -> false;
        };
        if (!worldMode) {
            var error = Values.error("invalid_mode");
            error.addProperty("message", "World survey mode must be summary, map, heightmap, clearance, corridor, "
                    + "terrain, connectivity, cavities, walk, or match.");
            return CompletableFuture.completedFuture(error);
        }

        var page = Survey.mapPage(bounds, mode, step, args);
        if (page != null) {
            checkRegion(player, bounds);
        }
        var area = page == null ? bounds : page.bounds();
        var size = new Dimensions(area);
        var sampling = Survey.sampling(area, size, mode, step);
        var sizeError = Survey.checkSize(area, size, mode, step, sampling);
        if (sizeError != null) {
            if (!inBounds(WorkOrigin.level(player), bounds.min())
                    || !inBounds(WorkOrigin.level(player), bounds.max())) {
                sizeError.remove("suggestedFirstPart");
            }

            return CompletableFuture.completedFuture(sizeError);
        }
        String spec = match ? Values.required(args, "block") : null;
        var target = match ? BuildMaterials.blockMatch(WorkOrigin.level(player), spec) : null;
        return read(player, area, load, sampling).thenApply(view -> {
            view.withProjection(projection);
            var cells = observed == null ? null : new Long2ObjectOpenHashMap<BitSet>();
            Consumer<BlockPos> known = observed == null
                    ? null
                    : pos -> {
                        if (!projection.containsKey(pos)) {
                            cells.computeIfAbsent(SectionPos.asLong(pos), key -> new BitSet())
                                    .set(SectionPos.sectionRelativePos(pos));
                        }
                    };

            JsonObject result;
            if (target != null) {
                var count = new MatchCount(spec, target);
                count.add(area, Survey.observing(view::state, known));
                long volume = size.x() * size.y() * size.z();
                result = Survey.finish(count.report(volume), area, size, null, volume);
            } else {
                result = Survey.measure(area, size, mode, sampling, view::state, args, known);
            }
            if (page != null) {
                result = page.finish(result);
            }
            if (observed != null && !result.has("error")) {
                observed.accept(view, cells);
            }

            return result;
        });
    }

    static final class MatchCount {
        private static final int MAX_SAMPLES = 32;
        private final String spec;
        private final Predicate<BlockState> target;
        private final JsonArray samples = new JsonArray();
        private long matched;
        private long unknown;
        private long different;
        private int sampleCharacters = 2;
        private boolean samplesFull;

        MatchCount(String spec, Predicate<BlockState> target) {
            this.spec = spec;
            this.target = target;
        }

        void add(BlockBox bounds, Function<BlockPos, BlockState> read) {
            for (var pos : bounds) {
                var actual = read.apply(pos);
                if (actual == null) {
                    unknown++;
                } else if (target.test(actual)) {
                    matched++;
                } else {
                    different++;
                    if (!samplesFull && samples.size() < MAX_SAMPLES) {
                        var cell = new JsonObject();
                        cell.add("at", Values.point(pos));
                        cell.addProperty("block", BlockStateParser.serialize(actual));
                        int added = cell.toString().length() + (samples.isEmpty() ? 0 : 1);
                        samplesFull = added > Survey.MAX_RESPONSE_CHARS - sampleCharacters;
                        if (!samplesFull) {
                            samples.add(cell);
                            sampleCharacters += added;
                        }
                    }
                }
            }
        }

        JsonObject report(long volume) {
            var result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("mode", "match");
            result.addProperty("block", spec);
            result.addProperty("matched", matched);
            result.addProperty("unknown", unknown);
            result.addProperty("different", different);
            result.addProperty("samplingRate", 1.0);
            Survey.addVolume(result, volume, matched + different, unknown);
            result.add("differences", samples);
            result.addProperty("differencesTruncated", different > samples.size());
            return result;
        }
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
        requireRead(player);
        var level = WorkOrigin.level(player);
        checkBounds(level, bounds);
        var access = SelectionAccess.current(player);
        var chunks = new LongOpenHashSet();
        for (var part : parts) {
            for (var pos : part) {
                access.checkRead(pos);
                chunks.add(ChunkPos.pack(pos));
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
            var pos = ChunkPos.unpack(iterator.nextLong());
            var chunk = cache.getChunkNow(pos.x(), pos.z());
            if (chunk == null) {
                missing.add(pos.pack());
            } else {
                view.chunks.put(pos.pack(), chunk);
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
                    long column = ChunkPos.pack(cell);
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
        var request = chunkRequestDecision(player);
        if (request != Decision.ALLOWED) {
            requireRead(player);
            throw new IllegalStateException(request == Decision.UNAVAILABLE
                    ? "Could not verify Axiom CHUNK_REQUEST permission"
                    : "Axiom CHUNK_REQUEST permission is required to load missing chunks");
        }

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
        requireRead(player);
        checkBounds(WorkOrigin.level(player), bounds);
        SelectionAccess.current(player).checkRead(bounds);
    }

    private static void checkBounds(ServerLevel level, BlockBox bounds) {
        if (!inBounds(level, bounds.min()) || !inBounds(level, bounds.max())) {
            throw new IllegalArgumentException("Requested region exceeds the world border or build height");
        }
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

            positions = ChunkPos.rangeClosed(ChunkPos.containing(bounds.min()), ChunkPos.containing(bounds.max()));
        } else {
            positions = sampling.chunkXs().stream()
                    .flatMap(x -> sampling.chunkZs().stream().map(z -> new ChunkPos(x, z)));
        }

        var view = new WorldSurvey(player);
        var missing = new LongArrayList();
        positions.forEach(pos -> {
            var chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
            if (chunk != null) {
                view.chunks.put(pos.pack(), chunk);
            } else if (requestMissing) {
                missing.add(pos.pack());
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
        if (WorkOrigin.level(player) != level || !canRequestChunks(player)) {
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
                        view.chunks.put(pos.pack(), chunk);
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
                        if (cache.getChunkNow(pos.x(), pos.z()) == chunk) {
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
                    if (resolve(source) == null || !canRequestChunks(player)) {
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
            result.completeExceptionally(new ChunkQueueFull());
        }
        return result;
    }

    private static final class Retention {
        private final WorldSurvey view;
        private final BooleanSupplier cancelled;
        private final long deadline;
        // TicketStorage matches the type by identity, so overlapping requests can release their own tickets.
        private final TicketType ticket = new TicketType(MAX_WAIT_TICKS, TicketType.FLAG_LOADING);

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
            view.level.getChunkSource().addTicketWithRadius(ticket, chunk.getPos(), 0);
        }

        void release(LevelChunk chunk) {
            view.level.getChunkSource().removeTicketWithRadius(ticket, chunk.getPos(), 0);
        }

        void release() {
            view.chunks.values().forEach(this::release);
        }
    }

    public static boolean inBounds(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos);
    }

    /** Optional observations neither request chunks nor grant a survey receipt. */
    public static LevelChunk readableLoadedChunk(ServerLevel level, SelectionAccess access, BlockPos pos) {
        return access.hiddenCell(pos) || !inBounds(level, pos)
                ? null
                : level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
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
            if (cache.getChunkNow(column.x(), column.z()) != chunk) {
                return false;
            }
        }
        return true;
    }

    public LevelChunk chunk(BlockPos pos) {
        SelectionAccess.current(viewer).checkRead(pos);
        return inBounds(level, pos) ? chunks.get(ChunkPos.pack(pos)) : null;
    }
}
