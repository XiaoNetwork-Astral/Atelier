package me.bluefunny.atelier.server;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Runs short, isolated vanilla block tests. No forced chunks or persistent scheduled work. */
public final class ScratchSpace {
    public static final ResourceKey<Level> KEY = ResourceKey.create(Registries.DIMENSION,
            ResourceLocation.fromNamespaceAndPath("atelier", "scratch"));
    private static final ThreadLocal<Trial> ACTIVE = new ThreadLocal<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final Set<Block> CIRCUIT = Set.of(Blocks.REDSTONE_BLOCK, Blocks.REDSTONE_WIRE, Blocks.REPEATER,
            Blocks.OBSERVER, Blocks.LEVER, Blocks.STONE_BUTTON, Blocks.OAK_BUTTON, Blocks.REDSTONE_TORCH,
            Blocks.REDSTONE_WALL_TORCH, Blocks.REDSTONE_LAMP, Blocks.PISTON, Blocks.STICKY_PISTON,
            Blocks.SLIME_BLOCK, Blocks.HONEY_BLOCK, Blocks.STONE_PRESSURE_PLATE);
    private static boolean allowed(BlockState s) {
        if (s.isAir() || CIRCUIT.contains(s.getBlock()))
            return true;
        return s.is(Blocks.STONE) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.GLASS) || s.is(Blocks.SMOOTH_STONE)
                || s.is(Blocks.IRON_BLOCK) || s.is(Blocks.OBSIDIAN) || s.is(Blocks.DIRT) || s.is(Blocks.OAK_PLANKS)
                || s.is(Blocks.DEEPSLATE) || s.is(Blocks.POLISHED_DEEPSLATE) || s.is(Blocks.STONE_BRICKS)
                || s.is(Blocks.QUARTZ_BLOCK) || s.is(Blocks.WHITE_CONCRETE);
    }
    private record Owner(UUID player, ServerLevel level, String session, int worker) {
    }
    private record Source(BlockPos pos, BlockState original, BlockState design) {
    }
    private record Event(BlockPos pos, Block block, int type, int data) {
    }
    private final Map<UUID, Trial> trials = new LinkedHashMap<>();
    private final Map<UUID, Integer> plots = new HashMap<>();
    private final Map<UUID, java.util.ArrayDeque<Long>> requests = new HashMap<>();
    private final ScratchVisits visits = new ScratchVisits();
    private ScratchLimits limits;
    private final Map<Trial, JsonObject> queue = new LinkedHashMap<>();
    private long nextStart = -1, nextSave = -1;
    private int revision;

    private static java.nio.file.Path file() {
        return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("atelier-scratch.properties");
    }
    private void load() {
        if (limits == null)
            limits = ScratchLimits.read(file());
    }
    void join(ServerPlayer player) {
        plots.computeIfAbsent(player.getUUID(), key -> {
            var used = new BitSet();
            plots.values().forEach(used::set);
            return used.nextClearBit(0);
        });
        visits.recover(player);
    }
    private boolean available(Trial trial, long now) {
        return now >= nextStart && !trial.frozen
                && trials.values().stream().noneMatch(t -> t.slot == trial.slot && t.run != null)
                && trials.values().stream().filter(t -> t.run != null).count() < limits.parallel();
    }
    // A plot stays inside one chunk. Empty plots only occupy an integer slot.
    private void assign(long now) {
        if (limits == null)
            return;
        int free = limits.capacity(plots.size()) - (int) trials.values().stream().filter(t -> t.base != null).count();
        if (free <= 0)
            return;
        for (var t : trials.values()) {
            if (t.base != null || t.frozen)
                continue;
            var used = trials.values().stream().filter(q -> q.slot == t.slot && q.base != null)
                    .map(q -> at(q.box, q.base.subtract(t.origin()))).toList();
            if (used.size() >= limits.perPlayer())
                continue;
            var offset = fit(t.box, used);
            if (offset == null)
                continue;
            t.base = t.origin().offset(offset);
            t.expires = now + 6000;
            if (--free <= 0)
                break;
        }
    }
    static BlockPos fit(BlockBox box, List<BlockBox> used) {
        var xs = new BitSet();
        var ys = new BitSet();
        var zs = new BitSet();
        xs.set(0);
        ys.set(0);
        zs.set(0);
        for (var other : used) {
            xs.set(other.max().getX() + 1);
            ys.set(other.max().getY() + 1);
            zs.set(other.max().getZ() + 1);
        }
        for (int y = 0; y >= 0 && y + box.sizeY() <= 32; y = ys.nextSetBit(y + 1))
            for (int z = 0; z >= 0 && z + box.sizeZ() <= 12; z = zs.nextSetBit(z + 1))
                for (int x = 0; x >= 0 && x + box.sizeX() <= 12; x = xs.nextSetBit(x + 1)) {
                    var pos = new BlockPos(x, y, z);
                    var bounds = at(box, pos).aabb();
                    if (used.stream().noneMatch(b -> b.aabb().intersects(bounds)))
                        return pos;
                }
        return null;
    }
    private CompletableFuture<JsonObject> start(Trial trial, JsonObject args, long now) {
        nextStart = now + 1;
        trial.next = now + 20;
        return trial.start(args);
    }
    private static final class Trial {
        final Owner owner;
        final ServerLevel world;
        final UUID id = UUID.randomUUID();
        final BlockBox box;
        final int slot;
        BlockPos base;
        BlockPos origin() {
            return new BlockPos(2050 + slot * 128, 64, 2050);
        }
        final Map<BlockPos, CompoundTag> pistons = new HashMap<>();
        final Set<BlockPos> edits = new LinkedHashSet<>();
        boolean frozen;
        long elapsed;
        final Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
        final Map<BlockPos, Source> sources = new HashMap<>();
        final Set<Event> events = new LinkedHashSet<>();
        final Set<BlockPos> moving = new LinkedHashSet<>();
        final PriorityQueue<ScheduledTick<Block>> scheduled = new PriorityQueue<>(ScheduledTick.DRAIN_ORDER);
        final Set<List<Object>> keys = new HashSet<>();
        final JsonArray log = new JsonArray();
        final Map<Integer, BlockPos> presses = new HashMap<>();
        void press(BlockPos pos) {
            var p = base.offset(pos);
            var state = world.getBlockState(p);
            if (state.getBlock() instanceof ButtonBlock button) {
                if (!state.getValue(ButtonBlock.POWERED))
                    button.press(state, world, p, null);
            } else
                issue = "Button lost its support at " + pos.toShortString();
        }
        long expires;
        long next, deadline;
        int updates, frames, remaining, failures;
        boolean loading, clearing, quiet;
        String issue = "";
        CompletableFuture<JsonObject> run;
        Map<BlockPos, BlockState> snapshot;
        Trial(Owner owner, ServerLevel world, BlockPos size, int slot, long now) {
            this.owner = owner;
            this.world = world;
            this.slot = slot;

            box = BlockBox.of(BlockPos.ZERO, size.offset(-1, -1, -1));
            expires = now + 6000;
        }
        boolean count(BlockPos p, String kind) {
            if (clearing)
                return true;
            if (!issue.isEmpty())
                return false;
            if (++updates > 2048 || (!quiet && updates >= 128 && System.nanoTime() > deadline)) {
                issue = kind + " budget at " + p.subtract(base).toShortString() + " after " + updates + " updates";
                return false;
            }
            return true;
        }
        void check(BlockBox area) {
            if (!box.contains(area.min()) || !box.contains(area.max()))
                throw new IllegalArgumentException("Outside scratch area");
        }
        JsonObject info() {
            var result = Values.box(box);
            result.addProperty("lease", id.toString());
            result.addProperty("ticks", frames);
            result.addProperty("elapsed", elapsed);
            result.addProperty("state", state());
            if (!issue.isEmpty())
                result.addProperty("halted", issue);
            result.add("updates", log.deepCopy());
            return result;
        }
        String state() {
            return frozen
                    ? "frozen"
                    : base == null ? "waiting_space" : run != null ? "running" : issue.isEmpty() ? "ready" : "halted";
        }
        void edit(Map<BlockPos, BlockState> changes) {
            plan.putAll(changes);
            if (snapshot == null)
                return;
            snapshot.putAll(changes);
            edits.addAll(changes.keySet());
            for (var p : changes.keySet()) {
                moving.remove(base.offset(p));
                pistons.remove(base.offset(p));
            }
            scheduled.removeIf(s -> changes.containsKey(s.pos().subtract(base)));
            keys.removeIf(k -> changes.containsKey(((BlockPos) k.getFirst()).subtract(base)));
            events.removeIf(e -> changes.containsKey(e.pos.subtract(base)));
        }
        void reset() {
            snapshot = null;
            elapsed = frames = 0;
            moving.clear();
            events.clear();
            scheduled.clear();
            keys.clear();
            pistons.clear();
            edits.clear();
            issue = "";
            while (!log.isEmpty())
                log.remove(log.size() - 1);
        }
        private static final int SILENT = Block.UPDATE_SKIP_ALL_SIDEEFFECTS | Block.UPDATE_KNOWN_SHAPE
                | Block.UPDATE_SUPPRESS_DROPS;
        void clear() {
            clearing = true;
            try {
                for (var p : box)
                    world.setBlock(base.offset(p), AIR, SILENT, 0);
            } finally {
                clearing = false;
            }
        }
        void finish(String problem) {
            var f = run;
            if (f == null)
                return;
            if (!problem.isEmpty())
                issue = problem;
            run = null;
            snapshot = new LinkedHashMap<>();
            pistons.clear();
            for (var p : box) {
                var at = base.offset(p);
                snapshot.put(p.immutable(), world.getBlockState(at));
                if (world.getBlockEntity(at) instanceof PistonMovingBlockEntity be)
                    pistons.put(at, be.saveWithFullMetadata(world.registryAccess()));
            }
            clear();
            if (!issue.isEmpty())
                failures++;
            f.complete(info());
        }
        void step() {
            ACTIVE.set(this);
            try {
                updates = 0;
                deadline = System.nanoTime() + 4_000_000L;
                elapsed++;
                if (presses.containsKey(frames))
                    press(presses.get(frames));
                for (int i = 0; i < 128 && !scheduled.isEmpty() && scheduled.peek().triggerTick() <= elapsed
                        && issue.isEmpty(); i++) {
                    var tick = scheduled.remove();
                    keys.remove(List.of(tick.pos(), tick.type()));
                    var s = world.getBlockState(tick.pos());
                    if (s.is(tick.type()) && count(tick.pos(), "tick"))
                        s.tick(world, tick.pos(), world.random);
                }
                while (!events.isEmpty() && issue.isEmpty()) {
                    var e = events.iterator().next();
                    events.remove(e);
                    var s = world.getBlockState(e.pos);
                    if (s.is(e.block) && count(e.pos, "event"))
                        s.triggerEvent(world, e.pos, e.type, e.data);
                }
                for (var p : List.copyOf(moving)) {
                    if (!count(p, "piston"))
                        break;
                    if (world.getBlockEntity(p) instanceof PistonMovingBlockEntity be)
                        PistonMovingBlockEntity.tick(world, p, world.getBlockState(p), be);
                    else
                        moving.remove(p);
                }
                frames++;
                if (--remaining <= 0 || !issue.isEmpty())
                    finish("");
            } catch (RuntimeException ex) {
                finish("Simulation stopped: " + ex.getClass().getSimpleName());
            } finally {
                ACTIVE.remove();
            }
        }
        CompletableFuture<JsonObject> start(JsonObject args) {
            int ticks = Values.integer(args, "ticks", 20, 1, 100);
            var press = args.has("press") ? Values.point(args, "press") : null;
            if (press != null && !((snapshot == null ? plan : snapshot).getOrDefault(press, AIR)
                    .getBlock() instanceof ButtonBlock))
                throw new IllegalArgumentException("press must point to a scratch button");
            presses.clear();
            if (args.has("presses")) {
                var sequence = args.getAsJsonArray("presses");
                if (sequence.size() > 16)
                    throw new IllegalArgumentException("Use at most 16 button presses");
                for (var value : sequence) {
                    var item = value.getAsJsonObject();
                    var pos = Values.point(item, "at");
                    int tick = Values.integer(item, "tick", 0, 0, ticks - 1);
                    if (!((snapshot == null ? plan : snapshot).getOrDefault(pos, AIR).getBlock() instanceof ButtonBlock)
                            || presses.putIfAbsent(tick, pos) != null)
                        throw new IllegalArgumentException("Use one valid button per tick");
                }
            }
            if (failures >= 2)
                throw new IllegalStateException("Trial exhausted. Release it and simplify the design.");
            issue = "";
            frames = 0;
            remaining = ticks;
            updates = 0;
            while (log.size() > 0)
                log.remove(log.size() - 1);
            var f = new CompletableFuture<JsonObject>();
            run = f;
            ACTIVE.set(this);
            try {
                quiet = true;
                world.getChunkAt(base);
                clear();
                var initial = snapshot == null ? plan : snapshot;
                for (var entry : initial.entrySet()) {
                    if (!entry.getValue().isAir())
                        world.setBlock(base.offset(entry.getKey()), entry.getValue(),
                                snapshot == null || edits.contains(entry.getKey())
                                        ? Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS
                                        : SILENT,
                                0);
                    if (!issue.isEmpty())
                        break;
                }
                for (var entry : pistons.entrySet()) {
                    var p = entry.getKey();
                    var be = BlockEntity.loadStatic(p, world.getBlockState(p), entry.getValue(),
                            world.registryAccess());
                    if (be instanceof PistonMovingBlockEntity)
                        world.setBlockEntity(be);
                    else
                        issue = "Moving piston could not resume. Reset this trial.";
                }
                quiet = false;
                deadline = System.nanoTime() + 8_000_000L;
                for (var pos : snapshot == null ? plan.keySet() : edits) {
                    if (!issue.isEmpty())
                        break;
                    var state = initial.get(pos);
                    if (snapshot != null || CIRCUIT.contains(state.getBlock())) {
                        var p = base.offset(pos);
                        world.updateNeighborsAt(p, state.getBlock());
                        world.neighborChanged(p, state.getBlock(), null);
                    }
                }
                edits.clear();
                if (press != null && issue.isEmpty())
                    press(press);
                if (!issue.isEmpty())
                    finish("");
            } catch (RuntimeException ex) {
                finish("Initialization stopped: " + ex.getClass().getSimpleName());
            } finally {
                quiet = false;
                ACTIVE.remove();
            }
            return f;
        }
    }
    public static boolean mutate(Level world, BlockPos pos, BlockState state) {
        if (world.isClientSide() || world.dimension() != KEY)
            return true;
        var t = ACTIVE.get();
        if (t == null || t.world != world)
            return false;
        var local = pos.subtract(t.base);
        if (!t.box.contains(local)
                || !(allowed(state) || state.is(Blocks.MOVING_PISTON) || state.is(Blocks.PISTON_HEAD))) {
            if (!t.clearing)
                t.issue = "Boundary or forbidden state at " + local.toShortString();
            return false;
        }
        if (!t.count(pos, "write"))
            return false;
        if (state.is(Blocks.MOVING_PISTON))
            t.moving.add(pos.immutable());
        if (!t.quiet && !t.clearing && t.log.size() < 64)
            t.log.add(t.frames + " " + local.toShortString() + " " + BlockStateParser.serialize(state));
        return true;
    }
    public static boolean neighbor(Level level, BlockPos pos) {
        if (level.dimension() != KEY)
            return true;
        var t = ACTIVE.get();
        return t != null && t.world == level && !t.clearing && t.box.contains(pos.subtract(t.base))
                && t.count(pos, "neighbor");
    }
    public static boolean event(ServerLevel level, BlockPos p, Block block, int type, int data) {
        if (level.dimension() != KEY)
            return false;
        var t = ACTIVE.get();
        if (neighbor(level, p))
            t.events.add(new Event(p.immutable(), block, type, data));
        return true;
    }
    public static boolean schedule(Object scheduler, ScheduledTick<?> tick) {
        var t = ACTIVE.get();
        if (t == null || scheduler != t.world.getBlockTicks())
            return false;
        if (tick.type() instanceof Block block && neighbor(t.world, tick.pos())
                && t.keys.add(List.of(tick.pos(), block))) {
            if (t.scheduled.size() >= 256)
                t.issue = "Tick queue limit at " + tick.pos().subtract(t.base).toShortString();
            else
                t.scheduled.add(new ScheduledTick<>(block, tick.pos().immutable(),
                        t.elapsed + Math.max(1, tick.triggerTick() - t.world.getGameTime()), tick.priority(),
                        tick.subTickOrder()));
        }
        return true;
    }
    boolean visiting(UUID player) {
        return visits.active(player);
    }
    void tick(ServerLevel world) {
        if (world.dimension() != KEY)
            return;
        long now = world.getServer().getTickCount();
        boolean freed = false;
        for (var t : List.copyOf(trials.values())) {
            var player = world.getServer().getPlayerList().getPlayer(t.owner.player);
            if (now >= t.expires || player == null || player.level() != t.owner.level && !visits.watching(player)
                    || !visits.watching(player) && (!NativeBatch.canBuild(player) || !WorldSurvey.canRead(player))) {
                close(t);
                freed = true;
            } else if (t.run != null)
                t.step();
        }
        if (freed)
            assign(now);
        visits.tick(world, id -> {
            var trial = trials.get(id);
            if (trial == null)
                return null;
            if (trial.run == null)
                return trial.snapshot == null ? trial.plan : trial.snapshot;
            var states = new HashMap<BlockPos, BlockState>();
            for (var p : trial.box)
                states.put(p.immutable(), world.getBlockState(trial.base.offset(p)));
            return states;
        });
        if (!queue.isEmpty()) {
            var t = queue.keySet().stream().filter(candidate -> available(candidate, now)).findFirst().orElse(null);
            if (t == null)
                return;
            var args = queue.remove(t);
            try {
                start(t, args, now);
            } catch (RuntimeException ex) {
                t.issue = java.util.Objects.toString(ex.getMessage(), "Invalid scheduled run");
            }
        }
    }
    void leave(UUID owner) {
        for (var t : List.copyOf(trials.values()))
            if (owner == null || owner.equals(t.owner.player))
                close(t);
        if (owner == null) {
            plots.clear();
            requests.clear();
            nextSave = -1;
            visits.clear();
            limits = null;
            nextStart = -1;
            queue.clear();
        } else {
            visits.disconnect(owner);
            plots.remove(owner);
            requests.remove(owner);
            if (!trials.isEmpty())
                assign(trials.values().iterator().next().world.getServer().getTickCount());
        }
    }
    JsonObject manage(ServerPlayer player, JsonObject args) {
        String op = Values.text(args, "op", "get");
        var reply = new JsonObject();
        if (op.equals("back")) {
            visits.back(player);
            return reply;
        }
        boolean allowed = ScratchPermission.allowed(player);
        reply.addProperty("allowed", allowed);
        if (!allowed)
            return reply;
        load();
        var server = player.level().getServer();
        long now = server.getTickCount();
        if (op.equals("save")) {
            if (Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision || now < nextSave)
                throw new IllegalStateException("Refresh scratch settings before saving");
            var next = ScratchLimits.parse(args);
            try {
                next.store(file());
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Could not save scratch settings", ex);
            }
            limits = next;
            nextSave = now + 10;
            revision++;
            if (limits.maxAreas() == 0) {
                for (var t : List.copyOf(trials.values()))
                    close(t);
            } else
                assign(now);
        } else if (!op.equals("get") && !op.equals("list")) {
            var t = trials.get(Values.id(args, "lease"));
            if (t == null)
                throw new IllegalStateException("Expired scratch lease");
            switch (op) {
                case "visit" -> {
                    if (t.base == null)
                        throw new IllegalStateException("Waiting for scratch space");
                    visits.enter(player, t.id, plots.get(player.getUUID()),
                            new BlockPos(t.box.sizeX(), t.box.sizeY(), t.box.sizeZ()));
                    return reply;
                }
                case "destroy" -> {
                    close(t);
                    assign(now);
                }
                case "freeze" -> {
                    t.frozen = true;
                    if (t.run != null) {
                        var job = new JsonObject();
                        job.addProperty("ticks", t.remaining);
                        var sequence = new JsonArray();
                        t.presses.forEach((tick, pos) -> {
                            if (tick >= t.frames) {
                                var press = new JsonObject();
                                press.addProperty("tick", tick - t.frames);
                                press.add("at", Values.point(pos));
                                sequence.add(press);
                            }
                        });
                        job.add("presses", sequence);
                        queue.put(t, job);
                        ACTIVE.set(t);
                        try {
                            t.finish("");
                        } finally {
                            ACTIVE.remove();
                        }
                    }
                }
                case "resume" -> {
                    t.frozen = false;
                    assign(now);
                }
                default -> throw new IllegalArgumentException("Unknown management action");
            }
        }
        reply.add("limits", limits.data());
        reply.addProperty("revision", revision);
        reply.addProperty("visiting", visits.watching(player));
        if (op.equals("get") || op.equals("save"))
            return reply;
        var entries = new JsonArray();
        for (var t : trials.values()) {
            var entry = new JsonObject();
            var owner = server.getPlayerList().getPlayer(t.owner.player);
            entry.addProperty("player", owner == null ? "?" : owner.getGameProfile().getName());
            entry.addProperty("lease", t.id.toString());
            entry.addProperty("state", !t.frozen && queue.containsKey(t) ? "queued" : t.state());
            entry.addProperty("size", t.box.sizeX() + " × " + t.box.sizeY() + " × " + t.box.sizeZ());
            entry.addProperty("remaining", Math.max(0, (t.expires - now + 19) / 20));
            entry.addProperty("allocated", t.base != null);
            entries.add(entry);
        }
        reply.add("entries", entries);
        return reply;
    }
    private void close(Trial t) {
        queue.remove(t);
        trials.remove(t.id);
        if (t.run != null) {
            ACTIVE.set(t);
            try {
                t.finish("Lease closed");
            } finally {
                ACTIVE.remove();
            }
        }
    }
    private static BlockBox at(BlockBox src, BlockPos target) {
        return BlockBox.of(target, target.offset(src.sizeX() - 1, src.sizeY() - 1, src.sizeZ() - 1));
    }
    private static void limit(BlockBox area) {
        if (area.sizeX() <= 0 || area.sizeY() <= 0 || area.sizeZ() <= 0 || area.sizeX() > 12 || area.sizeY() > 24
                || area.sizeZ() > 12
                || area.sizeX() * area.sizeY() * area.sizeZ() > 1024)
            throw new IllegalArgumentException("Max 12x24x12 and 1024 blocks");
    }
    CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, JsonObject args) {
        var level = player.level();
        var world = level.getServer().getLevel(KEY);
        if (world == null || level == world || !NativeBatch.canBuild(player) || !WorldSurvey.canRead(player))
            throw new IllegalStateException("Scratch dimension or Axiom permissions unavailable");
        long now = level.getServer().getTickCount();
        var owner = new Owner(player.getUUID(), level, Values.required(args, "conversation"),
                Values.integer(args, "operator", 0, 0, Integer.MAX_VALUE));
        String op = Values.required(args, "op");
        load();
        if (!plots.containsKey(owner.player))
            join(player);
        if (op.equals("allocate")) {
            var size = Values.point(args, "size");
            if (size.getX() < 1 || size.getY() < 1 || size.getZ() < 1)
                throw new IllegalArgumentException("Use positive dimensions");
            limit(BlockBox.of(BlockPos.ZERO, size.offset(-1, -1, -1)));
            if (limits.maxAreas() == 0)
                throw new IllegalStateException("Scratch disabled by server");
            var recent = requests.computeIfAbsent(owner.player, key -> new java.util.ArrayDeque<>());
            while (!recent.isEmpty() && recent.peekFirst() <= now - 100)
                recent.removeFirst();
            if (recent.size() >= 12 || trials.size() >= limits.maxAreas() + 128 ||
                    trials.values().stream().filter(t -> t.owner.player.equals(owner.player) && t.base == null)
                            .count() >= 4)
                throw new IllegalStateException("Scratch queue full. Release unused leases or poll read.");
            recent.addLast(now);
            var t = new Trial(owner, world, size, plots.get(owner.player), now);
            trials.put(t.id, t);
            assign(now);
            return CompletableFuture.completedFuture(t.info());
        }
        var t = trials.get(Values.id(args, "lease"));
        if (t == null || !owner.equals(t.owner))
            throw new IllegalArgumentException("Invalid or expired lease");
        if (op.equals("release")) {
            close(t);
            assign(now);
            return CompletableFuture.completedFuture(new JsonObject());
        }
        if (t.base == null || t.frozen && !op.equals("read")) {
            if (!op.equals("read"))
                throw new IllegalStateException("Lease " + t.state() + ". Check read later.");
            return CompletableFuture.completedFuture(t.info());
        }
        if (!t.frozen && queue.containsKey(t) || t.run != null) {
            if (!op.equals("read"))
                throw new IllegalStateException("Trial pending. Check read or release.");
            var status = t.info();
            if (queue.containsKey(t))
                status.addProperty("state", "queued");
            return CompletableFuture.completedFuture(status);
        }
        if (t.loading)
            throw new IllegalStateException("Scratch busy");
        if (op.equals("read")) {
            var area = args.has("from") ? Values.box(args) : t.box;
            t.check(area);
            var result = t.info();
            var blocks = new JsonArray();
            var states = t.snapshot == null ? t.plan : t.snapshot;
            for (var pos : area) {
                var s = states.getOrDefault(pos, AIR);
                if (!s.isAir())
                    blocks.add(pos.toShortString() + " " + BlockStateParser.serialize(s));
            }
            result.add("blocks", blocks);
            return CompletableFuture.completedFuture(result);
        }
        if (op.equals("reset")) {
            t.reset();
            return CompletableFuture.completedFuture(t.info());
        }
        if (t.next > now)
            throw new IllegalStateException("Scratch cooldown. Try after " + (t.next - now) + " ticks.");
        if (op.equals("run")) {
            if (queue.keySet().stream().anyMatch(q -> available(q, now)) || !available(t, now)) {
                var job = new JsonObject();
                job.addProperty("ticks", Values.integer(args, "ticks", 20, 1, 100));
                if (args.has("press"))
                    job.add("press", Values.point(Values.point(args, "press")));
                if (args.has("presses")) {
                    if (!args.get("presses").isJsonArray() || args.get("presses").toString().length() > 2048)
                        throw new IllegalArgumentException("Use short button sequences");
                    job.add("presses", args.get("presses").deepCopy());
                }
                queue.put(t, job);
                var reply = t.info();
                reply.addProperty("state", "queued");
                return CompletableFuture.completedFuture(reply);
            }
            return start(t, args, now);
        }
        t.next = now + 1;
        if (op.equals("write")) {
            var parts = args.getAsJsonArray("parts");
            if (parts == null || parts.size() > 128)
                throw new IllegalArgumentException("Supply at most 128 parts");
            var next = new LinkedHashMap<BlockPos, BlockState>();
            int count = 0;
            for (var item : parts) {
                var part = item.getAsJsonObject();
                var area = Values.box(part);
                t.check(area);
                var state = Values.state(world, Values.required(part, "block"));
                if (!allowed(state))
                    throw new IllegalArgumentException("Unsupported scratch block: " + state);
                for (var p : area) {
                    if (++count > 1024)
                        throw new IllegalArgumentException("Split this edit");
                    next.put(p.immutable(), state);
                }
            }
            t.edit(next);
            return CompletableFuture.completedFuture(t.info());
        }
        var area = Values.box(args);
        limit(area);
        var target = Values.point(args, "target");
        var dst = at(area, target);
        limit(dst);
        if (op.equals("import")) {
            t.check(dst);
            var projected = Values.text(args, "source", "design").equals("world")
                    ? Map.<BlockPos, BlockState>of()
                    : site.projection(args);
            t.loading = true;
            return WorldSurvey.read(player, area, true).thenApply(view -> {
                if (trials.get(t.id) != t || t.frozen || level != player.level() || !NativeBatch.canBuild(player)
                        || !WorldSurvey.canRead(player))
                    throw new IllegalStateException("Lease expired");
                var copy = new LinkedHashMap<BlockPos, Source>();
                for (var p : area) {
                    var original = view.state(p);
                    var s = projected.getOrDefault(p, original);
                    if (original == null || !allowed(s))
                        throw new IllegalArgumentException(
                                "Unavailable or unsupported at " + p.toShortString() + " " + s);
                    copy.put(target.offset(p.subtract(area.min())), new Source(p.immutable(), original, s));
                }
                t.sources.putAll(copy);
                var states = new LinkedHashMap<BlockPos, BlockState>();
                copy.forEach((p, s) -> states.put(p, s.design));
                t.edit(states);
                return t.info();
            }).whenComplete((r, e) -> t.loading = false);
        }
        if (!op.equals("export"))
            throw new IllegalArgumentException("Unknown scratch operation");
        t.check(area);
        var parts = new JsonArray();
        var result = new JsonObject();
        boolean live = "result".equals(Values.text(args, "source", "design"));
        if (live && (t.snapshot == null || !t.issue.isEmpty()))
            throw new IllegalArgumentException("Run a valid trial first");
        for (var p : area) {
            var dest = target.offset(p.subtract(area.min()));
            var s = (live ? t.snapshot : t.plan).getOrDefault(p, AIR);
            if (!allowed(s) || live && s.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock
                    && s.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED))
                throw new IllegalArgumentException("Cannot export active piston parts");
            var source = t.sources.get(p);
            if (source != null && source.pos.equals(dest)) {
                SelectionAccess.current(player).checkRead(dest);
                if (source.design == s)
                    continue;
                if (!level.hasChunkAt(dest) || level.getBlockState(dest) != source.original)
                    throw new IllegalStateException("Re-read and re-import changed source at " + dest.toShortString());
            }
            if (s.isAir() && !Values.flag(args, "includeAir", false))
                continue;
            if (parts.size() >= 128)
                throw new IllegalArgumentException("Split export into at most 128 edits");
            var part = new JsonObject();
            part.add("from", Values.point(dest));
            part.addProperty("block", BlockStateParser.serialize(s));
            parts.add(part);
        }
        if (parts.isEmpty())
            throw new IllegalArgumentException("No changed blocks. Set includeAir to copy deletions.");
        result.add("parts", parts);
        return CompletableFuture.completedFuture(result);
    }
}
