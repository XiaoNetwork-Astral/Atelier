package me.bluefunny.atelier.test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.protocol.Values;

/** Checks mid-action steering, stop, readback and undo through the MCP tools. */
final class SteerTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(SteerTest.class);
    private static final BlockBox TEST_AREA = BlockBox.of(new BlockPos(-12, 130, -8), new BlockPos(28, 138, 30));
    private static final int STOP_TEST_INTERVAL = 32;

    private SteerTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        require(countNonAir(server, TEST_AREA) == 0, "Steer test area must start empty");
        exerciseDeck(context, server, mcp);
        exerciseStop(context, server, mcp, "Brush path",
                """
                        {"parts":[{"shape":"brush","brush":"sphere","radius":2,"height":2,
                          "points":[[-9,132,3],[-9,132,15],[-3,132,15]],"block":"minecraft:emerald_block"}],
                         "options":{"request":"%s","pace":8,"interval":%d}}
                        """.formatted(UUID.randomUUID(), STOP_TEST_INTERVAL),
                BlockBox.of(new BlockPos(-12, 130, 0), new BlockPos(0, 134, 20)), Blocks.EMERALD_BLOCK);
        exerciseStop(context, server, mcp, "Path",
                """
                        {"parts":[{"shape":"line","width":3,"height":1,"from":[2,134,22],"to":[22,134,22],
                          "block":"minecraft:lapis_block"}],
                         "options":{"request":"%s","pace":8,"interval":%d}}
                        """.formatted(UUID.randomUUID(), STOP_TEST_INTERVAL),
                BlockBox.of(new BlockPos(0, 134, 20), new BlockPos(24, 134, 26)), Blocks.LAPIS_BLOCK);
        exerciseStamp(context, server, mcp);
        exerciseLinkedGroupStop(context, server, mcp);
        exerciseLateMaterialChange(context, server, mcp);
        exerciseOverlappingHistory(context, server, mcp);
        require(countNonAir(server, TEST_AREA) == 0, "Steer test left blocks in its isolated area");
    }

    private static void exerciseDeck(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var session = AtelierClient.session();
        String previousDraft = context.computeOnClient(client -> {
            String draft = session.draft();
            session.draft("");
            return draft;
        });
        String instruction = "Use dark oak planks from block 31 onward.";
        String id = null;
        boolean restored = false;
        try {
            context.getInput().pressKey(GLFW.GLFW_KEY_Y);
            context.waitForScreen(AtelierScreen.class);
            context.getInput().typeChars(instruction);
            context.runOnClient(client -> require(instruction.equals(session.draft()), "Deck draft was not typed"));

            String request = UUID.randomUUID().toString();
            var receipt = mcp.call("build", """
                    {"label":"Steer a 200-block deck","parts":[
                      {"from":[0,130,0],"to":[9,130,19],"block":"minecraft:oak_planks"}],
                     "options":{"request":"%s","pace":30,"interval":16}}
                    """.formatted(request));
            id = receipt.get("action").getAsString();
            require(receipt.get("planned").getAsInt() == 200, "Expected a 10 by 20 deck: " + receipt);
            var firstBatch = awaitCheckpoint(context, mcp, id, 30);
            require(firstBatch.get("processed").getAsInt() == 30 && firstBatch.get("changed").getAsInt() == 30
                    && firstBatch.get("unconfirmed").getAsInt() == 0,
                    "The first 30 deck blocks were not confirmed: " + firstBatch);
            assertDeck(server, false);

            var submitted = context.computeOnClient(client -> {
                if (!(client.screen instanceof AtelierScreen screen)) {
                    throw new AssertionError("The Atelier chat closed before the ordinary message was sent");
                }
                session.anchors().add(new BlockPos(0, 130, 3));
                try {
                    var points = session.anchors().snapshot(client).getAsJsonArray("points");
                    long started = System.nanoTime();
                    require(screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0) && session.draft().isEmpty(),
                            "Enter did not submit the deck draft");
                    return new DeckSubmission(started, points);
                } finally {
                    session.anchors().undo();
                }
            });
            var reply = mcp.raw("context", "{}");
            double deliveryMillis = (System.nanoTime() - submitted.started()) / 1_000_000.0;
            require((!reply.has("isError") || !reply.get("isError").getAsBoolean())
                    && reply.getAsJsonArray("content").size() == 2,
                    "The ordinary MCP reply did not carry the submitted message: " + reply);
            var messages = StdioClient.read(reply, 1).getAsJsonArray("playerMessages");
            require(messages != null && messages.size() == 1, "Expected exactly one ordinary message: " + reply);
            var message = messages.get(0).getAsJsonObject();
            require(instruction.equals(message.get("text").getAsString())
                    && submitted.points().equals(message.getAsJsonObject("context").getAsJsonArray("points"))
                    && !submitted.points().equals(StdioClient.read(reply, 0).getAsJsonArray("points")),
                    "The ordinary message lost its text or submitted points: " + message);
            LOGGER.info("Steer ordinary message, scripted fixture: {} ms from Enter to stdio reply", deliveryMillis);

            // The fixture applies the explicit instruction after delivery using a fixed decision.
            var changed = readSingleToolResult(mcp.raw("action", """
                    {"op":"replace_remaining","action":"%s","block":"minecraft:dark_oak_planks"}
                    """.formatted(id)));
            var completed = awaitTerminal(context, mcp, id, 1_200);
            var deck = BlockBox.of(new BlockPos(0, 130, 0), new BlockPos(9, 130, 19));
            int additionalOld = counts(server, deck).getOrDefault(Blocks.OAK_PLANKS, 0) - 30;
            LOGGER.info("Steer scripted material change: {} old-material blocks beyond the 30 before submission",
                    additionalOld);
            readSingleToolResult(mcp.raw("context", "{}"));
            require(changed.get("processed").getAsInt() == 30 && changed.get("unconfirmed").getAsInt() == 0,
                    "Material change missed the confirmed batch boundary: " + changed);
            require(completed.get("phase").getAsString().equals("complete")
                    && completed.get("changed").getAsInt() == 200
                    && completed.get("skipped").getAsInt() == 0,
                    "Deck did not finish after the material change: " + completed);
            assertDeck(server, true);

            var inverse = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            var undone = awaitTerminal(context, mcp, inverse.get("action").getAsString(), 600);
            require(undone.get("phase").getAsString().equals("complete")
                    && undone.get("changed").getAsInt() == 200, "Could not undo the deck: " + undone);
            require(countNonAir(server, deck) == 0, "Deck undo left blocks behind");
            restored = true;
            LOGGER.info("Steer test changed the deck after 30 confirmed blocks, all 200 writes and undo verified");
        } finally {
            try {
                if (!restored && id != null) {
                    stopAndUndo(context, mcp, id);
                }
            } finally {
                context.runOnClient(client -> {
                    if (client.screen instanceof AtelierScreen screen) {
                        screen.onClose();
                    }
                    session.draft(previousDraft);
                });
            }
        }
    }

    private static void exerciseLateMaterialChange(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var deck = BlockBox.of(new BlockPos(17, 137, -6), new BlockPos(19, 137, -4));
        var area = BlockBox.of(new BlockPos(16, 137, -7), new BlockPos(20, 137, -3));
        var tail = new BlockPos(17, 137, -5);
        require(readBlocks(server, area).isEmpty(), "Late material change fixture must start empty");
        var receipt = mcp.call("build", """
                {"preview":true,"parts":[{"from":[17,137,-6],"to":[19,137,-4],"block":"birch_planks"}],
                 "options":{"pace":1,"interval":%d}}
                """.formatted(STOP_TEST_INTERVAL));
        String id = receipt.get("action").getAsString();
        String changeMaterial = """
                {"op":"replace_remaining","action":"%s","block":"%s"}
                """;
        try {
            require(!status(mcp, id).has("materialChange"), "Preview exposed a running action hint");
            var beforeStart = mcp.call("action", changeMaterial.formatted(id, "birch_planks"));
            require(!beforeStart.has("hint"), "Material change advised a repair before any dispatch: " + beforeStart);
            mcp.call("action", """
                    {"op":"start","action":"%s"}
                    """.formatted(id));
            // Model correction arrives after the first cell of the second row has already landed.
            var checkpoint = awaitCheckpoint(context, mcp, id, 4);
            require(checkpoint.get("changed").getAsInt() == 4 && checkpoint.has("materialChange")
                    && checkpoint.getAsJsonObject("materialChange").get("undispatchedPlacements").getAsInt() == 5,
                    "Running status did not identify the five pending placements: " + checkpoint);
            String amend = changeMaterial.formatted(id, "dark_oak_planks");
            var amended = mcp.call("action", amend);
            require(amended.has("hint"), "Material change omitted the advice for already confirmed writes: " + amended);
            var repeated = mcp.call("action", amend);
            require(amended.get("replaced").getAsInt() == 5 && repeated.get("replaced").getAsInt() == 0
                    && repeated.get("revisions").getAsInt() == 1,
                    "Changing the same targets twice added a revision or lost placements: " + repeated);
            var settled = awaitTerminal(context, mcp, id, 400);
            require(settled.get("phase").getAsString().equals("complete") && settled.get("changed").getAsInt() == 9
                    && !settled.has("materialChange"), "Original action did not complete all rows: " + settled);

            String birch = "minecraft:birch_planks";
            String darkOak = "minecraft:dark_oak_planks";
            var expected = new HashMap<BlockPos, String>();
            for (var pos : deck) {
                expected.put(pos.immutable(), pos.getZ() == -6 || pos.equals(tail) ? birch : darkOak);
            }
            require(readBlocks(server, area).equals(expected), "Original action changed the prefix or left a gap");
            var details = mcp.call("action", """
                    {"op":"details","action":"%s","options":{"offset":3,"limit":1}}
                    """.formatted(id));
            var written = details.getAsJsonArray("changes").get(0).getAsJsonObject();
            require(written.get("to").getAsString().equals(birch) && written.get("at").equals(Values.point(tail)),
                    "The original receipt did not identify the written tail: " + written);
            String repair = """
                    {"inside":{"from":[17,137,-6],"to":[19,137,-4]},
                     "parts":[{"from":[17,137,-6],"to":[19,137,-4],"block":"dark_oak_planks","only":"birch_planks"}],
                     "options":{"request":"%s","select":[{"positions":[%s]}]}}
                    """.formatted(UUID.randomUUID(), written.get("at"));
            String repairId = mcp.call("build", repair).get("action").getAsString();
            var repaired = awaitTerminal(context, mcp, repairId, 300);
            require(!id.equals(repairId) && repaired.get("phase").getAsString().equals("complete")
                    && repaired.get("changed").getAsInt() == 1
                    && mcp.call("build", repair).get("action").getAsString().equals(repairId)
                    && status(mcp, id).get("changed").getAsInt() == 9,
                    "Tail correction did not stay separate and idempotent: " + repaired);
            expected.put(tail, darkOak);
            require(readBlocks(server, area).equals(expected), "Tail correction touched other blocks or left a gap");

            var undoRepair = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(repairId));
            var repairUndone = awaitTerminal(context, mcp, undoRepair.get("action").getAsString(), 300);
            expected.put(tail, birch);
            boolean restored = readBlocks(server, area).equals(expected);
            LOGGER.info("Late material change repair undo: {} changes, {} conflicts, previous layout restored={}",
                    repairUndone.get("changed"), repairUndone.get("skipped"), restored);
            require(restored && repairUndone.get("changed").getAsInt() == 1
                    && repairUndone.get("skipped").getAsInt() == 0,
                    "Undoing the tail correction did not restore the original action layout: " + repairUndone);

            var undoOriginal = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            var originalUndone = awaitTerminal(context, mcp, undoOriginal.get("action").getAsString(), 300);
            var remaining = readBlocks(server, area);
            LOGGER.info("Late material change original undo: {} changes, {} conflicts, remaining blocks={}",
                    originalUndone.get("changed"), originalUndone.get("skipped"), remaining);
            require(remaining.isEmpty() && originalUndone.get("changed").getAsInt() == 9
                    && originalUndone.get("skipped").getAsInt() == 0,
                    "Undoing the original action after restoring its layout did not clear it: " + originalUndone);

            checkHistoryStep(context, mcp, "redo", id, null, 9, 0);
            require(readBlocks(server, area).equals(expected),
                    "Redoing the original action did not restore its layout");
            checkHistoryStep(context, mcp, "redo", repairId, null, 1, 0);
            expected.put(tail, darkOak);
            require(readBlocks(server, area).equals(expected),
                    "Redoing the correction did not restore the final layout");
        } finally {
            if (!isFinished(status(mcp, id))) {
                mcp.call("action", """
                        {"op":"stop","action":"%s"}
                        """.formatted(id));
                awaitTerminal(context, mcp, id, 300);
            }
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : deck) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            });
        }
    }

    private static void exerciseOverlappingHistory(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var first = new BlockPos(21, 137, -5);
        var middle = first.east();
        var covered = middle.east();
        var manual = covered.east();
        var area = BlockBox.of(first, manual);
        String stone = "minecraft:stone";
        String quartz = "minecraft:quartz_block";
        String gold = "minecraft:gold_block";
        require(readBlocks(server, area).isEmpty(), "Overlapping history fixture must start empty");
        try {
            String base = buildHistoryLayer(context, mcp, area, stone, 4);
            String overlay = buildHistoryLayer(context, mcp, area, quartz, 4);
            String cap = buildHistoryLayer(context, mcp, BlockBox.of(first), gold, 1);
            SiteAuditTest.manualEdit(context, manual, Blocks.GLASS);
            SiteAuditTest.manualEdit(context, manual, Blocks.QUARTZ_BLOCK);

            checkHistoryStep(context, mcp, "undo", overlay, BlockBox.of(middle), 1, 0);
            require(readBlocks(server, area)
                    .equals(Map.of(first, gold, middle, stone, covered, quartz, manual, quartz)),
                    "A partial undo of the overlay touched a cell outside its area");
            checkHistoryStep(context, mcp, "undo", base, BlockBox.of(first, covered), 1, 2);
            require(readBlocks(server, area).equals(Map.of(first, gold, covered, quartz, manual, quartz)),
                    "The out-of-order undo did not limit restoration to the exposed middle cell");

            checkHistoryStep(context, mcp, "undo", cap, null, 1, 0);
            require(readBlocks(server, area).equals(Map.of(first, quartz, covered, quartz, manual, quartz)),
                    "Undoing the cap did not expose the overlay below it");
            checkHistoryStep(context, mcp, "undo", overlay, null, 2, 1);
            require(readBlocks(server, area).equals(Map.of(first, stone, covered, stone, manual, quartz)),
                    "Undoing the exposed overlay did not preserve the player's same-material edit");
            checkHistoryStep(context, mcp, "undo", base, null, 2, 1);
            require(readBlocks(server, area).equals(Map.of(manual, quartz)),
                    "The base did not regain eligibility under the removed layers or overwrote the player's edit");
        } finally {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : area) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            });
        }
    }

    private static String buildHistoryLayer(ClientGameTestContext context, StdioClient mcp, BlockBox area, String block,
            int changed) {
        var part = Values.box(area);
        part.addProperty("block", block);
        String action = mcp.call("build", "{\"parts\":[" + part + "]}").get("action").getAsString();
        var settled = awaitTerminal(context, mcp, action, 300);
        require(settled.get("phase").getAsString().equals("complete") && settled.get("changed").getAsInt() == changed,
                "History layer did not settle: " + settled);
        return action;
    }

    private static void checkHistoryStep(ClientGameTestContext context, StdioClient mcp, String operation,
            String original, BlockBox area, int changed, int skipped) {
        var args = new JsonObject();
        args.addProperty("op", operation);
        args.addProperty("action", original);
        if (area != null) {
            args.add("area", Values.box(area));
        }
        String action = mcp.call("action", args.toString()).get("action").getAsString();
        var settled = awaitTerminal(context, mcp, action, 300);
        String phase = skipped == 0 ? "complete" : "conflict";
        require(settled.get("phase").getAsString().equals(phase) && settled.get("changed").getAsInt() == changed
                && settled.get("skipped").getAsInt() == skipped,
                "Expected " + operation + " of " + original + " to change " + changed + " cells with " + skipped
                        + " conflicts: " + settled);
    }

    private static JsonObject readSingleToolResult(JsonObject reply) {
        require((!reply.has("isError") || !reply.get("isError").getAsBoolean())
                && reply.getAsJsonArray("content").size() == 1,
                "Unexpected tool error or duplicate ordinary message: " + reply);
        return StdioClient.read(reply, 0);
    }

    private static void exerciseStop(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            String label, String arguments, BlockBox bounds, Block material) {
        var receipt = mcp.call("build", arguments);
        String id = receipt.get("action").getAsString();
        boolean restored = false;
        try {
            var stopped = stopAtFirstBatch(context, mcp, id);
            var actual = verifyStop(context, server, mcp, label, id, bounds, stopped);
            var expected = BlockStateParser.serialize(material.defaultBlockState());
            require(actual.values().stream().allMatch(expected::equals), label + " used an unexpected material");
            undoConfirmed(context, server, mcp, label, id, bounds, actual.size());
            restored = true;
        } finally {
            if (!restored) {
                stopAndUndo(context, mcp, id);
            }
        }
    }

    private static void exerciseStamp(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        BlockPos sourceMin = new BlockPos(-12, 136, 10);
        BlockPos sourceMax = new BlockPos(-11, 137, 11);
        BlockBox destination = BlockBox.of(new BlockPos(9, 136, 10), new BlockPos(28, 137, 11));
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(sourceMin, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            level.setBlock(sourceMin.east(), Blocks.IRON_BLOCK.defaultBlockState(), 2);
            level.setBlock(sourceMin.above(), Blocks.DIAMOND_BLOCK.defaultBlockState(), 2);
            level.setBlock(sourceMax, Blocks.WAXED_COPPER_BLOCK.defaultBlockState(), 2);
        });

        String arguments = """
                {"source":{"from":[-12,136,10],"to":[-11,137,11]},"at":[9,136,10],
                 "options":{"request":"%s","count":10,"step":[2,0,0],"pace":8,"interval":%d}}
                """.formatted(UUID.randomUUID(), STOP_TEST_INTERVAL);
        String id = null;
        boolean restored = false;
        try {
            var receipt = mcp.call("stamp", arguments);
            id = receipt.get("action").getAsString();
            require(receipt.get("planned").getAsInt() == 40, "Stamp should plan 40 cells: " + receipt);
            var stopped = stopAtFirstBatch(context, mcp, id);
            var actual = verifyStop(context, server, mcp, "Stamp array", id, destination, stopped);
            assertSource(server, sourceMin);
            var sample = readBlocks(server, BlockBox.of(sourceMin, sourceMax));
            actual.forEach((pos, state) -> {
                var offset = pos.subtract(destination.min());
                var source = sourceMin.offset(offset.getX() % 2, offset.getY(), offset.getZ());
                require(state.equals(sample.get(source)), "Stamp wrote outside its source pattern at " + pos);
            });
            undoConfirmed(context, server, mcp, "Stamp array", id, destination, actual.size());
            restored = true;
        } finally {
            if (id != null && !restored) {
                stopAndUndo(context, mcp, id);
            }
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : BlockBox.of(sourceMin, sourceMax)) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                }
            });
        }
        require(countNonAir(server, destination) == 0, "Stamp cleanup left destination blocks");
        assertSourceAir(server, sourceMin, sourceMax);
    }

    private static void exerciseLinkedGroupStop(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var lower = new BlockPos(3, 136, 5);
        var upper = lower.above();
        var bounds = BlockBox.of(lower, upper);
        server.runOnServer(game -> game.overworld().setBlock(lower.below(), Blocks.STONE.defaultBlockState(), 2));
        try {
            for (String phase : List.of("preview", "queued", "complete")) {
                var receipt = mcp.call("build", """
                        {"preview":%b,"parts":[
                           {"from":%s,"block":"oak_door[half=lower]"},
                           {"from":%s,"block":"oak_door[half=upper]"}],
                         "options":{"pace":1,"interval":%d,"request":"%s"}}
                        """.formatted(phase.equals("preview"), Values.point(lower), Values.point(upper),
                        STOP_TEST_INTERVAL, UUID.randomUUID()));
                String id = receipt.get("action").getAsString();
                boolean restored = false;
                try {
                    require(receipt.get("planned").getAsInt() == 2, "Expected a two-block linked group: " + receipt);
                    var checkpoint = phase.equals("complete") ? awaitTerminal(context, mcp, id, 300) : receipt;
                    require(checkpoint.get("phase").getAsString().equals(phase),
                            "Linked group missed the requested stop phase: " + checkpoint);
                    String label = "Linked door stop from " + phase;
                    var stopped = stopAction(context, mcp, id, checkpoint);
                    var actual = verifyStop(context, server, mcp, label, id, bounds, stopped);
                    int count = actual.size();
                    require(count == 0 || count == 2, "Stop split the linked door: " + actual);
                    require(count != 0 || stopped.terminal().get("phase").getAsString().equals("stopped"),
                            "An empty linked group did not stop: " + stopped.terminal());
                    require(!phase.equals("preview") || count == 0, "Stopping an unstarted preview placed a door");
                    require(!phase.equals("complete") || count == 2, "Stopping completed work changed the door");
                    if (count == 2) {
                        require(actual.get(lower).contains("half=lower") && actual.get(upper).contains("half=upper"),
                                "The linked door did not preserve both halves: " + actual);
                    }
                    undoConfirmed(context, server, mcp, label, id, bounds, count);
                    restored = true;
                } finally {
                    if (!restored) {
                        stopAndUndo(context, mcp, id);
                    }
                }
            }
        } finally {
            server.runOnServer(game -> game.overworld().setBlock(lower.below(), Blocks.AIR.defaultBlockState(), 2));
        }
    }

    private static StopResult stopAtFirstBatch(ClientGameTestContext context, StdioClient mcp, String id) {
        var result = stopAction(context, mcp, id, awaitFirstStableBatch(context, mcp, id));
        var terminal = result.terminal();
        int changed = terminal.get("changed").getAsInt();
        require(terminal.get("phase").getAsString().equals("stopped")
                && changed > 0 && changed < terminal.get("planned").getAsInt(),
                "Stop did not leave a confirmed partial action: " + terminal);
        return result;
    }

    private static StopResult stopAction(ClientGameTestContext context, StdioClient mcp, String id,
            JsonObject checkpoint) {
        int beforeSending = checkpoint.get("changed").getAsInt();
        var reply = mcp.call("action", """
                {"op":"stop","action":"%s"}
                """.formatted(id));
        return new StopResult(beforeSending, reply.get("changed").getAsInt(), awaitTerminal(context, mcp, id, 300));
    }

    private static Map<BlockPos, String> verifyStop(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp, String label, String id, BlockBox bounds, StopResult stop) {
        var terminal = stop.terminal();
        int confirmed = terminal.get("changed").getAsInt();
        require(terminal.get("unconfirmed").getAsInt() == 0, label + " still had unconfirmed writes: " + terminal);
        var details = mcp.call("action", """
                {"op":"details","action":"%s","options":{"limit":128}}
                """.formatted(id));
        var entries = details.getAsJsonArray("changes");
        require(entries.size() == confirmed && !details.has("nextOffset"),
                label + " details differ from the confirmed count: " + details);
        var last = entries.isEmpty() ? null : entries.get(entries.size() - 1).getAsJsonObject().get("at");
        require(Objects.equals(last, terminal.get("lastChanged")) && Objects.equals(last, details.get("lastChanged")),
                label + " lastChanged disagrees with the ordered changes");
        var reported = new HashMap<BlockPos, String>();
        for (var entry : entries) {
            var change = entry.getAsJsonObject();
            var pos = Values.point(change, "at");
            require(bounds.contains(pos) && reported.putIfAbsent(pos, change.get("to").getAsString()) == null,
                    label + " reported an outside or duplicate position: " + pos);
        }
        var actual = readBlocks(server, bounds);
        require(actual.equals(reported), label + " world does not match its stopped receipt: " + actual);
        context.waitTicks(STOP_TEST_INTERVAL + 1);
        var settled = status(mcp, id);
        var later = readBlocks(server, bounds);
        long tailWrites = later.entrySet().stream()
                .filter(entry -> !entry.getValue().equals(actual.get(entry.getKey()))).count();
        // The last sampled status can lag the send. The difference includes any writes already made in that gap.
        int sendUpperBound = confirmed - stop.beforeSending();
        int confirmedSinceReply = confirmed - stop.inServerReply();
        LOGGER.info("{}: confirmed before sending stop={}, in the server stop reply={}, at settlement={}, "
                + "upper bound after sending={}, confirmation difference from the server stop reply={}, "
                + "new or changed cells after {} ticks={}", label, stop.beforeSending(), stop.inServerReply(),
                confirmed, sendUpperBound, confirmedSinceReply, STOP_TEST_INTERVAL + 1, tailWrites);
        require(sendUpperBound >= confirmedSinceReply && confirmedSinceReply >= 0,
                label + " confirmed counts were inconsistent across the stop");
        require(settled.get("phase").equals(terminal.get("phase"))
                && settled.get("processed").equals(terminal.get("processed"))
                && settled.get("changed").getAsInt() == confirmed && later.equals(actual),
                label + " changed after a full dispatch interval: " + settled);
        return actual;
    }

    private static void undoConfirmed(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            String label, String id, BlockBox bounds, int count) {
        if (count > 0) {
            var inverse = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            var undone = awaitTerminal(context, mcp, inverse.get("action").getAsString(), 600);
            require(undone.get("phase").getAsString().equals("complete") && undone.get("changed").getAsInt() == count,
                    label + " undo did not restore the confirmed portion: " + undone);
        }
        require(countNonAir(server, bounds) == 0, label + " undo left a tail block");
    }

    private static void stopAndUndo(ClientGameTestContext context, StdioClient mcp, String id) {
        var current = status(mcp, id);
        if (!isFinished(current)) {
            mcp.call("action", """
                    {"op":"stop","action":"%s"}
                    """.formatted(id));
            current = awaitTerminal(context, mcp, id, 300);
        }
        if (current.get("changed").getAsInt() > 0) {
            var inverse = mcp.call("action", """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            awaitTerminal(context, mcp, inverse.get("action").getAsString(), 600);
        }
    }

    private static JsonObject awaitCheckpoint(ClientGameTestContext context, StdioClient mcp, String id,
            int processed) {
        for (int i = 0; i < 1_000; i++) {
            var current = status(mcp, id);
            if (current.get("processed").getAsInt() == processed
                    && current.get("unconfirmed").getAsInt() == 0) {
                return current;
            }
            require(!isFinished(current), "Action ended before the requested checkpoint: " + current);
            context.waitTicks(1);
        }
        throw new AssertionError("Timed out waiting for confirmed batch " + processed + " in " + id);
    }

    private static JsonObject awaitFirstStableBatch(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 1_000; i++) {
            var current = status(mcp, id);
            int processed = current.get("processed").getAsInt();
            if (processed > 0 && current.get("unconfirmed").getAsInt() == 0
                    && processed < current.get("planned").getAsInt()) {
                return current;
            }
            require(!isFinished(current), "Operation ended before a partial batch could be stopped: " + current);
            context.waitTicks(1);
        }
        throw new AssertionError("Timed out waiting for a confirmed partial batch in " + id);
    }

    private static JsonObject awaitTerminal(ClientGameTestContext context, StdioClient mcp, String id,
            int timeoutTicks) {
        for (int i = 0; i < timeoutTicks / 2; i++) {
            var current = status(mcp, id);
            if (isFinished(current)) {
                return current;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Action timed out: " + id + " " + status(mcp, id));
    }

    private static JsonObject status(StdioClient mcp, String id) {
        return readSingleToolResult(mcp.raw("action", """
                {"op":"status","action":"%s"}
                """.formatted(id)));
    }

    private static boolean isFinished(JsonObject status) {
        String phase = status.get("phase").getAsString();
        return phase.equals("complete") || phase.equals("conflict") || phase.equals("stopped");
    }

    private static void assertDeck(TestServerContext server, boolean steered) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (int z = 0; z < 20; z++) {
                for (int x = 0; x < 10; x++) {
                    var state = level.getBlockState(new BlockPos(x, 130, z));
                    Block expected = z < 3
                            ? Blocks.OAK_PLANKS
                            : steered ? Blocks.DARK_OAK_PLANKS : Blocks.AIR;
                    require(state.is(expected), "Wrong deck material at " + x + ",130," + z + ": " + state);
                }
            }
        });
    }

    private static void assertSource(TestServerContext server, BlockPos source) {
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(source).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(source.east()).is(Blocks.IRON_BLOCK)
                    && level.getBlockState(source.above()).is(Blocks.DIAMOND_BLOCK)
                    && level.getBlockState(source.offset(1, 1, 1)).is(Blocks.WAXED_COPPER_BLOCK),
                    "Stamp modified its source material");
        });
    }

    private static void assertSourceAir(TestServerContext server,
            BlockPos sourceMin, BlockPos sourceMax) {
        require(countNonAir(server, BlockBox.of(sourceMin, sourceMax)) == 0,
                "Stamp test left source blocks behind");
    }

    private static Map<BlockPos, String> readBlocks(TestServerContext server, BlockBox bounds) {
        return server.computeOnServer(game -> {
            var blocks = new HashMap<BlockPos, String>();
            for (BlockPos pos : bounds) {
                var state = game.overworld().getBlockState(pos);
                if (!state.isAir()) {
                    blocks.put(pos.immutable(), BlockStateParser.serialize(state));
                }
            }
            return blocks;
        });
    }

    private static int countNonAir(TestServerContext server, BlockBox bounds) {
        var counts = counts(server, bounds);
        return counts.entrySet().stream().filter(entry -> entry.getKey() != Blocks.AIR)
                .mapToInt(Map.Entry::getValue).sum();
    }

    private static Map<Block, Integer> counts(TestServerContext server, BlockBox bounds) {
        return server.computeOnServer(game -> {
            var counts = new HashMap<Block, Integer>();
            for (BlockPos pos : bounds) {
                Block block = game.overworld().getBlockState(pos).getBlock();
                counts.merge(block, 1, Integer::sum);
            }
            return counts;
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record StopResult(int beforeSending, int inServerReply, JsonObject terminal) {
    }

    private record DeckSubmission(long started, JsonArray points) {
    }
}
