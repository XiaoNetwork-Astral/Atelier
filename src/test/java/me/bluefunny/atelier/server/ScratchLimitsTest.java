package me.bluefunny.atelier.server;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
final class ScratchLimitsTest {
    @Test
    void scalesWithPlayersAndNeverRaisesTheSimulationBudget(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier-scratch.properties");
        var limits = ScratchLimits.read(file);
        assertEquals(0, limits.capacity(0));
        assertEquals(4, limits.perPlayer());
        assertEquals(76, limits.capacity(19));
        assertEquals(128, limits.capacity(500));
        assertEquals(2, limits.parallel());
        Files.writeString(file, "perPlayer=2\nmaxAreas=13\nparallel=1\n");
        var custom = ScratchLimits.read(file);
        assertEquals(10, custom.capacity(5));
        assertEquals(13, custom.capacity(17));
        assertEquals(1, custom.parallel());
        limits.store(file);
        assertEquals(limits, ScratchLimits.read(file));
        assertEquals(custom, ScratchLimits.parse(custom.data()));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new ScratchLimits(9, 0, 2));
        Files.writeString(file, "maxAreas=0\n");
        assertEquals(0, ScratchLimits.read(file).capacity(7));
    }
    @Test
    void explicitDecisionsTakePrecedence() {
        assertEquals(false, ScratchPermission.decide("FALSE", true));
        assertEquals(true, ScratchPermission.decide("TRUE", false));
        assertEquals(true, ScratchPermission.decide("UNDEFINED", true));
        assertEquals(false, ScratchPermission.decide("DEFAULT", false));
        assertEquals(false, ScratchPermission.decide("ERROR", true));
    }
}
