package me.bluefunny.atelier.test;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

/** A scripted bridge through the ordinary MCP connection, not a model or usability test. */
final class FirstBuildTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(FirstBuildTest.class);
    private static final BlockBox AREA = BlockBox.of(new BlockPos(30, 117, 0), new BlockPos(34, 120, 10));
    private static final BlockPos KEEP = new BlockPos(32, 120, 5);
    private static final BlockPos OUTSIDE = new BlockPos(29, 120, 5);

    private FirstBuildTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (var pos : AREA) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            }
            level.setBlock(KEEP, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            level.setBlock(OUTSIDE, Blocks.DIAMOND_BLOCK.defaultBlockState(), 2);
        });
        var outside = mcp.raw("build", """
                {"inside":{"from":[30,117,0],"to":[34,120,10]},
                 "parts":[{"block":"birch_planks","from":[29,120,5]}]}
                """);
        require(outside.has("isError") && outside.get("isError").getAsBoolean(),
                "An out-of-bound bridge part was accepted: " + outside);
        GameMeasurements.baseline(context, "bridge-baseline");
        long start = System.nanoTime();
        mcp.beginCounts();
        GameMeasurements.begin("bridge-preview-build-undo");
        try {
            var preview = mcp.call("build", """
                    {"label":"Five-wide bridge with approaches","preview":true,
                     "inside":{"from":[30,117,0],"to":[34,120,10]},"protect":["gold_block"],
                     "parts":[
                       {"block":"birch_planks","from":[30,120,1],"to":[34,120,9]},
                       {"block":"stone_bricks","from":[30,117,3],"to":[30,119,3]},
                       {"block":"stone_bricks","from":[34,117,7],"to":[34,119,7]},
                       {"block":"birch_planks","from":[30,119,0],"to":[34,119,0]},
                       {"block":"birch_planks","from":[30,119,10],"to":[34,119,10]}]}
                    """);
            require(preview.get("planned").getAsInt() == 60 && preview.get("excludedTotal").getAsInt() == 1,
                    "Combined bridge preview did not include all parts and the protected block: " + preview);
            assertWorld(world, false);
            String id = preview.get("action").getAsString();
            mcp.call("action", "{\"op\":\"start\",\"action\":\"" + id + "\"}");
            var built = await(context, mcp, id);
            require(built.get("phase").getAsString().equals("complete") && built.get("changed").getAsInt() == 60,
                    "Combined bridge did not complete: " + built);
            assertWorld(world, true);
            var undo = mcp.call("action", "{\"op\":\"undo\",\"action\":\"" + id + "\"}");
            var undone = await(context, mcp, undo.get("action").getAsString());
            require(undone.get("phase").getAsString().equals("complete") && undone.get("changed").getAsInt() == 60,
                    "Combined bridge undo did not complete: " + undone);
            assertWorld(world, false);
        } finally {
            GameMeasurements.end();
            LOGGER.info("Bridge: {} including checks, {} ms",
                    mcp.endCounts(), (System.nanoTime() - start) / 1_000_000);
        }
        serverBoundary(context, world, mcp);
    }

    private static void serverBoundary(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        var server = world.getServer();
        var settings = server.computeOnServer(game -> game.overworld().getWorldBorder().createSettings());
        try {
            server.runOnServer(game -> {
                var border = game.overworld().getWorldBorder();
                require(border.isWithinBounds(new BlockPos(34, 118, 5)), "Test requires an initially writable column");
            });
            var preview = mcp.call("build", """
                    {"label":"Server border check","preview":true,
                     "parts":[{"block":"birch_planks","from":[30,118,5],"to":[34,118,5]}]}
                    """);
            require(preview.get("planned").getAsInt() == 5,
                    "Border preview did not include all five cells: " + preview);
            server.runOnServer(game -> {
                var border = game.overworld().getWorldBorder();
                border.setCenter(0, 0);
                border.setSize(67);
                var player = game.getPlayerList().getPlayers().getFirst();
                require(border.isWithinBounds(player.blockPosition())
                        && border.isWithinBounds(new BlockPos(33, 118, 5))
                        && !border.isWithinBounds(new BlockPos(34, 118, 5)),
                        "Test border did not isolate only the last column while containing the player");
            });
            String id = preview.get("action").getAsString();
            mcp.call("action", "{\"op\":\"start\",\"action\":\"" + id + "\"}");
            var result = await(context, mcp, id);
            require(result.get("phase").getAsString().equals("conflict")
                    && result.get("changed").getAsInt() == 4 && result.get("skipped").getAsInt() == 1,
                    "Server border conflict was not reported: " + result);
            var details = mcp.call("action", "{\"op\":\"details\",\"action\":\"" + id + "\"}");
            var conflicts = details.getAsJsonArray("conflicts");
            require(conflicts.size() == 1
                    && conflicts.get(0).getAsJsonObject().getAsJsonArray("at").toString().equals("[34,118,5]")
                    && conflicts.get(0).getAsJsonObject().get("reason").getAsString().equals("outside build limits"),
                    "Server border conflict details differ: " + details);
            server.runOnServer(game -> {
                for (int x = 30; x <= 34; x++) {
                    var state = game.overworld().getBlockState(new BlockPos(x, 118, 5));
                    require(state.is(x == 34 ? Blocks.AIR : Blocks.BIRCH_PLANKS),
                            "Server border write mismatch at x=" + x);
                }
            });
            var undo = mcp.call("action", "{\"op\":\"undo\",\"action\":\"" + id + "\"}");
            var undone = await(context, mcp, undo.get("action").getAsString());
            require(undone.get("phase").getAsString().equals("complete") && undone.get("changed").getAsInt() == 4,
                    "Server border test undo failed: " + undone);
            assertWorld(world, false);
        } finally {
            server.runOnServer(game -> game.overworld().getWorldBorder().applySettings(settings));
        }
    }

    private static void assertWorld(TestSingleplayerContext world, boolean built) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (var pos : AREA) {
                var expected = Blocks.AIR;
                if (pos.equals(KEEP)) {
                    expected = Blocks.GOLD_BLOCK;
                } else if (built && ((pos.getY() == 120 && pos.getZ() >= 1 && pos.getZ() <= 9)
                        || (pos.getY() == 119 && (pos.getZ() == 0 || pos.getZ() == 10)))) {
                    expected = Blocks.BIRCH_PLANKS;
                } else if (built && pos.getY() < 120
                        && ((pos.getX() == 30 && pos.getZ() == 3) || (pos.getX() == 34 && pos.getZ() == 7))) {
                    expected = Blocks.STONE_BRICKS;
                }
                require(level.getBlockState(pos).is(expected), "Unexpected bridge block at " + pos);
            }
            require(level.getBlockState(OUTSIDE).is(Blocks.DIAMOND_BLOCK), "Bridge changed the outside marker");
        });
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 4; i++) {
            var status = mcp.call("action", "{\"op\":\"wait\",\"action\":\"" + id + "\"}");
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                return status;
            }
            context.waitTicks(4);
        }
        throw new AssertionError("Timed out waiting for bridge action " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
