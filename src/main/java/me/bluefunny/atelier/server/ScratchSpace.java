package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.ScheduledTick;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.edit.BuildMaterials;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.NbtBatch;
import me.bluefunny.atelier.edit.Structures;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Runs short, isolated vanilla block tests. No forced chunks or persistent scheduled work. */
public final class ScratchSpace {
    public static boolean isScratch(ResourceKey<Level> key) {
        var id = key.location();
        return "atelier".equals(id.getNamespace())
                && ("scratch".equals(id.getPath()) || id.getPath().startsWith("scratch/"));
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

    private final Map<UUID, ScratchLevel> dimensions = new HashMap<>();
    private final Map<UUID, NbtTrial> validations = new LinkedHashMap<>();

    boolean canEditNbt(ServerPlayer player) {
        load();
        return limits.nbtEdit() && AtelierPermission.NBT_EDIT.allowed(player) && canUse(player)
                && NativeBatch.canBuild(player) && Structures.canReadContents(player);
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

        capacity(player);
        var level = world(player);
        try {
            var entity = NbtCodec.create(new BlockPos(2, 64, 2), state);
            entity.setLevel(level);
            return NbtCodec.save(entity, level.registryAccess());
        } catch (NbtCodec.Invalid invalid) {
            throw invalid;
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError failure) {
            level.fault("default block entity", failure);
            throw new ScratchLevel.Reset(level.failure());
        }
    }

    CompletableFuture<JsonObject> validate(ServerPlayer player, List<NbtBatch.Sample> samples,
            int ticks, boolean diagnostic, Runnable guard) {
        requireNbt(player);
        capacity(player);
        var owner = player.getUUID();
        var source = player.level();
        var job = new NbtTrial(world(player), player, samples, ticks, diagnostic, () -> {
            if (player.hasDisconnected() || player.level() != source || !canEditNbt(player)) {
                throw new IllegalStateException("NBT access changed");
            }

            guard.run();
        });
        validations.put(owner, job);
        return job.receipt.whenComplete((result, error) -> {
            validations.remove(owner, job);
            assign(source.getServer().getTickCount());
        });
    }

    private void capacity(ServerPlayer player) {
        var owner = player.getUUID();
        if (!plots.containsKey(owner)) {
            join(player);
        }

        if (validations.containsKey(owner)) {
            throw new IllegalStateException("Wait for your previous NBT trial to finish");
        }
        long total = validations.size() + trials.values().stream().filter(t -> t.base != null).count();
        if (total >= limits.capacity(plots.size()) ||
                trials.values().stream().filter(t -> t.base != null && t.owner.player.equals(owner)).count() >= limits
                        .perPlayer()) {
            throw new IllegalStateException("NBT validation needs a free scratch slot");
        }
    }

    ScratchLevel world(ServerPlayer player) {
        return world(player.getServer(), player.getUUID());
    }

    ScratchLevel world(MinecraftServer server, UUID player) {
        var world = dimensions.computeIfAbsent(player, owner -> ScratchLevel.create(server, owner));
        if (world.failed()) {
            throw new ScratchLevel.Reset(world.failure());
        }

        world.idleSince = -1;
        return world;
    }

    // Runs outside the iteration over server levels. Never unregister a level containing a visitor.
    void maintain(MinecraftServer server) {
        for (var level : List.copyOf(dimensions.values())) {
            level.register();
        }
        advance(server.overworld(), server.getTickCount());
        for (var job : List.copyOf(validations.values())) {
            job.advance();
        }

        for (var level : List.copyOf(dimensions.values())) {
            var owner = level.owner;
            if (level.failed()) {
                for (var trial : List.copyOf(trials.values())) {
                    if (trial.world == level) {
                        abort(trial, level.failure());
                    }
                }
            }

            boolean occupied = validations.containsKey(owner)
                    || trials.values().stream().anyMatch(t -> t.world == level);
            if (!occupied && level.idleSince < 0) {
                level.idleSince = server.getTickCount();
            }

            if (occupied) {
                level.idleSince = -1;
            }
            if (level.failed() || !plots.containsKey(owner)
                    || !occupied && server.getTickCount() - level.idleSince >= 200) {
                visits.evacuate(level);
                if (level.players().isEmpty()) {
                    dimensions.remove(owner, level);
                    level.dispose();
                    assign(server.getTickCount());
                }
            }
        }
    }

    private void abort(Trial trial, String phase) {
        trials.remove(trial.id);
        trial.loading = null;
        if (trial.players != null) {
            trial.players.detach(trial.frames);
        }

        if (trial.run != null) {
            var job = trial.run;
            trial.run = null;
            job.completeExceptionally(new ScratchLevel.Reset(phase));
        }
    }

    private static final ThreadLocal<Trial> ACTIVE = new ThreadLocal<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final Set<Block> CIRCUIT = Set.of(Blocks.REDSTONE_BLOCK, Blocks.REDSTONE_WIRE, Blocks.REPEATER,
            Blocks.OBSERVER, Blocks.LEVER, Blocks.STONE_BUTTON, Blocks.OAK_BUTTON, Blocks.REDSTONE_TORCH,
            Blocks.REDSTONE_WALL_TORCH, Blocks.REDSTONE_LAMP, Blocks.PISTON, Blocks.STICKY_PISTON,
            Blocks.SLIME_BLOCK, Blocks.HONEY_BLOCK, Blocks.STONE_PRESSURE_PLATE);

    private static boolean allowed(BlockState s) {
        if (s.isAir() || CIRCUIT.contains(s.getBlock())) {
            return true;
        }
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
    private final Map<UUID, ArrayDeque<Long>> requests = new HashMap<>();
    private final ScratchVisits visits = new ScratchVisits();
    private ScratchLimits limits;
    private final ArrayDeque<Long> saves = new ArrayDeque<>();
    private int serial;
    private int revision;

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("atelier-scratch.properties");
    }

    private void load() {
        if (limits == null) {
            limits = ScratchLimits.read(file());
        }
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
        if (limits == null) {
            return;
        }
        int free = limits.capacity(plots.size()) - validations.size()
                - (int) trials.values().stream().filter(t -> t.base != null).count();
        if (free <= 0) {
            return;
        }

        var occupied = new BitSet();
        for (var t : trials.values()) {
            if (t.base != null) {
                occupied.set(t.cell);
            }
        }

        for (var t : trials.values()) {
            if (t.base != null || t.frozen) {
                continue;
            }
            var used = trials.values().stream().filter(q -> q.slot == t.slot && q.base != null)
                    .map(q -> at(q.box, q.offset)).toList();
            if (used.size() + (validations.containsKey(t.owner.player) ? 1 : 0) >= limits.perPlayer()) {
                continue;
            }

            var offset = fit(t.box, used);
            if (offset == null) {
                continue;
            }
            var player = t.server.getPlayerList().getPlayer(t.owner.player);
            if (player == null) {
                continue;
            }

            try {
                t.world = world(player);
            } catch (IllegalStateException failed) {
                t.issue = failed.getMessage();
                continue;
            }

            t.issue = "";
            t.offset = offset;
            t.cell = occupied.nextClearBit(0);
            occupied.set(t.cell);
            t.base = new BlockPos(2050 + t.cell * 192, 64, 2050);
            t.expires = now + 6000;
            if (--free <= 0) {
                break;
            }
        }
    }

    static BlockPos fit(BlockBox box, List<BlockBox> used) {
        // Group small circuits in the compact viewer. Give larger drafts their own full-size bay.
        if (box.sizeX() > 12 || box.sizeZ() > 12 || box.sizeY() > 32) {
            for (int i = 0; i < 8; i++) {
                var origin = new BlockPos(16 + i * (ScratchLimits.HARD_EDGE + 4), 0, 0);
                var bounds = at(box, origin).aabb();
                if (used.stream().noneMatch(b -> b.aabb().intersects(bounds))) {
                    return origin;
                }
            }

            return null;
        }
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

        for (int y = 0; y >= 0 && y + box.sizeY() <= 32; y = ys.nextSetBit(y + 1)) {
            for (int z = 0; z >= 0 && z + box.sizeZ() <= 12; z = zs.nextSetBit(z + 1)) {
                for (int x = 0; x >= 0 && x + box.sizeX() <= 12; x = xs.nextSetBit(x + 1)) {
                    var pos = new BlockPos(x, y, z);
                    var bounds = at(box, pos).aabb();
                    if (used.stream().noneMatch(b -> b.aabb().intersects(bounds))) {
                        return pos;
                    }
                }
            }
        }

        return null;
    }

    private CompletableFuture<JsonObject> start(Trial trial, JsonObject args, long now) {
        trial.next = now + 20;
        return trial.start(args);
    }

    private static final class Trial {
        final Owner owner;
        final MinecraftServer server;
        ScratchLevel world;
        final Set<BlockPos> touched = new LinkedHashSet<>();
        final Set<ChunkPos> tickets = new LinkedHashSet<>();
        final UUID id = UUID.randomUUID();
        final BlockBox box;
        final int slot;
        BlockPos base;
        BlockPos offset;
        int cell;
        int number;
        int group;
        String title;
        String agent = "";
        boolean adminFrozen;
        JsonObject continuation;
        ScratchPlayers players;

        boolean overBudget;
        boolean correction;
        boolean inspect;
        final ScratchBudget budget = new ScratchBudget();
        final TicketType ticket = new TicketType(0, false,
                TicketType.TicketUse.LOADING);

        final Map<BlockPos, CompoundTag> pistons = new HashMap<>();
        // Remember deletions for neighbor notifications without charging empty space or growing a trail of air.
        final Map<BlockPos, BlockState> edits = new LinkedHashMap<>();
        Iterator<Map.Entry<BlockPos, BlockState>> mounting;
        BlockPos initialPress;
        int waiting;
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
                if (!state.getValue(ButtonBlock.POWERED)) {
                    button.press(state, world, p, null);
                }
            } else if (state.getBlock() instanceof LeverBlock lever) {
                lever.pull(state, world, p, null);
            } else {
                issue = "Switch lost its support at " + pos.toShortString();
            }
        }

