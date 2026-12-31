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
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.protocol.Values;

/** Exercises revised stages through MCP and player-only history via the game client. */
final class SteerTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(SteerTest.class);
    private static final BlockBox TEST_AREA = BlockBox.of(new BlockPos(-12, 130, -8), new BlockPos(28, 138, 30));
    private static final int STOP_TEST_INTERVAL = 32;

    private SteerTest() {
    }

    static void run(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        require(empty(server, TEST_AREA), "Steer test area must start empty");
        DesignTest.claimArea(context, mcp, TEST_AREA.min(), TEST_AREA.max());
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
        require(empty(server, TEST_AREA), "Steer test left blocks in its isolated area");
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

            var marker = new HistoryProbe(context);
            String request = UUID.randomUUID().toString();
            var receipt = mcp.call("build", """
                    {"label":"Steer a 200-block deck","parts":[
                      {"from":[0,130,0],"to":[9,130,19],"block":"minecraft:oak_planks"}],
                     "options":{"request":"%s","pace":30,"interval":48}}
                    """.formatted(request));
            id = receipt.get("action").getAsString();
            require(receipt.get("planned").getAsInt() == 200, "Expected a 10 by 20 deck: " + receipt);
            DesignTest.approve(context, mcp);
            var firstBatch = awaitCheckpoint(context, mcp, id, 30);
            require(firstBatch.get("changed").getAsInt() == 30,
                    "The first 30 deck blocks were not confirmed: " + firstBatch);
            var deck = BlockBox.of(new BlockPos(0, 130, 0), new BlockPos(9, 130, 19));
            var first = readBlocks(server, deck);
            require(first.size() == 30 && first.values().stream().allMatch("minecraft:oak_planks"::equals),
                    "The first batch did not land in the deck as oak planks " + first);

            var submitted = context.computeOnClient(client -> {
                if (!(client.screen instanceof AtelierScreen screen)) {
                    throw new AssertionError("The Atelier chat closed before the ordinary message was sent");
                }
                var anchors = session.anchors();
                require(anchors.add(new BlockPos(0, 130, 3)), "Could not add the deck message point");
                int point = anchors.lastId();
                try {
                    var points = anchors.snapshot(client).getAsJsonArray("points");
                    long started = System.nanoTime();
                    require(screen.keyPressed(GLFW.GLFW_KEY_ENTER, 0, 0) && session.draft().isEmpty(),
                            "Enter did not submit the deck draft");
                    return new DeckSubmission(started, points);
                } finally {
                    anchors.remove(anchors.managed().indexOf(anchors.find(point)));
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

            var stopped = stopAction(context, mcp, id, firstBatch).terminal();
            require(stopped.get("changed").getAsInt() == 30 && stopped.get("unconfirmed").getAsInt() == 0,
                    "Missed the player's material change: " + stopped);
            DesignTest.reclaim(context, mcp);
            mcp.reread(deck.min(), deck.max());
            var changed = mcp.call("build", """
                    {"parts":[{"from":[0,130,0],"to":[9,130,19],"block":"dark_oak_planks","only":"air"}]}
                    """);
            require(first.equals(readBlocks(server, deck)), "Revision altered the deck before approval");
            DesignTest.approve(context, mcp);
            var completed = awaitTerminal(context, mcp, changed.get("action").getAsString(), 1200);
            require(completed.get("phase").getAsString().equals("complete")
                    && completed.get("changed").getAsInt() == 170 && completed.get("skipped").getAsInt() == 0,
                    "Deck did not finish after the material change: " + completed);
            readSingleToolResult(mcp.raw("context", "{}"));
            var expected = new HashMap<>(first);

            for (var pos : deck) {
                expected.putIfAbsent(pos.immutable(), "minecraft:dark_oak_planks");
            }
            require(expected.equals(readBlocks(server, deck)),
                    "Material change altered the original batch or missed a plank");
            HistoryProbe.awaitVerified(context);
            marker.rewind(200);
            require(empty(server, deck), "Deck undo left blocks behind");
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
        require(empty(server, area), "Late material change fixture must start empty");
        DesignTest.reclaim(context, mcp);
        var start = new HistoryProbe(context);
        var receipt = mcp.call("build", """
                {"parts":[{"from":[17,137,-6],"to":[19,137,-4],"block":"birch_planks"}],
                 "options":{"pace":1,"interval":%d}}
                """.formatted(STOP_TEST_INTERVAL));
        String id = receipt.get("action").getAsString();
        String amend = "{\"op\":\"replace_remaining\",\"action\":\"" + id + "\",\"block\":\"dark_oak_planks\"}";
        require(mcp.rejectedAction(amend).has("isError"), "Model amended an open design");
        DesignTest.approve(context, mcp);
        var checkpoint = awaitCheckpoint(context, mcp, id, 4);
        require(mcp.rejectedAction(amend).has("isError"), "Model amended a reviewed action");
        require(HistoryProbe.playerAction(context, amend).has("error"), "Approved design became mutable");
        var stopped = stopAction(context, mcp, id, checkpoint).terminal();
        require(stopped.get("changed").getAsInt() == 4, "Unexpected old-material tail " + stopped);
        var details = mcp.call("action", """
                {"op":"details","action":"%s","options":{"offset":3,"limit":1}}
                """.formatted(id));
        var written = details.getAsJsonArray("changes").get(0).getAsJsonObject();
        var tail = Values.point(written, "at");
        require(written.get("to").getAsString().equals("minecraft:birch_planks")
                && deck.contains(tail),
                "The receipt did not identify the written tail: " + written);
        var original = readBlocks(server, area);
        require(original.size() == 4 && "minecraft:birch_planks".equals(original.get(tail)), "Wrong tail " + original);
        var late = new HistoryProbe(context);
        DesignTest.reclaim(context, mcp);
        mcp.reread(area.min(), area.max());
        String repair = """
                {"inside":{"from":[17,137,-6],"to":[19,137,-4]},
                 "parts":[{"from":[17,137,-6],"to":[19,137,-4],"block":"dark_oak_planks","only":"birch_planks"}],
                 "options":{"request":"%s","select":[{"positions":[%s]}]}}
                """.formatted(UUID.randomUUID(), written.get("at"));
        String correction = mcp.call("build", repair).get("action").getAsString();
        require(correction.equals(mcp.call("build", repair).get("action").getAsString()),
                "Retried correction created a duplicate");
        var rest = mcp.call("build", """
                {"parts":[{"from":[17,137,-6],"to":[19,137,-4],"block":"dark_oak_planks","only":"air"}]}
                """);
        require(original.equals(readBlocks(server, area)), "The revision wrote before approval");
        DesignTest.approve(context, mcp);
        require(awaitTerminal(context, mcp, correction, 300).get("changed").getAsInt() == 1
                && awaitTerminal(context, mcp, rest.get("action").getAsString(), 300).get("changed").getAsInt() == 5,
                "Did not revise exactly the old tail and five pending positions");
        var expected = new HashMap<BlockPos, String>();

        for (var pos : deck) {
            expected.put(pos.immutable(),
                    original.containsKey(pos) && !pos.equals(tail)
                            ? "minecraft:birch_planks"
                            : "minecraft:dark_oak_planks");
        }

        require(readBlocks(server, area).equals(expected), "Correction touched the wrong row");
        HistoryProbe.awaitVerified(context);
        late.rewind(6);
        require(readBlocks(server, area).equals(original),
                "Undoing the correction failed to restore the stopped stage");
        start.rewind(4);
        require(empty(server, area), "Could not return to the beginning of the task");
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
        require(empty(server, area), "Overlapping history fixture must start empty");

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
        DesignTest.reclaim(context, mcp);
        mcp.reread(area.min(), area.max());
        var part = Values.box(area);
        part.addProperty("block", block);
        String action = mcp.call("build", "{\"parts\":[" + part + "]}").get("action").getAsString();
        DesignTest.approve(context, mcp);
        var settled = awaitTerminal(context, mcp, action, 300);
        require(settled.get("phase").getAsString().equals("complete") && settled.get("changed").getAsInt() == changed,
                "History layer did not settle: " + settled);
        HistoryProbe.awaitVerified(context);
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

        String action = HistoryProbe.playerAction(context, args.toString()).get("action").getAsString();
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
        DesignTest.reclaim(context, mcp);
        var receipt = mcp.call("build", arguments);
        String id = receipt.get("action").getAsString();
        boolean restored = false;
        try {
            DesignTest.approve(context, mcp);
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
            DesignTest.reclaim(context, mcp);
            var receipt = mcp.call("stamp", arguments);
            id = receipt.get("action").getAsString();
            require(receipt.get("planned").getAsInt() == 40, "Stamp should plan 40 cells: " + receipt);
            DesignTest.approve(context, mcp);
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

        require(empty(server, destination), "Stamp cleanup left destination blocks");
        assertSourceAir(server, sourceMin, sourceMax);
    }

    private static void exerciseLinkedGroupStop(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        var lower = new BlockPos(3, 136, 5);
        var upper = lower.above();
        var bounds = BlockBox.of(lower, upper);
        server.runOnServer(game -> game.overworld().setBlock(lower.below(), Blocks.STONE.defaultBlockState(), 2));
        try {
            for (String phase : List.of("preview", "presented", "complete")) {
                DesignTest.reclaim(context, mcp);
                mcp.reread(lower.below(), upper);
                var receipt = mcp.call("build", """
                        {"parts":[
                           {"from":%s,"block":"oak_door[half=lower]"},
                           {"from":%s,"block":"oak_door[half=upper]"}],
                         "options":{"pace":1,"interval":%d,"request":"%s"}}
                        """.formatted(Values.point(lower), Values.point(upper),
                        STOP_TEST_INTERVAL, UUID.randomUUID()));
                String id = receipt.get("action").getAsString();
                boolean restored = false;
                try {
                    require(receipt.get("planned").getAsInt() == 2, "Expected a two-block linked group: " + receipt);
                    if (phase.equals("presented")) {
                        require(mcp.call("action", "{\"op\":\"present\"}").has("awaitingPlayer"),
                                "No pending linked approval");
                    } else if (phase.equals("complete")) {
                        DesignTest.approve(context, mcp);
                    }

                    var checkpoint = phase.equals("complete") ? awaitTerminal(context, mcp, id, 300) : status(mcp, id);
                    require(checkpoint.get("phase").getAsString().equals(phase.equals("presented") ? "preview" : phase),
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
            var inverse = HistoryProbe.playerAction(context, """
                    {"op":"undo","action":"%s"}
                    """.formatted(id));
            var undone = awaitTerminal(context, mcp, inverse.get("action").getAsString(), 600);
            require(undone.get("phase").getAsString().equals("complete") && undone.get("changed").getAsInt() == count,
                    label + " undo did not restore the confirmed portion: " + undone);
        }

        require(empty(server, bounds), label + " undo left a tail block");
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
            var inverse = HistoryProbe.playerAction(context, """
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
        require(empty(server, BlockBox.of(sourceMin, sourceMax)),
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

    private static boolean empty(TestServerContext server, BlockBox bounds) {
        return server.computeOnServer(game -> {
            for (var pos : bounds) {
                if (!game.overworld().isEmptyBlock(pos)) {
                    return false;
                }
            }
            return true;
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
