package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.edit.NbtPatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.geometry.ScratchShape;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.ScratchTrial.Owner;
import me.bluefunny.atelier.server.ScratchTrial.Source;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Owns temporary plots and advances each simulation on the lease clock. */
public final class ScratchSpace {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final int IMPORT_REPORT_LIMIT = 256;
    private static final int VALIDATION_GROUP_SIZE = 16;
    private static final Set<String> LOOKUP_SELECTORS = Set.of("lease", "from", "to", "at", "source", "offset",
            "updateOffset", "entityOffset");

    private static final String NBT_DISABLED = "NBT editing is disabled by the administrator";
    private static final String NBT_EDIT_REQUIRED = "Permission atelier.nbt.edit is required";
    private static final String PERMISSIONS_UNAVAILABLE = "Permission provider unavailable; wait and check again";
    private static final String SCRATCH_REQUIRED = "Atelier and scratch access are required";
    private static final String VALIDATION_DISABLED = "Scratch trials are disabled by the administrator";
    private static final String CONFIG_UNAVAILABLE = "Scratch configuration is unavailable. Ask the administrator to review the instance settings.";
    private static final String VALIDATION_FULL = "NBT trial queue full; wait or cancel an unused trial";
    private static final String BUILD_REQUIRED = "Live write requires Atelier build and Axiom build access";
    private static final String BUILD_NBT_REQUIRED = "Live NBT write requires Axiom block entity editing access";

    private record SourceRead(ObservedBlock.Version version, BlockState state) {
    }

    private record Allocation(Owner owner, UUID request) {
    }

    private record OpenRetry(ScratchLevel.Unavailable failure, long retryAt, int delay) {
    }

    private record DiskFault(ResourceKey<Level> dimension, JsonObject usage, Set<UUID> stopped) {
    }

    private final Map<UUID, ScratchLevel> dimensions = new HashMap<>();
    private final Map<UUID, OpenRetry> failedOpen = new HashMap<>();
    private final Set<ScratchLevel> exhausted = new HashSet<>();
    private final Map<UUID, DiskFault> diskFaults = new HashMap<>();
    private final Map<UUID, ArrayDeque<Validation>> validations = new LinkedHashMap<>();
    private final Map<Owner, Set<CompletableFuture<WorldSurvey>>> validationReads = new HashMap<>();
    private final Map<UUID, String> lastValidation = new HashMap<>();

    private final Map<UUID, ScratchTrial> trials = new LinkedHashMap<>();
    private final Map<UUID, NavigableMap<Integer, ScratchTrial>> byPlayer = new HashMap<>();
    private final Map<Allocation, ScratchTrial> allocations = new HashMap<>();
    private final Map<UUID, Allocation> allocationKeys = new HashMap<>();
    private final Map<UUID, Set<Allocation>> closedAllocations = new HashMap<>();

    private final Set<UUID> online = new HashSet<>();
    private final Set<UUID> waitingForAccess = new HashSet<>();
    private final Map<UUID, ArrayDeque<Long>> requests = new HashMap<>();
    private final ScratchVisits visits = new ScratchVisits();
    private final WorkSlices writes = new WorkSlices();
    private final Path configuration;
    private final Path legacyConfiguration;
    private final Path temporaryDirectory;
    private ScratchLimits limits;
    private boolean invalidConfiguration;
    private ScratchLimits sizeReviewSettings;
    private final ArrayDeque<Long> saves = new ArrayDeque<>();
    private int serial;
    private int revision;

    public ScratchSpace() {
        var configDir = FabricLoader.getInstance().getConfigDir();
        configuration = configDir.resolve("atelier").resolve("scratch.toml");
        legacyConfiguration = configDir.resolve("atelier-scratch.properties");
        temporaryDirectory = Path.of(System.getProperty("java.io.tmpdir"));
    }

    ScratchSpace(Path configuration) {
        this(configuration, Path.of(System.getProperty("java.io.tmpdir")));
    }

    ScratchSpace(Path configuration, Path temporaryDirectory) {
        this(configuration, temporaryDirectory, null);
    }

    ScratchSpace(Path configuration, Path temporaryDirectory, Path legacyConfiguration) {
        this.configuration = configuration;
        this.legacyConfiguration = legacyConfiguration;
        this.temporaryDirectory = temporaryDirectory;
    }

    Path configurationPath() {
        return configuration;
    }

    public static boolean isScratch(ResourceKey<Level> key) {
        var id = key.identifier();
        return "atelier".equals(id.getNamespace())
                && ("scratch".equals(id.getPath()) || id.getPath().startsWith("scratch/"));
    }

    public static boolean disposable(ResourceKey<Level> key) {
        return ScratchLevel.DISPOSABLE.contains(key);
    }

    public static boolean temporary(ServerLevel level) {
        return level instanceof ScratchLevel;
    }

    public static double clampToPlot(double position, int min, int max, double halfWidth) {
        return Math.clamp(position, min + halfWidth, max + 1.0 - halfWidth);
    }

    boolean visiting(ServerPlayer player) {
        return player.isSpectator() && temporary(player.level()) && visits.watching(player);
    }

    public static void saveOrigin(ServerPlayer p, ValueOutput out) {
        var origin = WorkOrigin.saved(p);
        if (origin != null) {
            origin.write(p, out);
        }
    }

    public static Decision useDecision(ServerPlayer player) {
        return Atelier.useDecision(player).and(AtelierPermission.SCRATCH_USE.decision(player));
    }

    private static String scratchRestriction(Decision access) {
        return switch (access) {
            case ALLOWED -> null;
            case DENIED -> SCRATCH_REQUIRED;
            case UNAVAILABLE -> PERMISSIONS_UNAVAILABLE;
        };
    }

    private String nbtRestriction(ServerPlayer player) {
        if (invalidConfiguration) {
            return CONFIG_UNAVAILABLE;
        }
        if (!limits.nbtEdit()) {
            return NBT_DISABLED;
        }
        return permissionReason(AtelierPermission.NBT_EDIT.decision(player), NBT_EDIT_REQUIRED);
    }

    boolean canEditNbt(ServerPlayer player) {
        load();
        return canUse(player) && nbtRestriction(player) == null;
    }

    void requireNbt(ServerPlayer player) {
        load();
        if (invalidConfiguration || !limits.nbtEdit()) {
            throw new IllegalStateException(invalidConfiguration ? CONFIG_UNAVAILABLE : NBT_DISABLED);
        }
        AtelierServer.require(AtelierPermission.NBT_EDIT.decision(player), NBT_EDIT_REQUIRED);
    }

    private static Decision liveBuildAccess(ServerPlayer player) {
        return NativeBatch.buildDecision(player);
    }

    private Decision nbtEditDecision(ServerPlayer player) {
        return !invalidConfiguration && limits.nbtEdit()
                ? AtelierPermission.NBT_EDIT.decision(player)
                : Decision.DENIED;
    }

    private static Decision nativeNbtWriteDecision(ServerPlayer player) {
        return WorkOrigin.axiomPermissionDecision(player, AxiomPermission.BUILD_NBT);
    }

    Decision writeNbtDecision(ServerPlayer player) {
        load();
        return nbtEditDecision(player).and(liveBuildAccess(player)).and(nativeNbtWriteDecision(player));
    }

    void requireWriteNbt(ServerPlayer player) {
        requireNbt(player);
        AtelierServer.require(liveBuildAccess(player), BUILD_REQUIRED);
        AtelierServer.require(nativeNbtWriteDecision(player), BUILD_NBT_REQUIRED);
    }

    private int validationCount(UUID owner) {
        var queue = validations.get(owner);
        return queue == null ? 0 : queue.size();
    }

    private String capacityRestriction(ServerPlayer player) {
        if (invalidConfiguration) {
            return CONFIG_UNAVAILABLE;
        }
        if (!limits.enabled()) {
            return VALIDATION_DISABLED;
        }
        return validationCount(player.getUUID()) >= validationCapacity() ? VALIDATION_FULL : null;
    }

    private int validationCapacity() {
        // One running request, plus up to perPlayer waiting requests in the isolated validation area.
        return 1 + limits.perPlayer();
    }

    void requireSimulation(ServerPlayer player) {
        requireNbt(player);
        AtelierServer.require(useDecision(player), SCRATCH_REQUIRED);
        if (!limits.enabled()) {
            throw new IllegalStateException(VALIDATION_DISABLED);
        }
    }

    private static String permissionReason(Decision decision, String denied) {
        return decision == Decision.ALLOWED
                ? null
                : decision == Decision.UNAVAILABLE ? PERMISSIONS_UNAVAILABLE : denied;
    }

    private static JsonArray unmet(String... reasons) {
        var details = new JsonArray();
        for (var reason : reasons) {
            if (reason != null) {
                details.add(reason);
            }
        }
        return details;
    }

    private static JsonObject capability(JsonArray unmet, String next) {
        var result = new JsonObject();
        result.addProperty("allowed", unmet.isEmpty());
        result.add("unmet", unmet);
        if (!unmet.isEmpty()) {
            result.addProperty("next", next);
        }
        return result;
    }

