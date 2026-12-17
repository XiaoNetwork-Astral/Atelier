package me.bluefunny.atelier.test;

import java.util.UUID;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.Terrain;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class TerrainTest {
    private static final BlockBox REGION = BlockBox.of(new BlockPos(10, 120, 24), new BlockPos(12, 127, 26));

    private TerrainTest() {
    }

    public static void run(ServerPlayer player) {
        var level = player.level();
        largePlane(player);
        var original = new java.util.LinkedHashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
        for (BlockPos pos : REGION) {
            var state = level.getBlockState(pos);
            require(state.isAir(), "Terrain test requires an empty isolated region at " + pos.toShortString());
            original.put(pos.immutable(), state);
        }
        try {
            for (int z = 24; z <= 26; z++) {
                for (int x = 10; x <= 12; x++) {
                    int height = x == 11 && z == 25 ? 126 : 121;
                    for (int y = 120; y < height; y++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState(), 2);
                    }
                    level.setBlock(new BlockPos(x, height, z), Blocks.GRASS_BLOCK.defaultBlockState(), 2);
                }
            }

            JsonObject smoothArgs = args("smooth", null);
            JsonObject protectedCell = new JsonObject();
            protectedCell.add("from", Values.point(new BlockPos(10, 122, 24)));
            protectedCell.add("to", Values.point(new BlockPos(10, 122, 24)));
            var protections = new com.google.gson.JsonArray();
            protections.add(protectedCell);
            smoothArgs.add("protect", protections);
            BuildPlan smooth = completed(Terrain.plan(player, smoothArgs));
            var smoothDraft = draft(player, smooth);
            for (int z = 24; z <= 26; z++) {
                for (int x = 10; x <= 12; x++) {
                    BlockPos top = new BlockPos(x, 122, z);
                    if (top.equals(new BlockPos(10, 122, 24))) {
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
            require(smoothDraft.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(11, 126, 25))
                    && edit.target().state().isAir()), "Smooth operation did not remove the central peak");

            BuildPlan levelPlan = completed(Terrain.plan(player, args("level", 123)));
            var levelDraft = draft(player, levelPlan);
            for (int z = 24; z <= 26; z++) {
                for (int x = 10; x <= 12; x++) {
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
            BuildPlan noiseFirst = completed(Terrain.plan(player, noiseArgs));
            BuildPlan noiseSecond = completed(Terrain.plan(player, noiseArgs));
            require(draft(player, noiseFirst).edits().equals(draft(player, noiseSecond).edits()),
                    "Noise operation was not deterministic for a fixed seed");

            JsonObject slopeArgs = args("slope", null);
            slopeArgs.add("start", Values.point(new BlockPos(10, 121, 24)));
            slopeArgs.add("end", Values.point(new BlockPos(12, 123, 24)));
            var slope = draft(player, completed(Terrain.plan(player, slopeArgs)));
            require(slope.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(11, 122, 24))
                    && edit.target().state().is(Blocks.GRASS_BLOCK)), "Slope did not interpolate midpoint");
            require(slope.edits().stream().anyMatch(edit -> edit.pos().equals(new BlockPos(12, 123, 24))
                    && edit.target().state().is(Blocks.GRASS_BLOCK)), "Slope did not reach endpoint");

            BlockPos chest = new BlockPos(11, 122, 25);
            BlockPos water = new BlockPos(10, 122, 24);
            BlockPos flower = new BlockPos(12, 122, 24);
            level.setBlock(chest, Blocks.CHEST.defaultBlockState(), 2);
            level.setBlock(water, Blocks.WATER.defaultBlockState(), 2);
            level.setBlock(flower, Blocks.DANDELION.defaultBlockState(), 2);
            var shore = draft(player, completed(Terrain.plan(player, args("level", 123))));
            require(shore.excluded().containsKey(chest) && shore.excluded().containsKey(water)
                    && shore.excluded().containsKey(flower), "Sensitive column positions were not reported");
            require(shore.edits().stream().noneMatch(edit -> (edit.pos().getX() == 11 && edit.pos().getZ() == 25)
                    || (edit.pos().getX() == 10 && edit.pos().getZ() == 24)
                    || (edit.pos().getX() == 12 && edit.pos().getZ() == 24)), "Sensitive column was modified");
            require(!shore.edits().isEmpty(), "Safe columns should still proceed");
        } finally {
            for (var entry : original.entrySet()) {
                level.setBlock(entry.getKey(), entry.getValue(), 2);
            }
        }
    }

    private static void largePlane(ServerPlayer player) {
        var level = player.level();
        var area = BlockBox.of(new BlockPos(32, 120, 32), new BlockPos(47, 122, 47));
        var original = new java.util.LinkedHashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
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
            var plan = completed(Terrain.plan(player, args));
            var draft = draft(player, plan);
            require(draft.edits().size() == 256 && draft.dependencies().isEmpty(),
                    "16x16 leveling should produce 256 independent edits");
            var stale = draft.edits().getFirst();
            var other = draft.edits().get(1);
            require(stale.support() != null && other.support() != null, "Raised columns need support snapshots");
            level.setBlock(stale.support().pos(), Blocks.DIRT.defaultBlockState(), 2);
            require(!stale.support().observed().equals(me.bluefunny.atelier.edit.ObservedBlock.read(
                    level.getChunkAt(stale.support().pos()), stale.support().pos())),
                    "Changed support was not detected");
            require(other.support().observed().equals(me.bluefunny.atelier.edit.ObservedBlock.read(
                    level.getChunkAt(other.support().pos()), other.support().pos())), "Unchanged support became stale");
            var action = new me.bluefunny.atelier.edit.BuildAction(UUID.randomUUID(), player.getUUID(), "test",
                    "terrain",
                    16, draft.edits(), draft.dependencies());
            action.replaceRemaining(me.bluefunny.atelier.edit.BlockImage.of(Blocks.GRASS_BLOCK.defaultBlockState()));
            require(action.edits().getFirst().support().equals(stale.support()), "Material replacement lost support");

            args.addProperty("block", "minecraft:air");
            try {
                Terrain.plan(player, args);
                throw new AssertionError("Air accepted as terrain filler");
            } catch (IllegalArgumentException expected) {
                // Terrain filling requires a solid material.
            }
            args.addProperty("block", "minecraft:stone");
            args.addProperty("y", 120);
            level.setBlock(stale.support().pos(), Blocks.STONE.defaultBlockState(), 2);
            var unchanged = completed(Terrain.plan(player, args));
            require(draft(player, unchanged).edits().isEmpty(), "Unchanged terrain created a synthetic edit");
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

        String fixtureId = null;
        String terrainId = null;
        try {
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
            fixtureId = fixture.get("action").getAsString();
            var fixtureDone = awaitAction(context, mcp, fixtureId);
            require(fixtureDone.get("phase").getAsString().equals("complete")
                    && fixtureDone.get("changed").getAsInt() == 25,
                    "Could not prepare terrain fixture: " + fixtureDone);

            var receipt = mcp.call("terrain",
                    """
                            {"from":[24,120,24],"to":[26,124,26],
                             "op":"level","y":122,"block":"minecraft:stone",
                             "options":{"label":"Level bounded terrain","pace":2048,"request":"%s","surface":"minecraft:moss_block",
                               "protect":[{"from":[24,122,24],"to":[24,122,24]}]}}
                            """
                            .formatted(UUID.randomUUID()));
            terrainId = receipt.get("action").getAsString();
            require(receipt.get("excludedTotal").getAsInt() == 1,
                    "Terrain action did not report its protected cell: " + receipt);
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

            var undo = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(terrainId));
            var undone = awaitAction(context, mcp, undo.get("action").getAsString());
            require(undone.get("phase").getAsString().equals("complete")
                    && undone.get("changed").getAsInt() == 9,
                    "Could not undo the terrain action: " + undone);
            terrainId = null;

            var preview = mcp.call("terrain",
                    """
                            {"from":[24,120,24],"to":[26,124,26],
                             "op":"level","y":122,"block":"minecraft:stone",
                             "options":{"label":"Terrain support conflict","preview":true,"pace":2048,"request":"%s","surface":"minecraft:moss_block",
                               "protect":[{"from":[24,122,24],"to":[24,122,24]}]}}
                            """
                            .formatted(UUID.randomUUID()));
            String conflictId = preview.get("action").getAsString();
            String supportEditId = null;
            boolean conflictStarted = false;
            try {
                var changeSupport = mcp.call("build", """
                        {"label":"Change one support","options":{"pace":2048,"request":"%s"},
                         "parts":[{"block":"minecraft:dirt","from":[25,121,24]}]}
                        """.formatted(UUID.randomUUID()));
                supportEditId = changeSupport.get("action").getAsString();
                require(awaitAction(context, mcp, supportEditId).get("changed").getAsInt() == 1,
                        "Could not change terrain support");
                mcp.call("action", "{\"op\":\"start\",\"action\":\"" + conflictId + "\"}");
                conflictStarted = true;
                var conflict = awaitAction(context, mcp, conflictId);
                require(conflict.get("phase").getAsString().equals("conflict")
                        && conflict.get("skipped").getAsInt() == 1,
                        "One changed support must conflict locally: " + conflict);
                require(match(mcp, "[25,122,24]", "[25,122,24]", "minecraft:air")
                        .get("matched").getAsInt() == 1, "Changed column was overwritten");
                require(match(mcp, "[26,122,24]", "[26,122,24]", "minecraft:moss_block")
                        .get("matched").getAsInt() == 1, "Unrelated column did not proceed");
            } finally {
                try {
                    if (conflictStarted)
                        restoreAction(context, mcp, conflictId);
                } finally {
                    if (supportEditId != null)
                        restoreAction(context, mcp, supportEditId);
                }
            }

            var originalSurface = match(mcp, "[24,121,24]", "[26,121,26]", "minecraft:moss_block");
            var originalCenter = match(mcp, "[25,122,25]", "[25,122,25]", "minecraft:stone");
            var originalPeak = match(mcp, "[25,123,25]", "[25,123,25]", "minecraft:moss_block");
            require(originalSurface.get("matched").getAsInt() == 9 && originalCenter.get("matched").getAsInt() == 1
                    && originalPeak.get("matched").getAsInt() == 1,
                    "Undo did not restore the fixture terrain");
            assertGold(mcp, "[24,122,24]");
        } finally {
            try {
                if (terrainId != null) {
                    restoreAction(context, mcp, terrainId);
                }
            } finally {
                if (fixtureId != null) {
                    clearFixture(context, mcp, fixtureId);
                }
            }
        }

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

    private static BuildPlan completed(java.util.concurrent.CompletableFuture<BuildPlan> future) {
        require(future.isDone(), "Fixture chunks must already be loaded");
        return future.join();
    }

    private static BuildPlan.Draft draft(ServerPlayer player, BuildPlan plan) {
        var view = WorldSurvey.read(player, plan.bounds(), false);
        require(view.isDone(), "Plan chunks must already be loaded");
        return plan.prepare(player, view.join(), pos -> false);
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

    private static void restoreAction(ClientGameTestContext context, StdioClient mcp, String id) {
        var status = mcp.call("action", """
                {"op":"status","action":"%s"}
                """.formatted(id));
        String phase = status.get("phase").getAsString();
        if (phase.equals("queued") || phase.equals("running") || phase.equals("stopping")) {
            mcp.call("action", """
                    {"op":"stop","action":"%s"}
                    """.formatted(id));
            awaitAction(context, mcp, id);
        }
        var inverse = mcp.call("action", """
                {"op":"undo","action":"%s"}
                """.formatted(id));
        awaitAction(context, mcp, inverse.get("action").getAsString());
    }

    private static void clearFixture(ClientGameTestContext context, StdioClient mcp, String fixtureId) {
        var status = mcp.call("action", """
                {"op":"status","action":"%s"}
                """.formatted(fixtureId));
        String phase = status.get("phase").getAsString();
        if (phase.equals("queued") || phase.equals("running") || phase.equals("stopping")) {
            mcp.call("action", """
                    {"op":"stop","action":"%s"}
                    """.formatted(fixtureId));
            awaitAction(context, mcp, fixtureId);
        }
        var clear = mcp.call("build", """
                {"label":"Clear terrain workflow fixture","options":{"pace":2048,"request":"%s"},
                 "parts":[{"block":"minecraft:air","from":[23,120,23],"to":[27,124,27]}]}
                """.formatted(UUID.randomUUID()));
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
