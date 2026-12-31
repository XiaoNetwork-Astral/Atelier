package me.bluefunny.atelier.test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.StreamSupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.moulberry.axiom.Axiom;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ConnectionShapeTest;
import me.bluefunny.atelier.server.ScratchLeaseTest;
import me.bluefunny.atelier.server.ScratchSpace;

final class NbtTest {
    private static final String DATA = """
            {"set":[{"path":["Items"],"value":"[{Slot:0b,id:'minecraft:stone',count:3}]"}]}
            """.strip();
    private static final String SIMULATE = "{\"op\":\"simulate\",\"block\":\"barrel\",\"nbt\":" + DATA + "}";
    private static final String PATCH = "{\"op\":\"patch\",\"at\":[3,170,2],\"nbt\":" + DATA + "}";
    private static final String BUILD = "{\"parts\":[{\"from\":[4,170,2],\"to\":[11,170,2],\"block\":\"barrel\",\"nbt\":"
            + DATA + "}]}";
    private static final String READ = "{\"op\":\"read\",\"at\":[3,170,2]}";
    private static final String LIVE = "{\"op\":\"read\",\"at\":[3,170,2],\"source\":\"world\"}";
    private static final String INSPECT = "{\"op\":\"inspect\",\"block\":\"barrel\"}";
    private static final BlockPos START = new BlockPos(3, 170, 2);
    private static final BlockPos END = new BlockPos(11, 170, 2);

