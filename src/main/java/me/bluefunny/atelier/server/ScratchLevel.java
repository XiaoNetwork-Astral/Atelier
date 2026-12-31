package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.progress.ChunkProgressListener;
import net.minecraft.util.ProgressListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLayerInfo;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;

import me.bluefunny.atelier.mixin.ScratchServerAccess;
import me.bluefunny.atelier.network.AtelierPackets;

/** A disposable, owner-scoped level. Never open a storage root from an earlier run. */
final class ScratchLevel extends ServerLevel {
    private static final ChunkProgressListener SILENT = new ChunkProgressListener() {
        public void updateSpawnPos(ChunkPos pos) {
        }

        public void onStatusChange(ChunkPos pos, ChunkStatus status) {
        }

        public void start() {
        }

        public void stop() {
        }
    };

    // Region workers use this set off-thread. Keep entries alive until the workers are closed.
    static final Set<ResourceKey<Level>> DISPOSABLE = ConcurrentHashMap.newKeySet();
    final Path directory;
    private final ScratchDisk disk;
    private int exceededMiB;
    private boolean warned;
    private boolean warnedMeasurement;
    private final LevelStorageAccess storage;
    private boolean registered;
    private boolean disposed;
    private String failure;
    private final Set<String> notified = new HashSet<>();
    final UUID owner;
    int idleSince = -1;
    private final ScratchPlots plots = new ScratchPlots();

    BlockPos allocate(BlockBox box, int sourceMinY) {
        return plots.allocate(box, sourceMinY, getMinBuildHeight(), getHeight());
    }

