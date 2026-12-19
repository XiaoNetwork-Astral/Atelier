package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import me.bluefunny.atelier.protocol.Values;

record ScratchLimits(int perPlayer, int maxAreas, int parallel) {
    private static final ScratchLimits DEFAULT = new ScratchLimits(4, 128, 2);
    ScratchLimits {
        if (perPlayer < 1 || perPlayer > 8 || maxAreas < 0 || maxAreas > 256 || parallel < 1 || parallel > 4)
            throw new IllegalArgumentException("Invalid scratch limits");
    }
    int capacity(int online) {
        return (int) Math.min(maxAreas, (long) Math.max(0, online) * perPlayer);
    }
    JsonObject data() {
        var json = new JsonObject();
        json.addProperty("perPlayer", perPlayer);
        json.addProperty("maxAreas", maxAreas);
        json.addProperty("parallel", parallel);
        return json;
    }
    static ScratchLimits parse(JsonObject request) {
        return new ScratchLimits(Values.integer(request, "perPlayer", -1, 1, 8),
                Values.integer(request, "maxAreas", -1, 0, 256), Values.integer(request, "parallel", -1, 1, 4));
    }
    void store(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var temporary = Files.createTempFile(file.getParent(), "atelier-scratch-", ".tmp");
        try {
            Files.writeString(temporary, """
                    # One plot per online player. Number of active leases = min(maxAreas, online * perPlayer).
                    # Set maxAreas to zero to disable trials. Use the admin panel for live changes.
                    perPlayer=%d
                    maxAreas=%d
                    parallel=%d
                    """.formatted(perPlayer, maxAreas, parallel));
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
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
            return new ScratchLimits(Integer.parseInt(properties.getProperty("perPlayer", "4").strip()),
                    Integer.parseInt(properties.getProperty("maxAreas", "128").strip()),
                    Integer.parseInt(properties.getProperty("parallel", "2").strip()));
        } catch (IOException | IllegalArgumentException failure) {
            LoggerFactory.getLogger("Atelier").warn("Invalid scratch configuration, disabling trials", failure);
            return new ScratchLimits(4, 0, 1);
        }
    }
}
