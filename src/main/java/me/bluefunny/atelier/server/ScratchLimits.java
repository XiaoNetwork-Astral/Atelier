package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Properties;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

record ScratchLimits(int perPlayer, int lifetimeMinutes, int requestsPer100Ticks, int maxEdge, long maxVolume,
        boolean nbtEdit, boolean acknowledged, int maxUpdates, int cpuMillis, int maxDiskMiB) {

    private static final ScratchLimits DEFAULT = new ScratchLimits(4, 0, 0);
    private static final Map<String, Integer> PRESETS = Map.of(
            "small", 8, "medium", 16, "large", 32, "huge", 64,
            "128", 128, "256", 256, "512", 512, "1024", 1024);

    ScratchLimits(int perPlayer, int maxEdge, long maxVolume) {
        this(perPlayer, 10, 20, maxEdge, maxVolume, false, false, 2048, 4, 256);
    }

    ScratchLimits {
        if (perPlayer < 0 || perPlayer > 20 || lifetimeMinutes < 1 || requestsPer100Ticks < 1
                || maxEdge < 0 || maxVolume < 0 || nbtEdit && !acknowledged || maxUpdates < 1
                || cpuMillis < 1 || cpuMillis > 50 || maxDiskMiB < 1) {
            throw new IllegalArgumentException("Invalid scratch limits");
        }
    }

    long deadline(long now) {
        return now + lifetimeMinutes * 1200L;
    }

    void request(ArrayDeque<Long> recent, long now) {
        while (!recent.isEmpty() && recent.peekFirst() <= now - 100) {
            recent.removeFirst();
        }
        if (recent.size() >= requestsPer100Ticks) {
            throw new IllegalStateException("Scratch request rate exceeded. Wait before allocating again.");
        }

        recent.addLast(now);
    }

    JsonObject data() {
        var json = new JsonObject();
        json.addProperty("perPlayer", perPlayer);
        json.addProperty("lifetimeMinutes", lifetimeMinutes);
        json.addProperty("requestsPer100Ticks", requestsPer100Ticks);
        json.addProperty("maxEdge", maxEdge);
        json.addProperty("maxVolume", maxVolume);
        json.addProperty("nbtEdit", nbtEdit);
        json.addProperty("maxUpdates", maxUpdates);
        json.addProperty("maxDiskMiB", maxDiskMiB);
        json.addProperty("cpuMillis", cpuMillis);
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

        return new ScratchLimits(Values.integer(request, "perPlayer", -1, 0, 20),
                Values.integer(request, "lifetimeMinutes", lifetimeMinutes, 1, Integer.MAX_VALUE),
                Values.integer(request, "requestsPer100Ticks", requestsPer100Ticks, 1, Integer.MAX_VALUE),
                Values.integer(request, "maxEdge", maxEdge, 0, Integer.MAX_VALUE),
                Values.whole(request, "maxVolume", maxVolume), enable, acknowledged || enable,
                Values.integer(request, "maxUpdates", maxUpdates, 1, Integer.MAX_VALUE),
                Values.integer(request, "cpuMillis", cpuMillis, 1, 50),
                Values.integer(request, "maxDiskMiB", maxDiskMiB, 1, Integer.MAX_VALUE));
    }

    private boolean allowed(int x, int y, int z) {
        return x > 0 && y > 0 && z > 0
                && (maxEdge == 0 || x <= maxEdge && y <= maxEdge && z <= maxEdge)
                && (maxVolume == 0 || (long) x * y <= maxVolume / z);
    }

    void check(int x, int y, int z) {
        if (!allowed(x, y, z)) {
            throw new IllegalArgumentException("Use positive dimensions within the administrator's scratch limits");
        }
    }

    JsonObject options(int height) {
        var result = data();
        result.remove("nbtEdit");
        result.addProperty("usableHeight", height);
        result.addProperty("enabled", perPlayer > 0);
        var available = new JsonObject();
        PRESETS.entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(entry -> {
            int edge = entry.getValue();
            int tall = Math.min(edge, height);
            if (perPlayer > 0 && allowed(edge, tall, edge)) {
                available.add(entry.getKey(), Values.point(new BlockPos(edge, tall, edge)));
            }
        });

        result.add("presets", available);
        return result;
    }

    BlockPos size(JsonObject request, int height) {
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

            size = new BlockPos(edge, Math.min(edge, height), edge);
        }
        check(size.getX(), size.getY(), size.getZ());
        if (size.getY() > height) {
            throw new IllegalArgumentException("This dimension has " + height + " usable layers between barriers");
        }

        return size;
    }

    void store(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var temporary = Files.createTempFile(file.getParent(), "atelier-scratch-", ".tmp");
        try {
            Files.writeString(temporary,
                    """
                            # Each player may have this many occupied plots and as many waiting drafts.
                            # Set to zero to stop new allocations.
                            perPlayer=%d
                            # Queueing and allocation each start a fresh lifetime in game minutes.
                            lifetimeMinutes=%d
                            requestsPer100Ticks=%d
                            # Zero disables the optional dimension or volume cap. Keep this marker on explicit settings.
                            sizePolicy=2
                            maxEdge=%d
                            maxVolume=%d
                            # Total temporary directory size per player, in MiB.
                            maxDiskMiB=%d
                            # Per simulation tick. Loading is sliced separately.
                            maxUpdates=%d
                            cpuMillis=%d
                            # Use the admin panel for initial consent. Edits require atelier.nbt.edit too.
                            nbtEdit=%s
                            nbtRiskAcknowledged=%s
                            """
                            .formatted(perPlayer, lifetimeMinutes, requestsPer100Ticks, maxEdge, maxVolume,
                                    maxDiskMiB, maxUpdates, cpuMillis, nbtEdit, acknowledged));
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
            int edge = Integer.parseInt(properties.getProperty("maxEdge", "0").strip());
            long volume = Long.parseLong(properties.getProperty("maxVolume", "0").strip());
            // Old servers automatically wrote this pair. Keep every other combination, including partial overrides.
            if (!properties.containsKey("sizePolicy") && edge == 64 && volume == 262144) {
                edge = 0;
                volume = 0;
            }
            // The old global zero was also the administrator's off switch.
            boolean disabled = properties.getProperty("maxAreas", "").strip().matches("[+-]?0+");
            int perPlayer = disabled ? 0 : Integer.parseInt(properties.getProperty("perPlayer", "4").strip());
            return new ScratchLimits(perPlayer,
                    Integer.parseInt(properties.getProperty("lifetimeMinutes", "10").strip()),
                    Integer.parseInt(properties.getProperty("requestsPer100Ticks", "20").strip()), edge, volume,
                    acknowledged && "true".equals(properties.getProperty("nbtEdit", "false").strip()), acknowledged,
                    Integer.parseInt(properties.getProperty("maxUpdates", "2048").strip()),
                    Integer.parseInt(properties.getProperty("cpuMillis", "4").strip()),
                    Integer.parseInt(properties.getProperty("maxDiskMiB", "256").strip()));
        } catch (IOException | IllegalArgumentException failure) {
            LoggerFactory.getLogger("Atelier").warn("Invalid scratch configuration, disabling trials", failure);
            return new ScratchLimits(0, 0, 0);
        }
    }
}
