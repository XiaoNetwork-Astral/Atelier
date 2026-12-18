package me.bluefunny.atelier.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.AxiomClient;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class PeerTest {
    static final String LOST_LABEL = "Private draft";
    public static final String TAIL_LABEL = "Peer stopped tail";
    private static final BlockBox TAIL_AREA = BlockBox.of(new BlockPos(6, 112, 34), new BlockPos(15, 112, 43));
    private static final BlockPos TAIL_MARKER = new BlockPos(6, 112, 36);
    private static final Logger LOGGER = LoggerFactory.getLogger(PeerTest.class);
    private static final Map<String, List<JsonObject>> DISPLAY_EVENTS = new ConcurrentHashMap<>();
    private static TailHold tailHold;

    private PeerTest() {
    }

    public static void observe(JsonObject event) {
        if (Boolean.getBoolean("atelier.test.peer")) {
            var id = event.has("dismiss") ? event.get("dismiss") : event.get("action");
            if (id != null) {
                DISPLAY_EVENTS.computeIfAbsent(id.getAsString(), ignored -> new CopyOnWriteArrayList<>())
                        .add(event.deepCopy());
            }
        }
    }

    public static boolean holdNativeTail(UUID player, List<NativeBatch.Change> changes, Runnable confirm) {
        var hold = tailHold;
        if (hold == null || !hold.player.equals(player)
                || changes.stream().noneMatch(change -> change.pos().equals(TAIL_MARKER))) {
            return false;
        }
        require(hold.confirm == null, "A second native callback reached the held tail batch");
        hold.confirm = confirm;
        return true;
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient owner, int port) {
        try (var process = PeerClient.launch(context, port)) {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (!Files.isRegularFile(process.descriptor()) || server.computeOnServer(
                    game -> game.getPlayerList().getPlayerByName("AtelierPeer") == null)) {
                require(process.isAlive(), "Peer exited before login. See peer/client-*/peer.log");
                require(System.nanoTime() < deadline, "Peer login timed out");
                context.waitTicks(2);
            }
            server.runCommand("op AtelierPeer");
            server.runOnServer(game -> {
                var players = game.getPlayerList();
                require(players.getPlayers().size() == 2, "Expected two distinct test players");
                players.getPlayerByName("AtelierPeer").teleportTo(16.5, 80, -1.5);
                var level = game.overworld();
                for (var position : BlockBox.of(new BlockPos(3, 108, 0), new BlockPos(19, 108, 48))) {
                    if (!level.getBlockState(position).isAir()) {
                        level.setBlock(position, Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            });
            while (!server.computeOnServer(game -> NativeBatch.canBuild(
                    game.getPlayerList().getPlayerByName("AtelierPeer")))) {
                require(System.nanoTime() < deadline, "Second player could not use Axiom");
                context.waitTicks(2);
            }
            LOGGER.info("Atelier peer joined with a separate local MCP bridge");
            DISPLAY_EVENTS.clear();
            var lamps = new JsonObject();
            lamps.addProperty("label", LOST_LABEL);
            lamps.add("options", JsonParser.parseString("{\"pace\":1,\"depends\":[[18,108,0]]}"));
            lamps.add("parts", JsonParser.parseString("""
                    [{"from":[18,108,1],"to":[18,108,16],"block":"sea_lantern"}]
                    """));
            String request;
            try (var peer = new StdioClient(context, process.descriptor())) {
                sharedPermissions(context, owner, peer);
                sharedClaims(context, owner, peer);
                var site = peer.call("survey", """
                        {"from":[18,108,0],"to":[18,108,16]}
                        """);
                require(site.getAsJsonObject("volume").get("unknown").getAsInt() == 0,
                        "Peer could not read the site before submitting: " + site);
                var fountain = owner.call("build", """
                        {"options":{"pace":1},"parts":[{"from":[12,108,1],"to":[12,108,16],"block":"prismarine"}]}
                        """).get("action").getAsString();
                var lost = toolError(peer.raw("build", lamps.toString()));
                request = lost.get("action").getAsString();
                UUID.fromString(request);
                require("unknown".equals(lost.get("submission").getAsString())
                        && request.equals(lost.get("request").getAsString())
                        && "status".equals(lost.getAsJsonObject("check").get("op").getAsString())
                        && request.equals(lost.getAsJsonObject("check").get("action").getAsString())
                        && lost.get("error").getAsString().contains("atelier_action"),
                        "Lost receipt did not give the model a way to check the generated action id: " + lost);
                var pending = peer.call("context", "{}").getAsJsonArray("unconfirmedActions");
                require(pending != null && pending.size() == 1
                        && request.equals(pending.get(0).getAsJsonObject().get("action").getAsString()),
                        "The client's context lost the unresolved request: " + pending);
                context.waitFor(client -> preview(request) != null, 200);
                requirePublic(preview(request), LOST_LABEL);
                require(owner.raw("action", operation("details", request)).has("isError"),
                        "Observer could read the other player's action");
                require(peer.raw("action", operation("stop", fountain)).has("isError"),
                        "Peer could control a different player's action");
                await(context, owner, fountain, 16, 0);
                // Closing the MCP host cancels genuinely pending work. Here the world has already settled.
                context.waitFor(client -> client.level.getBlockState(new BlockPos(18, 108, 16)).is(Blocks.SEA_LANTERN),
                        200);
                context.waitTicks(3);
            }

            try (var peer = new StdioClient(context, process.descriptor())) {
                checkRecoveredReceipt(context, server, owner, peer, request, lamps);
                LOGGER.info("Atelier peer recovered the lost receipt by its client-generated action id");
                require(peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt() == 1,
                        "The peer's action was counted twice");
                String draft = """
                        {"preview":true,"parts":[{"from":[15,108,3],"to":[16,108,3],"block":"copper_block"}]}
                        """;
                String second = peer.call("build", draft).get("action").getAsString();
                String first = owner.call("build", """
                        {"parts":[{"from":[15,108,3],"block":"emerald_block"}]}
                        """).get("action").getAsString();
                await(context, owner, first, 1, 0);
                peer.call("action", operation("start", second));
                await(context, peer, second, 1, 1);
                server.runOnServer(game -> {
                    var level = game.overworld();
                    require(level.getBlockState(new BlockPos(15, 108, 3)).is(Blocks.EMERALD_BLOCK)
                            && level.getBlockState(new BlockPos(16, 108, 3)).is(Blocks.WAXED_COPPER_BLOCK),
                            "Conflict should affect only the cell edited by the first player");
                    for (int z = 1; z <= 16; z++) {
                        require(level.getBlockState(new BlockPos(12, 108, z)).is(Blocks.PRISMARINE)
                                && level.getBlockState(new BlockPos(18, 108, z)).is(Blocks.SEA_LANTERN),
                                "A disjoint edit was lost");
                    }
                });
                selectiveUndo(context, server, owner, peer);
                LOGGER.info("Atelier peer preserved three later edits through native and selective undo");
                lateObserver(context, server, peer);
                observerVisibility(context, server, owner, peer);
                LOGGER.info("Atelier peer verified late preview delivery, observer dismissal and terminal privacy");
                PeerPlayerScenario.run(context, server, owner, peer);
                LOGGER.info("Atelier peer completed the stamp while the other client copied, pasted and captured");
                namedProtectionOwnership(context, server, peer);
                permissionRevoked(context, server, owner);
                LOGGER.info("Atelier peer verified disjoint writes, lost receipt recovery, stale read, conflicts,"
                        + " native undo, late observer geometry, independent editing and permission revocation");
            }
            stoppedTail(context, server, process.descriptor());
        } finally {
            DISPLAY_EVENTS.clear();
        }
    }

    private static void sharedClaims(ClientGameTestContext context, StdioClient owner, StdioClient peer) {
        var session = me.bluefunny.atelier.client.AtelierClient.session();
        var anchors = session.anchors();
        var area = context.computeOnClient(c -> {
            anchors.add(PeerClient.ANCHOR.west());
            anchors.extend(PeerClient.ANCHOR);
            return anchors.managed().getLast();
        });
        context.waitFor(c -> session.link().idle(), 80);
        int remote = peer.call("context", "{}").getAsJsonArray("points").get(0).getAsJsonObject().get("id").getAsInt();
        String claim = "{\"op\":\"claim\",\"regions\":[%d]}";
        String finish = "{\"op\":\"finish\"}";
        owner.call("action", claim.formatted(area.id()));
        var denied = peer.raw("action", claim.formatted(remote));
        require(denied.has("isError") && denied.toString().contains("overlap"),
                "Overlapping peer claim succeeded: " + denied);
        require(peer.raw("build", "{\"parts\":[{\"from\":[18,108,1],\"block\":\"gold_block\"}]}").has("isError"),
                "Peer bypassed the reservation");
        owner.call("action", finish);
        context.waitFor(c -> !anchors.locked(area) && session.link().idle(), 100);
        peer.call("action", claim.formatted(remote));
        require(owner.raw("action", claim.formatted(area.id())).has("isError"),
                "Reversed claim bypassed the reservation");
        peer.call("action", finish);
        context.runOnClient(c -> anchors.remove(anchors.managed().size() - 1));
        context.waitFor(c -> session.link().idle(), 80);
        LOGGER.info("Atelier peer overlapping claims and release passed");
    }

    private static void sharedPermissions(ClientGameTestContext context, StdioClient owner, StdioClient peer) {
        var session = me.bluefunny.atelier.client.AtelierClient.session();
        var anchors = session.anchors();
        String region = "{\"from\":[18,108,1],\"to\":[18,108,1]}";
        String plan = "{\"parts\":[{\"from\":[18,108,1],\"block\":\"gold_block\"}]}";
        context.runOnClient(c -> {
            anchors.add(PeerClient.ANCHOR);
            anchors.permission(anchors.managed().getLast(), me.bluefunny.atelier.client.Anchors.Permission.READ);
        });
        context.waitFor(c -> session.link().idle(), 80);
        peer.call("survey", region);
        require(peer.raw("build", plan).toString().contains("read-only"), "Other AI wrote into read-only region");
        require(owner.raw("build", plan).toString().contains("read-only"), "Own AI wrote into read-only region");
        context.runOnClient(c -> anchors.permission(anchors.managed().getLast(),
                me.bluefunny.atelier.client.Anchors.Permission.DENY));
        context.waitFor(c -> session.link().idle(), 80);
        context.waitTicks(8);
        require(peer.raw("survey", region).toString().contains("Private"), "Peer read private region");
        var capture = peer.raw("capture", region);
        require(Values.flag(capture, "isError", false) && capture.toString().contains("Private"),
                "Expected capture blocked on private area: "
                        + capture.toString().substring(0, Math.min(capture.toString().length(), 200)));
        require(peer.call("context", "{}").getAsJsonArray("points").isEmpty(), "Peer leaked hidden coordinates");
        context.runOnClient(c -> anchors.remove(anchors.managed().size() - 1));
        context.waitFor(c -> session.link().idle(), 80);
        context.waitTicks(8);
        require(!peer.call("context", "{}").getAsJsonArray("points").isEmpty(), "Stale peer mask after removal");
        LOGGER.info("Atelier peer shared read-only and private region checks passed");
    }
    private static void namedProtectionOwnership(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient peer) {
        var handEdit = new BlockPos(14, 109, 25);
        var neighbor = handEdit.east();
        var area = Values.box(BlockBox.of(handEdit, neighbor));
        server.runOnServer(game -> require(game.overworld().getBlockState(handEdit).isAir()
                && game.overworld().getBlockState(neighbor).isAir(), "Named protection fixture must be empty"));
        String author = context.computeOnClient(client -> client.player.getUUID().toString());
        String previous = peer.call("project", "{\"op\":\"resume\"}").get("project").getAsString();
        peer.call("project", """
                {"op":"select","project":"peer-protection"}
                """);
        try {
            var protection = peer.call("project", """
                    {"op":"put","kind":"protect","name":"unsurveyed","area":%s}
                    """.formatted(area));
            require(area.equals(protection.get("area")),
                    "Peer did not register the intended protection: " + protection);
            SiteAuditTest.manualEdit(context, handEdit, Blocks.GOLD_BLOCK);
            var removed = peer.call("project", """
                    {"op":"remove","kind":"protect","name":"unsurveyed"}
                    """);
            require(removed.get("removed").getAsBoolean(), "Peer did not remove the named protection: " + removed);

            var report = peer.call("project", """
                    {"op":"resume","area":%s}
                    """.formatted(area));
            require(report.has("protectedChanges") && report.get("protectedChanges").getAsInt() == 1
                    && Values.point(handEdit).equals(report.getAsJsonArray("changedPositions").get(0))
                    && author.equals(report.getAsJsonArray("changedBy").get(0).getAsString())
                    && "minecraft:gold_block".equals(report.getAsJsonArray("changedStates").get(0).getAsString()),
                    "Removing the peer's unsurveyed protection lost the other player's edit or author: " + report);

            var part = area.deepCopy();
            part.addProperty("block", "diamond_block");
            var receipt = peer.call("build", """
                    {"parts":[%s]}
                    """.formatted(part));
            await(context, peer, receipt.get("action").getAsString(), 1, 0);
            var excluded = receipt.getAsJsonArray("excluded");
            require(receipt.get("planned").getAsInt() == 1 && excluded != null && excluded.size() == 1
                    && Values.point(handEdit).equals(excluded.get(0).getAsJsonObject().get("at"))
                    && "edited by a player".equals(excluded.get(0).getAsJsonObject().get("reason").getAsString()),
                    "The peer's build did not exclude precisely the player's edit: " + receipt);
            server.runOnServer(game -> require(game.overworld().getBlockState(handEdit).is(Blocks.GOLD_BLOCK)
                    && game.overworld().getBlockState(neighbor).is(Blocks.DIAMOND_BLOCK),
                    "Server readback did not retain the other player's gold beside the peer's diamond"));
            LOGGER.info("Atelier peer verified the other player's edit and author at {} after removing protection. "
                    + "Adjacent edit confirmed at {}", handEdit.toShortString(), neighbor.toShortString());
        } finally {
            peer.call("project", """
                    {"op":"select","project":"%s"}
                    """.formatted(previous));
        }
    }

    private static void stoppedTail(ClientGameTestContext context, TestDedicatedServerContext server, Path descriptor) {
        String id = UUID.randomUUID().toString();
        var order = new JsonObject();
        order.addProperty("label", TAIL_LABEL);
        var options = new JsonObject();
        options.addProperty("pace", 10);
        options.addProperty("interval", 5);
        options.addProperty("request", id);
        order.add("options", options);
        var parts = new JsonArray();
        for (int z = TAIL_AREA.min().getZ(); z <= TAIL_AREA.max().getZ(); z++) {
            var row = Values.box(BlockBox.of(new BlockPos(6, 112, z), new BlockPos(15, 112, z)));
            row.addProperty("block", "quartz_block");
            parts.add(row);
        }
        order.add("parts", parts);

        int previousCount;
        try {
            server.runOnServer(game -> {
                var level = game.overworld();
                for (var pos : TAIL_AREA) {
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                    }
                }
                tailHold = new TailHold(game.getPlayerList().getPlayerByName("AtelierPeer").getUUID());
            });
            try (var peer = new StdioClient(context, descriptor)) {
                previousCount = peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt();
                var accepted = peer.call("build", order.toString());
                require(id.equals(accepted.get("action").getAsString()) && accepted.get("planned").getAsInt() == 100,
                        "The paced tail fixture did not plan 100 cells: " + accepted);
                awaitNativeTailHold(context, server);
                assertTailBlocks(server, null);
                var running = peer.call("action", operation("status", id));
                requireTailStatus(running, "running", 20, 10);

                var lost = toolError(peer.raw("action", operation("stop", id)));
                var check = lost.getAsJsonObject("check");
                require(id.equals(lost.get("action").getAsString()) && check != null
                        && "status".equals(check.get("op").getAsString())
                        && id.equals(check.get("action").getAsString()),
                        "The lost stop reply did not identify the action to check: " + lost);
                var unconfirmed = peer.call("context", "{}").getAsJsonArray("unconfirmedActions");
                require(unconfirmed != null && unconfirmed.asList().stream()
                        .anyMatch(item -> id.equals(item.getAsJsonObject().get("action").getAsString())),
                        "The old host lost track of the unconfirmed stop: " + unconfirmed);
            }

            try (var peer = new StdioClient(context, descriptor)) {
                requireTailStatus(peer.call("action", operation("status", id)), "stopping", 20, 10);
                awaitReportedTail(context, peer, id, "unconfirmed", "stopping", 20, 10);
                assertTailBlocks(server, null);
                releaseNativeTail(server);
                var settled = awaitTailStop(context, peer, id);
                awaitReportedTail(context, peer, id, "confirmed", "stopped", 30, 0);
                var recorded = peer.call("action", operation("details", id));
                assertTailHistory(settled, recorded);
                assertTailBlocks(server, null);

                var handEdit = TAIL_MARKER.east();
                SiteAuditTest.manualEdit(context, handEdit, Blocks.GOLD_BLOCK);
                var report = peer.call("project", """
                        {"op":"resume","area":{"from":[6,112,34],"to":[15,112,43]}}
                        """);
                String author = context.computeOnClient(client -> client.player.getUUID().toString());
                require(report.get("protectedChanges").getAsInt() == 1
                        && Values.point(report.getAsJsonArray("changedPositions").get(0), "at").equals(handEdit)
                        && "minecraft:gold_block".equals(report.getAsJsonArray("changedStates").get(0).getAsString())
                        && author.equals(report.getAsJsonArray("changedBy").get(0).getAsString()),
                        "The later native edit was not listed separately from the action history: " + report);

                var retry = peer.call("build", order.toString());
                require(id.equals(retry.get("action").getAsString()), "Retry returned a different action: " + retry);
                requireTailStatus(retry, "stopped", 30, 0);
                require(recorded.equals(peer.call("action", operation("details", id)))
                        && settled.equals(peer.call("action", operation("status", id)))
                        && peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt() == previousCount + 1,
                        "Reconnecting or retrying rewrote the original action history");
                context.waitTicks(15);
                assertTailBlocks(server, handEdit);
            }
        } finally {
            releaseNativeTail(server);
        }
        LOGGER.info("Atelier peer stopped a 100-cell job with 20 confirmed and 10 pending native results;"
                + " a fresh MCP host recovered 30 edits and left the later manual change intact");
    }

    private static void awaitNativeTailHold(ClientGameTestContext context, TestDedicatedServerContext server) {
        for (int tries = 0; tries < 100; tries++) {
            if (server.computeOnServer(game -> tailHold.confirm != null)) {
                return;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Axiom did not produce a callback for the target tail batch");
    }

    private static void releaseNativeTail(TestDedicatedServerContext server) {
        server.runOnServer(game -> {
            var hold = tailHold;
            tailHold = null;
            if (hold != null && hold.confirm != null) {
                hold.confirm.run();
            }
        });
    }

    private static void awaitReportedTail(ClientGameTestContext context, StdioClient peer, String id,
            String state, String phase, int confirmed, int pending) {
        JsonObject received = null;
        for (int tries = 0; tries < 80; tries++) {
            received = peer.call("context", "{}").getAsJsonObject("lastStop");
            if (received != null && state.equals(received.get("state").getAsString())
                    && received.getAsJsonArray("actions").asList().stream().map(item -> item.getAsJsonObject())
                            .anyMatch(action -> id.equals(action.get("action").getAsString())
                                    && phase.equals(action.get("phase").getAsString())
                                    && action.get("changed").getAsInt() == confirmed
                                    && action.get("unconfirmed").getAsInt() == pending)) {
                return;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("The client did not report the real stopped tail: " + received);
    }

    private static JsonObject awaitTailStop(ClientGameTestContext context, StdioClient peer, String id) {
        for (int tries = 0; tries < 80; tries++) {
            var status = peer.call("action", operation("status", id));
            if ("stopped".equals(status.get("phase").getAsString())) {
                requireTailStatus(status, "stopped", 30, 0);
                return status;
            }
            requireTailStatus(status, "stopping", 20, 10);
            context.waitTicks(2);
        }
        throw new AssertionError("The stopped tail did not settle: " + id);
    }

    private static void requireTailStatus(JsonObject report, String phase, int confirmed, int pending) {
        require(phase.equals(report.get("phase").getAsString()) && report.get("planned").getAsInt() == 100
                && report.get("processed").getAsInt() == confirmed && report.get("changed").getAsInt() == confirmed
                && report.get("unconfirmed").getAsInt() == pending && report.get("skipped").getAsInt() == 0,
                "The action did not distinguish confirmed, outstanding and unscheduled cells: " + report);
    }

    private static void assertTailBlocks(TestDedicatedServerContext server, BlockPos handEdit) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : TAIL_AREA) {
                var expected = pos.equals(handEdit)
                        ? Blocks.GOLD_BLOCK
                        : pos.getZ() <= TAIL_MARKER.getZ() ? Blocks.QUARTZ_BLOCK : Blocks.AIR;
                require(level.getBlockState(pos).is(expected), "Unexpected stopped-tail block at " + pos);
            }
        });
    }

    private static void assertTailHistory(JsonObject status, JsonObject details) {
        requireTailStatus(details, "stopped", 30, 0);
        var history = details.getAsJsonArray("changes");
        var actual = new HashSet<BlockPos>();
        for (var cell : history) {
            var change = cell.getAsJsonObject();
            require(actual.add(Values.point(change.get("at"), "at"))
                    && "minecraft:air".equals(change.get("from").getAsString())
                    && "minecraft:quartz_block".equals(change.get("to").getAsString()),
                    "Missing or repeated state transition in the native receipt: " + change);
        }
        for (var pos : TAIL_AREA) {
            require(actual.contains(pos) == (pos.getZ() <= TAIL_MARKER.getZ()),
                    "Action history and world prefix disagree at " + pos);
        }
        require(actual.size() == 30 && !details.has("nextOffset")
                && status.get("lastChanged").equals(history.get(29).getAsJsonObject().get("at")),
                "The summary did not match the last confirmed world edit: " + status);
    }

    private static final class TailHold {
        private final UUID player;
        private Runnable confirm;

        private TailHold(UUID player) {
            this.player = player;
        }
    }

    private static void checkRecoveredReceipt(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, StdioClient peer, String request, JsonObject lamps) {
        var confirmed = await(context, peer, request, 16, 0);
        var details = peer.call("action", operation("details", request));
        require(details.getAsJsonArray("changes").size() == 16 && details.get("label").getAsString().equals(LOST_LABEL),
                "The fresh MCP host could not recover the accepted action details: " + details);
        require(!peer.call("context", "{}").has("unconfirmedActions"),
                "Status recovery did not clear the unresolved receipt");

        // Another real client moves the reference before the peer has read the changed site.
        var reference = owner.call("build", """
                {"parts":[{"from":[18,108,0],"block":"gold_block"}]}
                """).get("action").getAsString();
        await(context, owner, reference, 1, 0);
        var newNumber = lamps.deepCopy();
        String wrongId = UUID.randomUUID().toString();
        newNumber.getAsJsonObject("options").addProperty("request", wrongId);
        var stale = toolError(peer.raw("build", newNumber.toString()));
        require(stale.get("error").getAsString().contains("Read this position again"),
                "A new request used an obsolete dependency: " + stale);
        toolError(peer.raw("action", operation("status", wrongId)));

        lamps.getAsJsonObject("options").addProperty("request", request);
        require(confirmed.equals(peer.call("build", lamps.toString())),
                "A same-id retry should return the original receipt even when the dependency changed");
        require(details.equals(peer.call("action", operation("details", request))),
                "Retry changed the original world history");
        server.runOnServer(
                game -> require(game.overworld().getBlockState(new BlockPos(18, 108, 0)).is(Blocks.GOLD_BLOCK),
                        "An unverified retry changed another player's reference block"));
    }

    private static void selectiveUndo(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, StdioClient peer) {
        var build = owner.call("build", """
                {"parts":[{"from":[8,108,9],"to":[8,108,12],"block":"stone_bricks"}]}
                """).get("action").getAsString();
        await(context, owner, build, 4, 0);
        var other = peer.call("build", """
                {"parts":[{"from":[8,108,10],"block":"diamond_block"}]}
                """).get("action").getAsString();
        await(context, peer, other, 1, 0);
        SiteAuditTest.manualEdit(context, new BlockPos(8, 108, 9), Blocks.GOLD_BLOCK);
        SiteAuditTest.manualEdit(context, new BlockPos(8, 108, 11), Blocks.IRON_BLOCK);
        SiteAuditTest.manualUndo(context, new BlockPos(8, 108, 11), Blocks.STONE_BRICKS);
        var ownerId = context.computeOnClient(client -> client.player.getUUID().toString());
        var peerId = server
                .computeOnServer(game -> game.getPlayerList().getPlayerByName("AtelierPeer").getUUID().toString());
        require(ownerId.equals(owner.call("action", operation("details", build)).get("player").getAsString())
                && peerId.equals(peer.call("action", operation("details", other)).get("player").getAsString()),
                "The agents' histories did not retain the distinct owner ids");
        var changes = owner.call("project", """
                {"op":"resume","area":{"from":[8,108,9],"to":[8,108,12]}}
                """);
        require(changes.get("protectedChanges").getAsInt() == 2,
                "The project did not isolate the two manual edits: " + changes);
        for (var author : changes.getAsJsonArray("changedBy")) {
            require(ownerId.equals(author.getAsString()), "The project reported the wrong author for a native edit");
        }
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(8, 108, 9)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(8, 108, 10)).is(Blocks.DIAMOND_BLOCK)
                    && level.getBlockState(new BlockPos(8, 108, 11)).is(Blocks.STONE_BRICKS),
                    "Native undo did not restore its own cell while preserving both players' other edits");
        });
        toolError(peer.raw("action", operation("undo", build)));
        String inverse = owner.call("action", operation("undo", build)).get("action").getAsString();
        await(context, owner, inverse, 1, 3);
        var details = owner.call("action", operation("details", inverse));
        Set<String> conflicts = new HashSet<>();
        for (var conflict : details.getAsJsonArray("conflicts")) {
            conflicts.add(conflict.getAsJsonObject().get("at").toString());
        }
        require(conflicts.equals(Set.of("[8,108,9]", "[8,108,10]", "[8,108,11]")),
                "Selective undo missed the manual edit, other player or restored material: " + details);
        require(details.getAsJsonArray("changes").get(0).getAsJsonObject().get("at").toString().equals("[8,108,12]"),
                "Selective undo restored the wrong block: " + details);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(8, 108, 9)).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(new BlockPos(8, 108, 10)).is(Blocks.DIAMOND_BLOCK)
                    && level.getBlockState(new BlockPos(8, 108, 11)).is(Blocks.STONE_BRICKS)
                    && level.getBlockState(new BlockPos(8, 108, 12)).isAir(),
                    "Selective undo did not preserve both clients' later edits");
        });
    }

    private static void lateObserver(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient peer) {
        moveObserver(server, 272.5);
        context.waitFor(client -> client.player.getX() > 260, 100);
        String label = "Private late observer test";
        String id = peer.call("build", """
                {"label":"%s","options":{"pace":1,"interval":45},
                 "parts":[{"from":[18,108,20],"to":[18,108,24],"block":"quartz_block"}]}
                """.formatted(label)).get("action").getAsString();
        try {
            awaitProgress(context, peer, id, 5);
            require(events(id).isEmpty(), "The distant second client received a display event: " + events(id));
            moveObserver(server, 15.5);
            context.waitFor(client -> preview(id) != null, 100);
            var visible = preview(id);
            requirePublic(visible, label);
            int processed = visible.get("processed").getAsInt();
            var cells = visible.getAsJsonArray("cells");
            require("running".equals(visible.get("phase").getAsString())
                    && processed > 0 && processed < 5 && visible.get("offset").getAsInt() == processed
                    && cells.size() == 5 - processed
                    && visible.getAsJsonArray("regions").size() > 0
                    && "[18,108,20]".equals(visible.get("from").toString())
                    && "[18,108,24]".equals(visible.get("to").toString()),
                    "Late observer did not receive full bounds and usable remaining geometry: " + visible);
            int state = Block.getId(Blocks.QUARTZ_BLOCK.defaultBlockState());
            for (int index = 0; index < cells.size(); index++) {
                var expected = "[18,108," + (20 + processed + index) + "," + state + "]";
                require(cells.get(index).toString().equals(expected),
                        "Late observer received the wrong preview cell: " + visible);
            }
            await(context, peer, id, 5, 0);
            context.waitFor(client -> completedDisplay(id) != null, 100);
            var terminal = completedDisplay(id);
            requirePublic(terminal, label);
            require(terminal.get("lastChanged").toString().equals("[18,108,24]"),
                    "The visible observer missed the final changed coordinate: " + terminal);
        } finally {
            moveObserver(server, 15.5);
        }
    }

    private static void observerVisibility(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient observer, StdioClient peer) {
        String name = context.computeOnClient(client -> client.player.getScoreboardName());
        String label = "Private observer boundary test";
        try {
            moveObserver(server, 272.5);
            context.waitFor(client -> client.player.getX() > 260, 100);
            String unseen = previewAt(peer, label, 25);
            finishObserved(context, observer, peer, unseen);
            require(events(unseen).isEmpty(), "A distant player received an unseen action: " + events(unseen));

            moveObserver(server, 15.5);
            String departed = previewAt(peer, label, 26);
            context.waitFor(client -> preview(departed) != null, 100);
            requirePublic(preview(departed), label);
            moveObserver(server, 272.5);
            awaitDismissal(context, departed);
            finishObserved(context, observer, peer, departed);
            requireNoUpdateAfterDismissal(departed);

            moveObserver(server, 15.5);
            String revoked = previewAt(peer, label, 27);
            context.waitFor(client -> preview(revoked) != null, 100);
            requirePublic(preview(revoked), label);
            server.runCommand("deop " + name);
            try {
                context.waitFor(client -> AxiomClient.serverConfig == null, 200);
                require(server
                        .computeOnServer(game -> !WorldSurvey.canRead(game.getPlayerList().getPlayerByName(name))),
                        "The deopped observer retained Axiom chunk privileges");
                awaitDismissal(context, revoked);
                finishObserved(context, observer, peer, revoked);
                requireNoUpdateAfterDismissal(revoked);
            } finally {
                server.runCommand("op " + name);
            }
            // The OP command completes before Axiom finishes its enable and restrictions packets.
            context.waitFor(client -> AxiomClient.serverConfig != null
                    && AxiomClient.hasPermission(AxiomPermission.CHUNK_REQUEST)
                    && AxiomClient.hasPermission(AxiomPermission.BUILD_SECTION), 200);
            require(server.computeOnServer(game -> NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                    "The observer did not regain Axiom build privileges");
        } finally {
            moveObserver(server, 15.5);
        }
    }

    private static String previewAt(StdioClient peer, String label, int z) {
        return peer.call("build", """
                {"label":"%s","preview":true,"parts":[{"from":[18,108,%d],"block":"quartz_block"}]}
                """.formatted(label, z)).get("action").getAsString();
    }

    private static void finishObserved(ClientGameTestContext context, StdioClient observer, StdioClient peer,
            String id) {
        peer.call("action", operation("start", id));
        await(context, peer, id, 1, 0);
        // This round trip uses the observer's same game connection as the display packets.
        observer.call("action", "{\"op\":\"list\"}");
        context.waitTicks(2);
    }

    private static void awaitDismissal(ClientGameTestContext context, String id) {
        context.waitFor(client -> events(id).stream().anyMatch(event -> event.has("dismiss")), 100);
    }

    private static void requireNoUpdateAfterDismissal(String id) {
        var received = events(id);
        int dismissed = received.size() - 1;
        var expected = new JsonObject();
        expected.addProperty("dismiss", id);
        require(dismissed > 0 && received.get(dismissed).equals(expected)
                && received.stream().filter(event -> event.has("dismiss")).count() == 1,
                "The observer received data after its preview was dismissed: " + received);
    }

    private static List<JsonObject> events(String id) {
        return DISPLAY_EVENTS.getOrDefault(id, List.of());
    }

    private static JsonObject preview(String id) {
        return events(id).stream().filter(event -> event.has("cells")).findFirst().orElse(null);
    }

    private static JsonObject completedDisplay(String id) {
        return events(id).stream()
                .filter(event -> event.has("phase") && event.get("phase").getAsString().equals("complete"))
                .findFirst().orElse(null);
    }

    private static void moveObserver(TestDedicatedServerContext server, double x) {
        server.runOnServer(game -> game.getPlayerList().getPlayers().stream()
                .filter(player -> !player.getScoreboardName().equals("AtelierPeer")).findFirst().orElseThrow()
                .teleportTo(x, 80, -1.5));
    }

    private static void permissionRevoked(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner) {
        String name = context.computeOnClient(client -> client.player.getScoreboardName());
        String id = UUID.randomUUID().toString();
        String request = """
                {"options":{"request":"%s","pace":1,"interval":100},
                 "parts":[{"from":[11,108,24],"to":[11,108,28],"block":"redstone_block"}]}
                """.formatted(id);
        owner.call("build", request);
        require(awaitProgress(context, owner, id, 5).get("changed").getAsInt() == 1,
                "Permission scenario should reach its first batch before revocation");
        server.runCommand("gamemode spectator " + name);
        try {
            context.waitTicks(3);
            require(server.computeOnServer(game -> NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                    "Spectating with Axiom privileges should not prevent building");
            require(awaitProgress(context, owner, id, 5, 2).get("changed").getAsInt() == 2,
                    "Switching to spectator interrupted the build");
            require(server.computeOnServer(game -> game.overworld().getBlockState(new BlockPos(11, 108, 25))
                    .is(Blocks.REDSTONE_BLOCK)), "Spectator batch was not written to the world");
            server.runCommand("deop " + name);
            context.waitTicks(4);
            require(server.computeOnServer(game -> !NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                    "The player still has build authorization after deop");
            for (int i = 0; i < 60; i++) {
                var status = owner.call("action", operation("status", id));
                if (status.get("phase").getAsString().equals("stopped")) {
                    require(status.get("changed").getAsInt() == 2 && status.get("unconfirmed").getAsInt() == 0
                            && status.get("reason").getAsString().contains("permission"),
                            "Revocation did not retain only the confirmed batches: " + status);
                    break;
                }
                require(i < 59, "Action did not stop after permission was revoked: " + status);
                context.waitTicks(2);
            }
            toolError(owner.raw("build", "{\"parts\":[{\"from\":[11,108,29],\"block\":\"redstone_block\"}]}"));
        } finally {
            server.runCommand("op " + name);
            server.runCommand("gamemode creative " + name);
            context.waitTicks(4);
        }
        require(server.computeOnServer(game -> NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                "The test player did not regain build authorization");
        var recovered = owner.call("build", request);
        require(recovered.get("phase").getAsString().equals("stopped") && recovered.get("changed").getAsInt() == 2,
                "Regaining permission resumed the revoked action: " + recovered);
        context.waitTicks(105);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(new BlockPos(11, 108, 24)).is(Blocks.REDSTONE_BLOCK),
                    "Permission revocation rolled back the confirmed write");
            for (var position : BlockBox.of(new BlockPos(11, 108, 26), new BlockPos(11, 108, 29))) {
                require(level.getBlockState(position).isAir(), "Write appeared after revocation at " + position);
            }
        });
    }

    private static void requirePublic(JsonObject preview, String label) {
        require("AtelierPeer".equals(preview.get("label").getAsString()) && !preview.toString().contains(label),
                "Observer leaked a private label: " + preview);
    }

    private static JsonObject toolError(JsonObject raw) {
        require(raw.has("isError") && raw.get("isError").getAsBoolean(), "Expected tool error: " + raw);
        return StdioClient.read(raw, 0);
    }

    private static String operation(String op, String id) {
        return "{\"op\":\"" + op + "\",\"action\":\"" + id + "\"}";
    }

    static JsonObject await(ClientGameTestContext context, StdioClient client, String id, int changed, int skipped) {
        for (int i = 0; i < 400; i++) {
            var status = client.call("action", operation("status", id));
            String phase = status.get("phase").getAsString();
            if (phase.equals("complete") || phase.equals("conflict")) {
                require(status.get("changed").getAsInt() == changed && status.get("skipped").getAsInt() == skipped
                        && status.get("unconfirmed").getAsInt() == 0,
                        "Unexpected peer result: " + status);
                return status;
            }
            require(!phase.equals("stopped"), "Peer edit stopped unexpectedly: " + status);
            context.waitTicks(2);
        }
        throw new AssertionError("Peer edit timed out: " + id);
    }

    static JsonObject awaitProgress(ClientGameTestContext context, StdioClient client, String id, int total) {
        return awaitProgress(context, client, id, total, 1);
    }

    private static JsonObject awaitProgress(ClientGameTestContext context, StdioClient client, String id, int total,
            int minimum) {
        for (int i = 0; i < 80; i++) {
            var status = client.call("action", operation("status", id));
            String phase = status.get("phase").getAsString();
            int changed = status.get("changed").getAsInt();
            require(phase.equals("queued") || phase.equals("running"), "Action left its active phase: " + status);
            if (changed >= minimum && changed < total)
                return status;
            context.waitTicks(2);
        }
        throw new AssertionError("No partial peer edit found: " + id);
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
