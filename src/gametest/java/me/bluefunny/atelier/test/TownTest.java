package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.Map;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Deterministic tool-level checks; aesthetic and model decisions require separate review. */
final class TownTest {
    private TownTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        BlockBox area = BlockBox.of(new BlockPos(-8, 92, -10), new BlockPos(30, 104, 28));
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var box : new BlockBox[]{
                    BlockBox.of(new BlockPos(-5, 92, -5), new BlockPos(5, 99, 0)),
                    BlockBox.of(new BlockPos(0, 95, 13), new BlockPos(12, 96, 13)),
                    BlockBox.of(new BlockPos(14, 94, 20), new BlockPos(20, 97, 21))}) {
                for (var pos : box) {
                    require(level.getBlockState(pos).isAir(), "Town fixture is not empty at " + pos);
                }
            }
            level.setBlock(new BlockPos(0, 94, 0), Blocks.OAK_DOOR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(0, 95, 0), Blocks.OAK_DOOR.defaultBlockState()
                    .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 2);
            level.setBlock(new BlockPos(8, 94, 0), Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            level.setBlock(new BlockPos(9, 94, 0), Blocks.DIAMOND_BLOCK.defaultBlockState(), 2);
            level.setBlock(new BlockPos(0, 95, 13), Blocks.OAK_PLANKS.defaultBlockState(), 2);
            level.setBlock(new BlockPos(1, 95, 13), Blocks.GLASS.defaultBlockState(), 2);
            level.setBlock(new BlockPos(2, 95, 13), Blocks.OAK_STAIRS.defaultBlockState()
                    .setValue(StairBlock.FACING, Direction.NORTH), 2);
        });
        Map<BlockPos, BlockState> before = snapshot(server, area);
        var first = mcp.call("survey", """
                {"from":[-5,92,-5],"to":[-3,99,-3],"mode":"clearance"}
                """);
        var second = mcp.call("survey", """
                {"from":[3,92,-5],"to":[5,99,-3],"mode":"clearance"}
                """);
        require(first.get("clear").getAsInt() == 72 && second.get("clear").getAsInt() == 72,
                "Tower candidates were not both clear");
        require(before.equals(snapshot(server, area)), "Comparing candidates changed the world");

        var stale = mcp.call("build", """
                {"preview":true,"options":{"depends":[[0,94,0]]},
                 "parts":[{"from":[0,93,-2],"to":[0,93,-1],"block":"stone_bricks"}]}
                """);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(new BlockPos(0, 94, 0), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(0, 95, 0), Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(3, 94, 0), Blocks.OAK_DOOR.defaultBlockState(), 2);
            level.setBlock(new BlockPos(3, 95, 0), Blocks.OAK_DOOR.defaultBlockState()
                    .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 2);
        });
        String staleId = stale.get("action").getAsString();
        mcp.call("action", "{\"op\":\"start\",\"action\":\"" + staleId + "\"}");
        JsonObject stopped = await(context, mcp, staleId);
        require(stopped.get("phase").getAsString().equals("stopped") && stopped.get("changed").getAsInt() == 0
                && stopped.has("reason") && stopped.get("reason").getAsString().contains("reference point")
                && me.bluefunny.atelier.protocol.Values.point(stopped, "referencePoint").equals(new BlockPos(0, 94, 0))
                && !stopped.get("referenceUnloaded").getAsBoolean(),
                "Moved door did not invalidate the old approach: " + stopped);
        finish(context, mcp, "build", """
                {"options":{"depends":[[3,94,0]]},
                 "parts":[{"from":[3,93,-2],"to":[3,93,-1],"block":"stone_bricks"}]}
                """);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(0, 94, 0)).isAir()
                    && level.getBlockState(new BlockPos(0, 93, -1)).isAir()
                    && level.getBlockState(new BlockPos(3, 94, 0)).is(Blocks.OAK_DOOR)
                    && level.getBlockState(new BlockPos(3, 93, -1)).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(new BlockPos(8, 94, 0)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(9, 94, 0)).is(Blocks.DIAMOND_BLOCK),
                    "New approach changed the old doorway or neighbouring structures");
        });

        finish(context, mcp, "stamp", """
                {"source":{"from":[0,95,13],"to":[2,95,13]},"at":[5,95,13]}
                """);
        finish(context, mcp, "build", """
                {"parts":[{"from":[10,95,13],"to":[10,96,13],"block":"oak_planks"},
                          {"from":[11,96,13],"block":"glass"},
                          {"from":[12,96,13],"block":"oak_stairs[facing=north]"}]}
                """);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int x = 0; x < 3; x++) {
                require(level.getBlockState(new BlockPos(x, 95, 13))
                        .equals(level.getBlockState(new BlockPos(x + 5, 95, 13))),
                        "Copied window state or orientation differs at " + x);
            }
            require(level.getBlockState(new BlockPos(10, 96, 13)).is(Blocks.OAK_PLANKS)
                    && level.getBlockState(new BlockPos(11, 96, 13)).is(Blocks.GLASS)
                    && level.getBlockState(new BlockPos(12, 96, 13)).is(Blocks.OAK_STAIRS)
                    && level.getBlockState(new BlockPos(11, 95, 13)).isAir(),
                    "Reference-inspired example lost its palette or different layout");
        });

        String old = finish(context, mcp, "build", """
                {"label":"Old arch","parts":[
                 {"from":[15,94,20],"block":"stone_bricks"},{"from":[16,95,20],"block":"stone_bricks"},
                 {"from":[17,96,20],"block":"stone_bricks"},{"from":[18,95,20],"block":"stone_bricks"},
                 {"from":[19,94,20],"block":"stone_bricks"}]}
                """);
        JsonObject saved = mcp.call("action", "{\"op\":\"parameters\",\"action\":\"" + old + "\"}");
        finish(context, mcp, "build", """
                {"parts":[{"from":[16,95,20],"block":"air"},{"from":[17,96,20],"block":"air"},
                 {"from":[18,95,20],"block":"air"},{"from":[16,96,20],"to":[18,96,20],"block":"stone_bricks"}]}
                """);
        finish(context, mcp, "build", """
                {"parts":[{"from":[15,97,21],"to":[19,97,21],"block":"iron_block"}]}
                """);
        server.runOnServer(game -> game.overworld().setBlock(new BlockPos(14, 94, 20),
                Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        finish(context, mcp, "build", """
                {"parts":[{"from":[16,96,20],"block":"air"},{"from":[18,96,20],"block":"air"}]}
                """);
        JsonObject restore = new JsonObject();
        restore.add("parts", saved.getAsJsonArray("parts"));
        restore.addProperty("label", "Restore the previous arch");
        finish(context, mcp, "build", restore.toString());
        server.runOnServer(game -> {
            var level = game.overworld();
            int[][] arch = {{15, 94}, {16, 95}, {17, 96}, {18, 95}, {19, 94}};
            for (int[] point : arch) {
                require(level.getBlockState(new BlockPos(point[0], point[1], 20)).is(Blocks.STONE_BRICKS),
                        "Old arch geometry was not restored");
            }
            require(level.getBlockState(new BlockPos(16, 96, 20)).isAir()
                    && level.getBlockState(new BlockPos(18, 96, 20)).isAir()
                    && level.getBlockState(new BlockPos(14, 94, 20)).is(Blocks.GOLD_BLOCK),
                    "Rework retained the new arch or overwrote the hand-built bridgehead");
            for (int x = 15; x <= 19; x++) {
                require(level.getBlockState(new BlockPos(x, 97, 21)).is(Blocks.IRON_BLOCK), "Railing changed");
            }
        });
        server.runOnServer(game -> game.overworld().setBlock(new BlockPos(15, 94, 20),
                Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        var seam = mcp.call("build", """
                {"parts":[{"from":[15,94,20],"block":"stone_bricks"},
                          {"from":[20,94,20],"block":"stone_bricks"}]}
                """);
        require(seam.has("excludedTotal") && seam.get("excludedTotal").getAsInt() == 1
                && seam.getAsJsonArray("excluded").get(0).getAsJsonObject().getAsJsonArray("at")
                        .toString().equals("[15,94,20]"),
                "Changed seam was not identified: " + seam);
        var seamStatus = await(context, mcp, seam.get("action").getAsString());
        require(seamStatus.get("phase").getAsString().equals("complete")
                && seamStatus.get("changed").getAsInt() == 1, "Unrelated seam work did not finish: " + seamStatus);
        server.runOnServer(game -> require(game.overworld().getBlockState(new BlockPos(15, 94, 20))
                .is(Blocks.GOLD_BLOCK), "Conflicting bridgehead was overwritten"));
    }

    private static Map<BlockPos, BlockState> snapshot(TestServerContext server, BlockBox area) {
        return server.computeOnServer(game -> {
            Map<BlockPos, BlockState> states = new HashMap<>();
            for (var pos : area) {
                states.put(pos.immutable(), game.overworld().getBlockState(pos));
            }
            return states;
        });
    }

    private static String finish(ClientGameTestContext context, StdioClient mcp, String tool, String arguments) {
        var receipt = mcp.call(tool, arguments);
        require(!receipt.has("excludedTotal") || receipt.get("excludedTotal").getAsInt() == 0,
                "Town edit excluded cells: " + receipt);
        String id = receipt.get("action").getAsString();
        var status = await(context, mcp, id);
        require(status.get("phase").getAsString().equals("complete") && status.get("skipped").getAsInt() == 0
                && status.get("unconfirmed").getAsInt() == 0, "Town edit failed: " + status);
        return id;
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 120; i++) {
            var status = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
            String phase = status.get("phase").getAsString();
            if (!phase.equals("running") && !phase.equals("queued") && !phase.equals("preview")) {
                return status;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Town edit timed out: " + id);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
