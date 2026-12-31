package me.bluefunny.atelier.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.mixin.ScratchServerAccess;
import me.bluefunny.atelier.protocol.Values;

/** Observe a disposable integrated server only. The production mod has no fault-injection packet. */
public final class ScratchFaultProbe {
    private ScratchFaultProbe() {
    }

    private static void requireTestWorld(MinecraftServer server) {
        if (!server.getWorldData().getLevelName().startsWith("atelier-test-")) {
            throw new AssertionError("Unexpected test world");
        }
    }

    private static ScratchLevel level(MinecraftServer server) {
        requireTestWorld(server);
        var levels = ((ScratchServerAccess) server).atelier$levels().values();
        var active = levels.stream().filter(ScratchLevel.class::isInstance)
                .map(ScratchLevel.class::cast).toList();
        if (active.size() != 1) {
            throw new AssertionError("Expected one owner-scoped dimension, found " + active.size());
        }

        return active.getFirst();
    }

    public static JsonObject observe(MinecraftServer server, boolean fail) {
        var level = level(server);
        var result = new JsonObject();
        result.addProperty("dimension", level.dimension().toString());
        result.addProperty("firstUnloaded", level.getChunkSource().getChunkNow(128, 128) == null);
        if (fail) {
            if (level.setBlock(new BlockPos(0, 64, 0), Blocks.STONE.defaultBlockState(), 3)) {
                throw new AssertionError("Unowned block write");
            }

            level.fault("verification", new IllegalStateException("simulated mod error"));
        }
        return result;
    }