    JsonObject nbtCapabilities(ServerPlayer player) {
        load();
        var result = new JsonObject();
        var use = Atelier.useDecision(player);
        var scratch = scratchRestriction(use.and(AtelierPermission.SCRATCH_USE.decision(player)));
        var editNode = permissionReason(AtelierPermission.NBT_EDIT.decision(player), NBT_EDIT_REQUIRED);
        var settings = invalidConfiguration ? CONFIG_UNAVAILABLE : limits.nbtEdit() ? null : NBT_DISABLED;
        var read = NbtTools.worldReadRequirements(player);
        var liveRead = permissionReason(use.and(AtelierPermission.READ.decision(player)),
                "Atelier world read and active Axiom use are required");
        var build = permissionReason(AtelierPermission.BUILD.decision(player), "Permission atelier.build is required");
        var nativeBuild = permissionReason(WorkOrigin.axiomDecision(player, AxiomPermission.BUILD_SECTION),
                "Axiom section building access is required");
        var nativeNbt = permissionReason(nativeNbtWriteDecision(player), BUILD_NBT_REQUIRED);
        var capacity = capacityRestriction(player);
        result.add("readWorld", capability(read, "Ask the administrator for live block entity read access."));
        result.add("defaultTemplate", capability(unmet(use == Decision.ALLOWED
                ? null
                : use == Decision.UNAVAILABLE ? PERMISSIONS_UNAVAILABLE : "Atelier and Axiom use are required"),
                "Enable Atelier access. Restricted block types still require native permissions."));
        result.add("readDraft", capability(unmet(scratch),
                "Check scratch access. Copied sources and custom tags can require additional permissions."));
        result.add("editDraft", capability(unmet(scratch, editNode, settings),
                "Check scratch access and NBT editing settings."));
        result.add("simulate", capability(unmet(scratch, editNode, settings, capacity),
                "Check scratch trial access, or wait if the trial queue is full."));
        result.add("writeAuthorization", capability(unmet(editNode, liveRead, build, nativeBuild, nativeNbt),
                "Check Atelier and Axiom permissions for live NBT writes."));
        result.add("writeWorld", capability(unmet(editNode, liveRead, build, nativeBuild, nativeNbt, settings),
                "Use an already validated design. Live contents and targets are checked separately."));
        result.add("submitNbtWrite", capability(unmet(editNode, liveRead, build, nativeBuild, nativeNbt, settings,
                scratch, capacity),
                "Resolve the listed restrictions before submitting new NBT samples for validation."));
        result.add("configure", capability(unmet(permissionReason(AtelierPermission.SCRATCH_CONFIGURE.decision(player)
                .and(AtelierPermission.NBT_CONFIGURE.decision(player)), "NBT settings require administrator access")),
                "Use the server settings; first enablement requires explicit risk confirmation."));
        var queue = validations.get(player.getUUID());
        boolean running = queue != null && !queue.isEmpty() && queue.getFirst().started;
        var status = new JsonObject();
        status.addProperty("running", running);
        status.addProperty("accessPending", queue != null && queue.stream().anyMatch(request -> request.pausedAt >= 0));
        status.addProperty("queued", queue == null ? 0 : queue.size() - (running ? 1 : 0));
        status.addProperty("capacity", limits.enabled() ? validationCapacity() : 0);
        status.addProperty("enabled", !invalidConfiguration && limits.enabled());
        status.addProperty("nbtEditingEnabled", !invalidConfiguration && limits.nbtEdit());
        status.addProperty("riskAcknowledged", !invalidConfiguration && limits.acknowledged());
        if (capacity != null) {
            status.addProperty("blockedBy", capacity);
        }
        var last = lastValidation.get(player.getUUID());
        if (last != null) {
            status.addProperty("lastOutcome", last);
        }
        var owner = player.getUUID();
        describeReason(status, availability(owner));
        describeDiskRecovery(status, dimensions.get(owner));
        result.add("validation", status);
        return result;
    }

    CompoundTag defaults(ServerPlayer player, BlockState state) {
        if (!Atelier.canUse(player)) {
            throw new IllegalStateException("Atelier access required for default block data");
        }
        NbtCodec.check(player, state);
        var tag = defaultData(BlockPos.ZERO, state, player.registryAccess());
        if (tag == null) {
            throw new NbtCodec.Invalid("Block does not have a default block entity");
        }
        return tag;
    }

    CompletableFuture<WorldSurvey> readValidationSource(ServerPlayer player, String conversation,
            Function<BooleanSupplier, CompletableFuture<WorldSurvey>> read) {
        var receipt = new CompletableFuture<WorldSurvey>();
        var source = read.apply(receipt::isDone);
        if (source.isDone()) {
            return source;
        }

        var owner = new Owner(player.getUUID(), conversation);
        var pending = validationReads.computeIfAbsent(owner, key -> new HashSet<>());
        pending.add(receipt);
        source.whenComplete((view, failure) -> {
            pending.remove(receipt);
            if (pending.isEmpty()) {
                validationReads.remove(owner, pending);
            }
            if (failure == null) {
                receipt.complete(view);
            } else {
                receipt.completeExceptionally(failure);
            }
        });
        return receipt;
    }

    CompletableFuture<JsonObject> validate(ServerPlayer player, String conversation, List<NbtBatch.Sample> samples,
            int ticks, boolean diagnostic, Supplier<Decision> sourceAccess, Runnable guard, UUID exportId) {
        requireSimulation(player);
        var capacity = capacityRestriction(player);
        if (capacity != null) {
            throw new IllegalStateException(capacity);
        }
        if (ticks < NbtTrial.MIN_TICKS || ticks > 600 || samples.isEmpty() || diagnostic && samples.size() != 1) {
            throw new IllegalArgumentException("NBT trials need valid samples and 100 to 600 ticks");
        }
        var owner = player.getUUID();
        var export = exportId == null ? null : trials.get(exportId);
        if (exportId != null && (export == null || !export.owner.equals(new Owner(owner, conversation))
                || export.base == null || !export.transferring())) {
            throw new IllegalStateException("Scratch export no longer active");
        }
        var source = WorkOrigin.level(player);
        Runnable checkSource = () -> {
            if (player.hasDisconnected() || WorkOrigin.level(player) != source
                    || export != null && (trials.get(exportId) != export || !export.transferring())) {
                throw new IllegalStateException("NBT trial cancelled because the source or export changed");
            }
        };
        var request = new Validation(player, conversation, samples, ticks, diagnostic, checkSource, () -> {
            var access = useDecision(player).and(nbtEditDecision(player)).and(sourceAccess.get());
            if (!diagnostic) {
                access = access.and(liveBuildAccess(player)).and(nativeNbtWriteDecision(player));
            }
            if (export != null) {
                access = access.and(draftAccess(player, export));
            }
            return access;
        }, () -> {
            checkSource.run();
            guard.run();
        }, limits.deadline(source.getServer().overworld().getGameTime()));
        if (!online.contains(owner)) {
            join(player);
        }
        // The fixed validation area is outside all ordinary plots and visitor displays.
        var queue = validations.computeIfAbsent(owner, key -> new ArrayDeque<>());
        queue.addLast(request);
        return request.receipt;
    }

    private final class Validation {
        private final UUID id = UUID.randomUUID();
        private final CompletableFuture<JsonObject> receipt = new CompletableFuture<>();
        private final ServerPlayer player;
        private final String conversation;
        private final List<NbtBatch.Sample> samples;
        private final int ticks;
        private final boolean diagnostic;
        private final Runnable checkSource;
        private final Supplier<Decision> access;
        private final Runnable guard;
        private long expires;
        private long pausedAt = -1;
        private NbtTrial trial;
        private boolean started;
        private long accessDeadline;
        private int next;
        private int groups;
        private JsonObject totals;

        Validation(ServerPlayer player, String conversation, List<NbtBatch.Sample> samples, int ticks,
                boolean diagnostic, Runnable checkSource, Supplier<Decision> access, Runnable guard, long expires) {
            this.player = player;
            this.conversation = conversation;
            this.samples = List.copyOf(samples);
            this.ticks = ticks;
            this.diagnostic = diagnostic;
            this.checkSource = checkSource;
            this.access = access;
            this.guard = guard;
            this.expires = expires;
        }

        boolean mayAdvance(long now) {
            var decision = access.get();
            if (decision == Decision.DENIED) {
                throw new IllegalStateException("NBT trial access revoked");
            }
            if (decision == Decision.UNAVAILABLE) {
                if (pausedAt < 0) {
                    pausedAt = now;
                }
                return false;
            }
            if (pausedAt >= 0) {
                expires += now - pausedAt;
                accessDeadline += now - pausedAt;
                pausedAt = -1;
            }
            return true;
        }

        JsonObject advance(long now) {
            if (trial == null) {
                int end = Math.min(next + VALIDATION_GROUP_SIZE, samples.size());
                trial = new NbtTrial(world(player), player, samples.subList(next, end), ticks,
                        diagnostic, guard, limits);
                next = end;
                started = true;
            }
            trial.advance();
            if (!trial.receipt.isDone() || !mayAdvance(now)) {
                return null;
            }

            var report = trial.receipt.join();
            trial = null;
            guard.run();
            if (diagnostic) {
                return report;
            }
            groups++;
            if (totals == null) {
                totals = report;
            } else {
                addCount("updates", report);
                addCount("pendingUpdates", report);
                addCount("tickerCalls", report);
                addCount("samples", report);
                addCount("chunkWaitTicks", report);
                addCount("budgetYields", report);
            }
            if (next < samples.size()) {
                return null;
            }
            totals.addProperty("groups", groups);
            return totals;
        }

        private void addCount(String field, JsonObject report) {
            totals.addProperty(field, totals.get(field).getAsLong() + report.get(field).getAsLong());
        }

        void cancel(Throwable failure) {
            if (trial != null) {
                trial.cancel("NBT trial cancelled");
            }
            receipt.completeExceptionally(failure);
        }
    }

    private void advanceValidations(long now) {
        for (var entry : List.copyOf(validations.entrySet())) {
            var owner = entry.getKey();
            var queue = entry.getValue();
            var first = queue.peekFirst();
            for (var request : List.copyOf(queue)) {
                try {
                    if (request.receipt.isDone()) {
                        throw new IllegalStateException("NBT validation request cancelled or expired");
                    }
                    if (invalidConfiguration || !limits.enabled()) {
                        throw new IllegalStateException(
                                invalidConfiguration ? CONFIG_UNAVAILABLE : VALIDATION_DISABLED);
                    }
                    request.checkSource.run();
                    if (!request.mayAdvance(now)) {
                        continue;
                    }
                    if (!request.started && request.expires <= now) {
                        throw new IllegalStateException("NBT validation request expired");
                    }
                    var level = dimensions.get(owner);
                    if (level != null && level.failed()) {
                        if (request.started || level.diskExceeded()) {
                            throw new ScratchLevel.Reset(level);
                        }
                        continue;
                    }
                    request.guard.run();
                    if (request == first) {
                        if (level != null && level.diskPause() != null) {
                            if (request.started && now >= request.accessDeadline) {
                                throw new IllegalStateException(
                                        "NBT trial expired while scratch storage was unverified");
                            }
                            continue;
                        }
                        var report = request.advance(now);
                        request.accessDeadline = limits.deadline(now);
                        if (report != null) {
                            queue.removeFirst();
                            lastValidation.put(owner, Values.flag(report, "accepted", false) ? "passed" : "rejected");
                            request.receipt.complete(report);
                        }
                    }
                } catch (ScratchLevel.Unavailable unavailable) {
                    // The same queued request retries by its original deadline, without advancing a group.
                    if (request.started && now >= request.accessDeadline) {
                        queue.remove(request);
                        lastValidation.put(owner, "stopped");
                        request.cancel(unavailable);
                    }
                } catch (RuntimeException failure) {
                    queue.remove(request);
                    lastValidation.put(owner, "stopped");
                    request.cancel(failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause()
                            : failure);
                }
            }
            if (queue.isEmpty()) {
                validations.remove(owner, queue);
            }
        }
    }

    void cancelValidations(UUID owner, String conversation) {
        cancelValidations(owner, conversation, "NBT trial cancelled because the conversation stopped");
    }

