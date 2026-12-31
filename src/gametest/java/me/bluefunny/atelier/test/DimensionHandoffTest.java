package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

/** Exercises a real dimension transition on the dedicated test connection. */
final class DimensionHandoffTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(DimensionHandoffTest.class);
    private static final BlockBox ROW = BlockBox.of(new BlockPos(4, 151, 3), new BlockPos(11, 151, 3));
    private static final BlockBox SECOND_ROW = BlockBox.of(ROW.min().south(), ROW.max().south());
    private static final Vec3 NETHER_ARRIVAL = new Vec3(8.5, 151.5, 7.5);
    private static final int BATCH_INTERVAL = 60;

    private record ReturnPoint(Vec3 position, float yaw, float pitch) {
    }

    private DimensionHandoffTest() {
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient mcp) {
        var connection = context.computeOnClient(client -> client.getConnection());
        var home = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.level() == game.overworld(), "Dimension test did not start in the Overworld");
            var nether = game.getLevel(Level.NETHER);
            require(nether != null, "Nether is unavailable in the dedicated test world");
            require(written(game.overworld(), ROW).isEmpty() && written(nether, ROW).isEmpty()
                    && written(game.overworld(), SECOND_ROW).isEmpty() && written(nether, SECOND_ROW).isEmpty(),
                    "Dimension test rows must start empty in both worlds");
            return new ReturnPoint(player.position(), player.getYRot(), player.getXRot());
        });

        var heights = server.computeOnServer(game -> List.of(game.overworld().getHeight(),
                game.getLevel(Level.NETHER).getHeight()));
        require(heights.getFirst() == 384 && !heights.getFirst().equals(heights.getLast()),
                "Expected distinct Overworld and Nether build heights: " + heights);
        scratchHeight(args -> mcp.call("scratch", args), heights.getFirst());
        var scope = HistoryProbe.scope(context);
        var allocation = recoverAllocation(context, mcp, scope);
        var faults = new ReadbackFaults();
        String id = faults.retry;
        String exhausted = faults.exhaust;

        try (Tap cleanup = () -> {
            returnHome(server, home);
            awaitWorld(context, connection, Level.OVERWORLD);
            HistoryProbe.awaitSite(context, true);
            var released = ScratchTest.admin(context, "destroy", allocation.lease(), null);
            require(Values.flag(released, "allowed", false) && !released.has("error")
                    && !Values.flag(released, "destroyConflict", false),
                    "Could not release the recovered draft: " + released);
        };
                var display = omitTerminalDisplays(context, Set.of(id, exhausted));
                var requests = interceptRequests(server, faults)) {
            DesignTest.claimArea(context, mcp, ROW.min(), SECOND_ROW.max());
            draftRow(mcp, id, ROW);
            draftRow(mcp, exhausted, SECOND_ROW);
            DesignTest.approve(context, mcp);
            var partial = awaitPartial(context, mcp, id);
            var secondPartial = awaitPartial(context, mcp, exhausted);
            var beforeSwitch = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var placed = written(game.overworld(), ROW);
                var secondPlaced = written(game.overworld(), SECOND_ROW);
                require(placed.size() == partial.get("changed").getAsInt(),
                        "The partial receipt did not match the switch-time blocks: " + partial + " / " + placed);
                require(secondPlaced.size() == secondPartial.get("changed").getAsInt(),
                        "The second receipt did not match the switch-time blocks: " + secondPartial + " / "
                                + secondPlaced);
                teleport(player, game.getLevel(Level.NETHER), NETHER_ARRIVAL, home.yaw(), home.pitch());
                return new CompletedRows(placed, secondPlaced);
            });

            awaitHandoff(context, server, connection, Level.NETHER);
            require(HistoryProbe.scope(context).equals(scope),
                    "Tool-only session changed identity entering Nether");
            var leaseStatus = mcp.call("scratch", allocation.query().toString());
            require(leaseStatus.get("lease").getAsString().equals(allocation.lease())
                    && leaseStatus.get("statusOnly").getAsBoolean() && !leaseStatus.has("blocks"),
                    "Dimension handoff lost or exposed the original lease: " + leaseStatus);
            var stopped = mcp.raw("scratch", "{\"op\":\"allocate\",\"chunks\":[2,1]}");
            require(Values.flag(stopped, "isError", false)
                    && Values.required(StdioClient.read(stopped, 0), "error").contains("Construction paused"),
                    "The stopped Nether site accepted a new lease: " + stopped);
            var hidden = mcp.raw("action", actionArgs("status", id));
            require(hidden.has("isError") && hidden.get("isError").getAsBoolean()
                    && "Action unavailable".equals(StdioClient.read(hidden, 0).get("error").getAsString())
                    && !hidden.toString().contains(id),
                    "The original action was visible in the Nether: " + hidden);
            verifyNetherAir(mcp);
            context.waitTicks(BATCH_INTERVAL + 5);
            server.runOnServer(game -> {
                require(Level.NETHER.equals(game.getPlayerList().getPlayers().getFirst().level().dimension()),
                        "Player did not stay in the Nether for the dispatch interval");
                require(written(game.overworld(), ROW).equals(beforeSwitch.first())
                        && written(game.overworld(), SECOND_ROW).equals(beforeSwitch.second()),
                        "The old action added blocks after leaving the Overworld");
                require(written(game.getLevel(Level.NETHER), ROW).isEmpty()
                        && written(game.getLevel(Level.NETHER), SECOND_ROW).isEmpty(),
                        "Old action changed a Nether row");
            });

            faults.reconciling.set(true);
            returnHome(server, home);
            awaitHandoff(context, server, connection, Level.OVERWORLD);
            require(HistoryProbe.scope(context).equals(scope), "Tool-only session changed identity on return");
            verifyReadbacks(context, mcp, faults);
            verifyStopped(mcp, id, beforeSwitch.first());
            verifyStopped(mcp, exhausted, beforeSwitch.second());
            server.runOnServer(game -> require(written(game.overworld(), ROW).equals(beforeSwitch.first())
                    && written(game.overworld(), SECOND_ROW).equals(beforeSwitch.second()),
                    "Returning to the Overworld resumed an old action"));
            checkStopPages(context, faults);
            require(mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "Changing dimensions or checking receipts resumed construction");
            context.runOnClient(c -> require(AtelierClient.session().send("Start a separate visit test"),
                    "The original conversation refused a new instruction"));
            var notice = mcp.raw("context", "{}");
            require(StdioClient.read(notice, 1).has("playerMessages")
                    && !mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                    "The original client did not receive the new instruction: " + notice);
            VisitPermissionTest.run(context, server, mcp);

            apiHistory(context, server, connection, home, allocation.lease(), heights.getLast());
            LOGGER.info("Dedicated dimension handoff kept {} of {} cells and wrote none in the Nether (action {})",
                    beforeSwitch.first().size(), ROW.sizeX(), id);
        }
    }

    private static void apiHistory(ClientGameTestContext context, TestDedicatedServerContext server,
            ClientPacketListener connection, ReturnPoint home, String lease, int netherHeight) {
        var root = AtelierClient.session();
        var requests = new ArrayList<JsonArray>();
        String first = "Keep this Overworld note.";
        String visit = "Keep this draft visit note too.";
        String next = "Which notes did I share?";
        String draft = "Unsent dimension handoff draft";
        RiverTest.awaitAxiom(context, server);
        context.runOnClient(c -> {
            root.connectApi(new ModelConnection() {
                @Override
                public String provider() {
                    return "Dimension fixture";
                }

                @Override
                public CompletableFuture<JsonObject> complete(JsonArray history) {
                    requests.add(history);
                    var reply = new JsonObject();
                    reply.addProperty("role", "assistant");
                    if (requests.size() == 1) {
                        reply.add("tool_calls", JsonParser.parseString(
                                """
                                        [{"id":"overworld-tool","type":"function","function":{"name":"atelier_task",
                                        "arguments":"{\\"op\\":\\"set\\",\\"steps\\":[{\\"id\\":\\"fixture\\",\\"title\\":\\"Overworld control card\\",\\"done\\":true}]}"}}]
                                        """));
                    } else {
                        reply.addProperty("content", "Dimension reply " + requests.size());
                    }
                    return CompletableFuture.completedFuture(reply);
                }

                @Override
                public void close() {
                }
            });
        });

        try {
            context.waitFor(c -> root.usageAllowed() && root.link().idle(), 100);
            context.runOnClient(c -> require(root.send(first), "Could not send the Overworld note"));
            context.waitFor(c -> requests.size() == 2 && !root.busy(), 100);
            context.runOnClient(c -> AtelierClient.scratch(
                    JsonParser.parseString("{\"op\":\"visitDraft\",\"lease\":\"" + lease + "\"}").getAsJsonObject()));
            context.waitFor(c -> c.level != null && ScratchSpace.isScratch(c.level.dimension())
                    && AtelierClient.workLevel() != c.level && c.player != null && c.player.isSpectator(), 180);
            context.runOnClient(c -> require(root.send(visit), "Draft visit could not use the original chat"));
            context.waitFor(c -> requests.size() == 3 && !root.busy(), 100);
            context.runOnClient(c -> require(requests.getLast().toString().contains("overworld-tool")
                    && !ConversationTest.paused(root), "Entering the draft reset the live model context"));
            context.runOnClient(
                    c -> AtelierClient.scratch(JsonParser.parseString("{\"op\":\"back\"}").getAsJsonObject()));
            context.waitFor(c -> c.level != null && Level.OVERWORLD.equals(c.level.dimension())
                    && AtelierClient.workLevel() == c.level && c.player != null && c.player.isCreative(), 180);
            RiverTest.awaitAxiom(context, server);
            context.runOnClient(c -> root.draft(draft));

            server.runOnServer(
                    game -> teleport(game.getPlayerList().getPlayers().getFirst(), game.getLevel(Level.NETHER),
                            NETHER_ARRIVAL, home.yaw(), home.pitch()));
            context.waitFor(c -> c.level != null && Level.NETHER.equals(c.level.dimension())
                    && c.getConnection() == connection && ConversationTest.paused(root), 200);
            context.waitTicks(3);
            context.runOnClient(c -> {
                require(root.connected() && requests.size() == 3 && !root.busy()
                        && root.draft().equals(draft)
                        && root.lines().stream().anyMatch(line -> line.event() && line.status().equals("plan")),
                        "Ordinary dimension change lost chat state or restarted the model");
                require(root.send(next), "New player instruction was refused in the Nether");
            });
            context.waitFor(c -> requests.size() == 4 && !root.busy(), 100);
            context.runOnClient(c -> {
                var history = requests.getLast().asList().stream().map(item -> item.getAsJsonObject()).toList();
                require(history.stream().noneMatch(message -> message.has("tool_calls")
                        || "tool".equals(Values.text(message, "role", "")))
                        && !requests.getLast().toString().contains("Overworld control card"),
                        "The Nether request contained old tools or controls: " + history);
                var users = history.stream().filter(message -> "user".equals(Values.text(message, "role", "")))
                        .map(message -> JsonParser.parseString(Values.required(message, "content")).getAsJsonObject())
                        .toList();
                require(users.stream().map(input -> Values.required(input, "text")).toList()
                        .equals(List.of(first, visit, next))
                        && users.subList(0, 2).stream().allMatch(input -> input.keySet().equals(Set.of("text")))
                        && users.getLast().has("selection"),
                        "The Nether request lost earlier player text or carried the old selection: " + users);
                require(history.stream().filter(message -> "assistant".equals(Values.text(message, "role", "")))
                        .map(message -> Values.required(message, "content")).toList()
                        .equals(List.of("Dimension reply 2", "Dimension reply 3")),
                        "The Nether request lost the visible replies or replayed control cards: " + history);
                require(!ConversationTest.paused(root), "A new player request did not resume the Nether site");
            });
            String scope = HistoryProbe.scope(context);
            scratchHeight(args -> ScratchTest.await(context, ScratchTest.trial(context, scope, args)), netherHeight);
        } finally {
            context.runOnClient(c -> root.disconnect());
        }
    }

    private record CompletedRows(Set<BlockPos> first, Set<BlockPos> second) {
    }

    private static void draftRow(StdioClient mcp, String id, BlockBox row) {
        var part = Values.box(row);
        part.addProperty("block", "sea_lantern");
        var draft = mcp.call("build", """
                {"label":"Dimension change with an unfinished row",
                 "options":{"pace":1,"interval":%d,"request":"%s"},"parts":[%s]}
                """.formatted(BATCH_INTERVAL, id, part));
        require(id.equals(Values.required(draft, "action")) && draft.get("planned").getAsInt() == row.sizeX(),
                "Wrong dimension test plan: " + draft);
    }

    private static void verifyReadbacks(ClientGameTestContext context, StdioClient mcp, ReadbackFaults faults) {
        JsonObject snapshot = null;
        JsonObject verification = null;
        for (int i = 0; i < 120; i++) {
            snapshot = mcp.call("context", "{}");
            verification = snapshot.getAsJsonObject("lastVerification");
            if (verification != null && Values.required(verification, "stage").equals(faults.verification.get())) {
                break;
            }
            context.waitTicks(2);
        }
        require(verification != null && Values.required(verification, "stage").equals(faults.verification.get())
                && Values.flag(verification, "interrupted", false) && !Values.flag(verification, "verified", true),
                "Recovery did not reach read-only verification: " + snapshot);
        require(faults.retryReads.get() == 2 && faults.exhaustReads.get() == 3,
                "Status recovery did not retry once successfully and stop after exhausting the other action");
        var unknown = snapshot.getAsJsonArray("unconfirmedActions");
        require(unknown != null && unknown.size() == 1, "Expected one unresolved action in context: " + snapshot);
        var outcome = unknown.get(0).getAsJsonObject();
        var check = outcome.getAsJsonObject("check");
        require(faults.exhaust.equals(Values.required(outcome, "action"))
                && "unknown".equals(Values.required(outcome, "submission"))
                && check != null && check.equals(JsonParser.parseString(actionArgs("status", faults.exhaust))),
                "The exhausted action cannot be rechecked without resubmitting it: " + outcome);

        faults.reconciling.set(false);
        var resolved = mcp.call("action", check.toString());
        require("stopped".equals(Values.required(resolved, "phase"))
                && !mcp.call("context", "{}").has("unconfirmedActions"),
                "A manual status read did not resolve the unknown receipt: " + resolved);
    }

    private static void checkStopPages(ClientGameTestContext context, ReadbackFaults faults) {
        for (var failure : PageFailure.values()) {
            faults.pageFailure.set(failure);
            var pending = context.computeOnClient(game -> {
                var args = new JsonObject();
                args.addProperty("op", "stop");
                return AtelierClient.session().link().call("atelier_action", args);
            });
            context.waitFor(game -> pending.isDone(), 100);
            require(faults.pageFailure.get() == null, "Stop did not attempt the next receipt page");
            if (failure == PageFailure.REVOKED) {
                require(pending.isCompletedExceptionally(), "A denied page exposed prior stop details");
                continue;
            }
            var receipt = pending.join();
            var actions = receipt.getAsJsonArray("actions");
            require(Values.flag(receipt, "receiptIncomplete", false)
                    && receipt.get("actionTotal").getAsInt() == 2 && receipt.get("actionNextOffset").getAsInt() == 1
                    && receipt.get("receiptSequence").getAsLong() == faults.stopSequence
                    && actions.size() == 1 && faults.retry.equals(Values.required(actions.get(0).getAsJsonObject(),
                            "action"))
                    && actions.get(0).getAsJsonObject().get("changed").getAsInt() == 1,
                    "Interrupted pagination discarded or altered the known page: " + receipt);
        }
    }

    private enum PageFailure {
        UNAVAILABLE("{\"receiptUnavailable\":true}"),
        ERROR("{\"error\":\"Receipt query failed\"}"),
        REVOKED("{\"error\":\"Access revoked\",\"code\":\"access_revoked\"}");

        private final String reply;

        PageFailure(String reply) {
            this.reply = reply;
        }
    }

    private static final class ReadbackFaults {
        final String retry = UUID.randomUUID().toString();
        final String exhaust = UUID.randomUUID().toString();
        final AtomicBoolean reconciling = new AtomicBoolean();
        final AtomicInteger retryReads = new AtomicInteger();
        final AtomicInteger exhaustReads = new AtomicInteger();
        final AtomicReference<String> verification = new AtomicReference<>();
        final AtomicReference<PageFailure> pageFailure = new AtomicReference<>();
        volatile long stopSequence;

        String reply(AtelierPackets.Request packet, JsonObject args) {
            if (reconciling.get()) {
                if ("repair_check".equals(packet.tool())) {
                    verification.compareAndSet(null, Values.required(args, "design"));
                } else if ("atelier_action".equals(packet.tool()) && "status".equals(Values.text(args, "op", ""))) {
                    String id = Values.required(args, "action");
                    if (retry.equals(id) && retryReads.incrementAndGet() == 1) {
                        return "{";
                    }
                    if (exhaust.equals(id)) {
                        exhaustReads.incrementAndGet();
                        return """
                                {"action":"%s","phase":"stopping","unconfirmed":1}
                                """.formatted(id);
                    }
                }
            }
            if (pageFailure.get() == null) {
                return null;
            }
            if ("atelier_action".equals(packet.tool()) && "stop".equals(Values.text(args, "op", ""))) {
                stopSequence = packet.id();
                var row = new JsonObject();
                row.addProperty("action", retry);
                row.addProperty("phase", "stopped");
                row.addProperty("changed", 1);
                row.addProperty("unconfirmed", 0);
                var actions = new JsonArray();
                actions.add(row);
                var page = new JsonObject();
                page.add("actions", actions);
                page.addProperty("receiptSequence", stopSequence);
                page.addProperty("actionTotal", 2);
                page.addProperty("actionNextOffset", 1);
                return page.toString();
            }
            if ("receipt_lookup".equals(packet.tool()) && args.get("sequence").getAsLong() == stopSequence) {
                require(args.get("offset").getAsInt() == 1, "Stop did not use the returned receipt cursor: " + args);
                return pageFailure.getAndSet(null).reply;
            }
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Tap interceptRequests(TestDedicatedServerContext server, ReadbackFaults faults) {
        return server.computeOnServer(game -> {
            var connection = game.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing Atelier request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                var reply = faults.reply(packet, args);
                if (reply == null) {
                    original.receive(packet, handler);
                } else {
                    ServerPlayNetworking.send(handler.player(), new AtelierPackets.Reply(packet.id(), reply));
                }
            });
            return (Tap) () -> server.runOnServer(s -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            });
        });
    }

    @SuppressWarnings("unchecked")
    private static Tap omitTerminalDisplays(ClientGameTestContext context, Set<String> ids) {
        return context.computeOnClient(game -> {
            var type = AtelierPackets.DISPLAY_TYPE;
            var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            require(original != null, "Missing Atelier display receiver");
            ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                var event = JsonParser.parseString(packet.json()).getAsJsonObject();
                if (!ids.contains(Values.text(event, "action", "")) || !Values.flag(event, "personal", false)
                        || !Set.of("complete", "conflict", "stopped").contains(Values.text(event, "phase", ""))) {
                    original.receive(packet, handler);
                }
            });
            return (Tap) () -> context.runOnClient(c -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            });
        });
    }

    private interface Tap extends AutoCloseable {
        @Override
        void close();
    }

    private static void scratchHeight(Function<String, JsonObject> trial, int height) {
        var limits = trial.apply("{\"op\":\"limits\"}");
        require(limits.get("usableHeight").getAsInt() == height
                && Values.point(new BlockPos(16, height, 16)).equals(limits.getAsJsonObject("presets").get("small")),
                "Scratch limits did not use the current dimension's build height: " + limits);
        var draft = trial.apply("{\"op\":\"allocate\",\"chunks\":[2,1]}");
        String lease = Values.required(draft, "lease");
        try {
            require("ready".equals(Values.required(draft, "state"))
                    && BlockPos.ZERO.equals(Values.point(draft, "from"))
                    && new BlockPos(31, height - 1, 15).equals(Values.point(draft, "to")),
                    "Scratch plot did not span whole chunks and the current dimension's height: " + draft);
        } finally {
            require(!trial.apply("{\"op\":\"release\",\"lease\":\"" + lease + "\"}").has("error"),
                    "Could not release the height test draft");
        }
    }

    private record AllocationReceipt(String lease, JsonObject query) {
    }

    private static AllocationReceipt recoverAllocation(ClientGameTestContext context, StdioClient mcp, String scope) {
        var request = UUID.randomUUID().toString();
        var wrong = UUID.randomUUID().toString();
        var fakeLease = UUID.randomUUID().toString();
        var unknown = context.computeOnClient(game -> {
            var link = AtelierClient.session().link();
            var args = new JsonObject();
            args.addProperty("op", "allocate");
            args.addProperty("conversation", scope);
            args.addProperty("request", request);
            args.add("chunks", JsonParser.parseString("[1,1]"));
            try {
                var next = ServerLink.class.getDeclaredField("nextId");
                next.setAccessible(true);
                long sequence = next.getLong(null);
                var pending = link.call("atelier_scratch", args).handle((reply, failure) -> {
                    require(failure != null, "Accepted a reply for a different allocation: " + reply);
                    try {
                        var result = failure.getClass().getDeclaredMethod("result");
                        result.setAccessible(true);
                        return (JsonObject) result.invoke(failure);
                    } catch (ReflectiveOperationException invalid) {
                        throw new AssertionError("The invalid reply did not return a recovery query", invalid);
                    }
                });

                // The actual request is already on the wire; substitute only the client's receipt.
                link.receive(new AtelierPackets.Reply(sequence, """
                        {"request":"%s","lease":"%s","state":"ready"}
                        """.formatted(wrong, fakeLease)));
                return pending;
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not address the pending allocation reply", failure);
            }
        });
        var unconfirmed = ScratchTest.await(context, unknown);
        var query = unconfirmed.getAsJsonObject("check");
        require("unknown".equals(Values.required(unconfirmed, "submission"))
                && request.equals(Values.required(unconfirmed, "request")) && !unconfirmed.has("lease")
                && "read".equals(Values.required(query, "op")) && request.equals(Values.required(query, "request")),
                "Invalid receipt changed the allocation identity: " + unconfirmed);
        var status = mcp.call("scratch", query.toString());
        String lease = Values.required(status, "lease");
        require(!lease.equals(fakeLease) && request.equals(Values.required(status, "request"))
                && "ready".equals(Values.required(status, "state")) && status.get("statusOnly").getAsBoolean(),
                "Query did not recover the allocated lease: " + status);
        var other = ScratchTest.await(context, ScratchTest.trial(context, scope + "-different", query.toString()));
        require(other.has("error") && !other.has("lease"), "Recovery escaped the original conversation: " + other);
        var real = mcp.call("scratch", "{\"op\":\"read\",\"lease\":\"" + lease + "\",\"source\":\"design\"}");
        require(lease.equals(Values.required(real, "lease")) && real.has("blocks"),
                "Recovered identity did not address a live lease: " + real);
        return new AllocationReceipt(lease, query);
    }

    private static JsonObject awaitPartial(ClientGameTestContext context, StdioClient mcp, String id) {
        for (int i = 0; i < 40; i++) {
            var status = mcp.call("action", actionArgs("status", id));
            String phase = status.get("phase").getAsString();
            int changed = status.get("changed").getAsInt();
            require(phase.equals("queued") || phase.equals("running"), "Finished before dimension switch: " + status);
            if (changed > 0 && status.get("unconfirmed").getAsInt() == 0) {
                require(changed < ROW.sizeX() && status.get("processed").getAsInt() == changed
                        && status.get("skipped").getAsInt() == 0,
                        "No clean partial receipt before changing dimensions: " + status);
                return status;
            }

            context.waitTick();
        }
        throw new AssertionError("Dimension test did not obtain confirmed changes before switching: " + id);
    }

    private static void verifyNetherAir(StdioClient mcp) {
        var args = Values.box(ROW);
        args.addProperty("mode", "match");
        args.addProperty("load", false);
        args.addProperty("block", "air");
        var survey = mcp.call("survey", args.toString());
        require(survey.get("unknown").getAsInt() == 0 && survey.get("matched").getAsInt() == ROW.sizeX(),
                "Could not confirm the untouched Nether row: " + survey);
    }

    private static void verifyStopped(StdioClient mcp, String id, Set<BlockPos> beforeSwitch) {
        var status = mcp.call("action", actionArgs("status", id));
        require(id.equals(status.get("action").getAsString()) && "stopped".equals(status.get("phase").getAsString())
                && status.get("changed").getAsInt() == beforeSwitch.size()
                && status.get("processed").getAsInt() == beforeSwitch.size()
                && status.get("planned").getAsInt() == ROW.sizeX()
                && status.get("skipped").getAsInt() == 0 && status.get("unconfirmed").getAsInt() == 0
                && status.has("reason") && status.get("reason").getAsString().contains("Owner left the world"),
                "Overworld progress was not verified after returning: " + status);
        var details = mcp.call("action", actionArgs("details", id));
        var locations = new HashSet<BlockPos>();

        for (var item : details.getAsJsonArray("changes")) {
            var cell = item.getAsJsonObject();
            require(locations.add(Values.point(cell, "at")) && "minecraft:air".equals(cell.get("from").getAsString())
                    && "minecraft:sea_lantern".equals(cell.get("to").getAsString()),
                    "Unexpected or duplicate block in the returned action detail: " + cell);
        }

        require(locations.equals(beforeSwitch) && !details.has("nextOffset"),
                "Returned action detail did not match the switch-time blocks: " + details);
    }

    private static Set<BlockPos> written(ServerLevel level, BlockBox row) {
        var locations = new HashSet<BlockPos>();
        for (var pos : row) {
            var state = level.getBlockState(pos);
            require(state.isAir() || state.is(Blocks.SEA_LANTERN), "Unexpected state at " + pos + ": " + state);
            if (state.is(Blocks.SEA_LANTERN)) {
                locations.add(pos.immutable());
            }
        }

        return locations;
    }

    private static void teleport(ServerPlayer player, ServerLevel target, Vec3 pos, float yaw, float pitch) {
        require(player.teleportTo(target, pos.x, pos.y, pos.z, Set.of(), yaw, pitch, false)
                && player.level() == target,
                "Server player did not enter " + target.dimension().location());
    }

    private static void returnHome(TestDedicatedServerContext server, ReturnPoint home) {
        server.runOnServer(game -> {
            var players = game.getPlayerList().getPlayers();
            if (!players.isEmpty() && players.getFirst().level() != game.overworld()) {
                teleport(players.getFirst(), game.overworld(), home.position(), home.yaw(), home.pitch());
            }
        });
    }

    private static void awaitWorld(ClientGameTestContext context, ClientPacketListener connection,
            ResourceKey<Level> world) {
        context.waitFor(client -> client.level != null && world.equals(client.level.dimension())
                && client.getConnection() == connection && AtelierClient.workLevel() == client.level, 200);
    }

    private static void awaitHandoff(ClientGameTestContext context, TestDedicatedServerContext server,
            ClientPacketListener connection, ResourceKey<Level> world) {
        awaitWorld(context, connection, world);
        RiverTest.awaitAxiom(context, server);
        HistoryProbe.awaitSite(context, true);
        context.runOnClient(client -> require(AtelierClient.session().localMcp()
                && AtelierClient.session().ready() && ConversationTest.paused(AtelierClient.session()),
                "Ordinary dimension changes must keep the bridge but suspend construction"));
    }

    static StdioClient reconnect(ClientGameTestContext context, TestDedicatedServerContext server) {
        RiverTest.awaitAxiom(context, server);
        var descriptor = context.computeOnClient(client -> {
            var session = AtelierClient.session();
            try {
                session.connectMcp();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            return session.descriptor().toAbsolutePath();
        });
        return new StdioClient(context, descriptor);
    }

    private static String actionArgs(String operation, String id) {
        return "{\"op\":\"" + operation + "\",\"action\":\"" + id + "\"}";
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
