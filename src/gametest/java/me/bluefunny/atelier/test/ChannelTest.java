package me.bluefunny.atelier.test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.bridge.LocalBridge;
import me.bluefunny.atelier.bridge.PromptHook;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.Mailbox;
import me.bluefunny.atelier.protocol.Values;

/** Exercises the game end of a Claude channel without speaking to a real model service. */
final class ChannelTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChannelTest.class);

    private ChannelTest() {
    }

    static void run(ClientGameTestContext context,
            TestServerContext server) {
        channelDelivery(context);
        channelImmediate(context);
        channelFlushAfterStop(context);
        channelWriteFailure(context, false);
        channelWriteFailure(context, true);
        VerificationDeliveryTest.run(context, server);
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
                require(a.add(pos), "Could not create the work region");
                int selected = a.lastId();
                if (op.equals("hide")) {
                    // The new mask must exist before the work region is locked for construction.
                    require(a.add(pos), "Could not create a second overlapping player selection");
                }
                session.send("Review fixture");
                return selected;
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
                        var mask = a.find(a.lastId());
                        require(mask.id() != region && !a.locked(mask), "Unclaimed mask was locked");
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
                var lookup = selected.rejectedLookup(Long.toString(liveId));
                require(lookup.get("isError").getAsBoolean()
                        && StdioClient.read(lookup, 0).get("error").getAsString().contains("channel")
                        && !lookup.toString().contains(live),
                        "Channel lookup did not direct the host to the event or leaked the instruction");
                selected.assertNoNotifications();
                other.assertNoNotifications();
                selected.call("message", "{\"text\":\"I will keep the entrance open\"}");
                context.runOnClient(game -> require(
                        session.lines().getLast().text().equals("I will keep the entrance open"),
                        "The channel reply failed to reach game chat"));
                context.runOnClient(game -> session.draft("Unsubmitted channel note"));
                other.closeInputAndWait();
                selected.closeInputAndWait();
            }

            try (var successor = new StdioClient(context, descriptor)) {
                require(successor.raw("context", "{}").getAsJsonArray("content").size() == 1,
                        "Reconnecting attached old channel messages to a tool");
                successor.assertNoNotifications();
                context.runOnClient(game -> require(session.draft().equals("Unsubmitted channel note"),
                        "Reconnect replaced the original channel's unsent draft"));
                sendSelected(context, afterReconnect, RiverFixture.NORTH);
                long newId = channelMessage(successor, afterReconnect, RiverFixture.NORTH);
                require(newId != earlyId && newId != liveId, "The new channel replayed an earlier message ID");
                assertLineStatus(context, afterReconnect, "atelier.channel_queued");
                successor.assertNoNotifications();
            }

            LOGGER.info("Atelier E Claude channel rejected early delivery, exclusive recipients and no replay");
        } finally {
            context.runOnClient(game -> {
                session.draft("");
                session.disconnect();
            });
        }
    }

    private static void channelImmediate(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, true);
        String original = "Keep the river gate open";
        String revised = "Keep the revised river gate open";
        try (var wire = ChannelWire.open(context, session)) {
            wire.initialize(descriptor);
            startChannel(context, wire, "Begin the immediate-send test");
            int first = waitForChannelQuestion(context, wire);
            var mailbox = field(session, "mailbox", Mailbox.class);
            context.runOnClient(c -> require(session.send(original) && session.canSendNow(),
                    "The player message did not wait behind the active Claude tool"));

            var lock = field(wire.bridge, "channelLock", ReentrantLock.class);
            lock.lock();
            try {
                context.runOnClient(c -> require(!session.sendNow() && mailbox.executing()
                        && session.queued().getFirst().text().equals(original),
                        "A busy bridge accepted, changed, or released the waiting input"));
            } finally {
                lock.unlock();
            }

            var target = field(session, "activePeer", LocalBridge.Peer.class);
            var saturation = saturate(wire, target);
            context.runOnClient(c -> {
                require(!session.sendNow() && mailbox.executing() && session.team().question() != null,
                        "A full bridge admitted the message or ended the waiting tool");
                session.team().question().answer(0);
            });
            context.waitFor(c -> !mailbox.executing(), 100);
            var edit = context.computeOnClient(c -> {
                var waiting = session.editQueued(false);
                require(waiting != null && waiting.text().equals(original),
                        "Bridge refusal consumed or changed the original after the tool completed");
                waiting.text(revised);
                return waiting;
            });
            saturation.drain(wire);
            requireNoAttachedMail(wire.reply(first));

            int second = waitForChannelQuestion(context, wire);
            context.runOnClient(c -> require(edit.finish(true) && session.sendNow(),
                    "The edited input was not admitted while a real tool was running"));
            channelMessage(wire.frame(), revised, RiverFixture.NORTH);
            awaitChannelStatus(context, revised, "atelier.channel_queued", true);
            context.runOnClient(c -> {
                require(mailbox.executing() && session.team().question() != null,
                        "Immediate Claude delivery ended the active tool without a player answer");
                session.team().question().answer(0);
            });
            requireNoAttachedMail(wire.reply(second));

            int third = waitForChannelQuestion(context, wire);
            String next = "Deliver once capacity returns without another request";
            var blocked = saturate(wire, target);
            context.runOnClient(c -> {
                require(session.send(next) && !session.sendNow(), "A saturated channel admitted the third input");
                session.team().question().answer(1);
            });
            context.waitFor(c -> !mailbox.executing(), 100);
            context.runOnClient(c -> require(session.queued().size() == 1
                    && session.queued().getFirst().text().equals(next), "The ready message was lost"));
            blocked.drain(wire);
            requireNoAttachedMail(wire.reply(third));
            channelMessage(wire.frame(), next, RiverFixture.NORTH);
            awaitChannelStatus(context, next, "atelier.channel_queued", true);
            context.runOnClient(c -> session.interrupt());
            requirePausedChannel(wire);
            awaitChannelStatus(context, revised, "atelier.channel_queued", true);

            try (var replacement = ChannelWire.open(context, session)) {
                replacement.initialize(descriptor);
                String originalTarget = "Keep this instruction on the original Claude connection";
                var held = saturate(wire, target);
                context.runOnClient(c -> {
                    require(session.send(originalTarget), "Could not queue target-bound text");
                    // Retire on the same client turn, before the next tick can retry the queued input.
                    held.gate().release().countDown();
                    wire.finishInput();
                    require(wire.bridge.notificationStatus(target) == LocalBridge.NotificationStatus.TARGET_UNAVAILABLE
                            && session.canSendNow() && !session.sendNow(),
                            "A vanished target admitted the message or redirected it to the replacement");
                    var retained = session.editQueued(false);
                    require(retained != null && retained.text().equals(originalTarget) && retained.finish(false),
                            "The unavailable target did not retain editable text");
                });
                requirePausedChannel(replacement);
            }
        } catch (IOException | ReflectiveOperationException failure) {
            throw new AssertionError("Immediate Claude channel fixture failed", failure);
        } finally {
            closeChannel(context);
        }
    }

    private record Saturation(WriteGate gate, int filled) {
        void drain(ChannelWire wire) {
            gate.release().countDown();
            for (int i = 0; i < filled; i++) {
                require(wire.frame().get("method").getAsString().equals("notifications/test-fill"),
                        "The rejected message entered the saturated writer");
            }
        }
    }

    private static Saturation saturate(ChannelWire wire, LocalBridge.Peer target) {
        var gate = wire.game.holdWrite();
        String filler = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/test-fill\"}";
        int filled = 0;
        LocalBridge.NotificationStatus status;
        do {
            status = wire.bridge.offerNotification(target, filler, null);
            if (status == LocalBridge.NotificationStatus.QUEUED) {
                require(++filled <= 256, "The channel writer has no queue bound");
            }
        } while (status == LocalBridge.NotificationStatus.QUEUED);
        require(status == LocalBridge.NotificationStatus.PEER_AT_CAPACITY, "Expected a full peer: " + status);
        gate.awaitWrite();
        return new Saturation(gate, filled);
    }

    private static void channelFlushAfterStop(ClientGameTestContext context) {
        var session = AtelierClient.session();
        var descriptor = connect(context, true);
        String stale = "Continue the stopped river inspection";
        try (var wire = ChannelWire.open(context, session)) {
            wire.initialize(descriptor);
            startChannel(context, wire, "Begin the channel stop test");
            context.runOnClient(c -> session.interrupt());
            requirePausedChannel(wire);
            var gate = wire.game.holdWrite();
            context.runOnClient(c -> require(session.send(stale), "The fresh instruction was not submitted"));
            gate.awaitWrite();
            context.runOnClient(c -> {
                session.interrupt();
                require(session.editQueued(false) == null && !hasChannelStatus(session, stale, "atelier.undelivered"),
                        "The stopped player could retry a message already owned by the bridge");
            });
            gate.release().countDown();
            channelMessage(wire.frame(), stale, RiverFixture.NORTH);
            awaitChannelStatus(context, stale, "atelier.channel_queued", true);
            requirePausedChannel(wire);
        } catch (IOException | ReflectiveOperationException failure) {
            throw new AssertionError("Late Claude flush fixture failed", failure);
        } finally {
            closeChannel(context);
        }
    }

    private static void channelWriteFailure(ClientGameTestContext context, boolean downgradeFirst) {
        var session = AtelierClient.session();
        var descriptor = connect(context, true);
        String sequence = downgradeFirst ? "after downgrade" : "before manual stop";
        String uncertain = "Check the active write " + sequence;
        String notSent = "Check the waiting write " + sequence;
        String notOffered = "Do not send the unscheduled write " + sequence;
        try (var wire = ChannelWire.open(context, session)) {
            wire.initialize(descriptor);
            int region = startChannel(context, wire, "Begin the failure test " + sequence);
            var claim = wire.reply(wire.tool("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}"));
            require(!claim.has("isError"), "Could not claim the protected fixture selection: " + claim);
            waitForChannelQuestion(context, wire);
            var gate = wire.game.holdWrite();
            context.runOnClient(c -> {
                require(session.send(uncertain) && session.sendNow(), "First immediate offer was rejected");
                require(session.send(notSent) && session.sendNow(), "Second immediate offer was rejected");
                require(session.send(notOffered) && session.team().question() != null,
                        "Normal submission ended the active tool or was refused");
            });
            gate.awaitWrite();
            if (downgradeFirst) {
                context.runOnClient(c -> {
                    var anchor = session.anchors().find(region);
                    require(session.anchors().locked(anchor), "The claimed selection was not locked");
                    session.anchors().permission(anchor, Anchors.Permission.READ);
                    require(!session.anchors().locked(anchor) && session.team().question() == null,
                            "The owner downgrade did not stop the tool and release the claim");
                    require(!hasChannelStatus(session, uncertain, "atelier.undelivered")
                            && !hasChannelStatus(session, notSent, "atelier.undelivered"),
                            "The owner downgrade preempted a real bridge receipt");
                    require(hasChannelStatus(session, notOffered, "atelier.undelivered"),
                            "The owner downgrade did not cancel mail still held by Atelier");
                });
            }

            // Free the actual socket writer only after its first frame can no longer be written.
            // The first notification was taken by the writer; the second never left its queue.
            wire.game.shutdownOutput();
            gate.release().countDown();
            require(wire.input.readLine() == null, "An admitted frame unexpectedly reached the failed channel");
            awaitChannelStatus(context, uncertain, "atelier.codex.unknown", false);
            awaitChannelStatus(context, notSent, "atelier.undelivered", false);
            awaitChannelStatus(context, notOffered, "atelier.undelivered", false);

            try (var replacement = new StdioClient(context, descriptor)) {
                if (!downgradeFirst) {
                    context.runOnClient(c -> session.interrupt());
                }
                var response = replacement.raw("context", "{}");
                require(!response.toString().contains("playerMessages")
                        && StdioClient.read(response, 0).get("constructionPaused").getAsBoolean(),
                        "A failed channel write was replayed or resumed the stopped conversation");
                replacement.assertNoNotifications();
                awaitChannelStatus(context, uncertain, "atelier.codex.unknown", false);
                awaitChannelStatus(context, notSent, "atelier.undelivered", false);
            }
        } catch (IOException | ReflectiveOperationException failure) {
            throw new AssertionError("Claude write-failure fixture failed " + sequence, failure);
        } finally {
            closeChannel(context);
        }
    }

    private static int startChannel(ClientGameTestContext context, ChannelWire wire, String text) throws IOException {
        var session = AtelierClient.session();
        int region = context.computeOnClient(c -> {
            session.anchors().clear();
            require(session.anchors().add(RiverFixture.NORTH), "Could not select the channel fixture region");
            return session.anchors().lastId();
        });
        context.waitFor(c -> session.link().idle(), 100);
        context.runOnClient(c -> require(session.send(text), "Could not send initial channel instruction"));
        channelMessage(wire.frame(), text, RiverFixture.NORTH);
        awaitChannelStatus(context, text, "atelier.channel_queued", true);
        var reply = wire.reply(wire.tool("context", "{}"));
        requireNoAttachedMail(reply);
        require(!StdioClient.read(reply, 0).get("constructionPaused").getAsBoolean(), "Initial grant not accepted");
        return region;
    }

    private static int waitForChannelQuestion(ClientGameTestContext context, ChannelWire wire) throws IOException {
        int id = wire.tool("team", """
                {"op":"ask","question":"Which river gate?","choices":["North","South"]}
                """);
        context.waitFor(c -> AtelierClient.session().team().question() != null, 100);
        return id;
    }

    private static void requirePausedChannel(ChannelWire wire) throws IOException {
        var reply = wire.reply(wire.tool("context", "{}"));
        requireNoAttachedMail(reply);
        require(StdioClient.read(reply, 0).get("constructionPaused").getAsBoolean(), "A receipt reversed the stop");
    }

    private static void requireNoAttachedMail(JsonObject reply) {
        require(!reply.has("isError") && reply.getAsJsonArray("content").size() == 1
                && !reply.toString().contains("playerMessages"), "The tool did not return its own result: " + reply);
    }

    private static boolean hasChannelStatus(AtelierSession session, String text, String key) {
        return session.lines().stream()
                .anyMatch(line -> text.equals(line.text()) && I18n.get(key).equals(line.statusText()));
    }

    private static void awaitChannelStatus(ClientGameTestContext context, String text, String key, boolean delivered) {
        var session = AtelierClient.session();
        context.waitFor(c -> hasChannelStatus(session, text, key), 100);
        context.runOnClient(c -> {
            var matches = session.lines().stream().filter(line -> text.equals(line.text())).toList();
            require(matches.size() == 1 && matches.getFirst().delivered() == delivered
                    && session.queued().stream().noneMatch(line -> text.equals(line.text())),
                    "Duplicate, unsettled, or inaccurate channel history for " + text);
        });
    }

    private static void closeChannel(ClientGameTestContext context) {
        context.runOnClient(c -> {
            var session = AtelierClient.session();
            session.disconnect();
            session.anchors().clear();
        });
        context.waitFor(c -> AtelierClient.session().link().idle(), 100);
    }

    private static <T> T field(Object owner, String name, Class<T> type) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(owner));
    }

    /** Uses the production bridge handler and writer; only the socket's actual write is gated. */
    private static final class ChannelWire implements AutoCloseable {
        private final ClientGameTestContext context;
        private final LocalBridge bridge;
        private final Socket host;
        private final GateSocket game;
        private final BufferedReader input;
        private final BufferedWriter output;
        private int sequence;

        private ChannelWire(ClientGameTestContext context, LocalBridge bridge, Socket host, GateSocket game)
                throws IOException {
            this.context = context;
            this.bridge = bridge;
            this.host = host;
            this.game = game;
            host.setSoTimeout(5000);
            input = new BufferedReader(new InputStreamReader(host.getInputStream(), StandardCharsets.UTF_8));
            output = new BufferedWriter(new OutputStreamWriter(host.getOutputStream(), StandardCharsets.UTF_8));
        }

        private static ChannelWire open(ClientGameTestContext context, AtelierSession session)
                throws IOException, ReflectiveOperationException {
            var bridge = field(session, "bridge", LocalBridge.class);
            var accept = LocalBridge.class.getDeclaredMethod("handOffAccepted", Socket.class);
            accept.setAccessible(true);
            try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                var host = new Socket(listener.getInetAddress(), listener.getLocalPort());
                try {
                    var game = new GateSocket(listener.accept());
                    try {
                        var wire = new ChannelWire(context, bridge, host, game);
                        accept.invoke(bridge, game);
                        return wire;
                    } catch (IOException | ReflectiveOperationException | RuntimeException failure) {
                        game.close();
                        throw failure;
                    }
                } catch (IOException | ReflectiveOperationException | RuntimeException failure) {
                    host.close();
                    throw failure;
                }
            }
        }

        private void initialize(Path descriptor) throws IOException {
            send(JsonParser.parseString(Files.readString(descriptor)).getAsJsonObject().get("token").getAsString());
            var result = reply(request("initialize",
                    JsonParser
                            .parseString(
                                    """
                                            {"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"receipt-test","version":"1"}}
                                            """)
                            .getAsJsonObject()));
            require(result.getAsJsonObject("serverInfo").get("name").getAsString().equals("atelier"),
                    "The real local bridge did not initialize");
            send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            require(!reply(request("tools/list", new JsonObject())).getAsJsonArray("tools").isEmpty(),
                    "The real channel did not finish initialization");
        }

        private void finishInput() {
            try {
                host.shutdownOutput();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            awaitSignal(game.outputShutdown, "The bridge did not retire the explicitly selected peer");
        }

        private int tool(String name, String arguments) throws IOException {
            var params = new JsonObject();
            params.addProperty("name", "atelier_" + name);
            params.add("arguments", JsonParser.parseString(arguments));
            return request("tools/call", params);
        }

        private int request(String method, JsonObject params) throws IOException {
            var request = new JsonObject();
            request.addProperty("jsonrpc", "2.0");
            request.addProperty("id", ++sequence);
            request.addProperty("method", method);
            request.add("params", params);
            send(request.toString());
            return sequence;
        }

        private void send(String line) throws IOException {
            output.write(line);
            output.newLine();
            output.flush();
        }

        private JsonObject frame() {
            // Game-thread tool handlers cannot reply while the test thread owns a lockstep frame.
            var pending = CompletableFuture.supplyAsync(() -> {
                try {
                    return input.readLine();
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
            context.waitFor(c -> pending.isDone(), 120);
            String line = pending.join();
            require(line != null, "The channel closed before the expected frame");
            return JsonParser.parseString(line).getAsJsonObject();
        }

        private JsonObject reply(int id) {
            var frame = frame();
            require(frame.has("id") && frame.get("id").getAsInt() == id && frame.has("result"),
                    "Unexpected or duplicate channel frame before reply " + id + ": " + frame);
            return frame.getAsJsonObject("result");
        }

        @Override
        public void close() throws IOException {
            try (host) {
                game.close();
            }
        }
    }

    private static void awaitSignal(CountDownLatch signal, String message) {
        try {
            require(signal.await(5, TimeUnit.SECONDS), message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private record WriteGate(CountDownLatch entered, CountDownLatch release) {
        WriteGate() {
            this(new CountDownLatch(1), new CountDownLatch(1));
        }

        void awaitWrite() {
            awaitSignal(entered, "The actual socket writer did not reach its gate");
        }
    }

    private static final class GateSocket extends Socket {
        private final Socket socket;
        private final CountDownLatch outputShutdown = new CountDownLatch(1);
        private volatile WriteGate gate;

        private GateSocket(Socket socket) {
            this.socket = socket;
        }

        private WriteGate holdWrite() {
            gate = new WriteGate();
            return gate;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return new FilterOutputStream(socket.getOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    var waiting = gate;
                    if (waiting != null) {
                        waiting.entered().countDown();
                        try {
                            if (!waiting.release().await(10, TimeUnit.SECONDS)) {
                                throw new IOException("Test did not release the socket writer");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException("Channel writer interrupted");
                        }
                    }
                    out.write(bytes, offset, length);
                }
            };
        }

        @Override
        public void setSoTimeout(int timeout) throws SocketException {
            socket.setSoTimeout(timeout);
        }

        @Override
        public boolean isClosed() {
            return socket.isClosed();
        }

        @Override
        public void shutdownOutput() throws IOException {
            socket.shutdownOutput();
            outputShutdown.countDown();
        }

        @Override
        public void close() throws IOException {
            try {
                socket.close();
            } finally {
                var waiting = gate;
                if (waiting != null) {
                    waiting.release().countDown();
                }
            }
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
                        .anyMatch(
                                line -> line.text().equals(text) && line.statusText().equals(I18n.get(translationKey))),
                "Unexpected delivery state for " + text));
    }

    private static long channelMessage(StdioClient client, String text, BlockPos point) {
        return channelMessage(client.readMessage(), text, point);
    }

    private static long channelMessage(JsonObject notification, String text, BlockPos point) {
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
            var refused = other.raw("message", "{\"text\":\"Reply from a different caller\"}");
            require(refused.get("isError").getAsBoolean(), "A different caller could reply to the player");
            context.runOnClient(c -> require(session.lines().stream()
                    .noneMatch(line -> line.text().equals("Reply from a different caller")),
                    "A rejected caller's reply reached the player"));
            var reply = selected.raw("context", "{}");
            var message = StdioClient.read(reply, 1).getAsJsonArray("playerMessages").get(0).getAsJsonObject();
            require(message.get("text").getAsString().equals("Only for the selected local client"),
                    "The selected local client did not receive its queued message");
            var points = message.getAsJsonObject("context").getAsJsonArray("points");
            require(points.size() == 1
                    && points.get(0).getAsJsonObject().get("from").equals(Values.point(RiverFixture.NORTH)),
                    "The tool result did not carry the original selection after the player cleared it");

            var lookup = selected.rejectedLookup(message.get("id").getAsString());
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
            String id, boolean sidechain) {
        try {
            var command = PromptHook
                    .command(Path.of(System.getProperty("atelier.test.jar")), descriptor);
            var builder = new ProcessBuilder(command);
            builder.environment().put("CLAUDE_CODE_SESSION_ID", id);
            var hook = builder.start();
            var input = new JsonObject();
            input.addProperty("session_id", id);
            input.addProperty("hook_event_name", "UserPromptSubmit");
            input.addProperty("is_sidechain", sidechain);
            input.addProperty("prompt", prompt);
            try (var stdin = hook.getOutputStream()) {
                stdin.write(input.toString().getBytes(StandardCharsets.UTF_8));
            }

            context.waitFor(c -> !hook.isAlive(), 100);
            require(hook.exitValue() == 0, "Prompt hook process failed");
            require(new String(hook.getInputStream().readAllBytes(), StandardCharsets.UTF_8).isBlank(),
                    "An external prompt emitted authorization data");
            String status = new String(hook.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            String options = System.getenv("JAVA_TOOL_OPTIONS");
            if (options != null
                    && status.lines().findFirst().orElse("").equals("Picked up JAVA_TOOL_OPTIONS: " + options)) {
                return status.substring(status.indexOf('\n') + 1);
            }
            return status;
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
            require(delivery.getAsJsonArray("content").size() == 1
                    && !delivery.toString().contains("Queued before stopping"),
                    "An undelivered message escaped after stop");
            require(StdioClient.read(delivery, 0).get("constructionPaused").getAsBoolean(),
                    "Pre-stop mail resumed work");
            require(client.raw("action", "{\"op\":\"resume\"}").has("isError"),
                    "The model unlocked player-stopped work");
            require(client.call("team", "{\"op\":\"status\"}").getAsJsonArray("agents").isEmpty(),
                    "Stopped session did not return the current assignments");
            require(client.call("scratch", "{\"op\":\"limits\"}").get("usableHeight").getAsInt() > 0,
                    "Stopped session did not return the current scratch limits");
            blockedWhileStopped(client, "nbt",
                    "{\"op\":\"simulate\",\"block\":\"barrel\",\"nbt\":{\"set\":["
                            + "{\"path\":[\"CustomName\"],\"value\":\"'test'\"}]}}");
            var preview = client.call("structure", """
                    {"op":"export","name":"stopped","from":[0,100,0],"to":[0,100,0],
                     "options":{"preview":true}}
                    """);
            require(preview.get("preview").getAsBoolean() && !preview.get("saved").getAsBoolean()
                    && preview.get("transportReady").getAsBoolean(), "Stopped preflight failed: " + preview);
            blockedWhileStopped(client, "structure",
                    "{\"op\":\"export\",\"name\":\"stopped\",\"from\":[0,100,0],\"to\":[0,100,0]}");
            require(client.call("context", "{}").get("constructionPaused").getAsBoolean(), "Stop was lost");
            context.runOnClient(game -> {
                require(session.send("First retry"), "Could not queue a second instruction");
                session.interrupt();
            });

            require(StdioClient.read(client.raw("context", "{}"), 0).get("constructionPaused").getAsBoolean(),
                    "A message delivered after a second stop resumed work");
            context.runOnClient(game -> require(session.send("New instruction"), "Could not send fresh instruction"));
            var fresh = client.raw("context", "{}");
            require(!StdioClient.read(fresh, 0).get("constructionPaused").getAsBoolean(),
                    "New player instruction did not resume work");
            var messages = StdioClient.read(fresh, 1).getAsJsonArray("playerMessages");
            require(messages.size() == 1
                    && messages.get(0).getAsJsonObject().get("text").getAsString().equals("New instruction"),
                    "Resuming resent mail queued before stop");
            context.runOnClient(game -> session.interrupt());
            context.waitTicks(2);
            String accepted = "[Atelier] External prompt: OBSERVED";
            require(!accepted.equals(userPrompt(context, descriptor, "Background report", "local-claude", false)),
                    "An unaddressed prompt was accepted as player input");
            require(!accepted.equals(userPrompt(context, descriptor, "@Atelier Resume", "local-claude", true)),
                    "An explicitly addressed sidechain was accepted as player input");
            require(!accepted.equals(userPrompt(context, descriptor, "@Atelier Resume", "another-claude", false)),
                    "Wrong conversation was accepted as the active host");
            String signal = userPrompt(context, descriptor, "@Atelier <inspect the southern bank>",
                    "local-claude", false);
            require(accepted.equals(signal), "An explicit main-thread prompt was ignored or leaked its text");
            require(client.raw("action", "{\"op\":\"resume\"}").has("isError")
                    && client.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "External input resumed player-stopped work");
            context.runOnClient(game -> require(session.send("Continue with the fixture"),
                    "The player's fresh message was refused"));
            var resumed = client.raw("context", "{}");
            require(!StdioClient.read(resumed, 0).get("constructionPaused").getAsBoolean(),
                    "The fresh in-game message did not resume work");
        } finally {
            context.runOnClient(game -> session.disconnect());
        }
    }

    private static void blockedWhileStopped(StdioClient client, String tool, String arguments) {
        var response = client.raw(tool, arguments);
        require(response.get("isError").getAsBoolean()
                && StdioClient.read(response, 0).get("error").getAsString().contains("new player message"),
                "Stopped " + tool + " did not wait for the player: " + response);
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
            var reason = StdioClient.read(refused, 0).get("error").getAsString();
            require(refused.get("isError").getAsBoolean() && reason.contains("cannot save cameras")
                    && reason.contains("Remove save"), "Read-only camera write " + refused);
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
