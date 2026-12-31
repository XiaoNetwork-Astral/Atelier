package me.bluefunny.atelier.edit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import me.bluefunny.atelier.config.Toml;

final class ConstructionLimits {
    record Band(long nanos, int cells, int period) {
    }

    private record Tier(String key, long belowNanos, Band initial) {
        Tier(String key, int belowMillis, int micros, int cells, int period) {
            this(key, belowMillis * 1_000_000L, new Band(micros * 1_000L, cells, period));
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final int MAX_BATCH = 512;
    private static final int MAX_MICROS = 40_000;
    private static final int OVERLOAD_MICROS = 250;
    private static final int MAX_CELLS = 131_072;
    private static final int MAX_WAIT_TICKS = 200;
    private static final Tier[] TIERS = {
            new Tier("under15", 15, 15_000, 32_768, 1),
            new Tier("under25", 25, 12_000, 16_384, 1),
            new Tier("under35", 35, 8_000, 8_192, 1),
            new Tier("under40", 40, 4_000, 4_096, 1),
            new Tier("under45", 45, 1_000, 1_024, 1),
            new Tier("under50", 50, 500, 512, 1),
            new Tier("under75", 75, 500, 256, 1),
            new Tier("under100", 100, 250, 128, 1),
            new Tier("overloaded", 0, OVERLOAD_MICROS, 32, 5)
    };
    private static final int OVERLOADED = TIERS.length - 1;
    private static final Set<String> CONFIG_KEYS = configKeys();
    private static final Set<String> BAND_KEYS = Set.of("micros", "cells");
    private static final Set<String> OVERLOAD_KEYS = Set.of("micros", "cells", "period");
    private static final ConstructionLimits DEFAULT = new ConstructionLimits(initialBands(), MAX_BATCH, 10, 256);

    private final Band[] bands;
    private final int maxBatch;
    private final int pauseTicks;
    private final int recoveryCells;

    private ConstructionLimits(Band[] bands, int maxBatch, int pauseTicks, int recoveryCells) {
        this.bands = bands;
        this.maxBatch = maxBatch;
        this.pauseTicks = pauseTicks;
        this.recoveryCells = recoveryCells;
    }

    static ConstructionLimits defaults() {
        return DEFAULT;
    }

    static ConstructionLimits read(Path file) {
        try {
            file = file.toAbsolutePath();
            var directory = file.getParent();
            if (directory == null) {
                throw new IOException();
            }
            // Refuse links or blocked directories at both config/ and config/atelier/.
            checkDirectory(directory.getParent());
            checkDirectory(directory);
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(directory);
                try {
                    Files.writeString(file, initialConfig(), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
                    return DEFAULT;
                } catch (FileAlreadyExistsException existing) {
                    // A newly supplied file takes precedence over generated defaults.
                }
            }
            return readExisting(file);
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            LOGGER.warn("[Atelier] Could not load construction.toml; using default construction limits.");
            return DEFAULT;
        }
    }

    Band band(long baselineNanos) {
        for (int i = 0; i < OVERLOADED; i++) {
            if (baselineNanos < TIERS[i].belowNanos) {
                return bands[i];
            }
        }
        return bands[OVERLOADED];
    }

    int maxBatch() {
        return maxBatch;
    }

    int pauseTicks() {
        return pauseTicks;
    }

    int recoveryCells() {
        return recoveryCells;
    }

    private static void checkDirectory(Path directory) throws IOException {
        if (directory != null && !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && !Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException();
        }
    }

    private static ConstructionLimits readExisting(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException();
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = input.readNBytes(MAX_CONFIG_BYTES + 1);
            if (bytes.length > MAX_CONFIG_BYTES) {
                throw new IOException();
            }
            var source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
            return fromConfig(Toml.parse(source.toString()));
        }
    }

    private static ConstructionLimits fromConfig(JsonObject config) {
        if (!CONFIG_KEYS.containsAll(config.keySet())) {
            throw new IllegalArgumentException();
        }
        int maxBatch = integer(config, "maxBatch", DEFAULT.maxBatch, MAX_BATCH);
        int pauseTicks = integer(config, "pauseTicks", DEFAULT.pauseTicks, MAX_WAIT_TICKS);
        int recoveryCells = integer(config, "recoveryCells", DEFAULT.recoveryCells, MAX_CELLS);
        var bands = initialBands();
        for (int i = 0; i < bands.length; i++) {
            var entry = config.get(TIERS[i].key);
            if (entry != null) {
                boolean overloaded = i == OVERLOADED;
                if (!(entry instanceof JsonObject table)
                        || !(overloaded ? OVERLOAD_KEYS : BAND_KEYS).containsAll(table.keySet())) {
                    throw new IllegalArgumentException();
                }
                var initial = bands[i];
                int micros = integer(table, "micros", (int) (initial.nanos / 1_000),
                        overloaded ? OVERLOAD_MICROS : MAX_MICROS);
                int cells = integer(table, "cells", initial.cells, overloaded ? MAX_BATCH : MAX_CELLS);
                int period = overloaded ? integer(table, "period", initial.period, MAX_WAIT_TICKS) : initial.period;
                bands[i] = new Band(micros * 1_000L, cells, period);
            }
            if (i > 0 && (bands[i].nanos > bands[i - 1].nanos || bands[i].cells > bands[i - 1].cells)) {
                throw new IllegalArgumentException();
            }
        }
        return new ConstructionLimits(bands, maxBatch, pauseTicks, recoveryCells);
    }

    private static int integer(JsonObject table, String key, int fallback, int maximum) {
        var value = table.get(key);
        if (value == null) {
            return fallback;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                && value.getAsNumber() instanceof Long number && number >= 1 && number <= maximum) {
            return number.intValue();
        }
        throw new IllegalArgumentException();
    }

    private static Band[] initialBands() {
        var bands = new Band[TIERS.length];
        for (int i = 0; i < bands.length; i++) {
            bands[i] = TIERS[i].initial;
        }
        return bands;
    }

    private static Set<String> configKeys() {
        var keys = new HashSet<>(Set.of("maxBatch", "pauseTicks", "recoveryCells"));
        for (var tier : TIERS) {
            keys.add(tier.key);
        }
        return keys;
    }

    private static String initialConfig() {
        var text = new StringBuilder("""
                # Shared construction, undo, and redo limits, read when the server starts.
                # All settings are positive integers; omitted settings keep their defaults.
                # maxBatch is capped at 512, recoveryCells at 131072, and tick intervals at 200.
                """);
        text.append("maxBatch = ").append(DEFAULT.maxBatch).append('\n')
                .append("pauseTicks = ").append(DEFAULT.pauseTicks).append('\n')
                .append("recoveryCells = ").append(DEFAULT.recoveryCells).append('\n');
        text.append("""

                # Pick the first band above the recent average tick time excluding construction (ms).
                # Tick budgets are capped at 40000 microseconds and 131072 cells and may not grow with load.
                # At 100 ms or more, write at most one batch every period ticks, capped at 250 us and maxBatch cells.
                """);
        for (int i = 0; i < TIERS.length; i++) {
            var band = TIERS[i].initial;
            text.append('\n').append('[').append(TIERS[i].key).append("]\n")
                    .append("micros = ").append(band.nanos / 1_000).append('\n')
                    .append("cells = ").append(band.cells).append('\n');
            if (i == OVERLOADED) {
                text.append("period = ").append(band.period).append('\n');
            }
        }
        return text.toString();
    }
}
