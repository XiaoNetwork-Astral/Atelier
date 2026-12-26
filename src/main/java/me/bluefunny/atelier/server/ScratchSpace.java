package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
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
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.geometry.ScratchShape;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchTrial.Owner;
import me.bluefunny.atelier.server.ScratchTrial.Source;

/** Owns temporary plots and advances each simulation on the lease clock. */
public final class ScratchSpace {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final Map<UUID, ScratchLevel> dimensions = new HashMap<>();
    private final Map<UUID, NbtTrial> validations = new LinkedHashMap<>();
    // Validation of an export runs while that active draft is locked and cannot simulate.
    private final Map<UUID, ScratchTrial> validatingExports = new HashMap<>();

    private final Map<UUID, ScratchTrial> trials = new LinkedHashMap<>();
    private final Set<ScratchTrial> active = new LinkedHashSet<>();
    private final Map<Owner, Set<ScratchTrial>> groups = new HashMap<>();
    private final Map<UUID, NavigableMap<Integer, ScratchTrial>> byPlayer = new HashMap<>();

    private final Set<UUID> online = new HashSet<>();
    private final Set<UUID> waitingForAccess = new HashSet<>();
    private final ScratchVisits visits = new ScratchVisits();
    private final WorkSlices writes = new WorkSlices();
    private ScratchLimits limits;
    private final ArrayDeque<Long> saves = new ArrayDeque<>();
    private int serial;
    private int revision;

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

    public static void saveOrigin(ServerPlayer p, ValueOutput out) {
        if (p.level() instanceof ScratchLevel level) {
            var origin = level.origins.get(p.getUUID());
            if (origin != null) {
                origin.write(out);
            }
        }
    }

    private boolean canReadContents(ServerPlayer player) {
        // Spectating the virtual copy is temporary. Recheck all live permission nodes even while visiting.
        return (player.isCreative() || visits.creativeOrigin(player)) && Structures.hasContentsPermission(player);
    }

    boolean canEditNbt(ServerPlayer player) {
        load();
        return limits.nbtEdit() && AtelierPermission.NBT_EDIT.allowed(player) && canUse(player)
                && NativeBatch.canBuild(player) && canReadContents(player);
    }

    void requireNbt(ServerPlayer player) {
        load();
        if (!limits.nbtEdit()) {
            throw new IllegalStateException("NBT editing is disabled by the administrator");
        }
        if (!canEditNbt(player)) {
            throw new IllegalStateException(
                    "NBT editing needs atelier.nbt.edit, scratch, build and block entity access");
        }
    }

    CompoundTag defaults(ServerPlayer player, BlockState state) {
        requireNbt(player);
        NbtCodec.check(player, state);
        if (limits.maxAreas() == 0) {
            throw new IllegalStateException("Scratch disabled by server");
        }

        capacity(player, null);
        var level = world(player);
        try {
            var entity = NbtCodec.create(new BlockPos(2, 64, 2), state);
            entity.setLevel(level);
            return NbtCodec.save(entity, level.registryAccess());
        } catch (NbtCodec.Invalid invalid) {
            throw invalid;
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
            level.fault("default block entity", failure);
            throw new ScratchLevel.Reset(level);
        }
    }

    CompletableFuture<JsonObject> validate(ServerPlayer player, List<NbtBatch.Sample> samples,
            int ticks, boolean diagnostic, Runnable guard, UUID exportId) {
        requireNbt(player);
        var owner = player.getUUID();
        var export = exportId == null ? null : trials.get(exportId);
        if (exportId != null && (export == null || !export.owner.player().equals(owner) || !active.contains(export)
                || !export.transferring())) {
            throw new IllegalStateException("Scratch export no longer active");
        }

        capacity(player, export);
        var source = player.level();
        var job = new NbtTrial(world(player), player, samples, ticks, diagnostic, () -> {
            if (player.hasDisconnected() || player.level() != source || !canEditNbt(player)) {
                throw new IllegalStateException("NBT access changed");
            }

            guard.run();
        });
        validations.put(owner, job);
        if (export != null) {
            validatingExports.put(owner, export);
        }

        return job.receipt.whenComplete((result, error) -> {
            validations.remove(owner, job);
            validatingExports.remove(owner);
            assign();
        });
    }