    private void cancelValidations(UUID owner, String conversation, String reason) {
        var failure = new IllegalStateException(reason);
        if (conversation.isEmpty()) {
            var queue = validations.remove(owner);
            if (queue != null) {
                lastValidation.put(owner, "stopped");
                queue.forEach(job -> job.cancel(failure));
            }
            for (var scope : List.copyOf(validationReads.keySet())) {
                if (scope.player().equals(owner)) {
                    cancelValidationReads(scope, failure);
                }
            }
            return;
        }

        var queue = validations.get(owner);
        if (queue != null) {
            var stopped = queue.stream().filter(job -> job.conversation.equals(conversation)).toList();
            if (!stopped.isEmpty()) {
                queue.removeAll(stopped);
                if (queue.isEmpty()) {
                    validations.remove(owner, queue);
                }
                lastValidation.put(owner, "stopped");
                stopped.forEach(job -> job.cancel(failure));
            }
        }
        cancelValidationReads(new Owner(owner, conversation), failure);
    }

    private void cancelValidationReads(Owner scope, IllegalStateException failure) {
        var pending = validationReads.remove(scope);
        if (pending != null) {
            lastValidation.put(scope.player(), "stopped");
            pending.forEach(read -> read.completeExceptionally(failure));
        }
    }

    private void cancelAllValidations(String reason) {
        for (var owner : List.copyOf(validations.keySet())) {
            cancelValidations(owner, "", reason);
        }
        for (var scope : List.copyOf(validationReads.keySet())) {
            cancelValidations(scope.player(), scope.session(), reason);
        }
    }

    private NavigableMap<Integer, ScratchTrial> draftsOf(UUID owner) {
        return byPlayer.getOrDefault(owner, Collections.emptyNavigableMap());
    }

    private int occupiedSlots(UUID owner) {
        int used = 0;
        for (var trial : draftsOf(owner).values()) {
            if (trial.base != null) {
                used++;
            }
        }
        return used;
    }

    ScratchLevel world(ServerPlayer player) {
        return world(player.level().getServer(), player.getUUID());
    }

    ScratchLevel world(MinecraftServer server, UUID player) {
        var retry = failedOpen.get(player);
        long now = server.overworld().getGameTime();
        if (retry != null && now < retry.retryAt()) {
            throw retry.failure();
        }

        ScratchLevel world;
        try {
            world = dimensions.computeIfAbsent(player, owner -> ScratchLevel.create(server, owner, temporaryDirectory));
        } catch (ScratchLevel.Unavailable unavailable) {
            int delay = retry == null ? 20 : Math.min(200, retry.delay() * 2);
            failedOpen.put(player, new OpenRetry(unavailable, now + delay, delay));
            throw unavailable;
        }
        failedOpen.remove(player);
        if (world.failed()) {
            throw new ScratchLevel.Reset(world);
        }

        return world;
    }

    // Runs outside the iteration over server levels. Never unregister a level containing a visitor.
    void maintain(MinecraftServer server) {
        load();
        for (var level : List.copyOf(dimensions.values())) {
            boolean paused = level.diskPause() != null;
            level.checkDisk(server.getTickCount(), limits.maxDiskMiB());
            if (paused && level.diskPause() == null && !level.failed()) {
                waitingForAccess.add(level.owner);
            }
            level.register();
        }

        long now = server.overworld().getGameTime();
        advance(server.overworld(), now);
        for (var level : List.copyOf(dimensions.values())) {
            var owner = level.owner;
            var drafts = draftsOf(owner).values();
            if (level.failed()) {
                level.warnOwner();
                for (var trial : drafts) {
                    if (trial.world == level) {
                        abort(trial);
                    }
                }
            }

            var queue = validations.get(owner);
            var validation = queue == null ? null : queue.peekFirst();
            boolean attached = drafts.stream().anyMatch(t -> t.world == level);
            boolean activeValidation = validation != null && validation.started;
            boolean idle = !attached && (validation == null || !activeValidation && exhausted.contains(level));
            if (!idle) {
                level.idleSince = -1;
            } else if (level.idleSince < 0) {
                level.idleSince = server.getTickCount();
            }
            if (level.failed() || !online.contains(owner)
                    || idle && server.getTickCount() - level.idleSince >= 200) {
                if (visits.evacuate(level)) {
                    level.dispose();
                    dimensions.remove(owner, level);
                    exhausted.remove(level);
                    assign(owner, now);
                }
            }
        }
    }

    private void abort(ScratchTrial trial) {
        var level = trial.world;
        if (level.diskExceeded()) {
            var owner = trial.owner.player();
            var fault = diskFaults.get(owner);
            if (fault == null || !fault.dimension().equals(level.dimension())) {
                var usage = new JsonObject();
                level.describeDisk(usage);
                // A new fault updates the report without unfreezing drafts from an earlier world.
                fault = new DiskFault(level.dimension(), usage, fault == null ? new HashSet<>() : fault.stopped());
                diskFaults.put(owner, fault);
            }
            fault.stopped().add(trial.id);
        }
        trial.abort();
    }

    private boolean diskStopped(ScratchTrial trial) {
        var fault = diskFaults.get(trial.owner.player());
        return fault != null && fault.stopped().contains(trial.id);
    }

    private void clearDiskStop(ScratchTrial trial) {
        var owner = trial.owner.player();
        var fault = diskFaults.get(owner);
        if (fault != null && fault.stopped().remove(trial.id) && fault.stopped().isEmpty()) {
            diskFaults.remove(owner);
        }
    }

    private void forget(ScratchTrial trial) {
        if (!trials.remove(trial.id, trial)) {
            return;
        }
        clearDiskStop(trial);
        var key = allocationKeys.remove(trial.id);
        if (key != null) {
            allocations.remove(key);
        }
        var index = byPlayer.get(trial.owner.player());
        index.remove(trial.number);
        if (index.isEmpty()) {
            byPlayer.remove(trial.owner.player());
        }
    }

    private void load() {
        if (limits == null) {
            try {
                limits = ScratchLimits.read(configuration, legacyConfiguration);
            } catch (ScratchLimits.InvalidConfiguration failure) {
                limits = new ScratchLimits(0, 0);
                invalidConfiguration = true;
                sizeReviewSettings = failure.sizeReviewSettings;
            }
        }
    }

    void join(ServerPlayer player) {
        online.add(player.getUUID());
        visits.recover(player);
    }

    private void assign(UUID owner, long now) {
        assign(owner, now, null);
    }

    private void assign(UUID owner, long now, ScratchTrial request) {
        var entries = draftsOf(owner).values();
        if (invalidConfiguration || entries.isEmpty()) {
            return;
        }

        int free = limits.perPlayer() - occupiedSlots(owner);
        if (free > 0) {
            // A full queue can still accept a new lease if a plot becomes available in this pass.
            var waiting = entries.stream().filter(t -> t.base == null && !t.paused()
                    && !diskStopped(t) && t.expiresAt > now).toList();
            if (!waiting.isEmpty()) {
                assignPlots(waiting, free, now, request);
            }
        }

        if (request != null && request.base == null && queueExceeded(owner)) {
            forget(request);
            throw new IllegalStateException("Scratch queue full. Release unused leases or poll read.");
        }
    }

    private boolean queueExceeded(UUID owner) {
        return draftsOf(owner).values().stream().filter(t -> t.base == null).count() > limits.perPlayer();
    }

    private void assignPlots(List<ScratchTrial> waiting, int free, long now, ScratchTrial request) {
        var first = waiting.getFirst();
        var owner = first.owner.player();
        var player = first.server.getPlayerList().getPlayer(owner);
        if (player == null || !canUse(player)) {
            waitingForAccess.add(owner);
            return;
        }

        ScratchLevel level;
        try {
            level = world(player);
        } catch (ScratchLevel.Reset resetting) {
            // Disposal retries waiting leases once all visitors have returned home.
            return;
        } catch (ScratchLevel.Unavailable failure) {
            var rejected = request != null && queueExceeded(owner) ? request : null;
            var notify = new HashSet<String>();
            for (var trial : waiting) {
                if (trial != rejected && trial.unavailable(failure)) {
                    notify.add(trial.owner.session());
                }
            }
            notify.forEach(session -> ScratchLevel.sendFailure(player, session, "scratchUnavailable", 0));
            return;
        }
        if (level.diskPause() != null) {
            return;
        }

        // Keep the oldest eligible request first, skipping plots that no longer fit in this dimension.
        for (var trial : waiting) {
            var access = draftAccess(player, trial);
            if (access == Decision.DENIED) {
                freezeForAccess(trial);
            } else if (access == Decision.UNAVAILABLE) {
                waitingForAccess.add(owner);
            } else {
                try {
                    trial.allocate(level);
                    // A wait never consumes the time available to work on the assigned plot.
                    trial.expiresAt = limits.deadline(now);
                    if (--free == 0) {
                        return;
                    }
                } catch (ScratchPlots.Exhausted full) {
                    exhausted.add(level);
                }
            }
        }
    }

    public static List<Entity> probes(Level world, AABB area) {
        if (!isScratch(world.dimension()) || world.isClientSide()) {
            return null;
        }
        var t = ScratchTrial.active();
        if (t == null || t.world != world) {
            return null;
        }

        var result = new ArrayList<Entity>();
        for (var actor : t.entities) {
            if (!actor.isRemoved() && actor.getBoundingBox().intersects(area)) {
                result.add(actor);
            }
        }

        if (t.players != null) {
            t.players.collect(area, result);
        }
        return result;
    }

    public static boolean mutate(Level world, BlockPos pos, BlockState state) {
        if (world.isClientSide() || !isScratch(world.dimension())) {
            return true;
        }
        var t = ScratchTrial.active();
        if (t == null || t.world != world) {
            return NbtTrial.permit(world, pos, state);
        }

        var local = pos.subtract(t.base);
        if (!t.box.contains(local) || !t.count()) {
            return false;
        }

        t.hold(pos);
        t.dirty.add(pos.immutable());

        return true;
    }

    public static boolean spawn(ServerLevel level, Entity entity) {
        var t = ScratchTrial.active();
        if (t == null || t.world != level || !neighbor(level, entity.blockPosition()) || entity.isRemoved()) {
            return false;
        }

        t.hold(entity.blockPosition());
        t.entities.add(entity);
        return true;
    }

    public static boolean neighbor(Level level, BlockPos pos) {
        if (!isScratch(level.dimension())) {
            return true;
        }

        var t = ScratchTrial.active();
        return t != null && t.world == level && t.box.contains(pos.subtract(t.base))
                && t.count();
    }

    public static boolean event(ServerLevel level, BlockPos p, Block block, int type, int data) {
        if (!isScratch(level.dimension())) {
            return false;
        }

        var t = ScratchTrial.active();
        if (neighbor(level, p)) {
            t.queue.event(p, block, type, data);
        }

        return true;
    }

    private static ScratchTrial scheduler(Object scheduler) {
        var t = ScratchTrial.active();
        return t != null && (scheduler == t.world.getBlockTicks() || scheduler == t.world.getFluidTicks()) ? t : null;
    }

