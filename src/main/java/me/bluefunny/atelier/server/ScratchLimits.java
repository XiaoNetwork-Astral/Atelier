package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Properties;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

record ScratchLimits(int perPlayer, int maxAreas, int maxEdge, int maxVolume, boolean nbtEdit, boolean acknowledged) {

    static final int HARD_EDGE = 128;
    static final int HARD_VOLUME = HARD_EDGE * HARD_EDGE * HARD_EDGE;
    static final int ACTIVE_BLOCKS = 4096;
    ScratchLimits(int perPlayer, int maxAreas) {
        this(perPlayer, maxAreas, 64, 64 * 64 * 64, false, false);
    }
    private static final ScratchLimits DEFAULT = new ScratchLimits(4, 128);

    ScratchLimits {
        if (perPlayer < 1 || perPlayer > 8 || maxAreas < 0 || maxAreas > 256 || maxEdge < 1 || maxEdge > HARD_EDGE
                || maxVolume < 1 || maxVolume > HARD_VOLUME || nbtEdit && !acknowledged) {
            throw new IllegalArgumentException("Invalid scratch limits");
        }
    }

    int capacity(int online) {
        return (int) Math.min(maxAreas, (long) Math.max(0, online) * perPlayer);
    }

    JsonObject data() {
        var json = new JsonObject();
        json.addProperty("perPlayer", perPlayer);
        json.addProperty("maxAreas", maxAreas);
        json.addProperty("maxEdge", maxEdge);
        json.addProperty("maxVolume", maxVolume);
        json.addProperty("nbtEdit", nbtEdit);
        return json;
    }

    static ScratchLimits parse(JsonObject request) {
        return DEFAULT.update(request, false);
    }

    ScratchLimits update(JsonObject request, boolean mayConfigureNbt) {
        boolean enable = Values.flag(request, "nbtEdit", nbtEdit);
        if (enable != nbtEdit && !mayConfigureNbt) {
            throw new IllegalStateException("NBT configuration requires administrator access");
        }
        if (enable && !acknowledged && !Values.flag(request, "acceptNbtRisk", false)) {
            throw new IllegalStateException("Confirm the NBT editing risks first");
        }

        return new ScratchLimits(Values.integer(request, "perPlayer", -1, 1, 8),
                Values.integer(request, "maxAreas", -1, 0, 256),
                Values.integer(request, "maxEdge", maxEdge, 1, HARD_EDGE),
                Values.integer(request, "maxVolume", maxVolume, 1, HARD_VOLUME), enable, acknowledged || enable);
    }

    void check(int x, int y, int z) {
        if (x < 1 || y < 1 || z < 1 || x > maxEdge || y > maxEdge || z > maxEdge || (long) x * y * z > maxVolume) {
            throw new IllegalArgumentException("Scratch dimensions must be positive, at most " + maxEdge
                    + " per axis and " + maxVolume + " cells in total");
        }
    }

    private static final Map<String, Integer> PRESETS = Map.of("small", 8, "medium", 16, "large",
            32, "huge", 64);

    JsonObject options() {
        var result = new JsonObject();
        result.addProperty("maxEdge", maxEdge);
        result.addProperty("maxVolume", maxVolume);
        result.addProperty("activeBlocks", ACTIVE_BLOCKS);
        result.addProperty("importPositions", ACTIVE_BLOCKS);
        result.addProperty("enabled", maxAreas > 0);
        var available = new JsonObject();
        PRESETS.entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(entry -> {
            int edge = entry.getValue();
            if (maxAreas > 0 && edge <= maxEdge && edge * edge * edge <= maxVolume) {
                available.addProperty(entry.getKey(), edge);
            }
        });

        result.add("presets", available);
        return result;
    }

    BlockPos size(JsonObject request) {
        if (request.has("size") == request.has("preset")) {
            throw new IllegalArgumentException("Choose one preset or exact size [x,y,z]");
        }
        BlockPos size;
        if (request.has("size")) {
            size = Values.point(request, "size");
        } else {
            var edge = PRESETS.get(Values.required(request, "preset"));
            if (edge == null) {
                throw new IllegalArgumentException("Unknown scratch preset, check limits");
            }

            size = new BlockPos(edge, edge, edge);
        }
        check(size.getX(), size.getY(), size.getZ());
        return size;
    }

    void store(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var temporary = Files.createTempFile(file.getParent(), "atelier-scratch-", ".tmp");
        try {
            Files.writeString(temporary,
                    """
                            # One plot per online player. Number of active leases = min(maxAreas, online * perPlayer).
                            # Set maxAreas to zero to suspend trials until enabled or expired. Use the admin panel for live changes.
                            perPlayer=%d
                            maxAreas=%d
                            # Logical bounds per lease. Physical trial work is limited separately.
                            maxEdge=%d
                            maxVolume=%d
                            # Use the admin panel for initial consent. Edits require atelier.nbt.edit too.
                            nbtEdit=%s
                            nbtRiskAcknowledged=%s
                            """
                            .formatted(perPlayer, maxAreas, maxEdge, maxVolume, nbtEdit, acknowledged));
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static ScratchLimits read(Path file) {
        var properties = new Properties();
        try {
            if (!Files.exists(file)) {
                DEFAULT.store(file);
                return DEFAULT;
            }

            try (var reader = Files.newBufferedReader(file)) {
                properties.load(reader);
            }
            boolean acknowledged = "true".equals(properties.getProperty("nbtRiskAcknowledged", "false").strip());
            return new ScratchLimits(Integer.parseInt(properties.getProperty("perPlayer", "4").strip()),
                    Integer.parseInt(properties.getProperty("maxAreas", "128").strip()),
                    Integer.parseInt(properties.getProperty("maxEdge", "64").strip()),
                    Integer.parseInt(properties.getProperty("maxVolume", "262144").strip()),
                    acknowledged && "true".equals(properties.getProperty("nbtEdit", "false").strip()), acknowledged);
        } catch (IOException | IllegalArgumentException failure) {
            LoggerFactory.getLogger("Atelier").warn("Invalid scratch configuration, disabling trials", failure);
            return new ScratchLimits(4, 0);
        }
    }
}