        boolean switchAt(BlockPos pos) {
            var block = (snapshot == null ? plan : snapshot).getOrDefault(pos, AIR).getBlock();
            return block instanceof ButtonBlock || block instanceof LeverBlock;
        }

        long expires;
        long next;
        int updates;
        int frames;
        int remaining;
        int overloads;
        Object loading;
        boolean clearing;
        boolean quiet;
        String issue = "";
        CompletableFuture<JsonObject> run;
        Map<BlockPos, BlockState> snapshot;

        Trial(Owner owner, MinecraftServer server, BlockPos size, int slot, long now) {
            this.owner = owner;
            this.server = server;
            this.slot = slot;

            box = BlockBox.of(BlockPos.ZERO, size.offset(-1, -1, -1));
            expires = now + 6000;
        }

        boolean count(BlockPos p, String kind) {
            if (clearing) {
                return true;
            }
            if (!issue.isEmpty()) {
                return false;
            }
            if (budget.exceeded(++updates, quiet)) {
                overBudget = true;
                issue = kind + " budget at " + p.subtract(base).toShortString() + " after " + updates + " updates";
                return false;
            }

            return true;
        }

        void check(BlockBox area) {
            if (!box.contains(area.min()) || !box.contains(area.max())) {
                throw new IllegalArgumentException("Outside scratch area");
            }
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
            if (inspect || correction) {
                result.addProperty("next", inspect
                        ? "Wait for the player to inspect and resume this trial."
                        : "Inspect the snapshot and revise the design before running again, or release.");
            }

            if (!issue.isEmpty()) {
                result.addProperty("halted", issue);
            }
            result.add("updates", edits.isEmpty() ? log.deepCopy() : new JsonArray());
            if (players != null && edits.isEmpty()) {
                result.add("players", players.results());
            }

            return result;
        }

