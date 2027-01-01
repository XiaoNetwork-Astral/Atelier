package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.buildertools.BuilderToolManager;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.protocol.Values;

final class WorkflowTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(WorkflowTest.class);
    private static final List<String> DEFAULT_SCENARIOS = List.of("bridge", "first", "stop", "selective", "terrain",
            "steer", "preview", "structure", "town", "skyline", "updates", "audit", "decorations", "supports");
    private static UpdateDecision updateDecision;

    static List<String> scenarios(String filter) {
        if (filter.isEmpty()) {
            return DEFAULT_SCENARIOS;
        }
        var cases = List.of(filter.split(",", -1));
        if (!filter.equals("dedicated") && !DEFAULT_SCENARIOS.containsAll(cases)) {
            throw new IllegalArgumentException("Unknown Atelier workflow: " + filter);
        }
        return cases;
    }

    static {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            var decision = updateDecision;
            if (decision == null) {
                return;
            }
            var question = AtelierClient.session().team().question();
            if (question != null) {
                decision.confirmed = question.approval() && !question.nativeRequest()
                        && client.level.getBlockState(decision.target).is(Blocks.REDSTONE_WIRE);
                updateDecision = null;
                question.answer(decision.choice);
            }
        });
    }

    private static final class UpdateDecision {
        final BlockPos target;
        final int choice;
        boolean confirmed;

        UpdateDecision(BlockPos target, int choice) {
            this.target = target;
            this.choice = choice;
        }
    }

    private WorkflowTest() {
    }

    static void clickSelection(Minecraft client, boolean extend) {
        int previous = BuilderToolManager.getToolSlotSelected();
        boolean active = BuilderToolManager.isToolSlotActive();
        try {
            BuilderToolManager.setToolSlotSelected(BuilderToolManager.getToolCount() - 1);
            BuilderToolManager.setToolSlotActive(true, false);
            require(SelectionTool.active(client), "The selection tool is not active");
            var tool = new SelectionTool();
            if (extend) {
                tool.rightClick(null);
            } else {
                tool.leftClick(null);
            }
        } finally {
            BuilderToolManager.setToolSlotSelected(previous);
            BuilderToolManager.setToolSlotActive(active, false);
        }
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        world.getServer().runOnServer(server -> RiverFixture.reset(server.overworld(), false));
        var session = AtelierClient.session();
        context.runOnClient(client -> {
            session.anchors().clear();
            client.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(RiverFixture.NORTH));
        });
        context.runOnClient(c -> clickSelection(c, false));
        context.waitTicks(2);
        context.runOnClient(client -> {
            var selection = session.anchors().all();
            require(selection.size() == 1 && selection.getFirst().min().equals(RiverFixture.NORTH),
                    "Selection tool missed the north bank: " + selection + " at " + client.player.position());
        });

        var southPosition = Vec3.atBottomCenterOf(RiverFixture.SOUTH.above(3));
        world.getServer().runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.teleportTo(southPosition.x, southPosition.y, southPosition.z);
        });
        context.waitFor(client -> client.player.position().distanceToSqr(southPosition) < .25, 40);
        context.runOnClient(client -> client.player.lookAt(EntityAnchorArgument.Anchor.EYES,
                Vec3.atCenterOf(RiverFixture.SOUTH)));
        context.runOnClient(c -> clickSelection(c, false));
        context.waitFor(client -> session.anchors().all().size() == 2, 20);
        context.runOnClient(client -> require(session.anchors().all().getLast().min().equals(RiverFixture.SOUTH),
                "Selection tool missed the south bank"));
        context.getInput().pressKey(GLFW.GLFW_KEY_Y);
        context.waitForScreen(AtelierScreen.class);

        var descriptor = context.computeOnClient(client -> {
            ConnectionScreenTest.connectOrdinary(client);
            client.screen.onClose();
            require(!session.ready() && !session.send("No host"), "Unpaired local bridge accepted text");
            client.screen.onClose();
            return session.descriptor().toAbsolutePath();
        });

        try (var mcp = new StdioClient(context, descriptor)) {
            var initial = mcp.call("context", "{}");
            String filter = System.getProperty("atelier.test.workflow", "");
            var cases = scenarios(filter);
            if (!cases.getFirst().equals("bridge") && initial.get("constructionPaused").getAsBoolean()) {
                resume(context, mcp);
            }

            for (String name : cases) {
                LOGGER.info("Atelier river scenario {}", name);
                if (!name.equals("bridge")) {
                    context.runOnClient(client -> {
                        session.draft("");
                        session.anchors().clear();
                        require(session.anchors().all().isEmpty(), "Previous selection retained before " + name);
                    });
                }

                switch (name) {
                    case "bridge" -> bridge(context, world, mcp);
                    case "first" -> FirstBuildTest.run(context, world, mcp);
                    case "stop" -> stopTest(context, mcp);
                    case "selective" -> SelectiveTest.run(context, world.getServer(), mcp);
                    case "terrain" -> TerrainTest.exercise(context, mcp);
                    case "steer" -> SteerTest.run(context, world.getServer(), mcp);
                    case "preview" -> PreviewTest.run(context, world.getServer(), mcp);
                    case "dedicated" -> StructureWorkflowTest.exportArea(context, world.getServer(), mcp);
                    case "structure" -> {
                        StructureWorkflowTest.exportArea(context, world.getServer(), mcp);
                        if (!Boolean.getBoolean("atelier.test.dedicated") || !filter.isEmpty()) {
                            StructureWorkflowTest.importArea(context, world.getServer(), mcp);
                        }
                    }

                    case "town" -> TownTest.run(context, world.getServer(), mcp);
                    case "skyline" -> SkylineTest.run(context, world.getServer(), mcp);
                    case "updates" -> checkPointUpdate(context, world, mcp);
                    case "audit" -> SiteAuditTest.run(context, world.getServer(), mcp);
                    case "decorations" -> checkDecorationSupport(context, world, mcp);
                    case "supports" -> checkSupportLimits(context, world, mcp);
                    default -> throw new IllegalArgumentException("Unknown river scenario " + name);
                }

                context.waitFor(c -> session.link().idle(), 200);
                context.runOnClient(c -> require(!session.design().hasDraft(), "Unfinished draft in " + name));
                // Each case is its own conversation turn, including any observations after construction.
                DesignTest.release(context, mcp);
            }
        } finally {
            context.runOnClient(client -> session.disconnect());
        }

        require(Files.notExists(descriptor), "Channel descriptor retained after disconnect");
    }

    private static void bridge(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        var session = AtelierClient.session();
        ConnectionScreenTest.startTour(context);
        var original = context.computeOnClient(c -> List.copyOf(session.lines()));
        int base = original.size();
        String instruction = "Build a five-wide bridge";
        String unsent = "unsubmitted";
        context.getInput().typeChars(instruction);
        context.getInput().pressKey(GLFW.GLFW_KEY_ENTER);
        context.getInput().typeChars(unsent);
        context.waitTicks(10);
        context.takeScreenshot("atelier-chat");
        context.runOnClient(client -> {
            require(client.screen instanceof AtelierScreen && client.screen.getFocused() instanceof EditBox field
                    && field.canConsumeInput(), "The chat composer lost keyboard focus before Esc");
            require(session.ready(), "The MCP peer was not ready before Esc");
            var queued = session.queued();
            require(queued.size() == 1 && queued.getFirst().text().equals(instruction),
                    "Enter did not queue the bridge instruction before Esc");
            require(session.lines().equals(original), "Undelivered text reached the transcript before Esc");
            require(session.draft().equals(unsent), "Typing did not leave the unsent draft before Esc");
        });
        context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
        context.waitTicks(3);
        context.runOnClient(client -> {
            require(client.screen == null, "Esc did not return to the game: " + client.screen);
            require(session.ready(), "Esc lost the MCP peer");
            require(session.lines().equals(original), "Esc changed the transcript");
            require(session.queued().size() == 1, "Esc changed the pending delivery count");
            require(session.draft().equals(unsent), "Esc lost the draft: " + session.draft());
            session.anchors().clear();
            session.anchors().add(RiverFixture.PROTECTED);
        });

        var reply = mcp.raw("context", "{}");
        var live = StdioClient.read(reply, 0);
        require(live.getAsJsonArray("points").size() == 1 && !live.has("pointSpan"), "Live anchors differ");
        require(!live.get("constructionPaused").getAsBoolean(),
                "The delivered bridge instruction left work paused");
        var messages = StdioClient.read(reply, 1).getAsJsonArray("playerMessages");
        var message = messages.get(0).getAsJsonObject();
        var submitted = message.getAsJsonObject("context");
        require(messages.size() == 1 && message.get("text").getAsString().equals(instruction)
                && submitted.getAsJsonArray("points").size() == 2,
                "Message was not frozen on send");
        var span = submitted.getAsJsonObject("pointSpan");
        require(span != null && span.get("horizontalDirection").getAsString().equals("south")
                && span.get("horizontalDistance").getAsDouble() == 16
                && span.get("lengthAxis").getAsString().equals("z"),
                "MCP did not receive the submitted point span after reselection");
        require(mcp.raw("context", "{}").getAsJsonArray("content").size() == 1, "Duplicate delivery");
        mcp.call("message", "{\"text\":\"Surveying the banks.\"}");
        context.runOnClient(client -> require(session.lines().size() == base + 2, "Missing assistant reply"));
        String firstFollowup = "First follow-up: protected bank";
        String secondFollowup = "  Second follow-up: 石砖 🧱  ";
        String merged = firstFollowup + "\n" + secondFollowup;
        String reselected = "Inspect the north endpoint separately";
        context.runOnClient(client -> {
            require(session.send(firstFollowup) && session.send(secondFollowup),
                    "Could not queue messages in the same context");
            require(session.queued().stream().map(AtelierScreen.Line::text).toList().equals(List.of(merged))
                    && session.lines().size() == base + 2, "Follow-ups did not form exactly one ordered pending line");
            session.anchors().clear();
            require(session.anchors().add(RiverFixture.NORTH) && session.send(reselected),
                    "Could not queue the separate selection snapshot");
            require(session.queued().stream().map(AtelierScreen.Line::text).toList().equals(List.of(merged, reselected))
                    && session.lines().size() == base + 2 && session.draft().equals(unsent),
                    "Different selections were merged or pending text leaked into chat or draft");
            client.setScreen(new AtelierScreen(session, session.anchors()));
        });
        context.waitTicks(9);
        context.takeScreenshot("atelier-chat-merged-queue");
        context.runOnClient(client -> {
            require(client.screen instanceof AtelierScreen && client.screen.getFocused() instanceof EditBox field
                    && field.getValue().equals(unsent), "The pending messages replaced the visible ordinary draft");
            client.screen.onClose();
        });

        var delivered = mcp.raw("message", "{\"text\":\"Previous work complete\"}");
        var followups = StdioClient.read(delivered, 1).getAsJsonArray("playerMessages");
        require(followups.size() == 2, "Expected one merged payload and one separate receipt: " + followups);
        var sameSite = followups.get(0).getAsJsonObject();
        var newSite = followups.get(1).getAsJsonObject();
        require(sameSite.get("text").getAsString().equals(merged)
                && newSite.get("text").getAsString().equals(reselected)
                && sameSite.get("id").getAsLong() != newSite.get("id").getAsLong(),
                "The peer received altered or duplicate queue payloads: " + followups);
        require(submittedPoint(sameSite, RiverFixture.PROTECTED) && submittedPoint(newSite, RiverFixture.NORTH),
                "The delivered messages did not retain their distinct submission snapshots");
        require(mcp.raw("context", "{}").getAsJsonArray("content").size() == 1,
                "Pending messages were delivered twice");
        context.runOnClient(client -> {
            var lines = session.lines().subList(base, session.lines().size());
            require(session.queued().isEmpty() && lines.size() == 5
                    && lines.get(2).text().equals("Previous work complete")
                    && lines.get(3).player() && lines.get(3).delivered() && lines.get(3).text().equals(merged)
                    && lines.get(4).player() && lines.get(4).delivered() && lines.get(4).text().equals(reselected),
                    "Bad delivery order or status: " + lines);
        });
        var survey = mcp.call("survey", """
                {"from":[10,65,-3],"to":[21,82,19],"mode":"summary"}
                """);
        require(survey.get("ok").getAsBoolean(), "Survey failed");
        context.runOnClient(c -> session.anchors().clear());
        int region = DesignTest.claimArea(context, mcp, new BlockPos(10, 64, -3), new BlockPos(21, 92, 19));
        compareBridgeSites(world, mcp, region);
        var marker = new HistoryProbe(context);
        var denied = mcp.raw("build", """
                {"inside":{"from":[15,80,0],"to":[15,80,16]},
                 "parts":[{"shape":"line","block":"birch_planks","from":[15,80,0],"to":[15,80,16],"width":5}]}
                """);
        require(denied.get("isError").getAsBoolean(), "Explicit boundary ignored");
        String plan = """
                {"label":"Bridge deck","options":{"request":"%s","pace":4},
                 "protect":["gold_block"],
                 "parts":[{"block":"birch_planks","from":[15,80,0],"to":[15,80,16],"width":5}]}
                """.formatted(UUID.randomUUID());
        var draft = mcp.call("build", plan);
        String id = draft.get("action").getAsString();
        require(draft.get("planned").getAsInt() == 84 && draft.get("excludedTotal").getAsInt() == 1,
                "Bad draft: " + draft);
        require(mcp.call("build", plan).get("action").getAsString().equals(id), "Retry duplicated action");
        for (String deniedOp : List.of("start", "replace_remaining")) {
            var refusal = mcp.rejectedAction("{\"op\":\"" + deniedOp + "\",\"action\":\"" + id + "\"}");
            require(refusal.has("isError"), "Model bypassed design approval: " + deniedOp);
        }
        var revision = mcp.call("build", """
                {"label":"Darker southern edge","protect":["gold_block"],
                 "parts":[{"block":"dark_oak_planks","from":[15,80,10],"to":[15,80,16],"width":5}]}
                """);
        int first = 84 - 35;
        var review = mcp.call("action", "{\"op\":\"present\"}");
        require(review.has("awaitingPlayer") && session.design().ready(), "No bridge review " + review);
        context.waitTicks(12);
        context.takeScreenshot("atelier-preview");
        world.getServer().runOnServer(server -> require(
                server.overworld().getBlockState(RiverFixture.WEST) == RiverFixture.TARGET,
                "Read or preview changed the world"));
        context.runOnClient(c -> session.design().approve());
        context.waitFor(c -> !session.design().hasDraft(), 120);
        var done = await(context, mcp, id);
        var revised = await(context, mcp, revision.get("action").getAsString());
        require(done.get("changed").getAsInt() + revised.get("changed").getAsInt() == 84,
                "Bridge did not finish: " + done + revised);
        world.getServer().runOnServer(server -> {
            int birch = 0;
            int dark = 0;

            for (var pos : BlockBox.of(new BlockPos(13, 80, 0), new BlockPos(17, 80, 16))) {
                var state = server.overworld().getBlockState(pos);
                if (pos.equals(RiverFixture.PROTECTED)) {
                    require(state.is(Blocks.GOLD_BLOCK), "Gold marker was overwritten");
                } else if (state.is(Blocks.BIRCH_PLANKS)) {
                    birch++;
                } else if (state.is(Blocks.DARK_OAK_PLANKS)) {
                    dark++;
                }
            }

            require(birch == first && dark == 84 - first,
                    "Approved deck differed from the revision: " + first + " vs " + birch + "/" + dark);
        });
        var clear = mcp.call("survey", """
                {"from":[11,73,3],"to":[19,78,13],"mode":"clearance"}
                """);
        var material = mcp.call("survey", """
                {"from":[13,80,0],"to":[17,80,16],"mode":"match","block":"dark_oak_planks"}
                """);
        require(material.get("matched").getAsInt() == 84 - first
                && material.get("different").getAsInt() == first + 1,
                "Material comparison missed the gold marker or early dispatches");
        require(clear.get("clear").getAsInt() == 9 * 6 * 11 && clear.get("blocked").getAsInt() == 0,
                "The full navigation cross-section must remain clear");
        world.getServer().runOnServer(server -> {
            for (var pos : BlockBox.of(new BlockPos(13, 65, -2), new BlockPos(17, 67, 18))) {
                require(server.overworld().getBlockState(pos).isAir(), "Tunnel changed at " + pos);
            }
        });

        LOGGER.info("Atelier B deck {} birch, {} dark, clearance {}", first, 84 - first, clear);
        capture(mcp, id, world);
        require(mcp.rejectedAction("{\"op\":\"undo\",\"action\":\"" + id + "\"}").has("isError"),
                "Model undid the bridge");
        marker.rewind(84);
        world.getServer()
                .runOnServer(server -> require(
                        server.overworld().getBlockState(RiverFixture.WEST) == RiverFixture.TARGET,
                        "Undo did not restore the original block"));
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        shortcutHistory(context, world, mcp);
        mcp.call("action", "{\"op\":\"finish\"}");
        cameraProjects(context, mcp, region);
    }

    private static boolean submittedPoint(JsonObject message, BlockPos expected) {
        var points = message.getAsJsonObject("context").getAsJsonArray("points");
        if (points.size() != 1) {
            return false;
        }
        var point = Values.point(expected);
        var submitted = points.get(0).getAsJsonObject();
        return point.equals(submitted.get("from")) && point.equals(submitted.get("to"));
    }

    static JsonObject answerUpdate(ClientGameTestContext context, StdioClient mcp, String range, BlockPos target,
            int choice) {
        var decision = new UpdateDecision(target, choice);
        context.runOnClient(c -> {
            require(updateDecision == null && AtelierClient.session().team().question() == null,
                    "Expected a new live update confirmation");
            updateDecision = decision;
        });
        try {
            var receipt = mcp.call("team", "{\"op\":\"update\"," + range + "}");
            context.runOnClient(c -> require(decision.confirmed, "Notification ran without a player confirmation"));
            return receipt;
        } finally {
            context.runOnClient(c -> updateDecision = null);
        }
    }

    static void unsupportedWire(ServerLevel level, BlockPos at) {
        require(level.isEmptyBlock(at) && level.isEmptyBlock(at.below()), "Wire fixture is occupied at " + at);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        level.setBlock(at.below(), Blocks.STONE.defaultBlockState(), flags);
        level.setBlock(at, Blocks.REDSTONE_WIRE.defaultBlockState(), flags);
        level.setBlock(at.below(), Blocks.AIR.defaultBlockState(), flags);
        require(level.getBlockState(at).is(Blocks.REDSTONE_WIRE), "Wire was notified during fixture setup");
    }

    private static void checkPointUpdate(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp) {
        var at = new BlockPos(5, 255, 9);
        var server = world.getServer();
        server.runOnServer(game -> unsupportedWire(game.overworld(), at));
        try {
            int region = context.computeOnClient(c -> {
                var anchors = AtelierClient.session().anchors();
                require(anchors.add(at), "Could not make the one-block selection");
                return anchors.lastId();
            });
            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
            mcp.reread(at, at);
            var outline = mcp.rejectedOperation("team",
                    "{\"op\":\"outline\",\"region\":" + region + ",\"name\":\"Old update area\"}");
            require(outline.has("isError"), "Legacy update outline is still callable: " + outline);
            var oldUpdate = mcp.raw("team", "{\"op\":\"update\",\"region\":" + region + "}");
            require(oldUpdate.has("isError"), "Named update bypassed the coordinate contract: " + oldUpdate);

            String range = "\"at\":" + Values.point(at);
            var denied = answerUpdate(context, mcp, range, at, 1);
            require(denied.has("allowed") && !denied.get("allowed").getAsBoolean() && !denied.has("notified"),
                    "Rejected update reported notifications: " + denied);
            server.runOnServer(game -> require(game.overworld().getBlockState(at).is(Blocks.REDSTONE_WIRE),
                    "Rejected update changed the block"));
            var approved = answerUpdate(context, mcp, range, at, 0);
            require(approved.has("notified") && approved.get("notified").getAsInt() == 1,
                    "The entire single-block claim did not receive its notification: " + approved);
            server.runOnServer(game -> require(game.overworld().isEmptyBlock(at),
                    "The approved notification never reached the unsupported wire"));
        } finally {
            server.runOnServer(game -> game.overworld().setBlock(at, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS));
        }
    }

    private static void checkDecorationSupport(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp) {
        var server = world.getServer();
        var area = BlockBox.of(new BlockPos(2, 283, 4), new BlockPos(16, 285, 6));
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        server.runOnServer(game -> {
            for (var pos : area) {
                require(game.overworld().getBlockState(pos).isAir(), "Decoration fixture is occupied at " + pos);
            }
        });

        try {
            DesignTest.claimArea(context, mcp, area.min(), area.max());
            var preview = mcp.call("build", """
                    {"options":{"pace":1,"interval":2},"parts":[
                      {"block":"soul_lantern[hanging=true]","from":[2,284,4]},
                      {"block":"lantern","from":[4,284,4]},
                      {"block":"cyan_carpet","from":[6,284,4]},
                      {"block":"candle","from":[8,284,4]},
                      {"block":"wall_torch[facing=west]","from":[15,284,4]},
                      {"block":"lantern[hanging=true]","from":[12,284,4]},
                      {"block":"flower_pot","from":[10,284,4]},
                      {"block":"oak_slab","from":[10,283,4]},
                      {"block":"black_carpet","from":[14,284,4]},
                      {"block":"stone","from":[2,285,4]},
                      {"block":"stone","from":[4,285,4]},
                      {"block":"stone","from":[14,283,4]}]}
                    """);
            String id = preview.get("action").getAsString();
            require(!action(mcp, "details", id).has("supportCheck"), "Preview reported temporary support gaps");
            DesignTest.approve(context, mcp);
            context.waitTicks(4);
            var running = action(mcp, "status", id);
            require("running".equals(running.get("phase").getAsString()) && !running.has("supportCheck"),
                    "Checked decorations before their supports were dispatched: " + running);
            var done = action(mcp, "wait", id);
            var check = done.getAsJsonObject("supportCheck");
            require("complete".equals(done.get("phase").getAsString()) && done.get("changed").getAsInt() == 12
                    && check != null && check.get("unsupported").getAsInt() == 5
                    && check.getAsJsonArray("samples").size() == 4
                    && check.equals(action(mcp, "details", id).get("supportCheck")),
                    "Missing or excessive decoration feedback: " + done);
            var samples = check.getAsJsonArray("samples");
            require(samples.get(0).getAsJsonObject().get("at").toString().equals("[4,284,4]")
                    && samples.get(0).getAsJsonObject().get("reason").getAsString()
                            .contains(new BlockPos(4, 283, 4).toShortString())
                    && samples.get(1).getAsJsonObject().get("block").getAsString().contains("cyan_carpet"),
                    "Support samples do not identify the affected cells: " + check);
            HistoryProbe.awaitVerified(context);
            server.runOnServer(game -> {
                var level = game.overworld();
                var lamp = new BlockPos(4, 284, 4);
                var carpet = new BlockPos(6, 284, 4);
                require(level.getBlockState(lamp) == Blocks.LANTERN.defaultBlockState()
                        && level.getBlockState(carpet).is(Blocks.CYAN_CARPET)
                        && level.getBlockState(lamp.below()).isAir() && level.getBlockState(carpet.below()).isAir(),
                        "Support feedback modified the scene");
                level.setBlock(lamp.below(), Blocks.OAK_SLAB.defaultBlockState(), Block.UPDATE_CLIENTS);
                level.setBlock(carpet.below(), Blocks.STONE.defaultBlockState(), flags);
                level.setBlock(carpet.below(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                require(level.getBlockState(lamp).isAir() && level.getBlockState(carpet).isAir(),
                        "Vanilla neighbor updates did not remove the unsupported decorations");

                var candle = new BlockPos(8, 284, 4);
                level.setBlock(candle, Blocks.AIR.defaultBlockState(), flags);
                level.setBlock(candle, Blocks.CANDLE.defaultBlockState(), flags);
                level.setBlock(new BlockPos(12, 285, 4), Blocks.STONE.defaultBlockState(), flags);
                level.setBlock(new BlockPos(16, 284, 4), Blocks.STONE.defaultBlockState(), flags);
            });
            require(!action(mcp, "status", id).has("supportCheck"),
                    "Repaired, removed or independently replaced decorations kept stale warnings");
            LOGGER.info("Atelier decoration support before neighbor updates and repair: {}", check);
            checkGroundDecorations(context, world, mcp);
        } finally {
            server.runOnServer(game -> {
                for (var pos : area) {
                    game.overworld().setBlock(pos, Blocks.AIR.defaultBlockState(), flags);
                }
            });
        }
    }

    private static void checkGroundDecorations(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp) {
        DesignTest.reclaim(context, mcp);
        // Each pair has an invalid base on the left and a valid one on the right.
        var build = mcp.call("build", """
                {"parts":[
                  {"block":"stone","from":[2,283,6]},
                  {"block":"dirt","from":[3,283,6]},
                  {"block":"stone","from":[6,283,6]},
                  {"block":"dirt","from":[7,283,6]},
                  {"block":"stone","from":[11,283,6]},
                  {"block":"stone","from":[14,283,6]},
                  {"block":"clay","from":[15,283,6]},
                  {"block":"poppy","from":[2,284,6],"to":[3,284,6]},
                  {"block":"pink_petals[facing=west,flower_amount=3]","from":[6,284,6],"to":[7,284,6]},
                  {"block":"oak_sign[rotation=4]","from":[10,284,6],"to":[11,284,6]},
                  {"block":"azalea","from":[14,284,6],"to":[15,284,6]}]}
                """);
        String id = build.get("action").getAsString();
        DesignTest.approve(context, mcp);
        var done = action(mcp, "wait", id);
        var check = done.getAsJsonObject("supportCheck");
        require(done.has("phase") && "complete".equals(done.get("phase").getAsString())
                && done.has("changed") && done.get("changed").getAsInt() == 15
                && check != null && check.has("unsupported") && check.get("unsupported").getAsInt() == 4
                && !check.has("unknown") && check.has("samples") && check.getAsJsonArray("samples").size() == 4,
                "Incorrect flower, petal, standing sign or azalea support: " + done);

        for (int x : new int[]{2, 6, 10, 14}) {
            var pos = new BlockPos(x, 284, 6);
            require(check.getAsJsonArray("samples").asList().stream().map(item -> item.getAsJsonObject())
                    .anyMatch(sample -> Values.point(pos).equals(sample.get("at")) && sample.has("reason")
                            && sample.get("reason").getAsString().contains(pos.below().toShortString())),
                    "Expected a warning for the block directly below " + pos + ": " + check);
        }

        HistoryProbe.awaitVerified(context);
        world.getServer().runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(new BlockPos(2, 283, 6), Blocks.DIRT.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(new BlockPos(10, 283, 6), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(new BlockPos(14, 283, 6), Blocks.CLAY.defaultBlockState(), Block.UPDATE_CLIENTS);
            require(level.getBlockState(new BlockPos(14, 284, 6)).is(Blocks.AZALEA)
                    && level.getBlockState(new BlockPos(15, 284, 6)).is(Blocks.AZALEA),
                    "Both azaleas should survive on clay after repair");
            var petals = new BlockPos(6, 284, 6);
            var state = level.getBlockState(petals);
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(petals, Blocks.AIR.defaultBlockState(), flags);
            level.setBlock(petals, state, flags);
            require(state.is(Blocks.PINK_PETALS) && level.getBlockState(petals) == state
                    && !state.canSurvive(level, petals), "Expected independently replaced unsupported petals");
        });

        require(!action(mcp, "status", id).has("supportCheck"),
                "The old action still reported repaired or independently replaced decorations");
        LOGGER.info("Atelier verified flower, petal, standing sign and azalea support: {}", check);
    }

    private static void checkSupportLimits(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp) {
        record Loaded(boolean torch, boolean support) {
        }
        var server = world.getServer();
        var remote = new ChunkPos(64, 64);
        Supplier<Loaded> loaded = () -> server.computeOnServer(game -> {
            var cache = game.overworld().getChunkSource();
            return new Loaded(cache.getChunkNow(remote.x, remote.z) != null,
                    cache.getChunkNow(remote.x + 1, remote.z) != null);
        });

        String regions = context.computeOnClient(c -> {
            var anchors = AtelierClient.session().anchors();
            // The sampler keeps both endpoints. Put the two torches in sections flanking the carpet.
            anchors.add(new BlockPos(-1, 286, 0));
            anchors.extend(new BlockPos(15, 289, 31));
            int near = anchors.lastId();
            anchors.add(new BlockPos(1039, 284, 1024));
            return "[" + near + "," + anchors.lastId() + "]";
        });
        mcp.call("action", "{\"op\":\"claim\",\"regions\":" + regions + "}");
        var build = mcp.call("build", """
                {"options":{"pace":512},"parts":[
                  {"block":"wall_torch[facing=west]","from":[1039,284,1024]},
                  {"block":"stone","from":[0,286,0],"to":[15,286,31]},
                  {"block":"green_carpet","from":[0,287,0],"to":[15,287,31]},
                  {"block":"torch","from":[-1,289,4]}]}
                """);
        String id = build.get("action").getAsString();
        DesignTest.approve(context, mcp);
        var done = action(mcp, "wait", id);
        LOGGER.info("Atelier decoration placement finished, chunks={}, receipt={}", loaded.get(), done);
        require(done.has("phase") && "complete".equals(done.get("phase").getAsString())
                && done.has("changed") && done.get("changed").getAsInt() == 1026,
                "Decoration sampling fixture did not finish: " + done);

        HistoryProbe.awaitVerified(context);
        // Native placement may temporarily load the east neighbor. Retain only the torch chunk for the recheck.
        var ticket = new TicketType(1200, false, TicketType.TicketUse.LOADING);
        server.runOnServer(game -> game.overworld().getChunkSource().addTicketWithRadius(ticket, remote, 0));
        try {
            var expected = new Loaded(true, false);
            var before = loaded.get();
            for (int tick = 0; tick < 600 && !expected.equals(before); tick++) {
                context.waitTick();
                before = loaded.get();
            }

            require(expected.equals(before), "No unloaded support boundary for the remote torch: " + before);
            var status = action(mcp, "status", id);
            var after = loaded.get();
            var check = status.getAsJsonObject("supportCheck");
            LOGGER.info("Atelier decoration support recheck, before={}, after={}, receipt={}", before, after, status);
            require(before.equals(after), "Support query changed chunk availability: " + before + " -> " + after);
            require(check != null && check.has("unknown") && check.get("unknown").getAsInt() == 1
                    && check.has("unsampled") && check.get("unsampled").getAsInt() == 2
                    && check.has("unsupported") && check.get("unsupported").getAsInt() == 1
                    && check.has("samples") && check.getAsJsonArray("samples").size() == 1,
                    "Incomplete support coverage was misreported: " + status);
            var sample = check.getAsJsonArray("samples").get(0).getAsJsonObject();
            require(sample.has("at") && sample.get("at").toString().equals("[-1,289,4]"),
                    "Sampling missed the local torch: " + status);
        } finally {
            server.runOnServer(game -> game.overworld().getChunkSource().removeTicketWithRadius(ticket, remote, 0));
        }

        var undo = HistoryProbe.playerAction(context, "{\"op\":\"undo\",\"action\":\"" + id + "\"}");
        var undone = action(mcp, "wait", undo.get("action").getAsString());
        require(undone.has("changed") && undone.get("changed").getAsInt() == 1026 && !undone.has("supportCheck"),
                "Could not restore decoration sampling fixture: " + undone);
    }

    private static void compareBridgeSites(TestSingleplayerContext world, StdioClient mcp, int region) {
        var area = BlockBox.of(new BlockPos(10, 64, -3), new BlockPos(21, 82, 19));
        var before = world.getServer().computeOnServer(server -> {
            var states = new ArrayList<BlockState>();
            for (var pos : area) {
                states.add(server.overworld().getBlockState(pos));
            }

            return states;
        });
        int actions = mcp.call("project", "{\"op\":\"resume\",\"region\":" + region + "}").get("actionCount")
                .getAsInt();
        for (int x : new int[]{13, 16}) {
            for (String block : List.of("gold_block", "oak_planks")) {
                var result = mcp.call("survey", """
                        {"from":[%d,80,0],"to":[%d,80,16],"mode":"match","block":"%s"}
                        """.formatted(x, x + 4, block));
                int expected = x == 13 ? 1 : 0;
                require(result.get("unknown").getAsInt() == 0 && result.get("matched").getAsInt() == expected
                        && result.get("different").getAsInt() == 85 - expected,
                        "Bridge site comparison mismatch: " + result);
            }
        }

        require(mcp.call("project", "{\"op\":\"resume\",\"region\":" + region + "}").get("actionCount")
                .getAsInt() == actions,
                "Bridge site comparison created an action");
        world.getServer().runOnServer(server -> {
            int i = 0;
            for (var pos : area) {
                require(server.overworld().getBlockState(pos).equals(before.get(i++)),
                        "Bridge site comparison changed the world at " + pos);
            }
        });

        LOGGER.info("Fixed-input bridge site comparison completed without world changes or new actions");
    }

    private static void capture(StdioClient mcp, String id, TestSingleplayerContext world) {
        var shot = mcp.raw("capture", """
                {"from":[10,64,-3],"to":[21,82,19],"options":{"eye":[30,98,-4],"target":[15.5,76,8],"fov":43}}
                """);
        save(shot, "atelier-bridge");
        // Grass under the bridge can turn to dirt between otherwise identical captures.
        int randomTicks = world.getServer().computeOnServer(server -> {
            var rule = server.overworld().getGameRules().getRule(GameRules.RULE_RANDOMTICKING);
            int previous = rule.get();
            rule.set(0, server);
            return previous;
        });
        JsonObject automatic;

        try {
            automatic = mcp.raw("capture", "{\"action\":\"" + id + "\",\"save\":\"river\"}");
            save(automatic, "atelier-auto");
            var repeated = mcp.raw("capture", "{\"camera\":\"river\"}");
            require(automatic.getAsJsonArray("content").get(1).equals(repeated.getAsJsonArray("content").get(1)),
                    "Replaying a named camera changed the frame");
            checkRefresh(mcp, world, repeated);
        } finally {
            world.getServer().runOnServer(server -> server.overworld().getGameRules()
                    .getRule(GameRules.RULE_RANDOMTICKING).set(randomTicks, server));
        }

        var side = mcp.raw("capture", "{\"action\":\"" + id + "\",\"view\":\"side\"}");
        save(side, "atelier-side");
        var rotation = mcp.raw("capture", """
                {"from":[10,64,-3],"to":[21,82,19],"save":"angled",
                 "options":{"focus":{"from":[13,80,0],"to":[17,80,16]},
                 "eye":[31,92,-6],"rotation":[47,29,10],"fov":34.3,"width":1200,"height":720}}
                """);
        save(rotation, "atelier-rotation");
        var again = mcp.raw("capture", "{\"camera\":\"angled\"}");
        require(rotation.getAsJsonArray("content").get(1).equals(again.getAsJsonArray("content").get(1)),
                "Independent rotation changed across a saved shot");
        var rotationInfo = StdioClient.read(rotation, 0);
        require(!rotationInfo.has("target") && rotationInfo.get("rays").getAsInt() == 0
                && StdioClient.read(again, 0).get("rays").getAsInt() == 0, "Fixed views must skip viewpoint search");
        var info = StdioClient.read(automatic, 0);
        require(!info.get("clipped").getAsBoolean() && info.get("candidates").getAsInt() > 1
                && info.get("rays").getAsInt() <= 168,
                "Auto camera clipped the subject or tried only one angle");
        require(info.get("farPixelsPerBlock").getAsDouble() >= 30
                && info.get("visibleFaceSamples").getAsInt() > 0
                && info.get("facePixelsPerBlockP25").getAsDouble() >= 20, "Insufficient bridge resolution: " + info);
        var overview = mcp.raw("capture", """
                {"from":[-43,72,2],"to":[73,85,14],"view":"overview"}
                """);
        require(overview.getAsJsonArray("content").size() == 3
                && StdioClient.read(overview, 0).has("detail"), "Wide shot did not include a readable detail");
        LOGGER.info("Atelier C auto camera {}", info);
    }

    private static void checkRefresh(StdioClient mcp, TestSingleplayerContext world, JsonObject reference) {
        var original = reference.getAsJsonArray("content").get(1);
        String saved = "{\"camera\":\"river\"}";
        long[] calls = new long[5];
        for (int i = 0; i < calls.length; i++) {
            long start = System.nanoTime();
            var shot = mcp.raw("capture", saved);
            calls[i] = System.nanoTime() - start;
            require(original.equals(shot.getAsJsonArray("content").get(1)), "Stable camera changed without edits");
        }

        long start = System.nanoTime();
        world.getServer().runOnServer(server -> server.overworld().setBlock(RiverFixture.PROTECTED,
                Blocks.RED_CONCRETE.defaultBlockState(), 2));
        try {
            var changed = mcp.raw("capture", saved);
            require(!original.equals(changed.getAsJsonArray("content").get(1)), "Cached image hid an edit");
            save(changed, "atelier-after-edit");
        } finally {
            world.getServer().runOnServer(server -> server.overworld().setBlock(RiverFixture.PROTECTED,
                    Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        }

        long refresh = System.nanoTime() - start;
        var reset = mcp.raw("capture", saved);
        if (!original.equals(reset.getAsJsonArray("content").get(1))) {
            save(reset, "atelier-after-reset");
            throw new AssertionError("Camera failed to show the restored marker");
        }

        Arrays.sort(calls);
        LOGGER.info("Atelier camera stdio median {} ms for 5 repeats, changed world {} ms including edit and restore",
                calls[2] / 1_000_000.0, refresh / 1_000_000.0);
    }

    private static void save(JsonObject shot, String name) {
        var content = shot.getAsJsonArray("content");
        require(content.size() >= 2, "No image returned: " + content.get(0));
        var encoded = content.get(1).getAsJsonObject().get("data").getAsString();
        try {
            Files.write(Path.of(name + ".png"), Base64.getDecoder().decode(encoded));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void cameraProjects(ClientGameTestContext context, StdioClient mcp, int first) {
        var anchors = AtelierClient.session().anchors();
        int other = context.computeOnClient(c -> {
            anchors.add(new BlockPos(26, 80, 7));
            return anchors.lastId();
        });
        var next = mcp.raw("capture", """
                {"from":[26,80,7],"to":[26,80,7],"region":%d,"save":"river",
                 "options":{"eye":[27,85,1],"target":[26,80,7]}}
                """.formatted(other));
        require(!next.has("isError") && StdioClient.read(next, 0).has("saved"), "Second camera lost " + next.keySet());
        String choose = "{\"camera\":\"river\",\"region\":" + other + "}";
        var repeated = mcp.raw("capture", choose);
        require(repeated.getAsJsonArray("content").size() >= 2
                && next.getAsJsonArray("content").get(1).equals(repeated.getAsJsonArray("content").get(1)),
                "Reshoot used the wrong project");
        int join = context.computeOnClient(c -> {
            anchors.add(new BlockPos(21, 80, 7));
            require(anchors.extend(new BlockPos(26, 80, 7)), "Could not join camera projects");
            return anchors.lastId();
        });

        var ambiguous = mcp.raw("capture", choose);
        require(ambiguous.has("isError") && ambiguous.toString().contains("cameraSource"), "Ambiguous camera selected");
        var merged = mcp.call("project", "{\"op\":\"list\",\"kind\":\"camera\",\"region\":" + first + "}");
        int count = 0;
        for (var item : merged.getAsJsonArray("entries")) {
            var entry = item.getAsJsonObject();
            if (!entry.get("name").getAsString().equals("river")) {
                continue;
            }

            var shot = mcp.raw("capture", "{\"camera\":\"river\",\"cameraSource\":" + entry.get("source") + "}");
            require(!shot.has("isError") && StdioClient.read(shot, 0).get("from")
                    .equals(entry.getAsJsonObject("area").get("from")), "Camera source ignored");
            count++;
        }

        require(count == 2, "Missing camera records after merging");
        context.runOnClient(c -> anchors.remove(anchors.managed().indexOf(anchors.find(join))));
        require(!mcp.raw("capture", choose).has("isError"), "Camera not separated after splitting");
    }

    private static void shortcutHistory(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp) {
        var session = AtelierClient.session();
        var point = new HistoryProbe(context);
        var start = mcp.call("build", """
                {"label":"Keyboard history","parts":[{"block":"stone_bricks","from":[12,89,-2],"to":[13,89,-2]}]}
                """);
        DesignTest.approve(context, mcp);
        require(await(context, mcp, start.get("action").getAsString()).get("changed").getAsInt() == 2,
                "Could not prepare the shortcut test");
        HistoryProbe.awaitVerified(context);
        var clear = new BlockPos(12, 89, -2);
        var conflict = new BlockPos(13, 89, -2);
        world.getServer().runOnServer(server -> server.overworld().setBlock(conflict,
                Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        context.runOnClient(client -> session.draft(""));
        context.getInput().pressKey(GLFW.GLFW_KEY_Y);
        context.waitForScreen(AtelierScreen.class);

        try {
            for (int key : new int[]{GLFW.GLFW_KEY_Z, GLFW.GLFW_KEY_Y}) {
                var input = context.getInput();
                input.holdControl();
                try {
                    input.pressKey(key);
                } finally {
                    input.releaseControl();
                }

                context.waitTicks(6);
                world.getServer().runOnServer(server -> require(
                        server.overworld().getBlockState(clear).is(Blocks.STONE_BRICKS)
                                && server.overworld().getBlockState(conflict).is(Blocks.GOLD_BLOCK),
                        "An empty text shortcut edited the world"));
            }
        } finally {
            context.runOnClient(client -> client.screen.onClose());
        }

        point.rejected(1);
        world.getServer().runOnServer(server -> {
            require(server.overworld().getBlockState(clear).is(Blocks.STONE_BRICKS)
                    && server.overworld().getBlockState(conflict).is(Blocks.GOLD_BLOCK),
                    "A conflicting rewind partially applied");
            server.overworld().setBlock(clear, Blocks.AIR.defaultBlockState(), 2);
            server.overworld().setBlock(conflict, Blocks.AIR.defaultBlockState(), 2);
        });
    }

    private static void stopTest(ClientGameTestContext context, StdioClient mcp) {
        var session = AtelierClient.session();
        int region = DesignTest.claimArea(context, mcp, new BlockPos(12, 82, -2), new BlockPos(24, 83, 16));
        String plan = """
                {"label":"First stop deck","options":{"pace":1,"request":"%s"},
                 "parts":[{"block":"stone_bricks","from":[13,82,0],"to":[17,82,16]}]}
                """.formatted(UUID.randomUUID());
        var start = mcp.call("build", plan);
        String id = start.get("action").getAsString();
        DesignTest.approve(context, mcp);
        context.waitTicks(13);
        context.getInput().pressKey(GLFW.GLFW_KEY_Y);
        context.waitForScreen(AtelierScreen.class);
        context.runOnClient(ConnectionScreenTest::stop);
        context.waitTicks(4);
        var stopped = action(mcp, "status", id);
        int count = stopped.get("changed").getAsInt();
        require(stopped.get("phase").getAsString().equals("stopped") && count > 0 && count < 85,
                "Stop button did not stop work: " + stopped);
        context.waitTicks(8);
        require(action(mcp, "details", id).getAsJsonArray("changes").size() == count,
                "Writes landed after stop");

        var receipt = mcp.call("context", "{}").getAsJsonObject("lastStop");
        require(receipt.get("state").getAsString().equals("confirmed"), "The completed stop was never confirmed");
        context.runOnClient(client -> {
            var status = I18n.get("atelier.stopped", count, 0);
            require(session.status().contains(status), "The current stop was absent from the status");
            require(session.lines().stream().noneMatch(line -> line.author().equals("Atelier")
                    && (line.text().contains("First stop deck") || line.text().contains(status))),
                    "A confirmed stop was echoed into the chat");
        });
        LOGGER.info("Atelier B button stopped after {} confirmed edits, no tail writes", count);
        var rejected = mcp.raw("build", """
                {"parts":[{"block":"stone_bricks","from":[13,82,16]}]}
                """);
        require(rejected.has("isError") && rejected.get("isError").getAsBoolean()
                && rejected.toString().contains("Construction paused"),
                "A fresh action from the interrupted agent was not stopped");
        for (String operation : List.of("undo", "redo")) {
            require(mcp.rejectedAction("{\"op\":\"" + operation + "\",\"action\":\"" + id + "\"}").has("isError"),
                    "The interrupted agent could still submit " + operation);
        }

        context.runOnClient(client -> client.screen.onClose());
        resume(context, mcp);
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        require(mcp.call("context", "{}").getAsJsonObject("lastStop").equals(receipt),
                "Resuming changed the confirmed stop receipt");
        context.runOnClient(client -> {
            require(!session.status().contains(I18n.get("atelier.stopped", count, 0)),
                    "Status still reports a confirmed past stop");
            require(session.lines().stream().noneMatch(line -> line.author().equals("Atelier")
                    && line.text().contains(I18n.get("atelier.stopped", count, 0))),
                    "Resuming inserted a redundant stop summary into the chat");
        });

        var replayed = mcp.call("build", plan);
        require(id.equals(replayed.get("action").getAsString())
                && "stopped".equals(replayed.get("phase").getAsString()) && replayed.get("changed").getAsInt() == count,
                "Resubmitting the original request started it again after resume: " + replayed);
        var marker = new HistoryProbe(context);
        var fresh = mcp.call("build", """
                {"label":"After stop","parts":[{"block":"stone_bricks","from":[12,82,-2]}]}
                """);
        DesignTest.approve(context, mcp);
        var freshDone = await(context, mcp, fresh.get("action").getAsString());
        require(freshDone.get("phase").getAsString().equals("complete")
                && freshDone.get("changed").getAsInt() == 1,
                "A new ordinary MCP action did not complete after resume: " + freshDone);
        var readback = mcp.call("survey", """
                {"from":[12,82,-2],"to":[12,82,-2],"mode":"match","block":"stone_bricks"}
                """);
        require(readback.get("matched").getAsInt() == 1, "New action did not reach the world: " + readback);
        marker.rewind(1);
        require(action(mcp, "status", id).get("changed").getAsInt() == count,
                "Resuming restarted a cancelled action");
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
        consecutiveStopTest(context, mcp, stopped);
    }

    static void resume(ClientGameTestContext context, StdioClient mcp) {
        var session = AtelierClient.session();
        require(mcp.raw("action", "{\"op\":\"resume\"}").has("isError"), "Model cleared the player's stop");
        context.runOnClient(c -> require(session.send("Continue with the river fixture"), "No follow-up message"));
        var received = mcp.raw("context", "{}");
        require(StdioClient.read(received, 1).getAsJsonArray("playerMessages").size() == 1
                && !StdioClient.read(received, 0).get("constructionPaused").getAsBoolean(),
                "Only delivery of a new player instruction can resume dispatch");
    }

    private static void consecutiveStopTest(ClientGameTestContext context, StdioClient mcp, JsonObject firstStop) {
        var session = AtelierClient.session();
        String unresolvedId = UUID.randomUUID().toString();
        // Keep an earlier observation alive with a synthetic unsettled tail alongside the real settled action.
        var unresolved = new JsonObject();
        unresolved.addProperty("action", unresolvedId);
        unresolved.addProperty("phase", "stopping");
        unresolved.addProperty("changed", 0);
        unresolved.addProperty("unconfirmed", 1);
        var previous = new JsonArray();
        previous.add(firstStop);
        previous.add(unresolved);
        context.runOnClient(client -> session.link().observeStop(previous, ignored -> {
        }));

        try {
            var start = mcp.call("build", """
                    {"label":"Second stop deck","options":{"pace":1},
                     "parts":[{"block":"red_concrete","from":[20,83,0],"to":[24,83,16]}]}
                    """);
            String secondId = start.get("action").getAsString();
            DesignTest.approve(context, mcp);
            context.waitTicks(13);
            context.getInput().pressKey(GLFW.GLFW_KEY_Y);
            context.waitForScreen(AtelierScreen.class);
            context.runOnClient(ConnectionScreenTest::stop);
            context.waitTicks(4);

            var report = mcp.call("context", "{}").getAsJsonObject("lastStop");
            var actions = report.getAsJsonArray("actions").asList().stream()
                    .map(item -> item.getAsJsonObject()).toList();
            boolean keepsUnresolved = actions.stream()
                    .anyMatch(action -> unresolvedId.equals(action.get("action").getAsString())
                            && action.get("unconfirmed").getAsInt() == 1);
            require(actions.size() == 2 && keepsUnresolved,
                    "The second stop did not keep the earlier unresolved tail: " + report);
            var second = actions.stream().filter(action -> secondId.equals(action.get("action").getAsString()))
                    .findFirst().orElseThrow();
            require(second.get("changed").getAsInt() > 0 && second.has("lastChanged"),
                    "The second stop did not include its actual new writes: " + report);
            require(actions.stream().noneMatch(action -> action.get("action").equals(firstStop.get("action"))),
                    "The second stop reported the earlier confirmed position again");
            int changed = second.get("changed").getAsInt();
            context.runOnClient(client -> require(
                    session.lines().stream().noneMatch(line -> line.author().equals("Atelier")
                            && (line.text().contains("Second stop deck")
                                    || line.text().contains(I18n.get("atelier.stopped", changed, 1)))),
                    "Stopping appended a duplicate chat message"));

            resume(context, mcp);
            context.runOnClient(client -> require(session.status().contains(I18n.get("atelier.stopped", changed, 1)),
                    "Resuming hid a stop that still had an unresolved action"));
        } finally {
            context.runOnClient(client -> {
                session.link().clearStopObservation();
                if (client.screen instanceof AtelierScreen) {
                    client.screen.onClose();
                }
            });
        }
    }

    private static JsonObject action(StdioClient mcp, String operation, String id) {
        return mcp.call("action", "{\"op\":\"" + operation + "\",\"action\":\"" + id + "\"}");
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 40; i++) {
            var status = action(mcp, "status", id);
            if (!status.get("phase").getAsString().equals("running")
                    && !status.get("phase").getAsString().equals("queued")) {
                return status;
            }

            context.waitTicks(4);
        }
        throw new AssertionError("Action timed out: " + id);
    }

    private static void require(boolean pass, String reason) {
        if (!pass) {
            throw new AssertionError(reason);
        }
    }
}
