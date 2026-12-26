package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.slf4j.LoggerFactory;

import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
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

    private final Path directory;
    private final LevelStorageAccess storage;
    private boolean registered;
    private boolean disposed;
    private String failure;
    final UUID owner;
    final Map<UUID, ScratchVisits.Origin> origins = new HashMap<>();
    int idleSince = -1;

    static ScratchLevel create(MinecraftServer server, UUID owner) {
        Path root = null;
        LevelStorageAccess storage = null;
        try {
            var key = ResourceKey.create(Registries.DIMENSION,
                    ResourceLocation.fromNamespaceAndPath("atelier", "scratch/" + UUID.randomUUID()));
            var biome = server.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.THE_VOID);
            var settings = new FlatLevelGeneratorSettings(Optional.of(HolderSet.direct(List.of())), biome, List.of());
            settings.getLayersInfo().add(new FlatLayerInfo(1, Blocks.AIR));
            settings.updateLayers();
            var stem = new LevelStem(server.overworld().dimensionTypeRegistration(), new FlatLevelSource(settings));
            root = Files.createTempDirectory("atelier-trial-");
            storage = LevelStorageSource.createDefault(root).createAccess("void");
            return new ScratchLevel(server, key, storage, stem, root, owner);
        } catch (IOException | RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            discard(root, storage);
            throw new IllegalStateException(
                    "Could not create private scratch level (" + ex.getClass().getSimpleName() + ")");
        }
    }

    private ScratchLevel(MinecraftServer server, ResourceKey<Level> key, LevelStorageAccess storage, LevelStem stem,
            Path root, UUID owner) {
        super(server, ((ScratchServerAccess) server).atelier$executor(), storage,
                new DerivedLevelData(server.getWorldData(), server.getWorldData().overworldData()), key,
                stem, SILENT, false, 0L, List.of(), false, null);
        this.owner = owner;
        this.directory = root;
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

    static final class Reset extends IllegalStateException {
        Reset(String phase) {
            super("Scratch level reset after " + phase);
        }
    }

    void fault(String phase, Throwable cause) {
        if (failure == null) {
            failure = phase + " (" + cause.getClass().getSimpleName() + ")";
        }
    }

    boolean failed() {
        return failure != null;
    }

    String failure() {
        return failure;
    }

    @Override
    public void tick(BooleanSupplier hasTime) {
        if (failed() || disposed) {
            return;
        }

        try {
            if (players().isEmpty()) {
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
            LoggerFactory.getLogger("Atelier").warn("Could not close a temporary scratch level ({})",
                    ex.getClass().getSimpleName());
        } finally {
            discard(directory, storage);
        }
    }

    private static void discard(Path directory, LevelStorageAccess storage) {
        try {
            if (storage != null) {
                try {
                    storage.deleteLevel();
                } finally {
                    storage.close();
                }
            }

            if (directory != null) {
                Files.deleteIfExists(directory);
            }
        } catch (IOException | RuntimeException | StackOverflowError | LinkageError | AssertionError ex) {
            LoggerFactory.getLogger("Atelier").warn("Unused temporary scratch files left for OS cleanup ({})",
                    ex.getClass().getSimpleName());
        }
    }
}