        boolean paused() {
            return frozen || inspect;
        }

        String state() {
            if (paused() || correction) {
                return "frozen";
            }
            if (base == null) {
                return "waiting_space";
            }

            if (run != null || continuation != null) {
                return "running";
            }
            return issue.isEmpty() ? "ready" : "halted";
        }

        private static boolean fits(Map<BlockPos, BlockState> current, Map<BlockPos, BlockState> changes) {
            int count = current.size();
            for (var change : changes.entrySet()) {
                if (current.containsKey(change.getKey())) {
                    count--;
                }

                if (!change.getValue().isAir()) {
                    count++;
                }
            }
            return count <= ScratchLimits.ACTIVE_BLOCKS;
        }

        private static void store(Map<BlockPos, BlockState> states, BlockPos pos, BlockState state) {
            if (state.isAir()) {
                states.remove(pos);
            } else {
                states.put(pos, state);
            }
        }

        void edit(Map<BlockPos, BlockState> changes) {
            boolean rebuild = correction
                    && changes.entrySet().stream().anyMatch(e -> plan.getOrDefault(e.getKey(), AIR) != e.getValue());
            if (!fits(plan, changes) || snapshot != null && !rebuild && !fits(snapshot, changes)) {
                throw new IllegalArgumentException("Scratch draft exceeds 4096 active positions");
            }
            if (rebuild) {
                correction = false;
                // A budget cut can leave a partially loaded world. Rebuild from the corrected plan.
                reset();
            }
            changes.forEach((p, state) -> store(plan, p, state));
            if (snapshot == null) {
                return;
            }

            for (var change : changes.entrySet()) {
                var p = change.getKey();
                var state = change.getValue();
                var original = edits.computeIfAbsent(p, key -> snapshot.getOrDefault(key, AIR));
                if (original.isAir() && state.isAir()) {
                    edits.remove(p);
                }

                store(snapshot, p, state);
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

            while (!log.isEmpty()) {
                log.remove(log.size() - 1);
            }
        }

        private static final int SILENT = Block.UPDATE_SKIP_ALL_SIDEEFFECTS | Block.UPDATE_KNOWN_SHAPE
                | Block.UPDATE_SUPPRESS_DROPS;

        void clear() {
            clearing = true;
            try {
                for (var p : touched) {
                    world.setBlock(base.offset(p), AIR, SILENT, 0);
                }

                touched.clear();
            } finally {
                clearing = false;
            }
        }

        void finish(String problem) {
            try {
                if (!world.failed()) {
                    finishClean(problem);
                }
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
                world.fault("simulation cleanup", ex);
            }

            if (world.failed() && run != null) {
                var pending = run;
                run = null;
                pending.completeExceptionally(
                        new ScratchLevel.Reset(world.failure()));
            }
        }

        private void finishClean(String problem) {
            var f = run;
            if (f == null) {
                return;
            }
            if (!problem.isEmpty()) {
                issue = problem;
            }

            if (players != null) {
                players.detach(frames);
            }
            // A freeze or cancellation while staging inert blocks must not replace a complete snapshot with a prefix.
            if (mounting == null) {
                snapshot = new LinkedHashMap<>();
                pistons.clear();
                for (var p : touched) {
                    var at = base.offset(p);
                    var state = world.getBlockState(at);
                    if (!state.isAir()) {
                        snapshot.put(p.immutable(), state);
                    }

                    if (world.getBlockEntity(at) instanceof PistonMovingBlockEntity be) {
                        pistons.put(at, be.saveWithFullMetadata(world.registryAccess()));
                    }
                }
            }

            mounting = null;
            initialPress = null;
            try {
                clear();
            } finally {
                for (var chunk : tickets) {
                    world.getChunkSource().removeTicketWithRadius(ticket, chunk, 0);
                }

                tickets.clear();
            }
            if (overBudget) {
                overBudget = false;
                correction = true;
                if (++overloads >= 2) {
                    inspect = true;
                    var player = world.getServer().getPlayerList().getPlayer(owner.player);
                    if (player != null) {
                        player.sendSystemMessage(Component.translatable(
                                "atelier.scratch.inspect", number).withStyle(ChatFormatting.GOLD));
                    }
                }
            }

            run = null;
            f.complete(info());
        }

        void step() {
            ACTIVE.set(this);
            try {
                if (mounting != null) {
                    mount();
                    return;
                }

                updates = 0;
                budget.begin(false);
                elapsed++;
                if (players != null) {
                    players.step(world, base, frames);
                }

                if (presses.containsKey(frames)) {
                    press(presses.get(frames));
                }
                for (int i = 0; i < 128 && !scheduled.isEmpty() && scheduled.peek().triggerTick() <= elapsed
                        && issue.isEmpty(); i++) {
                    var tick = scheduled.remove();
                    keys.remove(List.of(tick.pos(), tick.type()));
                    var s = world.getBlockState(tick.pos());
                    if (s.is(tick.type()) && count(tick.pos(), "tick")) {
                        s.tick(world, tick.pos(), world.random);
                    }
                }

                while (!events.isEmpty() && issue.isEmpty()) {
                    var e = events.iterator().next();
                    events.remove(e);
                    var s = world.getBlockState(e.pos);
                    if (s.is(e.block) && count(e.pos, "event")) {
                        s.triggerEvent(world, e.pos, e.type, e.data);
                    }
                }

                for (var p : List.copyOf(moving)) {
                    if (!count(p, "piston")) {
                        break;
                    }
                    if (world.getBlockEntity(p) instanceof PistonMovingBlockEntity be) {
                        PistonMovingBlockEntity.tick(world, p, world.getBlockState(p), be);
                    } else {
                        moving.remove(p);
                    }
                }

                if (players != null) {
                    players.afterPistons(base, frames);
                }
                frames++;
                if (--remaining <= 0 || !issue.isEmpty()) {
                    finish("");
                }
            } catch (IllegalArgumentException ex) {
                finish("Simulation stopped: " + ex.getMessage());
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
                world.fault("simulation", ex);
            } finally {
                ACTIVE.remove();
            }
        }

        CompletableFuture<JsonObject> start(JsonObject args) {
            int ticks = Values.integer(args, "ticks", 20, 1, 100);
            var press = args.has("press") ? Values.point(args, "press") : null;
            if (press != null && !switchAt(press)) {
                throw new IllegalArgumentException("press must point to a button or lever");
            }

            presses.clear();
            if (args.has("presses")) {
                var sequence = args.getAsJsonArray("presses");
                if (sequence.size() > 16) {
                    throw new IllegalArgumentException("Use at most 16 timed button or lever presses");
                }

                for (var value : sequence) {
                    var item = value.getAsJsonObject();
                    var pos = Values.point(item, "at");
                    int tick = Values.integer(item, "tick", 0, 0, ticks - 1);
                    if (!switchAt(pos) || (press != null && tick == 0) || presses.putIfAbsent(tick, pos) != null) {
                        throw new IllegalArgumentException("Use one valid button or lever per tick");
                    }
                }
            }

            if (correction) {
                throw new IllegalStateException("Inspect and revise this overloaded trial before retrying.");
            }
            if (continuation == null) {
                players = args.has("players") ? new ScratchPlayers(args, box, ticks) : null;
            }

            continuation = null;
            issue = "";
            frames = 0;
            remaining = ticks;
            updates = 0;
            while (log.size() > 0) {
                log.remove(log.size() - 1);
            }

            var f = new CompletableFuture<JsonObject>();
            run = f;
            initialPress = press;
            waiting = 0;
            var initial = snapshot == null ? plan : snapshot;
            mounting = initial.entrySet().iterator();
            try {
                for (var pos : initial.keySet()) {
                    hold(base.offset(pos));
                }

                for (var pos : edits.keySet()) {
                    if (CIRCUIT.contains(edits.get(pos).getBlock())) {
                        hold(base.offset(pos));
                    }
                }
            } catch (RuntimeException | StackOverflowError | AssertionError | LinkageError ex) {
                world.fault("initialization", ex);
            }

            return f;
        }

        private void hold(BlockPos pos) {
            var chunk = new ChunkPos(pos);
            if (tickets.add(chunk)) {
                world.getChunkSource().addTicketWithRadius(ticket, chunk, 0);
            }
        }

        private static boolean dynamic(BlockState state) {
            return CIRCUIT.contains(state.getBlock()) || state.is(Blocks.MOVING_PISTON) || state.is(Blocks.PISTON_HEAD);
        }

        private static boolean notifyCircuit(Map<BlockPos, BlockState> initial, BlockPos pos) {
            if (dynamic(initial.getOrDefault(pos, AIR))) {
                return true;
            }
            for (var side : Direction.values()) {
                if (dynamic(initial.getOrDefault(pos.relative(side), AIR))) {
                    return true;
                }
            }

            return false;
        }

        // Load only occupied chunks, then place inert blocks in slices. The simulation clock starts after activation.
        private void mount() {
            for (var chunk : tickets) {
                if (world.getChunkSource().getChunkNow(chunk.x, chunk.z) == null) {
                    if (++waiting > 200) {
                        finish("Timed out loading scratch chunks");
                    }

                    return;
                }
            }
            updates = 0;
            quiet = true;
            try {
                for (int i = 0; i < 256 && mounting.hasNext(); i++) {
                    var entry = mounting.next();
                    if (!dynamic(entry.getValue())) {
                        world.setBlock(base.offset(entry.getKey()), entry.getValue(), SILENT, 0);
                    }

                    if (!issue.isEmpty()) {
                        finish("");
                        return;
                    }
                }

                if (mounting.hasNext()) {
                    return;
                }
                mounting = null;
                var initial = snapshot == null ? plan : snapshot;
                updates = 0;
                for (var entry : initial.entrySet()) {
                    if (dynamic(entry.getValue())) {
                        world.setBlock(base.offset(entry.getKey()), entry.getValue(),
                                snapshot == null || edits.containsKey(entry.getKey())
                                        ? Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS
                                        : SILENT,
                                0);
                    }

                    if (!issue.isEmpty()) {
                        break;
                    }
                }
                for (var entry : pistons.entrySet()) {
                    var p = entry.getKey();
                    var be = BlockEntity.loadStatic(p, world.getBlockState(p), entry.getValue(),
                            world.registryAccess());
                    if (be instanceof PistonMovingBlockEntity) {
                        world.setBlockEntity(be);
                    } else {
                        issue = "Moving piston could not resume. Reset this trial.";
                    }
                }

                quiet = false;
                budget.begin(true);
                for (var pos : snapshot == null ? plan.keySet() : edits.keySet()) {
                    if (!issue.isEmpty()) {
                        break;
                    }

                    var state = initial.getOrDefault(pos, AIR);
                    if (snapshot == null ? dynamic(state) : notifyCircuit(initial, pos)) {
                        var p = base.offset(pos);
                        world.updateNeighborsAt(p, state.getBlock());
                        world.neighborChanged(p, state.getBlock(), null);
                    }
                }

                edits.clear();
                if (initialPress != null && issue.isEmpty()) {
                    press(initialPress);
                }
                initialPress = null;
                if (!issue.isEmpty()) {
                    finish("");
                }
            } finally {
                quiet = false;
            }
        }
    }

