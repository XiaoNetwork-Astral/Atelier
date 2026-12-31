package me.bluefunny.atelier.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Drive real proposals and approvals with a deterministic CPU clock and real isolated block events. */
public final class NbtLoadProbe implements AutoCloseable {
    private static final ThreadLocal<NbtLoadProbe> ACTIVE = new ThreadLocal<>();
    private static final int EVENTS = 20;
    private static final int GROUP_TICKS = 16 * NbtTrial.MIN_TICKS;
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private enum Stage {
        SURVEY,
        LOW_CPU,
        SHARED_CPU,
        DISCARD,
        LATE_FAILURE,
        GROUPS,
        APPROVE,
        APPLY
    }

    private final String conversation = UUID.randomUUID().toString();
    private Stage stage = Stage.SURVEY;
    private ServerLevel world;
    private ServerPlayer owner;
    private BlockPos start;
    private Path config;
    private HistoryStorage storage;
    private ScratchSpace scratch;
    private Worksite site;
    private CompletableFuture<JsonObject> pending;
    private String review;
    private String action;
    private long nanos;
    private long lastTick = Long.MIN_VALUE;
    private int calls;
    private int frameCalls;
    private int peakCalls;
    private boolean closed;

    public static Long cpuNanos() {
        var probe = ACTIVE.get();
        return probe == null ? null : probe.nanos;
    }

    public static void trialTick(BlockEntity entity, BlockPos pos, BlockState state) {
        var probe = ACTIVE.get();
        if (probe == null) {
            return;
        }
        if (!(entity.getLevel() instanceof ScratchLevel level) || level.getServer() != probe.world.getServer()) {
            throw new AssertionError("Clock or event fixture escaped the isolated trial");
        }
        probe.calls++;
        probe.frameCalls++;
        if (probe.stage == Stage.LOW_CPU || probe.stage == Stage.SHARED_CPU) {
            probe.nanos += 5_000_000L;
        } else if (probe.stage == Stage.LATE_FAILURE && probe.calls == GROUP_TICKS + 1) {
            // Only the second group exceeds the hard per-sample operation ceiling.
            for (int i = 0; i <= 4096; i++) {
                level.blockEvent(pos, state.getBlock(), 97, i);
            }
        } else if (probe.stage == Stage.GROUPS || probe.stage == Stage.LATE_FAILURE) {
            for (int i = 0; i < EVENTS; i++) {
                level.blockEvent(pos, state.getBlock(), 97, i);
            }
            for (int i = 0; i < 70; i++) {
                level.blockEvent(pos, state.getBlock(), 97, 0);
            }
        }
    }

