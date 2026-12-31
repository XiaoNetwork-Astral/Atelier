package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.HistoryStorage;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;

/** Exercise scratch copies and the live source checks of a real NBT proposal. */
public final class SourceProbe {
    private static final int FUEL = 30_000;
    private static final String TIMER = "lit_time_remaining";
    private static final BlockPos SAMPLE = new BlockPos(2, 64, 2);
    private static final int CLEAN = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SKIP_ALL_SIDEEFFECTS | Block.UPDATE_SUPPRESS_DROPS;
    private static final String TRIAL_CANCELLED = "The source or target changed between pages. Read it again.";
    private static final BlockPos BARREL = new BlockPos(2, 0, 0);
    private final String conversation = UUID.randomUUID().toString();
    private final String task = UUID.randomUUID().toString();
    private final String copyReview = UUID.randomUUID().toString();
    private final ScratchSpace scratch = new ScratchSpace();
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private final JsonArray actions = new JsonArray();
    private ServerLevel level;
    private ServerPlayer player;
    private Worksite site;
    private Path config;
    private byte[] oldConfig;
    private BlockBox fixture;
    private BlockPos base;
    private BlockPos barrel;
    private String lease;
    private String draftNbt;
    private CompletableFuture<JsonObject> pending;
    private Runnable verify;
    private Trial trial;
    private long lastTick = Long.MIN_VALUE;
    private long deadline;
    private long writesDue;
    private boolean cleaned;
    private boolean done;

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done) {
            return true;
        }
        try {
            if (this.level == null) {
                setup(level, player);
            }
            require(this.level == level && this.player == player && player.level() == level,
                    "Source probe left its worksite");
            long now = level.getGameTime();
            if (now == lastTick) {
                return false;
            }
            require(now <= deadline, "Timed out in source probe: " + (trial == null ? steps.size() : trial.kind));
            lastTick = now;
            if (trial != null && !pending.isDone()) {
                trial.mutate();
            }
            site.tick();
            scratch.maintain(level.getServer());
            SiteMarks.get(level).maintain();
            if (pending != null) {
                if (!pending.isDone()) {
                    return false;
                }
                verify.run();
                verify = null;
                pending = null;
                trial = null;
            }
            if (writesDue != 0) {
                if (!applied()) {
                    require(now < writesDue, "Approved copy or refreshed draft was not placed exactly");
                    return false;
                }
                writesDue = 0;
            }
            if (!steps.isEmpty()) {
                steps.removeFirst().run();
                return false;
            }
            clean();
            done = true;
            return true;
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            try {
                clean();
            } catch (RuntimeException | LinkageError | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof AssertionError assertion) {
                throw assertion;
            }
            throw new AssertionError("Source probe failed", failure);
        }
    }

    private void setup(ServerLevel level, ServerPlayer player) {
        this.level = level;
        this.player = player;
        deadline = level.getGameTime() + 700;
        base = new BlockPos((player.getBlockX() & ~15) + 2, 187, (player.getBlockZ() & ~15) + 2);
        barrel = base.east(4);
        var bounds = BlockBox.of(base, base.offset(4, 0, 2));
        for (var pos : bounds) {
            require(level.isEmptyBlock(pos) && level.getBlockEntity(pos) == null, "Occupied fixture: " + pos);
        }
        fixture = bounds;
        var path = scratch.configurationPath();
        saveConfig(path);
        var settings = scratch.manage(player, new JsonObject());
        var limits = settings.getAsJsonObject("limits");
        require(limits != null, "Scratch settings permission denied: " + settings);
        if (!limits.get("nbtEdit").getAsBoolean() || limits.get("perPlayer").getAsInt() == 0) {
            config = path;
            limits.addProperty("op", "save");
            limits.add("revision", settings.get("revision"));
            limits.addProperty("perPlayer", Math.max(1, limits.get("perPlayer").getAsInt()));
            limits.addProperty("nbtEdit", true);
            limits.addProperty("acceptNbtRisk", true);
            scratch.manage(player, limits);
        }
        require(scratch.canEditNbt(player), "Expected creative, scratch, build and NBT permissions");
        var peers = new HashMap<UUID, Worksite>();
        site = new Worksite(player, peers, new HistoryStorage(), scratch);
        peers.put(player.getUUID(), site);
        claim(true);
        put(base, Blocks.STONE.defaultBlockState());
        put(base.east(3), Blocks.DIRT.defaultBlockState());
        put(barrel, Blocks.BARREL.defaultBlockState());
        inventory(barrel).setItem(0, new ItemStack(Items.IRON_INGOT, 3));
        var allocate = request("allocate", new JsonObject());
        allocate.addProperty("preset", "small");
        expect(scratch.call(player, site, allocate), response -> {
            require("ready".equals(Values.required(response, "state")), response);
            lease = Values.required(response, "lease");
        });
        copies();
        for (var kind : Mutation.values()) {
            steps.add(() -> startTrial(kind));
        }
    }

    private void copies() {
        var area = BlockBox.of(base, base.east());
        var local = BlockBox.of(BlockPos.ZERO, BlockPos.ZERO.east());
        String skipReview = UUID.randomUUID().toString();
        String inventoryReview = UUID.randomUUID().toString();
        steps.add(() -> expect(write(local, "dirt", null), SourceProbe::ok));
        steps.add(() -> expect(importArea(area, BlockPos.ZERO, false, false, false), result -> {
            lines(result, "sourceBlocks", line(base, "stone"));
            lines(read(local, null), "blocks", line(BlockPos.ZERO, "stone"), line(BlockPos.ZERO.east(), "dirt"));
        }));
        steps.add(() -> expect(importArea(area, BlockPos.ZERO, true, false, false), result -> {
            lines(result, "sourceBlocks", line(base, "stone"), line(base.east(), "air"));
            lines(read(local, null), "blocks", line(BlockPos.ZERO, "stone"));
        }));
        steps.add(() -> expect(export(local, base.east(2), skipReview, false, false), result -> {
            preview(result, 1);
            require(projection(skipReview).find(base.east(3)) == null && level.getBlockState(base.east(3))
                    .is(Blocks.DIRT), "Default export did not skip air");
            discard(skipReview);
        }));
        steps.add(() -> expect(export(local, base.east(2), copyReview, true, false), result -> {
            remember(result, 2);
            require(projection(copyReview).get(base.east(3)) == Blocks.AIR.defaultBlockState()
                    && level.getBlockState(base.east(3)).is(Blocks.DIRT), "Exact export did not stage air only");
        }));
        steps.add(() -> expect(write(BlockBox.of(BlockPos.ZERO), "glass", null), SourceProbe::ok));
        steps.add(() -> {
            put(base, Blocks.ANDESITE.defaultBlockState());
            reject(export(BlockBox.of(BlockPos.ZERO), base, copyReview, false, false),
                    "minecraft:stone -> minecraft:andesite", this::unchangedSource);
        });
        steps.add(() -> expect(importArea(BlockBox.of(base), BlockPos.ZERO, true, true, false), result -> {
            lines(result, "sourceBlocks", line(base, "andesite"));
            lines(read(BlockBox.of(BlockPos.ZERO), null), "blocks", line(BlockPos.ZERO, "glass"));
            unchangedSource();
        }));
        steps.add(() -> expect(export(BlockBox.of(BlockPos.ZERO), base, copyReview, false, false), result -> {
            remember(result, 1);
            require(projection(copyReview).get(base) == Blocks.GLASS.defaultBlockState(), "Refreshed wrong draft");
            unchangedSource();
        }));
        steps.add(() -> expect(review("design_present", copyReview),
                result -> require(Values.flag(result, "presented", false), result)));
        steps.add(() -> expect(review("design_approve", copyReview), result -> {
            require(Values.flag(result, "started", false), result);
            writesDue = level.getGameTime() + 60;
        }));
        steps.add(() -> expect(importArea(BlockBox.of(barrel), BARREL, true, false, true), SourceProbe::ok));
        steps.add(() -> expect(write(BlockBox.of(BARREL), "barrel", name("Draft Cargo")), result -> {
            draftNbt = Values.required(read(BlockBox.of(BARREL), BARREL), "snbt");
            require(draftNbt.contains("Draft Cargo") && draftNbt.contains("minecraft:iron_ingot"), draftNbt);
        }));
        steps.add(() -> {
            inventory(barrel).setItem(0, new ItemStack(Items.DIAMOND, 2));
            reject(export(BlockBox.of(BARREL), barrel, inventoryReview, false, true),
                    "block entity contents changed", this::unchangedInventory);
        });
        steps.add(() -> expect(importArea(BlockBox.of(barrel), BARREL, true, true, true), result -> {
            require(draftNbt.equals(Values.required(read(BlockBox.of(BARREL), BARREL), "snbt")),
                    "Refresh replaced the original draft data");
            unchangedInventory();
        }));
        steps.add(() -> reject(export(BlockBox.of(BARREL), barrel, inventoryReview, false, true),
                "were not copied or changed since import", () -> {
                    unchangedInventory();
                    require(projection(inventoryReview).isEmpty(), "Inventory rejection published an edit");
                }));
        steps.add(() -> expect(scratch.call(player, site, request("release", new JsonObject())), result -> {
            ok(result);
            lease = null;
        }));
    }

    private void startTrial(Mutation kind) {
        var at = base.offset(kind.ordinal(), 0, 2);
        var state = kind == Mutation.UNKNOWN
                ? Blocks.HOPPER.defaultBlockState()
                : Blocks.FURNACE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
        put(at, state);
        if (kind != Mutation.UNKNOWN) {
            var fuel = data(at);
            fuel.putShort(TIMER, (short) FUEL);
            fuel.putShort("lit_total_time", (short) FUEL);
            NbtCodec.load(entity(at), fuel, level.registryAccess());
            require(data(at).getShortOr(TIMER, (short) 0) == FUEL, "Could not start the vanilla furnace");
        }
        var version = UUID.randomUUID().toString();
        var args = request("patch", new JsonObject());
        args.addProperty("source", "world");
        args.addProperty("review", version);
        args.add("at", Values.point(at));
        args.add("nbt", name("Trial Cargo"));
        trial = new Trial(kind, at, state);
        var result = NbtTools.call(player, site, scratch, args, 0);
        if (kind == Mutation.COUNTDOWN) {
            expect(result, receipt -> {
                preview(receipt, 1);
                var report = receipt.getAsJsonObject("feedback").getAsJsonObject("nbtTrial");
                require(report.get("accepted").getAsBoolean() && report.get("samples").getAsInt() == 1
                        && report.get("ticks").getAsInt() == NbtTrial.MIN_TICKS
                        && report.get("tickerCalls").getAsInt() == NbtTrial.MIN_TICKS, receipt);
                var staged = projection(version).find(at);
                require(trial.mutations > 1 && !data(at).contains("CustomName") && staged != null
                        && staged.target().state() == state
                        && staged.target().data().toString().contains("Trial Cargo"),
                        "The live countdown did not remain separate from the tested draft");
                discard(version);
            });
        } else {
            reject(result, TRIAL_CANCELLED, () -> {
                require(trial.mutations == 1 && projection(version).isEmpty() && level.getBlockState(at) == state
                        && !data(at).contains("CustomName"), "Rejected trial affected the live machine: " + kind);
                if (kind == Mutation.INVENTORY) {
                    require(newDiamonds(at), "Rejected trial consumed or changed the new furnace inventory");
                }
            });
        }
    }

    private enum Mutation {
        COUNTDOWN,
        INVENTORY,
        REPLACEMENT,
        UNKNOWN
    }

    private final class Trial {
        private final Mutation kind;
        private final BlockPos at;
        private final BlockState state;
        private int lastFuel;
        private int mutations;
        private long observed;

        Trial(Mutation kind, BlockPos at, BlockState state) {
            this.kind = kind;
            this.at = at;
            this.state = state;
        }

        void mutate() {
            var test = scratch.world(player).getChunkSource().getChunkNow(0, 0);
            if (test == null || !test.getBlockState(SAMPLE).is(state.getBlock()) || test.getBlockEntity(SAMPLE) == null
                    || kind != Mutation.COUNTDOWN && mutations != 0) {
                return;
            }
            var chunk = level.getChunkAt(at);
            var entity = entity(at);
            var before = ObservedBlock.read(chunk, at);
            switch (kind) {
                case COUNTDOWN -> {
                    int now = before.image().data().getShortOr(TIMER, (short) 0);
                    require(before.image().state() == state && now > NbtTrial.MIN_TICKS,
                            "Furnace did not stay lit throughout the trial");
                    if (lastFuel == 0) {
                        lastFuel = now;
                        observed = lastTick;
                        return;
                    }
                    require(lastFuel - now == lastTick - observed, "Vanilla furnace did not spend one fuel per tick");
                    lastFuel = now;
                    observed = lastTick;
                    entity.setChanged();
                }
                case INVENTORY -> {
                    inventory(at).setItem(0, new ItemStack(Items.DIAMOND, 2));
                    entity.setChanged();
                    require(newDiamonds(at), "Live furnace inventory did not change");
                }
                case REPLACEMENT -> {
                    put(at, Blocks.AIR.defaultBlockState());
                    put(at, state);
                    var replacement = entity(at);
                    NbtCodec.load(replacement, before.image().data(), level.registryAccess());
                    require(replacement != entity && before.image().equals(ObservedBlock.read(chunk, at).image()),
                            "Replacement did not restore the exact machine image");
                }
                case UNKNOWN -> {
                    entity.setChanged();
                    require(before.image().equals(ObservedBlock.read(chunk, at).image()),
                            "Unknown-machine fixture changed more than its dirty revision");
                }
            }
            int fields = kind == Mutation.REPLACEMENT ? ObservedBlock.Fields.STATE : ObservedBlock.Fields.CONTENTS;
            require(!BlockRevisions.unchanged(chunk, at, before.revision(), fields),
                    "Real machine mutation was not observed: " + kind);
            mutations++;
        }
    }

    private CompletableFuture<JsonObject> importArea(BlockBox area, BlockPos target, boolean air, boolean refresh,
            boolean contents) {
        var args = request("import", Values.box(area));
        args.addProperty("source", "world");
        args.add("target", Values.point(target));
        if (!air) {
            args.addProperty("includeAir", false);
        }
        if (refresh) {
            args.addProperty("refresh", true);
        }
        args.addProperty("contents", contents);
        return scratch.call(player, site, args);
    }

    private CompletableFuture<JsonObject> export(BlockBox area, BlockPos target, String version, boolean air,
            boolean contents) {
        var args = request("export", Values.box(area));
        args.add("target", Values.point(target));
        args.addProperty("review", version);
        if (air) {
            args.addProperty("includeAir", true);
        }
        args.addProperty("contents", contents);
        return scratch.call(player, site, args);
    }

    private CompletableFuture<JsonObject> write(BlockBox area, String state, JsonObject nbt) {
        var part = Values.box(area);
        part.addProperty("block", state);
        if (nbt != null) {
            part.add("nbt", nbt);
        }
        var args = request("write", new JsonObject());
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        return scratch.call(player, site, args);
    }

    private JsonObject read(BlockBox area, BlockPos at) {
        var args = request("read", Values.box(area));
        args.addProperty("source", "design");
        if (at != null) {
            args.add("at", Values.point(at));
        }
        return scratch.call(player, site, args).join();
    }

    private JsonObject request(String op, JsonObject args) {
        args.addProperty("op", op);
        args.addProperty("conversation", conversation);
        args.addProperty("agent", "Source probe@" + conversation);
        if (lease != null) {
            args.addProperty("lease", lease);
        }
        return args;
    }

    private CompletableFuture<JsonObject> review(String operation, String version) {
        var args = request(operation, new JsonObject());
        args.addProperty("version", version);
        args.add("actions", actions);
        return site.prepareDesign(player, operation, args);
    }

    private void discard(String version) {
        review("design_discard", version).join();
    }

    private DraftProjection projection(String version) {
        var args = new JsonObject();
        args.addProperty("review", version);
        args.addProperty("conversation", conversation);
        return site.projection(args);
    }

    private void claim(boolean install) {
        var args = request("", new JsonObject());
        args.addProperty("task", task);
        var regions = new JsonArray();
        if (install) {
            var region = Values.box(fixture);
            region.addProperty("id", 1);
            regions.add(region);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private void expect(CompletableFuture<JsonObject> response, Consumer<JsonObject> check) {
        pending = response;
        verify = () -> check.accept(response.join());
    }

    private void reject(CompletableFuture<JsonObject> response, String message, Runnable check) {
        pending = response;
        verify = () -> {
            try {
                throw new AssertionError("Expected rejection: " + response.join());
            } catch (CompletionException wrapped) {
                var cause = wrapped.getCause();
                require(cause instanceof IllegalStateException && cause.getMessage().contains(message), cause);
                check.run();
            }
        };
    }

    private void remember(JsonObject result, int planned) {
        preview(result, planned);
        actions.add(result.get("action"));
    }

    private static void preview(JsonObject result, int planned) {
        require("preview".equals(Values.required(result, "phase")) && result.get("planned").getAsInt() == planned,
                result);
    }

    private static void ok(JsonObject result) {
        require(!result.has("error"), result);
    }

    private static void lines(JsonObject result, String key, String... expected) {
        var lines = result.getAsJsonArray(key);
        require(lines != null && lines.size() == expected.length, result);
        for (int i = 0; i < expected.length; i++) {
            require(expected[i].equals(lines.get(i).getAsString()), result);
        }
    }

    private static String line(BlockPos pos, String block) {
        return pos.toShortString() + " minecraft:" + block;
    }

    private static JsonObject name(String value) {
        return JsonParser.parseString("{\"set\":[{\"path\":[\"CustomName\"],\"value\":\"'" + value + "'\"}]}")
                .getAsJsonObject();
    }

    private void unchangedSource() {
        require(level.getBlockState(base).is(Blocks.ANDESITE), "Refresh or preview overwrote the live source");
    }

    private void unchangedInventory() {
        require(newDiamonds(barrel) && !data(barrel).contains("CustomName"),
                "Scratch export overwrote the new live inventory or name");
    }

    private boolean newDiamonds(BlockPos pos) {
        var item = inventory(pos).getItem(0);
        return item.is(Items.DIAMOND) && item.getCount() == 2;
    }

    private boolean applied() {
        return level.getBlockState(base).is(Blocks.GLASS) && level.getBlockState(base.east(2)).is(Blocks.STONE)
                && level.isEmptyBlock(base.east(3));
    }

    private BlockEntity entity(BlockPos pos) {
        var entity = level.getBlockEntity(pos);
        require(entity != null, "Missing live entity: " + pos);
        return entity;
    }

    private Container inventory(BlockPos pos) {
        var entity = entity(pos);
        require(entity instanceof Container, "Missing live inventory: " + pos);
        return (Container) entity;
    }

    private CompoundTag data(BlockPos pos) {
        return NbtCodec.save(entity(pos), level.registryAccess());
    }

    private void put(BlockPos pos, BlockState state) {
        level.setBlock(pos, state, Block.UPDATE_CLIENTS);
        require(level.getBlockState(pos) == state, "Could not place fixture at " + pos);
    }

    private void saveConfig(Path path) {
        try {
            if (Files.isSymbolicLink(path) || Files.isSymbolicLink(path.getParent())) {
                throw new IOException("Invalid scratch settings path");
            }
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                // The first settings read may create the TOML file.
                config = path;
            } else {
                oldConfig = Files.readAllBytes(path);
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not preserve the scratch settings", failure);
        }
    }

    private void clean() {
        if (cleaned) {
            return;
        }
        cleaned = true;
        try {
            if (site != null) {
                site.stop("Source probe closed");
                claim(false);
            }
        } finally {
            try {
                scratch.leave(null);
                if (fixture != null) {
                    for (var pos : fixture) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), CLEAN);
                        require(level.isEmptyBlock(pos) && level.getBlockEntity(pos) == null,
                                "Fixture was not cleared: " + pos);
                    }
                }
            } finally {
                if (config != null) {
                    // Risk acknowledgement is one-way through the UI; restore the isolated fixture's exact settings.
                    try {
                        if (oldConfig == null) {
                            Files.deleteIfExists(config);
                        } else {
                            Files.write(config, oldConfig);
                        }
                    } catch (IOException failure) {
                        throw new AssertionError("Could not restore the scratch settings", failure);
                    }
                }
            }
        }
    }

    private static void require(boolean condition, Object message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