    public static List<Entity> probes(Level world, AABB area) {
        if (!isScratch(world.dimension()) || world.isClientSide()) {
            return null;
        }
        var t = ACTIVE.get();
        if (t == null || t.world != world) {
            return null;
        }

        var result = new ArrayList<Entity>();
        if (t.players != null) {
            t.players.collect(area, result);
        }
        return result;
    }

    public static boolean mutate(Level world, BlockPos pos, BlockState state) {
        if (world.isClientSide() || !isScratch(world.dimension())) {
            return true;
        }
        var t = ACTIVE.get();
        if (t == null || t.world != world) {
            return NbtTrial.permit(world, pos, state);
        }

        var local = pos.subtract(t.base);
        if (!t.box.contains(local)
                || !(allowed(state) || state.is(Blocks.MOVING_PISTON) || state.is(Blocks.PISTON_HEAD))) {
            if (!t.clearing) {
                t.issue = "Boundary or forbidden state at " + local.toShortString();
            }

            return false;
        }
        if (!t.count(pos, "write")) {
            return false;
        }
        if (!t.clearing) {
            if (!t.touched.contains(local) && t.touched.size() >= ScratchLimits.ACTIVE_BLOCKS) {
                t.overBudget = true;
                t.issue = "Scratch active position limit";
                return false;
            }

            t.hold(pos);
            t.touched.add(local.immutable());
        }
        if (state.is(Blocks.MOVING_PISTON)) {
            t.moving.add(pos.immutable());
        }

        if (!t.quiet && !t.clearing && t.log.size() < 64) {
            t.log.add(t.frames + " " + local.toShortString() + " " + BlockStateParser.serialize(state));
        }
        return true;
    }