    public static boolean schedule(Object scheduler, ScheduledTick<?> tick) {
        var t = scheduler(scheduler);
        if (t == null) {
            return NbtTrial.schedule(scheduler, tick);
        }

        if (neighbor(t.world, tick.pos())) {
            long delay = Math.max(1, tick.triggerTick() - t.world.getGameTime());
            t.queue.schedule(tick, t.elapsed() + delay);
        }

        return true;
    }

    public static boolean scheduled(Object scheduler, BlockPos p, Object type) {
        var t = scheduler(scheduler);
        return t != null && t.box.contains(p.subtract(t.base)) && t.queue.contains(p, type);
    }

    void advance(ServerLevel world, long now) {
        load();
        // Reconnecting must not reset the player's rolling window. Retire idle histories once a window.
        if (now % 100 == 0) {
            requests.values().removeIf(recent -> recent.isEmpty() || recent.getLast() <= now - 100);
        }

        // Permission plugins may restore access without a packet from the owner.
        var candidates = new HashSet<>(waitingForAccess);
        waitingForAccess.clear();
        failedOpen.forEach((owner, retry) -> {
            if (now >= retry.retryAt() && !draftsOf(owner).isEmpty()) {
                candidates.add(owner);
            }
        });
        // Expiry stops work, not ownership. Only an explicit release or disconnection frees the slot.
        for (var t : List.copyOf(trials.values())) {
            if (!trials.containsKey(t.id)) {
                continue;
            }
            var owner = t.owner.player();
            t.expire(now);
            var player = world.getServer().getPlayerList().getPlayer(owner);
            if (t.world != null && t.world.failed()) {
                abort(t);
                candidates.add(owner);
            } else if (player == null) {
                close(t);
                candidates.add(owner);
                continue;
            } else if (WorkOrigin.finishDeparture(player) && !invalidConfiguration) {
                var access = draftAccess(player, t);
                if (access == Decision.DENIED) {
                    freezeForAccess(t);
                } else if (access == Decision.ALLOWED && t.world != null && t.world.diskPause() == null) {
                    t.tick(limits);
                }
            }
            t.publishControl();
        }

        candidates.forEach(owner -> assign(owner, now));
        writes.tick(System.nanoTime() + 2_000_000L);
        advanceValidations(now);
        visits.tick(world, this::scene);
    }

    void revoke(UUID owner) {
        var entries = byPlayer.get(owner);
        if (entries != null) {
            for (var trial : List.copyOf(entries.values())) {
                freezeForAccess(trial);
            }
        }
        cancelValidations(owner, "", "NBT access revoked");
    }

    private void freezeForAccess(ScratchTrial t) {
        t.revokeAccess();
    }

    private void release(ScratchTrial t) {
        boolean assigned = t.base != null;
        close(t);
        if (assigned) {
            assign(t.owner.player(), t.server.overworld().getGameTime());
        }
    }

    private JsonObject describe(ScratchTrial t, BlockBox plot, boolean statusOnly) {
        var entry = plot == null || statusOnly ? new JsonObject() : Values.box(plot);
        entry.addProperty("number", t.number);
        entry.addProperty("group", t.group);
        t.describeState(entry);
        entry.addProperty("statusOnly", statusOnly);
        if (!statusOnly) {
            entry.addProperty("title", t.title);
            entry.addProperty("agent", t.agent);
            entry.addProperty("size", t.box.sizeX() + " × " + t.box.sizeY() + " × " + t.box.sizeZ());
        }
        return entry;
    }

    private String availability(UUID owner) {
        var active = activeAvailability(owner);
        if (active != null) {
            return active;
        }
        var retry = failedOpen.get(owner);
        return retry == null ? null : switch (retry.failure().kind) {
            case STORAGE -> "storage_creation_failed";
            case WORLD -> "world_unavailable";
        };
    }

    private String activeAvailability(UUID owner) {
        if (invalidConfiguration) {
            return "configuration_unavailable";
        }
        var level = dimensions.get(owner);
        if (level != null) {
            if (level.diskExceeded()) {
                return "storage_limit";
            }
            if (level.failed()) {
                return "world_reset";
            }
            if (level.diskPause() != null) {
                return "storage_unavailable";
            }
        }
        return null;
    }

    private static void describeReason(JsonObject entry, String reason) {
        if (reason == null) {
            return;
        }
        entry.addProperty("reason", reason);
        entry.addProperty("recovery", switch (reason) {
            case "configuration_unavailable" -> "settings";
            case "disabled", "storage_limit", "administrator_frozen" -> "administrator";
            case "access_revoked", "permissions_changed", "owner_frozen", "inspection", "correction" -> "owner";
            case "expired" -> "renew";
            case "model", "reset_required" -> "model";
            case "capacity" -> "release";
            default -> "retry";
        });
    }

    private void describeLifecycle(JsonObject entry, ServerPlayer owner, ScratchTrial t) {
        var reason = availability(t.owner.player());
        if (diskStopped(t)) {
            reason = "storage_limit";
            entry.addProperty("state", "frozen");
            if (entry.has("next")) {
                entry.addProperty("next", "Ask an administrator to resume the lease, or release it.");
            }
        } else if (reason == null) {
            var access = owner == null ? Decision.DENIED : draftAccess(owner, t);
            String freezeReason = t.freezeReason();
            reason = switch (freezeReason) {
                case "administrator" -> "administrator_frozen";
                case "permissions_changed" -> access == Decision.ALLOWED
                        ? "permissions_changed"
                        : access == Decision.UNAVAILABLE ? "access_unavailable" : "access_revoked";
                case "player" -> "owner_frozen";
                case "inspection", "model", "expired", "reset_required", "correction" -> freezeReason;
                default -> access == Decision.DENIED
                        ? "access_revoked"
                        : access == Decision.UNAVAILABLE
                                ? "access_unavailable"
                                : t.base != null ? null : limits.enabled() ? "capacity" : "disabled";
            };
        }
        describeReason(entry, reason);
        if ("correction".equals(reason) && t.needsDesignChange()) {
            entry.addProperty("recovery", "model");
        }
        if (t.requiresAdministrator()) {
            // Revocation determines visibility and status, not who can lift an administrator freeze.
            if ("access_revoked".equals(reason) || "permissions_changed".equals(reason)) {
                entry.addProperty("recovery", "administrator");
            }
            if (entry.has("next") && "administrator".equals(Values.text(entry, "recovery", ""))) {
                entry.addProperty("next", "access_revoked".equals(reason)
                        ? "Restore access, then ask an administrator to resume the lease, or release it."
                        : "Ask an administrator to resume the lease, or release it.");
            }
        }
        if (t.base == null && "capacity".equals(reason)) {
            var level = dimensions.get(t.owner.player());
            if (level != null && exhausted.contains(level)) {
                entry.addProperty("queueReason", "Waiting for existing plots and visitors to leave the old dimension.");
            } else {
                entry.addProperty("queueReason", "Waiting for an available plot.");
            }
        }
        var retry = failedOpen.get(t.owner.player());
        if (retry != null && ("storage_creation_failed".equals(reason) || "world_unavailable".equals(reason))) {
            entry.addProperty("retryTicks", Math.max(0, retry.retryAt() - t.server.overworld().getGameTime()));
        }
        describeDiskRecovery(entry, dimensions.get(t.owner.player()));
    }

    private void describeStorage(JsonObject reply, UUID owner) {
        var level = dimensions.get(owner);
        var former = level == null ? diskFaults.get(owner) : null;
        var usage = former == null ? new JsonObject() : former.usage().deepCopy();
        if (level != null) {
            level.describeDisk(usage);
        }
        if (!usage.has("diskMiB") && !invalidConfiguration) {
            usage.addProperty("diskMiB", limits.maxDiskMiB());
        }
        reply.add("storage", usage);
        var reason = availability(owner);
        if (reason == null) {
            reason = !limits.enabled() ? "disabled" : former != null ? "storage_limit" : null;
        }
        describeReason(reply, reason);
        describeDiskRecovery(reply, level);
    }

    private static void describeDiskRecovery(JsonObject reply, ScratchLevel level) {
        if (level != null && level.diskRetryExhausted()
                && "storage_unavailable".equals(Values.text(reply, "reason", ""))) {
            reply.addProperty("recovery", "settings");
        }
    }

    private boolean diskReviewRequired() {
        return !invalidConfiguration
                && dimensions.values().stream().anyMatch(level -> !level.failed() && level.diskRetryExhausted());
    }

    private boolean inspectable(ServerPlayer player, ScratchTrial t) {
        return !diskStopped(t) && availability(t.owner.player()) == null
                && draftAccess(player, t) == Decision.ALLOWED;
    }

    private boolean mayResume(ServerPlayer owner, ScratchTrial t, boolean admin) {
        boolean stopped = diskStopped(t);
        var player = t.owner.player();
        // A queued draft can rejoin the backoff-controlled allocation path without a level.
        return owner != null && (t.base == null ? activeAvailability(player) : availability(player)) == null
                && draftAccess(owner, t) == Decision.ALLOWED && (admin || !stopped
                        && !t.requiresAdministrator())
                && (t.mayResumeManually() || stopped);
    }

    private ScratchVisits.Scene scene(ServerPlayer viewer, UUID id) {
        var target = trials.get(id);
        if (target == null || target.base == null || target.world != viewer.level() || target.world.failed()
                || diskStopped(target) || availability(target.owner.player()) != null
                || Atelier.useDecision(viewer) != Decision.ALLOWED) {
            return null;
        }

        var player = target.world.getServer().getPlayerList().getPlayer(target.owner.player());
        if (player == null) {
            return null;
        }
        var decision = visitDecision(viewer, target.owner.player())
                .and(draftAccess(player, target)).and(draftAccess(viewer, target));
        if (decision != Decision.ALLOWED) {
            return decision == Decision.UNAVAILABLE ? ScratchVisits.Scene.PAUSED : null;
        }
        var plot = at(target.box, target.offset);
        var draft = describe(target, plot, false);
        if (target.running() && target.players != null) {
            draft.add("probes", target.players.visible());
        }
        var layout = new JsonObject();
        layout.addProperty("player", player.getGameProfile().name());
        layout.add("draft", draft);
        return new ScratchVisits.Scene(new ScratchDisplay.Plot(plot, target.visible()), layout);
    }

    void leave(UUID owner) {
        if (owner == null) {
            cancelAllValidations("NBT trial cancelled on disconnect");
        } else {
            cancelValidations(owner, "", "NBT trial cancelled on disconnect");
        }

        var departing = owner == null ? trials.values() : draftsOf(owner).values();
        for (var t : List.copyOf(departing)) {
            close(t);
        }

        if (owner == null) {
            for (var level : dimensions.values()) {
                if (visits.evacuate(level)) {
                    level.dispose();
                }
            }

            dimensions.clear();
            failedOpen.clear();
            exhausted.clear();
            diskFaults.clear();
            online.clear();
            waitingForAccess.clear();
            requests.clear();
            closedAllocations.clear();
            lastValidation.clear();
            saves.clear();
            visits.clear();
            limits = null;
            invalidConfiguration = false;
            sizeReviewSettings = null;
            serial = 0;
        } else {
            visits.disconnect(owner);
            online.remove(owner);
            waitingForAccess.remove(owner);
            failedOpen.remove(owner);
            diskFaults.remove(owner);
            closedAllocations.remove(owner);
            lastValidation.remove(owner);
        }
    }