    private int occupiedSlots() {
        return active.size() + validations.size() - validatingExports.size();
    }

    private void capacity(ServerPlayer player, ScratchTrial export) {
        var owner = player.getUUID();
        if (!online.contains(owner)) {
            join(player);
        }

        if (validations.containsKey(owner)) {
            throw new IllegalStateException("Wait for your previous NBT trial to finish");
        }
        if (export != null) {
            return;
        }
        if (occupiedSlots() >= limits.capacity(online.size()) ||
                active.stream().filter(t -> t.owner.player().equals(owner)).count() >= limits
                        .perPlayer()) {
            throw new IllegalStateException("NBT validation needs a free scratch slot");
        }
    }

    ScratchLevel world(ServerPlayer player) {
        return world(player.level().getServer(), player.getUUID());
    }

    ScratchLevel world(MinecraftServer server, UUID player) {
        var world = dimensions.computeIfAbsent(player, owner -> ScratchLevel.create(server, owner));
        if (world.failed()) {
            throw new ScratchLevel.Reset(world);
        }

        world.idleSince = -1;
        return world;
    }

    // Runs outside the iteration over server levels. Never unregister a level containing a visitor.
    void maintain(MinecraftServer server) {
        for (var level : List.copyOf(dimensions.values())) {
            level.checkDisk(server.getTickCount(), limits.maxDiskMiB());
            level.register();
        }

        advance(server.overworld());
        for (var job : List.copyOf(validations.values())) {
            job.advance();
        }
        for (var level : List.copyOf(dimensions.values())) {
            var owner = level.owner;
            if (level.failed()) {
                level.warnOwner();

                for (var trial : List.copyOf(active)) {
                    if (trial.world == level) {
                        abort(trial);
                    }
                }
            }

            boolean occupied = validations.containsKey(owner)
                    || active.stream().anyMatch(t -> t.world == level);
            if (!occupied && level.idleSince < 0) {
                level.idleSince = server.getTickCount();
            }

            if (occupied) {
                level.idleSince = -1;
            }
            if (level.failed() || !online.contains(owner)
                    || !occupied && server.getTickCount() - level.idleSince >= 200) {
                visits.evacuate(level);
                if (level.players().isEmpty()) {
                    dimensions.remove(owner, level);
                    level.dispose();
                    assign();
                }
            }
        }
    }

    private void abort(ScratchTrial trial) {
        forget(trial);
        trial.abort();
    }

    private void forget(ScratchTrial trial) {
        if (!trials.remove(trial.id, trial)) {
            return;
        }
        active.remove(trial);
        validatingExports.remove(trial.owner.player(), trial);
        var group = groups.get(trial.owner);
        group.remove(trial);
        if (group.isEmpty()) {
            groups.remove(trial.owner);
        }

        var index = byPlayer.get(trial.owner.player());
        index.remove(trial.number);
        if (index.isEmpty()) {
            byPlayer.remove(trial.owner.player());
            waitingForAccess.remove(trial.owner.player());
        }
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("atelier-scratch.properties");
    }

    private void load() {
        if (limits == null) {
            limits = ScratchLimits.read(file());
        }
    }

    void join(ServerPlayer player) {
        boolean joined = online.add(player.getUUID());
        visits.recover(player);
        if (joined) {
            assign();
        }
    }

    private void assign() {
        if (limits != null) {
            assign(trials.values());
        }
    }

