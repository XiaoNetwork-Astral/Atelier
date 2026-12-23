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
    void needsConsentAndPrivilegeAndPreservesAcknowledgement(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.properties");
        Files.writeString(file, "perPlayer=3\nmaxAreas=24\nnbtEdit=true\n");
        var initial = ScratchLimits.read(file);
        assertEquals(false, initial.nbtEdit());
        var args = initial.data();
        args.addProperty("nbtEdit", true);
        args.addProperty("nbtRiskAcknowledged", true);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> initial.update(args, true));
        args.addProperty("acceptNbtRisk", true);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> initial.update(args, false));
        var active = initial.update(args, true);
        assertEquals(true, active.nbtEdit());
        var disabled = active.update(initial.data(), true);
        disabled.store(file);
        var restored = ScratchLimits.read(file);
        assertEquals(false, restored.nbtEdit());
        assertEquals(active, restored.update(active.data(), true));
        assertEquals("atelier.nbt.edit", AtelierPermission.NBT_EDIT.node);
    }
    @Test
    void advertisedPresetsRespectBothCaps() {
        var limits = new ScratchLimits(1, 3, 32, 4096, false, false);
        var presets = limits.options().getAsJsonObject("presets");
        assertEquals(java.util.Set.of("small", "medium"), presets.keySet());
        var tiny = new ScratchLimits(1, 3, 7, 262144, false, false);
        assertEquals(true, tiny.options().getAsJsonObject("presets").isEmpty());
        assertEquals(false, new ScratchLimits(1, 0).options().get("enabled").getAsBoolean());
    }

    @Test
    void limitsAreEnforcedBeforeAllocatingAnything() {
        var limits = new ScratchLimits(2, 10, 20, 512, false, false);
        limits.check(8, 8, 8);
        limits.check(20, 1, 10);
        for (var size : new int[][]{{0, 1, 1}, {1, 1, -1}, {1, 21, 1}, {8, 8, 9}, {Integer.MAX_VALUE, 10, 10}}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> limits.check(size[0], size[1], size[2]));
        }
        var args = limits.data();
        args.addProperty("maxVolume", ScratchLimits.HARD_VOLUME + 1);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> limits.update(args, true));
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