    static ScratchLevel create(MinecraftServer server, UUID owner, Path temporaryDirectory) {
        Path root = null;
        LevelStorageAccess storage = null;
        var key = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.fromNamespaceAndPath("atelier", "scratch/" + UUID.randomUUID()));
        DISPOSABLE.add(key);
        try {
            var biome = server.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.THE_VOID);
            var settings = new FlatLevelGeneratorSettings(Optional.of(HolderSet.direct(List.of())), biome, List.of());
            settings.getLayersInfo().add(new FlatLayerInfo(1, Blocks.AIR));
            settings.updateLayers();
            // One owner can keep drafts from several work dimensions in the same temporary level.
            var tallest = server.overworld();
            for (var level : server.getAllLevels()) {
                if (level.getHeight() > tallest.getHeight() && !ScratchSpace.isScratch(level.dimension())) {
                    tallest = level;
                }
            }
            var stem = new LevelStem(tallest.dimensionTypeRegistration(), new FlatLevelSource(settings));
            root = Files.createTempDirectory(temporaryDirectory, "atelier-trial-");
            storage = LevelStorageSource.createDefault(root).createAccess("void");
            return new ScratchLevel(server, key, storage, stem, root, owner);
        } catch (IOException | RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            DISPOSABLE.remove(key);
            discard(root, storage);
            throw new Unavailable(ex);
        }
    }

    private ScratchLevel(MinecraftServer server, ResourceKey<Level> key, LevelStorageAccess storage, LevelStem stem,
            Path root, UUID owner) {
        super(server, ((ScratchServerAccess) server).atelier$executor(), storage,
                new DerivedLevelData(server.getWorldData(), server.getWorldData().overworldData()), key,
                stem, SILENT, false, 0L, List.of(), false, null);
        this.owner = owner;
        this.directory = root;
        disk = new ScratchDisk(root, ForkJoinPool.commonPool());
        this.storage = storage;
        noSave = true;
        getChunkSource().setViewDistance(3);
    }

    // Mutate the vanilla collection only at server tick boundaries.
    void register() {
        if (registered || disposed || failed()) {
            return;
        }
        if (((ScratchServerAccess) getServer()).atelier$levels().putIfAbsent(dimension(), this) != null) {
            throw new IllegalStateException("Scratch dimension collision");
        }

        registered = true;
    }

    enum OpenFailure {
        STORAGE,
        WORLD
    }

    static final class Unavailable extends IllegalStateException {
        final OpenFailure kind;

        Unavailable(Throwable cause) {
            super("Could not create private scratch level (" + cause.getClass().getSimpleName() + ")");
            // Keep the classification, not the exception that can expose a private storage path.
            kind = cause instanceof IOException ? OpenFailure.STORAGE : OpenFailure.WORLD;
        }
    }

    static final class Reset extends IllegalStateException {
        private final Set<String> notified;
        private final int diskMiB;

        Reset(ScratchLevel world) {
            super("Scratch level reset after " + world.failure());
            // All jobs in this dimension share a notification record. Do not retain the closed world.
            notified = world.notified;
            diskMiB = world.exceededMiB;
        }

        void notifyLead(ServerPlayer player, String session) {
            if (notified.add(session)) {
                sendFailure(player, session, "scratchReset", diskMiB);
            }
        }
    }

    static void sendFailure(ServerPlayer player, String session, String eventType, int diskMiB) {
        if (player == null || session.isBlank() || !ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            return;
        }

        var event = new JsonObject();
        event.addProperty("agent", "scratch@" + session);
        event.addProperty(eventType, true);
        event.addProperty("diskMiB", diskMiB);
        ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
    }

    void fault(String phase, Throwable cause) {
        if (failure == null) {
            failure = phase + " (" + cause.getClass().getSimpleName() + ")";
        }
    }

    void checkDisk(int tick, int limitMiB) {
        if (failed() || disposed) {
            return;
        }
        if (disk.exceeded(tick, limitMiB)) {
            exceededMiB = limitMiB;
            failure = "temporary storage exceeded " + limitMiB + " MiB (measured at least "
                    + disk.measurement().usedBytes() + " bytes)";
        }

        if (disk.error() == null) {
            warnedMeasurement = false;
        } else if (!warnedMeasurement) {
            var player = getServer().getPlayerList().getPlayer(owner);
            if (player != null) {
                warnedMeasurement = true;
                player.sendSystemMessage(Component.translatable(
                        "atelier.scratch.diskMeasurement", disk.error(), ScratchDisk.MAX_RETRIES)
                        .withStyle(ChatFormatting.GOLD));
            }
        }
    }

    String diskPause() {
        return disk.pause();
    }

    boolean diskRetryExhausted() {
        return disk.retryExhausted();
    }

    void retryDisk() {
        disk.retry();
    }

    boolean diskExceeded() {
        return exceededMiB > 0;
    }

    void describeDisk(JsonObject status) {
        if (disk.limitMiB() > 0) {
            status.addProperty("diskMiB", disk.limitMiB());
        }
        var measurement = disk.measurement();
        if (measurement != null) {
            status.addProperty("diskUsedBytes", measurement.usedBytes());
            status.addProperty("diskUsageAtLeast", measurement.exceeded());
        }
        if (diskPause() != null) {
            status.addProperty("diskPause", diskPause());
        }
    }

    void warnOwner() {
        var player = getServer().getPlayerList().getPlayer(owner);
        if (diskExceeded() && !warned && player != null) {
            warned = true;
            player.sendSystemMessage(Component.translatable(
                    "atelier.scratch.diskQuotaExceeded", exceededMiB, disk.measurement().usedBytes())
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    boolean failed() {
        return failure != null;
    }

    String failure() {
        return failure;
    }

    @Override
    public long getGameTime() {
        return NbtTrial.gameTime(this, super.getGameTime());
    }

    @Override
    public void tick(BooleanSupplier hasTime) {
        if (failed() || disposed) {
            return;
        }

        try {
            if (players().isEmpty() || diskPause() != null) {
                getChunkSource().tick(hasTime, false);
            } else {
                super.tick(hasTime);
            }
        } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            fault("scratch level tick", ex);
        }
    }

    @Override
    public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
        NbtTrial.checkChunk(this, x, z);
        return super.getChunk(x, z, status, create);
    }

    @Override
    public void addBlockEntityTicker(TickingBlockEntity ticker) {
        // The sandbox drives only its own authorized samples, once per server tick.
    }

    @Override
    public void save(ProgressListener listener, boolean flush, boolean skip) {
    }

    @Override
    public boolean noSave() {
        return true;
    }

    void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        if (registered) {
            ((ScratchServerAccess) getServer()).atelier$levels().remove(dimension(), this);
        }

        try {
            super.close();
        } catch (IOException | RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Could not close a temporary scratch level ({})",
                    ex.getClass().getSimpleName());
        } finally {
            DISPOSABLE.remove(dimension());
            discard(directory, storage);
        }
    }

    private static void discard(Path directory, LevelStorageAccess storage) {
        try {
            if (storage != null) {
                storage.close();
            }

            if (directory != null && Files.exists(directory)) {
                ScratchDisk.discard(directory);
            }
        } catch (IOException | RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Unused temporary scratch files left for OS cleanup ({})",
                    ex.getClass().getSimpleName());
        }
    }
}
