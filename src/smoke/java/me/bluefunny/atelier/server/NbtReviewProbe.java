package me.bluefunny.atelier.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;

import me.bluefunny.atelier.protocol.Values;

public final class NbtReviewProbe extends ChestFixture {
    private static final int MAX_STRING_BYTES = 65_535;

    private enum Stage {
        SURVEY,
        SIMULATE,
        REJECT,
        PLAN,
        PRESENT,
        APPROVE,
        BUILT,
        REWIND,
        RESTORED
    }

    private Pair fixture;
    private Stage stage = Stage.SURVEY;
    private CompletableFuture<JsonObject> pending;
    private CompoundTag before;
    private String reverse;
    private String boundary;

    public boolean step(ServerLevel level, ServerPlayer player) {
        try {
            if (site == null) {
                start(level, player);
                return false;
            }
            scratch.maintain(level.getServer());
            site.tick();
            if (!pending.isDone()) {
                return false;
            }
            var result = pending.join();
            switch (stage) {
                case SURVEY -> {
                    require(!result.has("error"), result.toString());
                    require(Values.flag(read(player, query("read", fixture.west)), "readComplete", false),
                            "Ordinary live read did not finish");
                    var barrel = barrel(level);
                    var tag = NbtCodec.save(barrel, level.registryAccess());
                    // Component JSON doubles the slashes before SNBT escaping. Keep 18k input characters
                    // and over 30k SNBT characters without exceeding the UTF-16 write budget.
                    tag.putString("CustomName", savedName(level, "\\x".repeat(9_000)));
                    NbtCodec.load(barrel, tag, level.registryAccess());
                    barrel.setChanged();
                    before = saved(level);
                    exerciseReads(level, player);
                    var trial = query("simulate", fixture.west);
                    // Keep the large inherited name and change a different field in the simulation.
                    trial.add("nbt", fixture.patch(fixture.west, fixture.original, "stone").get("nbt"));
                    pending = call(player, trial);
                    stage = Stage.SIMULATE;
                }
                case SIMULATE -> {
                    require(Values.flag(result, "accepted", false) && Values.flag(result, "stable", false)
                            && Values.flag(result, "retained", false) && count(result, "reloadedAfterTicks") == 100
                            && "complete".equals(Values.required(result, "phase"))
                            && result.getAsJsonObject("runtimeChanges").has("changed"), result.toString());
                    for (String field : List.of("input", "decoded", "reloaded")) {
                        require(!result.has(field) && result.has(field + "Preview")
                                && count(result, field + "Characters") > 30_000, "Unbounded trial snapshot: " + field);
                    }
                    require(result.toString().length() < 200000 && before.equals(saved(level)),
                            "Simulation was oversized or wrote live data");
                    require(Values.flag(site.markRewind(player, fixture.point()), "available", false),
                            "No rewind point");
                    pending = call(player, patch(level, "箱".repeat(22_000))).handle((reply, failure) -> {
                        while (failure instanceof CompletionException) {
                            failure = failure.getCause();
                        }
                        if (failure != null) {
                            return Values.error(failure.getMessage());
                        }
                        return reply;
                    });
                    stage = Stage.REJECT;
                }
                case REJECT -> {
                    require(result.has("error") && Values.required(result, "error").contains("65535-byte"),
                            result.toString());
                    require(before.equals(saved(level)) && site.projection(patch(level, boundary)).isEmpty(),
                            "Rejected name left live or staged changes");
                    pending = call(player, patch(level, boundary));
                    stage = Stage.PLAN;
                }
                case PLAN -> {
                    require("preview".equals(Values.required(result, "phase")) && before.equals(saved(level)),
                            result.toString());
                    pending = site.prepareDesign(player, "design_present", fixture.design());
                    stage = Stage.PRESENT;
                }
                case PRESENT -> {
                    require(Values.flag(result, "presented", false), result.toString());
                    pending = site.prepareDesign(player, "design_approve", fixture.design());
                    stage = Stage.APPROVE;
                }
                case APPROVE -> {
                    require(Values.flag(result, "started", false), result.toString());
                    stage = Stage.BUILT;
                }
                case BUILT -> {
                    if (site.active()) {
                        return false;
                    }
                    require(barrel(level).getCustomName() != null
                            && boundary.equals(barrel(level).getCustomName().getString()),
                            "Complete NBT read did not permit the exact boundary write");
                    roundTrip(level);
                    var request = fixture.point();
                    request.addProperty("request", UUID.randomUUID().toString());
                    pending = site.rewind(player, request, true);
                    stage = Stage.REWIND;
                }
                case REWIND -> {
                    reverse = Values.required(result, "action");
                    stage = Stage.RESTORED;
                }
                case RESTORED -> {
                    if (site.active()) {
                        return false;
                    }
                    var args = fixture.args();
                    args.addProperty("action", reverse);
                    var receipt = site.action(player, args);
                    require("complete".equals(Values.required(receipt, "phase")) && count(receipt, "changed") == 1
                            && before.equals(saved(level)), "Rewind did not retain the exact long contents");
                    cleanup(level);
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException | AssertionError failure) {
            try {
                cleanup(level);
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof IOException) {
                throw new AssertionError(failure);
            }
            if (failure instanceof RuntimeException unchecked) {
                throw unchecked;
            }
            throw (AssertionError) failure;
        }
    }

    private void start(ServerLevel level, ServerPlayer player) throws IOException {
        // The old save format stores a JSON text component; include its framing in the NBT string limit.
        int textBytes = MAX_STRING_BYTES - savedName(level, "x").getBytes(StandardCharsets.UTF_8).length + 1;
        boundary = "箱".repeat(textBytes / 3) + "x".repeat(textBytes % 3);
        open(player);
        configureNbt(player);
        var pos = new BlockPos(player.getBlockX(), 171, player.getBlockZ());
        require(level.isEmptyBlock(pos)
                && level.setBlock(pos, Blocks.BARREL.defaultBlockState(), Block.UPDATE_CLIENTS),
                "Could not place barrel fixture at " + pos);
        fixture = new Pair(pos);
        var area = BlockBox.of(pos);
        fixture.claim(player, site, area);
        var survey = Values.box(area);
        survey.addProperty("conversation", fixture.conversation.toString());
        survey.addProperty("mode", "section");
        pending = site.measure(player, survey);
    }

    private void exerciseReads(ServerLevel level, ServerPlayer player) {
        stale(level, player);
        var request = query("read", fixture.west);
        request.addProperty("limit", 1);
        var page = read(player, request);
        require(page.has("nextOffset") && !page.has("readComplete"), "Large read did not start paging");

        var next = continuation(request, page);
        var bad = next.deepCopy();
        bad.addProperty("offset", count(bad, "offset") + 1);
        rejected(player, bad, "start again");
        bad = next.deepCopy();
        bad.addProperty("agent", "OtherReader");
        rejected(player, bad, "start again");
        bad = next.deepCopy();
        bad.addProperty("op", "diff");
        bad.add("other", Values.point(fixture.west));
        rejected(player, bad, "start again");
        var local = request.deepCopy();
        local.add("path", JsonParser.parseString("[\"CustomName\"]"));
        require(!readAll(player, local, read(player, local)).has("readComplete"),
                "Path read incorrectly confirmed the whole tag");
        stale(level, player);

        var cold = fixture.west.offset(1024, 0, 1024);
        require(level.getChunkSource().getChunkNow(cold.getX() >> 4, cold.getZ() >> 4) == null,
                "Expected a cold chunk");
        var coldRead = query("read", cold);
        coldRead.addProperty("load", false);
        rejected(player, coldRead, "does not load chunks");
        var diff = query("diff", fixture.west);
        diff.addProperty("load", false);
        diff.add("other", Values.point(cold));
        rejected(player, diff, "does not load chunks");
        require(level.getChunkSource().getChunkNow(cold.getX() >> 4, cold.getZ() >> 4) == null,
                "Loaded-only diagnosis requested a chunk");
        diff.add("other", Values.point(fixture.west));
        require(Values.flag(read(player, diff), "same", false), "Loaded-only diff failed");
        stale(level, player);

        // Load behavior can be narrowed partway through a read, as when work is paused.
        request.addProperty("load", false);
        var last = readAll(player, request, page);
        require(Values.flag(last, "readComplete", false), "Continuous full read did not confirm contents");
    }

    private void stale(ServerLevel level, ServerPlayer player) {
        var reply = read(player, patch(level, "Cargo"));
        require("world_changed".equals(Values.required(reply, "code"))
                && reply.getAsJsonArray("changes").contains(Values.point(fixture.west)), reply.toString());
    }

    private JsonObject readAll(ServerPlayer player, JsonObject request, JsonObject page) {
        for (int i = 0; page.has("nextOffset") && i < 64; i++) {
            page = read(player, continuation(request, page));
        }
        require(!page.has("nextOffset"), "Read did not reach a final page");
        return page;
    }

    private static JsonObject continuation(JsonObject request, JsonObject page) {
        var next = request.deepCopy();
        next.add("snapshot", page.get("snapshot"));
        next.add("offset", page.get("nextOffset"));
        return next;
    }

    private JsonObject read(ServerPlayer player, JsonObject args) {
        var future = call(player, args);
        require(future.isDone(), "An expected immediate NBT result queued work");
        return future.join();
    }

    private void rejected(ServerPlayer player, JsonObject args, String message) {
        try {
            var reply = read(player, args);
            require(reply.has("error") && Values.required(reply, "error").contains(message), reply.toString());
        } catch (IllegalStateException | IllegalArgumentException | CompletionException ex) {
            Throwable failure = ex instanceof CompletionException ? ex.getCause() : ex;
            require(failure.getMessage().contains(message), failure.toString());
        }
    }

    private CompletableFuture<JsonObject> call(ServerPlayer player, JsonObject args) {
        return NbtTools.call(player, site, scratch, args, 0);
    }

    private JsonObject query(String operation, BlockPos pos) {
        var args = fixture.args();
        args.addProperty("op", operation);
        args.add("at", Values.point(pos));
        return args;
    }

    private JsonObject patch(ServerLevel level, String name) {
        var args = query("patch", fixture.west);
        args.addProperty("request", fixture.original.toString());
        args.addProperty("review", fixture.review.toString());
        args.add("nbt", namePatch(level, name));
        return args;
    }

    private BarrelBlockEntity barrel(ServerLevel level) {
        return (BarrelBlockEntity) level.getBlockEntity(fixture.west);
    }

    private CompoundTag saved(ServerLevel level) {
        return NbtCodec.save(barrel(level), level.registryAccess());
    }

    private void roundTrip(ServerLevel level) throws IOException {
        var data = saved(level);
        require(data.getString("CustomName").getBytes(StandardCharsets.UTF_8).length == MAX_STRING_BYTES,
                "The saved component did not exercise the exact binary NBT string boundary");
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(data, bytes);
        var decoded = NbtIo.readCompressed(new ByteArrayInputStream(bytes.toByteArray()),
                NbtAccounter.create(1024 * 1024));
        var barrel = new BarrelBlockEntity(fixture.west, barrel(level).getBlockState());
        NbtCodec.load(barrel, decoded, level.registryAccess());
        require(data.equals(NbtCodec.save(barrel, level.registryAccess())) && barrel.getCustomName() != null
                && boundary.equals(barrel.getCustomName().getString()),
                "Binary save and reload changed the boundary name");
    }

    private void cleanup(ServerLevel level) throws IOException {
        try {
            closeWork();
            if (fixture != null) {
                level.setBlockAndUpdate(fixture.west, Blocks.AIR.defaultBlockState());
                fixture = null;
            }
        } finally {
            restoreConfig();
        }
    }
}