    private static void require(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    static JsonObject settings(ClientGameTestContext ctx, boolean enable, boolean acknowledge) {
        var config = ScratchTest.admin(ctx, "get", null, null);
        var next = config.getAsJsonObject("limits");
        next.add("revision", config.get("revision"));
        next.addProperty("nbtEdit", enable);
        if (acknowledge) {
            next.addProperty("acceptNbtRisk", true);
        }

        return ScratchTest.admin(ctx, "save", null, next);
    }

    private static void verify(TestSingleplayerContext world, boolean changed) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (int x = 3; x <= 11; x++) {
                var pos = new BlockPos(x, 170, 2);
                if (!changed && x != 3) {
                    require(level.getBlockState(pos).isAir(), "Leaked proposal at " + pos);
                    continue;
                }

                var entity = level.getBlockEntity(pos);
                require(entity instanceof Container, "Barrel missing at " + pos);
                var item = ((Container) entity).getItem(0);
                require(changed
                        ? item.is(Items.STONE) && item.getCount() == 3
                        : item.isEmpty(), "Unexpected inventory at " + pos + " " + item);
            }
        });
    }

    private static void mode(ClientGameTestContext ctx, TestSingleplayerContext world, GameType mode) {
        world.getServer().runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            require(player.level() == server.overworld() && server.isSingleplayerOwner(player.getGameProfile()),
                    "Expected the integrated host in the working world");
            player.setGameMode(mode);
        });
        ctx.waitFor(c -> c.gameMode.getPlayerMode() == mode, 100);
    }

    private static JsonObject rejected(StdioClient mcp, String tool, String request) {
        var reply = mcp.raw(tool, request);
        require(reply.has("isError") && reply.get("isError").getAsBoolean(), reply);
        var error = StdioClient.read(reply, 0);
        require(!error.has("action"), error);
        return error;
    }

    private static void access(JsonObject response, String action, boolean allowed) {
        var access = response.getAsJsonObject("nbt").getAsJsonObject(action);
        require(access.get("allowed").getAsBoolean() == allowed, response);
        if (!allowed) {
            require(!access.getAsJsonArray("unmet").isEmpty() && !Values.required(access, "next").isBlank(), access);
        }
    }

    private static void sources(StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> contents, AtomicReference<TriState> edit,
            AtomicReference<TriState> config, AtomicReference<TriState> scratch) {
        var server = world.getServer();
        server.runOnServer(game -> item(game.overworld(), START, 7, new ItemStack(Items.DIAMOND, 5)));
        String simulateAt = PATCH.replace("\"patch\"", "\"simulate\"");
        try {
            var existing = mcp.call("nbt", LIVE);
            require(existing.get("snbt").getAsString().contains("diamond"), existing);
            edit.set(TriState.FALSE);
            var readOnly = mcp.call("nbt", INSPECT);
            access(readOnly, "readWorld", true);
            access(readOnly, "simulate", false);
            access(readOnly, "editDraft", false);
            require(mcp.call("nbt", LIVE).equals(existing), "Edit denial blocked or changed a live read");
            var editDenied = rejected(mcp, "nbt", PATCH);
            require(Values.required(editDenied, "error").contains("atelier.nbt.edit"), editDenied);
            edit.set(TriState.DEFAULT);

            contents.set(TriState.FALSE);
            config.set(TriState.FALSE);
            server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                    AxiomPermission.BUILD_SECTION));
            var template = mcp.call("nbt", INSPECT);
            require("defaults".equals(Values.required(template, "source"))
                    && !template.toString().contains("diamond"), template);
            access(template, "defaultTemplate", true);
            access(template, "readWorld", false);
            access(template, "simulate", true);
            access(template, "writeWorld", false);
            access(template, "configure", false);
            scratch.set(TriState.FALSE);
            var limits = mcp.call("scratch", "{\"op\":\"limits\"}");
            access(limits, "simulate", false);
            access(limits, "editDraft", false);
            require(limits.has("presets"), limits);
            scratch.set(TriState.DEFAULT);
            require(!rejected(mcp, "nbt", LIVE).toString().contains("diamond"), "Denied read disclosed inventory");
            require(!rejected(mcp, "nbt", simulateAt).toString().contains("diamond"),
                    "Denied live simulation disclosed inventory");
            var buildDenied = rejected(mcp, "nbt", PATCH);
            require(Values.required(buildDenied, "error").contains("Axiom build"), buildDenied);
            var sample = mcp.call("nbt", SIMULATE);
            require(sample.get("accepted").getAsBoolean() && sample.get("ticks").getAsInt() >= 100
                    && !sample.toString().contains("diamond"), sample);
            server.runOnServer(game -> {
                var diamond = item(game.overworld(), START, 7);
                require(diamond.is(Items.DIAMOND) && diamond.getCount() == 5
                        && item(game.overworld(), START, 0).isEmpty(), "Denied actions changed the real barrel");
            });
            server.runOnServer(game -> TestAccess.restore());
            contents.set(TriState.DEFAULT);
            config.set(TriState.DEFAULT);
            require(mcp.call("nbt", LIVE).equals(existing), "Restored read no longer matched its original contents");
            access(mcp.call("nbt", INSPECT), "writeWorld", true);
            fieldPages(mcp, world, contents);
        } finally {
            contents.set(TriState.DEFAULT);
            edit.set(TriState.DEFAULT);
            config.set(TriState.DEFAULT);
            scratch.set(TriState.DEFAULT);
            server.runOnServer(game -> {
                TestAccess.restore();
                item(game.overworld(), START, 7, ItemStack.EMPTY);
            });
            mcp.reread(START, START);
        }
    }

    private static JsonObject namePatch(String name) {
        var entry = new JsonObject();
        var path = new JsonArray();
        path.add("CustomName");
        entry.add("path", path);
        entry.addProperty("value", "'" + name + "'");
        var set = new JsonArray();
        set.add(entry);
        var patch = new JsonObject();
        patch.add("set", set);
        return patch;
    }

    private static void longTransport(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> contents) {
        DesignTest.release(ctx, mcp);
        DesignTest.reclaim(ctx, mcp);
        var mark = new HistoryProbe(ctx);
        var before = mcp.call("nbt", LIVE);
        String name = "箱".repeat(21_845);
        var request = new JsonObject();
        request.addProperty("op", "patch");
        request.add("at", Values.point(START));
        request.add("nbt", namePatch(name));
        var invalid = request.deepCopy();
        invalid.getAsJsonObject("nbt").getAsJsonArray("set").get(0).getAsJsonObject()
                .addProperty("value", "'" + name + "' trailing");
        var failure = rejected(mcp, "nbt", invalid.toString());
        require(Values.required(failure, "error").contains("Invalid SNBT"), failure);
        invalid.add("nbt", namePatch("箱".repeat(22_000)));
        var tooLong = rejected(mcp, "nbt", invalid.toString());
        require(Values.required(tooLong, "error").contains("65535-byte"), tooLong);
        require(mcp.call("nbt", LIVE).equals(before), "Rejected long patch changed the live barrel");
        require(!ctx.computeOnClient(c -> AtelierClient.session().design().hasDraft()),
                "Rejected first edit left a pending design");

        var result = mcp.call("nbt", request.toString());
        require("preview".equals(Values.required(result, "phase")) && mcp.call("nbt", LIVE).equals(before), result);
        DesignTest.approve(ctx, mcp);
        complete(mcp, result);
        world.getServer().runOnServer(server -> {
            var barrel = (BarrelBlockEntity) server.overworld().getBlockEntity(START);
            require(barrel.getCustomName() != null && name.equals(barrel.getCustomName().getString()),
                    "A fragmented patch did not place the exact long name");
            try {
                var saved = barrel.saveWithoutMetadata(server.registryAccess());
                var output = new ByteArrayOutputStream();
                NbtIo.writeCompressed(saved, output);
                var decoded = NbtIo.readCompressed(new ByteArrayInputStream(output.toByteArray()),
                        NbtAccounter.create(1024 * 1024));
                var restored = new BarrelBlockEntity(START, barrel.getBlockState());
                loadBarrel(server.overworld(), restored, decoded);
                require(saved.equals(restored.saveWithoutMetadata(server.registryAccess()))
                        && restored.getCustomName() != null && name.equals(restored.getCustomName().getString()),
                        "Binary save and reload changed the boundary name");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
        mark.rewind(1);
        DesignTest.reclaim(ctx, mcp);
        require(mcp.call("nbt", LIVE).equals(before), "Rewind did not restore the long-patch baseline");
        completeFieldPages(ctx, mcp, world, contents, name);
    }

    private static void loadBarrel(ServerLevel level, BarrelBlockEntity barrel, CompoundTag tag) {
        var problems = new ProblemReporter.Collector();
        barrel.loadWithComponents(TagValueInput.create(problems, level.registryAccess(), tag));
        require(problems.isEmpty(), "Barrel fixture failed to load");
    }

    private static CompoundTag putName(TestSingleplayerContext world, String name) {
        return world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var barrel = (BarrelBlockEntity) level.getBlockEntity(START);
            var before = barrel.saveWithoutMetadata(server.registryAccess());
            var changed = before.copy();
            changed.putString("CustomName", name);
            loadBarrel(level, barrel, changed);
            barrel.setChanged();
            require(barrel.getCustomName() != null && name.equals(barrel.getCustomName().getString()),
                    "Barrel fixture did not retain the name");
            return before;
        });
    }

    private static void restoreContents(TestSingleplayerContext world, CompoundTag before) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            var barrel = (BarrelBlockEntity) level.getBlockEntity(START);
            loadBarrel(level, barrel, before);
            barrel.setChanged();
        });
    }

    private static JsonObject nextNbtPage(JsonObject request, JsonObject page) {
        var next = request.deepCopy();
        next.add("offset", page.get("nextOffset"));
        next.add("snapshot", page.get("snapshot"));
        return next;
    }

    private static void remainsWorldChanged(StdioClient mcp) {
        var error = rejected(mcp, "nbt", PATCH);
        require("world_changed".equals(Values.required(error, "code"))
                && error.getAsJsonArray("changes").contains(Values.point(START)), error);
    }

    private static void completeFieldPages(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> contents, String name) {
        var saved = putName(world, name);
        try {
            remainsWorldChanged(mcp);
            var request = JsonParser.parseString(LIVE).getAsJsonObject();
            request.addProperty("limit", 1);
            var page = mcp.call("nbt", request.toString());
            require(page.has("snapshot") && !page.has("readComplete"), page);
            var next = nextNbtPage(request, page);
            var skipped = next.deepCopy();
            skipped.addProperty("offset", next.get("offset").getAsInt() + 1);
            rejected(mcp, "nbt", skipped.toString());
            skipped.remove("snapshot");
            rejected(mcp, "nbt", skipped.toString());
            var diff = next.deepCopy();
            diff.addProperty("op", "diff");
            diff.add("other", Values.point(START));
            rejected(mcp, "nbt", diff.toString());

            var local = request.deepCopy();
            local.add("path", JsonParser.parseString("[\"CustomName\"]"));
            var localPage = mcp.call("nbt", local.toString());
            while (localPage.has("nextOffset")) {
                localPage = mcp.call("nbt", nextNbtPage(local, localPage).toString());
            }
            require(!localPage.has("readComplete"), localPage);
            remainsWorldChanged(mcp);

            contents.set(TriState.FALSE);
            try {
                var revoked = rejected(mcp, "nbt", next.toString());
                require(!revoked.has("nbtFields"), revoked);
            } finally {
                contents.set(TriState.DEFAULT);
            }
            rejected(mcp, "nbt", next.toString());
            remainsWorldChanged(mcp);

            page = mcp.call("nbt", request.toString());
            for (int i = 0; i < 32 && page.has("nextOffset"); i++) {
                require(!page.has("readComplete"), page);
                page = mcp.call("nbt", nextNbtPage(request, page).toString());
            }
            require(Values.flag(page, "readComplete", false) && !page.has("snapshot"), page);
            var proposal = mcp.call("nbt", PATCH);
            require("preview".equals(Values.required(proposal, "phase")), proposal);
            DesignTest.approve(ctx, mcp);
            require(complete(mcp, proposal).get("changed").getAsInt() == 1, proposal);
            world.getServer().runOnServer(server -> require(item(server.overworld(), START, 0).is(Items.STONE),
                    "Completed paged read did not permit the inventory write"));
            HistoryProbe.awaitVerified(ctx);
        } finally {
            restoreContents(world, saved);
            mcp.call("nbt", LIVE);
        }
    }

    private static void boundedSimulation(StdioClient mcp, TestSingleplayerContext world) {
        var saved = putName(world, "\\".repeat(18_000));
        try {
            var request = PATCH.replace("\"patch\"", "\"simulate\"");
            var accepted = mcp.call("nbt", request);
            require(Values.flag(accepted, "accepted", false) && Values.flag(accepted, "stable", false)
                    && Values.flag(accepted, "retained", false) && accepted.get("reloadedAfterTicks").getAsInt() == 100
                    && "complete".equals(Values.required(accepted, "phase"))
                    && accepted.getAsJsonObject("runtimeChanges").has("changed"), accepted);
            for (String field : List.of("input", "decoded", "reloaded")) {
                require(!accepted.has(field) && accepted.has(field + "Preview")
                        && accepted.get(field + "Characters").getAsInt() > 30000, accepted);
            }
            require(accepted.toString().length() < 200000, "Unbounded simulation reply");
            var rejected = mcp.call("nbt", request.replace("Items", "NotAField"));
            require(!Values.flag(rejected, "accepted", true) && "decode".equals(Values.required(rejected, "phase"))
                    && rejected.getAsJsonObject("decodeChanges").getAsJsonArray("lost")
                            .contains(JsonParser.parseString("[\"NotAField\"]"))
                    && rejected.toString().length() < 200000, rejected);
        } finally {
            restoreContents(world, saved);
            mcp.call("nbt", LIVE);
        }
    }

    private static void stoppedReads(ClientGameTestContext ctx, TestSingleplayerContext world, StdioClient mcp) {
        var cold = new BlockPos(1039, START.getY(), 1024);
        var server = world.getServer();
        server.runOnServer(game -> require(game.overworld().getChunkSource().getChunkNow(
                cold.getX() >> 4, cold.getZ() >> 4) == null, "Expected a cold chunk"));
        ctx.runOnClient(c -> AtelierClient.session().interrupt());
        require(Values.flag(mcp.call("context", "{}"), "constructionPaused", false), "Session did not stop");
        require(Values.flag(mcp.call("nbt", LIVE), "readComplete", false), "Stopped read of loaded data failed");
        String diff = "{\"op\":\"diff\",\"at\":[3,170,2],\"other\":";
        require(Values.flag(mcp.call("nbt", diff + Values.point(START) + "}"), "same", false),
                "Stopped diff of loaded data failed");
        for (String request : List.of(LIVE.replace("[3,170,2]", Values.point(cold).toString()),
                diff + Values.point(cold) + "}")) {
            var unavailable = rejected(mcp, "nbt", request);
            require(Values.required(unavailable, "error").contains("does not load chunks"), unavailable);
        }
        ctx.waitTicks(4);
        server.runOnServer(game -> require(game.overworld().getChunkSource().getChunkNow(
                cold.getX() >> 4, cold.getZ() >> 4) == null, "Stopped NBT diagnosis loaded a missing chunk"));
        ctx.runOnClient(c -> require(AtelierClient.session().send("Continue the NBT fixture"), "Resume failed"));
        require(!Values.flag(mcp.call("context", "{}"), "constructionPaused", true), "Session remained stopped");
        require(Values.flag(mcp.call("nbt", LIVE), "readComplete", false), "Ordinary NBT read did not recover");
    }

    private static JsonObject part(BlockPos pos, String block, JsonObject nbt) {
        var part = new JsonObject();
        part.add("from", Values.point(pos));
        part.addProperty("block", block);
        if (nbt != null) {
            part.add("nbt", nbt);
        }

        return part;
    }

    private static void grouped(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> edit) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        var start = new BlockPos(2, 176, 2);
        var ordinary = start.east(18);
        var filtered = start.east(19);
        var unchanged = start.east(20);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (int i = 0; i < 20; i++) {
                require(level.isEmptyBlock(start.east(i)), "Unexpected block at " + start.east(i));
            }

            level.setBlockAndUpdate(unchanged, Blocks.BARREL.defaultBlockState());
            item(level, unchanged, 0, new ItemStack(Items.STONE, 3));
        });
        DesignTest.claimArea(ctx, mcp, start, unchanged);
        var parts = new JsonArray();
        var build = new JsonObject();
        build.add("parts", parts);
        parts.add(part(ordinary, "barrel", namePatch("Superseded")));
        parts.add(part(ordinary, "stone", null));
        var masked = part(filtered, "barrel", namePatch("Filtered"));
        masked.addProperty("only", "dirt");
        parts.add(masked);
        parts.add(part(unchanged, "barrel", JsonParser.parseString(DATA).getAsJsonObject()));

        edit.set(TriState.FALSE);
        try {
            var preview = mcp.call("build", build.toString());
            require("preview".equals(Values.required(preview, "phase")) && preview.get("planned").getAsInt() == 1
                    && (!preview.has("feedback") || !preview.getAsJsonObject("feedback").has("nbtTrial")), preview);
            world.getServer().runOnServer(server -> require(server.overworld().isEmptyBlock(ordinary),
                    "An ineffective NBT part bypassed preview"));
            DesignTest.approve(ctx, mcp);
            complete(mcp, preview);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                require(level.getBlockState(ordinary).is(Blocks.STONE) && level.isEmptyBlock(filtered)
                        && item(level, unchanged, 0).getCount() == 3, "Ineffective parts changed live cells");
            });
        } finally {
            edit.set(TriState.DEFAULT);
        }

        HistoryProbe.awaitVerified(ctx);
        DesignTest.reclaim(ctx, mcp);
        var group = new JsonArray();
        build.add("parts", group);
        for (int i = 0; i < 18; i++) {
            group.add(part(start.east(i), "furnace", namePatch("Configuration " + (i % 17))));
        }

        var bad = build.deepCopy();
        bad.getAsJsonArray("parts").get(16).getAsJsonObject().getAsJsonObject("nbt")
                .getAsJsonArray("set").get(0).getAsJsonObject().getAsJsonArray("path")
                .set(0, new JsonPrimitive("NotAField"));
        var rejected = rejected(mcp, "build", bad.toString());
        require(Values.required(rejected, "error").contains("NBT sample"), rejected);
        require(!ctx.computeOnClient(c -> AtelierClient.session().design().hasDraft()),
                "A rejected configuration published a partial design");
        world.getServer().runOnServer(server -> assertEmptyRun(server.overworld(), start, 18));

        mode(ctx, world, GameType.SPECTATOR);
        try {
            var preview = mcp.call("build", build.toString());
            var trial = preview.getAsJsonObject("feedback").getAsJsonObject("nbtTrial");
            require("preview".equals(Values.required(preview, "phase")) && preview.get("planned").getAsInt() == 18
                    && trial.get("accepted").getAsBoolean() && trial.get("samples").getAsInt() == 17
                    && trial.get("groups").getAsInt() == 2 && trial.get("ticks").getAsInt() == 100
                    && trial.get("reloadedAfterTicks").getAsInt() == 100
                    && trial.get("tickerCalls").getAsInt() == 17 * 100, preview);
            world.getServer().runOnServer(server -> assertEmptyRun(server.overworld(), start, 18));
            DesignTest.approve(ctx, mcp);
            var done = complete(mcp, preview);
            require(done.get("changed").getAsInt() == 18 && done.get("unconfirmed").getAsInt() == 0, done);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                for (int i = 0; i < 18; i++) {
                    var furnace = (FurnaceBlockEntity) level.getBlockEntity(start.east(i));
                    require(furnace != null && furnace.getCustomName() != null
                            && ("Configuration " + (i % 17)).equals(furnace.getCustomName().getString()),
                            "Wrong final NBT at " + start.east(i));
                }
            });
        } finally {
            mode(ctx, world, GameType.CREATIVE);
        }
    }

    private static void fieldPages(StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> contents) {
        var request = JsonParser.parseString(LIVE).getAsJsonObject();
        var path = new JsonArray();
        path.add("Items");
        path.add("0");
        request.add("path", path);
        request.addProperty("limit", 1);
        var first = mcp.call("nbt", request.toString());
        var firstField = first.getAsJsonArray("nbtFields");
        require(firstField.size() == 1 && first.get("partial").getAsBoolean() && !first.has("snbt"), first);
        require(first.get("nextOffset").getAsInt() == 1 && first.has("snapshot"), first);
        var next = request.deepCopy();
        next.add("offset", first.get("nextOffset"));
        next.add("snapshot", first.get("snapshot"));
        var second = mcp.call("nbt", next.toString());
        var fields = second.getAsJsonArray("nbtFields");
        require(fields.size() == 1 && !fields.get(0).equals(firstField.get(0)), second);

        contents.set(TriState.FALSE);
        try {
            require(!rejected(mcp, "nbt", next.toString()).has("nbtFields"), "Revoked cursor read disclosed data");
        } finally {
            contents.set(TriState.DEFAULT);
        }
        var refreshed = mcp.call("nbt", request.toString());
        next.add("offset", refreshed.get("nextOffset"));
        next.add("snapshot", refreshed.get("snapshot"));
        world.getServer().runOnServer(server -> item(server.overworld(), START, 7, new ItemStack(Items.DIAMOND, 6)));
        var stale = rejected(mcp, "nbt", next.toString());
        require(Values.required(stale, "error").contains("start again at offset 0") && !stale.has("nbtFields"), stale);

        path.add("id");
        var id = mcp.call("nbt", request.toString()).getAsJsonArray("nbtFields");
        require(id.size() == 1 && id.get(0).getAsJsonObject().getAsJsonArray("path").equals(path)
                && id.get(0).getAsJsonObject().get("value").getAsString().contains("minecraft:diamond"), id);
    }

    private static void assertEmptyRun(ServerLevel level, BlockPos start, int count) {
        for (int i = 0; i < count; i++) {
            var pos = start.east(i);
            require(level.isEmptyBlock(pos) && level.getBlockEntity(pos) == null, "Unexpected write at " + pos);
        }
    }

    private static void rotateAndName(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        world.getServer().runOnServer(server -> {
            var barrel = (Container) server.overworld().getBlockEntity(START);
            barrel.setItem(7, new ItemStack(Items.DIAMOND, 5));
        });
        DesignTest.reclaim(ctx, mcp);
        var marker = new HistoryProbe(ctx);
        String live = READ.replace("}", ",\"source\":\"world\"}");
        mcp.reread(START, START);
        var original = mcp.call("nbt", live);
        require(original.get("snbt").getAsString().contains("diamond"), original);
        mcp.call("build", """
                {"parts":[{"from":[3,170,2],"block":"barrel[facing=east]"}]}
                """);
        var turned = mcp.call("nbt", READ);
        require(turned.get("block").getAsString().contains("facing=east")
                && turned.get("snbt").equals(original.get("snbt")), turned);
        String request = """
                {"op":"patch","at":[3,170,2],"nbt":{"set":[{"path":["CustomName"],"value":"'Cargo'"}]}}
                """;
        var trial = mcp.call("nbt", request.replace("patch", "simulate"));
        require(trial.get("accepted").getAsBoolean() && trial.get("ticks").getAsInt() == 100
                && trial.get("reloaded").getAsString().contains("diamond"), trial);
        var edit = mcp.call("nbt", request);
        var staged = mcp.call("nbt", READ);
        require(staged.get("snbt").getAsString().contains("Cargo")
                && staged.get("snbt").getAsString().contains("diamond"), "Lost barrel contents: " + staged);
        require(mcp.call("nbt", live).equals(original), "World changed before review");
        DesignTest.approve(ctx, mcp);
        complete(mcp, edit);
        world.getServer().runOnServer(server -> {
            var barrel = (Container) server.overworld().getBlockEntity(START);
            var item = barrel.getItem(7);
            require(item.is(Items.DIAMOND) && item.getCount() == 5, item);
        });

        var placed = mcp.call("nbt", live);
        require(placed.get("snbt").equals(staged.get("snbt")) && placed.get("block").equals(turned.get("block")),
                placed);
        marker.rewind(1);
        require(mcp.call("nbt", live).equals(original), "Rewind lost the original barrel");
        System.out.println(
                "Atelier NBT: rotation, name patch, trial, review, placement and rewind kept all five diamonds");
    }

    private static JsonObject complete(StdioClient mcp, JsonObject receipt) {
        require(receipt.has("action"), receipt);
        var done = mcp.call("action", "{\"op\":\"wait\",\"action\":" + receipt.get("action") + "}");
        require("complete".equals(done.get("phase").getAsString()) && done.get("skipped").getAsInt() == 0, done);
        return done;
    }

    private static void biomeAndRedo(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> permission) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        var from = new BlockPos(12, 168, 4);
        var to = from.offset(3, 3, 3);
        DesignTest.claimArea(ctx, mcp, from, to);
        var server = world.getServer();
        var initial = server.computeOnServer(s -> s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow());
        String biome = initial == Biomes.DESERT ? "forest" : "desert";
        String change = """
                {"op":"set_biome","from":[12,168,4],"to":[15,171,7],"config":{"biome":"%s"}}
                """.formatted(biome);
        mcp.call("build",
                """
                        {"parts":[{"from":[12,168,4],"block":"barrel","nbt":{"set":[{"path":["CustomName"],"value":"'Cargo'"}]}}]}
                        """);
        var turn = mcp.call("build", """
                {"parts":[{"from":[12,168,4],"block":"barrel[facing=south]"}]}
                """);
        require(turn.getAsJsonObject("feedback").getAsJsonObject("nbtTrial").get("ticks").getAsInt() == 100, turn);
        var merged = mcp.call("axiom_edit", change);
        var draft = mcp.call("nbt", READ.replace("3,170,2", "12,168,4"));
        require(draft.get("snbt").getAsString().contains("Cargo")
                && draft.get("block").getAsString().contains("facing=south"), draft);
        DesignTest.approve(ctx, mcp);
        complete(mcp, merged);
        HistoryProbe.awaitVerified(ctx);
        server.runOnServer(s -> {
            var level = s.overworld();
            require(level.getBlockEntity(from).saveWithoutMetadata(s.registryAccess()).toString().contains("Cargo"),
                    "Merged edit lost its NBT");
            require(level.getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow().location().getPath().equals(biome),
                    "Biome did not change");
        });

        String action = ",\"action\":" + merged.get("action") + "}";
        String undo = "{\"op\":\"undo\"" + action;
        String redo = "{\"op\":\"redo\"" + action;
        complete(mcp, HistoryProbe.playerAction(ctx, undo));
        HistoryProbe.awaitVerified(ctx);
        permission.set(TriState.FALSE);
        try {
            var denied = HistoryProbe.playerAction(ctx, redo);
            require(denied.has("error") && !denied.has("action") && denied.toString().contains("NBT"), denied);
            server.runOnServer(s -> require(s.overworld().getBlockState(from).isAir()
                    && s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow() == initial,
                    "Revoked NBT edit was replayed"));
        } finally {
            permission.set(TriState.DEFAULT);
        }

        complete(mcp, HistoryProbe.playerAction(ctx, redo));
        HistoryProbe.awaitVerified(ctx);
        complete(mcp, HistoryProbe.playerAction(ctx, undo));
        HistoryProbe.awaitVerified(ctx);
        permission.set(TriState.FALSE);
        try {
            DesignTest.release(ctx, mcp);
            DesignTest.reclaim(ctx, mcp);
            mcp.reread(from, to);
            var plain = mcp.call("axiom_edit", change);
            DesignTest.approve(ctx, mcp);
            complete(mcp, plain);
            server.runOnServer(s -> require(s.overworld().getBlockState(from).isAir()
                    && s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow().location().getPath()
                            .equals(biome),
                    "Unrelated biome editing was blocked"));
        } finally {
            permission.set(TriState.DEFAULT);
        }

        System.out.println(
                "Atelier NBT: rotated staged data resampled, biome merge retained redo permission, plain biome unaffected");
    }

    private static void importedBarrels(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> contents, AtomicReference<TriState> edit) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        var source = new BlockPos(4, 175, 8);
        var at = new BlockPos(12, 172, 8);
        var end = at.offset(3, 3, 3);
        var initial = world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var barrel = Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, Direction.NORTH);
            for (int x = 0; x < 3; x++) {
                level.setBlock(source.east(x), barrel, 2);
            }
            item(level, source, 0, new ItemStack(Items.DIAMOND, 4));
            item(level, source.east(2), 0, new ItemStack(Items.EMERALD, 2));
            level.setBlock(at.east(), barrel, 2);
            level.setBlock(at.east(2), barrel, 2);
            item(level, at.east(), 0, new ItemStack(Items.APPLE, 5));
            item(level, at.east(2), 0, new ItemStack(Items.EMERALD, 2));
            require(level.isEmptyBlock(at), "Import test requires air at the first destination");
            return level.getNoiseBiome(3, 43, 2).unwrapKey().orElseThrow();
        });
        DesignTest.claimArea(ctx, mcp, at, end);
        var marker = new HistoryProbe(ctx);
        String name = "atelier_nbt_" + UUID.randomUUID();
        var file = ctx.computeOnClient(client -> Axiom.getInstance().getBlueprintDirectory().resolve(name + ".bp"));
        try {
            mcp.call("structure", """
                    {"op":"export","name":"%s","from":%s,"to":%s,"options":{"contents":true}}
                    """.formatted(name, Values.point(source), Values.point(source.east(2))));
            mcp.call("structure", """
                    {"op":"import","name":"%s","at":%s,"options":{"contents":true}}
                    """.formatted(name, Values.point(at)));
            var biome = initial == Biomes.DESERT ? Biomes.FOREST : Biomes.DESERT;
            mcp.call("axiom_edit", """
                    {"op":"set_biome","from":%s,"to":%s,"config":{"biome":"%s"}}
                    """.formatted(Values.point(at), Values.point(end), biome.location()));
            JsonObject turned;
            edit.set(TriState.FALSE);
            try {
                turned = mcp.call("build", """
                        {"parts":[{"from":%s,"to":%s,"block":"barrel[facing=east]"}]}
                        """.formatted(Values.point(at), Values.point(at.east(2))));
            } finally {
                edit.set(TriState.DEFAULT);
            }
            var supplied = read(mcp, at);
            var empty = read(mcp, at.east());
            var inPlace = read(mcp, at.east(2));
            require(supplied.get("snbt").getAsString().contains("diamond")
                    && !empty.get("snbt").getAsString().contains("apple")
                    && inPlace.get("snbt").getAsString().contains("emerald"), List.of(supplied, empty, inPlace));

            contents.set(TriState.FALSE);
            try {
                var deniedRead = mcp.raw("nbt", "{\"op\":\"read\",\"at\":" + Values.point(at) + "}");
                var deniedTrial = mcp.raw("nbt", """
                        {"op":"simulate","at":%s,"nbt":{"set":[{"path":["CustomName"],"value":"'Restricted'"}]}}
                        """.formatted(Values.point(at)));
                for (var denied : List.of(deniedRead, deniedTrial)) {
                    require(denied.has("isError") && !denied.toString().contains("diamond"), denied);
                }
                require(mcp.raw("action", "{\"op\":\"present\"}").has("isError"),
                        "Inherited import contents permission was not rechecked");
                world.getServer().runOnServer(server -> {
                    var level = server.overworld();
                    require(level.isEmptyBlock(at) && item(level, at.east(), 0).is(Items.APPLE)
                            && level.getNoiseBiome(3, 43, 2).unwrapKey().orElseThrow() == initial,
                            "Denied import changed its destination");
                });
            } finally {
                contents.set(TriState.DEFAULT);
            }

            require(read(mcp, at).get("snbt").getAsString().contains("diamond"),
                    "Same design lost its imported contents after permissions recovered");
            DesignTest.approve(ctx, mcp);
            complete(mcp, turned);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                for (int x = 0; x < 3; x++) {
                    var pos = at.east(x);
                    require(level.getBlockState(pos).getValue(BarrelBlock.FACING) == Direction.EAST,
                            "Wrong imported facing at " + pos);
                }
                var diamond = item(level, at, 0);
                var emerald = item(level, at.east(2), 0);
                require(diamond.is(Items.DIAMOND) && diamond.getCount() == 4
                        && item(level, at.east(), 0).isEmpty() && emerald.is(Items.EMERALD)
                        && emerald.getCount() == 2
                        && level.getNoiseBiome(3, 43, 2).unwrapKey().orElseThrow() == biome,
                        "Staged import or biome lost data at dispatch");
            });
            marker.rewind(64);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var apple = item(level, at.east(), 0);
                var emerald = item(level, at.east(2), 0);
                require(level.isEmptyBlock(at) && apple.is(Items.APPLE) && apple.getCount() == 5
                        && emerald.is(Items.EMERALD) && emerald.getCount() == 2
                        && level.getBlockState(at.east(2)).getValue(BarrelBlock.FACING) == Direction.NORTH
                        && level.getNoiseBiome(3, 43, 2).unwrapKey().orElseThrow() == initial,
                        "Rewind did not restore the original import baseline");
            });
        } finally {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
    }

    private static JsonObject read(StdioClient mcp, BlockPos pos) {
        return mcp.call("nbt", "{\"op\":\"read\",\"at\":" + Values.point(pos) + "}");
    }

    private static ItemStack item(ServerLevel level, BlockPos pos, int slot) {
        return ((Container) level.getBlockEntity(pos)).getItem(slot);
    }

    private static void item(ServerLevel level, BlockPos pos, int slot, ItemStack item) {
        ((Container) level.getBlockEntity(pos)).setItem(slot, item);
    }

    private static void linkedChests(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        var left = new BlockPos(15, 178, 4);
        var right = left.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var leftState = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var rightState = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            level.setBlock(left, leftState, flags);
            level.setBlock(right, rightState, flags);
            item(level, left, 0, new ItemStack(Items.DIAMOND, 4));
            item(level, right, 0, new ItemStack(Items.GOLD_INGOT, 7));
        });
        DesignTest.claimArea(ctx, mcp, left, left);
        var patch = PATCH.replace("[3,170,2]", Values.point(left).toString());
        require(mcp.raw("nbt", patch).has("isError"), "An unclaimed chest half was used");
        verifyChests(world, left, Items.DIAMOND, 4, Items.GOLD_INGOT, 7);
        DesignTest.release(ctx, mcp);
        DesignTest.claimArea(ctx, mcp, left, right);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            item(level, right, 0, ItemStack.EMPTY);
            level.setBlock(right, Blocks.AIR.defaultBlockState(), flags);
            require(level.getBlockState(left) == leftState, "Fixture must leave a chest with a missing half");
        });
        require(mcp.raw("nbt", patch).has("isError"), "A missing chest half was used");
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            var unchanged = item(level, left, 0);
            require(unchanged.is(Items.DIAMOND) && unchanged.getCount() == 4, unchanged);
            level.setBlock(right, rightState, flags);
            item(level, right, 0, new ItemStack(Items.GOLD_INGOT, 7));
        });
        mcp.call("nbt", patch);
        require(read(mcp, right).get("source").getAsString().equals("world"),
                "Companion observation was incorrectly projected as a write");

        world.getServer().runOnServer(server -> item(server.overworld(), right, 0, new ItemStack(Items.GOLD_INGOT, 8)));
        var rejected = StdioClient.read(mcp.raw("action", "{\"op\":\"present\"}"), 0);
        require(rejected.has("code") && rejected.get("code").getAsString().equals("world_changed")
                && rejected.getAsJsonArray("changes").contains(Values.point(right)), rejected);
        verifyChests(world, left, Items.DIAMOND, 4, Items.GOLD_INGOT, 8);
        ctx.runOnClient(client -> AtelierClient.session().design().discard());
        ctx.waitFor(client -> !AtelierClient.session().design().hasDraft(), 100);
        require(ctx.computeOnClient(c -> !AtelierClient.session().anchors().hasLocks()),
                "Discarded proposal still holds the two chests");
        DesignTest.reclaim(ctx, mcp);
        mcp.reread(left, right);
        var marker = new HistoryProbe(ctx);
        var first = mcp.call("nbt", patch);
        require(first.get("planned").getAsInt() == 1, first);
        DesignTest.approve(ctx, mcp);
        var done = complete(mcp, first);
        require(done.get("planned").getAsInt() == 1 && done.get("processed").getAsInt() == 1
                && done.get("changed").getAsInt() == 1 && done.get("unconfirmed").getAsInt() == 0, done);
        verifyChests(world, left, Items.STONE, 3, Items.GOLD_INGOT, 8);
        marker.rewind(1);
        verifyChests(world, left, Items.DIAMOND, 4, Items.GOLD_INGOT, 8);

        DesignTest.release(ctx, mcp);
        DesignTest.reclaim(ctx, mcp);
        mcp.reread(left, right);
        var west = mcp.call("nbt", patch);
        var copper = PATCH.replace("[3,170,2]", Values.point(right).toString())
                .replace("minecraft:stone", "minecraft:copper_ingot");
        var stale = StdioClient.read(mcp.raw("nbt", copper), 0);
        require(stale.has("code") && "world_changed".equals(stale.get("code").getAsString())
                && !stale.has("action") && stale.get("total").getAsInt() == 1
                && stale.getAsJsonArray("changes").contains(Values.point(right)), stale);
        verifyChests(world, left, Items.DIAMOND, 4, Items.GOLD_INGOT, 8);
        var inventory = read(mcp, right);
        require("world".equals(inventory.get("source").getAsString())
                && inventory.get("snbt").getAsString().contains("gold_ingot"), inventory);
        var east = mcp.call("nbt", copper);
        DesignTest.approve(ctx, mcp);
        var westDone = complete(mcp, west);
        var eastDone = complete(mcp, east);
        require(westDone.get("changed").getAsInt() == 1 && eastDone.get("changed").getAsInt() == 1,
                List.of(westDone, eastDone));
        verifyChests(world, left, Items.STONE, 3, Items.COPPER_INGOT, 3);
    }

    private static void verifyChests(TestSingleplayerContext world, BlockPos left, Item west, int westCount,
            Item east, int eastCount) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            var leftItem = item(level, left, 0);
            var rightItem = item(level, left.east(), 0);
            require(leftItem.is(west) && leftItem.getCount() == westCount
                    && rightItem.is(east) && rightItem.getCount() == eastCount,
                    "Unexpected chest inventories: " + leftItem + ", " + rightItem);
        });
    }

    private static void sparseDraft(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            int height) {
        for (var invalid : List.of("", ",\"chunks\":[0,1]", ",\"chunks\":[-1,1]", ",\"chunks\":[1,1.5]",
                ",\"chunks\":[1,1,1]", ",\"chunks\":[2147483647,1]", ",\"chunks\":[1,1],\"preset\":\"small\"")) {
            var args = JsonParser.parseString("{\"op\":\"allocate\"" + invalid + "}").getAsJsonObject();
            var reply = mcp.rejectedArguments("scratch", args);
            require(Values.flag(reply, "isError", false),
                    "Accepted an invalid chunk allocation: " + args + " / " + reply);
        }

        var huge = mcp.call("scratch", "{\"op\":\"allocate\",\"preset\":\"1024\"}");
        var corner = new BlockPos(1023, height - 1, 1023);
        require(BlockPos.ZERO.equals(Values.point(huge, "from")) && corner.equals(Values.point(huge, "to")), huge);
        String key = "{\"lease\":" + huge.get("lease") + ",";
        try {
            var write = key + "\"op\":\"write\",\"parts\":[{\"from\":%s,\"block\":\"glass\"}]}";
            require(mcp.raw("scratch", write.formatted(Values.point(corner.above()))).has("isError"),
                    "Accepted a block above the full-height draft");
            contextWait(ctx);
            mcp.call("scratch", write.formatted(Values.point(corner)));
            contextWait(ctx);
            var run = mcp.call("scratch", key + "\"op\":\"run\",\"ticks\":2}");
            require(run.get("resultReady").getAsBoolean(), run);

            var blocks = mcp.call("scratch", key + "\"op\":\"read\"}").getAsJsonArray("blocks");
            require(blocks.size() == 1 && blocks.get(0).getAsString().equals(corner.toShortString()
                    + " minecraft:glass"), blocks);
            var entries = ScratchTest.admin(ctx, "list", null, null).getAsJsonArray("entries");
            var entry = entries.asList().stream().map(item -> item.getAsJsonObject())
                    .filter(draft -> huge.get("lease").equals(draft.get("lease"))).findFirst().orElseThrow();
            var display = Values.box(entry);
            int centerX = (display.min().getX() + 512) >> 4;
            int centerZ = (-display.max().getZ() - 1 + 512) >> 4;
            world.getServer().runOnServer(server -> {
                var levels = StreamSupport.stream(server.getAllLevels().spliterator(), false)
                        .filter(ScratchSpace::temporary).toList();
                require(levels.size() == 1, "Expected one private level: " + levels);
                require(levels.getFirst().getChunkSource().getChunkNow(centerX, centerZ) == null,
                        "An untouched interior chunk of the sparse draft was loaded");
            });
        } finally {
            mcp.call("scratch", key + "\"op\":\"release\"}");
        }
        System.out.println("Atelier NBT: private sparse 1024-wide scratch, exact bounds and distant corner passed");
    }

    private static void contextWait(ClientGameTestContext ctx) {
        ctx.waitTicks(3);
    }

    private static void failureCases(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> edit) {
        var hook = new AtomicReference<Consumer<ServerLevel>>();
        var location = new BlockPos(2, 64, 2);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (hook.get() == null) {
                return;
            }

            for (var level : server.getAllLevels()) {
                if (!ScratchSpace.temporary(level) || level.getChunkSource().getChunkNow(0, 0) == null ||
                        !level.getBlockState(location).is(Blocks.BARREL)) {
                    continue;
                }

                var test = hook.getAndSet(null);
                if (test != null) {
                    test.accept(level);
                }
                break;
            }
        });
        hook.set(level -> edit.set(TriState.FALSE));

        try {
            var revoked = mcp.raw("nbt", SIMULATE);
            var response = revoked.toString();
            require(hook.get() == null && revoked.has("isError") && !response.contains("decoded")
                    && !response.contains("minecraft:stone"), revoked);
        } finally {
            edit.set(TriState.DEFAULT);
        }

        var key = new AtomicReference<ResourceKey<Level>>();
        scheduledUpdates(mcp, world, hook, location);

        hook.set(level -> {
            key.set(level.dimension());
            var bad = new BarrelBlockEntity(location,
                    level.getBlockState(location)) {
                @Override
                protected void saveAdditional(ValueOutput output) {
                    throw new IllegalStateException("fixture-secret-not-for-the-user");
                }
            };

            level.setBlockEntity(bad);
        });
        var failure = mcp.raw("nbt", SIMULATE);
        var detail = failure.toString();
        require(key.get() != null && failure.has("isError") && detail.contains("scratch_reset")
                && !detail.contains("fixture-secret"), failure);
        ctx.waitTicks(4);
        world.getServer()
                .runOnServer(server -> require(server.getLevel(key.get()) == null, "Failed scratch level not retired"));
        verify(world, false);
        System.out.println(
                "Atelier NBT: mid-trial permission revocation and block entity serialization fault contained, faulty level removed");
    }

    private static void scheduledUpdates(StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<Consumer<ServerLevel>> hook, BlockPos pos) {
        var observed = new AtomicBoolean();
        var live = new AtomicReference<ServerLevel>();
        var ranAt = new AtomicReference<Long>();
        hook.set(level -> {
            live.set(level);
            var previous = (BarrelBlockEntity) level.getBlockEntity(pos);
            var probe = new BarrelBlockEntity(pos, level.getBlockState(pos)) {
                @Override
                protected void saveAdditional(ValueOutput output) {
                    super.saveAdditional(output);
                    if (!observed.compareAndSet(false, true)) {
                        return;
                    }

                    var scheduler = level.getBlockTicks();
                    require(!scheduler.hasScheduledTick(pos, Blocks.BARREL), "Unexpected initial scheduled tick");
                    level.scheduleTick(pos, Blocks.BARREL, 5);
                    require(scheduler.hasScheduledTick(pos, Blocks.BARREL)
                            && !scheduler.willTickThisTick(pos, Blocks.BARREL), "First delayed tick is not pending");
                    level.scheduleTick(pos, Blocks.BARREL, 500);
                    long scheduledAt = level.getGameTime();
                    hook.set(reloaded -> {
                        var restored = (BarrelBlockEntity) reloaded.getBlockEntity(pos);
                        var listener = new BarrelBlockEntity(pos, reloaded.getBlockState(pos)) {
                            @Override
                            public void recheckOpen() {
                                require(ranAt.compareAndSet(null, reloaded.getGameTime() - scheduledAt),
                                        "The duplicate barrel tick executed twice");
                                super.recheckOpen();
                            }
                        };
                        listener.setItem(0, restored.getItem(0).copy());
                        reloaded.setBlockEntity(listener);
                    });
                    require(scheduler.hasScheduledTick(pos, Blocks.BARREL)
                            && !scheduler.hasScheduledTick(pos.east(), Blocks.BARREL)
                            && !level.getFluidTicks().hasScheduledTick(pos, Fluids.WATER)
                            && !level.getServer().overworld().getBlockTicks().hasScheduledTick(pos, Blocks.BARREL),
                            "Trial scheduler lookup escaped its position or scheduler");
                }
            };
            probe.setItem(0, previous.getItem(0).copy());
            level.setBlockEntity(probe);
        });
        var result = mcp.call("nbt", SIMULATE.replace("\"nbt\":", "\"ticks\":140,\"nbt\":"));
        require(observed.get() && result.get("accepted").getAsBoolean() && result.get("ticks").getAsInt() == 140
                && result.get("updates").getAsInt() == 1 && result.get("pendingUpdates").getAsInt() == 0
                && Long.valueOf(5).equals(ranAt.get()), result);
        world.getServer().runOnServer(server -> require(live.get().isEmptyBlock(pos)
                && !live.get().getBlockTicks().hasScheduledTick(pos, Blocks.BARREL)
                && !server.overworld().getBlockTicks().hasScheduledTick(pos, Blocks.BARREL),
                "Trial cleanup leaked a block or delayed update"));

        var escaped = pos.offset(64, 0, 0);
        for (boolean foreign : List.of(false, true)) {
            hook.set(level -> level.setBlockEntity(new BarrelBlockEntity(pos, level.getBlockState(pos)) {
                @Override
                protected void saveAdditional(ValueOutput output) {
                    super.saveAdditional(output);
                    if (foreign) {
                        level.getServer().overworld().scheduleTick(pos, Blocks.BARREL, 5);
                    } else {
                        level.scheduleTick(escaped, Blocks.BARREL, 5);
                    }
                }
            }));
            var rejected = mcp.call("nbt", SIMULATE);
            var reason = foreign ? "another level's scheduler" : "scheduled tick outside the fixture";
            require(hook.get() == null && !rejected.get("accepted").getAsBoolean()
                    && Values.required(rejected, "reason").contains(reason), rejected);
            world.getServer().runOnServer(server -> require(live.get().isEmptyBlock(pos)
                    && !live.get().getBlockTicks().hasScheduledTick(escaped, Blocks.BARREL)
                    && !server.overworld().getBlockTicks().hasScheduledTick(pos, Blocks.BARREL),
                    "Rejected tick leaked out of the trial"));
        }
        var next = mcp.call("nbt", SIMULATE);
        require(next.get("accepted").getAsBoolean() && next.get("updates").getAsInt() == 0
                && next.get("pendingUpdates").getAsInt() == 0, next);
    }

    private static void click(ClientGameTestContext ctx, String key) {
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, key));
        ctx.waitTicks(8);
    }

    private static void lostPermission(ClientGameTestContext ctx, AtomicReference<TriState> config) {
        ctx.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
            ConnectionScreenTest.press(c, "20");
            ConnectionScreenTest.press(c, "atelier.scratch.nbtEdit");
            config.set(TriState.FALSE);
            ConnectionScreenTest.press(c, "atelier.apply");
        });

        try {
            ctx.waitFor(c -> !ConnectionScreenTest.visibleButton(c, "atelier.scratch.nbtEdit"), 120);
            var denied = ScratchTest.admin(ctx, "get", null, null).getAsJsonObject("limits");
            require(denied.get("nbtEdit").getAsBoolean() && denied.get("perPlayer").getAsInt() == 4, denied);
            click(ctx, "atelier.apply");
            var retained = ScratchTest.admin(ctx, "get", null, null).getAsJsonObject("limits");
            require(retained.get("nbtEdit").getAsBoolean() && retained.get("perPlayer").getAsInt() == 20, retained);
        } finally {
            config.set(TriState.DEFAULT);
        }

        click(ctx, "atelier.scratch.perPlayer");
        click(ctx, "4");
        click(ctx, "atelier.apply");
        ctx.waitFor(c -> ConnectionScreenTest.visibleButton(c, "atelier.scratch.nbtEdit"), 500);
    }

    private static void enable(ClientGameTestContext ctx, AtomicReference<TriState> config) {
        ConnectionScreenTest.openScratchAdvanced(ctx, false);
        click(ctx, "atelier.scratch.nbtEdit");
        ctx.takeScreenshot("atelier-scratch-nbt-risk");
        click(ctx, "gui.cancel");
        var cancelled = ScratchTest.admin(ctx, "get", null, null);
        require(!cancelled.get("nbtAcknowledged").getAsBoolean()
                && !cancelled.getAsJsonObject("limits").get("nbtEdit").getAsBoolean(), "Cancelled consent persisted");
        click(ctx, "atelier.scratch.nbtEdit");
        click(ctx, "atelier.scratch.nbtEnable");
        var pending = ScratchTest.admin(ctx, "get", null, null);
        require(!pending.get("nbtAcknowledged").getAsBoolean(), "Unapplied consent persisted");
        click(ctx, "atelier.apply");
        var saved = ScratchTest.admin(ctx, "get", null, null);
        require(saved.get("nbtAcknowledged").getAsBoolean()
                && saved.getAsJsonObject("limits").get("nbtEdit").getAsBoolean(), saved);
        ctx.takeScreenshot("atelier-scratch-nbt-enabled");
        lostPermission(ctx, config);
        click(ctx, "atelier.scratch.nbtEdit");
        click(ctx, "atelier.apply");
        click(ctx, "atelier.scratch.nbtEdit");
        ctx.runOnClient(c -> require(c.screen instanceof ConnectionScreen, "Prompt repeated after consent"));
        click(ctx, "atelier.apply");
        click(ctx, "screen.atelier.close");
        ctx.waitTicks(8);
        System.out.println(
                "Atelier NBT: first-use risk dialog, cancellation, staged consent, save and repeat enable passed");
    }

    static void run(ClientGameTestContext ctx, TestSingleplayerContext world) {
        var edit = new AtomicReference<>(TriState.DEFAULT);
        var config = new AtomicReference<>(TriState.DEFAULT);
        var contents = new AtomicReference<>(TriState.DEFAULT);
        var scratch = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT.register((source, node) -> switch (node) {
            case "atelier.nbt.edit" -> edit.get();
            case "atelier.nbt.configure" -> config.get();
            case "atelier.structure.contents" -> contents.get();
            case "atelier.scratch.use" -> scratch.get();
            default -> TriState.DEFAULT;
        });
        world.getServer()
                .runOnServer(server -> server.overworld().setBlockAndUpdate(START, Blocks.BARREL.defaultBlockState()));
        ctx.waitFor(c -> c.level.getBlockState(START).is(Blocks.BARREL), 100);
        world.getServer().runOnServer(server -> ScratchLeaseTest
                .owners(server.getPlayerList().getPlayers().getFirst()));
        var session = AtelierClient.session();
        var path = ctx.computeOnClient(c -> {
            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });

        try (var mcp = new StdioClient(ctx, path)) {
            mcp.call("context", "{}");
            require(mcp.published("nbt"), "NBT tool missing");
            var caps = mcp.call("scratch", "{\"op\":\"limits\"}");
            int height = world.getServer().computeOnServer(server -> server.overworld().getHeight());
            require(height == 384 && caps.get("usableHeight").getAsInt() == height
                    && caps.get("maxChunks").getAsLong() == 0 && !caps.has("maxVolume") && !caps.has("maxEdge"), caps);
            var presets = caps.getAsJsonObject("presets");
            var names = List.of("small", "medium", "large", "huge", "128", "256", "512", "1024");
            require(presets.size() == names.size(), presets);
            for (int i = 0; i < names.size(); i++) {
                int edge = 16 << Math.max(0, i - 1);
                require(Values.point(new BlockPos(edge, height, edge)).equals(presets.get(names.get(i))), presets);
            }
            sparseDraft(ctx, mcp, world, height);
            var info = mcp.call("nbt", INSPECT);
            var fields = info.getAsJsonObject("observedFields");
            require("list<codec>".equals(fields.get("Items").getAsString()) && info.get("defaultDecoded").getAsBoolean()
                    && !info.get("canEdit").getAsBoolean(), info);
            access(info, "defaultTemplate", true);
            access(info, "readWorld", true);
            access(info, "simulate", false);
            access(info, "editDraft", false);
            access(info, "writeWorld", false);
            access(info, "configure", true);
            require("world".equals(Values.required(mcp.call("nbt", LIVE), "source")), "Disabled editing blocked read");
            stoppedReads(ctx, world, mcp);
            rejected(mcp, "nbt", SIMULATE);
            rejected(mcp, "build", BUILD);
            verify(world, false);

            var original = ScratchTest.admin(ctx, "get", null, null);
            if (!original.get("nbtAcknowledged").getAsBoolean()) {
                require(settings(ctx, true, false).has("error"), "Missing consent");
            }
            config.set(TriState.FALSE);
            require(settings(ctx, true, true).has("error"), "Permission override ignored");
            config.set(TriState.DEFAULT);
            enable(ctx, config);

            try {
                require(settings(ctx, false, false).get("nbtAcknowledged").getAsBoolean(), "Consent forgotten");
                require(settings(ctx, true, false).getAsJsonObject("limits").get("nbtEdit").getAsBoolean(),
                        "Re-enable");
                edit.set(TriState.FALSE);
                require(mcp.raw("nbt", SIMULATE).has("isError"), "Denied edit node");
                edit.set(TriState.DEFAULT);
                require(mcp.raw("nbt", SIMULATE.replace("Items", "x")).has("isError"), "Identity change accepted");
                failureCases(ctx, mcp, world, edit);
                var simulated = mcp.call("nbt", SIMULATE);
                require(simulated.get("accepted").getAsBoolean() && simulated.get("ticks").getAsInt() == 100
                        && simulated.get("chunkWaitTicks").getAsInt() > 0, simulated);
                System.out.println("Atelier NBT: cold chunk waited " + simulated.get("chunkWaitTicks")
                        + " ticks before the full 100-tick simulation");
                var hot = mcp.call("nbt", SIMULATE.replace("barrel", "furnace")
                        .replace("id:'minecraft:stone',count:3}",
                                "id:'minecraft:iron_ore',count:3},{Slot:1b,id:'minecraft:coal',count:2}"));
                require(hot.get("accepted").getAsBoolean() && hot.get("tickerCalls").getAsInt() == 100
                        && hot.get("reloadedAfterTicks").getAsInt() == 100, hot);
                System.out.println("Atelier NBT: a live furnace processed 100 server ticks through reload");

                var bad = mcp.call("nbt", SIMULATE.replace("Items", "NotAField"));
                require(!bad.get("accepted").getAsBoolean(), bad);
                boundedSimulation(mcp, world);
                System.out.println(
                        "Atelier NBT: admin consent, independent permission, discovery, simulation, unknown field rejection passed");
                mode(ctx, world, GameType.SURVIVAL);
                rejected(mcp, "nbt", INSPECT.replace("barrel", "command_block"));
                DesignTest.claimArea(ctx, mcp, START, END);
                sources(mcp, world, contents, edit, config, scratch);
                var marker = new HistoryProbe(ctx);
                var before = mcp.call("nbt", READ);
                require(mcp.raw("nbt", PATCH.replace("Items", "NotAField")).has("isError"),
                        "Unvalidated patch previewed");
                verify(world, false);
                require(!before.get("snbt").getAsString().contains("stone"), before);

                var first = mcp.call("nbt", PATCH);
                require("preview".equals(first.get("phase").getAsString()), first);
                edit.set(TriState.FALSE);
                try {
                    rejected(mcp, "action", "{\"op\":\"present\"}");
                    verify(world, false);
                } finally {
                    edit.set(TriState.DEFAULT);
                }
                var staged = mcp.call("nbt", READ);
                require(staged.get("snbt").getAsString().contains("stone"), staged);
                var live = mcp.call("nbt", READ.replace("}", ",\"source\":\"world\"}"));
                require(!live.get("snbt").getAsString().contains("stone"), live);
                var many = mcp.call("build", BUILD);
                require("preview".equals(many.get("phase").getAsString()) && many.get("planned").getAsInt() == 8, many);
                require(many.getAsJsonObject("feedback").getAsJsonObject("nbtTrial").get("samples").getAsInt() == 1,
                        "Repeated NBT should share one sample: " + many);
                var diff = mcp.call("nbt", "{\"op\":\"diff\",\"at\":[3,170,2],\"other\":[4,170,2]}");
                require(diff.getAsJsonArray("changedPaths").isEmpty(), diff);
                verify(world, false);
                DesignTest.approve(ctx, mcp);

                for (var result : List.of(first, many)) {
                    var done = mcp.call("action",
                            "{\"op\":\"wait\",\"action\":\"" + result.get("action").getAsString() + "\"}");
                    require("complete".equals(done.get("phase").getAsString()) && done.get("skipped").getAsInt() == 0,
                            done);
                }

                verify(world, true);
                marker.rewind(9);
                verify(world, false);
                System.out.println(
                        "Atelier NBT: existing barrel, batch of eight, diff, review, native write and nine-position rewind passed");
                mode(ctx, world, GameType.CREATIVE);
                rotateAndName(ctx, mcp, world);
                longTransport(ctx, mcp, world, contents);
                biomeAndRedo(ctx, mcp, world, edit);
                importedBarrels(ctx, mcp, world, contents, edit);
                linkedChests(ctx, mcp, world);
                HistoryProbe.awaitVerified(ctx);
                DesignTest.release(ctx, mcp);
                ConnectionShapeTest.linkedRepairs(ctx, world.getServer());
                grouped(ctx, mcp, world, edit);
            } finally {
                mode(ctx, world, GameType.CREATIVE);
                settings(ctx, false, false);
            }
        }
    }
}
