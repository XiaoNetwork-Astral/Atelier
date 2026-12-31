package me.bluefunny.atelier.test;

import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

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
        int region = DesignTest.claimArea(context, mcp, OLDER_BLOCK, MANUAL_BLOCK.above());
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
        int beforeCrop = mcp.call("action", "{\"op\":\"list\"}").get("total").getAsInt();
        requireError(context, """
                {"op":"undo","action":"%s","area":{"from":[11,111,5]}}
                """.formatted(id), "No recorded changes to restore in this area");
        if (mcp.call("action", "{\"op\":\"list\"}").get("total").getAsInt() != beforeCrop) {
            throw new AssertionError("An undo of half a door registered a history action");
        }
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

        DesignTest.release(context, mcp);
        hiddenProtection(context, server, mcp);

        LOGGER.info("Atelier D selective history kept both door halves and reversed individual areas independently");
    }

    private static void hiddenProtection(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var visible = DOOR.above(40);
        var filtered = visible.east(2);
        var tail = visible.east(4);
        var hidden = visible.south(2);
        var protectedArea = BlockBox.of(hidden, hidden.east());
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : List.of(visible, tail, filtered, hidden, hidden.east())) {
                expectBlock(level, pos, Blocks.AIR.defaultBlockState(), "Before private protection fixture");
            }
            level.setBlock(filtered, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        });

        try {
            HistoryProbe.privateArea(context, protectedArea);
            DesignTest.claimArea(context, mcp, visible, tail);
            mcp.reread(visible, tail);
            var draft = mcp.call("build", """
                    {"options":{"pace":1,"interval":25},"protect":[%s],"parts":[
                     {"from":%s,"block":"stone"},{"from":%s,"block":"stone"},
                     {"from":%s,"block":"bricks","only":"air"},{"from":%s,"block":"gold_block"}]}
                    """.formatted(Values.box(protectedArea), Values.point(visible), Values.point(tail),
                    Values.point(filtered), Values.point(hidden)));
            var id = Values.required(draft, "action");
            var details = actionDetails(mcp, id);
            if (draft.get("planned").getAsInt() != 2 || draft.get("excludedTotal").getAsInt() != 1
                    || (draft.toString() + details).contains(Values.point(hidden).toString())) {
                throw new AssertionError(
                        "The private exclusion was exposed or the visible filter was lost: " + details);
            }

            DesignTest.approve(context, mcp);
            context.waitFor(client -> client.level.getBlockState(visible).is(Blocks.STONE), 100);
            server.runOnServer(game -> {
                var level = game.overworld();
                expectBlock(level, tail, Blocks.AIR.defaultBlockState(), "Before the delayed visible write");
                level.setBlock(visible, Blocks.GLASS.defaultBlockState(), Block.UPDATE_ALL);
            });
            check(context, mcp, id, 2, 0);
            var report = protectionReport(context, mcp);
            var differences = report.getAsJsonArray("differences");
            if (report.get("remaining").getAsInt() != 1 || differences.size() != 1
                    || !visible.equals(Values.point(differences.get(0).getAsJsonObject(), "at"))) {
                throw new AssertionError("Verification exposed a private or non-approved target: " + report);
            }

            HistoryProbe.privateArea(context, null);
            DesignTest.claimArea(context, mcp, hidden, hidden.east());
            mcp.reread(hidden, hidden.east());
            mcp.reread(visible, tail);
            var decision = mcp.call("action", """
                    {"op":"repair_replan","ticket":"%s","positions":[%s],"reason":"Change the visible target"}
                    """.formatted(Values.required(report, "ticket"), Values.point(visible)));
            if (!Values.flag(decision, "replan", false)) {
                throw new AssertionError("The visible target did not obtain a replan: " + decision);
            }

            for (var protectedPoint : List.of(hidden, hidden.east())) {
                var denied = mcp.raw("build", """
                        {"parts":[{"from":%s,"block":"quartz_block"},{"from":%s,"block":"gold_block"}]}
                        """.formatted(Values.point(visible), Values.point(protectedPoint)));
                if (!Values.flag(denied, "isError", false)
                        || !denied.toString().contains("Repair cannot override original protections")) {
                    throw new AssertionError("Restoring access removed an original protection: " + denied);
                }
            }

            var correction = mcp.call("build", """
                    {"parts":[{"from":%s,"block":"quartz_block"},{"from":%s,"block":"bricks"}]}
                    """.formatted(Values.point(visible), Values.point(filtered)));
            DesignTest.approve(context, mcp);
            check(context, mcp, Values.required(correction, "action"), 2, 0);
            HistoryProbe.awaitVerified(context);
            server.runOnServer(game -> {
                var level = game.overworld();
                expectBlock(level, visible, Blocks.QUARTZ_BLOCK.defaultBlockState(), "After correction");
                expectBlock(level, filtered, Blocks.BRICKS.defaultBlockState(), "The former only filter was temporary");
                expectBlock(level, hidden, Blocks.AIR.defaultBlockState(),
                        "The formerly private target stayed protected");
                expectBlock(level, hidden.east(), Blocks.AIR.defaultBlockState(),
                        "Original protected geometry was kept");
            });
            DesignTest.release(context, mcp);
        } finally {
            HistoryProbe.privateArea(context, null);
            server.runOnServer(game -> {
                for (var pos : List.of(visible, filtered, tail, hidden, hidden.east())) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
            });
        }
    }

    private static JsonObject protectionReport(ClientGameTestContext context, StdioClient mcp) {
        for (int attempt = 0; attempt < 80; attempt++) {
            var reply = mcp.raw("context", "{}");
            if (reply.getAsJsonArray("content").size() > 1) {
                for (var value : StdioClient.read(reply, 1).getAsJsonArray("playerMessages")) {
                    String text = Values.required(value.getAsJsonObject(), "text");
                    if (text.contains("自动验收")) {
                        return JsonParser.parseString(text.substring(text.indexOf('{'))).getAsJsonObject();
                    }
                }
            }
            context.waitTick();
        }
        throw new AssertionError("No verification report for the private protection fixture");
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
