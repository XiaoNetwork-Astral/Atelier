package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.render.annotations.Annotations;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.ToolManager;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.client.axiom.EditorChecks;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.test.TestAccess;

public final class NativeToolTest {
    private NativeToolTest() {
    }

    private static void check(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    private static JsonObject result(JsonObject reply) {
        check(!reply.has("isError"), reply);
        var text = reply.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static void changeNativePermission(TestServerContext server, AxiomPermission denied) {
        server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(), denied));
    }

    static void addEntityPresence(ClientGameTestContext ctx, AtelierSession session, JsonObject scene,
            JsonObject args) {
        var area = Values.box(scene);
        var pages = CanvasPages.split(area);
        var first = args.deepCopy();
        first.addProperty("conversation", session.scope);
        first.addProperty("request", UUID.randomUUID().toString());
        var continuation = new JsonObject();
        continuation.add("conversation", first.get("conversation"));
        continuation.add("request", first.get("request"));
        var presence = new HashMap<BlockPos, Integer>();
        boolean readAll = false;
        try {
            for (int index = 0; index < pages.size(); index++) {
                continuation.addProperty("partIndex", index);
                var reply = scenePage(ctx, session, index == 0 ? first : continuation);
                check(!reply.has("error"), reply);
                if (index == 0) {
                    continuation.add("canvas", reply.get("canvas"));
                }
                var page = pages.get(index);
                check(Values.id(reply, "canvas").equals(Values.id(continuation, "canvas"))
                        && reply.get("partIndex").getAsInt() == index
                        && reply.get("lastPart").getAsBoolean() == (index + 1 == pages.size())
                        && Values.box(reply).equals(page), reply);

                var encoded = Values.text(reply, "entityPresence", null);
                check(encoded != null, "Axiom scene omitted entity presence");
                var flags = BitSet.valueOf(Base64.getDecoder().decode(encoded));
                int bits = flags.length();
                check(bits <= 2 * page.sizeX() * page.sizeY() * page.sizeZ(),
                        "Entity flags exceeded the scene page");
                if (bits > 0) {
                    var positions = BlockPos.betweenClosed(page.min(), page.max()).iterator();
                    for (int offset = 0; offset < bits; offset += 2) {
                        var pos = positions.next();
                        int value = (flags.get(offset) ? 1 : 0) | (flags.get(offset + 1) ? 2 : 0);
                        if (value != 0) {
                            presence.put(pos.immutable(), value);
                        }
                    }
                }
            }
            readAll = true;
        } finally {
            if (continuation.has("canvas")) {
                continuation.remove("partIndex");
                continuation.addProperty("abandon", true);
                var abandoned = scenePage(ctx, session, continuation);
                if (readAll) {
                    check(!abandoned.has("error"), abandoned);
                }
            }
        }
        var flags = new BitSet();
        if (!presence.isEmpty()) {
            int offset = 0;
            for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
                int value = presence.getOrDefault(pos, 0);
                flags.set(offset++, (value & 1) != 0);
                flags.set(offset++, (value & 2) != 0);
            }
        }
        scene.addProperty("entityPresence", Base64.getEncoder().encodeToString(flags.toByteArray()));
    }

    private static JsonObject scenePage(ClientGameTestContext ctx, AtelierSession session, JsonObject args) {
        var reply = ctx.computeOnClient(c -> session.link().call("axiom_scene", args));
        ctx.waitFor(c -> reply.isDone(), 160);
        return reply.join();
    }

    private static void replay(ClientGameTestContext ctx, TestServerContext server, AtelierSession session) {
        var center = new BlockPos(0, 126, 0);
        var view = new net.minecraft.world.phys.Vec3(.5, 127, 5.5);
        var history = result(ConversationTest.tool(ctx, session, "project", "{'op':'history'}"));
        record View(net.minecraft.world.phys.Vec3 pos, float yaw, float pitch, boolean flying) {
        }
        var previous = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = game.overworld();
            for (int x = -1; x <= 1; x++) {
                check(level.getBlockState(center.offset(x, 0, 0)).isAir(), "Expected empty replay fixture");
            }
            level.setBlock(center.west(), Blocks.STONE.defaultBlockState(), 18);
            level.setBlock(center, Blocks.STRUCTURE_BLOCK.defaultBlockState(), 18);
            level.setBlock(center.east(), Blocks.DIRT.defaultBlockState(), 18);
            var position = new View(player.position(), player.getYRot(), player.getXRot(),
                    player.getAbilities().flying);
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.teleportTo(view.x, view.y, view.z);
            return position;
        });
        try {
            ctx.waitFor(c -> c.player.position().distanceToSqr(view) < .25
                    && c.level.getBlockState(center).is(Blocks.STRUCTURE_BLOCK), 60);
            ctx.runOnClient(c -> c.player.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
                    net.minecraft.world.phys.Vec3.atCenterOf(center)));
            ctx.waitTicks(5);
            var config = "{'op':'rebuild','source':'world','from':[-1,126,0],'to':[1,126,0],"
                    + "'config':{'startDelay':0,'differentBlockDelay':0,'randomExtraDelay':0,'speed':";
            var cancel = "{'op':'rebuild','config':{'mode':'cancel'}}";
            var playing = result(ConversationTest.tool(ctx, session, "axiom_query", config + "0.05}}"));
            check(playing.get("blocks").getAsInt() == 2 && playing.get("local").getAsBoolean(), playing);
            ctx.waitTicks(5);
            ctx.takeScreenshot("atelier-replay-two-sides");
            var stopped = result(ConversationTest.tool(ctx, session, "axiom_query", cancel));
            check(stopped.get("cancelled").getAsBoolean(), stopped);
            ctx.waitTicks(3);
            ctx.takeScreenshot("atelier-replay-cancelled");
            var replay = result(ConversationTest.tool(ctx, session, "axiom_query", config + "4}}"));
            check(replay.get("blocks").getAsInt() == 2, replay);
            long end = System.nanoTime() + (long) (replay.get("duration").getAsDouble() * 1e9);
            ctx.waitFor(c -> System.nanoTime() >= end, 120);
            ctx.waitTicks(2);
            ctx.takeScreenshot("atelier-replay-expired");
            var expired = result(ConversationTest.tool(ctx, session, "axiom_query", cancel));
            check(!expired.get("cancelled").getAsBoolean(), expired);
            var after = result(ConversationTest.tool(ctx, session, "project", "{'op':'history'}"));
            check(history.get("actionCount").equals(after.get("actionCount"))
                    && history.get("history").equals(after.get("history")), after);
            ctx.runOnClient(c -> check(!session.design().hasDraft(), "Playback staged a design"));
            server.runOnServer(game -> {
                var level = game.overworld();
                check(level.getBlockState(center.west()).is(Blocks.STONE)
                        && level.getBlockState(center).is(Blocks.STRUCTURE_BLOCK)
                        && level.getBlockState(center.east()).is(Blocks.DIRT), "Playback modified its input");
            });
            System.out.println("Atelier local replay, expiry, cancellation and unchanged history passed");
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (int x = -1; x <= 1; x++) {
                    level.setBlock(center.offset(x, 0, 0), Blocks.AIR.defaultBlockState(), 18);
                }
                var player = game.getPlayerList().getPlayers().getFirst();
                player.getAbilities().flying = previous.flying();
                player.onUpdateAbilities();
                var pos = previous.pos();
                check(player.teleportTo(level, pos.x, pos.y, pos.z, java.util.Set.of(), previous.yaw(),
                        previous.pitch(),
                        false), "Cannot restore replay viewpoint");
            });
        }
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server) {
        var session = AtelierClient.session();
        var model = new StageTest.Model();
        var origin = new BlockPos(0, 120, 0);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : BlockPos.betweenClosed(origin.offset(-5, -3, -5), origin.offset(5, 0, 5))) {
                var block = pos.getX() > 1 ? Blocks.GRANITE : Blocks.STONE;
                level.setBlock(pos, block.defaultBlockState(), 2);
            }

            level.setBlock(origin.west(4).north(4), Blocks.RED_WOOL.defaultBlockState(), 2);
            level.setBlock(origin.north(), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(origin.above().east(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(origin.above(4).west(), Blocks.STONE.defaultBlockState(), 2);
            for (var side : Direction.Plane.HORIZONTAL) {
                level.setBlock(origin.east(4).above().relative(side), Blocks.GLASS.defaultBlockState(), 2);
            }

            level.setBlock(origin.east(4).above(), Blocks.WATER.defaultBlockState(), 2);
            level.setBlock(origin.west(4).above(), Blocks.OAK_SLAB.defaultBlockState(), 2);
            level.setBlock(origin.south(4).above(), Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 6),
                    2);
            level.setBlock(origin.north(4).above(), Blocks.OAK_FENCE.defaultBlockState(), 2);
            level.setBlock(origin.north(4).above().west(), Blocks.STONE.defaultBlockState(), 18);
        });
        var clipboard = ctx.computeOnClient(mc -> {
            for (var t : ToolManager.getTools()) {
                var tool = AxiomTool.find(t.keybindId());
                check(tool.nativePermissions().equals(t.requiredPermissions()), "Permission mismatch " + tool);
            }

            for (var t : BuilderToolManager.getTools()) {
                if (t instanceof SelectionTool) {
                    check(t.requiredPermissions().isEmpty(), "Hand selection requires a native edit permission");
                    continue;
                }

                var name = t.getClass().getSimpleName().replace("BuilderTool", "").toLowerCase(Locale.ROOT);
                check(AxiomTool.find("builder_" + name).nativePermissions().equals(t.requiredPermissions()),
                        "Permission mismatch " + name);
            }
            check(ToolManager.getTools().size() == 32 && BuilderToolManager.getTools().size() == 8,
                    "Unexpected tool count");
            session.connectApi(model);
            return Clipboard.INSTANCE.getClipboard();
        });

        ctx.waitFor(game -> session.usageAllowed() && session.link().idle(), 100);
        changeNativePermission(server, AxiomPermission.BUILD_SECTION);
        try {
            ctx.runOnClient(game -> {
                var anchors = session.anchors();
                anchors.clear();
                int previous = BuilderToolManager.getToolSlotSelected();
                boolean active = BuilderToolManager.isToolSlotActive();
                var from = game.player.blockPosition();
                var to = from.east();
                try {
                    BuilderToolManager.setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
                    BuilderToolManager.setToolSlotActive(true, false);
                    check(SelectionTool.active(game), "Axiom did not activate hand selection");
                    BuilderToolManager.setPos1(from);
                    BuilderToolManager.setPos2(to);
                    var entries = anchors.entries();
                    check(entries.size() == 1 && entries.getFirst().box()
                            && entries.getFirst().bounds().equals(new BlockBox(from, to)), entries);
                } finally {
                    BuilderToolManager.setToolSlotSelected(previous);
                    BuilderToolManager.setToolSlotActive(active, false);
                    anchors.clear();
                }

                anchors.add(new BlockPos(-10, 112, -10));
                anchors.extend(new BlockPos(11, 133, 11));
            });
        } finally {
            server.runOnServer(game -> TestAccess.restore());
        }

        ctx.waitFor(game -> session.link().idle(), 100);
        ctx.runOnClient(game -> check(session.send("native"), "send"));
        ctx.waitFor(game -> session.busy() && model.response != null && !model.response.isDone(), 120);
        ConversationTest.claim(ctx, session, session.anchors().lastId());
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            int permissions = 0;

            for (var tool : AxiomTool.values()) {
                var id = new JsonObject();
                id.addProperty("op", tool.id());
                var before = AxiomTool.catalog(player, id);
                check(before.get("allowed").getAsBoolean(), before);
                for (var permission : tool.nativePermissions()) {
                    try {
                        TestAccess.deny(player, permission);
                        var after = AxiomTool.catalog(player, id);
                        check(!after.get("allowed").getAsBoolean(),
                                "Permission remained granted " + permission + " " + tool);

                        try {
                            tool.require(player);
                            throw new AssertionError("Authority ignored " + permission + " " + tool);
                        } catch (IllegalStateException rejected) {
                            permissions++;
                        }
                    } finally {
                        TestAccess.restore();
                    }
                }

                check(tool.allowed(player), "Restore failed " + tool);
            }
            var mask = JsonParser.parseString("""
                    {"op":"mask","config":{"match":{"lua":{"script":"return x==0"}}}}
                    """).getAsJsonObject();
            var read = AxiomTool.instruments(mask);
            try {
                TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
                read.require(player);
                check(read.allowed(player) && AxiomTool.catalog(player, mask).get("luaAllowed").getAsBoolean(),
                        "A read-only Lua query requested construction");
            } finally {
                TestAccess.restore();
            }
            try {
                TestAccess.deny(player, AxiomPermission.TOOL_SCRIPTBRUSH);
                var plain = AxiomTool.catalog(player, mask);
                check(plain.get("allowed").getAsBoolean() && !plain.get("luaAllowed").getAsBoolean()
                        && !read.allowed(player), "Script permission leaked into ordinary mask access");
                try {
                    read.require(player);
                    throw new AssertionError("Lua mask ignored the script permission");
                } catch (IllegalStateException rejected) {
                    check(rejected.getMessage().contains("TOOL_SCRIPTBRUSH"), rejected);
                }
            } finally {
                TestAccess.restore();
            }
            System.out.println("Native denial checks " + permissions);
        });
        var marker = new HistoryProbe(ctx);
        var initialBiome = server
                .computeOnServer(game -> game.overworld().getNoiseBiome(1, 31, 1).unwrapKey().orElseThrow());
        var cell = new BlockPos(7, 127, 7);
        var outside = cell.east();
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(cell, Blocks.STONE.defaultBlockState(), 18);
            level.setBlock(outside, Blocks.OAK_FENCE.defaultBlockState(), 18);
            check(level.getBlockState(outside) == Blocks.OAK_FENCE.defaultBlockState(),
                    "Expected a disconnected fence");
        });
        long beforeBiome = server.computeOnServer(game -> BlockRevisions.at(game.overworld().getChunkAt(cell), cell));
        long adjacent = server
                .computeOnServer(game -> BlockRevisions.at(game.overworld().getChunkAt(outside), outside));
        var biome = initialBiome == Biomes.DESERT ? "forest" : "desert";
        String bounds = "'from':[-10,112,-10],'to':[11,133,11]";
        var scene = ctx.computeOnClient(game -> session.link().call("scene",
                JsonParser.parseString("{'op':'analyze'," + bounds + "}").getAsJsonObject()));
        ctx.waitFor(game -> scene.isDone(), 120);
        var snapshot = scene.join();
        check(!snapshot.has("error"), snapshot);
        addEntityPresence(ctx, session, snapshot, EditorChecks.example(AxiomTool.BUILDER_CLONE));

        var list = ConversationTest.tool(ctx, session, "axiom", "{}");
        check(!list.has("isError") && list.toString().contains("script_brush"), list);
        var editorFailure = ctx.computeOnClient(game -> {
            try {
                EditorChecks.check(snapshot);
                return (Throwable) null;
            } catch (RuntimeException | AssertionError failure) {
                return failure;
            }
        });
        try {
            var verifyGroup = server.computeOnServer(game -> me.bluefunny.atelier.server.EntityScenarios.begin(
                    game.getPlayerList().getPlayers().getFirst(), origin.above(30)));
            ctx.waitTicks(4);
            server.runOnServer(game -> verifyGroup.run());
            EntityApprovalChecks.run(ctx, server, session);
        } catch (RuntimeException | AssertionError failure) {
            if (editorFailure != null) {
                failure.addSuppressed(editorFailure);
            }
            throw failure;
        }
        if (editorFailure != null) {
            editorFailure.printStackTrace();
        }
        ctx.runOnClient(game -> {
            var brush = AxiomTool.SCRIPT_BRUSH;
            var input = EditorChecks.example(brush);
            var config = input.getAsJsonObject("config");
            config.remove("block");
            config.addProperty("script",
                    "if not (player_x or player_y or player_z or player_yaw or player_pitch or activeBlockState) then return blocks.gold_block end");
            var anchors = session.anchors();
            check(anchors.external(List.of(BlockBox.of(game.player.blockPosition()))), "Expected unmasked test player");

            try {
                var changes = EditorChecks.expected(snapshot, brush, input);
                check(!changes.isEmpty() && changes.values().stream().allMatch(i -> i.state().is(Blocks.GOLD_BLOCK)),
                        "Lua context exposed hidden player or implicit material");
            } finally {
                anchors.external(List.of());
            }
        });
        var select = "'selector':{'op':'box_select','config':{'box':{'from':[0,120,0],'to':[0,120,0]}}}";
        var analyze = "{'op':'analyze'," + bounds + "," + select + "}";
        var paint = "{'op':'painter'," + bounds + "," + select
                + ",'config':{'points':[[0,120,0]],'radius':2,'block':'gold_block'}}";
        changeNativePermission(server, AxiomPermission.BUILD_SECTION);
        try {
            var query = result(ConversationTest.tool(ctx, session, "axiom_query", analyze));
            check(query.get("count").getAsInt() == 1
                    && query.getAsJsonObject("states").get("minecraft:stone").getAsInt() == 1, query);

            var combined = result(ConversationTest.tool(ctx, session, "axiom_query", """
                    {"op":"analyze","from":[-10,112,-10],"to":[11,133,11],
                     "selector":{"op":"box_select","config":{"box":{"from":[0,120,0],"to":[2,120,0]}},
                                 "steps":[{"combine":"subtract","op":"mask","config":{"match":"granite"}}]}}
                    """));
            check(combined.get("count").getAsInt() == 2
                    && !combined.getAsJsonObject("states").has("minecraft:granite"), combined);

            var expanded = result(ConversationTest.tool(ctx, session, "axiom_query", """
                    {"op":"expand","from":[-10,112,-10],"to":[11,133,11],
                     "config":{"source":{"from":[0,120,0],"to":[0,120,0]},"axis":"x","amount":1}}
                    """));
            check(expanded.get("count").getAsInt() == 3
                    && expanded.getAsJsonObject("selector").get("op").getAsString().equals("expand"), expanded);

            var warp = result(ConversationTest.tool(ctx, session, "axiom_query", """
                    {"op":"distort_selection","from":[-10,112,-10],"to":[11,133,11],
                     "selector":{"op":"box_select","config":{"box":{"from":[-3,117,-3],"to":[3,123,3]}}},
                     "config":{"distance":1,"seed":42}}
                    """));
            check(warp.get("count").getAsInt() > 0 && warp.has("selector") && warp.has("snapshot")
                    && !warp.has("data"), warp);
            var reuse = Values.box(Values.box(snapshot));
            reuse.addProperty("op", "analyze");
            reuse.add("selector", warp.get("selector"));
            var projected = result(ConversationTest.tool(ctx, session, "axiom_query", reuse.toString()));
            check(projected.get("count").equals(warp.get("count"))
                    && projected.get("states").equals(warp.get("states")),
                    projected);
            ctx.runOnClient(game -> check(session.design().size() == 0, "Selection warp staged a design"));
            server.runOnServer(game -> check(game.overworld().getBlockState(origin).is(Blocks.STONE)
                    && game.overworld().getBlockState(origin.east(2)).is(Blocks.GRANITE),
                    "Selection warp changed blocks"));

            var repro = result(ConversationTest.tool(ctx, session, "axiom_query",
                    "{'op':'rebuild'," + bounds + ",'config':{'at':[0,120,0]}}"));
            check(repro.get("duration").getAsDouble() > 0 && repro.get("blocks").getAsInt() > 0, repro);

            var rejected = ConversationTest.tool(ctx, session, "axiom_edit", paint);
            check(rejected.has("isError") && rejected.toString().contains("BUILD_SECTION"), rejected);
            ctx.runOnClient(game -> check(session.design().size() == 0, "Denied edit staged a design"));
            server.runOnServer(game -> check(game.overworld().getBlockState(origin).is(Blocks.STONE),
                    "Denied edit changed the world"));
        } finally {
            server.runOnServer(game -> TestAccess.restore());
        }

        changeNativePermission(server, AxiomPermission.TOOL_BOXSELECT);
        try {
            var hidden = ConversationTest.tool(ctx, session, "axiom_query", analyze);
            check(hidden.has("isError") && hidden.toString().contains("TOOL_BOXSELECT")
                    && !hidden.toString().contains("minecraft:stone"), hidden);
        } finally {
            server.runOnServer(game -> TestAccess.restore());
        }

        replay(ctx, server, session);
        int count = ctx.computeOnClient(mc -> Annotations.totalCount());

        for (var mode : List.of("draw", "lines", "box", "text")) {
            String data = mode.equals("text")
                    ? "'points':[[0,120,0]],'text':'check'"
                    : "'points':[[0,120,0],[1,120,1]]";
            var note = ConversationTest.tool(ctx, session, "axiom_query", "{'op':'annotation'," + bounds
                    + ",'config':{" + data + ",'mode':'" + mode + "'}}");
            check(!note.has("isError"), note);
        }

        ctx.waitFor(mc -> Annotations.totalCount() == count + 4, 80);
        var clear = ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'annotation'," + bounds + ",'config':{'mode':'clear'}}");
        check(!clear.has("isError")
                && ctx.computeOnClient(mc -> Annotations.totalCount()) == count,
                clear);
        var partial = ConversationTest.tool(ctx, session, "axiom_edit",
                "{'op':'set_biome','from':[4,124,4],'to':[6,127,7],'config':{'biome':'" + biome + "'}}");
        check(partial.has("isError") && partial.toString().contains("4x4x4"), partial);
        var edit = ConversationTest.tool(ctx, session, "axiom_edit", paint);
        check(!edit.has("isError"), edit);

        var area = ConversationTest.tool(ctx, session, "axiom_edit",
                "{'op':'set_biome','from':[4,124,4],'to':[7,127,7],'config':{'biome':'" + biome + "'}}");
        check(!area.has("isError"), area);
        var stroke = ConversationTest.tool(ctx, session, "axiom_edit",
                "{'op':'biome_painter','from':[-4,124,4],'to':[-1,127,7],'config':{'biome':'" + biome
                        + "','radius':1,'points':[[-2,126,6]]}}");
        check(!stroke.has("isError"), stroke);
        var receipt = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
        check(!receipt.has("isError"), receipt);
        ctx.runOnClient(game -> model.done());
        ctx.waitFor(game -> session.design().canApprove(), 120);
        server.runOnServer(game -> check(game.overworld().getBlockState(origin).is(Blocks.STONE)
                && game.overworld().getNoiseBiome(1, 31, 1).is(initialBiome), "premature write"));
        ctx.runOnClient(game -> session.design().approve());
        ctx.waitFor(game -> !session.anchors().hasLocks() && game.level.getBlockState(origin).is(Blocks.GOLD_BLOCK),
                240);
        ctx.runOnClient(game -> {
            check(Clipboard.INSTANCE.getClipboard() == clipboard, "Clipboard mutated");
            check(game.level.getBlockState(origin.west()).is(Blocks.STONE), "Selector ignored");
        });

        server.runOnServer(game -> {
            for (int x : new int[]{1, -1}) {
                check(game.overworld().getNoiseBiome(x, 31, 1).unwrapKey().orElseThrow().location().getPath()
                        .equals(biome), "Biome not applied " + x);
            }

            check(game.overworld().getBlockState(new BlockPos(4, 124, 4)).isAir(), "Biome touched blocks");
        });
        long applied = server.computeOnServer(game -> BlockRevisions.at(game.overworld().getChunkAt(cell), cell));
        check(applied != beforeBiome, "Axiom biome write missed the far corner of its cell");
        server.runOnServer(
                game -> check(game.overworld().getBlockState(outside) == Blocks.OAK_FENCE.defaultBlockState(),
                        "Changing only a biome connected a neighboring fence"));
        // The two cases retain the writable origin but omit an area suffix or one protected interior block.
        for (int size : new int[]{2, 63}) {
            var rejected = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var chunk = game.overworld().getChunkAt(cell);
                var edits = new ArrayList<NativeBatch.Edit>();
                var first = cell.offset(-3, -3, -3);
                for (var at : BlockPos.betweenClosed(first, cell)) {
                    if (size == 2 && !at.equals(first) && !at.equals(first.east())
                            || size == 63 && at.equals(first.offset(1, 1, 1))) {
                        continue;
                    }
                    var before = ObservedBlock.read(chunk, at);
                    edits.add(new NativeBatch.Edit(at, before, before.image().withBiome(initialBiome)));
                }
                return NativeBatch.submit(player, edits, () -> true);
            });
            ctx.waitFor(game -> rejected.isDone(), 120);
            var report = rejected.join();
            check(report.changes().isEmpty() && report.skipped().size() == size, report);
            server.runOnServer(game -> check(BlockRevisions.at(game.overworld().getChunkAt(cell), cell) == applied,
                    "Rejected partial rewind changed the biome"));
        }
        marker.rewind(129);
        server.runOnServer(game -> {
            var level = game.overworld();
            check(level.getNoiseBiome(1, 31, 1).is(initialBiome) && level.getBlockState(origin).is(Blocks.STONE),
                    "Incomplete rollback");
            long restored = BlockRevisions.at(level.getChunkAt(cell), cell);
            check(restored != beforeBiome && restored != applied, "Biome rollback reused an old revision");
            check(BlockRevisions.at(level.getChunkAt(outside), outside) == adjacent,
                    "Biome write invalidated the next cell");
        });
        if (editorFailure != null) {
            throw new AssertionError("Editor examples", editorFailure);
        }
    }
}