    public static void chunkQuota(MinecraftServer server) {
        requireTestWorld(server);
        var player = server.getPlayerList().getPlayers().getFirst();
        try {
            var directory = Files.createTempDirectory("atelier-chunk-quota-");
            var config = directory.resolve("scratch.toml");
            var legacy = directory.resolve("atelier-scratch.properties");
            var space = new ScratchSpace(config, directory.getParent(), legacy);
            try {
                chunkQuota(space, player, config, legacy);
            } finally {
                space.leave(null);
                Files.deleteIfExists(config);
                Files.deleteIfExists(legacy);
                Files.delete(directory);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void chunkQuota(ScratchSpace space, ServerPlayer player, Path config, Path legacyConfig)
            throws IOException {
        String legacy = """
                sizePolicy=2
                maxEdge=64
                maxVolume=262144
                perPlayer=1
                lifetimeMinutes=7
                requestsPer100Ticks=9
                cpuMillis=12
                maxDiskMiB=128
                nbtEdit=true
                nbtRiskAcknowledged=true
                """;
        Files.writeString(legacyConfig, legacy);
        var site = new Worksite(player);
        var info = new JsonObject();
        info.addProperty("op", "limits");
        var pending = space.manage(player, new JsonObject());
        var unavailable = space.call(player, site, info).join();
        var expected = new ScratchLimits(1, 7, 10, 9, 0, true, true, 12, 128);
        var pendingValues = expected.data();
        pendingValues.remove("maxChunks");
        if (!Values.flag(pending, "sizeReviewRequired", false) || Values.flag(pending, "diskReviewRequired", true)
                || !"configuration_unavailable".equals(Values.required(pending, "reason"))
                || !"settings".equals(Values.required(pending, "recovery"))
                || !pendingValues.equals(pending.get("limits")) || !Values.flag(pending, "nbtAcknowledged", false)
                || Values.flag(unavailable, "enabled", true) || unavailable.has("maxChunks")
                || unavailable.has("lifetimeMinutes") || unavailable.has("queueMinutes")
                || !unavailable.getAsJsonObject("presets").isEmpty()) {
            throw new AssertionError("Legacy size policy did not fail closed: " + pending + " / " + unavailable);
        }

        var draft = new JsonObject();
        draft.addProperty("op", "allocate");
        draft.addProperty("conversation", "chunk-quota");
        draft.addProperty("preset", "medium");
        expectQuotaRejection(() -> space.call(player, site, draft).join(), "configuration is unavailable");

        var save = new JsonObject();
        save.addProperty("op", "save");
        save.addProperty("perPlayer", 1);
        save.add("revision", pending.get("revision"));
        expectQuotaRejection(() -> space.manage(player, save), "Choose maxChunks");
        save.addProperty("maxChunks", -1);
        expectQuotaRejection(() -> space.manage(player, save), "non-negative integer");
        save.addProperty("maxChunks", 0);
        save.addProperty("retryDiskMeasurement", true);
        expectQuotaRejection(() -> space.manage(player, save), "retrying storage measurement");
        if (!Files.notExists(config) || !legacy.equals(Files.readString(legacyConfig))
                || !pending.equals(space.manage(player, new JsonObject()))) {
            throw new AssertionError("Rejected save changed a pending legacy configuration");
        }

        save.remove("retryDiskMeasurement");
        var reviewed = space.manage(player, save);
        if (Values.flag(reviewed, "sizeReviewRequired", true) || reviewed.has("reason")
                || !expected.data().equals(reviewed.get("limits"))
                || !expected.equals(ScratchLimits.read(config, legacyConfig))
                || !legacy.equals(Files.readString(legacyConfig))) {
            throw new AssertionError("Explicit unlimited review discarded settings: " + reviewed);
        }

        save.addProperty("maxChunks", 2);
        save.add("revision", reviewed.get("revision"));
        space.manage(player, save);
        var available = space.call(player, site, info).join();
        var presets = available.getAsJsonObject("presets");
        int height = player.level().dimensionType().height();
        var singleChunk = Values.point(new BlockPos(16, height, 16));
        if (Values.whole(available, "maxChunks", -1) != 2 || presets.size() != 2
                || Values.whole(available, "usableHeight", -1) != height
                || !singleChunk.equals(presets.get("small")) || !singleChunk.equals(presets.get("medium"))) {
            throw new AssertionError("Incorrect chunk quota or advertised presets: " + available);
        }

        draft.addProperty("preset", "large");
        expectQuotaRejection(() -> space.call(player, site, draft).join(), "administrator's scratch limits");
        draft.remove("preset");
        draft.add("chunks", JsonParser.parseString("[2,1]"));
        var ready = space.call(player, site, draft).join();
        if (Values.flag(ready, "queued", true) || !BlockPos.ZERO.equals(Values.point(ready, "from"))
                || !new BlockPos(31, height - 1, 15).equals(Values.point(ready, "to"))) {
            throw new AssertionError("An in-budget draft did not allocate two whole chunks at full height: " + ready);
        }

        draft.add("chunks", JsonParser.parseString("[2,2]"));
        expectQuotaRejection(() -> space.call(player, site, draft).join(), "administrator's scratch limits");
        draft.remove("chunks");
        draft.addProperty("preset", "medium");
        var queued = space.call(player, site, draft).join();
        if (!Values.flag(queued, "queued", false)) {
            throw new AssertionError("An in-budget preset did not queue: " + queued);
        }

        var lease = new JsonObject();
        lease.addProperty("op", "release");
        lease.addProperty("conversation", "chunk-quota");
        lease.add("lease", ready.get("lease"));
        space.call(player, site, lease).join();
        lease.addProperty("op", "read");
        lease.add("lease", queued.get("lease"));
        var promoted = space.call(player, site, lease).join();
        if (Values.flag(promoted, "queued", true) || !queued.get("lease").equals(promoted.get("lease"))
                || !BlockPos.ZERO.equals(Values.point(promoted, "from"))
                || !new BlockPos(15, height - 1, 15).equals(Values.point(promoted, "to"))) {
            throw new AssertionError(
                    "An over-budget request entered the queue or the valid preset changed: " + promoted);
        }
    }

    private static void expectQuotaRejection(Runnable action, String reason) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            if (!rejected.getMessage().contains(reason)) {
                throw rejected;
            }
            return;
        }
        throw new AssertionError("Expected rejection for " + reason);
    }

    private static JsonObject confirmedDestroy(JsonObject row) {
        var args = new JsonObject();
        args.addProperty("op", "destroy");
        args.add("lease", row.get("lease"));
        args.add("destroyVersion", row.get("destroyVersion"));
        return args;
    }

    public static final class CreationRetry implements AutoCloseable {
        private static final String PRIVATE_ROOT = "private-creation-root";
        private final MinecraftServer server;
        private final ServerPlayer player;
        private final Path sandbox;
        private final Path root;
        private final ScratchSpace space;
        private final Worksite site;
        private final JsonObject request = new JsonObject();
        private long retryAt;
        private JsonObject held;

        public CreationRetry(MinecraftServer server) {
            if (!server.getWorldData().getLevelName().startsWith("atelier-test-")) {
                throw new AssertionError("Unexpected test world");
            }
            this.server = server;
            player = server.getPlayerList().getPlayers().getFirst();
            try {
                sandbox = Files.createTempDirectory("atelier-creation-test-");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            root = sandbox.resolve(PRIVATE_ROOT);
            space = new ScratchSpace(sandbox.resolve("scratch.toml"), root);
            site = new Worksite(player);
            request.addProperty("conversation", "creation-retry");
        }

        public JsonObject begin() {
            try {
                // A regular file cannot be the parent of a new temporary directory.
                Files.createFile(root);
                request.addProperty("preset", "small");
                retryAt = server.overworld().getGameTime() + 20;
                var queued = call("allocate");
                request.add("lease", queued.get("lease"));
                expectCreationFailure(queued, "waiting_space", 20);
                expectCreationFailure(call("read"), "waiting_space", 20);

                var listed = entry("list");
                var destroy = confirmedDestroy(listed);
                var frozen = entry("freeze");
                expectHeld(frozen, "player", true);
                expectStaleDestroy(destroy, frozen);
                var requeued = entry("resume");
                if (requeued.get("allocated").getAsBoolean()) {
                    throw new AssertionError("Resume bypassed the creation backoff: " + requeued);
                }
                expectStaleDestroy(destroy, requeued);
                expectCreationFailure(call("read"), "waiting_space", 20);

                var denied = new AtomicReference<>(player);
                PermissionCheckEvent.EVENT.register((source, node) -> {
                    var owner = denied.get();
                    return owner != null && source instanceof CommandSourceStack stack && stack.getEntity() == owner
                            && node.equals("atelier.scratch.use")
                                    ? TriState.FALSE
                                    : TriState.DEFAULT;
                });
                try {
                    var world = server.overworld();
                    space.advance(world, world.getGameTime());
                    expectHeld(entry("list"), "permissions_changed", false);
                    try {
                        entry("resume");
                        throw new AssertionError("Resume accepted without scratch access");
                    } catch (IllegalStateException expected) {
                        if (!expected.getMessage().contains("until access or storage is restored")) {
                            throw expected;
                        }
                    }
                } finally {
                    denied.set(null);
                }

                Files.delete(root);
                Files.createDirectory(root);
                held = entry("list");
                expectHeld(held, "permissions_changed", true);
                return listed;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        public boolean finish() {
            var world = server.overworld();
            long now = world.getGameTime();
            if (now < retryAt) {
                return false;
            }
            var due = entry("list");
            if (due.get("retryTicks").equals(held.get("retryTicks"))
                    || !due.get("destroyVersion").equals(held.get("destroyVersion"))) {
                throw new AssertionError("The retry clock changed the destruction confirmation: " + due);
            }
            space.advance(world, now);
            expectHeld(entry("list"), "permissions_changed", true);
            expectCreationFailure(call("read"), "frozen", 0);

            var resumed = entry("resume");
            var ready = call("read");
            if (!resumed.get("allocated").getAsBoolean() || !"ready".equals(Values.required(ready, "state"))
                    || !request.get("lease").equals(ready.get("lease")) || ready.has("reason")
                    || ready.has("retryTicks") || ready.get("queued").getAsBoolean()
                    || ready.get("elapsed").getAsInt() != 0 || ready.get("resultReady").getAsBoolean()) {
                throw new AssertionError("The same lease was not assigned cleanly after authorized resume: " + ready);
            }
            call("release");
            return true;
        }

        private JsonObject call(String operation) {
            request.addProperty("op", operation);
            return space.call(player, site, request).join();
        }

        private JsonObject entry(String operation) {
            request.addProperty("op", operation);
            return onlyLease(space.manage(player, request));
        }

        private JsonObject onlyLease(JsonObject reply) {
            var entries = reply.getAsJsonArray("entries");
            if (entries.size() != 1 || !request.get("lease").equals(entries.get(0).getAsJsonObject().get("lease"))) {
                throw new AssertionError("Expected the only queued lease: " + entries);
            }
            return entries.get(0).getAsJsonObject();
        }

        private void expectStaleDestroy(JsonObject destroy, JsonObject expected) {
            var reply = space.manage(player, destroy);
            if (!Values.flag(reply, "destroyConflict", false)
                    || !expected.get("destroyVersion").equals(onlyLease(reply).get("destroyVersion"))) {
                throw new AssertionError("An obsolete destroy did not refresh the current lease: " + reply);
            }
        }

        private static void expectHeld(JsonObject entry, String reason, boolean mayResume) {
            if (!"frozen".equals(Values.required(entry, "state"))
                    || !reason.equals(Values.required(entry, "freezeReason"))
                    || entry.get("allocated").getAsBoolean() || entry.get("mayResume").getAsBoolean() != mayResume) {
                throw new AssertionError("Unexpected frozen lease status: " + entry);
            }
        }

        private static void expectCreationFailure(JsonObject receipt, String state, long ticks) {
            if (!state.equals(Values.required(receipt, "state"))
                    || !"storage_creation_failed".equals(Values.required(receipt, "reason"))
                    || !"retry".equals(Values.required(receipt, "recovery"))
                    || receipt.get("retryTicks").getAsLong() != ticks || !receipt.get("queued").getAsBoolean()
                    || !Values.flag(receipt, "statusOnly", false) || receipt.toString().contains(PRIVATE_ROOT)) {
                throw new AssertionError("Unexpected temporary directory failure receipt: " + receipt);
            }
        }

        @Override
        public void close() {
            try {
                space.leave(null);
            } finally {
                try {
                    ScratchDisk.discard(sandbox);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }
    }

    public static void sparsePlot(MinecraftServer server, BlockBox displayBox) {
        var level = level(server);
        var near = new BlockPos(displayBox.min().getX(), displayBox.min().getY(), -displayBox.max().getZ() - 1);
        var far = near.offset(displayBox.sizeX() - 1, displayBox.sizeY() - 1, displayBox.sizeZ() - 1);
        if (near.getY() != level.getMinBuildHeight()
                || far.getY() != level.getMinBuildHeight() + level.dimensionType().height() - 1) {
            throw new AssertionError("The physical plot did not fill the original build height: " + displayBox);
        }

        var middle = near.offset(512, 0, 512);
        if (level.getChunkSource().getChunkNow(middle.getX() >> 4, middle.getZ() >> 4) != null) {
            throw new AssertionError("Empty central chunk was loaded");
        }

        if (!level.getBlockState(far).is(Blocks.GOLD_BLOCK) || !level.getBlockState(near).is(Blocks.STONE)) {
            throw new AssertionError("The physical plot did not preserve both exact interior corners: " + displayBox);
        }

        for (var pos : List.of(near.west(), near.below(), near.north(), far.east(), far.above(), far.south())) {
            if (!level.getBlockState(pos).isAir()) {
                throw new AssertionError("A plot wrote outside its bounds at " + pos + " for " + displayBox);
            }
        }
    }

    private static Path measured;

    private static Field diskField;
    private static ScratchDisk originalDisk;
    private static Path measurementRoot;

    public static JsonObject exhaustMeasurement(MinecraftServer server, int limitMiB) {
        var level = level(server);
        try {
            diskField = ScratchLevel.class.getDeclaredField("disk");
            diskField.setAccessible(true);
            originalDisk = (ScratchDisk) diskField.get(level);
            measurementRoot = Files.createTempFile(level.directory, "measurement-test-", ".root");
            // Exercise the real filesystem scanner while advancing only its retry clock.
            diskField.set(level, new ScratchDisk(measurementRoot, Runnable::run));
            int tick = server.getTickCount();
            for (int elapsed = 0; elapsed < 500 && !level.diskRetryExhausted(); elapsed++) {
                level.checkDisk(tick + elapsed, limitMiB);
            }
            if (!level.diskRetryExhausted()) {
                throw new AssertionError("Measurement retries did not exhaust");
            }

            Files.delete(measurementRoot);
            Files.createDirectory(measurementRoot);
            Files.write(measurementRoot.resolve("sidecar"), new byte[257]);
            var result = new JsonObject();
            level.describeDisk(result);
            return result;
        } catch (IOException | ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    public static JsonObject verifyMeasurement(MinecraftServer server) {
        var level = level(server);
        var result = new JsonObject();
        level.describeDisk(result);
        if (level.diskPause() != null || !result.has("diskUsedBytes")
                || result.get("diskUsedBytes").getAsLong() != 257) {
            throw new AssertionError("The repaired root was not measured: " + result);
        }
        try {
            diskField.set(level, originalDisk);
            ScratchDisk.discard(measurementRoot);
            diskField = null;
            originalDisk = null;
            measurementRoot = null;
        } catch (IOException | ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
        return result;
    }

    public static JsonObject exceedQuota(MinecraftServer server) {
        var level = level(server);
        measured = level.directory;
        var result = new JsonObject();
        result.addProperty("dimension", level.dimension().toString());
        exceedQuota(measured);
        return result;
    }

    private static void exceedQuota(Path directory) {
        try {
            var folder = Files.createDirectory(directory.resolve("test-sidecars"));
            var bytes = new byte[600 * 1024];
            Files.write(folder.resolve("first.bin"), bytes);
            Files.write(directory.resolve("second.bin"), bytes);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    public static void administratorFreeze(ServerPlayer owner, ServerPlayer administrator) {
        try {
            var config = Files.createTempDirectory("atelier-remote-freeze-").resolve("scratch.toml");
            try {
                var space = new ScratchSpace(config);
                try {
                    administratorFreeze(space, owner, administrator);
                } finally {
                    space.leave(null);
                }
            } finally {
                Files.deleteIfExists(config);
                Files.deleteIfExists(config.getParent());
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not create isolated scratch settings", failure);
        }
    }

    private static void administratorFreeze(ScratchSpace space, ServerPlayer owner, ServerPlayer administrator) {
        var server = owner.level().getServer();
        var world = server.overworld();
        var ownerId = owner.getUUID();
        var administratorId = administrator.getUUID();
        var active = new AtomicBoolean(true);
        var revoked = new AtomicBoolean();
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!active.get() || !(source instanceof CommandSourceStack stack)
                    || !(stack.getEntity() instanceof ServerPlayer player)) {
                return TriState.DEFAULT;
            }

            if ("atelier.scratch.manage".equals(node)) {
                if (administratorId.equals(player.getUUID())) {
                    return TriState.TRUE;
                }
                if (ownerId.equals(player.getUUID())) {
                    return TriState.FALSE;
                }
            }
            return revoked.get() && ownerId.equals(player.getUUID()) && "atelier.scratch.use".equals(node)
                    ? TriState.FALSE
                    : TriState.DEFAULT;
        });

        try {
            var site = new Worksite(owner);
            var allocate = JsonParser.parseString("""
                    {"op":"allocate","chunks":[1,1],"conversation":"admin-freeze","conversationTitle":"Private"}
                    """).getAsJsonObject();
            var lease = space.call(owner, site, allocate).join().get("lease");
            var write = JsonParser.parseString("""
                    {"op":"write","conversation":"admin-freeze","parts":[{"block":"diamond_block","from":[0,0,0]}]}
                    """).getAsJsonObject();
            write.add("lease", lease);
            var pending = space.call(owner, site, write);
            for (int i = 0; i < 5 && !pending.isDone(); i++) {
                space.advance(world, world.getGameTime());
            }
            if (!pending.isDone() || !"ready".equals(Values.required(pending.join(), "state"))) {
                throw new AssertionError("Could not stage the administrator freeze fixture");
            }

            var read = new JsonObject();
            read.add("lease", lease);
            read.addProperty("conversation", "admin-freeze");
            read.addProperty("op", "read");
            var before = space.call(owner, site, read).join();
            if (!before.getAsJsonArray("blocks").toString().contains("minecraft:diamond_block")) {
                throw new AssertionError("Missing private draft block: " + before);
            }

            var remote = new JsonObject();
            remote.addProperty("owner", ownerId.toString());
            remote.add("lease", lease);
            remote.addProperty("op", "freeze");
            managedFreeze(space.manage(administrator, remote), "administrator_frozen", true);
            var modelResume = read.deepCopy();
            modelResume.addProperty("op", "resume");
            expectQuotaRejection(() -> space.call(owner, site, modelResume).join(), "protected freeze");
            var modelStop = read.deepCopy();
            modelStop.addProperty("op", "stop");
            expectQuotaRejection(() -> space.call(owner, site, modelStop).join(), "Draft frozen");
            revoked.set(true);

            var denied = space.call(owner, site, read).join();
            freezeStatus(denied, "access_revoked", "permissions_changed");
            if (!Values.flag(denied, "statusOnly", false) || denied.has("blocks") || denied.has("updates")
                    || denied.has("snbt")) {
                throw new AssertionError("Revocation exposed draft content: " + denied);
            }
            remote.addProperty("op", "list");
            var entry = managedFreeze(space.manage(administrator, remote), "access_revoked", false);
            if (!Values.flag(entry, "statusOnly", false) || entry.has("title") || entry.has("size")
                    || entry.has("chunks") || entry.has("from") || entry.has("to")) {
                throw new AssertionError("Revocation exposed draft metadata: " + entry);
            }
            remote.addProperty("op", "resume");
            cannotResume(space, administrator, remote, "Scratch cannot resume until access or storage is restored");

            revoked.set(false);
            var restored = space.call(owner, site, read).join();
            freezeStatus(restored, "permissions_changed", "permissions_changed");
            expectQuotaRejection(() -> space.call(owner, site, modelResume).join(), "Scratch access changed");
            expectQuotaRejection(() -> space.call(owner, site, modelStop).join(), "Scratch access changed");
            if (!before.get("blocks").equals(restored.get("blocks"))) {
                throw new AssertionError("Restored access did not recover the retained design: " + restored);
            }
            var local = new JsonObject();
            local.addProperty("op", "list");
            local.add("lease", lease);
            managedFreeze(space.manage(owner, local), "permissions_changed", false);
            local.addProperty("op", "resume");
            cannotResume(space, owner, local, "An administrator froze this trial");

            remote.addProperty("op", "list");
            managedFreeze(space.manage(administrator, remote), "permissions_changed", true);
            remote.addProperty("op", "resume");
            space.manage(administrator, remote);
            var resumed = space.call(owner, site, read).join();
            if (!"ready".equals(Values.required(resumed, "state")) || resumed.has("reason")
                    || resumed.has("freezeReason") || !before.get("blocks").equals(resumed.get("blocks"))) {
                throw new AssertionError("Administrator did not resume the retained draft: " + resumed);
            }
        } finally {
            active.set(false);
        }
    }

    private static void freezeStatus(JsonObject status, String reason, String freeze) {
        if (!"frozen".equals(Values.required(status, "state")) || !reason.equals(Values.required(status, "reason"))
                || !freeze.equals(Values.required(status, "freezeReason"))
                || !"administrator".equals(Values.required(status, "recovery"))) {
            throw new AssertionError("Incorrect freeze status: " + status);
        }
    }

    private static JsonObject managedFreeze(JsonObject list, String reason, boolean mayResume) {
        var entries = list.getAsJsonArray("entries");
        if (!Values.flag(list, "allowed", false) || entries.size() != 1) {
            throw new AssertionError("Expected one remotely managed draft: " + list);
        }
        var entry = entries.get(0).getAsJsonObject();
        freezeStatus(entry, reason, "administrator_frozen".equals(reason) ? "administrator" : "permissions_changed");
        if (!entry.get("adminFrozen").getAsBoolean() || entry.get("mayResume").getAsBoolean() != mayResume) {
            throw new AssertionError("Incorrect freeze enforcement: " + entry);
        }
        return entry;
    }

    private static void cannotResume(ScratchSpace space, ServerPlayer player, JsonObject args, String message) {
        try {
            space.manage(player, args);
            throw new AssertionError("Unexpected resume: " + args);
        } catch (IllegalStateException expected) {
            if (!message.equals(expected.getMessage())) {
                throw expected;
            }
        }
    }

    public static boolean discarded() {
        return measured != null && Files.notExists(measured);
    }

    public static final class Lifecycle {
        private enum Phase {
            RELEASE,
            HEALTHY,
            EXPIRE,
            EMPTY,
            RETRY
        }

        private final MinecraftServer server;
        private final Path config;
        private final ScratchSpace space;
        private final ServerPlayer player;
        private final Worksite site;
        private final String session = UUID.randomUUID().toString();
        private final UUID released = UUID.randomUUID();
        private final UUID destroyed = UUID.randomUUID();
        private final UUID expired = UUID.randomUUID();
        private JsonObject first;
        private JsonObject second;
        private ScratchLevel level;
        private Phase phase;
        private long timeout;
        private long deadline;
        private long releasedAt;
        private long expiredAt;

        public Lifecycle(MinecraftServer server) {
            requireTestWorld(server);
            this.server = server;
            player = server.getPlayerList().getPlayers().getFirst();
            site = new Worksite(player);
            try {
                config = Files.createTempDirectory("atelier-scratch-lifecycle-").resolve("scratch.toml");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            space = new ScratchSpace(config);
            try {
                limit(1);
                first = allocate(session, released);
                second = allocate(session, destroyed);
                start(Phase.RELEASE, true);
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        public boolean tick() {
            var world = server.overworld();
            space.maintain(server);
            long now = world.getGameTime();
            if (now > timeout) {
                throw new AssertionError("Scratch lifecycle timed out during " + phase);
            }
            if (phase != Phase.RETRY && !Files.notExists(level.directory)) {
                return false;
            }

            switch (phase) {
                case RELEASE -> {
                    fault(2);
                    var unconfirmed = space.manage(player, operation("destroy", second));
                    check(Values.flag(unconfirmed, "destroyConflict", false)
                            && unconfirmed.getAsJsonArray("entries").size() == 2, unconfirmed);
                    var removed = space.manage(player, confirmedDestroy(managed(second)));
                    check(!removed.has("destroyConflict") && removed.getAsJsonArray("entries").size() == 1, removed);
                    limit(256);
                    fault(1);
                    release(session, first);
                    clear(256);
                    releasedAt = now;
                    var independentScope = UUID.randomUUID().toString();
                    var independent = allocate(independentScope, released);
                    check(!independent.get("lease").equals(first.get("lease")), independent);
                    start(Phase.HEALTHY, false);
                    release(independentScope, independent);
                }
                case HEALTHY -> {
                    check(!level.failed() && now - releasedAt > 100, "Healthy world did not idle out");
                    clear(256);
                    consumed(released);
                    consumed(destroyed);
                    limit(1);
                    first = allocate(session, expired);
                    deadline = new ScratchLimits(4, 0).deadline(now);
                    start(Phase.EXPIRE, true);
                }
                case EXPIRE -> {
                    fault(1);
                    // Advance only this lease clock to the expiry boundary, not the live server clock.
                    space.advance(world, deadline - 1);
                    fault(1);
                    var before = managed(first);
                    check(!Values.flag(before, "expired", true), before);
                    var destroy = confirmedDestroy(before);
                    space.advance(world, deadline);
                    var conflict = space.manage(player, destroy);
                    var entries = conflict.getAsJsonArray("entries");
                    check(Values.flag(conflict, "destroyConflict", false) && entries.size() == 1, conflict);
                    var retained = entries.get(0).getAsJsonObject();
                    check(first.get("lease").equals(retained.get("lease"))
                            && "frozen".equals(Values.required(retained, "state"))
                            && Values.flag(retained, "expired", false) && retained.get("remaining").getAsInt() == 0
                            && !retained.has("renewVersion"), retained);
                    var lookup = space.call(player, site, request(session, "read", expired)).join();
                    check(first.get("lease").equals(lookup.get("lease")) && Values.flag(lookup, "expired", false)
                            && Values.flag(lookup, "statusOnly", false) && !lookup.has("leaseTicks"), lookup);
                    // Only a fresh confirmed destroy removes the retained lease and consumes its request ID.
                    var removed = space.manage(player, confirmedDestroy(retained));
                    check(!removed.has("destroyConflict") && removed.getAsJsonArray("entries").isEmpty(), removed);
                    clear(1);
                    expiredAt = now;
                    start(Phase.EMPTY, true);
                }
                case EMPTY -> {
                    check(level.diskExceeded(), level.failure());
                    clear(1);
                    phase = Phase.RETRY;
                }
                case RETRY -> {
                    if (now - expiredAt <= 100) {
                        return false;
                    }
                    consumed(expired);
                    clear(1);
                    space.leave(player.getUUID());
                    var rejoined = allocate(session, expired);
                    check(!rejoined.get("lease").equals(first.get("lease")), rejoined);
                    space.leave(null);
                    var restarted = allocate(session, expired);
                    check(!restarted.get("lease").equals(rejoined.get("lease")), restarted);
                    return true;
                }
            }
            return false;
        }

        public void close() {
            try {
                space.leave(null);
                Files.deleteIfExists(config);
                Files.deleteIfExists(config.getParent());
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private void start(Phase next, boolean overload) {
            phase = next;
            timeout = server.overworld().getGameTime() + 400;
            level = space.world(player);
            if (overload) {
                exceedQuota(level.directory);
            }
        }

        private void limit(int miB) {
            var limits = new ScratchLimits(4, 0).data();
            limits.addProperty("maxDiskMiB", miB);
            limits.addProperty("op", "save");
            limits.add("revision", space.manage(player, operation("get", null)).get("revision"));
            space.manage(player, limits);
        }

        private static JsonObject operation(String op, JsonObject lease) {
            var args = new JsonObject();
            args.addProperty("op", op);
            if (lease != null) {
                args.add("lease", lease.get("lease"));
            }
            return args;
        }

        private static JsonObject request(String scope, String op, UUID id) {
            var args = operation(op, null);
            args.addProperty("conversation", scope);
            args.addProperty("request", id.toString());
            if (op.equals("allocate")) {
                args.addProperty("preset", "small");
            }
            return args;
        }

        private JsonObject allocate(String scope, UUID id) {
            var result = space.call(player, site, request(scope, "allocate", id)).join();
            check("ready".equals(Values.required(result, "state")), result);
            return result;
        }

        private void release(String scope, JsonObject lease) {
            var args = operation("release", lease);
            args.addProperty("conversation", scope);
            space.call(player, site, args).join();
        }

        private void consumed(UUID id) {
            for (var op : List.of("allocate", "read")) {
                try {
                    var result = space.call(player, site, request(session, op, id)).join();
                    throw new AssertionError("A late " + op + " reused " + id + ": " + result);
                } catch (IllegalArgumentException expected) {
                    check("Invalid lease".equals(expected.getMessage()), expected);
                }
            }
        }

        private JsonObject managed(JsonObject lease) {
            return space.manage(player, operation("list", null)).getAsJsonArray("entries").asList().stream()
                    .map(row -> row.getAsJsonObject()).filter(row -> lease.get("lease").equals(row.get("lease")))
                    .findFirst().orElseThrow();
        }

        private void fault(int count) {
            var result = space.manage(player, operation("list", null));
            var usage = result.getAsJsonObject("storage");
            var entries = result.getAsJsonArray("entries");
            check(level.diskExceeded() && "storage_limit".equals(Values.required(result, "reason"))
                    && "administrator".equals(Values.required(result, "recovery"))
                    && usage.get("diskMiB").getAsInt() == 1 && usage.get("diskUsedBytes").getAsLong() > (1L << 20)
                    && Values.flag(usage, "diskUsageAtLeast", false) && entries.size() == count, result);
            for (var row : entries) {
                var entry = row.getAsJsonObject();
                check("frozen".equals(Values.required(entry, "state"))
                        && "storage_limit".equals(Values.required(entry, "reason")), entry);
            }
        }

        private void clear(int limit) {
            var result = space.manage(player, operation("list", null));
            var usage = result.getAsJsonObject("storage");
            check(result.getAsJsonArray("entries").isEmpty() && !result.has("reason") && !result.has("recovery")
                    && usage.get("diskMiB").getAsInt() == limit && !usage.has("diskUsedBytes")
                    && !usage.has("diskUsageAtLeast") && !usage.has("diskPause"), result);
        }

        private static void check(boolean condition, Object detail) {
            if (!condition) {
                throw new AssertionError(detail);
            }
        }
    }
}
