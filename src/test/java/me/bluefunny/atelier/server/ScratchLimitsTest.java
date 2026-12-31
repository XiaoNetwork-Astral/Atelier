package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.minecraft.core.BlockPos;

final class ScratchLimitsTest {
    @Test
    void migratesOnlyTheLegacyOffSwitchAndDropsTheGlobalQuota(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier/scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        var defaults = ScratchLimits.read(file, legacy);
        assertEquals(4, defaults.perPlayer());
        assertEquals(10, defaults.lifetimeMinutes());
        assertEquals(10, defaults.queueMinutes());
        assertEquals(20, defaults.requestsPer100Ticks());
        assertEquals(12025L, defaults.deadline(25));
        assertEquals(12025L, defaults.queueDeadline(25));
        assertEquals(false, defaults.options(382).has("maxAreas"));
        assertTrue(Files.notExists(legacy));

        Files.delete(file);
        String customProperties = "perPlayer=20\nmaxAreas=1\nparallel=1\n";
        Files.writeString(legacy, customProperties);
        var custom = ScratchLimits.read(file, legacy);
        assertEquals(20, custom.perPlayer());
        assertEquals(false, custom.data().has("parallel"));
        assertEquals(false, custom.data().has("maxAreas"));
        assertEquals(custom, defaults.update(custom.data(), false));
        assertEquals(customProperties, Files.readString(legacy));
        Assertions.assertThrows(IllegalArgumentException.class, () -> new ScratchLimits(21, 0));

        for (String zero : List.of("0", "00", "-0")) {
            Files.delete(file);
            String shutdown = "perPlayer=4\nmaxAreas=" + zero + "\n";
            Files.writeString(legacy, shutdown);
            var disabled = ScratchLimits.read(file, legacy);
            assertEquals(0, disabled.perPlayer());
            assertEquals(false, disabled.enabled());
            assertEquals(false, Files.readString(file).contains("maxAreas"));
            assertEquals(disabled, ScratchLimits.read(file));
            assertEquals(shutdown, Files.readString(legacy));
        }
        for (String obsolete : List.of("", "invalid", "999999999999")) {
            Files.delete(file);
            Files.writeString(legacy, "perPlayer=7\nmaxDiskMiB=128\nmaxAreas=" + obsolete + "\n");
            var valid = ScratchLimits.read(file, legacy);
            assertEquals(7, valid.perPlayer());
            assertEquals(128, valid.maxDiskMiB());
        }
    }

    @Test
    void invalidConfigurationIsDistinctFromAnIntentionalShutdownAndCanBeReplaced(@TempDir Path dir)
            throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        String old = "perPlayer=20\n";
        Files.writeString(legacy, old);
        for (var invalid : List.of("perPlayer=-1\n", "cpuMillis=51\n", "nbtEdit=maybe\n", "maxChunks=-1\n",
                "queueMinutes=0\n", "queueMinutes=-1\n", "queueMinutes=1.5\n", "queueMinutes=2147483648\n",
                "queueMinutes=\n", "perPlayer=4.0\n", "perPlayer=\"4\"\n", "nbtEdit=\"true\"\n",
                "perPlayer=0\nperPlayer=20\n", "perPlayers=0\n", "# Missing scratch settings\n")) {
            Files.writeString(file, invalid);
            var failure = Assertions.assertThrows(ScratchLimits.InvalidConfiguration.class,
                    () -> ScratchLimits.read(file, legacy));
            assertNull(failure.sizeReviewSettings);
            assertEquals(invalid, Files.readString(file));
            assertEquals(old, Files.readString(legacy));
        }
        Assertions.assertThrows(ScratchLimits.InvalidConfiguration.class, () -> ScratchLimits.read(dir));

