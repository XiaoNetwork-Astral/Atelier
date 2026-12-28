package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.buildertools.BuilderToolManager;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.render.annotations.Annotations;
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
import me.bluefunny.atelier.client.axiom.EditorChecks;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.test.TestAccess;

public final class NativeToolTest {
    private NativeToolTest() {
    }

    private static void check(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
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
                var name = t.getClass().getSimpleName().replace("BuilderTool", "").toLowerCase(Locale.ROOT);
                if (name.equals("selectiontool")) {
                    continue;
                }

                check(AxiomTool.find("builder_" + name).nativePermissions().equals(t.requiredPermissions()),
                        "Permission mismatch " + name);
            }
            check(ToolManager.getTools().size() == 32 && BuilderToolManager.getTools().size() == 8,
                    "Unexpected tool count");
            session.connectApi(model);
            session.anchors().clear();
            session.anchors().add(new BlockPos(-10, 112, -10));
            session.anchors().extend(new BlockPos(11, 133, 11));
            return Clipboard.INSTANCE.getClipboard();
        });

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
        check(!scene.join().has("error"), scene.join());

        var list = ConversationTest.tool(ctx, session, "axiom", "{}");
        check(!list.has("isError") && list.toString().contains("script_brush"), list);
        ctx.runOnClient(game -> {
            EditorChecks.check(scene.join());
            var brush = AxiomTool.SCRIPT_BRUSH;
            var input = EditorChecks.example(brush);
            var config = input.getAsJsonObject("config");
            config.remove("block");
            config.addProperty("script",
                    "if not (player_x or player_y or player_z or player_yaw or player_pitch or activeBlockState) then return blocks.gold_block end");
            var anchors = session.anchors();
            check(anchors.external(List.of(BlockBox.of(game.player.blockPosition()))), "Expected unmasked test player");

            try {
                var changes = EditorChecks.expected(scene.join(), brush, input);
                check(!changes.isEmpty() && changes.values().stream().allMatch(i -> i.state().is(Blocks.GOLD_BLOCK)),
                        "Lua context exposed hidden player or implicit material");
            } finally {
                anchors.external(List.of());
            }
        });
        var select = "'selector':{'op':'box_select','config':{'box':{'from':[0,120,0],'to':[0,120,0]}}}";
        var query = ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'analyze'," + bounds + "," + select + "}");
        check(!query.has("isError") && query.toString().contains("stone"), query);

        var combined = ConversationTest.tool(ctx, session, "axiom_query", "{'op':'analyze'," + bounds
                + ",'selector':{'op':'box_select','config':{'box':{'from':[0,120,0],'to':[2,120,0]}},'steps':[{'combine':'subtract','op':'mask','config':{'match':'granite'}}]}}");
        check(!combined.has("isError") && combined.toString().contains("\\\"count\\\":2")
                && !combined.toString().contains("granite"), combined);
        var repro = ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'rebuild'," + bounds + ",'config':{'at':[0,120,0]}}");
        check(!repro.has("isError") && repro.toString().contains("duration"), repro);
        int count = ctx.computeOnClient(mc -> Annotations.totalCount());

        for (var mode : List.of("draw", "lines", "box", "text")) {
            var note = ConversationTest.tool(ctx, session, "axiom_query", "{'op':'annotation'," + bounds
                    + ",'config':{'points':[[0,120,0],[1,120,1]],'text':'check','mode':'" + mode + "'}}");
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
        var edit = ConversationTest.tool(ctx, session, "axiom_edit", "{'op':'painter'," + bounds + "," + select
                + ",'config':{'points':[[0,120,0]],'radius':2,'block':'gold_block'}}");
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
        System.out.println("Axiom registry, isolated operations and approval passed");
    }
}
