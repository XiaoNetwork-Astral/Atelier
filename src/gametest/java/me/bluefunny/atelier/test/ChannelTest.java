package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.bridge.PromptHook;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/** Exercises the game end of a Claude channel without speaking to a real model service. */
final class ChannelTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChannelTest.class);

    private ChannelTest() {
    }

    static void run(ClientGameTestContext context,
            TestServerContext server) {
        channelDelivery(context);
        // The isolated integration fixture has no MCP archive. The river workflow already used HTTP.
        if (Boolean.getBoolean("atelier.test.integrations")) {
            switchWithoutRecipient(context, false);
        }
        ordinaryIsolation(context);
        switchWithoutRecipient(context, true);
        ordinaryReconnectAfterStop(context);
        scenarios(context);
        int x = 1;

        for (String op : List.of("discard", "start", "hide", "stop", "read")) {
            pendingReview(context, server, op, new BlockPos(x++, 166, 3));
        }
    }

    private static void pendingReview(ClientGameTestContext context,
            TestServerContext server, String op, BlockPos pos) {
        var session = AtelierClient.session();
        var a = session.anchors();
        var descriptor = connect(context, false);
        try (var mcp = new StdioClient(context, descriptor)) {
            mcp.call("context", "{}");
            int region = context.computeOnClient(c -> {
                a.clear();
                a.add(pos);
                session.send("Review fixture");
                return a.lastId();
            });

            require(mcp.raw("context", "{}").toString().contains("Review fixture"), "Missing new work instruction");
            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
            String build = "{\"parts\":[{\"from\":" + Values.point(pos) + ",\"block\":\"stone\"}]}";
            mcp.call("build", build);
            mcp.call("action", "{\"op\":\"present\"}");
            server.runOnServer(game -> game.overworld().setBlock(pos,
                    Blocks.GLASS.defaultBlockState(), 2));
            context.runOnClient(c -> session.design().approve());
            context.waitFor(c -> session.design().canOverride(), 100);
            if (op.equals("read")) {
                require(mcp.raw("context", "{}").toString().contains("siteChange"), "Lost pending review");
                mcp.expectChanged(build, pos);
                mcp.reread(pos, pos);
                require(mcp.call("build", build).get("planned").getAsInt() == 1, "Revised target rejected");
                return;
            }

            context.waitTicks(9);
            context.runOnClient(c -> {
                switch (op) {
                    case "stop" -> session.interrupt();
                    case "start" -> session.design().approve();
                    case "hide" -> {
                        a.add(pos);
                        var mask = a.find(a.lastId());
                        a.permission(mask, Anchors.Permission.DENY);
                        require(a.hidden(mask.bounds()), "Missing mask");
                    }

                    default -> session.design().discard();
                }
            });
            context.waitFor(c -> session.link().idle(), 100);
            if (op.equals("start")) {
                context.waitFor(c -> c.level.getBlockState(pos).is(Blocks.STONE), 100);
            }

            var response = mcp.raw("context", "{}");
            require(response.getAsJsonArray("content").size() == 1 && !response.toString().contains("siteChange"),
                    "Obsolete review after " + op + " " + response);
            if (op.equals("stop")) {
                require(StdioClient.read(response, 0).get("constructionPaused").getAsBoolean(),
                        "Review resumed a stop");
            }
        } finally {
            context.runOnClient(c -> {
                session.design().discard();
                session.disconnect();
                a.clear();
            });

            context.waitFor(c -> session.link().idle(), 100);
        }
    }

    private static void channelDelivery(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, true);
        String early = "Leave this entrance open";
        String live = "Keep the southern path clear";
        String afterReconnect = "Inspect the reconnected channel";
        try {
            sendSelected(context, early, RiverFixture.NORTH);
            context.runOnClient(client -> require(
                    !session.ready() && session.lines().stream().noneMatch(line -> early.equals(line.text())),
                    "Unconnected channel accepted a message"));
            long earlyId;
            long liveId;
            try (var selected = new StdioClient(context, descriptor);
                    var other = new StdioClient(context, descriptor)) {
                sendSelected(context, early, RiverFixture.NORTH);
                earlyId = channelMessage(selected, early, RiverFixture.NORTH);
                assertLineStatus(context, early, "atelier.channel_queued");
                require(other.raw("context", "{}").get("isError").getAsBoolean(),
                        "A second initialized connection took over the Claude session");

                sendSelected(context, live, RiverFixture.SOUTH);
                liveId = channelMessage(selected, live, RiverFixture.SOUTH);
                assertLineStatus(context, live, "atelier.channel_queued");
                require(earlyId != liveId, "Distinct channel submissions reused a message ID");
                require(selected.raw("context", "{}").getAsJsonArray("content").size() == 1,
                        "Channel delivery also attached its message to a tool");
                selected.assertNoNotifications();
                other.assertNoNotifications();
                selected.call("message", "{\"text\":\"I will keep the entrance open\"}");
                context.runOnClient(game -> require(
                        session.lines().getLast().text().equals("I will keep the entrance open"),
                        "The channel reply failed to reach game chat"));
                other.closeInputAndWait();
                selected.closeInputAndWait();
            }

            try (var successor = new StdioClient(context, descriptor)) {
                require(successor.raw("context", "{}").getAsJsonArray("content").size() == 1,
                        "Reconnecting attached old channel messages to a tool");
                successor.assertNoNotifications();
                sendSelected(context, afterReconnect, RiverFixture.NORTH);
                long newId = channelMessage(successor, afterReconnect, RiverFixture.NORTH);
                require(newId != earlyId && newId != liveId, "The new channel replayed an earlier message ID");
                assertLineStatus(context, afterReconnect, "atelier.channel_queued");
                successor.assertNoNotifications();
            }

            LOGGER.info("Atelier E Claude channel rejected early delivery, exclusive recipients and no replay");
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    private static void switchWithoutRecipient(ClientGameTestContext context, boolean restoredMcp) {
        var session = AtelierClient.session();
        String undelivered = "Keep this request on the selected channel";
        connect(context, true);
        try {
            sendSelected(context, undelivered, RiverFixture.NORTH);
            context.runOnClient(client -> require(!session.ready(), "Uninitialized channel reported ready"));
            context.runOnClient(game -> session.interrupt());
            var descriptor = connect(context, false);
            context.runOnClient(
                    client -> require(session.lines().stream().noneMatch(line -> undelivered.equals(line.text())),
                            "Offline text reached the next session"));
            try (var successor = new StdioClient(context, descriptor)) {
                var reply = successor.raw("context", "{}");
                require(reply.getAsJsonArray("content").size() == 1,
                        "The new bridge received a request intended for the previous channel");

                boolean paused = StdioClient.read(reply, 0).get("constructionPaused").getAsBoolean();
                if (restoredMcp) {
                    context.runOnClient(c -> require(session.lines().stream()
                            .anyMatch(line -> line.text().equals("I have the original selection")),
                            "The independent MCP conversation was not restored"));
                    require(!paused, "Switching transport stopped a different archived conversation");
                } else {
                    require(paused, "Switching transport bypassed the player's stop");
                    require(successor.raw("action", "{\"op\":\"resume\"}").has("isError"),
                            "A new transport granted itself permission");
                }

                successor.assertNoNotifications();
            }
            context.runOnClient(game -> session.disconnect());
            var switched = connect(context, true);
            try (var channel = new StdioClient(context, switched)) {
                require(channel.call("context", "{}").get("constructionPaused").getAsBoolean(),
                        "An explicit disconnect bypassed the player's stop");
                sendSelected(context, "Resume the external channel", RiverFixture.SOUTH);
                channelMessage(channel, "Resume the external channel", RiverFixture.SOUTH);
                require(!channel.call("context", "{}").get("constructionPaused").getAsBoolean(),
                        "A fresh channel message did not resume work");
            }
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    private static void sendSelected(ClientGameTestContext context, String text, BlockPos point) {
        var session = AtelierClient.session();
        context.runOnClient(game -> {
            session.anchors().clear();
            session.anchors().add(point);
            session.send(text);
            session.anchors().clear();
        });
    }

    private static void assertLineStatus(ClientGameTestContext context, String text, String translationKey) {
        var session = AtelierClient.session();
        context.runOnClient(game -> require(
                session.lines().stream()
                        .anyMatch(line -> line.text().equals(text) && line.status().equals(I18n.get(translationKey))),
                "Unexpected delivery state for " + text));
    }

    private static long channelMessage(StdioClient client, String text, BlockPos point) {
        var notification = client.readMessage();
        require(notification.get("method").getAsString().equals("notifications/claude/channel"),
                "Expected an opt-in Claude notification");
        var params = notification.getAsJsonObject("params");
        var body = JsonParser.parseString(params.get("content").getAsString()).getAsJsonObject();
        var points = body.getAsJsonObject("selection").getAsJsonArray("points");
        require(body.get("message").getAsString().equals(text) && points.size() == 1
                && points.get(0).getAsJsonObject().get("from").equals(Values.point(point)),
                "Channel lost the message or the original point");
        long id = params.getAsJsonObject("meta").get("message_id").getAsLong();
        require(id > 0, "The channel event did not have a valid message ID");
        return id;
    }

    private static void ordinaryIsolation(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, false);
        try (var selected = new StdioClient(context, descriptor); var other = new StdioClient(context, descriptor)) {
            selected.call("context", "{}");
            sendSelected(context, "Only for the selected local client", RiverFixture.NORTH);
            require(other.raw("context", "{}").get("isError").getAsBoolean(),
                    "A second local client consumed the first client's mailbox");
            var reply = selected.raw("context", "{}");
            var message = StdioClient.read(reply, 1).getAsJsonArray("playerMessages").get(0).getAsJsonObject();
            require(message.get("text").getAsString().equals("Only for the selected local client"),
                    "The selected local client did not receive its queued message");
            var points = message.getAsJsonObject("context").getAsJsonArray("points");
            require(points.size() == 1
                    && points.get(0).getAsJsonObject().get("from").equals(Values.point(RiverFixture.NORTH)),
                    "The tool result did not carry the original selection after the player cleared it");

            var lookup = selected.raw("context", "{\"message_id\":\"" + message.get("id").getAsString() + "\"}");
            require(lookup.get("isError").getAsBoolean()
                    && StdioClient.read(lookup, 0).get("error").getAsString().contains("playerMessages"),
                    "Looking up an ordinary message ID did not direct the host to the delivered snapshot");
            require(selected.raw("context", "{}").getAsJsonArray("content").size() == 1,
                    "The ordinary client received the queued message more than once");
            require(selected.call("message", "{\"text\":\"I have the original selection\"}").get("displayed")
                    .getAsBoolean(),
                    "The ordinary reply was not acknowledged");
            context.runOnClient(
                    game -> require(session.lines().getLast().text().equals("I have the original selection"),
                            "The ordinary reply did not reach game chat"));
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    private static String userPrompt(ClientGameTestContext context, Path descriptor, String prompt,
            String id) {
        try {
            var command = PromptHook
                    .command(Path.of(System.getProperty("atelier.test.jar")), descriptor);
            var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
            builder.environment().put("CLAUDE_CODE_SESSION_ID", id);
            var hook = builder.start();
            var input = new JsonObject();
            input.addProperty("session_id", id);
            input.addProperty("hook_event_name", "UserPromptSubmit");
            input.addProperty("prompt", prompt);
            try (var stdin = hook.getOutputStream()) {
                stdin.write(input.toString().getBytes(StandardCharsets.UTF_8));
            }

            context.waitFor(c -> !hook.isAlive(), 100);
            require(hook.exitValue() == 0, "Prompt hook process failed");
            return new String(hook.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static void stopBoundary(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, false);
        try (var client = new StdioClient(context, descriptor, "local-claude")) {
            client.call("context", "{}");
            context.runOnClient(game -> {
                require(session.send("Queued before stopping"), "Could not queue the initial instruction");
                session.interrupt();
            });
            var delivery = client.raw("context", "{}");
            require(delivery.getAsJsonArray("content").size() == 2, "Missing queued message");
            require(StdioClient.read(delivery, 0).get("constructionPaused").getAsBoolean(),
                    "Pre-stop mail resumed work");
            require(client.raw("action", "{\"op\":\"resume\"}").has("isError"),
                    "The model unlocked player-stopped work");
            require(client.call("context", "{}").get("constructionPaused").getAsBoolean(), "Stop was lost");
            context.runOnClient(game -> {
                require(session.send("First retry"), "Could not queue a second instruction");
                session.interrupt();
            });

            require(StdioClient.read(client.raw("context", "{}"), 0).get("constructionPaused").getAsBoolean(),
                    "A message delivered after a second stop resumed work");
            context.runOnClient(game -> require(session.send("New instruction"), "Could not send fresh instruction"));
            require(!StdioClient.read(client.raw("context", "{}"), 0).get("constructionPaused").getAsBoolean(),
                    "New player instruction did not resume work");
            context.runOnClient(game -> session.interrupt());
            context.waitTicks(2);
            require(userPrompt(context, descriptor, "Background report", "local-claude").isBlank(),
                    "Background task resumed work");
            require(userPrompt(context, descriptor, "@Atelier Resume", "another-claude").isBlank(),
                    "Wrong conversation received a receipt");
            String signal = userPrompt(context, descriptor, "@Atelier Continue building", "local-claude");
            var match = Pattern.compile("ticket=([a-f0-9-]{36})").matcher(signal);
            require(match.find() && !signal.contains("Continue building"), "Missing host receipt or exposed input");

            String resume = "{\"op\":\"resume\",\"ticket\":\"" + match.group(1) + "\"}";
            require(!client.call("action", resume).get("constructionPaused").getAsBoolean(),
                    "Fresh host input did not resume");
            context.runOnClient(game -> session.interrupt());
            require(client.raw("action", resume).has("isError"), "Old host receipt reused");
            context.runOnClient(game -> session.send("Continue with the fixture"));
            client.call("context", "{}");
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    private static void ordinaryReconnectAfterStop(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, false);
        String previousMessage = "For the original host only";
        String freshMessage = "Continue work at the southern bank";
        try {
            try (var original = new StdioClient(context, descriptor);
                    var replacement = new StdioClient(context, descriptor)) {
                original.call("context", "{}");
                context.runOnClient(game -> {
                    session.draft("Unsubmitted after reconnect");
                    session.interrupt();
                });

                sendSelected(context, previousMessage, RiverFixture.NORTH);
                var denied = replacement.raw("action", "{\"op\":\"resume\"}");
                require(denied.get("isError").getAsBoolean(), "A second peer resumed the active host's work");
                original.closeInputAndWait();
                var paused = replacement.raw("context", "{}");
                require(paused.getAsJsonArray("content").size() == 1,
                        "The replacement received the closed peer's queued message");
                require(StdioClient.read(paused, 0).get("constructionPaused").getAsBoolean(),
                        "Taking over the bridge bypassed the stop");
                assertLineStatus(context, previousMessage, "atelier.undelivered");
                replacement.closeInputAndWait();
            }

            try (var reconnected = new StdioClient(context, descriptor)) {
                var paused = reconnected.call("context", "{}");
                require(paused.get("constructionPaused").getAsBoolean(), "A process reconnect bypassed the stop");
                context.runOnClient(game -> require(session.draft().equals("Unsubmitted after reconnect"),
                        "A process reconnect changed the player's draft"));
                sendSelected(context, freshMessage, RiverFixture.SOUTH);
                var reply = reconnected.raw("context", "{}");
                require(!StdioClient.read(reply, 0).get("constructionPaused").getAsBoolean(),
                        "The reply still reported a pause after delivering the new instruction");
                var messages = StdioClient.read(reply, 1).getAsJsonArray("playerMessages");
                require(messages.size() == 1
                        && messages.get(0).getAsJsonObject().get("text").getAsString().equals(freshMessage),
                        "The reply carried the wrong instruction after reconnect");
                assertLineStatus(context, freshMessage, "atelier.attached");
                require(reconnected.raw("context", "{}").getAsJsonArray("content").size() == 1,
                        "The new instruction was replayed after reconnect");
            }
        } finally {
            context.runOnClient(game -> {
                session.draft("");
                session.disconnect();
            });
        }
    }

    private static void scenarios(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, false);
        var a = session.anchors();
        try (var mcp = new StdioClient(context, descriptor)) {
            mcp.call("context", "{}");
            int parent = context.computeOnClient(c -> {
                a.clear();
                a.add(new BlockPos(0, 97, 0));
                require(a.extend(new BlockPos(15, 110, 15)), "Scenario bounds");
                session.send("Synthetic preview only");
                return a.lastId();
            });

            mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + parent + "]}");
            var worker = mcp.call("team",
                    "{\"op\":\"delegate\",\"name\":\"Review\",\"task\":\"Check dimensions\",\"readOnly\":true,\"region\":"
                            + parent + "}")
                    .get("worker").getAsInt();
            var refused = mcp.raw("capture",
                    "{\"worker\":" + worker + ",\"save\":\"Leak\",\"from\":[1,100,1],\"to\":[5,102,5]}");
            require(refused.get("isError").getAsBoolean() && refused.toString().contains("Read-only assignment"),
                    "Read-only camera write " + refused);
            mcp.call("team", "{\"op\":\"report\",\"worker\":" + worker + ",\"text\":\"Done\"}");
            LOGGER.info("Read-only camera write rejected");

            mcp.call("build", """
                    {"parts":[{"block":"stone","from":[2,101,2],"to":[4,103,4]}]}
                    """);
            mcp.beginCounts();

            mcp.call("build", """
                    {"parts":[{"block":"air","from":[1,100,1],"to":[5,104,5]},
                    {"block":"glass","from":[1,100,1],"to":[5,104,5],"shell":1}]}
                    """);
            var slice = mcp.call("survey", """
                    {"mode":"map","from":[1,102,1],"to":[5,102,5]}
                    """);
            require(slice.get("occupied").getAsInt() == 16 && slice.get("air").getAsInt() == 9, "Glass shell " + slice);

            LOGGER.info("Scenario glass {}", mcp.endCounts());
            mcp.beginCounts();

            mcp.call("build", """
                    {"parts":[{"block":"grass_block","from":[7,100,2],"to":[12,100,7]},
                    {"block":"moss_block","from":[8,101,3],"to":[11,101,6]},
                    {"block":"grass_block","from":[9,102,3],"to":[11,102,5]},
                    {"block":"water","from":[7,100,4],"to":[7,100,6]},
                    {"block":"water","from":[7,100,6],"to":[9,100,7]},
                    {"block":"oak_log","from":[10,103,4],"to":[10,105,4]},
                    {"block":"oak_leaves","from":[9,105,3],"to":[11,106,5]}]}
                    """);
            var hill = mcp.call("survey", """
                    {"mode":"map","from":[7,99,2],"to":[12,107,7]}
                    """);
            require(hill.get("relief").getAsInt() == 6 && hill.get("surfaceWaterSamples").getAsInt() > 0,
                    "Hill relief " + hill);
            var diagram = mcp.raw("survey",
                    "{\"mode\":\"map\",\"options\":{\"area\":" + hill.get("bounds") + ",\"image\":true}}");
            require(diagram.getAsJsonArray("content").size() == 2 && !StdioClient.read(diagram, 0).has("rows")
                    && StdioClient.read(diagram, 0).get("high").equals(hill.get("high")), "Map round trip");

            LOGGER.info("Scenario terrain {}", mcp.endCounts());
            mcp.beginCounts();
            mcp.call("build",
                    """
                            {"parts":[{"block":"oak_planks","from":[1,100,9],"to":[8,100,9]},{"block":"oak_planks","from":[1,100,8],"to":[2,100,10]},{"block":"oak_planks","from":[7,100,8],"to":[8,100,10]}]}
                            """);
            var route = mcp.call("survey",
                    """
                            {"mode":"walk","from":[1,100,9],"to":[8,100,9],"options":{"area":{"from":[1,100,8],"to":[8,104,10]}}}
                            """);
            require(route.get("connected").getAsBoolean() && route.get("extraSteps").getAsInt() == 0
                    && route.get("pinchedSteps").getAsInt() > 0, "Bridge route " + route);

            LOGGER.info("Scenario bridge {}", mcp.endCounts());
            mcp.beginCounts();

            mcp.call("build", """
                    {"parts":[{"block":"stone","from":[1,100,11],"to":[12,100,15]},
                    {"block":"quartz_block","from":[6,101,11],"to":[6,103,13]},
                    {"block":"bookshelf","from":[9,101,14],"to":[10,103,15]},
                    {"block":"oak_planks","from":[1,104,11],"to":[12,104,15]},
                    {"block":"spruce_planks","from":[4,105,11],"to":[4,107,13]},
                    {"block":"spruce_planks","from":[8,105,13],"to":[8,107,15]},
                    {"block":"bookshelf","from":[11,105,11],"to":[12,106,11]},
                    {"block":"barrel","from":[2,105,15]},
                    {"block":"oak_planks","from":[1,108,11],"to":[12,108,15]}]}
                    """);
            var room = mcp.call("survey", """
                    {"mode":"map","from":[1,101,11],"to":[12,101,15]}
                    """);
            require(room.get("air").getAsInt() == 53 && room.has("largestAirRectangle"), "Room " + room);
            var open = mcp.call("survey",
                    "{\"mode\":\"clearance\",\"options\":{\"area\":" + room.get("largestAirRectangle") + "}}");
            require(open.get("blocked").getAsInt() == 0, "Reused rectangle");
            var detour = mcp.call("survey",
                    """
                            {"mode":"walk","from":[2,100,12],"to":[11,100,12],"options":{"area":{"from":[1,100,11],"to":[12,104,15]}}}
                            """);
            require(detour.get("extraSteps").getAsInt() == 4, "Indoor path " + detour);
            var upstairs = mcp.call("survey",
                    """
                            {"mode":"walk","from":[2,104,12],"to":[11,104,12],"options":{"area":{"from":[1,104,11],"to":[12,108,15]}}}
                            """);
            require(upstairs.get("extraSteps").getAsInt() == 4, "Upstairs route " + upstairs);
            var section = mcp.call("survey", """
                    {"mode":"map","from":[1,100,12],"to":[12,108,12]}
                    """);
            require(section.get("airHeight").getAsInt() == 3 && section.getAsJsonArray("rows").size() == 9,
                    "Interior section " + section);

            LOGGER.info("Scenario interior {}", mcp.endCounts());
            mcp.call("action", "{\"op\":\"present\"}");
            context.waitFor(c -> session.design().ready(), 100);
        } finally {
            context.runOnClient(c -> {
                session.design().discard();
                session.disconnect();
            });
        }
    }

    static void external(ClientGameTestContext context) {
        var session = AtelierClient.session();
        connect(context, Boolean.getBoolean("atelier.test.channelProbe"));
        try {
            LOGGER.info("Atelier external probe ready");
            context.waitFor(client -> session.ready(), 3600);
            context.runOnClient(client -> {
                session.anchors().add(RiverFixture.NORTH);
                session.anchors().add(RiverFixture.SOUTH);
                session.send("Inspect both endpoints");
            });

            context.waitFor(
                    client -> !session.lines().isEmpty() && session.lines().getLast().text().equals("Probe finished"),
                    3600);
            LOGGER.info("Atelier external probe finished");
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    static Path connect(ClientGameTestContext context, boolean channel) {
        var session = AtelierClient.session();
        return context.computeOnClient(client -> {
            try {
                session.connectMcp(channel);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            return session.descriptor().toAbsolutePath();
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
