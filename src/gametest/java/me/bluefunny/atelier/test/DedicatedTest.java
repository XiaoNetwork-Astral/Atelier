package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import com.google.gson.JsonObject;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.SelectionSyncChecks;

final class DedicatedTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(DedicatedTest.class);

    private DedicatedTest() {
    }

    static void run(ClientGameTestContext context) {
        Properties properties = new Properties();
        properties.setProperty("server-ip", "127.0.0.1");
        // The Fabric connector reads the configured port, even after binding to port zero.
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            properties.setProperty("server-port", Integer.toString(socket.getLocalPort()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        properties.setProperty("level-name", "atelier-dedicated");
        properties.setProperty("gamemode", "creative");
        properties.setProperty("force-gamemode", "true");
        properties.setProperty("spawn-protection", "0");
        boolean peer = Boolean.getBoolean("atelier.test.peer");
        properties.setProperty("max-players", peer ? "2" : "1");

        var builder = context.worldBuilder().adjustSettings(settings -> {
            settings.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
            settings.setAllowCommands(true);
        });
        try (TestDedicatedServerContext dedicated = builder.createServer(properties)) {
            try (var connection = dedicated.connect()) {
                String playerName = dedicated.computeOnServer(server -> {
                    var players = server.getPlayerList().getPlayers();
                    if (players.size() != 1) {
                        throw new AssertionError("Dedicated test must connect exactly one client");
                    }

                    return players.getFirst().getGameProfile().getName();
                });
                dedicated.runCommand("op " + playerName);
                dedicated.runCommand("gamemode creative " + playerName);
                dedicated.runOnServer(server -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    if (!server.getPlayerList().isOp(player.getGameProfile()) || !player.isCreative()) {
                        throw new AssertionError("Dedicated test player must be op and in creative mode");
                    }

                    RiverFixture.reset(server.overworld(), false);
                    player.teleportTo(15.5, 80, -1.5);
                });
                RiverTest.awaitAxiom(context, dedicated);
                context.waitTicks(5);
                context.runOnClient(client -> {
                    if (client.screen instanceof AxiomIntroductionScreen tutorial) {
                        tutorial.onClose();
                    }
                });

                context.waitFor(client -> !client.isPaused(), 20);

                var session = AtelierClient.session();
                Path descriptor = null;
                try {
                    descriptor = context.computeOnClient(client -> {
                        if (client.level == null || session.connected()) {
                            throw new AssertionError("Dedicated client session was not ready for MCP");
                        }

                        try {
                            session.connectMcp();
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }

                        return session.descriptor().toAbsolutePath();
                    });
                    try (var mcp = new StdioClient(context, descriptor)) {
                        mcp.call("context", "{}");
                        DesignTest.claimArea(context, mcp, new BlockPos(10, 64, -3), new BlockPos(21, 82, 19));
                        var previous = mcp.raw("capture", "{\"camera\":\"river\"}");
                        require(previous.has("isError") && previous.get("isError").getAsBoolean(),
                                "A saved camera from the singleplayer world leaked into a different server");
                        verifySurvey(mcp);
                        String brushAction = buildBrush(context, mcp);
                        verifyMatch(mcp, 11, 80, 7, 13, 80, 9, "stone_bricks", 9);

                        DesignTest.reclaim(context, mcp);
                        String shapeAction = buildShape(context, mcp);
                        verifyMatch(mcp, 17, 79, 7, 19, 81, 9, "stone_bricks", 27);
                        verifyCapture(mcp);

                        String shapeUndo = undo(context, mcp, shapeAction, 27);
                        verifyMatch(mcp, 17, 79, 7, 19, 81, 9, "air", 27);
                        String brushUndo = undo(context, mcp, brushAction, 9);
                        verifyMatch(mcp, 11, 80, 7, 13, 80, 9, "air", 9);
                        require(!shapeUndo.equals(brushUndo), "Each native edit must have its own undo action");
                        verifyMatch(mcp, 15, 80, 9, 15, 80, 9, "gold_block", 1);
                        LOGGER.info("Dedicated server bridge verified brush, native shape, readback and undo");
                        context.waitFor(c -> !session.anchors().hasLocks(), 120);
                        context.runOnClient(c -> session.anchors().clear());
                        if (peer) {
                            PeerTest.run(context, dedicated, mcp,
                                    Integer.parseInt(properties.getProperty("server-port")));
                        } else {
                            StructureWorkflowTest.importArea(context, dedicated, mcp);
                            DimensionHandoffTest.run(context, dedicated, mcp);
                        }
                    }
                } finally {
                    context.runOnClient(client -> {
                        if (peer) {
                            session.title("Server chat");
                            session.draft("Server draft");
                        }

                        session.disconnect();
                    });
                }
                context.waitFor(client -> session.link().idle(), 60);
                if (descriptor != null && Files.exists(descriptor)) {
                    throw new AssertionError("MCP descriptor remained after dedicated session disconnect");
                }
            }

            context.runOnClient(client -> {
                if (client.level != null || AtelierClient.session().connected()) {
                    throw new AssertionError("Dedicated client remained connected after test teardown");
                }
            });
            if (peer) {
                try (var reconnect = dedicated.connect()) {
                    context.waitTicks(10);
                    context.runOnClient(client -> {
                        var root = AtelierClient.session();
                        var restored = root.conversations().active();
                        require(!root.connected() && !restored.connected() && restored.title().equals("Server chat")
                                && restored.draft().equals("Server draft"), "Lost chat on server reconnect");
                    });
                    LOGGER.info("Dedicated server conversation restored offline");
                    var managed = context.computeOnClient(c -> SelectionSyncChecks.rejoined()
                            .thenCompose(ignored -> SelectionSyncChecks.manage(c.player.getUUID()))
                            .thenCompose(ignored -> SelectionSyncChecks.removed()));
                    context.waitFor(c -> managed.isDone(), 320);
                    managed.join();
                    LOGGER.info("Atelier peer verified unvisited selection management after reconnect");
                }
            }
        }
        LOGGER.info("Dedicated server test passed with {} local test client(s)", peer ? 2 : 1);
    }

    private static void verifySurvey(StdioClient mcp) {
        var summary = mcp.call("survey", """
                {"from":[10,64,-3],"to":[21,82,19],"mode":"summary"}
                """);
        require(summary.get("ok").getAsBoolean(), "Dedicated river survey failed: " + summary);
        require(summary.getAsJsonObject("volume").get("unknown").getAsInt() == 0,
                "Dedicated river survey returned unknown cells: " + summary);
        require(summary.getAsJsonObject("materialHistogram").has("minecraft:water"),
                "Dedicated river survey missed the water channel");
    }

    private static String buildBrush(ClientGameTestContext context, StdioClient mcp) {
        var draft = mcp.call("build", """
                {"label":"Dedicated native disk brush","options":{"pace":32},
                 "parts":[{"shape":"brush","brush":"disk","radius":1,
                           "center":[12,80,8],"block":"stone_bricks"}]}
                """);
        require(draft.get("planned").getAsInt() == 9, "Unexpected native disk brush plan: " + draft);
        DesignTest.approve(context, mcp);
        return await(context, mcp, draft.get("action").getAsString(), 9);
    }

    private static String buildShape(ClientGameTestContext context, StdioClient mcp) {
        var draft = mcp.call("shape", """
                {"type":"cuboid","center":[18,80,8],"size":[3,3,3],"block":"stone_bricks",
                 "options":{"label":"Dedicated native cuboid","pace":32}}
                """);
        require(draft.get("planned").getAsInt() == 27, "Unexpected native cuboid plan: " + draft);
        DesignTest.approve(context, mcp);
        return await(context, mcp, draft.get("action").getAsString(), 27);
    }

    private static String await(ClientGameTestContext context, StdioClient mcp, String id, int expectedChanges) {
        for (int attempt = 0; attempt < 60; attempt++) {
            JsonObject status = mcp.call("action", """
                    {"op":"status","action":"%s"}
                    """.formatted(id));
            String phase = status.get("phase").getAsString();
            if (!phase.equals("running") && !phase.equals("queued")) {
                require(phase.equals("complete"), "Dedicated edit did not finish: " + status);
                require(status.get("changed").getAsInt() == expectedChanges
                        && status.get("unconfirmed").getAsInt() == 0,
                        "Dedicated edit was not fully confirmed: " + status);
                HistoryProbe.awaitVerified(context);
                return id;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Dedicated action timed out: " + id);
    }

    private static String undo(ClientGameTestContext context, StdioClient mcp, String id, int expectedChanges) {
        JsonObject inverse = HistoryProbe.playerAction(context, """
                {"op":"undo","action":"%s"}
                """.formatted(id));
        return await(context, mcp, inverse.get("action").getAsString(), expectedChanges);
    }

    private static void verifyMatch(
            StdioClient mcp,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            String block,
            int expected) {
        JsonObject report = mcp.call("survey", """
                {"from":[%d,%d,%d],"to":[%d,%d,%d],"mode":"match","block":"%s"}
                """.formatted(minX, minY, minZ, maxX, maxY, maxZ, block));
        require(report.get("ok").getAsBoolean() && report.get("unknown").getAsInt() == 0
                && report.get("matched").getAsInt() == expected && report.get("different").getAsInt() == 0,
                "Dedicated world readback differed for " + block + ": " + report);
    }

    private static void verifyCapture(StdioClient mcp) {
        var capture = mcp.raw("capture", """
                {"from":[10,64,-3],"to":[21,82,19],"options":{"eye":[30,98,-4],"target":[15.5,79,8],"fov":43}}
                """);
        var content = capture.getAsJsonArray("content");
        require(content.size() >= 2, "Dedicated capture did not return an image");
        var image = content.get(1).getAsJsonObject();
        require("image".equals(image.get("type").getAsString())
                && "image/png".equals(image.get("mimeType").getAsString())
                && image.get("data").getAsString().length() > 1000,
                "Dedicated capture returned an invalid PNG payload");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
