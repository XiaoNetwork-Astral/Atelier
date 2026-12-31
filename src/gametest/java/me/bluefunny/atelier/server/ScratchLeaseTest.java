package me.bluefunny.atelier.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.mixin.ScratchServerAccess;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

public final class ScratchLeaseTest {
    private static final ThreadLocal<LongSupplier> FRAME_TIME = new ThreadLocal<>();

    private ScratchLeaseTest() {
    }

    public static void frameTime(LongSupplier clock) {
        if (clock == null) {
            FRAME_TIME.remove();
        } else {
            FRAME_TIME.set(clock);
        }
    }

    public static LongSupplier takeFrameTime() {
        var clock = FRAME_TIME.get();
        FRAME_TIME.remove();
        return clock;
    }

    public static void owners(ServerPlayer player) {
        var space = new ScratchSpace();
        var server = player.getServer();
        var otherId = UUID.randomUUID();
        var first = space.world(player);
        try {
            var second = space.world(server, otherId);
            if (first == second || first.dimension() == second.dimension() || first != space.world(player)
                    || second != space.world(server, otherId) || !first.noSave() || !second.noSave()) {
                throw new AssertionError("Shared or persistent scratch level");
            }

            first.fault("test", new IllegalArgumentException());
            if (second.failed() || !first.failed()) {
                throw new AssertionError("Cross-owner fault");
            }
        } finally {
            space.leave(null);
        }

        try {
            var restarted = space.world(player);
            if (restarted.dimension() == first.dimension() || restarted.failed()) {
                throw new AssertionError("Reused temporary world");
            }

            System.out.println(
                    "Atelier NBT: distinct private dimensions per UUID, owner-local fault and fresh restart passed");
        } finally {
            space.leave(null);
        }
    }

    public static final class DiskMeasurementFailure implements AutoCloseable {
        private static final String SIDECAR = "recovered disk usage";

        private final ScratchLevel level;
        private final Field disk;
        private final ScratchDisk original;
        private final Path root;

