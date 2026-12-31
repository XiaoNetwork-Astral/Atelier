package me.bluefunny.atelier.port;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

/** Shared test coordinates and handshakes, not the server's structural oracle. */
public final class CinemaSite {
    static final UUID RESTRICTED_NOTE = UUID.fromString("85354219-e005-4f2b-bd18-bc4251aced7f");
    static final UUID NOTE = UUID.fromString("baa6909c-cd1a-4758-943d-094249b2752b");
    public static final String LABEL = "Cinema";
    public static final int BLOCKS = 12_318;
    // Keep one layer of air below the floor so random grass decay cannot change the baseline.
    public static final BlockPos MIN = new BlockPos(176, -59, 176);
    public static final BlockPos MAX = at(48, 20, 44);
    public static final BlockBox BOUNDS = BlockBox.of(MIN, MAX);
    public static final int VOLUME = BOUNDS.sizeX() * BOUNDS.sizeY() * BOUNDS.sizeZ();
    public static final BlockPos SCREEN = at(24, 10, 1);
    static final BlockPos ALTERED = at(21, 2, 44);
    static final BlockPos INTERVENTION_STATION = at(21, 1, 42);
    static final BlockPos BUILDER_STATION = at(24, 0, -1);
    static final BlockPos OBSERVER_STATION = at(24, 0, 45);

    private CinemaSite() {
    }

    public static BlockPos at(int x, int y, int z) {
        return MIN.offset(x, y, z);
    }

    public static boolean reached(String phase) {
        return Files.isRegularFile(Path.of("cinema-" + phase));
    }

    static boolean reached(String peer, String phase) {
        return Files.isRegularFile(Path.of(peer, "cinema-" + phase));
    }

    public static void signal(String phase) {
        signal(Path.of("cinema-" + phase));
    }

    static void signal(String peer, String phase) {
        signal(Path.of(peer, "cinema-" + phase));
    }

    private static void signal(Path marker) {
        try {
            Files.createFile(marker);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
