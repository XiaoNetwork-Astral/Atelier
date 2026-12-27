package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ScratchLimitsTest {
    @Test
    void migratesOnlyTheLegacyOffSwitchAndDropsTheGlobalQuota(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier-scratch.properties");
        var defaults = ScratchLimits.read(file);
        assertEquals(4, defaults.perPlayer());
        assertEquals(10, defaults.lifetimeMinutes());
        assertEquals(20, defaults.requestsPer100Ticks());
        assertEquals(12025L, defaults.deadline(25));
        assertEquals(false, defaults.options(382).has("maxAreas"));

        Files.writeString(file, "perPlayer=20\nmaxAreas=1\nparallel=1\n");
        var custom = ScratchLimits.read(file);
        assertEquals(20, custom.perPlayer());
        assertEquals(false, custom.data().has("parallel"));
        assertEquals(false, custom.data().has("maxAreas"));
        assertEquals(custom, ScratchLimits.parse(custom.data()));
        Assertions.assertThrows(IllegalArgumentException.class, () -> new ScratchLimits(21, 0, 0));

        Files.writeString(file, "perPlayer=4\nmaxAreas=0\n");
        var disabled = ScratchLimits.read(file);
        assertEquals(0, disabled.perPlayer());
        disabled.store(file);
        assertEquals(false, Files.readString(file).contains("maxAreas"));
        assertEquals(disabled, ScratchLimits.read(file));
        Files.writeString(file, "perPlayer=4\nmaxAreas=00\n");
        assertEquals(0, ScratchLimits.read(file).perPlayer());
        for (String obsolete : List.of("", "invalid", "999999999999")) {
            Files.writeString(file, "perPlayer=7\nmaxDiskMiB=128\nmaxAreas=" + obsolete + "\n");
            var valid = ScratchLimits.read(file);
            assertEquals(7, valid.perPlayer());
            assertEquals(128, valid.maxDiskMiB());
        }
        Files.writeString(file, "perPlayer=-1\n");
        assertEquals(0, ScratchLimits.read(file).perPlayer());
    }

    @Test
    void appliesRollingRequestWindowsAndAnIndependentLifetime(@TempDir Path dir) throws Exception {
        var defaults = new ScratchLimits(4, 0, 0);
        var recent = new ArrayDeque<Long>();
        for (int i = 0; i < 20; i++) {
            defaults.request(recent, i);
        }
        Assertions.assertThrows(IllegalStateException.class, () -> defaults.request(recent, 99));
        defaults.request(recent, 100);
        Assertions.assertThrows(IllegalStateException.class, () -> defaults.request(recent, 100));
        defaults.request(new ArrayDeque<>(), 100);

        var args = defaults.data();
        args.addProperty("perPlayer", 20);
        args.addProperty("requestsPer100Ticks", 2);
        args.addProperty("lifetimeMinutes", 5);
        var changed = defaults.update(args, false);
        var file = dir.resolve("limits.properties");
        changed.store(file);
        assertEquals(changed, ScratchLimits.read(file));
        assertEquals(20, changed.options(382).get("perPlayer").getAsInt());
        assertEquals(2, changed.options(382).get("requestsPer100Ticks").getAsInt());
        assertEquals(5, changed.options(382).get("lifetimeMinutes").getAsInt());
        assertEquals(6001, changed.deadline(1));
        Assertions.assertThrows(IllegalStateException.class, () -> changed.request(recent, 101));
        changed.request(recent, 200);
        args.addProperty("lifetimeMinutes", Integer.MAX_VALUE);
        assertEquals(1200L * Integer.MAX_VALUE, defaults.update(args, false).deadline(0));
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
        Assertions.assertThrows(IllegalStateException.class, () -> initial.update(args, true));
        args.addProperty("acceptNbtRisk", true);
        Assertions.assertThrows(IllegalStateException.class, () -> initial.update(args, false));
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
        var limits = new ScratchLimits(1, 32, 4096);
        var presets = limits.options(382).getAsJsonObject("presets");
        assertEquals(Set.of("small", "medium"), presets.keySet());
        var tiny = new ScratchLimits(1, 7, 262144);
        assertEquals(true, tiny.options(382).getAsJsonObject("presets").isEmpty());
        assertEquals(false, new ScratchLimits(0, 0, 0).options(382).get("enabled").getAsBoolean());
    }

    @Test
    void limitsAreEnforcedBeforeAllocatingAnything() {
        var limits = new ScratchLimits(2, 20, 512);
        limits.check(8, 8, 8);
        limits.check(20, 1, 10);
        for (var size : new int[][]{{0, 1, 1}, {1, 1, -1}, {1, 21, 1}, {8, 8, 9}, {Integer.MAX_VALUE, 10, 10}}) {
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> limits.check(size[0], size[1], size[2]));
        }

        var args = limits.data();
        args.addProperty("maxVolume", -1);
        Assertions.assertThrows(IllegalArgumentException.class, () -> limits.update(args, true));
    }

    @Test
    void legacyDefaultsAreLiftedButCustomAndNewExplicitValuesSurvive(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.properties");
        var initial = ScratchLimits.read(file);
        assertEquals(0, initial.maxEdge());
        assertEquals(0L, initial.maxVolume());
        assertEquals(256, initial.maxDiskMiB());
        Files.writeString(file, "maxEdge=64\nmaxVolume=262144\nperPlayer=2\n");
        var migrated = ScratchLimits.read(file);
        migrated.check(2048, 382, 4096);
        assertEquals(2, migrated.perPlayer());
        Files.writeString(file, "maxEdge=64\nmaxVolume=100000\n");
        var custom = ScratchLimits.read(file);
        assertEquals(64, custom.maxEdge());
        assertEquals(100000L, custom.maxVolume());

        var explicit = new ScratchLimits(2, 64, 262144);
        explicit.store(file);
        assertEquals(explicit, ScratchLimits.read(file));
        var request = initial.data();
        request.addProperty("maxVolume", 8_000_000_000L);
        request.addProperty("maxDiskMiB", 512);
        var next = initial.update(request, false);
        next.store(file);
        assertEquals(next, ScratchLimits.read(file));
        next.check(10000, 200, 4000);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> next.check(10000, 201, 4000));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> next.check(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void presetsUseTheRealBuildHeightAndReserveBothBarriers() {
        var defaults = new ScratchLimits(4, 0, 0);
        var presets = defaults.options(382).getAsJsonObject("presets");
        assertEquals(8, presets.size());
        assertEquals("[1024,382,1024]", presets.get("1024").toString());
        assertEquals("[128,128,128]", presets.get("128").toString());
        var args = new JsonObject();
        args.addProperty("preset", "512");
        assertEquals(254, defaults.size(args, 254).getY());
        args.remove("preset");
        args.add("size", JsonParser.parseString("[512,255,512]"));
        Assertions.assertThrows(IllegalArgumentException.class, () -> defaults.size(args, 254));
    }

    @Test
    void cpuOverrunsMustBeSustainedAndLocal() {
        var cpu = new AtomicLong();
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
    void configuredTickLimitsRoundTripAndApplyDuringTheNextTick(@TempDir Path dir) throws Exception {
        var defaults = new ScratchLimits(4, 0, 0);
        var edits = defaults.data();
        edits.addProperty("maxUpdates", 64);
        edits.addProperty("cpuMillis", 2);
        var limits = defaults.update(edits, false);
        var file = dir.resolve("scratch.properties");
        limits.store(file);
        var actual = ScratchLimits.read(file);
        assertEquals(limits, actual);
        assertEquals(2, actual.options(382).get("cpuMillis").getAsInt());
        assertEquals(64, actual.options(382).get("maxUpdates").getAsInt());

        var cpu = new AtomicLong();
        var budget = new ScratchBudget(cpu::get);
        budget.configure(actual);
        budget.begin(true);
        assertEquals(true, budget.canLoad(31));
        assertEquals(false, budget.canLoad(32));
        assertEquals(false, budget.exceeded(64, false));
        assertEquals(true, budget.exceeded(65, true));
        budget.begin(false);
        cpu.addAndGet(16_000_000);
        assertEquals(true, budget.overTime());
        budget.configure(defaults);
        budget.begin(false);
        assertEquals(false, budget.exceeded(65, false));

        var fields = List.of("maxUpdates", "cpuMillis", "maxDiskMiB", "lifetimeMinutes", "requestsPer100Ticks");
        for (var key : fields) {
            for (var value : new int[]{0, -1}) {
                var invalid = edits.deepCopy();
                invalid.addProperty(key, value);
                Assertions.assertThrows(IllegalArgumentException.class,
                        () -> limits.update(invalid, false));
            }
        }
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