    public boolean step(ServerLevel level, ServerPlayer player) {
        try {
            if (world == null) {
                open(level, player);
            }
            if (lastTick == level.getGameTime()) {
                return false;
            }
            lastTick = level.getGameTime();
            site.tick();
            frameCalls = 0;
            ACTIVE.set(this);
            try {
                scratch.maintain(level.getServer());
            } finally {
                ACTIVE.remove();
            }
            peakCalls = Math.max(peakCalls, frameCalls);
            SiteMarks.get(level).maintain();
            if (pending != null && !pending.isDone()) {
                return false;
            }
            switch (stage) {
                case SURVEY -> {
                    require(!pending.join().has("error"), pending.join());
                    begin(Stage.LOW_CPU, 1);
                }
                case LOW_CPU -> {
                    rejected("single sample exceeded the CPU allowance");
                    require(calls == 3, "The configured 2 ms allowance should stop the sample after 3 ticks: " + calls);
                    unchanged();
                    configure(8);
                    begin(Stage.SHARED_CPU, 3);
                }
                case SHARED_CPU -> {
                    var trial = report(pending.join(), 3, 3, 1);
                    require(count(trial, "budgetYields") > 0 && peakCalls == 2,
                            "Individually legal 5 ms samples must share the configured 8 ms frames: " + trial);
                    unchangedWorld();
                    stage = Stage.DISCARD;
                    pending = site.prepareDesign(owner, "design_discard", decision());
                }
                case DISCARD -> {
                    require(!pending.join().has("error"), pending.join());
                    unchanged();
                    begin(Stage.LATE_FAILURE, 18);
                }
                case LATE_FAILURE -> {
                    rejected("single sample exceeded the operation safety ceiling");
                    require(calls == GROUP_TICKS + 1, "The entire earlier group must finish before failure: " + calls);
                    unchanged();
                    begin(Stage.GROUPS, 18);
                }
                case GROUPS -> {
                    var trial = report(pending.join(), 18, 17, 2);
                    require(peakCalls == 16 && count(trial, "updates") == 17 * EVENTS * (NbtTrial.MIN_TICKS - 1)
                            && count(trial, "pendingUpdates") == 17 * EVENTS,
                            "The group must handle more than 256 real updates and 64 pending events without duplicates: "
                                    + trial + ", peak samples per frame " + peakCalls);
                    unchangedWorld();
                    stage = Stage.APPROVE;
                    var decision = decision();
                    pending = site.prepareDesign(owner, "design_present", decision).thenCompose(presented -> {
                        require(Values.flag(presented, "presented", false), presented);
                        return site.prepareDesign(owner, "design_approve", decision);
                    });
                }
                case APPROVE -> {
                    require(Values.flag(pending.join(), "started", false), pending.join());
                    stage = Stage.APPLY;
                }
                case APPLY -> {
                    var request = args();
                    request.addProperty("action", action);
                    var status = site.action(owner, request);
                    String phase = Values.required(status, "phase");
                    if (phase.equals("queued") || phase.equals("running")) {
                        return false;
                    }
                    require(phase.equals("complete") && count(status, "changed") == 18
                            && count(status, "unconfirmed") == 0, status);
                    for (int i = 0; i < 18; i++) {
                        require(nameAt(position(i)).equals("Load " + i % 17), "Wrong applied NBT at " + position(i));
                    }
                    require(nameAt(position(18)).equals("Unchanged"), "Approval rewrote the net no-op");
                    close();
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | AssertionError failure) {
            try {
                close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new AssertionError("NBT load probe failed at " + stage, failure);
        }
    }

    private void open(ServerLevel level, ServerPlayer player) {
        world = level;
        owner = player;
        require(player.level() == level && level.getServer().isSingleplayerOwner(player.getGameProfile()),
                "Use the integrated owner in a disposable world");
        try {
            config = Files.createTempDirectory("atelier-nbt-load-").resolve("scratch.toml");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        scratch = new ScratchSpace(config);
        configure(2);
        storage = new HistoryStorage();
        var peers = new HashMap<UUID, Worksite>();
        site = new Worksite(player, peers, storage, scratch);
        peers.put(player.getUUID(), site);
        var origin = new BlockPos((player.getBlockX() & ~15) + 4, 208, (player.getBlockZ() & ~15) + 4);
        for (var at : BlockPos.betweenClosed(origin, origin.offset(5, 0, 3))) {
            require(level.isEmptyBlock(at), "Occupied test cell " + at.toShortString());
        }
        start = origin;
        var unchanged = position(18);
        require(level.setBlock(unchanged, Blocks.FURNACE.defaultBlockState(), FLAGS), "Could not seed the net no-op");
        var entity = level.getBlockEntity(unchanged);
        var data = NbtCodec.save(entity, level.registryAccess());
        data.putString("CustomName", "Unchanged");
        NbtCodec.load(entity, data, level.registryAccess());
        require(nameAt(unchanged).equals("Unchanged"), "Could not seed the original name");

        var area = BlockBox.of(start, start.offset(5, 0, 3));
        var region = Values.box(area);
        region.addProperty("id", 1);
        var regions = new JsonArray();
        regions.add(region);
        var claim = args();
        claim.addProperty("task", UUID.randomUUID().toString());
        claim.add("regions", regions);
        site.claimSelection(owner, claim);
        var measure = Values.box(area);
        measure.addProperty("conversation", conversation);
        measure.addProperty("mode", "section");
        pending = site.measure(owner, measure);
    }

    private void configure(int cpuMillis) {
        var settings = scratch.manage(owner, new JsonObject());
        var change = new JsonObject();
        change.addProperty("op", "save");
        change.add("revision", settings.get("revision"));
        change.addProperty("perPlayer", 1);
        change.addProperty("nbtEdit", true);
        change.addProperty("acceptNbtRisk", true);
        change.addProperty("cpuMillis", cpuMillis);
        var saved = scratch.manage(owner, change);
        require(Values.flag(saved, "allowed", false)
                && count(saved.getAsJsonObject("limits"), "cpuMillis") == cpuMillis,
                saved);
    }

    private void begin(Stage next, int size) {
        stage = next;
        calls = 0;
        peakCalls = 0;
        review = UUID.randomUUID().toString();
        action = UUID.randomUUID().toString();
        var request = args();
        request.addProperty("request", action);
        request.addProperty("review", review);
        var parts = new JsonArray();
        for (int i = 0; i < size; i++) {
            parts.add(part(position(i), "Load " + i % 17));
        }
        parts.add(part(position(18), "Unchanged"));
        request.add("parts", parts);
        pending = site.build(owner, request);
    }

    private static JsonObject part(BlockPos pos, String name) {
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", "furnace");
        part.add("nbt", JsonParser.parseString("""
                {"set":[{"path":["CustomName"],"value":"'%s'"}]}
                """.formatted(name)));
        return part;
    }

    private JsonObject report(JsonObject receipt, int changed, int samples, int groups) {
        require("preview".equals(Values.required(receipt, "phase")) && count(receipt, "planned") == changed, receipt);
        var trial = receipt.getAsJsonObject("feedback").getAsJsonObject("nbtTrial");
        require(Values.flag(trial, "accepted", false) && count(trial, "samples") == samples
                && count(trial, "groups") == groups && count(trial, "ticks") == NbtTrial.MIN_TICKS
                && count(trial, "reloadedAfterTicks") == NbtTrial.MIN_TICKS
                && count(trial, "tickerCalls") == samples * NbtTrial.MIN_TICKS, trial);
        return trial;
    }

    private void rejected(String message) {
        try {
            throw new AssertionError("Expected a rejected NBT proposal: " + pending.join());
        } catch (CompletionException failure) {
            var cause = failure.getCause();
            require(cause instanceof IllegalStateException && cause.getMessage().contains(message), failure);
        }
    }

    private void unchanged() {
        var request = args();
        request.addProperty("review", review);
        require(site.projection(request).isEmpty(), "A failed or discarded proposal published a partial design");
        unchangedWorld();
    }

    private void unchangedWorld() {
        for (int i = 0; i < 18; i++) {
            require(world.isEmptyBlock(position(i)), "A draft or trial wrote to the worksite at " + position(i));
        }
        require(nameAt(position(18)).equals("Unchanged"), "A trial altered the original name");
    }

    private String nameAt(BlockPos at) {
        var entity = world.getBlockEntity(at);
        require(entity instanceof FurnaceBlockEntity, "Missing furnace at " + at);
        var name = ((FurnaceBlockEntity) entity).getCustomName();
        require(name != null, "Missing custom name at " + at);
        return name.getString();
    }

    private JsonObject args() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation);
        args.addProperty("agent", "NBT load@" + conversation);
        return args;
    }

    private JsonObject decision() {
        var args = args();
        args.addProperty("version", review);
        args.add("actions", AtelierPackets.designActions(Set.of(action)));
        return args;
    }

    private BlockPos position(int i) {
        return start.offset(i % 6, 0, i / 6);
    }

    private static int count(JsonObject result, String key) {
        return result.get(key).getAsInt();
    }

    private static void require(boolean condition, Object message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (site != null) {
                site.close();
                site.clearClaims();
            }
        } finally {
            if (scratch != null) {
                scratch.leave(null);
            }
            if (storage != null) {
                storage.close();
            }
            if (start != null) {
                for (int i = 0; i <= 18; i++) {
                    world.setBlock(position(i), Blocks.AIR.defaultBlockState(), FLAGS);
                }
            }
            if (config != null) {
                try {
                    Files.deleteIfExists(config);
                    Files.delete(config.getParent());
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }
    }
}
