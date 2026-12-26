package me.bluefunny.atelier.test;

import java.util.List;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.protocol.Values;

final class SelectiveTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(SelectiveTest.class);
    private static final BlockPos DOOR = new BlockPos(11, 111, 5);
    private static final BlockPos OLDER_BLOCK = DOOR.west();
    private static final BlockPos MANUAL_BLOCK = DOOR.east(4);

    private SelectiveTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        server.runOnServer(game -> {
            var level = game.overworld();
            expectBlock(level, OLDER_BLOCK, Blocks.AIR.defaultBlockState(), "Before the older build");
            level.setBlock(DOOR.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
        });
        DesignTest.claimArea(context, mcp, OLDER_BLOCK, MANUAL_BLOCK.above());
        int region = context.computeOnClient(c -> AtelierClient.session().anchors().lastId());
        var older = mcp.call("build", """
                {"parts":[{"from":[10,111,5],"block":"quartz_block"}]}
                """);
        String olderId = older.get("action").getAsString();
        DesignTest.approve(context, mcp);
        check(context, mcp, olderId, 1, 0);
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        var draft = mcp.call("build", """
                {"parts":[{"from":[11,111,5],"block":"oak_door[half=lower]"},
                {"from":[13,111,5],"to":[14,111,5],"block":"stone"},
                {"from":[11,112,5],"block":"oak_door[half=upper]"}],"options":{"pace":1}}
                """);
        String id = draft.get("action").getAsString();
        DesignTest.approve(context, mcp);
        check(context, mcp, id, 4, 0);
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        var other = mcp.call("build", """
                {"parts":[{"from":[15,111,5],"block":"gold_block"}]}
                """);
        String otherId = other.get("action").getAsString();
        DesignTest.approve(context, mcp);
        check(context, mcp, otherId, 1, 0);
        HistoryProbe.awaitVerified(context);
        for (String op : List.of("undo", "redo", "replace_remaining")) {
            if (!mcp.rejectedAction("{\"op\":\"" + op + "\",\"action\":\"" + id + "\"}").has("isError")) {
                throw new AssertionError("Model gained access to player history");
            }
        }

        String firstUndo = undo(context, mcp, id, "undo", "[13,111,5]", 1, 0);
        requireError(context, """
                {"op":"replace_remaining","action":"%s","block":"glass"}
                """.formatted(firstUndo), "Undo and redo actions cannot be amended");
        requireError(context, """
                {"op":"undo","action":"%s"}
                """.formatted(firstUndo), "Use the original action for undo or redo");

        // The newer original is outside this area, and a different part of this action was already undone.
        implicit(context, mcp, id, "undo", "[14,111,5]");
        undo(context, mcp, id, "redo", "[14,111,5]", 1, 0);
        // An earlier undo is still eligible even though the latest step was a redo.
        implicit(context, mcp, id, "redo", "[13,111,5]");
        requireError(context, """
                {"op":"redo","area":{"from":[13,111,5],"to":[14,111,5]}}
                """, "Nothing to redo in this project");
        undo(context, mcp, id, "undo", "[13,111,5]", 1, 0);
        undo(context, mcp, id, "undo", "[11,111,5]", 0, 1);
        server.runOnServer(game -> {
            var level = game.overworld();
            expectDoor(level, "After area undo");
            expectBlock(level, DOOR.east(2), Blocks.AIR.defaultBlockState(), "After area undo");
            expectBlock(level, DOOR.east(3), Blocks.STONE.defaultBlockState(), "After area undo");
            expectBlock(level, MANUAL_BLOCK, Blocks.GOLD_BLOCK.defaultBlockState(), "After area undo");
            var upper = level.getBlockState(DOOR.above());
            // Change and restore only the upper revision, with shape updates suppressed for the fixture.
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(DOOR.above(), upper.cycle(DoorBlock.OPEN), flags);
            level.setBlock(DOOR.above(), upper, flags);
            expectDoor(level, "After restoring the upper door state");
        });
        SiteAuditTest.manualEdit(context, MANUAL_BLOCK, Blocks.GLASS);

        // The first default undo confirms the latest conflict and preserves its receipt.
        String failed = implicit(context, mcp, otherId, "{\"op\":\"undo\"}", 0, 1);
        expectConflict(actionDetails(mcp, failed), MANUAL_BLOCK, "changed since read");

        // The next action can undo its independent block; the linked door is left intact.
        String partial = implicit(context, mcp, id, "{\"op\":\"undo\"}", 1, 2);
        var partialDetails = actionDetails(mcp, partial);
        expectConflict(partialDetails, DOOR.above(), "changed since read");
        expectConflict(partialDetails, DOOR, "linked block changed");
        implicit(context, mcp, olderId, "{\"op\":\"undo\"}", 1, 0);
        String explicit = undo(context, mcp, otherId, "undo", "[15,111,5]", 0, 1);
        expectConflict(actionDetails(mcp, explicit), MANUAL_BLOCK, "changed since read");
        server.runOnServer(game -> {
            var level = game.overworld();
            expectDoor(level, "After default and explicit undo");
            expectBlock(level, DOOR.east(3), Blocks.AIR.defaultBlockState(), "After partial undo");
            expectBlock(level, MANUAL_BLOCK, Blocks.GLASS.defaultBlockState(), "After explicit undo");
            expectBlock(level, OLDER_BLOCK, Blocks.AIR.defaultBlockState(), "After advancing to older history");
            level.setBlock(MANUAL_BLOCK, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        });

        LOGGER.info("Atelier D selective history kept both door halves and reversed individual areas independently");
    }

    private static void expectDoor(ServerLevel level, String stage) {
        var door = Blocks.OAK_DOOR.defaultBlockState();
        expectBlock(level, DOOR, door.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), stage);
        expectBlock(level, DOOR.above(), door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), stage);
    }

    private static void expectBlock(ServerLevel level, BlockPos pos, BlockState expected, String stage) {
        var actual = level.getBlockState(pos);
        if (!expected.equals(actual)) {
            throw new AssertionError(
                    stage + " at " + pos.toShortString() + ": expected " + expected + ", saw " + actual);
        }
    }

    private static JsonObject actionDetails(StdioClient mcp, String id) {
        return mcp.call("action", """
                {"op":"details","action":"%s"}
                """.formatted(id));
    }

    private static void expectConflict(JsonObject details, BlockPos pos, String reason) {
        for (var value : details.getAsJsonArray("conflicts")) {
            var conflict = value.getAsJsonObject();
            if (pos.equals(Values.point(conflict, "at")) && reason.equals(conflict.get("reason").getAsString())) {
                return;
            }
        }

        throw new AssertionError("Expected " + reason + " at " + pos.toShortString() + ": " + details);
    }

    private static String undo(ClientGameTestContext context, StdioClient mcp, String id, String operation,
            String from, int changed, int skipped) {
        var receipt = HistoryProbe.playerAction(context, """
                {"op":"%s","action":"%s","area":{"from":%s}}
                """.formatted(operation, id, from));
        String action = receipt.get("action").getAsString();
        check(context, mcp, action, changed, skipped);
        return action;
    }

    private static void implicit(ClientGameTestContext context, StdioClient mcp, String original, String operation,
            String from) {
        implicit(context, mcp, original, """
                {"op":"%s","area":{"from":%s}}
                """.formatted(operation, from), 1, 0);
    }

    private static String implicit(ClientGameTestContext context, StdioClient mcp, String original, String request,
            int changed, int skipped) {
        var receipt = HistoryProbe.playerAction(context, request);
        String id = receipt.get("action").getAsString();
        check(context, mcp, id, changed, skipped);
        var parameters = mcp.call("action", """
                {"op":"parameters","action":"%s"}
                """.formatted(id));
        if (!original.equals(parameters.get("action").getAsString())) {
            throw new AssertionError("Implicit restoration points to the wrong original action: " + parameters);
        }
        return id;
    }

    private static void requireError(ClientGameTestContext context, String args, String message) {
        var failure = HistoryProbe.playerAction(context, args);
        if (!failure.has("error")
                || !failure.toString().contains(message)) {
            throw new AssertionError("Expected history to reject " + args + " with " + message + ": " + failure);
        }
    }

    private static void check(ClientGameTestContext context, StdioClient mcp, String id, int changed, int skipped) {
        for (int attempt = 0; attempt < 40; attempt++) {
            var current = mcp.call("action", """
                    {"op":"status","action":"%s"}
                    """.formatted(id));
            String phase = current.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                if (current.get("changed").getAsInt() != changed || current.get("skipped").getAsInt() != skipped) {
                    throw new AssertionError("Incorrect selective undo: " + current);
                }

                return;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Selective undo timed out");
    }
}