        var disabled = new ScratchLimits(0, 0);
        disabled.store(file);
        assertEquals(disabled, ScratchLimits.read(file, legacy));
        var enabled = new ScratchLimits(4, 0);
        enabled.store(file);
        assertEquals(enabled, ScratchLimits.read(file, legacy));
        assertEquals(old, Files.readString(legacy));
    }

    @Test
    void invalidLegacyLimitsDoNotCreateAReplacement(@TempDir Path dir) throws Exception {
        var file = dir.resolve("atelier/scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        for (String invalid : List.of("perPlayer=-1\nmaxAreas=0\n", "maxChunks=not-a-number\n",
                "nbtRiskAcknowledged=yes\n", "maxVolume=-1\n")) {
            Files.writeString(legacy, invalid);
            var failure = Assertions.assertThrows(ScratchLimits.InvalidConfiguration.class,
                    () -> ScratchLimits.read(file, legacy));
            assertNull(failure.sizeReviewSettings);
            assertTrue(Files.notExists(file));
            assertEquals(invalid, Files.readString(legacy));
        }
    }

    @Test
    void editedTomlOverridesOldLimitsAndStillRequiresNbtAcknowledgement(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        Files.writeString(legacy, "perPlayer=20\nmaxChunks=0\nnbtEdit=true\nnbtRiskAcknowledged=true\n");
        String edited = """
                # These limits are for this instance.
                perPlayer = 2 # occupied plots per player
                maxChunks = 1_024

                # Editing without consent must remain disabled.
                nbtEdit = true
                nbtRiskAcknowledged = false
                """;
        Files.writeString(file, edited);
        var limits = ScratchLimits.read(file, legacy);
        assertEquals(new ScratchLimits(2, 1_024), limits);
        assertEquals(edited, Files.readString(file));
    }

    @Test
    void appliesRollingRequestWindowsAndIndependentDraftClocks(@TempDir Path dir) throws Exception {
        var defaults = new ScratchLimits(4, 0);
        var recent = new ArrayDeque<Long>();
        for (int i = 0; i < 20; i++) {
            defaults.request(recent, i);
        }
        Assertions.assertThrows(IllegalStateException.class, () -> defaults.request(recent, 99));
        defaults.request(recent, 100);
        Assertions.assertThrows(IllegalStateException.class, () -> defaults.request(recent, 100));
        defaults.request(new ArrayDeque<>(), 100);

        var args = scratchRequest("""
                {"perPlayer":20,"requestsPer100Ticks":2,"lifetimeMinutes":5}
                """);
        var changed = defaults.update(args, false);
        assertEquals(12001L, changed.queueDeadline(1));
        var queued = changed.update(scratchRequest("{\"perPlayer\":20,\"queueMinutes\":11}"), false);
        var file = dir.resolve("scratch.toml");
        queued.store(file);
        var restored = ScratchLimits.read(file);
        assertEquals(queued, restored);

        var admin = restored.data();
        assertEquals(5, admin.get("lifetimeMinutes").getAsInt());
        assertEquals(11, admin.get("queueMinutes").getAsInt());
        assertEquals(6001L, restored.deadline(1));
        assertEquals(13207L, restored.queueDeadline(7));

        var options = restored.options(382);
        assertEquals(Set.of("perPlayer", "requestsPer100Ticks", "maxChunks", "maxDiskMiB", "cpuMillis",
                "usableHeight", "enabled", "presets"), options.keySet());
        assertEquals(20, options.get("perPlayer").getAsInt());
        assertEquals(2, options.get("requestsPer100Ticks").getAsInt());
        Assertions.assertThrows(IllegalStateException.class, () -> restored.request(recent, 101));
        restored.request(recent, 200);

        args.addProperty("lifetimeMinutes", Integer.MAX_VALUE);
        args.addProperty("queueMinutes", Integer.MAX_VALUE);
        var maximum = defaults.update(args, false);
        assertEquals(1200L * Integer.MAX_VALUE, maximum.deadline(0));
        assertEquals(1200L * Integer.MAX_VALUE, maximum.queueDeadline(0));
    }

    @Test
    void legacyFileWithCustomPlotLifetimeDefaultsOnlyTheQueue(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        Files.writeString(legacy, "lifetimeMinutes=37\n");
        var limits = ScratchLimits.read(file, legacy);
        assertEquals(37, limits.lifetimeMinutes());
        assertEquals(10, limits.queueMinutes());
        assertEquals(limits, ScratchLimits.read(file));
    }

    @Test
    void leaseDurationEditsRequirePositiveExactIntegers() {
        var limits = new ScratchLimits(4, 0);
        var request = limits.data();
        for (var key : List.of("lifetimeMinutes", "queueMinutes")) {
            for (var invalid : List.of("0", "-1", "1.5", "2147483648", "\"3\"", "null")) {
                request.add(key, JsonParser.parseString(invalid));
                Assertions.assertThrows(IllegalArgumentException.class, () -> limits.update(request, false),
                        key + "=" + invalid);
            }
            request.addProperty(key, 1);
        }
        var minimum = limits.update(request, false);
        assertEquals(1200L, minimum.deadline(0));
        assertEquals(1200L, minimum.queueDeadline(0));
    }

    @Test
    void needsConsentAndPrivilegeAndPreservesAcknowledgement(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        Files.writeString(legacy, "perPlayer=3\nmaxAreas=24\nnbtEdit=true\n");
        var initial = ScratchLimits.read(file, legacy);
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
    void advertisedAndRequestedPresetsRespectTheChunkQuota() {
        var limits = new ScratchLimits(1, 1);
        var presets = limits.options(384).getAsJsonObject("presets");
        assertEquals(Set.of("small", "medium"), presets.keySet());
        assertEquals(new BlockPos(16, 384, 16), limits.size(scratchRequest("{\"preset\":\"medium\"}"), 384));
        var large = scratchRequest("{\"preset\":\"large\"}");
        Assertions.assertThrows(IllegalArgumentException.class, () -> limits.size(large, 384));
        assertEquals(new BlockPos(32, 384, 32), ScratchLimits.allocation(large, 384));
        assertEquals(Set.of("small", "medium", "large"),
                new ScratchLimits(1, 4).options(384).getAsJsonObject("presets").keySet());
        var disabled = new ScratchLimits(0, 1).options(384);
        assertEquals(false, disabled.get("enabled").getAsBoolean());
        assertEquals(true, disabled.getAsJsonObject("presets").isEmpty());
    }

    @Test
    void countsXAndZChunksSeparatelyAndIgnoresHeight() {
        var one = new ScratchLimits(2, 1);
        var oneChunk = scratchRequest("{\"chunks\":[1,1]}");
        assertEquals(new BlockPos(16, 1, 16), one.size(oneChunk, 1));
        assertEquals(new BlockPos(16, 384, 16), one.size(oneChunk, 384));
        for (var raw : List.of("{\"chunks\":[0,1]}", "{\"chunks\":[1,-1]}", "{\"chunks\":[2,1]}",
                "{\"chunks\":[1,2]}")) {
            Assertions.assertThrows(IllegalArgumentException.class, () -> one.size(scratchRequest(raw), 384), raw);
        }
        Assertions.assertThrows(IllegalArgumentException.class, () -> one.size(oneChunk, 0));

        var two = new ScratchLimits(2, 2);
        assertEquals(new BlockPos(32, 384, 16), two.size(scratchRequest("{\"chunks\":[2,1]}"), 384));
        assertEquals(new BlockPos(16, 384, 32), two.size(scratchRequest("{\"chunks\":[1,2]}"), 384));
        assertEquals(new BlockPos(32, 1, 16), two.size(scratchRequest("{\"chunks\":[2,1]}"), 1));
        for (var raw : List.of("{\"chunks\":[2,2]}", "{\"chunks\":[3,1]}")) {
            Assertions.assertThrows(IllegalArgumentException.class, () -> two.size(scratchRequest(raw), 384), raw);
        }
    }

    @Test
    void countsLargestConvertibleFootprintWithoutOverflow() {
        var request = scratchRequest("{\"chunks\":[134217727,134217727]}");
        var size = new BlockPos(2_147_483_632, 384, 2_147_483_632);
        long chunks = 134_217_727L * 134_217_727;
        var unlimited = new ScratchLimits(2, 0);
        assertEquals(size, unlimited.size(request, 384));
        assertEquals(size, new ScratchLimits(2, chunks).size(request, 384));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> new ScratchLimits(2, chunks - 1).size(request, 384));
        for (var raw : List.of("{\"chunks\":[134217728,1]}", "{\"chunks\":[1,134217728]}",
                "{\"chunks\":[4294967297,1]}")) {
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> unlimited.size(scratchRequest(raw), 384), raw);
        }
    }

    @Test
    void legacyDefaultsAndExplicitZeroStayUnlimited(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        var initial = ScratchLimits.read(file);
        assertEquals(0L, initial.maxChunks());
        assertEquals(256, initial.maxDiskMiB());
        assertEquals(false, initial.data().has("maxEdge"));
        assertEquals(false, initial.data().has("maxVolume"));
        for (var caps : List.of("maxEdge=64\nmaxVolume=262144\n", "sizePolicy=2\nmaxEdge=0\nmaxVolume=0\n")) {
            Files.delete(file);
            Files.writeString(legacy, caps + "perPlayer=2\n");
            var migrated = ScratchLimits.read(file, legacy);
            assertEquals(0L, migrated.maxChunks());
            assertEquals(new BlockPos(2048, 384, 4096),
                    migrated.size(scratchRequest("{\"chunks\":[128,256]}"), 384));
            assertEquals(2, migrated.perPlayer());
        }
    }

    @Test
    void explicitLegacyCapsRequireReviewAndPreserveOtherSettings(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacyFile = dir.resolve("atelier-scratch.properties");
        for (var caps : List.of("sizePolicy=2\nmaxEdge=64\nmaxVolume=262144\n",
                "maxEdge=64\nmaxVolume=100000\n", "maxEdge=1\n", "maxVolume=100000\n")) {
            String legacy = caps + """
                    perPlayer=6
                    maxAreas=0
                    lifetimeMinutes=7
                    requestsPer100Ticks=9
                    cpuMillis=12
                    maxDiskMiB=128
                    nbtEdit=true
                    nbtRiskAcknowledged=true
                    """;
            Files.writeString(legacyFile, legacy);
            var failure = Assertions.assertThrows(ScratchLimits.InvalidConfiguration.class,
                    () -> ScratchLimits.read(file, legacyFile));
            assertTrue(Files.notExists(file));
            assertEquals(legacy, Files.readString(legacyFile));
            assertEquals(new ScratchLimits(0, 7, 10, 9, 0, true, true, 12, 128), failure.sizeReviewSettings);
            failure.sizeReviewSettings.store(file);
            assertEquals(failure.sizeReviewSettings, ScratchLimits.read(file, legacyFile));
            assertEquals(legacy, Files.readString(legacyFile));

            Files.delete(file);
            Files.writeString(legacyFile, legacy + "maxChunks=0\n");
            assertEquals(failure.sizeReviewSettings, ScratchLimits.read(file, legacyFile));
            Files.delete(file);
        }
    }

    @Test
    void configuredChunkQuotaRoundTripsAsANonnegativeLong(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var initial = ScratchLimits.read(file);
        var request = initial.data();
        for (var invalid : List.of("-1", "2.5", "9223372036854775808", "\"16\"")) {
            request.add("maxChunks", JsonParser.parseString(invalid));
            Assertions.assertThrows(IllegalArgumentException.class, () -> initial.update(request, false));
        }
        request.addProperty("maxChunks", Long.MAX_VALUE);
        request.addProperty("maxDiskMiB", 512);
        var next = initial.update(request, false);
        next.store(file);
        var restored = ScratchLimits.read(file);
        assertEquals(next, restored);
        assertEquals(Long.MAX_VALUE, restored.options(382).get("maxChunks").getAsLong());
        assertEquals(512, restored.maxDiskMiB());
    }

    @Test
    void everyPresetUsesWholeChunksAndTheFullBuildingHeight() {
        var defaults = new ScratchLimits(4, 0);
        var edges = Map.of("small", 16, "medium", 16, "large", 32, "huge", 64,
                "128", 128, "256", 256, "512", 512, "1024", 1024);
        for (int height : new int[]{384, 256}) {
            var options = defaults.options(height);
            assertEquals(height, options.get("usableHeight").getAsInt());
            var presets = options.getAsJsonObject("presets");
            assertEquals(edges.keySet(), presets.keySet());
            edges.forEach((name, edge) -> {
                var args = new JsonObject();
                args.addProperty("preset", name);
                assertEquals(new BlockPos(edge, height, edge), defaults.size(args, height));
                assertEquals(JsonParser.parseString("[%d,%d,%d]".formatted(edge, height, edge)), presets.get(name));
            });
        }
    }

    @Test
    void serverParsingRejectsInvalidFootprintsWithoutRejectingRoutingMetadata() {
        var routed = scratchRequest("""
                {"op":"allocate","conversation":"review","operator":3,"chunks":[2,3]}
                """);
        assertEquals(new BlockPos(32, 256, 48), ScratchLimits.allocation(routed, 256));
        for (var raw : List.of("{}", "{\"chunks\":[1,1],\"preset\":\"small\"}", "{\"chunks\":[1,1,1]}",
                "{\"chunks\":[\"1\",1]}", "{\"chunks\":[1,1.5]}", "{\"preset\":\"missing\"}", "{\"preset\":128}",
                "{\"size\":[16,256,16]}", "{\"size\":[16,256,16],\"chunks\":[1,1]}")) {
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ScratchLimits.allocation(scratchRequest(raw), 256), raw);
        }
    }

    private static JsonObject scratchRequest(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void sustainedCpuOverrunsRequireThreeConsecutiveFramesAndIgnoreWallTime() {
        var cpu = new AtomicLong();
        var wall = new AtomicLong();
        var budget = new ScratchBudget(cpu::get, wall::get);
        long[] elapsed = {4_000_001, 4_000_001, 4_000_000, 4_000_001, 4_000_001, 4_000_001};
        int[] slow = {1, 2, 0, 1, 2, 3};
        for (int i = 0; i < elapsed.length; i++) {
            cpu.addAndGet(200_000_000);
            wall.addAndGet(200_000_000);
            budget.begin(false);
            cpu.addAndGet(elapsed[i]);
            wall.addAndGet(100_000_000);
            assertEquals(slow[i] == 3, budget.overTime());
            assertEquals(slow[i] == 3, budget.overTime());
            assertEquals(slow[i], budget.slowFrames());
            assertEquals(elapsed[i], budget.elapsedNanos());
            assertEquals("thread_cpu", budget.timingSource());
        }

        budget.resetRun();
        assertNull(budget.timingSource());
        budget.begin(false);
        cpu.addAndGet(4_000_001);
        assertEquals(false, budget.overTime());
        assertEquals(1, budget.slowFrames());
    }

    @Test
    void initializationYieldsAtTwiceTheLimitAndAFrameSpikeStopsAtEightTimes() {
        var cpu = new AtomicLong();
        var budget = new ScratchBudget(cpu::get, cpu::get);
        budget.begin(true);
        cpu.addAndGet(7_999_999);
        assertEquals(true, budget.canLoad());
        cpu.incrementAndGet();
        assertEquals(false, budget.canLoad());
        cpu.addAndGet(40_000_000);
        assertEquals(false, budget.overTime());
        assertEquals(0, budget.slowFrames());

        budget.begin(false);
        cpu.addAndGet(31_999_999);
        assertEquals(false, budget.overTime());
        cpu.incrementAndGet();
        assertEquals(true, budget.overTime());
        assertEquals(1, budget.slowFrames());
    }

    @Test
    void missingCpuClockLimitsOnlyTheSynchronousElapsedInterval() {
        var wall = new AtomicLong();
        var budget = new ScratchBudget(() -> -1, wall::get);
        for (int frame = 1; frame <= 3; frame++) {
            wall.addAndGet(500_000_000);
            budget.begin(false);
            wall.addAndGet(4_000_001);
            assertEquals(frame == 3, budget.overTime());
            assertEquals(4_000_001, budget.elapsedNanos());
            assertEquals("callback_elapsed", budget.timingSource());
        }

        budget.begin(true);
        wall.addAndGet(8_000_000);
        assertEquals(false, budget.canLoad());
        assertEquals(false, budget.overTime());
    }

    @Test
    void losingCpuClockUsesTheWholeCallbackAndCanRecoverNextFrame() {
        var cpu = new AtomicLong(10_000_000);
        var wall = new AtomicLong();
        var budget = new ScratchBudget(() -> {
            if (cpu.get() < 0) {
                throw new UnsupportedOperationException();
            }
            return cpu.get();
        }, wall::get);
        budget.begin(false);
        cpu.addAndGet(1_000_000);
        wall.addAndGet(10_000_000);
        assertEquals(false, budget.overTime());
        assertEquals("thread_cpu", budget.timingSource());

        cpu.decrementAndGet();
        wall.addAndGet(21_999_999);
        assertEquals(false, budget.overTime());
        assertEquals(31_999_999, budget.elapsedNanos());
        assertEquals("callback_elapsed", budget.timingSource());
        cpu.addAndGet(10_000_000);
        wall.incrementAndGet();
        assertEquals(true, budget.overTime());
        assertEquals(32_000_000, budget.elapsedNanos());

        budget.begin(false);
        cpu.set(-1);
        wall.addAndGet(4_000_000);
        assertEquals(false, budget.overTime());
        assertEquals("callback_elapsed", budget.timingSource());
        assertEquals(0, budget.slowFrames());

        cpu.set(30_000_000);
        budget.begin(false);
        cpu.addAndGet(1_000_000);
        wall.addAndGet(100_000_000);
        assertEquals(false, budget.overTime());
        assertEquals(1_000_000, budget.elapsedNanos());
        assertEquals("thread_cpu", budget.timingSource());
    }

    @Test
    void cpuLimitRoundTripsAndObsoleteOperationLimitIsIgnored(@TempDir Path dir) throws Exception {
        var file = dir.resolve("scratch.toml");
        var legacy = dir.resolve("atelier-scratch.properties");
        Files.writeString(legacy, "cpuMillis=2\nmaxUpdates=invalid\n");
        var limits = ScratchLimits.read(file, legacy);
        assertEquals(2, limits.cpuMillis());
        var edits = limits.data();
        edits.addProperty("maxUpdates", -1);
        assertEquals(limits, limits.update(edits, false));
        assertEquals(false, Files.readString(file).contains("maxUpdates"));
        var actual = ScratchLimits.read(file);
        assertEquals(limits, actual);
        assertEquals(2, actual.options(382).get("cpuMillis").getAsInt());
        assertEquals(false, actual.options(382).has("maxUpdates"));

        var cpu = new AtomicLong();
        var budget = new ScratchBudget(cpu::get, cpu::get);
        budget.configure(actual);
        budget.begin(true);
        cpu.addAndGet(4_000_000);
        assertEquals(false, budget.canLoad());
        budget.begin(false);
        cpu.addAndGet(16_000_000);
        assertEquals(true, budget.overTime());
        budget.configure(new ScratchLimits(4, 0));
        budget.begin(false);
        cpu.addAndGet(16_000_000);
        assertEquals(false, budget.overTime());
        assertEquals(1, budget.slowFrames());

        for (var key : List.of("cpuMillis", "maxDiskMiB", "requestsPer100Ticks")) {
            for (var value : new int[]{0, -1}) {
                var invalid = edits.deepCopy();
                invalid.addProperty(key, value);
                Assertions.assertThrows(IllegalArgumentException.class,
                        () -> limits.update(invalid, false));
            }
        }
    }

    @Test
    void settingCapacityToZeroDoesNotDiscardNbtPolicyOrConsent(@TempDir Path dir) throws Exception {
        var initial = new ScratchLimits(4, 0);
        var request = initial.data();
        request.addProperty("perPlayer", 0);
        request.addProperty("nbtEdit", true);
        request.addProperty("acceptNbtRisk", true);
        var file = dir.resolve("scratch.toml");
        initial.update(request, true).store(file);

        var restored = ScratchLimits.read(file);
        assertEquals(false, restored.options(382).get("enabled").getAsBoolean());
        assertEquals(true, restored.nbtEdit());
        request = restored.data();
        request.addProperty("perPlayer", 1);
        assertEquals(true, restored.update(request, false).options(382).get("enabled").getAsBoolean());
    }
}
