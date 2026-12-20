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
        assertEquals(false, limits.data().has("parallel"));
        Files.writeString(file, "perPlayer=2\nmaxAreas=13\nparallel=1\n");
        var custom = ScratchLimits.read(file);
        assertEquals(10, custom.capacity(5));
        assertEquals(13, custom.capacity(17));
        assertEquals(false, custom.data().has("parallel"));
        limits.store(file);
        assertEquals(limits, ScratchLimits.read(file));
        assertEquals(custom, ScratchLimits.parse(custom.data()));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new ScratchLimits(9, 0));
        Files.writeString(file, "maxAreas=0\n");
        assertEquals(0, ScratchLimits.read(file).capacity(7));
    }
    @Test
    void cpuOverrunsMustBeSustainedAndLocal() {
        var cpu = new java.util.concurrent.atomic.AtomicLong();
        var budget = new ScratchBudget(cpu::get);
        for (int i = 0; i < 5; i++) {
            cpu.addAndGet(200_000_000L);
            budget.begin(false);
            cpu.addAndGet(i == 1 ? 200_000 : 5_000_000);
            assertEquals(i == 4, budget.exceeded(128, false));
            assertEquals(i == 4, budget.exceeded(160, false));
        }
        budget.begin(true);
        cpu.addAndGet(7_000_000);
        assertEquals(false, budget.exceeded(128, false));
        cpu.addAndGet(26_000_000);
        assertEquals(true, budget.exceeded(160, false));
        var fallback = new ScratchBudget(() -> -1);
        fallback.begin(false);
        assertEquals(false, fallback.exceeded(2048, false));
        assertEquals(true, fallback.exceeded(2049, true));
    }
    @Test
    void sleepingServerThreadDoesNotUseUpTheDraftBudget() throws InterruptedException {
        var budget = new ScratchBudget();
        for (int i = 0; i < 4; i++) {
            budget.begin(false);
            Thread.sleep(70);
            assertEquals(false, budget.exceeded(128, false));
        }
    }

    @Test
    void explicitDecisionsTakePrecedence() {
        assertEquals(false, AtelierPermission.decide("FALSE", true));
        assertEquals(true, AtelierPermission.decide("TRUE", false));
        assertEquals(true, AtelierPermission.decide("UNDEFINED", true));
        assertEquals(false, AtelierPermission.decide("DEFAULT", false));
        assertEquals(false, AtelierPermission.decide("ERROR", true));
    }
}