    public static boolean neighbor(Level level, BlockPos pos) {
        if (!isScratch(level.dimension())) {
            return true;
        }
        var t = ACTIVE.get();
        return t != null && t.world == level && !t.clearing && t.box.contains(pos.subtract(t.base))
                && t.count(pos, "neighbor");
    }

    public static boolean event(ServerLevel level, BlockPos p, Block block, int type, int data) {
        if (!isScratch(level.dimension())) {
            return false;
        }
        if (NbtTrial.event(level, p, block, type, data)) {
            return true;
        }

        var t = ACTIVE.get();
        if (neighbor(level, p)) {
            t.events.add(new Event(p.immutable(), block, type, data));
        }
        return true;
    }

    public static boolean schedule(Object scheduler, ScheduledTick<?> tick) {
        var t = ACTIVE.get();
        if (t == null || scheduler != t.world.getBlockTicks()) {
            return NbtTrial.schedule(scheduler, tick);
        }

        if (tick.type() instanceof Block block && neighbor(t.world, tick.pos())
                && t.keys.add(List.of(tick.pos(), block))) {
            if (t.scheduled.size() >= 256) {
                t.overBudget = true;
                t.issue = "Tick queue limit at " + tick.pos().subtract(t.base).toShortString();
            } else {
                t.scheduled.add(new ScheduledTick<>(block, tick.pos().immutable(),
                        t.elapsed + Math.max(1, tick.triggerTick() - t.world.getGameTime()), tick.priority(),
                        tick.subTickOrder()));
            }
        }

        return true;
    }

