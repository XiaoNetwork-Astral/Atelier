package me.bluefunny.atelier.test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.Terrain;
import me.bluefunny.atelier.protocol.Values;

public final class TerrainTest {
    private static final BlockBox REGION = BlockBox.of(new BlockPos(14, 120, 24), new BlockPos(16, 127, 26));

    record Prepared(List<NativeBatch.Edit> edits, Map<BlockPos, ObservedBlock> dependencies,
            Map<BlockPos, String> excluded) {
    }

    private TerrainTest() {
    }

    public static void run(ServerPlayer player) {
        var level = player.level();
        largePlane(player);
        var original = new LinkedHashMap<BlockPos, BlockState>();
        for (BlockPos pos : REGION) {
            var state = level.getBlockState(pos);
            require(state.isAir(), "Terrain test requires an empty isolated region at " + pos.toShortString());
            original.put(pos.immutable(), state);
        }

        try {
            for (int z = 24; z <= 26; z++) {
                for (int x = 14; x <= 16; x++) {
                    int height = x == 15 && z == 25 ? 126 : 121;
                    for (int y = 120; y < height; y++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState(), 2);
                    }

                    level.setBlock(new BlockPos(x, height, z), Blocks.GRASS_BLOCK.defaultBlockState(), 2);
                }
            }

            JsonObject smoothArgs = args("smooth", null);
            JsonObject protectedCell = new JsonObject();
            protectedCell.add("from", Values.point(new BlockPos(14, 122, 24)));
            protectedCell.add("to", Values.point(new BlockPos(14, 122, 24)));
            var protections = new JsonArray();
            protections.add(protectedCell);
            smoothArgs.add("protect", protections);
            var smoothDraft = terrain(player, smoothArgs);

            for (int z = 24; z <= 26; z++) {
                for (int x = 14; x <= 16; x++) {
                    BlockPos top = new BlockPos(x, 122, z);
                    if (top.equals(new BlockPos(14, 122, 24))) {
                        require(smoothDraft.excluded().containsKey(top), "Protected surface was not excluded");
                    } else {
                        require(smoothDraft.edits().stream().anyMatch(edit -> edit.pos().equals(top)
                                && edit.target().state().is(Blocks.GRASS_BLOCK)),
                                "Smoothed height profile was incorrect");
                    }
                }
            }

            require(smoothDraft.edits().stream().allMatch(edit -> REGION.contains(edit.pos())),
                    "Terrain plan escaped the requested region");
            require(smoothDraft.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(15, 126, 25))
                    && edit.target().state().isAir()), "Smooth operation did not remove the central peak");

            var levelDraft = terrain(player, args("level", 123));
            for (int z = 24; z <= 26; z++) {
                for (int x = 14; x <= 16; x++) {
                    BlockPos top = new BlockPos(x, 123, z);
                    require(levelDraft.edits().stream().anyMatch(edit -> edit.pos().equals(top)
                            && edit.target().state().is(Blocks.GRASS_BLOCK)),
                            "Level operation missed its target height");
                }
            }

            JsonObject noiseArgs = args("noise", 123);
            noiseArgs.addProperty("amplitude", 3);
            noiseArgs.addProperty("frequency", 0.25);
            noiseArgs.addProperty("seed", 42L);
            require(terrain(player, noiseArgs).edits().equals(terrain(player, noiseArgs).edits()),
                    "Noise operation was not deterministic for a fixed seed");

            JsonObject slopeArgs = args("slope", null);
            slopeArgs.add("start", Values.point(new BlockPos(14, 121, 24)));
            slopeArgs.add("end", Values.point(new BlockPos(16, 123, 24)));
            var slope = terrain(player, slopeArgs);
            require(slope.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(15, 122, 24))
                    && edit.target().state().is(Blocks.GRASS_BLOCK)), "Slope did not interpolate midpoint");
            require(slope.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(16, 123, 24))
                    && edit.target().state().is(Blocks.GRASS_BLOCK)), "Slope did not reach endpoint");

            BlockPos chest = new BlockPos(15, 123, 25);
            BlockPos water = new BlockPos(14, 122, 24);
            BlockPos flower = new BlockPos(16, 122, 24);
            BlockPos buried = new BlockPos(16, 120, 25);
            level.setBlock(chest, Blocks.CHEST.defaultBlockState(), 2);
            var chestItems = (Container) level.getBlockEntity(chest);
            chestItems.setItem(0, new ItemStack(Items.DIAMOND, 3));
            level.setBlock(water, Blocks.WATER.defaultBlockState(), 2);
            level.setBlock(flower, Blocks.DANDELION.defaultBlockState(), 2);
            level.setBlock(buried, Blocks.BARREL.defaultBlockState(), 2);
            var barrelItems = (Container) level.getBlockEntity(buried);
            barrelItems.setItem(0, new ItemStack(Items.EMERALD, 2));
            var shore = terrain(player, args("level", 123));
            require(shore.excluded().containsKey(chest) && shore.excluded().containsKey(water)
                    && shore.excluded().containsKey(flower), "Sensitive column positions were not reported");
            require(shore.edits().stream().noneMatch(edit -> (edit.pos().getX() == 15 && edit.pos().getZ() == 25)
                    || (edit.pos().getX() == 14 && edit.pos().getZ() == 24)
                    || (edit.pos().getX() == 16 && edit.pos().getZ() == 24)), "Sensitive column was modified");
            require(!shore.edits().isEmpty(), "Safe columns should still proceed");
            require(!shore.excluded().containsKey(buried)
                    && shore.edits().stream().noneMatch(edit -> edit.pos().equals(buried))
                    && shore.edits().stream().anyMatch(edit -> edit.pos().equals(buried.above(3))
                            && edit.target().state().is(Blocks.GRASS_BLOCK)),
                    "A real container below the affected height must not block work above it");
            require(level.getBlockEntity(chest) == chestItems && chestItems.getItem(0).is(Items.DIAMOND)
                    && chestItems.getItem(0).getCount() == 3
                    && level.getBlockEntity(buried) == barrelItems && barrelItems.getItem(0).is(Items.EMERALD)
                    && barrelItems.getItem(0).getCount() == 2, "Terrain planning touched a real container");

            var decorationAboveCut = terrain(player, args("level", 120));
            require(decorationAboveCut.excluded().containsKey(flower)
                    && decorationAboveCut.edits().stream().noneMatch(edit -> edit.pos().equals(flower.below())),
                    "Cutting a flower's support must not silently remove the flower");

            boundedSurvey(player, new BlockPos(14, 122, 25));

            var unusedFill = args("level", 122);
            unusedFill.add("from", Values.point(buried.above()));
            unusedFill.add("to", Values.point(buried.above(2)));
            unusedFill.addProperty("block", "minecraft:barrel");
            var surfaceOnly = terrain(player, unusedFill);
            require(surfaceOnly.edits().size() == 1
                    && surfaceOnly.edits().getFirst().pos().equals(buried.above(2))
                    && surfaceOnly.edits().getFirst().target().state().is(Blocks.GRASS_BLOCK),
                    "An unused fill material must not prevent a surface-only edit");
        } finally {
            for (var entry : original.entrySet()) {
                level.setBlock(entry.getKey(), entry.getValue(), 2);
            }
        }
    }

    private static void boundedSurvey(ServerPlayer player, BlockPos anchor) {
        var level = player.level();
        var water = anchor.above(4);
        require(level.getBlockState(anchor).isAir() && level.getBlockState(water).isAir(),
                "Bounded terrain fixture needs an empty foundation and water cell");
        level.setBlock(water, Blocks.WATER.defaultBlockState(), 2);
        try {
            var request = args("level", anchor.getY() + 1);
            request.add("tile", Values.box(BlockBox.of(anchor.above())));
            var read = new HashSet<BlockPos>();
            var projection = Map.of(anchor, Blocks.STONE.defaultBlockState());
            var plan = Terrain.plan(player, request, projection, (chunk, pos) -> read.add(pos.immutable())).join();
            var result = prepare(player, plan);
            require(result.excluded().isEmpty() && result.edits().size() == 1
                    && result.edits().getFirst().pos().equals(anchor.above()),
                    "Water outside the modification band must not prevent a scoped terrain edit");
            var support = result.edits().getFirst().support();
            require(support.pos().equals(anchor) && support.observed().image().state().isAir()
                    && support.projectedState().is(Blocks.STONE),
                    "Projected terrain support must keep its live observation and expected state separate");
            require(read.contains(water) && read.contains(anchor)
                    && read.stream().allMatch(pos -> pos.getX() == anchor.getX() && pos.getZ() == anchor.getZ()
                            && pos.getY() >= anchor.getY()),
                    "Leveling a selected column must stop its survey at the discovered foundation");
        } finally {
            level.setBlock(water, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private static void largePlane(ServerPlayer player) {
        var level = player.level();
        var area = BlockBox.of(new BlockPos(32, 120, 32), new BlockPos(47, 128, 47));
        var original = new LinkedHashMap<BlockPos, BlockState>();
        for (BlockPos pos : area) {
            var state = level.getBlockState(pos);
            require(state.isAir(), "Large terrain fixture must be empty at " + pos.toShortString());
            original.put(pos.immutable(), state);
        }

        try {
            for (int z = 32; z <= 47; z++) {
                for (int x = 32; x <= 47; x++) {
                    level.setBlock(new BlockPos(x, 120, z), Blocks.STONE.defaultBlockState(), 2);
                }
            }

            JsonObject args = new JsonObject();
            args.add("from", Values.point(area.min()));
            args.add("to", Values.point(area.max()));
            args.addProperty("op", "level");
            args.addProperty("y", 121);
            args.addProperty("block", "minecraft:stone");
            var draft = terrain(player, args);
            require(draft.edits().size() == 256 && draft.dependencies().isEmpty(),
                    "16x16 leveling should produce 256 independent edits");
            var stale = draft.edits().getFirst();
            var other = draft.edits().get(1);
            require(stale.support() != null && other.support() != null, "Raised columns need support snapshots");
            level.setBlock(stale.support().pos(), Blocks.DIRT.defaultBlockState(), 2);
            require(!stale.support().observed().equals(ObservedBlock.read(
                    level.getChunkAt(stale.support().pos()), stale.support().pos())),
                    "Changed support was not detected");
            require(other.support().observed().equals(ObservedBlock.read(
                    level.getChunkAt(other.support().pos()), other.support().pos())), "Unchanged support became stale");

            var action = new BuildAction(UUID.randomUUID(), player.getUUID(), "test",
                    "terrain",
                    16, draft.edits(), draft.dependencies());
            action.replaceRemaining(BlockImage.of(Blocks.GRASS_BLOCK.defaultBlockState()));
            require(action.edits().getFirst().support().equals(stale.support()), "Material replacement lost support");

            args.addProperty("block", "minecraft:air");
            try {
                terrain(player, args);
                throw new AssertionError("Air accepted as terrain filler");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("solid blocks"), "Unexpected terrain rejection: " + expected);
            }
            args.addProperty("block", "minecraft:stone");
            args.addProperty("y", 120);
            level.setBlock(stale.support().pos(), Blocks.STONE.defaultBlockState(), 2);
            require(terrain(player, args).edits().isEmpty(), "Unchanged terrain created a synthetic edit");

            args.addProperty("y", 128);
            var raised = terrain(player, args);
            require(raised.edits().size() == 256 * 8
                    && raised.edits().stream().filter(edit -> edit.pos().getY() == 128).count() == 256
                    && raised.edits().stream().allMatch(edit -> edit.support().pos().getY() == 120),
                    "Leveling across vertical sections lost targets or their original support");
        } finally {
            original.forEach((pos, state) -> level.setBlock(pos, state, 2));
        }
    }

    // Buried grass can turn to dirt between tool calls, so use stable moss for the long-running fixture.
    static void exercise(ClientGameTestContext context, StdioClient mcp) {
        String outerFrom = "[23,120,23]";
        String outerTo = "[27,124,27]";
        var before = match(mcp, outerFrom, outerTo, "minecraft:air");
        require(before.get("matched").getAsInt() == 125 && before.get("different").getAsInt() == 0
                && before.get("unknown").getAsInt() == 0,
                "Terrain workflow requires an empty, known fixture area: " + before);

        var min = new BlockPos(23, 120, 23);
        var max = new BlockPos(27, 124, 27);
        DesignTest.claimArea(context, mcp, min, max);
        var fixture = mcp.call("build", """
                {"label":"Terrain workflow fixture","options":{"pace":2048,"request":"%s"},
                 "parts":[
                   {"block":"minecraft:stone","from":[24,120,24],"to":[26,120,26]},
                   {"block":"minecraft:moss_block","from":[24,121,24],"to":[26,121,26]},
                   {"block":"minecraft:stone","from":[25,122,25]},
                   {"block":"minecraft:moss_block","from":[25,123,25]},
                   {"block":"minecraft:gold_block","from":[24,122,24]},
                   {"block":"minecraft:gold_block","from":[23,122,24]},
                   {"block":"minecraft:gold_block","from":[27,122,24]},
                   {"block":"minecraft:gold_block","from":[24,122,23]},
                   {"block":"minecraft:gold_block","from":[24,122,27]}]}
                """.formatted(UUID.randomUUID()));
        String fixtureId = fixture.get("action").getAsString();
        DesignTest.approve(context, mcp);
        var fixtureDone = awaitAction(context, mcp, fixtureId);
        require(fixtureDone.get("phase").getAsString().equals("complete")
                && fixtureDone.get("changed").getAsInt() == 25,
                "Could not prepare terrain fixture: " + fixtureDone);

        DesignTest.reclaim(context, mcp);
        var mark = new HistoryProbe(context);
        var receipt = mcp.call("terrain",
                """
                        {"from":[24,120,24],"to":[26,124,26],
                         "op":"level","y":122,"block":"minecraft:stone",
                         "options":{"label":"Level bounded terrain","pace":2048,"request":"%s","surface":"minecraft:moss_block",
                           "protect":[{"from":[24,122,24],"to":[24,122,24]}]}}
                        """
                        .formatted(UUID.randomUUID()));
        String terrainId = receipt.get("action").getAsString();
        require(receipt.get("excludedTotal").getAsInt() == 1,
                "Terrain action did not report its protected cell: " + receipt);
        DesignTest.approve(context, mcp);
        var completed = awaitAction(context, mcp, terrainId);
        require(completed.get("phase").getAsString().equals("complete")
                && completed.get("changed").getAsInt() == 9
                && completed.get("skipped").getAsInt() == 0,
                "Terrain action did not complete as planned: " + completed);

        var surface = match(mcp, "[24,122,24]", "[26,122,26]", "minecraft:moss_block");
        require(surface.get("matched").getAsInt() == 8 && surface.get("different").getAsInt() == 1
                && surface.get("unknown").getAsInt() == 0,
                "Terrain surface did not level or preserve protection: " + surface);
        require(surface.getAsJsonArray("differences").get(0).getAsJsonObject()
                .get("block").getAsString().equals("minecraft:gold_block"),
                "The protected surface material changed");
        var clearedPeak = match(mcp, "[25,123,25]", "[25,123,25]", "minecraft:air");
        require(clearedPeak.get("matched").getAsInt() == 1, "Leveling left the peak above its target");
        assertGold(mcp, "[23,122,24]");
        assertGold(mcp, "[27,122,24]");
        assertGold(mcp, "[24,122,23]");
        assertGold(mcp, "[24,122,27]");

        mark.rewind(9);
        DesignTest.reclaim(context, mcp);
        mcp.reread(min, max);

        var preview = mcp.call("terrain",
                """
                        {"from":[24,120,24],"to":[26,124,26],
                         "op":"level","y":122,"block":"minecraft:stone",
                         "options":{"label":"Terrain support conflict","pace":2048,"request":"%s","surface":"minecraft:moss_block",
                           "protect":[{"from":[24,122,24],"to":[24,122,24]}]}}
                        """
                        .formatted(UUID.randomUUID()));
        require(preview.get("planned").getAsInt() == 9, "Incorrect terrain revision " + preview);
        var support = new BlockPos(25, 121, 24);
        SiteAuditTest.manualEdit(context, support, Blocks.DIRT);
        try {
            var response = mcp.raw("action", "{\"op\":\"present\"}");
            var conflict = StdioClient.read(response, 0);
            require(response.has("isError") && "world_changed".equals(Values.text(conflict, "code", ""))
                    && conflict.getAsJsonArray("changes").contains(Values.point(support)),
                    "Stale terrain support did not require reinspection: " + conflict);
            context.runOnClient(c -> AtelierClient.session().design().discard());
            context.waitFor(c -> AtelierClient.session().link().idle(), 120);
            require(match(mcp, "[25,122,24]", "[26,122,24]", "minecraft:air").get("matched").getAsInt() == 2,
                    "A rejected terrain stage wrote part of the surface");
        } finally {
            SiteAuditTest.manualUndo(context, support, Blocks.MOSS_BLOCK);
        }

        mcp.reread(min, max);
        var originalSurface = match(mcp, "[24,121,24]", "[26,121,26]", "minecraft:moss_block");
        var originalCenter = match(mcp, "[25,122,25]", "[25,122,25]", "minecraft:stone");
        var originalPeak = match(mcp, "[25,123,25]", "[25,123,25]", "minecraft:moss_block");
        require(originalSurface.get("matched").getAsInt() == 9 && originalCenter.get("matched").getAsInt() == 1
                && originalPeak.get("matched").getAsInt() == 1,
                "Undo did not restore the fixture terrain");
        assertGold(mcp, "[24,122,24]");
        DesignTest.reclaim(context, mcp);
        clearFixture(context, mcp);

        var after = match(mcp, outerFrom, outerTo, "minecraft:air");
        require(after.get("matched").getAsInt() == 125 && after.get("different").getAsInt() == 0
                && after.get("unknown").getAsInt() == 0, "Terrain workflow fixture was not fully restored: " + after);
    }

    private static JsonObject args(String op, Integer y) {
        JsonObject args = new JsonObject();
        args.add("from", Values.point(REGION.min()));
        args.add("to", Values.point(REGION.max()));
        args.addProperty("op", op);
        if (y != null) {
            args.addProperty("y", y);
        }

        args.addProperty("block", "minecraft:stone");
        args.addProperty("surface", "minecraft:grass_block");
        return args;
    }

    static Prepared terrain(ServerPlayer player, JsonObject args) {
        return prepare(player, Terrain.plan(player, args, Map.of(), null).join());
    }

    static Prepared prepare(ServerPlayer player, BuildPlan plan) {
        if (!plan.paged()) {
            var draft = preparePage(player, plan);
            return new Prepared(draft.edits(), draft.dependencies(), draft.excluded());
        }

        var edits = new ArrayList<NativeBatch.Edit>();
        var dependencies = new LinkedHashMap<BlockPos, ObservedBlock>();
        var excluded = new LinkedHashMap<BlockPos, String>();
        while (true) {
            var next = plan.nextPage(() -> false);
            require(next.isDone(), "Terrain fixture chunks must already be loaded");
            if (!next.join()) {
                break;
            }
            if (plan.hasPage()) {
                var draft = preparePage(player, plan);
                edits.addAll(draft.edits());
                dependencies.putAll(draft.dependencies());
                excluded.putAll(draft.excluded());
            }
        }
        return new Prepared(edits, dependencies, excluded);
    }

    private static BuildPlan.Draft preparePage(ServerPlayer player, BuildPlan plan) {
        var view = plan.survey(player);
        require(view.isDone(), "Plan chunks must already be loaded");
        return plan.prepare(player, view.join());
    }

    private static JsonObject match(StdioClient mcp, String from, String to, String block) {
        return mcp.call("survey", """
                {"from":%s,"to":%s,"mode":"match","block":"%s"}
                """.formatted(from, to, block));
    }

    private static void assertGold(StdioClient mcp, String pos) {
        var marker = match(mcp, pos, pos, "minecraft:gold_block");
        require(marker.get("matched").getAsInt() == 1 && marker.get("different").getAsInt() == 0
                && marker.get("unknown").getAsInt() == 0, "Terrain action changed boundary or protected marker " + pos);
    }

    private static JsonObject awaitAction(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 40; i++) {
            var status = mcp.call("action", """
                    {"op":"status","action":"%s"}
                    """.formatted(id));
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running") && !phase.equals("stopping")) {
                return status;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Terrain workflow action timed out: " + id);
    }

    private static void clearFixture(ClientGameTestContext context, StdioClient mcp) {
        var clear = mcp.call("build", """
                {"label":"Clear terrain workflow fixture","options":{"pace":2048,"request":"%s"},
                 "parts":[{"block":"minecraft:air","from":[23,120,23],"to":[27,124,27]}]}
                """.formatted(UUID.randomUUID()));
        DesignTest.approve(context, mcp);
        var cleared = awaitAction(context, mcp, clear.get("action").getAsString());
        require(cleared.get("phase").getAsString().equals("complete")
                && cleared.get("changed").getAsInt() == 25,
                "Could not clear the terrain workflow fixture: " + cleared);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