    JsonObject manage(ServerPlayer player, JsonObject args) {
        String op = Values.text(args, "op", "get");
        var reply = new JsonObject();
        if (op.equals("back")) {
            visits.back(player);
            return reply;
        }
        if (op.equals("cancelValidation")) {
            var owner = player.getUUID();
            var id = Values.id(args, "validation");
            var queue = validations.get(owner);
            var request = queue == null
                    ? null
                    : queue.stream().filter(job -> job.id.equals(id)).findFirst().orElse(null);
            if (request != null) {
                queue.remove(request);
                if (queue.isEmpty()) {
                    validations.remove(owner, queue);
                }
                lastValidation.put(owner, "stopped");
                request.cancel(new IllegalStateException("NBT trial cancelled by the player"));
            }
            reply.addProperty("cancelled", request != null);
            return reply;
        }

        if (op.equals("label")) {
            String session = Values.required(args, "conversation");
            String next = conversationTitle(args);
            for (var t : draftsOf(player.getUUID()).values()) {
                if (t.owner.session().equals(session)) {
                    t.title = next;
                }
            }

            return reply;
        }
        boolean admin = AtelierPermission.SCRATCH_MANAGE.allowed(player);
        boolean configure = AtelierPermission.SCRATCH_CONFIGURE.allowed(player);
        var target = args.has("owner") ? Values.id(args, "owner") : player.getUUID();
        boolean remote = !target.equals(player.getUUID());
        boolean allowed = op.equals("save") || op.equals("get") ? !remote && configure : admin || !remote;
        reply.addProperty("allowed", allowed);
        reply.addProperty("admin", admin);
        if (!allowed) {
            return reply;
        }

        var server = player.level().getServer();
        var owner = server.getPlayerList().getPlayer(target);
        if (remote && owner == null) {
            throw new IllegalStateException("Player left");
        }
        load();
        long now = server.getTickCount();
        long gameTime = server.overworld().getGameTime();
        if (op.equals("conversationDrafts") || op.equals("releaseDrafts")
                || op.equals("renewReview") || op.equals("renewApprove")) {
            if (remote) {
                throw new IllegalArgumentException("Only the owner can manage a conversation or renew its drafts");
            }
            return op.startsWith("renew")
                    ? renewDraft(player, args, op.equals("renewApprove"), gameTime)
                    : conversationDrafts(player, args, op.equals("releaseDrafts"), gameTime);
        }
        if (op.equals("save")) {
            while (!saves.isEmpty() && saves.peekFirst() <= now - 100) {
                saves.removeFirst();
            }

            if (Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision || saves.size() >= 12) {
                throw new IllegalStateException("Refresh scratch settings before saving");
            }
            boolean retryDisk = Values.flag(args, "retryDiskMeasurement", false);
            if (!retryDisk && sizeReviewSettings != null && !args.has("maxChunks")) {
                throw new IllegalArgumentException("Choose maxChunks to review the previous scratch size limits");
            }
            var current = sizeReviewSettings == null ? limits : sizeReviewSettings;
            var next = current.update(args, AtelierPermission.NBT_CONFIGURE.allowed(player));
            if (retryDisk) {
                if (!next.equals(limits) || !diskReviewRequired()) {
                    throw new IllegalStateException("Refresh scratch settings before retrying storage measurement");
                }
            } else {
                try {
                    next.store(configuration);
                } catch (IOException ex) {
                    throw new IllegalStateException("Could not save scratch settings", ex);
                }

                limits = next;
                invalidConfiguration = false;
                sizeReviewSettings = null;
            }
            failedOpen.clear();
            for (var level : dimensions.values()) {
                level.retryDisk();
                level.checkDisk(server.getTickCount(), limits.maxDiskMiB());
            }
            if (!limits.nbtEdit() || !limits.enabled()) {
                cancelAllValidations(limits.nbtEdit() ? VALIDATION_DISABLED : NBT_DISABLED);
            }

            saves.addLast(now);
            revision++;
            byPlayer.keySet().forEach(id -> assign(id, gameTime));
        } else if (op.equals("destroy")) {
            var t = trials.get(Values.id(args, "lease"));
            var version = args.get("destroyVersion");
            if (version != null && t != null && t.owner.player().equals(target)
                    && version.equals(managementEntry(t, owner, player, admin, gameTime).get("destroyVersion"))) {
                release(t);
            } else {
                reply.addProperty("destroyConflict", true);
            }
        } else if (!op.equals("get") && !op.equals("list")) {
            var t = trials.get(Values.id(args, "lease"));
            if (t == null || !t.owner.player().equals(target)) {
                throw new IllegalStateException("Expired or inaccessible scratch lease");
            }

            t.expire(gameTime);
            if (args.has("destroyVersion") && (op.equals("freeze") || op.equals("resume"))
                    && !args.get("destroyVersion").equals(
                            managementEntry(t, owner, player, admin, gameTime).get("destroyVersion"))) {
                throw new IllegalStateException("The draft changed; refresh before changing its freeze state");
            }
            switch (op) {
                // The legacy visit operation expects every draft in the display. Reject it before teleporting.
                case "visitDraft" -> {
                    if (t.base == null || owner == null || !mayVisit(player, target)
                            || !inspectable(owner, t) || !inspectable(player, t)) {
                        throw new IllegalStateException("Waiting for scratch space or visitor permission");
                    }

                    visits.enter(player, t.world, t.id, t.offset, t.box, t.visible());
                    return reply;
                }
                case "freeze" -> {
                    if (owner != null && draftAccess(owner, t) == Decision.DENIED) {
                        freezeForAccess(t);
                    }
                    t.freeze(remote);
                }
                case "resume" -> {
                    t.checkResume(admin);
                    if (!mayResume(owner, t, admin)) {
                        throw new IllegalStateException("Scratch cannot resume until access or storage is restored");
                    }
                    try {
                        t.resume();
                    } catch (ScratchPlots.Exhausted full) {
                        retirePlot(t);
                        t.resume();
                    }
                    clearDiskStop(t);
                    assign(target, server.overworld().getGameTime());
                }

                default -> throw new IllegalArgumentException("Unknown management action");
            }
            t.publishControl();
        }
        if (configure) {
            var settings = sizeReviewSettings == null ? limits : sizeReviewSettings;
            var data = settings.data();
            if (sizeReviewSettings != null) {
                data.remove("maxChunks");
            }
            reply.add("limits", data);
            reply.addProperty("nbtAcknowledged", settings.acknowledged());
            reply.addProperty("nbtConfigure", AtelierPermission.NBT_CONFIGURE.allowed(player));
            reply.addProperty("revision", revision);
        }

        describeStorage(reply, target);
        if (op.equals("get") || op.equals("save")) {
            reply.addProperty("diskReviewRequired", diskReviewRequired());
            reply.addProperty("sizeReviewRequired", sizeReviewSettings != null);
            return reply;
        }
        reply.addProperty("mayVisit", mayVisit(player, target));
        if (!remote) {
            var pending = new JsonArray();
            var queue = validations.get(target);
            if (queue != null) {
                for (var request : queue) {
                    var job = new JsonObject();
                    job.addProperty("id", request.id.toString());
                    job.addProperty("state", request.started ? "running" : "queued");
                    pending.add(job);
                }
            }
            reply.add("validations", pending);
        }
        var entries = new JsonArray();
        int after = Values.integer(args, "after", 0, 0, Integer.MAX_VALUE);
        int until = Values.integer(args, "until", serial, 0, Integer.MAX_VALUE);

        for (var t : draftsOf(target).tailMap(after, false).values()) {
            if (t.number > until) {
                break;
            }
            entries.add(managementEntry(t, owner, player, admin, gameTime));
        }

        reply.add("entries", entries);
        return reply;
    }

    private JsonObject renewDraft(ServerPlayer player, JsonObject args, boolean approve, long now) {
        var t = trials.get(Values.id(args, "lease"));
        if (t == null || !t.owner.player().equals(player.getUUID())
                || (!approve || args.has("conversation"))
                        && !t.owner.session().equals(Values.required(args, "conversation"))) {
            throw new IllegalArgumentException("Invalid lease");
        }
        t.expire(now);
        if (!t.expired() || !inspectable(player, t)) {
            throw new IllegalStateException("Only an accessible expired draft can be renewed");
        }
        var reply = new JsonObject();
        if (!approve) {
            reply.addProperty("number", t.number);
            reply.addProperty("allocated", t.base != null);
            reply.addProperty("renewVersion", renewalVersion(t));
            return reply;
        }
        if (!renewalVersion(t).equals(Values.required(args, "renewVersion"))) {
            throw new IllegalStateException("Draft or limits changed; request renewal again");
        }
        t.renew(t.base == null ? limits.queueDeadline(now) : limits.deadline(now));
        if (t.base == null) {
            assign(t.owner.player(), now);
        }
        t.publishControl();
        reply.addProperty("renewed", true);
        return reply;
    }

    private String renewalVersion(ScratchTrial t) {
        return t.id + ":" + t.destroyVersion() + ":" + revision;
    }

    private JsonObject conversationDrafts(ServerPlayer player, JsonObject args, boolean release, long now) {
        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"));
        var linked = draftsOf(owner.player()).values().stream().filter(t -> t.owner.equals(owner)).toList();
        var drafts = new JsonArray();
        boolean admin = AtelierPermission.SCRATCH_MANAGE.allowed(player);
        for (var t : linked) {
            var version = managementEntry(t, player, player, admin, now).get("destroyVersion");
            var entry = new JsonObject();
            entry.addProperty("lease", t.id.toString());
            entry.addProperty("number", t.number);
            entry.add("destroyVersion", version);
            drafts.add(entry);
        }
        var reply = new JsonObject();
        if (!release) {
            reply.add("drafts", drafts);
            return reply;
        }
        // Never promote a waiting draft halfway through the approved group or close a later replacement.
        if (!drafts.equals(args.get("drafts"))) {
            throw new IllegalStateException("The associated drafts changed; check them in draft management");
        }
        linked.forEach(this::close);
        assign(owner.player(), now);
        reply.addProperty("released", linked.size());
        return reply;
    }