    private boolean accessRestored(ServerPlayer applicant) {
        if (waitingForAccess.isEmpty() || occupiedSlots() >= limits.capacity(online.size())) {
            return false;
        }

        // Recheck at most one permission per deferred owner, regardless of their number of queued leases.
        var players = applicant.level().getServer().getPlayerList();
        return waitingForAccess.removeIf(id -> {
            var owner = players.getPlayer(id);
            return owner != null && canUse(owner);
        });
    }

    private void assign(Iterable<ScratchTrial> candidates) {
        int free = limits.capacity(online.size()) - occupiedSlots();
        if (free <= 0) {
            return;
        }

        var used = new HashMap<UUID, Integer>();
        for (var id : validations.keySet()) {
            if (!validatingExports.containsKey(id)) {
                used.put(id, 1);
            }
        }

        active.forEach(trial -> used.merge(trial.owner.player(), 1, Integer::sum));
        for (var t : candidates) {
            if (t.base != null || t.paused() || used.getOrDefault(t.owner.player(), 0) >= limits.perPlayer()) {
                continue;
            }

            var player = t.server.getPlayerList().getPlayer(t.owner.player());
            if (player == null || !canUse(player)) {
                // Avoid redoing permission lookups for every waiting lease belonging to the same owner.
                waitingForAccess.add(t.owner.player());
                used.put(t.owner.player(), limits.perPlayer());
                continue;
            }
            waitingForAccess.remove(t.owner.player());
            if (!t.allocate(() -> world(player))) {
                continue;
            }

            active.add(t);
            used.merge(t.owner.player(), 1, Integer::sum);
            if (--free <= 0) {
                break;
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
        if (!t.box.contains(local) || !t.count(pos, "write")) {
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
                && t.count(pos, "neighbor");
    }

    public static boolean event(ServerLevel level, BlockPos p, Block block, int type, int data) {
        if (!isScratch(level.dimension())) {
            return false;
        }

        if (NbtTrial.event(level, p, block, type, data)) {
            return true;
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

    boolean visiting(UUID player) {
        return visits.active(player);
    }

    private void advance(ServerLevel world) {
        boolean freed = false;
        for (var t : List.copyOf(active)) {
            var player = world.getServer().getPlayerList().getPlayer(t.owner.player());
            if (!trials.containsKey(t.id)) {
                continue;
            }
            if (t.world != null && t.world.failed()) {
                abort(t);
                freed = true;
            } else if (player == null) {
                close(t);
                freed = true;
            } else if (!canUse(player) || !t.data.isEmpty() && !canEditNbt(player)) {
                freezeForAccess(t);
            } else {
                t.tick(limits);
            }
        }

        if (freed) {
            assign();
        }
        writes.tick(System.nanoTime() + 2_000_000L);
        visits.tick(world, this::scene);
    }

    void revoke(UUID owner) {
        var entries = byPlayer.get(owner);
        if (entries != null) {
            for (var trial : List.copyOf(entries.values())) {
                freezeForAccess(trial);
            }
        }
        // Closing unallocated leases cannot open a slot. Only a validation might have to return one.
        var validation = validations.get(owner);
        if (validation != null) {
            validation.cancel("NBT access revoked");
        }
    }

    private void freezeForAccess(ScratchTrial t) {
        if (t.base == null) {
            close(t);
            return;
        }

        t.freeze(false);
    }

    private void release(ScratchTrial t) {
        boolean assigned = t.base != null;
        close(t);
        if (assigned) {
            assign();
        }
    }

    private JsonObject describe(ScratchTrial t) {
        var entry = t.base == null ? new JsonObject() : Values.box(at(t.box, t.offset));
        entry.addProperty("number", t.number);
        entry.addProperty("title", t.title);
        entry.addProperty("agent", t.agent);
        entry.addProperty("worker", t.owner.worker());
        entry.addProperty("group", t.group);
        t.describeState(entry);
        entry.addProperty("size", t.box.sizeX() + " × " + t.box.sizeY() + " × " + t.box.sizeZ());
        return entry;
    }

    private ScratchVisits.Scene scene(ServerPlayer viewer, UUID id) {
        var target = trials.get(id);
        if (target == null || target.base == null || target.world != viewer.level() || target.world.failed()
                || !mayVisit(viewer, target.owner.player())) {
            return null;
        }

        var player = target.world.getServer().getPlayerList().getPlayer(target.owner.player());
        if (player == null) {
            return null;
        }
        var plots = new ArrayList<ScratchDisplay.Plot>();
        var children = new JsonArray();
        var bounds = at(target.box, target.offset);

        for (var t : active) {
            if (!t.owner.player().equals(target.owner.player())) {
                continue;
            }
            var child = describe(t);
            if (t.running() && t.players != null) {
                child.add("probes", t.players.visible());
            }

            children.add(child);
            var plot = at(t.box, t.offset);
            var low = bounds.min();
            var high = bounds.max();
            bounds = BlockBox.of(new BlockPos(Math.min(low.getX(), plot.min().getX()),
                    Math.min(low.getY(), plot.min().getY()), Math.min(low.getZ(), plot.min().getZ())),
                    new BlockPos(Math.max(high.getX(), plot.max().getX()), Math.max(high.getY(), plot.max().getY()),
                            Math.max(high.getZ(), plot.max().getZ())));
            plots.add(new ScratchDisplay.Plot(plot, t.visible()));
        }

        var layout = Values.box(BlockBox.of(bounds.min().offset(-1, -1, -1), bounds.max().offset(1, 1, 1)));
        layout.addProperty("player", player.getGameProfile().name());

        layout.add("drafts", children);
        return new ScratchVisits.Scene(plots, layout);
    }

    void leave(UUID owner) {
        for (var entry : List.copyOf(validations.entrySet())) {
            if (owner == null || entry.getKey().equals(owner)) {
                entry.getValue().cancel("NBT trial cancelled on disconnect");
            }
        }

        for (var t : List.copyOf(trials.values())) {
            if (owner == null || owner.equals(t.owner.player())) {
                close(t);
            }
        }

        if (owner == null) {
            for (var level : dimensions.values()) {
                visits.evacuate(level);
                level.dispose();
            }

            dimensions.clear();
            online.clear();
            waitingForAccess.clear();
            saves.clear();
            visits.clear();
            limits = null;
            serial = 0;
        } else {
            visits.disconnect(owner);
            online.remove(owner);
            waitingForAccess.remove(owner);
            if (!trials.isEmpty()) {
                assign();
            }
        }
    }

    JsonObject manage(ServerPlayer player, JsonObject args) {
        String op = Values.text(args, "op", "get");
        var reply = new JsonObject();
        if (op.equals("back")) {
            visits.back(player);
            return reply;
        }

        if (op.equals("label")) {
            String session = Values.required(args, "conversation");
            String next = conversationTitle(args);
            for (var t : trials.values()) {
                if (t.owner.player().equals(player.getUUID()) && t.owner.session().equals(session)) {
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

        if (remote && player.level().getServer().getPlayerList().getPlayer(target) == null) {
            throw new IllegalStateException("Player left");
        }
        load();
        var server = player.level().getServer();
        long now = server.getTickCount();
        if (op.equals("save")) {
            while (!saves.isEmpty() && saves.peekFirst() <= now - 100) {
                saves.removeFirst();
            }

            if (Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision || saves.size() >= 12) {
                throw new IllegalStateException("Refresh scratch settings before saving");
            }
            var next = limits.update(args, AtelierPermission.NBT_CONFIGURE.allowed(player));
            try {
                next.store(file());
            } catch (IOException ex) {
                throw new IllegalStateException("Could not save scratch settings", ex);
            }

            limits = next;
            if (!limits.nbtEdit()) {
                for (var job : List.copyOf(validations.values())) {
                    job.cancel("NBT editing disabled");
                }
            }

            saves.addLast(now);
            revision++;
            assign();
        } else if (!op.equals("get") && !op.equals("list")) {
            var t = trials.get(Values.id(args, "lease"));
            if (t == null || !t.owner.player().equals(target)) {
                throw new IllegalStateException("Expired or inaccessible scratch lease");
            }

            switch (op) {
                case "visit" -> {
                    if (t.base == null || !mayVisit(player, target)) {
                        throw new IllegalStateException("Waiting for scratch space or visitor permission");
                    }

                    visits.enter(player, t.world, t.id, t.offset, t.box, t.visible());
                    return reply;
                }
                case "destroy" -> release(t);
                case "freeze" -> t.freeze(remote);
                case "resume" -> {
                    t.checkResume(admin);
                    var owner = server.getPlayerList().getPlayer(t.owner.player());
                    if (owner == null || !canUse(owner) || !t.data.isEmpty() && !canEditNbt(owner)) {
                        throw new IllegalStateException("Scratch owner lacks access");
                    }
                    t.resume();
                    assign();
                }

                default -> throw new IllegalArgumentException("Unknown management action");
            }
        }
        if (configure) {
            reply.add("limits", limits.data());
            reply.addProperty("nbtAcknowledged", limits.acknowledged());
            reply.addProperty("nbtConfigure", AtelierPermission.NBT_CONFIGURE.allowed(player));
            reply.addProperty("revision", revision);
        }

        reply.addProperty("visiting", visits.watching(player));
        if (op.equals("get") || op.equals("save")) {
            return reply;
        }
        var entries = new JsonArray();
        var owner = server.getPlayerList().getPlayer(target);
        int after = Values.integer(args, "after", 0, 0, Integer.MAX_VALUE);
        int until = Values.integer(args, "until", serial, 0, Integer.MAX_VALUE);
        var ordered = byPlayer.getOrDefault(target, Collections.emptyNavigableMap());
        int last = after;

        for (var t : ordered.tailMap(after, false).values()) {
            if (t.number > until) {
                break;
            }
            // Keep each packet comfortably below the reply limit, including escaped titles and agent names.
            if (entries.size() == 128) {
                reply.addProperty("after", last);
                reply.addProperty("until", until);
                break;
            }

            var entry = describe(t);
            entry.addProperty("player", owner == null ? "?" : owner.getGameProfile().name());
            entry.addProperty("lease", t.id.toString());
            entry.addProperty("elapsed", t.elapsed());
            entry.addProperty("allocated", t.base != null);
            entries.add(entry);
            last = t.number;
        }

        reply.add("entries", entries);
        return reply;
    }

    public static boolean canUse(ServerPlayer player) {
        return AtelierPermission.SCRATCH_USE.allowed(player) && NativeBatch.canEdit(player);
    }

    private static boolean mayVisit(ServerPlayer viewer, UUID target) {
        return AtelierPermission.SCRATCH_VISIT.allowed(viewer) && Atelier.canUse(viewer)
                && (viewer.getUUID().equals(target) || AtelierPermission.SCRATCH_MANAGE.allowed(viewer));
    }

    private void close(ScratchTrial t) {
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
            case "limits", "allocate", "read", "write", "reset", "run", "release" -> true;
            default -> false;
        };
    }

    CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, JsonObject args) {
        var level = player.level();
        if (isScratch(level.dimension()) && (!visits.watching(player) || !local(args))
                || !canUse(player)) {
            throw new IllegalStateException("Scratch dimension or Axiom permissions unavailable");
        }

        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"),
                Values.integer(args, "operator", 0, 0, Integer.MAX_VALUE));
        String op = Values.required(args, "op");
        load();

        if (op.equals("limits")) {
            var options = limits.options(level.getServer().overworld().getHeight() - 2);
            options.addProperty("perPlayer", limits.perPlayer());
            options.addProperty("maxAreas", limits.maxAreas());
            options.addProperty("canEditNbt", canEditNbt(player));
            options.addProperty("canReadContents", canReadContents(player));
            return CompletableFuture.completedFuture(options);
        }

        if (!online.contains(owner.player())) {
            join(player);
        }
        if (waitingForAccess.remove(owner.player())) {
            assign();
        }

        if (op.equals("allocate")) {
            var size = limits.size(args, level.getServer().overworld().getHeight() - 2);
            ScratchPlots.check(size);
            if (limits.maxAreas() == 0) {
                throw new IllegalStateException("Scratch disabled by server");
            }

            var t = new ScratchTrial(owner, player.level().getServer(), size);
            t.number = ++serial;
            t.title = conversationTitle(args);
            if (owner.worker() != 0) {
                t.agent = label(args, "operatorName");
            }

            var group = groups.computeIfAbsent(owner, key -> new LinkedHashSet<>());
            t.group = group.isEmpty() ? t.number : group.iterator().next().group;
            group.add(t);
            trials.put(t.id, t);
            byPlayer.computeIfAbsent(owner.player(), key -> new TreeMap<>()).put(t.number, t);
            // A permission provider can restore a different player's access before their next poll.
            if (accessRestored(player)) {
                assign();
            } else {
                assign(List.of(t));
            }

            return CompletableFuture.completedFuture(t.info());
        }

        var t = trials.get(Values.id(args, "lease"));
        if (t == null || !owner.player().equals(t.owner.player()) || !owner.session().equals(t.owner.session())) {
            throw new IllegalArgumentException("Invalid lease");
        }
        var world = t.world;
        if (world != null && world.failed()) {
            throw new ScratchLevel.Reset(world);
        }
        t.checkOperation(op);

        // Release must remain possible while an edit or simulation is waiting for its next slice.
        if (op.equals("release")) {
            release(t);
            return CompletableFuture.completedFuture(new JsonObject());
        }

        if (args.has("conversationTitle")) {
            t.title = conversationTitle(args);
        }
        if (!t.data.isEmpty()) {
            requireNbt(player);
        }

        if (op.equals("read")) {
            if (t.base == null) {
                return CompletableFuture.completedFuture(t.info());
            }
            return CompletableFuture.completedFuture(read(player, t, args));
        }

        t.requireIdle();

        if (op.equals("reset")) {
            t.reset();
            return CompletableFuture.completedFuture(t.info());
        }
        if (op.equals("run")) {
            return t.start(args);
        }

        if (op.equals("write")) {
            return t.transfer(cancelled -> write(player, t, args, cancelled));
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
        if (!op.equals("export")) {
            throw new IllegalArgumentException("Unknown scratch operation");
        }

        t.check(area);
        return t.transfer(cancelled -> exportArea(player, site, t, args, area, target, cancelled));
    }

    private JsonObject read(ServerPlayer player, ScratchTrial t, JsonObject args) {
        var area = args.has("from") ? Values.box(args) : t.box;
        t.check(area);
        var result = t.info(args, area);
        boolean live = t.initialized() && !"design".equals(Values.text(args, "source", "result"));
        result.addProperty("source", live ? "result" : "design");
        var blocks = t.blocks(live);
        ScratchReport.blocks(result, blocks, area, ScratchReport.offset(args, "offset"));
        if (args.has("at")) {
            if (!canReadContents(player)) {
                throw new IllegalStateException("Reading scratch block data requires creative and contents access");
            }

            var pos = Values.point(args, "at");
            t.check(BlockBox.of(pos));
            var state = blocks.getOrDefault(pos, AIR);
            NbtCodec.check(player, state);
            var tag = contents(t, pos, state, live);
            result.add("at", Values.point(pos));
            result.addProperty("snbt", tag.toString());
        }

        return result;
    }

    private static CompoundTag contents(ScratchTrial t, BlockPos pos, BlockState state, boolean live) {
        if (!live || t.edits.get(pos) != null) {
            var tag = t.data.get(pos);
            if (tag != null) {
                return tag;
            }

            return defaultData(t, state);
        }
        var p = t.base.offset(pos);
        try {
            var entity = t.world.getBlockEntity(p);
            NbtCodec.verify(entity, p, state);
            return NbtCodec.save(entity, t.world.registryAccess());
        } catch (NbtCodec.Invalid invalid) {
            throw invalid;
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            t.world.fault("block entity read", failure);
            throw new ScratchLevel.Reset(t.world);
        }
    }

    private CompletableFuture<JsonObject> write(ServerPlayer player, ScratchTrial t, JsonObject args,
            BooleanSupplier cancelled) {
        var parts = args.getAsJsonArray("parts");
        if (parts == null || parts.isEmpty()) {
            throw new IllegalArgumentException("Supply scratch parts");
        }

        ToolCatalog.checkBuildParts(args);
        var edit = t.new Edit();
        boolean data = !t.data.isEmpty() || parts.asList().stream().anyMatch(p -> p.getAsJsonObject().has("nbt"));
        Runnable guard = () -> {
            if (cancelled.getAsBoolean() || t.world.failed() || t.paused() || player.hasDisconnected()
                    || !canUse(player)) {
                throw new IllegalStateException("Scratch lease or permissions changed");
            }
            if (data) {
                requireNbt(player);
            }
        };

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
        return writes.run(step, edit::commit);
    }

    private BooleanSupplier part(ServerPlayer player, ScratchTrial t, ScratchTrial.Edit edit, JsonObject part) {
        var material = BuildMaterials.scratch(t.world, part);
        var mask = BuildMaterials.only(t.world, part.get("only"));
        var patch = part.has("nbt") ? new NbtPatch(part.getAsJsonObject("nbt")) : null;
        var defaults = new HashMap<BlockState, CompoundTag>();
        var edited = new HashMap<CompoundTag, CompoundTag>();
        // Overlapping stroke segments must not apply a destructive NBT operation twice to the same cell.
        String shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
        var seen = switch (shape) {
            case "line", "bezier", "sweep", "brush" -> new ScratchCells<Boolean>(t.box);
            default -> null;
        };
        return ScratchShape.write(part, t.box, pos -> {
            if (seen != null) {
                if (seen.get(pos) != null) {
                    return;
                }

                seen.put(pos, true);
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
                if (tag == null) {
                    tag = defaults.computeIfAbsent(state, key -> defaultData(t, key));
                }

                tag = edited.computeIfAbsent(tag, patch::apply);
            }
            edit.put(pos, state, tag);
        });
    }

    private static CompoundTag defaultData(ScratchTrial t, BlockState state) {
        try {
            var entity = NbtCodec.create(t.base, state);
            entity.setLevel(t.world);
            return NbtCodec.save(entity, t.world.registryAccess());
        } catch (NbtCodec.Invalid invalid) {
            throw invalid;
        } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError failure) {
            t.world.fault("default block entity", failure);
            throw new ScratchLevel.Reset(t.world);
        }
    }

    private Runnable checkCopy(ServerPlayer player, ScratchTrial t, BooleanSupplier cancelled, boolean contents) {
        var origin = player.level();
        return () -> {
            if (cancelled.getAsBoolean() || trials.get(t.id) != t || t.paused() || t.world.failed()
                    || player.hasDisconnected() || origin != player.level() || !canUse(player)) {
                throw new IllegalStateException("Scratch lease, dimension or permissions changed");
            }
            if (contents) {
                requireNbt(player);
                NbtTools.requireRead(player);
            }
        };
    }

    private CompletableFuture<JsonObject> importArea(ServerPlayer player, Worksite site, ScratchTrial t,
            JsonObject args, BlockBox area, BlockPos target, BooleanSupplier cancelled) {
        boolean copyData = Values.flag(args, "contents", false);
        var level = player.level();
        SelectionAccess.current(player).checkRead(area);
        var windows = new ScratchImport(area);
        var access = checkCopy(player, t, cancelled, copyData);
        Runnable check = () -> {
            access.run();
            SelectionAccess.current(player).checkRead(area);
        };

        var projection = "world".equals(Values.text(args, "source", "design"))
                ? new DraftProjection()
                : site.projection(args);
        var delta = area.min().subtract(target);
        var edit = t.new Edit();
        var palette = new HashMap<Source, Source>();
        return writes.run(() -> windows.readNext(player, cancelled, check, projection, (view, pos) -> {
            var chunk = view.chunk(pos);
            if (chunk == null || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != chunk) {
                throw new IllegalStateException("Source chunk changed, import again");
            }

            var original = chunk.getBlockState(pos);
            var state = view.state(pos);
            CompoundTag before = null;
            CompoundTag data = null;
            if (copyData && original.hasBlockEntity()) {
                NbtCodec.check(player, original);
                var entity = chunk.getBlockEntity(pos);
                NbtCodec.verify(entity, pos, original);
                before = NbtCodec.save(entity, level.registryAccess());
            }

            if (copyData && state.hasBlockEntity()) {
                NbtCodec.check(player, state);
                var proposed = view.planned(pos);
                data = proposed == null ? null : proposed.target().data();
                if (data == null && state.is(original.getBlock())) {
                    data = before;
                }

                if (data != null) {
                    NbtPatch.check(data);
                }
            }
            var local = pos.subtract(delta);
            var source = new Source(level.dimension(), delta, new BlockImage(original, before),
                    new BlockImage(state, data));
            var shared = palette.computeIfAbsent(source, key -> key);
            edit.importCell(local, shared);
        }), () -> {
            check.run();
            return edit.commit();
        });
    }

    private CompletableFuture<JsonObject> exportArea(ServerPlayer player, Worksite site, ScratchTrial t,
            JsonObject args, BlockBox area, BlockPos target, BooleanSupplier cancelled) {
        if (!args.has("review")) {
            throw new IllegalArgumentException("Export requires a reviewed design");
        }

        boolean live = "result".equals(Values.text(args, "source", "design"));
        if (live && !t.resultReady()) {
            throw new IllegalArgumentException("Run a valid trial first");
        }
        boolean copyData = Values.flag(args, "contents", false);
        boolean air = Values.flag(args, "includeAir", false);
        var delta = target.subtract(area.min());
        var dimension = player.level().dimension();
        var check = checkCopy(player, t, cancelled, copyData);

        return site.submit(player, args, () -> {
            check.run();
            var plan = BuildPlan.scratch(args, check, (pos, before) -> {
                var source = t.sourceAt(pos.subtract(delta));
                if (source != null && source.sameLocation(dimension, delta) && !source.original().matches(before)) {
                    throw new IllegalStateException(
                            "Re-read and re-import changed source at " + pos.toShortString());
                }
            });
            var write = plan.scratchWriter();
            var blocks = t.blocks(live);
            var positions = air ? Shapes.positions(area) : blocks.matching(area, 0).iterator();
            return site.copyArea(positions, check, pos -> {
                var state = blocks.getOrDefault(pos, AIR);
                if (state.isAir() && !air) {
                    return;
                }

                CompoundTag tag = null;
                if (copyData && state.hasBlockEntity()) {
                    NbtCodec.check(player, state);
                    tag = contents(t, pos, state, live);
                }

                var image = new BlockImage(state, tag);
                var source = t.sourceAt(pos);
                if (source != null && source.sameLocation(dimension, delta) && tag != null
                        && source.design().state().hasBlockEntity() && source.design().data() == null) {
                    throw new IllegalStateException("Re-import with contents before writing block data at "
                            + pos.offset(delta).toShortString());
                }

                if (source == null || !source.sameLocation(dimension, delta) || !image.matches(source.design())) {
                    write.accept(pos.offset(delta), image);
                }
            }, () -> plan);
        });
    }
}
