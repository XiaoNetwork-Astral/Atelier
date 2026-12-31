package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.config.Toml;
import me.bluefunny.atelier.protocol.ToolArguments;
import me.bluefunny.atelier.protocol.Values;

record ScratchLimits(int perPlayer, int lifetimeMinutes, int queueMinutes, int requestsPer100Ticks, long maxChunks,
        boolean nbtEdit, boolean acknowledged, int cpuMillis, int maxDiskMiB) {

    static final int DEFAULT_CPU_MILLIS = 4;

    private static final ScratchLimits DEFAULT = new ScratchLimits(4, 0);
    private static final Set<String> CONFIG_KEYS = Set.of("perPlayer", "lifetimeMinutes", "queueMinutes",
            "requestsPer100Ticks", "maxChunks", "maxDiskMiB", "cpuMillis", "nbtEdit", "nbtRiskAcknowledged");

    static final class InvalidConfiguration extends IllegalStateException {
        final ScratchLimits sizeReviewSettings;

        private InvalidConfiguration(Exception cause, ScratchLimits sizeReviewSettings) {
            super("Scratch configuration is unavailable. Ask the administrator to review the instance settings.",
                    cause);
            this.sizeReviewSettings = sizeReviewSettings;
        }
    }

    ScratchLimits(int perPlayer, long maxChunks) {
        this(perPlayer, 10, 10, 20, maxChunks, false, false, DEFAULT_CPU_MILLIS, 256);
    }

    ScratchLimits {
        if (perPlayer < 0 || perPlayer > 20 || lifetimeMinutes < 1 || queueMinutes < 1 || requestsPer100Ticks < 1
                || maxChunks < 0 || nbtEdit && !acknowledged
                || cpuMillis < 1 || cpuMillis > 50 || maxDiskMiB < 1) {
            throw new IllegalArgumentException("Invalid scratch limits");
        }
    }

    boolean enabled() {
        return perPlayer > 0;
    }

    long deadline(long now) {
        return now + lifetimeMinutes * 1200L;
    }

    long queueDeadline(long now) {
        return now + queueMinutes * 1200L;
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
        var json = sharedData();
        json.addProperty("lifetimeMinutes", lifetimeMinutes);
        json.addProperty("queueMinutes", queueMinutes);
        json.addProperty("nbtEdit", nbtEdit);
        return json;
    }

    private JsonObject sharedData() {
        var json = new JsonObject();
        json.addProperty("perPlayer", perPlayer);
        json.addProperty("requestsPer100Ticks", requestsPer100Ticks);
        json.addProperty("maxChunks", maxChunks);
        json.addProperty("maxDiskMiB", maxDiskMiB);
        json.addProperty("cpuMillis", cpuMillis);
        return json;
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
                Values.integer(request, "queueMinutes", queueMinutes, 1, Integer.MAX_VALUE),
                Values.integer(request, "requestsPer100Ticks", requestsPer100Ticks, 1, Integer.MAX_VALUE),
                Values.whole(request, "maxChunks", maxChunks), enable, acknowledged || enable,
                Values.integer(request, "cpuMillis", cpuMillis, 1, 50),
                Values.integer(request, "maxDiskMiB", maxDiskMiB, 1, Integer.MAX_VALUE));
    }

    private boolean allowsFootprint(int x, int z) {
        return maxChunks == 0 || (long) x * z <= maxChunks;
    }

    JsonObject options(int height) {
        var result = sharedData();
        result.addProperty("usableHeight", height);
        result.addProperty("enabled", enabled());
        var available = new JsonObject();
        if (enabled() && height > 0) {
            for (var preset : ToolArguments.SCRATCH_PRESETS) {
                int chunks = preset.chunks();
                if (allowsFootprint(chunks, chunks)) {
                    available.add(preset.name(), Values.point(blockSize(chunks, chunks, height)));
                }
            }
        }

        result.add("presets", available);
        return result;
    }

    BlockPos size(JsonObject request, int height) {
        var size = allocation(request, height);
        if (!allowsFootprint(size.getX() / ToolArguments.SCRATCH_CHUNK_SIZE,
                size.getZ() / ToolArguments.SCRATCH_CHUNK_SIZE)) {
            throw new IllegalArgumentException("Use a footprint within the administrator's scratch limits");
        }
        return size;
    }

    static BlockPos allocation(JsonObject request, int height) {
        var footprint = ToolArguments.scratchFootprint(request);
        if (height <= 0) {
            throw new IllegalArgumentException("This dimension has no usable building height");
        }
        return blockSize(footprint.x(), footprint.z(), height);
    }

    private static BlockPos blockSize(int x, int z, int height) {
        return new BlockPos(x * ToolArguments.SCRATCH_CHUNK_SIZE, height, z * ToolArguments.SCRATCH_CHUNK_SIZE);
    }

    void store(Path file) throws IOException {
        Toml.write(file, String.format(Locale.ROOT, """
                # Each player may have this many occupied plots and as many waiting drafts.
                # Set to zero to stop new allocations.
                perPlayer = %d
                # Separate time limits for allocated plots and waiting drafts, in game minutes.
                lifetimeMinutes = %d
                queueMinutes = %d
                requestsPer100Ticks = %d
                # Horizontal chunks per draft. Zero means unlimited.
                maxChunks = %d
                # Total temporary directory size per player, in MiB.
                maxDiskMiB = %d
                # CPU budget in milliseconds per simulation frame. Loading is sliced separately.
                cpuMillis = %d
                # Use the admin panel for initial consent. Edits require atelier.nbt.edit too.
                nbtEdit = %s
                nbtRiskAcknowledged = %s
                """, perPlayer, lifetimeMinutes, queueMinutes, requestsPer100Ticks, maxChunks,
                maxDiskMiB, cpuMillis, nbtEdit, acknowledged));
    }

    static ScratchLimits read(Path file) {
        return read(file, null);
    }

    static ScratchLimits read(Path file, Path legacyFile) {
        try {
            var config = Toml.read(file);
            if (config != null) {
                return readToml(config);
            }

            var limits = legacyFile == null || Files.notExists(legacyFile, LinkOption.NOFOLLOW_LINKS)
                    ? DEFAULT
                    : readLegacy(legacyFile);
            limits.store(file);
            return limits;
        } catch (IOException | IllegalArgumentException | ArithmeticException | SecurityException failure) {
            throw new InvalidConfiguration(failure, null);
        }
    }

    private static ScratchLimits readToml(JsonObject config) {
        if (config.size() == 0 || !CONFIG_KEYS.containsAll(config.keySet())) {
            throw new IllegalArgumentException("Missing or unrecognized scratch settings");
        }
        boolean acknowledged = Values.flag(config, "nbtRiskAcknowledged", false);
        boolean nbtEdit = Values.flag(config, "nbtEdit", false);
        return new ScratchLimits(Math.toIntExact(readInteger(config, "perPlayer", DEFAULT.perPlayer)),
                Math.toIntExact(readInteger(config, "lifetimeMinutes", DEFAULT.lifetimeMinutes)),
                Math.toIntExact(readInteger(config, "queueMinutes", DEFAULT.queueMinutes)),
                Math.toIntExact(readInteger(config, "requestsPer100Ticks", DEFAULT.requestsPer100Ticks)),
                readInteger(config, "maxChunks", DEFAULT.maxChunks), acknowledged && nbtEdit, acknowledged,
                Math.toIntExact(readInteger(config, "cpuMillis", DEFAULT.cpuMillis)),
                Math.toIntExact(readInteger(config, "maxDiskMiB", DEFAULT.maxDiskMiB)));
    }

    private static long readInteger(JsonObject config, String key, long fallback) {
        var value = config.get(key);
        if (value == null) {
            return fallback;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                && value.getAsNumber() instanceof Long number) {
            return number;
        }
        throw new IllegalArgumentException("Expected a TOML integer for " + key);
    }

    private static ScratchLimits readLegacy(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid legacy scratch settings file");
        }
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        }
        boolean acknowledged = readFlag(properties, "nbtRiskAcknowledged");
        boolean nbtEdit = readFlag(properties, "nbtEdit");
        String chunks = properties.getProperty("maxChunks");
        // The old global zero was also the administrator's off switch.
        boolean disabled = properties.getProperty("maxAreas", "").strip().matches("[+-]?0+");
        int perPlayer = Integer.parseInt(properties.getProperty("perPlayer", "4").strip());
        if (perPlayer < 0 || perPlayer > 20) {
            throw new IllegalArgumentException("Invalid legacy perPlayer limit");
        }
        var result = new ScratchLimits(disabled ? 0 : perPlayer,
                Integer.parseInt(properties.getProperty("lifetimeMinutes", "10").strip()),
                Integer.parseInt(properties.getProperty("queueMinutes", "10").strip()),
                Integer.parseInt(properties.getProperty("requestsPer100Ticks", "20").strip()),
                chunks == null ? 0 : Long.parseLong(chunks.strip()), acknowledged && nbtEdit, acknowledged,
                Integer.parseInt(properties.getProperty("cpuMillis", Integer.toString(DEFAULT_CPU_MILLIS)).strip()),
                Integer.parseInt(properties.getProperty("maxDiskMiB", "256").strip()));
        if (chunks == null && needsSizeReview(properties)) {
            throw new InvalidConfiguration(null, result);
        }
        return result;
    }

    private static boolean needsSizeReview(Properties properties) {
        int edge = Integer.parseInt(properties.getProperty("maxEdge", "0").strip());
        long volume = Long.parseLong(properties.getProperty("maxVolume", "0").strip());
        if (edge < 0 || volume < 0) {
            throw new IllegalArgumentException("Invalid legacy scratch limits");
        }
        // Old servers wrote this unmarked pair automatically. Custom caps have no equivalent footprint.
        return (edge != 0 || volume != 0)
                && (properties.containsKey("sizePolicy") || edge != 64 || volume != 262144);
    }

    private static boolean readFlag(Properties properties, String key) {
        return switch (properties.getProperty(key, "false").strip()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Expected true or false for " + key);
        };
    }
}