    private JsonObject managementEntry(ScratchTrial t, ServerPlayer owner, ServerPlayer viewer, boolean admin,
            long now) {
        t.expire(now);
        boolean statusOnly = owner == null || !inspectable(owner, t) || !inspectable(viewer, t);
        var entry = describe(t, statusOnly || t.base == null ? null : at(t.box, t.offset), statusOnly);
        describeLifecycle(entry, owner, t);
        if (!viewer.getUUID().equals(t.owner.player()) && statusOnly && !entry.has("reason")) {
            var viewerAccess = draftAccess(viewer, t);
            if (viewerAccess != Decision.ALLOWED) {
                describeReason(entry, viewerAccess == Decision.DENIED ? "access_revoked" : "access_unavailable");
                if (viewerAccess == Decision.DENIED) {
                    entry.addProperty("recovery", "administrator");
                }
            }
        }
        boolean mayResume = mayResume(owner, t, admin);
        entry.addProperty("mayResume", mayResume);
        entry.addProperty("player", owner == null ? "?" : owner.getGameProfile().name());
        entry.addProperty("lease", t.id.toString());
        entry.addProperty("elapsed", t.elapsed());
        entry.addProperty("remaining", t.expired() ? 0 : Math.ceilDiv(t.expiresAt - now, 20));
        entry.addProperty("allocated", t.base != null);
        String trialHold = t.trialHold();
        if (!trialHold.isEmpty()) {
            entry.addProperty("trialHold", trialHold);
        }
        if (t.expired() && !statusOnly && viewer == owner) {
            entry.addProperty("renewVersion", renewalVersion(t));
        }
        // Lifecycle and access changes invalidate consent; labels and clocks do not.
        entry.addProperty("destroyVersion", t.number + ":" + t.destroyVersion() + ":"
                + Values.required(entry, "state") + ":" + t.freezeReason() + ":"
                + Values.text(entry, "reason", "") + ":" + Values.text(entry, "recovery", "")
                + ":" + statusOnly + ":" + mayResume);
        return entry;
    }

    public static boolean canUse(ServerPlayer player) {
        return useDecision(player) == Decision.ALLOWED;
    }

    private static boolean mayVisit(ServerPlayer viewer, UUID target) {
        return Atelier.useDecision(viewer).and(visitDecision(viewer, target)) == Decision.ALLOWED;
    }

    private static Decision visitDecision(ServerPlayer viewer, UUID target) {
        var visit = AtelierPermission.SCRATCH_VISIT.decision(viewer);
        return viewer.getUUID().equals(target) ? visit : visit.and(AtelierPermission.SCRATCH_MANAGE.decision(viewer));
    }

    private void close(ScratchTrial t) {
        var key = allocationKeys.get(t.id);
        if (key != null) {
            // Keep consumed requests for the owner's connection, even after the draft is gone.
            closedAllocations.computeIfAbsent(key.owner().player(), unused -> new HashSet<>()).add(key);
        }
        forget(t);
        t.close();
    }

    private static BlockBox at(BlockBox src, BlockPos target) {
        if (src.sizeX() <= 0 || src.sizeY() <= 0 || src.sizeZ() <= 0) {
            throw new IllegalArgumentException("Invalid scratch copy dimensions");
        }
        try {
            return BlockBox.of(target, new BlockPos(Math.addExact(target.getX(), src.sizeX() - 1),
                    Math.addExact(target.getY(), src.sizeY() - 1), Math.addExact(target.getZ(), src.sizeZ() - 1)));
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Scratch copy extends beyond valid coordinates");
        }
    }

    private static String conversationTitle(JsonObject args) {
        return label(args, "conversationTitle");
    }

    private static String label(JsonObject args, String field) {
        var title = Values.text(args, field, "").replaceAll("[\\p{Cntrl}\\p{Cf}§]", "").strip();
        return title.substring(0, title.offsetByCodePoints(0, Math.min(32, title.codePointCount(0, title.length()))));
    }

    public static boolean local(JsonObject args) {
        return switch (Values.text(args, "op", "")) {
            case "limits", "allocate", "read", "write", "reset", "run", "release", "freeze", "resume", "stop",
                    "renew", "ponder" ->
                true;
            default -> false;
        };
    }

    private static void requireWorkOrigin(ServerPlayer player) {
        if (isScratch(WorkOrigin.level(player).dimension())) {
            throw new IllegalStateException("Original world unavailable for this visitor");
        }
    }

    private static void requireExportAccess(ServerPlayer player) {
        AtelierServer.require(useDecision(player).and(liveBuildAccess(player)), BUILD_REQUIRED);
    }

    void requireAccess(ServerPlayer player, JsonObject args) {
        requireWorkOrigin(player);
        String op = Values.required(args, "op");
        if (op.equals("export")) {
            requireExportAccess(player);
            return;
        }
        var decision = switch (op) {
            case "limits", "release", "read" -> Atelier.useDecision(player);
            case "import" -> useDecision(player).and(WorldSurvey.readDecision(player));
            default -> useDecision(player);
        };
        AtelierServer.require(decision, op.equals("import")
                ? "Scratch import requires live world read access"
                : SCRATCH_REQUIRED);
    }

    void requireReceiptAccess(ServerPlayer player, JsonObject args, JsonObject reply) {
        requireAccess(player, args);
        load();
        String op = Values.required(args, "op");
        if (op.equals("limits") || op.equals("release")) {
            return;
        }
        if (op.equals("export")) {
            requireExportReceiptAccess(player, Values.required(args, "conversation"), Values.id(args, "lease"));
            return;
        }
        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"));
        var t = op.equals("allocate") && !args.has("request")
                ? requireLease(owner, trials.get(Values.id(reply, "lease")))
                : requireLease(owner, op, args);
        boolean statusOnly = (op.equals("read") || op.equals("allocate")) && Values.flag(reply, "statusOnly", false);
        if (!statusOnly) {
            requireReceiptSource(player, t);
        }
    }

    void requireExportReceiptAccess(ServerPlayer player, String conversation, UUID lease) {
        requireWorkOrigin(player);
        requireExportAccess(player);
        load();
        var t = requireLease(new Owner(player.getUUID(), conversation), trials.get(lease));
        requireReceiptSource(player, t);
    }

    private void requireReceiptSource(ServerPlayer player, ScratchTrial t) {
        String changed = "Scratch lease access changed; poll its current status";
        AtelierServer.require(draftAccess(player, t), changed);
        if (diskStopped(t) || availability(t.owner.player()) != null) {
            throw new IllegalStateException(changed);
        }
    }

    private ScratchTrial requireLease(Owner owner, String op, JsonObject args) {
        var t = args.has("request") && (op.equals("allocate") || op.equals("read"))
                ? allocations.get(new Allocation(owner, Values.id(args, "request")))
                : trials.get(Values.id(args, "lease"));
        return requireLease(owner, t);
    }

    private static ScratchTrial requireLease(Owner owner, ScratchTrial t) {
        if (t == null || !t.owner.equals(owner)) {
            throw new IllegalArgumentException("Invalid lease");
        }
        t.expire(t.server.overworld().getGameTime());
        return t;
    }

    private Decision draftAccess(ServerPlayer player, ScratchTrial t) {
        var access = useDecision(player);
        if (!t.owner.player().equals(player.getUUID()) || !t.sources.isEmpty()) {
            access = access.and(WorldSurvey.readDecision(player));
        }
        if (!t.data.isEmpty()) {
            access = access.and(nbtEditDecision(player));
        }
        return access.and(draftContentsAccess(player, t));
    }

    private static Decision draftContentsAccess(ServerPlayer player, ScratchTrial t) {
        if (!t.hasProtectedData()) {
            return Decision.ALLOWED;
        }
        return t.protectedDataIn(WorkOrigin.level(player).dimension())
                ? NbtTools.readDecision(player)
                : Decision.DENIED;
    }

    private static void requireDraftContents(ServerPlayer player, ScratchTrial t) {
        if (t.hasProtectedData()) {
            if (!t.protectedDataIn(WorkOrigin.level(player).dimension())) {
                throw new IllegalStateException("Return to the original work dimension to access copied block data");
            }
            NbtTools.requireRead(player);
        }
    }

    CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, JsonObject args) {
        requireAccess(player, args);
        var level = WorkOrigin.level(player);
        String op = Values.required(args, "op");
        load();

        if (op.equals("limits")) {
            var options = limits.options(level.getHeight());
            if (sizeReviewSettings != null) {
                options.remove("maxChunks");
            }
            describeStorage(options, player.getUUID());
            var nbt = nbtCapabilities(player);
            options.add("nbt", nbt);
            options.addProperty("canEditNbt", nbt.getAsJsonObject("editDraft").get("allowed").getAsBoolean());
            options.addProperty("canReadContents", nbt.getAsJsonObject("readWorld").get("allowed").getAsBoolean());
            return CompletableFuture.completedFuture(options);
        }

        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"));

        if (!online.contains(owner.player())) {
            join(player);
        }
        if (op.equals("allocate")) {
            var key = args.has("request") ? new Allocation(owner, Values.id(args, "request")) : null;
            var prior = key == null ? null : allocations.get(key);
            var server = level.getServer();
            long now = server.overworld().getGameTime();
            if (prior != null) {
                var current = requireLease(owner, prior);
                // A retry identifies this lease, even after moving dimensions or lowering the quota.
                var size = ScratchLimits.allocation(args, current.box.sizeY());
                if (size.getX() != current.box.sizeX() || size.getZ() != current.box.sizeZ()) {
                    throw new IllegalArgumentException("Allocation request already used with a different size");
                }
                return CompletableFuture.completedFuture(leaseStatus(player, current, key));
            }
            if (key != null && closedAllocations.getOrDefault(owner.player(), Set.of()).contains(key)) {
                throw new IllegalArgumentException("Invalid lease");
            }
            if (invalidConfiguration || !limits.enabled()) {
                throw new IllegalStateException(
                        invalidConfiguration ? CONFIG_UNAVAILABLE : "Scratch disabled by server");
            }
            var size = limits.size(args, level.getHeight());
            ScratchPlots.check(size);
            limits.request(requests.computeIfAbsent(owner.player(), unused -> new ArrayDeque<>()), now);
            var t = new ScratchTrial(owner, server, size, level.getMinY(), limits.queueDeadline(now));
            t.title = conversationTitle(args);
            // The worker identifies a label, not an access boundary within the same conversation.
            t.worker = Values.integer(args, "operator", 0, 0, Integer.MAX_VALUE);
            if (t.worker != 0) {
                t.agent = label(args, "operatorName");
            }

            var entries = byPlayer.computeIfAbsent(owner.player(), unused -> new TreeMap<>());
            t.number = ++serial;
            t.group = entries.values().stream()
                    .filter(row -> row.owner.equals(owner) && row.worker == t.worker)
                    .mapToInt(row -> row.group).findFirst().orElse(t.number);
            trials.put(t.id, t);
            entries.put(t.number, t);
            if (key != null) {
                allocations.put(key, t);
                allocationKeys.put(t.id, key);
            }
            assign(owner.player(), now, t);
            t.publishControl();
            return CompletableFuture.completedFuture(allocationStatus(player, t, key));
        }

        if (op.equals("read") && args.has("request")) {
            if (LOOKUP_SELECTORS.stream().anyMatch(args::has)) {
                throw new IllegalArgumentException(
                        "Allocation lookup only accepts request without a lease or selectors");
            }
            return CompletableFuture.completedFuture(
                    leaseStatus(player, requireLease(owner, op, args),
                            new Allocation(owner, Values.id(args, "request"))));
        }
        if (args.has("request") && !op.equals("export")) {
            throw new IllegalArgumentException("Unexpected request ID for scratch " + op);
        }

        var t = requireLease(owner, op, args);
        // Cleanup and status do not depend on a healthy temporary world or access to protected contents.
        if (op.equals("release")) {
            release(t);
            return CompletableFuture.completedFuture(new JsonObject());
        }
        if (op.equals("read")) {
            String source = Values.text(args, "source", "");
            if (args.has("source") && !source.equals("design") && !source.equals("result")) {
                throw new IllegalArgumentException("Scratch read source must be design or result");
            }
            if (!inspectable(player, t)) {
                if (!invalidConfiguration && draftAccess(player, t) == Decision.DENIED) {
                    freezeForAccess(t);
                }
                var result = readStatus(player, t, source);
                if (args.has("at")) {
                    result.addProperty("ok", false);
                    result.addProperty("error", "Scratch block contents are currently unavailable");
                }
                return CompletableFuture.completedFuture(result);
            }
            var area = readBounds(args, t.box);
            t.check(area);
            if (t.base == null) {
                assign(owner.player(), level.getServer().overworld().getGameTime());
            }
            var result = read(player, t, args, area, source);
            if (args.has("conversationTitle") && inspectable(player, t)) {
                t.title = conversationTitle(args);
            }
            return CompletableFuture.completedFuture(result);
        }

        requireOperational(player, t);
        if (op.equals("renew")) {
            throw new IllegalStateException("Draft renewal requires player approval");
        }
        if (op.equals("freeze") || op.equals("resume")) {
            t.modelFreeze(op.equals("freeze"));
            if (op.equals("resume") && t.base == null) {
                assign(owner.player(), t.server.overworld().getGameTime());
            }
            t.publishControl();
            return CompletableFuture.completedFuture(allocationStatus(player, t, null));
        }
        var receipt = operate(player, site, args, level, op, t);
        if (args.has("conversationTitle")) {
            var title = conversationTitle(args);
            return receipt.thenApply(result -> {
                t.title = title;
                return result;
            });
        }
        return receipt;
    }

    private JsonObject allocationStatus(ServerPlayer player, ScratchTrial t, Allocation key) {
        if (!inspectable(player, t)) {
            return leaseStatus(player, t, key);
        }
        var result = t.info();
        describeLifecycle(result, player, t);
        if (key != null) {
            result.addProperty("request", key.request().toString());
        }
        return result;
    }

    private JsonObject leaseStatus(ServerPlayer player, ScratchTrial t, Allocation key) {
        var result = t.info(new JsonObject(), t.box, false);
        result.addProperty("statusOnly", true);
        describeLifecycle(result, player, t);
        if (key != null) {
            result.addProperty("request", key.request().toString());
        }
        return result;
    }

    private void requireOperational(ServerPlayer player, ScratchTrial t) {
        if (invalidConfiguration) {
            throw new IllegalStateException(CONFIG_UNAVAILABLE);
        }
        if (diskStopped(t)) {
            throw new IllegalStateException("Temporary storage exceeded its limit; an administrator must resume.");
        }
        if (t.world != null) {
            if (t.world.failed()) {
                throw new ScratchLevel.Reset(t.world);
            }
            if (t.world.diskPause() != null) {
                throw new IllegalStateException(t.world.diskPause());
            }
        }
        var access = draftAccess(player, t);
        if (access == Decision.DENIED) {
            freezeForAccess(t);
        }
        if (access == Decision.ALLOWED && "permissions_changed".equals(t.freezeReason())) {
            access = Decision.DENIED;
        }
        AtelierServer.require(access, "Scratch access changed; check read for status or release the lease.");
    }

    private void retirePlot(ScratchTrial t) {
        exhausted.add(t.world);
        t.detachForSpace();
        assign(t.owner.player(), t.server.overworld().getGameTime());
    }

    private CompletableFuture<JsonObject> operate(ServerPlayer player, Worksite site, JsonObject args,
            ServerLevel level, String op, ScratchTrial t) {
        requireDraftContents(player, t);
        if (op.equals("ponder")) {
            try {
                t.ponder(args, specification -> Values.state(t.world, specification));
            } catch (ScratchPlots.Exhausted full) {
                retirePlot(t);
            }
            t.publishControl();
            return CompletableFuture.completedFuture(allocationStatus(player, t, null));
        }
        t.checkOperation(op);
        if (op.equals("stop") || op.equals("reset")) {
            boolean reset = op.equals("reset");
            try {
                if (reset) {
                    t.requireIdle();
                    t.reset();
                } else {
                    t.endTrial();
                }
            } catch (ScratchPlots.Exhausted full) {
                retirePlot(t);
            }
            if (reset) {
                t.consumeReset();
            }
            t.publishControl();
            return CompletableFuture.completedFuture(allocationStatus(player, t, null));
        }
        t.requireIdle();
        if (op.equals("run")) {
            Runnable grant = () -> {
                requireAccess(player, args);
                requireOperational(player, t);
                requireDraftContents(player, t);
            };
            grant.run();
            var result = t.start(args, grant);
            t.publishControl();
            return result;
        }

        if (op.equals("write")) {
            return t.transfer(cancelled -> write(player, t, args, cancelled));
        }

        if (!op.equals("import") && !op.equals("export")) {
            throw new IllegalArgumentException("Unknown scratch operation");
        }
        var area = Values.box(args);
        var target = Values.point(args, "target");
        var dst = at(area, target);
        var real = op.equals("import") ? area : dst;
        if (!level.isInWorldBounds(real.min()) || !level.isInWorldBounds(real.max())) {
            throw new IllegalArgumentException("Scratch copy exceeds the world bounds");
        }

        if (op.equals("import")) {
            t.check(dst);
            return t.transfer(cancelled -> importArea(player, site, t, args, area, target, cancelled));
        }
        t.check(area);
        return t.transfer(cancelled -> exportArea(player, site, t, args, area, target, cancelled));
    }

    static BlockBox readBounds(JsonObject args, BlockBox whole) {
        if (args.has("from") != args.has("to")) {
            throw new IllegalArgumentException("Scratch read requires both from and to");
        }
        return args.has("from") ? Values.box(args) : whole;
    }

    private JsonObject readStatus(ServerPlayer player, ScratchTrial t, String source) {
        var result = leaseStatus(player, t, null);
        if (source.equals("result")) {
            result.addProperty("source", "result");
            result.addProperty("resultReady", false);
            if (!result.has("reason") && !result.has("next")) {
                result.addProperty("next",
                        "No result frame is available. Poll the trial status or explicitly read design.");
            }
        }
        return result;
    }

    private JsonObject read(ServerPlayer player, ScratchTrial t, JsonObject args, BlockBox area, String source) {
        if (!inspectable(player, t) || t.base == null || source.equals("result") && !t.initialized()) {
            return readStatus(player, t, source);
        }

        requireDraftContents(player, t);
        boolean live = t.initialized() && !source.equals("design");
        var result = t.info(args, area, true);
        describeLifecycle(result, player, t);
        result.addProperty("source", live ? "result" : "design");
        var blocks = t.blocks(live);
        ScratchReport.blocks(result, blocks, area, ScratchReport.offset(args, "offset"));
        if (args.has("at")) {
            var pos = Values.point(args, "at");
            t.check(BlockBox.of(pos));
            var state = blocks.getOrDefault(pos, AIR);
            NbtCodec.check(player, state);
            var tag = contents(t, pos, state, live);
            if (tag == null) {
                throw new NbtCodec.Invalid("No block entity at " + pos.toShortString());
            }
            result.add("at", Values.point(pos));
            if ((!live || t.edits.contains(pos)) && t.data.get(pos) == null) {
                result.addProperty("contentsSource", "default");
            }
            result.addProperty("snbt", tag.toString());
            if (result.toString().length() > 180_000) {
                throw new NbtCodec.Invalid("Scratch block data is too large for one response");
            }
        }

        return result;
    }

    private static CompoundTag contents(ScratchTrial t, BlockPos pos, BlockState state, boolean live) {
        if (!live || t.edits.contains(pos)) {
            var tag = t.data.get(pos);
            if (tag != null) {
                return tag;
            }

            return defaultData(t, state);
        }
        return t.liveData(pos, state);
    }

    private CompletableFuture<JsonObject> write(ServerPlayer player, ScratchTrial t, JsonObject args,
            BooleanSupplier cancelled) {
        var parts = args.getAsJsonArray("parts");
        if (parts == null || parts.isEmpty()) {
            throw new IllegalArgumentException("Supply scratch parts");
        }

        ToolCatalog.checkBuildParts(args);
        var edit = t.new Edit();
        var guard = checkCopy(player, t, cancelled);

        var inputs = parts.iterator();
        var step = new Supplier<CompletableFuture<Boolean>>() {
            private BooleanSupplier shape;

            @Override
            public CompletableFuture<Boolean> get() {
                guard.run();
                if (shape == null) {
                    shape = part(player, t, edit, inputs.next().getAsJsonObject());
                }

                if (!shape.getAsBoolean()) {
                    shape = null;
                }
                return CompletableFuture.completedFuture(shape != null || inputs.hasNext());
            }
        };
        return writes.run(step, () -> {
            guard.run();
            if (edit.changesData()) {
                requireNbt(player);
            }
            return edit.commit();
        });
    }

    private BooleanSupplier part(ServerPlayer player, ScratchTrial t, ScratchTrial.Edit edit, JsonObject part) {
        var material = BuildMaterials.scratch(t.world, part);
        var mask = BuildMaterials.only(t.world, part.get("only"));
        var patch = part.has("nbt") ? new NbtPatch(part.getAsJsonObject("nbt")) : null;
        var defaults = patch == null ? null : new HashMap<BlockState, CompoundTag>();
        var edited = patch == null ? null : new HashMap<CompoundTag, CompoundTag>();
        // Overlapping stroke segments must not apply a destructive NBT operation twice to the same cell.
        String shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
        var seen = switch (shape) {
            case "line", "bezier", "sweep", "brush" -> new ScratchCells.Positions(t.box);
            default -> null;
        };
        return ScratchShape.write(part, t.box, pos -> {
            if (seen != null && !seen.add(pos)) {
                return;
            }
            var before = t.blocks(false).getOrDefault(pos, AIR);
            if (!mask.test(before)) {
                return;
            }
            // Filters use the initial design. Material changes and NBT patches compose in request order.
            var current = edit.stateAt(pos);
            var state = material.apply(pos, current);
            var tag = state.is(current.getBlock()) ? edit.dataAt(pos) : null;
            if (patch != null) {
                NbtCodec.check(player, state);
                var base = tag == null ? defaults.computeIfAbsent(state, key -> defaultData(t, key)) : tag;
                if (base == null) {
                    throw new NbtCodec.Invalid("No block entity at " + pos.toShortString());
                }
                var changed = edited.computeIfAbsent(base, patch::apply);
                tag = tag == null && changed.equals(base) ? null : changed;
            }
            edit.put(pos, state, tag);
        });
    }

    private static CompoundTag defaultData(ScratchTrial t, BlockState state) {
        return defaultData(t.base, state, t.world.registryAccess());
    }

    private static CompoundTag defaultData(BlockPos pos, BlockState state, HolderLookup.Provider lookup) {
        try {
            var entity = BlockImage.createEntity(pos, state);
            return entity == null ? null : NbtCodec.saveForRead(entity, lookup);
        } catch (NbtCodec.Invalid | BlockImage.EntityUnavailable invalid) {
            throw invalid;
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            throw new NbtCodec.Invalid(
                    "Default block data is unavailable (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private Runnable checkCopy(ServerPlayer player, ScratchTrial t, BooleanSupplier cancelled) {
        var origin = WorkOrigin.level(player);
        return () -> {
            t.expire(t.server.overworld().getGameTime());
            if (cancelled.getAsBoolean() || trials.get(t.id) != t || t.paused() || t.world == null
                    || player.hasDisconnected() || origin != WorkOrigin.level(player)) {
                throw new IllegalStateException("Scratch lease, dimension or permissions changed");
            }
            requireOperational(player, t);
            requireDraftContents(player, t);
        };
    }

    private CompletableFuture<JsonObject> importArea(ServerPlayer player, Worksite site, ScratchTrial t,
            JsonObject args, BlockBox area, BlockPos target, BooleanSupplier cancelled) {
        boolean copyData = Values.flag(args, "contents", false);
        boolean air = Values.flag(args, "includeAir", true);
        boolean refresh = Values.flag(args, "refresh", false);
        String requested = Values.text(args, "source", "design");
        boolean world = requested.equals("world");
        if (!world && !requested.equals("design")) {
            throw new IllegalArgumentException("Scratch import source must be design or world");
        }
        if (args.has("refresh") && (!world || refresh && !air)) {
            throw new IllegalArgumentException("Scratch refresh requires source=world and includeAir=true");
        }

        var level = WorkOrigin.level(player);
        var windows = new ScratchImport(area);
        var access = checkCopy(player, t, cancelled);
        var projection = world ? new DraftProjection() : site.projection(args);
        var delta = area.min().subtract(target);
        var edit = t.new Edit();
        var palette = new HashMap<Source, Source>();
        var defaults = copyData && !world ? new HashMap<BlockState, CompoundTag>() : null;
        var reads = world ? new LinkedHashMap<BlockPos, SourceRead>() : null;
        var readContents = new boolean[1];
        var inspection = refresh ? SiteMarks.get(level).new Inspection() : null;
        if (inspection != null) {
            inspection.requireSameChunks();
        }
        Runnable check = () -> {
            access.run();
            var read = WorldSurvey.readDenial(player);
            if (read != null) {
                throw new IllegalStateException(read);
            }
            if (readContents[0]) {
                NbtTools.requireRead(player);
            }
            SelectionAccess.current(player).checkRead(area);
            if (inspection != null && inspection.sourceChanged()) {
                throw new IllegalStateException("Source changed during scratch refresh");
            }
        };

        var receipt = writes.run(() -> windows.readNext(player, cancelled, check, projection, (view, pos) -> {
            var chunk = view.chunk(pos);
            var state = world ? chunk.getBlockState(pos) : view.state(pos);
            if (!air && state.isAir()) {
                return;
            }
            if (inspection != null) {
                inspection.source(chunk, pos, copyData ? ObservedBlock.Fields.BLOCK : ObservedBlock.Fields.STATE);
            }
            var version = reads != null && reads.size() < IMPORT_REPORT_LIMIT
                    ? ObservedBlock.version(chunk, pos)
                    : null;
            var original = world && version == null ? state : chunk.getBlockState(pos);
            if (version != null) {
                reads.put(pos, new SourceRead(version, original));
            }

            CompoundTag before = null;
            if (copyData && (original.hasBlockEntity() || chunk.getBlockEntities().containsKey(pos))) {
                if (!readContents[0]) {
                    NbtTools.requireRead(player);
                    readContents[0] = true;
                }
                var entity = BlockImage.liveEntity(chunk, pos, original);
                if (entity != null) {
                    NbtCodec.check(player, original);
                    before = NbtCodec.saveForRead(entity, level.registryAccess());
                }
            }
            var local = pos.subtract(delta);
            var image = new BlockImage(original, before);
            Source source;
            if (refresh) {
                var prior = t.sourceAt(local);
                if (prior == null || !prior.sameLocation(level.dimension(), delta)) {
                    throw new IllegalArgumentException("No matching scratch source at " + pos.toShortString());
                }
                source = prior.refresh(image);
            } else {
                CompoundTag tag = null;
                boolean protectedProjection = false;
                if (copyData && state.hasBlockEntity()) {
                    var proposed = view.planned(pos);
                    tag = proposed == null ? null : proposed.target().data();
                    protectedProjection = tag != null && projection.protectedContents(pos);
                    if (protectedProjection && !readContents[0]) {
                        NbtTools.requireRead(player);
                        readContents[0] = true;
                    }
                    if (tag == null) {
                        tag = state.is(original.getBlock())
                                ? before
                                : defaults.computeIfAbsent(state, key -> defaultData(t, key));
                    }
                    if (tag != null) {
                        NbtCodec.check(player, state);
                        NbtPatch.check(tag);
                    }
                }
                source = new Source(level.dimension(), delta, image, new BlockImage(state.isAir() ? AIR : state, tag));
                edit.importCell(local, palette.computeIfAbsent(source, key -> key), protectedProjection);
                return;
            }
            edit.remember(local, palette.computeIfAbsent(source, key -> key));
        }), () -> {
            check.run();
            if (edit.changesData()) {
                requireNbt(player);
            }
            if (reads == null) {
                return edit.commit();
            }

            reads.entrySet().removeIf(entry -> !entry.getValue().version().current(entry.getKey()));
            if (!reads.isEmpty()) {
                site.checkWorldObservation(player, reads.keySet());
            }
            var result = edit.commit();

            var observed = new LinkedHashMap<BlockPos, ObservedBlock.Version>();
            var blocks = new JsonArray();
            int length = 0;
            for (var entry : reads.entrySet()) {
                var pos = entry.getKey();
                var read = entry.getValue();
                if (read.version().current(pos)) {
                    var line = pos.toShortString() + " " + BlockStateParser.serialize(read.state());
                    if (!blocks.isEmpty() && length + line.length() > 16_000) {
                        break;
                    }
                    length += line.length();
                    observed.put(pos, read.version());
                    blocks.add(line);
                }
            }
            if (!observed.isEmpty()) {
                site.observeWorld(player, args, observed, ObservedBlock.Fields.STATE);
            }
            result.add("sourceBlocks", blocks);
            return result;
        });
        return inspection == null ? receipt : receipt.whenComplete((result, failure) -> inspection.close());
    }

    private CompletableFuture<JsonObject> exportArea(ServerPlayer player, Worksite site, ScratchTrial t,
            JsonObject args, BlockBox area, BlockPos target, BooleanSupplier cancelled) {
        if (!args.has("review")) {
            throw new IllegalArgumentException("Export requires a reviewed design");
        }

        String requested = Values.text(args, "source", "design");
        boolean live = requested.equals("result");
        if (!live && !requested.equals("design")) {
            throw new IllegalArgumentException("Scratch export source must be design or result");
        }
        if (args.has("refresh")) {
            throw new IllegalArgumentException("Scratch refresh is only supported by import");
        }
        if (live && !t.resultReady()) {
            throw new IllegalArgumentException("Run a valid trial first");
        }
        boolean copyData = Values.flag(args, "contents", false);
        boolean air = Values.flag(args, "includeAir", false);
        var delta = target.subtract(area.min());
        var dimension = WorkOrigin.level(player).dimension();
        var check = checkCopy(player, t, cancelled);

        return site.submit(player, args, () -> {
            check.run();
            var blocks = t.blocks(live);
            var plan = BuildPlan.scratch(args, check, (pos, before) -> {
                var local = pos.subtract(delta);
                var source = t.sourceAt(local);
                if (source == null || !source.sameLocation(dimension, delta)) {
                    return;
                }
                boolean compareContents = source.original().data() != null;
                var state = blocks.getOrDefault(local, AIR);
                boolean replaceContents = before.data() != null && (!state.is(before.state().getBlock()) || copyData);
                if (compareContents || replaceContents) {
                    NbtTools.requireRead(player);
                }
                before.requireValidEntity(pos);
                if (!source.original().matches(before)) {
                    throw sourceConflict(pos, source.original(), before);
                }
                if (replaceContents && !source.canReplaceContents(before)
                        && (!state.is(before.state().getBlock())
                                || !Objects.equals(before.data(), contents(t, local, state, live)))) {
                    throw new IllegalStateException("Block entity contents at " + pos.toShortString()
                            + " were not copied or changed since import; export state only without replacing"
                            + " the block");
                }
            });
            var write = plan.scratchWriter();
            var positions = air ? Shapes.positions(area) : blocks.matching(area, 0).iterator();
            return site.copyArea(positions, check, pos -> {
                var state = blocks.getOrDefault(pos, AIR);
                CompoundTag tag = null;
                if (copyData && state.hasBlockEntity()) {
                    tag = contents(t, pos, state, live);
                    if (tag != null) {
                        NbtCodec.check(player, state);
                        NbtPatch.check(tag);
                    }
                }

                var image = new BlockImage(state, tag);
                var source = t.sourceAt(pos);
                if (source == null || !source.sameLocation(dimension, delta) || !image.matches(source.design())) {
                    write.accept(pos.offset(delta), image);
                }
            }, () -> plan);
        });
    }

    private static IllegalStateException sourceConflict(BlockPos pos, BlockImage original, BlockImage current) {
        var difference = original.state() == current.state()
                ? "block entity contents changed"
                : BlockStateParser.serialize(original.state()) + " -> " + BlockStateParser.serialize(current.state());
        return new IllegalStateException("Scratch source changed at " + pos.toShortString() + " (" + difference
                + "); use world import with refresh=true to keep the draft");
    }
}