    boolean visiting(UUID player) {
        return visits.active(player);
    }

    void advance(ServerLevel world, long now) {
        boolean freed = false;
        for (var t : List.copyOf(trials.values())) {
            var player = world.getServer().getPlayerList().getPlayer(t.owner.player);
            if (t.world != null && t.world.failed()) {
                abort(t, t.world.failure());
                freed = true;
            } else if (now >= t.expires || player == null) {
                close(t);
                freed = true;
            } else if (!canUse(player)) {
                freezeForAccess(t);
            } else if (t.run != null) {
                t.step();
            } else if (t.continuation != null && !t.paused()) {
                var job = t.continuation;

                try {
                    start(t, job, now);
                } catch (RuntimeException ex) {
                    t.issue = Objects.toString(ex.getMessage(), "Invalid saved run");
                } finally {
                    t.continuation = null;
                }
            }
        }

        if (freed) {
            assign(now);
        }
        visits.tick(world, this::scene);
    }

    void revoke(UUID owner) {
        var validation = validations.get(owner);
        if (validation != null) {
            validation.cancel("NBT access revoked");
        }

        for (var t : List.copyOf(trials.values())) {
            if (owner.equals(t.owner.player)) {
                freezeForAccess(t);
            }
        }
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
        if (t.run == null) {
            return;
        }

        var job = new JsonObject();
        job.addProperty("ticks", t.remaining);
        if (t.initialPress != null) {
            job.add("press", Values.point(t.initialPress));
        }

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
        if (target == null || target.base == null || target.world != viewer.level() || target.world.failed()
                || !mayVisit(viewer, target.owner.player)) {
            return null;
        }

        var player = target.world.getServer().getPlayerList().getPlayer(target.owner.player);
        if (player == null) {
            return null;
        }
        var states = new HashMap<BlockPos, BlockState>();
        var children = new JsonArray();
        var high = new BlockPos(11, 31, 11);

        for (var t : trials.values()) {
            if (t.base == null || !t.owner.player.equals(target.owner.player)) {
                continue;
            }
            var highPoint = at(t.box, t.offset).max();
            high = new BlockPos(Math.max(high.getX(), highPoint.getX()), Math.max(high.getY(), highPoint.getY()),
                    Math.max(high.getZ(), highPoint.getZ()));
            var child = describe(t);
            if (t.run != null && t.players != null) {
                child.add("probes", t.players.visible());
            }

            children.add(child);
            if (t.run == null) {
                (t.snapshot == null ? t.plan : t.snapshot).forEach((p, s) -> {
                    if (!s.isAir()) {
                        states.put(t.offset.offset(p), s);
                    }
                });
            } else {
                for (var p : t.touched) {
                    var state = t.world.getBlockState(t.base.offset(p));
                    if (!state.isAir()) {
                        states.put(t.offset.offset(p), state);
                    }
                }
            }
        }

        var layout = Values.box(BlockBox.of(BlockPos.ZERO, high));
        layout.addProperty("player", player.getGameProfile().getName());

        layout.add("drafts", children);
        return new ScratchVisits.Scene(states, layout);
    }

