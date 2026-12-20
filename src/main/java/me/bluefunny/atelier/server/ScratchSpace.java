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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.geometry.Shapes;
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
    private record Owner(UUID player, String session, int worker) {
    }
    private record Source(ResourceKey<Level> dimension, BlockPos pos, BlockState original, BlockState design) {
    }
    private record Event(BlockPos pos, Block block, int type, int data) {
    }
    private final Map<UUID, Trial> trials = new LinkedHashMap<>();
    private final Map<UUID, Integer> plots = new HashMap<>();
    private final Map<UUID, java.util.ArrayDeque<Long>> requests = new HashMap<>();
    private final ScratchVisits visits = new ScratchVisits();
    private ScratchLimits limits;
    private final java.util.ArrayDeque<Long> saves = new java.util.ArrayDeque<>();
    private int serial;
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
    // Layout is compact. The live copies run in separate chunks so adjacent circuits cannot interact.
    private void assign(long now) {
        if (limits == null)
            return;
        int free = limits.capacity(plots.size()) - (int) trials.values().stream().filter(t -> t.base != null).count();
        if (free <= 0)
            return;
        var occupied = new BitSet();
        for (var t : trials.values())
            if (t.base != null)
                occupied.set(t.cell);
        for (var t : trials.values()) {
            if (t.base != null || t.frozen)
                continue;
            var used = trials.values().stream().filter(q -> q.slot == t.slot && q.base != null)
                    .map(q -> at(q.box, q.offset)).toList();
            if (used.size() >= limits.perPlayer())
                continue;
            var offset = fit(t.box, used);
            if (offset == null)
                continue;
            t.offset = offset;
            t.cell = occupied.nextClearBit(0);
            occupied.set(t.cell);
            t.base = new BlockPos(2050 + t.cell * 128, 64, 2050);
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
        trial.next = now + 20;
        return trial.start(args);
    }
    private static final class Trial {
        final Owner owner;
        final ServerLevel world;
        final UUID id = UUID.randomUUID();
        final BlockBox box;
        final int slot;
        BlockPos base, offset;
        int cell, number, group;
        String title;
        String agent = "";
        boolean adminFrozen;
        JsonObject continuation;
        ScratchPlayers players;
        boolean overBudget, correction, inspect;
        final ScratchBudget budget = new ScratchBudget();
        final net.minecraft.server.level.TicketType ticket = new net.minecraft.server.level.TicketType(120, false,
                net.minecraft.server.level.TicketType.TicketUse.LOADING);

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
            } else if (state.getBlock() instanceof LeverBlock lever)
                lever.pull(state, world, p, null);
            else
                issue = "Switch lost its support at " + pos.toShortString();
        }
        boolean switchAt(BlockPos pos) {
            var block = (snapshot == null ? plan : snapshot).getOrDefault(pos, AIR).getBlock();
            return block instanceof ButtonBlock || block instanceof LeverBlock;
        }
        long expires;
        long next;
        int updates, frames, remaining, overloads;
        Object loading;
        boolean clearing, quiet;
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
            if (budget.exceeded(++updates, quiet)) {
                overBudget = true;
                issue = kind + " budget at " + p.subtract(base).toShortString() + " after " + updates + " updates";
                return false;
            }
            return true;
        }
        void check(BlockBox area) {
            if (!box.contains(area.min()) || !box.contains(area.max()))
                throw new IllegalArgumentException("Outside scratch area");
        }
        boolean resultReady() {
            return snapshot != null && run == null && continuation == null && issue.isEmpty() && edits.isEmpty();
        }
        JsonObject info() {
            var result = Values.box(box);
            result.addProperty("resultReady", resultReady());
            result.addProperty("lease", id.toString());
            result.addProperty("ticks", frames);
            result.addProperty("elapsed", elapsed);
            result.addProperty("state", state());
            result.addProperty("overloads", overloads);
            if (inspect || correction)
                result.addProperty("next", inspect
                        ? "Wait for the player to inspect and resume this trial."
                        : "Inspect the snapshot and revise the design before running again, or release.");
            if (!issue.isEmpty())
                result.addProperty("halted", issue);
            result.add("updates", edits.isEmpty() ? log.deepCopy() : new JsonArray());
            if (players != null && edits.isEmpty())
                result.add("players", players.results());
            return result;
        }
        boolean paused() {
            return frozen || inspect;
        }
        String state() {
            if (paused() || correction)
                return "frozen";
            if (base == null)
                return "waiting_space";
            if (run != null || continuation != null)
                return "running";
            return issue.isEmpty() ? "ready" : "halted";
        }
        void edit(Map<BlockPos, BlockState> changes) {
            if (correction
                    && changes.entrySet().stream().anyMatch(e -> plan.getOrDefault(e.getKey(), AIR) != e.getValue())) {
                correction = false;
                // A budget cut can leave a partially loaded world. Rebuild from the corrected plan.
                reset();
            }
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
            players = null;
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
            if (players != null)
                players.detach(frames);
            snapshot = new LinkedHashMap<>();
            pistons.clear();
            for (var p : box) {
                var at = base.offset(p);
                snapshot.put(p.immutable(), world.getBlockState(at));
                if (world.getBlockEntity(at) instanceof PistonMovingBlockEntity be)
                    pistons.put(at, be.saveWithFullMetadata(world.registryAccess()));
            }
            try {
                clear();
            } finally {
                world.getChunkSource().removeTicketWithRadius(ticket, new net.minecraft.world.level.ChunkPos(base), 0);
            }
            if (overBudget) {
                overBudget = false;
                correction = true;
                if (++overloads >= 2) {
                    inspect = true;
                    var player = world.getServer().getPlayerList().getPlayer(owner.player);
                    if (player != null)
                        player.sendSystemMessage(net.minecraft.network.chat.Component.translatable(
                                "atelier.scratch.inspect", number).withStyle(net.minecraft.ChatFormatting.GOLD));
                }
            }
            f.complete(info());
        }
        void step() {
            ACTIVE.set(this);
            try {
                updates = 0;
                budget.begin(false);
                elapsed++;
                if (players != null)
                    players.step(world, base, frames);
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
                if (players != null)
                    players.afterPistons(base, frames);
                frames++;
                if (--remaining <= 0 || !issue.isEmpty())
                    finish("");
            } catch (IllegalArgumentException ex) {
                finish("Simulation stopped: " + ex.getMessage());
            } catch (RuntimeException ex) {
                finish("Simulation stopped: " + ex.getClass().getSimpleName());
            } finally {
                ACTIVE.remove();
            }
        }
        CompletableFuture<JsonObject> start(JsonObject args) {
            int ticks = Values.integer(args, "ticks", 20, 1, 100);
            var press = args.has("press") ? Values.point(args, "press") : null;
            if (press != null && !switchAt(press))
                throw new IllegalArgumentException("press must point to a button or lever");
            presses.clear();
            if (args.has("presses")) {
                var sequence = args.getAsJsonArray("presses");
                if (sequence.size() > 16)
                    throw new IllegalArgumentException("Use at most 16 timed button or lever presses");
                for (var value : sequence) {
                    var item = value.getAsJsonObject();
                    var pos = Values.point(item, "at");
                    int tick = Values.integer(item, "tick", 0, 0, ticks - 1);
                    if (!switchAt(pos) || (press != null && tick == 0) || presses.putIfAbsent(tick, pos) != null)
                        throw new IllegalArgumentException("Use one valid button or lever per tick");
                }
            }
            if (correction)
                throw new IllegalStateException("Inspect and revise this overloaded trial before retrying.");
            if (continuation == null)
                players = args.has("players") ? new ScratchPlayers(args, box, ticks) : null;
            continuation = null;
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
                world.getChunkSource().addTicketWithRadius(ticket, new net.minecraft.world.level.ChunkPos(base), 0);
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
                budget.begin(true);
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
    public static List<Entity> probes(Level world, AABB area) {
        if (world.dimension() != KEY || world.isClientSide())
            return null;
        var t = ACTIVE.get();
        if (t == null || t.world != world)
            return null;
        var result = new java.util.ArrayList<Entity>();
        if (t.players != null)
            t.players.collect(area, result);
        return result;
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
            if (t.scheduled.size() >= 256) {
                t.overBudget = true;
                t.issue = "Tick queue limit at " + tick.pos().subtract(t.base).toShortString();
            } else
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
        advance(world, world.getServer().getTickCount());
    }
    void advance(ServerLevel world, long now) {
        boolean freed = false;
        for (var t : List.copyOf(trials.values())) {
            var player = world.getServer().getPlayerList().getPlayer(t.owner.player);
            if (now >= t.expires || player == null) {
                close(t);
                freed = true;
            } else if (!canUse(player)) {
                freezeForAccess(t);
            } else if (t.run != null)
                t.step();
            else if (t.continuation != null && !t.paused()) {
                var job = t.continuation;
                try {
                    start(t, job, now);
                } catch (RuntimeException ex) {
                    t.issue = java.util.Objects.toString(ex.getMessage(), "Invalid saved run");
                } finally {
                    t.continuation = null;
                }
            }
        }
        if (freed)
            assign(now);
        visits.tick(world, this::scene);
    }

    void revoke(UUID owner) {
        for (var t : List.copyOf(trials.values()))
            if (owner.equals(t.owner.player))
                freezeForAccess(t);
    }

    private void freezeForAccess(Trial t) {
        if (t.base == null) {
            close(t);
            return;
        }
        t.frozen = true;
        pause(t);
    }

    private static void pause(Trial t) {
        t.loading = null;
        if (t.run == null)
            return;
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
        t.continuation = job;
        ACTIVE.set(t);
        try {
            t.finish("");
        } finally {
            ACTIVE.remove();
        }
    }

    private JsonObject describe(Trial t) {
        var entry = t.base == null ? new JsonObject() : Values.box(at(t.box, t.offset));
        entry.addProperty("number", t.number);
        entry.addProperty("title", t.title);
        entry.addProperty("agent", t.agent);
        entry.addProperty("worker", t.owner.worker);
        entry.addProperty("group", t.group);
        entry.addProperty("ambiguous",
                trials.values().stream()
                        .anyMatch(other -> other.owner.player.equals(t.owner.player) && !other.owner.equals(t.owner)
                                && t.title.equalsIgnoreCase(other.title) && t.agent.equalsIgnoreCase(other.agent)));
        entry.addProperty("adminFrozen", t.adminFrozen);
        entry.addProperty("inspection", t.inspect);
        entry.addProperty("state", t.state());
        entry.addProperty("size", t.box.sizeX() + " × " + t.box.sizeY() + " × " + t.box.sizeZ());
        return entry;
    }

    private ScratchVisits.Scene scene(ServerPlayer viewer, UUID id) {
        var target = trials.get(id);
        if (target == null || target.base == null || !mayVisit(viewer, target.owner.player))
            return null;
        var player = target.world.getServer().getPlayerList().getPlayer(target.owner.player);
        if (player == null)
            return null;
        var states = new HashMap<BlockPos, BlockState>();
        var children = new JsonArray();
        for (var t : trials.values()) {
            if (t.base == null || !t.owner.player.equals(target.owner.player))
                continue;
            var child = describe(t);
            if (t.run != null && t.players != null)
                child.add("probes", t.players.visible());
            children.add(child);
            if (t.run == null)
                (t.snapshot == null ? t.plan : t.snapshot).forEach((p, s) -> {
                    if (!s.isAir())
                        states.put(t.offset.offset(p), s);
                });
            else
                for (var p : t.box) {
                    var state = t.world.getBlockState(t.base.offset(p));
                    if (!state.isAir())
                        states.put(t.offset.offset(p), state);
                }
        }
        var layout = Values.box(BlockBox.of(BlockPos.ZERO, new BlockPos(11, 31, 11)));
        layout.addProperty("player", player.getGameProfile().getName());

        layout.add("drafts", children);
        return new ScratchVisits.Scene(states, layout);
    }

    void leave(UUID owner) {
        for (var t : List.copyOf(trials.values()))
            if (owner == null || owner.equals(t.owner.player))
                close(t);
        if (owner == null) {
            plots.clear();
            requests.clear();
            saves.clear();
            visits.clear();
            limits = null;
            serial = 0;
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
        if (op.equals("label")) {
            String session = Values.required(args, "conversation");
            String next = conversationTitle(args);
            for (var t : trials.values())
                if (t.owner.player.equals(player.getUUID()) && t.owner.session.equals(session))
                    t.title = next;
            return reply;
        }
        boolean admin = AtelierPermission.SCRATCH_MANAGE.allowed(player);
        boolean configure = AtelierPermission.SCRATCH_CONFIGURE.allowed(player);
        var target = args.has("owner") ? Values.id(args, "owner") : player.getUUID();
        boolean remote = !target.equals(player.getUUID());
        boolean allowed = op.equals("save") || op.equals("get") ? !remote && configure : admin || !remote;
        reply.addProperty("allowed", allowed);
        reply.addProperty("admin", admin);
        if (!allowed)
            return reply;
        if (remote && player.level().getServer().getPlayerList().getPlayer(target) == null)
            throw new IllegalStateException("Player left");
        load();
        var server = player.level().getServer();
        long now = server.getTickCount();
        if (op.equals("save")) {
            while (!saves.isEmpty() && saves.peekFirst() <= now - 100)
                saves.removeFirst();
            if (Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision || saves.size() >= 12)
                throw new IllegalStateException("Refresh scratch settings before saving");
            var next = ScratchLimits.parse(args);
            try {
                next.store(file());
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Could not save scratch settings", ex);
            }
            limits = next;
            saves.addLast(now);
            revision++;
            assign(now);
        } else if (!op.equals("get") && !op.equals("list")) {
            var t = trials.get(Values.id(args, "lease"));
            if (t == null || !t.owner.player.equals(target))
                throw new IllegalStateException("Expired or inaccessible scratch lease");
            switch (op) {
                case "visit" -> {
                    if (t.base == null || !mayVisit(player, target))
                        throw new IllegalStateException("Waiting for scratch space or visitor permission");
                    visits.enter(player, t.id, plots.get(player.getUUID()), t.offset,
                            new BlockPos(t.box.sizeX(), t.box.sizeY(), t.box.sizeZ()));
                    return reply;
                }
                case "destroy" -> {
                    close(t);
                    assign(now);
                }
                case "freeze" -> {
                    t.adminFrozen |= remote;
                    t.frozen = true;
                    pause(t);
                }
                case "resume" -> {
                    if (t.adminFrozen && !admin)
                        throw new IllegalStateException("An administrator froze this trial");
                    var owner = server.getPlayerList().getPlayer(t.owner.player);
                    if (owner == null || !canUse(owner))
                        throw new IllegalStateException("Scratch owner lacks access");
                    if (t.correction) {
                        t.correction = false;
                        t.reset();
                    }
                    t.inspect = false;
                    t.adminFrozen = false;
                    t.frozen = false;
                    assign(now);
                }
                default -> throw new IllegalArgumentException("Unknown management action");
            }
        }
        if (configure) {
            reply.add("limits", limits.data());
            reply.addProperty("revision", revision);
        }
        reply.addProperty("visiting", visits.watching(player));
        if (op.equals("get") || op.equals("save"))
            return reply;
        var entries = new JsonArray();
        for (var t : trials.values().stream().filter(row -> row.owner.player.equals(target))
                .sorted(java.util.Comparator.comparingInt(row -> row.group)).toList()) {
            var entry = describe(t);
            var owner = server.getPlayerList().getPlayer(t.owner.player);
            entry.addProperty("player", owner == null ? "?" : owner.getGameProfile().getName());
            entry.addProperty("lease", t.id.toString());
            entry.addProperty("remaining", Math.max(0, (t.expires - now + 19) / 20));
            entry.addProperty("allocated", t.base != null);
            entries.add(entry);
        }
        reply.add("entries", entries);
        return reply;
    }
    static boolean canUse(ServerPlayer player) {
        return AtelierPermission.SCRATCH_USE.allowed(player) && NativeBatch.canEdit(player);
    }
    private static boolean mayVisit(ServerPlayer viewer, UUID target) {
        return AtelierPermission.SCRATCH_VISIT.allowed(viewer) && me.bluefunny.atelier.Atelier.canUse(viewer)
                && (viewer.getUUID().equals(target) || AtelierPermission.SCRATCH_MANAGE.allowed(viewer));
    }

    private void close(Trial t) {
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
    private static String conversationTitle(JsonObject args) {
        return label(args, "conversationTitle");
    }
    private static String label(JsonObject args, String field) {
        var title = Values.text(args, field, "").replaceAll("[\\p{Cntrl}\\p{Cf}§]", "").strip();
        return title.substring(0, title.offsetByCodePoints(0, Math.min(32, title.codePointCount(0, title.length()))));
    }
    public static boolean local(JsonObject args) {
        return switch (Values.text(args, "op", "")) {
            case "allocate", "read", "write", "reset", "run", "release" -> true;
            default -> false;
        };
    }
    CompletableFuture<JsonObject> call(ServerPlayer player, Worksite site, JsonObject args) {
        var level = player.level();
        var world = level.getServer().getLevel(KEY);
        if (world == null || level == world && (!visits.watching(player) || !local(args))
                || !canUse(player))
            throw new IllegalStateException("Scratch dimension or Axiom permissions unavailable");
        long now = level.getServer().getTickCount();
        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"),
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
            t.number = ++serial;
            t.group = trials.values().stream().filter(row -> row.owner.equals(owner))
                    .mapToInt(row -> row.group).findFirst().orElse(t.number);
            t.title = conversationTitle(args);
            if (owner.worker != 0)
                t.agent = label(args, "operatorName");
            trials.put(t.id, t);
            assign(now);
            return CompletableFuture.completedFuture(t.info());
        }
        var t = trials.get(Values.id(args, "lease"));
        if (t == null || !owner.equals(t.owner))
            throw new IllegalArgumentException("Invalid or expired lease");
        if (t.inspect && !op.equals("read"))
            throw new IllegalStateException("Repeated overload. Wait for the player to inspect this trial.");
        if (t.correction && !Set.of("read", "write", "import", "release").contains(op))
            throw new IllegalStateException("Inspect and revise this overloaded trial before retrying, or release.");
        if (op.equals("release")) {
            close(t);
            assign(now);
            return CompletableFuture.completedFuture(new JsonObject());
        }
        if (args.has("conversationTitle"))
            t.title = conversationTitle(args);
        if (t.base == null || (t.paused() && !op.equals("read"))) {
            if (!op.equals("read"))
                throw new IllegalStateException("Lease " + t.state() + ". Check read later.");
            return CompletableFuture.completedFuture(t.info());
        }
        if (t.run != null || (t.continuation != null && !t.paused())) {
            if (!op.equals("read"))
                throw new IllegalStateException("Trial pending. Check read or release.");
            return CompletableFuture.completedFuture(t.info());
        }
        if (t.loading != null)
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
        if (op.equals("run"))
            return start(t, args, now);
        t.next = now + 1;
        if (op.equals("write")) {
            var parts = args.getAsJsonArray("parts");
            if (parts == null || parts.size() > 128)
                throw new IllegalArgumentException("Supply at most 128 parts");
            me.bluefunny.atelier.protocol.ToolCatalog.checkBuildParts(args);
            var next = new LinkedHashMap<BlockPos, BlockState>();
            int[] count = {0};
            for (var item : parts) {
                var part = item.getAsJsonObject();
                if (!Set.of("from", "to", "block", "shape", "width", "height", "only").containsAll(part.keySet()))
                    throw new IllegalArgumentException(
                            "Use from, to, block, shape, width, height and only for scratch parts");
                var area = Values.box(part);
                t.check(area);
                var state = Values.state(world, Values.required(part, "block"));
                if (!allowed(state))
                    throw new IllegalArgumentException("Unsupported scratch block: " + state);
                var mask = BuildMaterials.only(world, part.get("only"));
                java.util.function.Consumer<BlockPos> put = p -> {
                    if (!t.box.contains(p))
                        throw new IllegalArgumentException("Line crosses scratch boundary");
                    if (++count[0] > 1024)
                        throw new IllegalArgumentException("Split this edit");
                    if (mask.test(t.plan.getOrDefault(p, AIR)))
                        next.put(p.immutable(), state);
                };
                switch (Values.text(part, "shape", part.has("width") ? "line" : "box")) {
                    case "line" -> Shapes.line(Values.point(part, "from"), Values.point(part, "to"),
                            Values.integer(part, "width", 1, 1, 12), Values.integer(part, "height", 1, 1, 24), put);
                    case "box" -> area.forEach(put);
                    default -> throw new IllegalArgumentException("Scratch supports only box and line");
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
            SelectionAccess.current(player).checkRead(area);
            var projected = Values.text(args, "source", "design").equals("world")
                    ? Map.<BlockPos, BlockState>of()
                    : site.projection(args);
            var read = WorldSurvey.read(player, area, true);
            var token = new Object();
            t.loading = token;
            return read.thenApply(view -> {
                if (trials.get(t.id) != t || t.loading != token || t.paused() || level != player.level()
                        || !canUse(player))
                    throw new IllegalStateException("Lease expired");
                SelectionAccess.current(player).checkRead(area);
                var copy = new LinkedHashMap<BlockPos, Source>();
                for (var p : area) {
                    var original = view.state(p);
                    var s = projected.getOrDefault(p, original);
                    if (original == null || !allowed(s))
                        throw new IllegalArgumentException(
                                "Unavailable or unsupported at " + p.toShortString() + " " + s);
                    copy.put(target.offset(p.subtract(area.min())),
                            new Source(level.dimension(), p.immutable(), original, s));
                }
                t.sources.putAll(copy);
                var states = new LinkedHashMap<BlockPos, BlockState>();
                copy.forEach((p, s) -> states.put(p, s.design));
                t.edit(states);
                return t.info();
            }).whenComplete((r, e) -> {
                if (t.loading == token)
                    t.loading = null;
            });
        }
        if (!op.equals("export"))
            throw new IllegalArgumentException("Unknown scratch operation");
        t.check(area);
        var parts = new JsonArray();
        var result = new JsonObject();
        boolean live = "result".equals(Values.text(args, "source", "design"));
        if (live && !t.resultReady())
            throw new IllegalArgumentException("Run a valid trial first");
        for (var p : area) {
            var dest = target.offset(p.subtract(area.min()));
            var s = (live ? t.snapshot : t.plan).getOrDefault(p, AIR);
            if (!allowed(s) || live && s.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock
                    && s.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED))
                throw new IllegalArgumentException("Cannot export active piston parts");
            var source = t.sources.get(p);
            if (source != null && source.dimension == level.dimension() && source.pos.equals(dest)) {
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