        public DiskMeasurementFailure(MinecraftServer server, UUID owner) {
            level = ((ScratchServerAccess) server).atelier$levels().values().stream()
                    .filter(ScratchLevel.class::isInstance).map(ScratchLevel.class::cast)
                    .filter(trial -> trial.owner.equals(owner)).findFirst().orElseThrow();
            try {
                disk = ScratchLevel.class.getDeclaredField("disk");
                disk.setAccessible(true);
                original = (ScratchDisk) disk.get(level);
                // Use a real unreadable root without disturbing the open level's session lock on Windows.
                root = Files.createTempFile(level.directory, "measurement-test-", ".root");
                disk.set(level, new ScratchDisk(root, ForkJoinPool.commonPool()));
            } catch (IOException | ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        public boolean exhausted() {
            return level.diskRetryExhausted();
        }

        public void repair() {
            try {
                Files.delete(root);
                Files.createDirectory(root);
                Files.writeString(root.resolve("sidecar"), SIDECAR);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        public boolean measured() {
            var storage = new JsonObject();
            level.describeDisk(storage);
            return level.diskPause() == null && Values.whole(storage, "diskUsedBytes", -1) == SIDECAR.length();
        }

        @Override
        public void close() {
            try {
                disk.set(level, original);
                ScratchDisk.discard(root);
            } catch (IOException | ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    public static void run(ServerPlayer player) {
        try {
            var directory = Files.createTempDirectory("atelier-lease-test-");
            var config = directory.resolve("scratch.toml");
            var legacy = directory.resolve("atelier-scratch.properties");
            try {
                var space = new ScratchSpace(config, directory.getParent(), legacy);
                try {
                    chunkQuota(space, player, config, legacy);
                    space.leave(null);
                    configuration(space, player, config);
                    var defaults = new ScratchLimits(4, 0).data();
                    renewal(space, player, defaults.deepCopy());
                    space.leave(null);
                    expiry(space, player, defaults.deepCopy());
                    space.leave(null);
                    revoked(space, player, defaults.deepCopy());
                    space.leave(null);
                    validation(space, player, defaults.deepCopy());
                    space.leave(null);
                    capacity(space, player, defaults.deepCopy());
                } finally {
                    space.leave(null);
                }
            } finally {
                Files.deleteIfExists(config);
                Files.deleteIfExists(legacy);
                Files.delete(directory);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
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
                            && node.equals("atelier.scratch.use") ? TriState.FALSE : TriState.DEFAULT;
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

        public JsonObject list() {
            return manage("list");
        }

        private JsonObject manage(String operation) {
            request.addProperty("op", operation);
            return space.manage(player, request);
        }

        private JsonObject entry(String operation) {
            return onlyLease(manage(operation));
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

    public static final class Lifecycle {
        private enum Phase {
            RELEASE,
            HEALTHY,
            EXPIRE,
            EMPTY,
            RETRY
        }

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

        public Lifecycle(ServerPlayer player) {
            this.player = player;
            this.site = new Worksite(player);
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
            var server = player.getServer();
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
                    deadline = now + 12000;
                    start(Phase.EXPIRE, true);
                }
                case EXPIRE -> {
                    fault(1);
                    // Advance only this lease clock to the expiry boundary, not the live server clock.
                    space.advance(world, deadline - 1);
                    fault(1);
                    var destroy = confirmedDestroy(managed(first));
                    space.advance(world, deadline);
                    var expired = space.manage(player, destroy);
                    var retained = expired.getAsJsonArray("entries");
                    check(Values.flag(expired, "destroyConflict", false) && retained.size() == 1
                            && retained.get(0).getAsJsonObject().get("expired").getAsBoolean(), expired);
                    var removed = space.manage(player, confirmedDestroy(managed(first)));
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
            timeout = player.getServer().overworld().getGameTime() + 400;
            level = space.world(player);
            if (overload) {
                try (var file = Files.newByteChannel(level.directory.resolve("quota.bin"),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    file.position(1L << 20).write(ByteBuffer.wrap(new byte[]{1}));
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }

        private void limit(int miB) {
            var limits = new ScratchLimits(4, 0).data();
            limits.addProperty("maxDiskMiB", miB);
            save(space, player, limits);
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
                || !unavailable.getAsJsonObject("presets").isEmpty()) {
            throw new AssertionError("Legacy size policy did not fail closed: " + pending + " / " + unavailable);
        }

        var draft = new JsonObject();
        draft.addProperty("op", "allocate");
        draft.addProperty("conversation", "chunk-quota");
        draft.addProperty("preset", "medium");
        reject(space, player, site, draft, "configuration is unavailable");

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
                || !expected.data().equals(reviewed.get("limits")) || !Files.isRegularFile(config)
                || !expected.equals(ScratchLimits.read(config, legacyConfig))
                || !legacy.equals(Files.readString(legacyConfig))) {
            throw new AssertionError("Explicit unlimited review discarded settings: " + reviewed);
        }

        save.addProperty("maxChunks", 2);
        save.add("revision", reviewed.get("revision"));
        space.manage(player, save);
        var available = space.call(player, site, info).join();
        var presets = available.getAsJsonObject("presets");
        int height = player.level().getHeight();
        var oneChunk = Values.point(new BlockPos(16, height, 16));
        if (Values.whole(available, "maxChunks", -1) != 2 || presets.size() != 2
                || available.get("usableHeight").getAsInt() != height
                || !oneChunk.equals(presets.get("small")) || !oneChunk.equals(presets.get("medium"))) {
            throw new AssertionError("Incorrect chunk quota or advertised presets: " + available);
        }

        draft.addProperty("preset", "large");
        expectQuotaRejection(() -> space.call(player, site, draft).join(), "administrator's scratch limits");
        draft.remove("preset");
        draft.add("chunks", JsonParser.parseString("[2,1]"));
        var ready = space.call(player, site, draft).join();
        if (Values.flag(ready, "queued", true) || !BlockPos.ZERO.equals(Values.point(ready, "from"))
                || !new BlockPos(31, height - 1, 15).equals(Values.point(ready, "to"))) {
            throw new AssertionError("An in-budget tall draft changed size or failed to allocate: " + ready);
        }

        draft.add("chunks", JsonParser.parseString("[2,2]"));
        expectQuotaRejection(() -> space.call(player, site, draft).join(), "administrator's scratch limits");
        draft.remove("chunks");
        draft.addProperty("preset", "medium");
        var queued = space.call(player, site, draft).join();
        if (!Values.flag(queued, "queued", false) || queued.get("lease").equals(ready.get("lease"))) {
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

    private static void configuration(ScratchSpace space, ServerPlayer player, Path config) throws IOException {
        String corrupt = "perPlayer = \"not-a-number\"\n";
        Files.writeString(config, corrupt);
        var site = new Worksite(player);
        var request = new JsonObject();
        request.addProperty("op", "limits");
        var managed = space.manage(player, new JsonObject());
        var options = space.call(player, site, request).join();
        if (!"configuration_unavailable".equals(Values.required(managed, "reason"))
                || !"settings".equals(Values.required(managed, "recovery"))
                || !"configuration_unavailable".equals(Values.required(options, "reason"))
                || options.get("enabled").getAsBoolean()) {
            throw new AssertionError("Invalid configuration was not distinguished from an administrator closure");
        }
        request.addProperty("op", "allocate");
        request.addProperty("conversation", "configuration");
        request.addProperty("preset", "small");
        reject(space, player, site, request, "configuration is unavailable");

        var review = managed.getAsJsonObject("limits").deepCopy();
        review.add("revision", managed.get("revision"));
        review.addProperty("op", "save");
        review.addProperty("retryDiskMeasurement", true);
        try {
            space.manage(player, review);
            throw new AssertionError("An unchanged measurement review overwrote the invalid configuration");
        } catch (IllegalStateException rejected) {
            if (!rejected.getMessage().contains("retrying storage measurement")) {
                throw rejected;
            }
        }
        var current = space.manage(player, new JsonObject());
        if (Values.flag(current, "diskReviewRequired", false)
                || !current.get("revision").equals(managed.get("revision"))
                || !corrupt.equals(Files.readString(config))) {
            throw new AssertionError("Measurement review changed a bad configuration: " + current);
        }

        var defaults = new ScratchLimits(4, 0);
        save(space, player, defaults.data());
        var assigned = space.call(player, site, request).join();
        if (assigned.get("queued").getAsBoolean() || space.manage(player, new JsonObject()).has("reason")
                || !Files.isRegularFile(config) || !defaults.equals(ScratchLimits.read(config))) {
            throw new AssertionError("Valid settings did not restore the paused configuration: " + assigned);
        }
        space.leave(null);
    }

    private static void revoked(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        limits.addProperty("perPlayer", 1);
        save(space, player, limits);

        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.addProperty("conversation", "revoked");
        request.addProperty("conversationTitle", "Private");
        request.addProperty("preset", "small");
        var active = space.call(player, site, request).join();
        var queued = space.call(player, site, request).join();
        request.addProperty("op", "run");
        request.add("lease", active.get("lease"));
        request.addProperty("ticks", 100);
        var pending = space.call(player, site, request);

        space.revoke(player.getUUID());
        if (!pending.isCompletedExceptionally()) {
            throw new AssertionError("Revocation left the original run in flight");
        }
        var list = new JsonObject();
        list.addProperty("op", "list");
        var entries = space.manage(player, list).getAsJsonArray("entries");
        if (entries.size() != 2 || entries.get(1).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("Revocation dropped or assigned the queued draft: " + entries);
        }

        request.addProperty("op", "read");
        request.remove("ticks");
        for (var lease : List.of(active, queued)) {
            request.add("lease", lease.get("lease"));
            var status = space.call(player, site, request).join();
            if (!"frozen".equals(Values.required(status, "state"))
                    || !"permissions_changed".equals(Values.required(status, "reason"))
                    || status.has("players") || status.get("resultReady").getAsBoolean()) {
                throw new AssertionError("Revocation resumed a draft: " + status);
            }
        }

        request.addProperty("op", "release");
        request.add("lease", active.get("lease"));
        space.call(player, site, request).join();
        entries = space.manage(player, list).getAsJsonArray("entries");
        if (entries.size() != 1 || entries.get(0).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("Release unexpectedly resumed a revoked queued lease: " + entries);
        }
        request.add("lease", queued.get("lease"));
        space.call(player, site, request).join();
        if (!space.manage(player, list).getAsJsonArray("entries").isEmpty()) {
            throw new AssertionError("Revoked owner could not release a queued lease");
        }
    }

    public static void administratorFreeze(ServerPlayer owner, ServerPlayer administrator) {
        try {
            var config = Files.createTempDirectory("atelier-remote-freeze-").resolve("scratch.toml");
            try {
                var space = new ScratchSpace(config);
                try {
                    ownerQueues(space, owner, administrator);
                    administratorFreeze(space, owner, administrator);
                } finally {
                    space.leave(null);
                }
            } finally {
                Files.deleteIfExists(config);
                Files.delete(config.getParent());
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not create isolated scratch settings", failure);
        }
    }

    private static void ownerQueues(ScratchSpace space, ServerPlayer owner, ServerPlayer administrator) {
        save(space, administrator, new ScratchLimits(1, 1).data());
        var ownerSite = new Worksite(owner);
        var adminSite = new Worksite(administrator);
        var draft = JsonParser.parseString("""
                {"op":"allocate","conversation":"owner-queue","chunks":[1,1]}
                """).getAsJsonObject();
        var first = space.call(owner, ownerSite, draft).join();
        var firstQueued = space.call(owner, ownerSite, draft).join();
        var other = space.call(administrator, adminSite, draft).join();
        var otherQueued = space.call(administrator, adminSite, draft).join();
        if (!"ready".equals(Values.required(first, "state")) || !"ready".equals(Values.required(other, "state"))
                || !Values.flag(firstQueued, "queued", false) || !Values.flag(otherQueued, "queued", false)
                || space.world(owner) == space.world(administrator)) {
            throw new AssertionError("Players shared an instance or draft quota");
        }
        reject(space, owner, ownerSite, draft, "queue full");
        reject(space, administrator, adminSite, draft, "queue full");

        draft.remove("chunks");
        draft.addProperty("op", "read");
        draft.add("lease", otherQueued.get("lease"));
        expectQuotaRejection(() -> space.call(owner, ownerSite, draft).join(), "Invalid lease");
        draft.addProperty("op", "release");
        draft.add("lease", first.get("lease"));
        space.call(owner, ownerSite, draft).join();

        draft.addProperty("op", "read");
        draft.add("lease", firstQueued.get("lease"));
        var promoted = space.call(owner, ownerSite, draft).join();
        draft.add("lease", otherQueued.get("lease"));
        var waiting = space.call(administrator, adminSite, draft).join();
        if (!"ready".equals(Values.required(promoted, "state"))
                || !firstQueued.get("lease").equals(promoted.get("lease"))
                || !"waiting_space".equals(Values.required(waiting, "state"))) {
            throw new AssertionError("Releasing a slot promoted the wrong owner: " + promoted + " / " + waiting);
        }

        draft.addProperty("op", "release");
        space.call(administrator, adminSite, draft).join();
        draft.add("lease", other.get("lease"));
        space.call(administrator, adminSite, draft).join();
        draft.add("lease", promoted.get("lease"));
        space.call(owner, ownerSite, draft).join();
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
            var stop = read.deepCopy();
            stop.addProperty("op", "stop");
            reject(space, owner, site, stop, "Draft frozen: administrator");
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
                    || entry.has("from") || entry.has("to")) {
                throw new AssertionError("Revocation exposed draft metadata: " + entry);
            }
            remote.addProperty("op", "resume");
            cannotResume(space, administrator, remote, "Scratch cannot resume until access or storage is restored");

            revoked.set(false);
            var restored = space.call(owner, site, read).join();
            freezeStatus(restored, "permissions_changed", "permissions_changed");
            reject(space, owner, site, stop, "Scratch access changed");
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

            space.advance(world, world.getGameTime() + 12000);
            var review = read.deepCopy();
            review.addProperty("op", "renewReview");
            rejectManagement(space, administrator, review);
            var approval = space.manage(owner, review);
            review.addProperty("owner", ownerId.toString());
            rejectManagement(space, administrator, review);
            review.add("renewVersion", approval.get("renewVersion"));
            review.addProperty("op", "renewApprove");
            rejectManagement(space, administrator, review);
            review.remove("owner");
            review.remove("conversation");
            rejectManagement(space, administrator, review);

            var linked = new JsonObject();
            linked.addProperty("op", "conversationDrafts");
            linked.add("conversation", read.get("conversation"));
            var owned = space.manage(owner, linked).getAsJsonArray("drafts");
            if (owned.size() != 1 || !lease.equals(owned.get(0).getAsJsonObject().get("lease"))
                    || !space.manage(administrator, linked).getAsJsonArray("drafts").isEmpty()) {
                throw new AssertionError("Conversation lookup exposed another player's draft");
            }
            linked.addProperty("owner", ownerId.toString());
            rejectManagement(space, administrator, linked);
            linked.add("drafts", owned);
            linked.addProperty("op", "releaseDrafts");
            rejectManagement(space, administrator, linked);
            linked.remove("owner");
            rejectManagement(space, administrator, linked);
            var retained = space.call(owner, site, read).join();
            if (!Values.flag(retained, "expired", false) || !before.get("blocks").equals(retained.get("blocks"))) {
                throw new AssertionError("Another player renewed or released the draft: " + retained);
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

    private static void renewal(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        var world = player.level().getServer().overworld();
        long now = world.getGameTime();
        var request = JsonParser.parseString("""
                {"op":"allocate","conversation":"renewal","preset":"small"}
                """).getAsJsonObject();
        limits.addProperty("perPlayer", 1);
        limits.addProperty("lifetimeMinutes", 2);
        limits.addProperty("queueMinutes", 1);
        save(space, player, limits);
        var first = space.call(player, site, request).join();
        var second = space.call(player, site, request).join();
        var control = request.deepCopy();
        control.remove("preset");
        control.addProperty("op", "read");
        control.add("lease", second.get("lease"));

        var list = new JsonObject();
        list.addProperty("op", "list");
        var initial = space.manage(player, list).getAsJsonArray("entries");
        if (initial.size() != 2) {
            throw new AssertionError("Expected one active draft and one waiter: " + initial);
        }
        var active = initial.get(0).getAsJsonObject();
        var waiting = initial.get(1).getAsJsonObject();
        if (active.get("remaining").getAsInt() != 120
                || waiting.get("remaining").getAsInt() != 60 || first.has("leaseTicks") || second.has("leaseTicks")
                || !Values.flag(second, "queued", false) || !"waiting_space".equals(Values.required(second, "state"))) {
            throw new AssertionError("Distinct active and queue durations were not applied privately: " + initial);
        }

        space.advance(world, now + 1199);
        if (Values.flag(space.call(player, site, control).join(), "expired", true)) {
            throw new AssertionError("The queue expired before its configured deadline");
        }
        space.advance(world, now + 1200);
        var expiredQueue = space.call(player, site, control).join();
        if (!Values.flag(expiredQueue, "expired", false) || !Values.flag(expiredQueue, "queued", false)
                || !"frozen".equals(Values.required(expiredQueue, "state"))
                || !"expired".equals(Values.required(expiredQueue, "freezeReason"))
                || expiredQueue.has("renewVersion")) {
            throw new AssertionError(
                    "Queue expiry did not preserve the draft without sharing approval data: " + expiredQueue);
        }
        var both = space.manage(player, list).getAsJsonArray("entries");
        if (both.size() != 2 || Values.flag(both.get(0).getAsJsonObject(), "expired", true)
                || both.get(1).getAsJsonObject().get("remaining").getAsInt() != 0) {
            throw new AssertionError("Queue expiry changed the allocated draft: " + both);
        }

        control.addProperty("op", "renewReview");
        var review = space.manage(player, control);
        if (!review.keySet().equals(Set.of("number", "allocated", "renewVersion"))
                || !review.get("renewVersion").getAsJsonPrimitive().isString()
                || Values.flag(review, "allocated", true)
                || review.get("number").getAsInt() != waiting.get("number").getAsInt()) {
            throw new AssertionError("Renewal review did not identify the queued draft: " + review);
        }
        control.addProperty("op", "renewApprove");
        control.add("renewVersion", review.get("renewVersion"));
        var other = control.deepCopy();
        other.addProperty("conversation", "unrelated");
        rejectManagement(space, player, other);
        var bad = control.deepCopy();
        bad.addProperty("renewVersion", "stale");
        rejectManagement(space, player, bad);
        space.advance(world, now + 2399);
        if (Values.flag(space.manage(player, list).getAsJsonArray("entries").get(0).getAsJsonObject(), "expired",
                true)) {
            throw new AssertionError("The allocated lease expired at the queue deadline");
        }
        space.advance(world, now + 2400);
        var retained = space.manage(player, list).getAsJsonArray("entries");
        if (retained.size() != 2 || !Values.flag(retained.get(0).getAsJsonObject(), "expired", false)
                || Values.flag(retained.get(1).getAsJsonObject(), "allocated", true)) {
            throw new AssertionError("Expiry released the allocated plot: " + retained);
        }
        control.remove("conversation");
        if (!Values.flag(space.manage(player, control), "renewed", false)) {
            throw new AssertionError("The owner could not renew from management");
        }
        rejectManagement(space, player, control);
        var renewed = space.manage(player, list).getAsJsonArray("entries").get(1).getAsJsonObject();
        if (Values.flag(renewed, "expired", true) || renewed.get("remaining").getAsInt() != 60
                || !"waiting_space".equals(Values.required(renewed, "state"))) {
            throw new AssertionError("Queued renewal did not start a new queue window: " + renewed);
        }
        var release = request.deepCopy();
        release.remove("preset");
        release.addProperty("op", "release");
        release.add("lease", first.get("lease"));
        space.call(player, site, release).join();
        var promoted = space.manage(player, list).getAsJsonArray("entries");
        if (promoted.size() != 1 || !second.get("lease").equals(promoted.get(0).getAsJsonObject().get("lease"))
                || !Values.flag(promoted.get(0).getAsJsonObject(), "allocated", false)
                || promoted.get(0).getAsJsonObject().get("remaining").getAsInt() != 120) {
            throw new AssertionError(
                    "Explicit release did not promote the same draft with its full lease: " + promoted);
        }
    }

    private static void rejectManagement(ScratchSpace space, ServerPlayer player, JsonObject request) {
        try {
            var result = space.manage(player, request);
            throw new AssertionError("Invalid management request succeeded: " + result);
        } catch (IllegalArgumentException | IllegalStateException expected) {
            // Management failures surface as error replies on the client.
        }
    }

    private static void expiry(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        // Use the real server player and a separate set of leases. Advance this set only.
        var server = player.level().getServer();
        var world = server.overworld();
        long now = world.getGameTime();
        limits.addProperty("perPlayer", 1);
        limits.addProperty("lifetimeMinutes", 10);
        save(space, player, limits);
        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.add("chunks", JsonParser.parseString("[1,1]"));
        request.addProperty("conversation", "expiry");
        request.addProperty("operator", 42);
        var site = new Worksite(player);
        var first = space.call(player, site, request).join();
        var second = space.call(player, site, request).join();
        if (!second.get("queued").getAsBoolean() || second.has("leaseTicks")) {
            throw new AssertionError("Missing queued lease or disclosed deadline: " + second);
        }

        reject(space, player, site, request, "queue full");

        var run = new JsonObject();
        run.addProperty("op", "run");
        run.add("lease", first.get("lease"));
        run.addProperty("conversation", "unrelated");
        run.addProperty("operator", 1);
        run.addProperty("ticks", 100);
        try {
            space.call(player, site, run);
            throw new AssertionError("Another session started a trial");
        } catch (IllegalArgumentException expected) {
            if (!"Invalid lease".equals(expected.getMessage())) {
                throw expected;
            }
        }

        run.addProperty("conversation", "expiry");
        var pending = space.call(player, site, run);
        var freeze = new JsonObject();
        freeze.addProperty("op", "freeze");
        freeze.add("lease", second.get("lease"));
        space.manage(player, freeze);

        limits.addProperty("perPlayer", 0);
        save(space, player, limits);
        var list = new JsonObject();
        list.addProperty("op", "list");
        space.advance(world, now + 11999);
        var entries = space.manage(player, list).getAsJsonArray("entries");
        if (pending.isDone() || entries.size() != 2
                || !"running".equals(Values.required(entries.get(0).getAsJsonObject(), "state"))
                || !"frozen".equals(Values.required(entries.get(1).getAsJsonObject(), "state"))
                || entries.get(1).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("A lease changed before its deadline: " + entries);
        }

        space.advance(world, now + 12000);
        var expired = space.manage(player, list).getAsJsonArray("entries");
        if (expired.size() != 2 || !pending.isDone()) {
            throw new AssertionError("Expiry did not retain both drafts and settle the pending call: " + expired);
        }
        for (var row : expired) {
            var entry = row.getAsJsonObject();
            if (!Values.flag(entry, "expired", false) || !"frozen".equals(Values.required(entry, "state"))
                    || entry.get("remaining").getAsInt() != 0) {
                throw new AssertionError("Incorrect frozen management status: " + entry);
            }
        }
        if (!"player".equals(Values.required(expired.get(1).getAsJsonObject(), "freezeReason"))
                || !Values.flag(pending.join(), "expired", false)) {
            throw new AssertionError("Expiry replaced the manual freeze or lost the scheduled run status: " + expired);
        }
        var resume = new JsonObject();
        resume.addProperty("op", "resume");
        resume.add("lease", second.get("lease"));
        var resumed = space.manage(player, resume).getAsJsonArray("entries").get(1).getAsJsonObject();
        if (!Values.flag(resumed, "expired", false) || resumed.get("remaining").getAsInt() != 0
                || !"expired".equals(Values.required(resumed, "freezeReason"))) {
            throw new AssertionError("Manual resume extended the expired queue window: " + resumed);
        }
    }

    private static void validation(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        var world = player.level().getServer().overworld();
        long now = world.getGameTime();
        limits.addProperty("perPlayer", 0);
        limits.addProperty("nbtEdit", false);
        save(space, player, limits);

        var request = new JsonObject();
        request.addProperty("conversation", "validation");
        request.addProperty("op", "limits");
        var nbt = space.call(player, site, request).join().getAsJsonObject("nbt");
        var state = Blocks.BARREL.defaultBlockState();
        var tag = space.defaults(player, state);
        if (!nbt.getAsJsonObject("defaultTemplate").get("allowed").getAsBoolean()
                || nbt.getAsJsonObject("simulate").get("allowed").getAsBoolean()) {
            throw new AssertionError("The default template depended on declining trials or editing: " + nbt);
        }

        limits.addProperty("nbtEdit", true);
        limits.addProperty("acceptNbtRisk", true);
        save(space, player, limits);
        var disabled = space.nbtCapabilities(player);
        if (!allows(disabled, "writeAuthorization") || !allows(disabled, "writeWorld")
                || allows(disabled, "submitNbtWrite") || allows(disabled, "simulate")
                || disabled.getAsJsonObject("validation").get("capacity").getAsInt() != 0) {
            throw new AssertionError("The trial configuration changed already validated write access: " + disabled);
        }

        limits.addProperty("perPlayer", 1);
        limits.addProperty("lifetimeMinutes", 10);
        save(space, player, limits);
        independentDraft(space, player, site, now);
        request.addProperty("op", "allocate");
        request.addProperty("preset", "small");
        var draft = space.call(player, site, request).join();
        if (draft.get("queued").getAsBoolean()) {
            throw new AssertionError("Expected the only ordinary plot to be allocated: " + draft);
        }

        limits.addProperty("lifetimeMinutes", 1);
        save(space, player, limits);
        var sample = new NbtBatch.Sample(BlockPos.ZERO, new BlockImage(state, tag));
        var source = new AtomicReference<>(Decision.ALLOWED);
        var first = queue(space, player, "validation", sample, source::get);
        var waiting = queue(space, player, "other", sample, source::get);
        space.advance(world, now);
        var list = new JsonObject();
        list.addProperty("op", "list");
        var current = space.manage(player, list).getAsJsonArray("validations");
        if (current.size() != 2 || !"running".equals(Values.required(current.get(0).getAsJsonObject(), "state"))
                || !"queued".equals(Values.required(current.get(1).getAsJsonObject(), "state"))
                || first.isDone() || waiting.isDone()) {
            throw new AssertionError("Validation did not run serially while the ordinary draft was full: " + current);
        }

        var full = space.nbtCapabilities(player);
        if (!allows(full, "writeWorld") || allows(full, "submitNbtWrite") || allows(full, "simulate")
                || !Values.required(full.getAsJsonObject("validation"), "blockedBy").contains("queue full")) {
            throw new AssertionError("A full trial queue was not distinguished from write permission: " + full);
        }
        try {
            queue(space, player, "excess", sample, source::get);
            throw new AssertionError("Advertised full queue admitted another validation");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("queue full")) {
                throw expected;
            }
        }

        source.set(Decision.UNAVAILABLE);
        space.advance(world, now + 1);
        var paused = space.manage(player, list).getAsJsonArray("validations");
        if (first.isDone() || waiting.isDone() || paused.size() != 2
                || !paused.get(0).getAsJsonObject().get("id").equals(current.get(0).getAsJsonObject().get("id"))
                || !Values.flag(space.nbtCapabilities(player).getAsJsonObject("validation"), "accessPending", false)) {
            throw new AssertionError("A source outage retired running or queued work: " + paused);
        }
        source.set(Decision.ALLOWED);
        space.advance(world, now + 2);
        if (first.isDone() || waiting.isDone()
                || Values.flag(space.nbtCapabilities(player).getAsJsonObject("validation"), "accessPending", true)) {
            throw new AssertionError("Validation did not release the access pause");
        }

        var cancel = new JsonObject();
        cancel.addProperty("op", "cancelValidation");
        cancel.add("validation", current.get(0).getAsJsonObject().get("id"));
        if (!space.manage(player, cancel).get("cancelled").getAsBoolean()
                || !first.isCompletedExceptionally() || waiting.isDone()) {
            throw new AssertionError("Cancellation did not release just the active validation");
        }
        var stopped = queue(space, player, "validation", sample, source::get);
        var stoppedRead = space.readValidationSource(player, "validation", cancelled -> new CompletableFuture<>());
        var otherRead = space.readValidationSource(player, "other", cancelled -> new CompletableFuture<>());
        space.cancelValidations(player.getUUID(), "validation");
        if (!stopped.isCompletedExceptionally() || !stoppedRead.isCompletedExceptionally()
                || waiting.isDone() || otherRead.isDone()) {
            throw new AssertionError("Stopping one conversation affected the wrong source read or trial");
        }

        var replacement = queue(space, player, "validation", sample, () -> Decision.ALLOWED);
        source.set(Decision.DENIED);
        space.advance(world, now + 3);
        if (!waiting.isCompletedExceptionally() || replacement.isDone()) {
            throw new AssertionError("Explicit source revocation did not stop just the affected validation");
        }
        space.advance(world, now + 1200);
        var remaining = space.manage(player, list);
        var drafts = remaining.getAsJsonArray("entries");
        if (!waiting.isCompletedExceptionally() || !replacement.isCompletedExceptionally()
                || !remaining.getAsJsonArray("validations").isEmpty() || drafts.size() != 1
                || !drafts.get(0).getAsJsonObject().get("lease").equals(draft.get("lease"))
                || !drafts.get(0).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("Waiting validations expired without keeping the existing draft: " + remaining);
        }
    }

    private static boolean allows(JsonObject capabilities, String operation) {
        return Values.flag(capabilities.getAsJsonObject(operation), "allowed", false);
    }

    private static CompletableFuture<JsonObject> queue(ScratchSpace space, ServerPlayer player, String conversation,
            NbtBatch.Sample sample, Supplier<Decision> access) {
        return space.validate(player, conversation, List.of(sample), 100, false, access, () -> {
        }, null);
    }

    private static void independentDraft(ScratchSpace space, ServerPlayer player, Worksite site, long now) {
        var denied = new AtomicBoolean(true);
        PermissionCheckEvent.EVENT.register((source, node) -> denied.get() && source instanceof CommandSourceStack stack
                && stack.getEntity() == player && node.equals("atelier.read") ? TriState.FALSE : TriState.DEFAULT);
        var request = JsonParser.parseString("""
                {"conversation":"independent","op":"allocate","chunks":[1,1]}
                """).getAsJsonObject();
        try {
            var allocated = space.call(player, site, request).join();
            request.add("lease", allocated.get("lease"));
            request.addProperty("op", "write");
            request.add("parts", JsonParser.parseString("[{\"from\":[0,0,0],\"block\":\"barrel\"}]"));
            var write = space.call(player, site, request);
            space.advance(player.level().getServer().overworld(), now);
            if (!write.isDone()) {
                throw new AssertionError("Independent scratch write did not complete");
            }
            write.join();
            request.addProperty("op", "read");
            request.addProperty("source", "design");
            request.add("at", Values.point(BlockPos.ZERO));
            var read = space.call(player, site, request).join();
            if (!"default".equals(Values.required(read, "contentsSource")) || !read.has("snbt")) {
                throw new AssertionError("READ denial hid an independent draft: " + read);
            }
            var sample = JsonParser.parseString("""
                    {"conversation":"independent","op":"simulate","block":"barrel",
                     "nbt":{"set":[{"path":["CustomName"],"value":"'Independent'"}]}}
                    """).getAsJsonObject();
            var trial = NbtTools.call(player, site, space, sample, 0);
            if (trial.isDone() || allows(space.nbtCapabilities(player), "readWorld")) {
                throw new AssertionError("Template simulation and world contents shared a READ gate");
            }
            var live = JsonParser.parseString("""
                    {"conversation":"independent","op":"read","at":[0,64,0]}
                    """).getAsJsonObject();
            try {
                NbtTools.call(player, site, space, live, 0).join();
                throw new AssertionError("Independent scratch permission exposed a live read");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().contains("read")) {
                    throw expected;
                }
            }
        } finally {
            space.cancelValidations(player.getUUID(), "independent");
            if (request.has("lease")) {
                request.remove("at");
                request.addProperty("op", "release");
                space.call(player, site, request).join();
            }
            denied.set(false);
        }
    }

    private static void capacity(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.addProperty("preset", "small");
        limits.addProperty("perPlayer", 20);
        limits.addProperty("requestsPer100Ticks", 20);
        save(space, player, limits);
        for (int i = 0; i < 20; i++) {
            request.addProperty("conversation", "first-" + i);
            var result = space.call(player, site, request).join();
            if (result.get("queued").getAsBoolean()) {
                throw new AssertionError("A plot was available: " + result);
            }
        }

        request.addProperty("conversation", "extra");
        reject(space, player, site, request, "request rate");
        limits.addProperty("requestsPer100Ticks", 100);
        save(space, player, limits);
        for (int i = 0; i < 20; i++) {
            request.addProperty("conversation", "second-" + i);
            var result = space.call(player, site, request).join();
            if (!result.get("queued").getAsBoolean() || !"waiting_space".equals(Values.required(result, "state"))) {
                throw new AssertionError("Missing queue status: " + result);
            }
        }

        reject(space, player, site, request, "queue full");
        var list = new JsonObject();
        list.addProperty("op", "list");
        var entries = space.manage(player, list).getAsJsonArray("entries");
        if (entries.size() != 40) {
            throw new AssertionError("Expected 20 plots and 20 waiting leases: " + entries.size());
        }

        var visit = new JsonObject();
        visit.addProperty("op", "visitDraft");
        visit.add("lease", entries.get(20).getAsJsonObject().get("lease"));
        try {
            space.manage(player, visit);
            throw new AssertionError("Visited a queued draft");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("Waiting for scratch space")) {
                throw expected;
            }
        }
        limits.addProperty("requestsPer100Ticks", 20);
        save(space, player, limits);
        space.leave(player.getUUID());
        reject(space, player, site, request, "request rate");
        System.out.println("Atelier scratch: 20 active, 20 queued, reconnect rate and visit guard passed");
    }

    private static void reject(ScratchSpace space, ServerPlayer player, Worksite site, JsonObject request,
            String reason) {
        try {
            space.call(player, site, request).join();
            throw new AssertionError("Expected rejection for " + reason);
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains(reason)) {
                throw expected;
            }
        }
    }

    private static void save(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var request = limits.deepCopy();
        request.addProperty("op", "save");
        request.add("revision", space.manage(player, new JsonObject()).get("revision"));
        space.manage(player, request);
    }
}