    void leave(UUID owner) {
        for (var entry : List.copyOf(validations.entrySet())) {
            if (owner == null || entry.getKey().equals(owner)) {
                entry.getValue().cancel("NBT trial cancelled on disconnect");
            }
        }

        for (var t : List.copyOf(trials.values())) {
            if (owner == null || owner.equals(t.owner.player)) {
                close(t);
            }
        }

        if (owner == null) {
            for (var level : dimensions.values()) {
                visits.evacuate(level);
                level.dispose();
            }

            dimensions.clear();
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
            if (!trials.isEmpty()) {
                assign(trials.values().iterator().next().server.getTickCount());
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
                if (t.owner.player.equals(player.getUUID()) && t.owner.session.equals(session)) {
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
            assign(now);
        } else if (!op.equals("get") && !op.equals("list")) {
            var t = trials.get(Values.id(args, "lease"));
            if (t == null || !t.owner.player.equals(target)) {
                throw new IllegalStateException("Expired or inaccessible scratch lease");
            }

            switch (op) {
                case "visit" -> {
                    if (t.base == null || !mayVisit(player, target)) {
                        throw new IllegalStateException("Waiting for scratch space or visitor permission");
                    }

                    visits.enter(player, t.world, t.id, plots.get(player.getUUID()), t.offset,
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
                    if (t.adminFrozen && !admin) {
                        throw new IllegalStateException("An administrator froze this trial");
                    }
                    var owner = server.getPlayerList().getPlayer(t.owner.player);
                    if (owner == null || !canUse(owner)) {
                        throw new IllegalStateException("Scratch owner lacks access");
                    }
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
            reply.addProperty("nbtAcknowledged", limits.acknowledged());
            reply.addProperty("nbtConfigure", AtelierPermission.NBT_CONFIGURE.allowed(player));
            reply.addProperty("revision", revision);
        }

        reply.addProperty("visiting", visits.watching(player));
        if (op.equals("get") || op.equals("save")) {
            return reply;
        }
        var entries = new JsonArray();
        for (var t : trials.values().stream().filter(row -> row.owner.player.equals(target))
                .sorted(Comparator.comparingInt(row -> row.group)).toList()) {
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
        return AtelierPermission.SCRATCH_VISIT.allowed(viewer) && Atelier.canUse(viewer)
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
        if (area.sizeX() <= 0 || area.sizeY() <= 0 || area.sizeZ() <= 0 || area.sizeX() > ScratchLimits.HARD_EDGE
                || area.sizeY() > ScratchLimits.HARD_EDGE
                || area.sizeZ() > ScratchLimits.HARD_EDGE
                || area.sizeX() * area.sizeY() * area.sizeZ() > 1024) {
            throw new IllegalArgumentException("Copy at most 1024 blocks inside the scratch bounds");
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

        long now = level.getServer().getTickCount();

        var owner = new Owner(player.getUUID(), Values.required(args, "conversation"),
                Values.integer(args, "operator", 0, 0, Integer.MAX_VALUE));
        String op = Values.required(args, "op");
        load();

        if (op.equals("limits")) {
            return CompletableFuture.completedFuture(limits.options());
        }
        if (!plots.containsKey(owner.player)) {
            join(player);
        }

        if (op.equals("allocate")) {
            var size = limits.size(args);
            if (limits.maxAreas() == 0) {
                throw new IllegalStateException("Scratch disabled by server");
            }

            var recent = requests.computeIfAbsent(owner.player, key -> new ArrayDeque<>());
            while (!recent.isEmpty() && recent.peekFirst() <= now - 100) {
                recent.removeFirst();
            }
            if (recent.size() >= 12 || trials.size() >= limits.maxAreas() + 128 ||
                    trials.values().stream().filter(t -> t.owner.player.equals(owner.player) && t.base == null)
                            .count() >= 4) {
                throw new IllegalStateException("Scratch queue full. Release unused leases or poll read.");
            }

            recent.addLast(now);

            var t = new Trial(owner, player.getServer(), size, plots.get(owner.player), now);
            t.number = ++serial;
            t.group = trials.values().stream().filter(row -> row.owner.equals(owner))
                    .mapToInt(row -> row.group).findFirst().orElse(t.number);
            t.title = conversationTitle(args);
            if (owner.worker != 0) {
                t.agent = label(args, "operatorName");
            }

            trials.put(t.id, t);
            assign(now);
            return CompletableFuture.completedFuture(t.info());
        }

        var t = trials.get(Values.id(args, "lease"));
        if (t == null || !owner.equals(t.owner)) {
            throw new IllegalArgumentException("Invalid or expired lease");
        }
        var world = t.world;
        if (world != null && world.failed()) {
            throw new ScratchLevel.Reset(world.failure());
        }
        if (t.inspect && !op.equals("read")) {
            throw new IllegalStateException("Repeated overload. Wait for the player to inspect this trial.");
        }
        if (t.correction && !Set.of("read", "write", "import", "release").contains(op)) {
            throw new IllegalStateException("Inspect and revise this overloaded trial before retrying, or release.");
        }

        // Release must remain possible while an edit or simulation is waiting for its next slice.
        if (op.equals("release")) {
            close(t);
            assign(now);
            return CompletableFuture.completedFuture(new JsonObject());
        }

        if (args.has("conversationTitle")) {
            t.title = conversationTitle(args);
        }
        if (t.base == null || (t.paused() && !op.equals("read"))) {
            if (!op.equals("read")) {
                throw new IllegalStateException("Lease " + t.state() + ". Check read later.");
            }

            return CompletableFuture.completedFuture(t.info());
        }
        if (t.run != null || (t.continuation != null && !t.paused())) {
            if (!op.equals("read")) {
                throw new IllegalStateException("Trial pending. Check read or release.");
            }

            return CompletableFuture.completedFuture(t.info());
        }
        if (t.loading != null) {
            throw new IllegalStateException("Scratch busy");
        }

        if (op.equals("read")) {
            var area = args.has("from") ? Values.box(args) : t.box;
            t.check(area);
            var result = t.info();
            var blocks = new JsonArray();
            var states = t.snapshot == null ? t.plan : t.snapshot;
            states.forEach((pos, s) -> {
                if (area.contains(pos) && !s.isAir()) {
                    blocks.add(pos.toShortString() + " " + BlockStateParser.serialize(s));
                }
            });

            result.add("blocks", blocks);
            return CompletableFuture.completedFuture(result);
        }

        if (op.equals("reset")) {
            t.reset();
            return CompletableFuture.completedFuture(t.info());
        }
        if (t.next > now) {
            throw new IllegalStateException("Scratch cooldown. Try after " + (t.next - now) + " ticks.");
        }
        if (op.equals("run")) {
            return start(t, args, now);
        }

        t.next = now + 1;

        if (op.equals("write")) {
            var parts = args.getAsJsonArray("parts");
            if (parts == null || parts.size() > 128) {
                throw new IllegalArgumentException("Supply at most 128 parts");
            }

            ToolCatalog.checkBuildParts(args);

            // Validate every part before publishing any changes to the lease.
            var next = new LinkedHashMap<BlockPos, BlockState>();
            int[] count = {0};
            for (var item : parts) {
                var part = item.getAsJsonObject();
                if (!Set.of("from", "to", "block", "shape", "width", "height", "only").containsAll(part.keySet())) {
                    throw new IllegalArgumentException(
                            "Use from, to, block, shape, width, height and only for scratch parts");
                }

                var area = Values.box(part);
                t.check(area);
                var state = Values.state(world, Values.required(part, "block"));
                if (!allowed(state)) {
                    throw new IllegalArgumentException("Unsupported scratch block: " + state);
                }

                var mask = BuildMaterials.only(world, part.get("only"));
                Consumer<BlockPos> put = p -> {
                    if (!t.box.contains(p)) {
                        throw new IllegalArgumentException("Line crosses scratch boundary");
                    }
                    if (++count[0] > 1024) {
                        throw new IllegalArgumentException("Split this edit");
                    }
                    if (mask.test(t.plan.getOrDefault(p, AIR))) {
                        next.put(p.immutable(), state);
                    }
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

            // Surveying may span ticks. Verify the same lease and read access again before applying the copy.
            var token = new Object();
            t.loading = token;
            return read.thenApply(view -> {
                if (trials.get(t.id) != t || t.loading != token || t.paused() || level != player.level()
                        || !canUse(player)) {
                    throw new IllegalStateException("Lease expired");
                }

                SelectionAccess.current(player).checkRead(area);

                var copy = new LinkedHashMap<BlockPos, Source>();
                for (var p : area) {
                    var original = view.state(p);
                    var s = projected.getOrDefault(p, original);
                    if (original == null || !allowed(s)) {
                        throw new IllegalArgumentException(
                                "Unavailable or unsupported at " + p.toShortString() + " " + s);
                    }

                    copy.put(target.offset(p.subtract(area.min())),
                            new Source(level.dimension(), p.immutable(), original, s));
                }
                var states = new LinkedHashMap<BlockPos, BlockState>();
                copy.forEach((p, s) -> states.put(p, s.design));
                // Source comparisons are retained even for air, so bound them independently of block occupancy.
                if (t.sources.size() + copy.keySet().stream().filter(p -> !t.sources.containsKey(p))
                        .count() > ScratchLimits.ACTIVE_BLOCKS) {
                    throw new IllegalArgumentException("Import at most 4096 distinct source positions per lease");
                }
                t.edit(states);
                t.sources.putAll(copy);
                return t.info();
            }).whenComplete((r, e) -> {
                if (t.loading == token) {
                    t.loading = null;
                }
            });
        }

        if (!op.equals("export")) {
            throw new IllegalArgumentException("Unknown scratch operation");
        }
        t.check(area);
        var parts = new JsonArray();
        var result = new JsonObject();
        boolean live = "result".equals(Values.text(args, "source", "design"));
        if (live && !t.resultReady()) {
            throw new IllegalArgumentException("Run a valid trial first");
        }

        for (var p : area) {
            var dest = target.offset(p.subtract(area.min()));
            var s = (live ? t.snapshot : t.plan).getOrDefault(p, AIR);
            if (!allowed(s) || live && s.getBlock() instanceof PistonBaseBlock
                    && s.getValue(PistonBaseBlock.EXTENDED)) {
                throw new IllegalArgumentException("Cannot export active piston parts");
            }

            var source = t.sources.get(p);
            if (source != null && source.dimension == level.dimension() && source.pos.equals(dest)) {
                SelectionAccess.current(player).checkRead(dest);
                if (source.design == s) {
                    continue;
                }
                if (!level.hasChunkAt(dest) || level.getBlockState(dest) != source.original) {
                    throw new IllegalStateException("Re-read and re-import changed source at " + dest.toShortString());
                }
            }

            if (s.isAir() && !Values.flag(args, "includeAir", false)) {
                continue;
            }
            if (parts.size() >= 128) {
                throw new IllegalArgumentException("Split export into at most 128 edits");
            }

            var part = new JsonObject();
            part.add("from", Values.point(dest));
            part.addProperty("block", BlockStateParser.serialize(s));
            parts.add(part);
        }

        if (parts.isEmpty()) {
            throw new IllegalArgumentException("No changed blocks. Set includeAir to copy deletions.");
        }
        result.add("parts", parts);
        return CompletableFuture.completedFuture(result);
    }
}
