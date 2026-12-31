package me.bluefunny.atelier.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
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

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.SelectionSyncChecks;
import me.bluefunny.atelier.client.ui.LayoutChecks;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.PeerBlueprintChecks;
import me.bluefunny.atelier.server.PeerNoteChecks;
import me.bluefunny.atelier.server.ScratchLeaseTest;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class PeerTest {
    static final String LOST_LABEL = "Private draft";
    public static final String TAIL_LABEL = "Peer stopped tail";
    private static final BlockBox TAIL_AREA = PeerClient.TAIL;
    private static final BlockPos TAIL_MARKER = new BlockPos(6, 112, 36);
    private static final Logger LOGGER = LoggerFactory.getLogger(PeerTest.class);
    private static final Set<String> DISPLAY_EVENTS = ConcurrentHashMap.newKeySet();
    private static final List<JsonObject> NEARBY = new CopyOnWriteArrayList<>();
    private static TailHold tailHold;
    private static Promotion promotion;

    static {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            var decision = promotion;
            if (decision == null) {
                return;
            }

            var session = AtelierClient.session();
            var prompt = session.team().question();
            if (prompt != null) {
                var target = session.anchors().find(decision.region());
                require(prompt.approval() && !prompt.nativeRequest() && prompt.selectionPolicyChange()
                        && prompt.region() == decision.region() && target != null && !session.anchors().adopted(target),
                        "Expected a separate adoption decision for the unadopted selection");
                promotion = null;
                prompt.answer(decision.choice());
            }
        });
    }

    private record Promotion(int region, int choice) {
    }

    private PeerTest() {
    }

    public static void observe(JsonObject event) {
        if (Boolean.getBoolean("atelier.test.peer")) {
            if (event.has("effects") && !event.has("personal")) {
                NEARBY.add(event.deepCopy());
            }

            var id = event.has("dismiss") ? event.get("dismiss") : event.get("action");
            if (id != null) {
                DISPLAY_EVENTS.add(id.getAsString());
            }
        }
    }

    public static boolean holdNativeTail(UUID player, List<NativeBatch.Change> changes, Runnable confirm) {
        var hold = tailHold;
        if (hold == null || !hold.player.equals(player)) {
            return false;
        }
        require(hold.confirm == null, "A second native callback reached the held tail batch");
        // Native writes can cross rows and arrive out of order. Observe the actual callbacks
        // independently of the action ledger, then compare every coordinate to the live world.
        require(!changes.isEmpty() && changes.size() <= 10, "Native batch exceeded the requested pace");
        for (var change : changes) {
            require(TAIL_AREA.contains(change.pos()) && hold.cells.add(change.pos()),
                    "Invalid or repeated native tail cell: " + change.pos());
        }
        if (!hold.cells.contains(TAIL_MARKER)) {
            return false;
        }
        require(hold.cells.size() > changes.size() && hold.cells.size() < 100,
                "Expected confirmed, pending and unscheduled cells at the stop");
        hold.slice = new TailSlice(Set.copyOf(hold.cells), changes.size());
        hold.confirm = confirm;
        return true;
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient owner, int port) {
        try (var process = PeerClient.launch(context, port)) {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (server.computeOnServer(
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

            while (!Files.isRegularFile(process.descriptor()) || !server.computeOnServer(game -> NativeBatch.canBuild(
                    game.getPlayerList().getPlayerByName("AtelierPeer")))) {
                require(process.isAlive(), "Peer exited during authorization. See peer/client-*/peer.log");
                require(System.nanoTime() < deadline, "Second player could not use Axiom");
                context.waitTicks(2);
            }

            LOGGER.info("Atelier peer joined with a separate local MCP bridge");
            process.checkOutlines(server);
            LOGGER.info(
                    "Atelier peer outlines passed: live drawing, independent visibility, DENY privacy and deletion");
            var administratorId = context.computeOnClient(client -> client.player.getUUID());
            server.runOnServer(game -> {
                var players = game.getPlayerList();
                ScratchLeaseTest.administratorFreeze(players.getPlayerByName("AtelierPeer"),
                        players.getPlayer(administratorId));
            });
            LOGGER.info("Remote freeze, access revocation, owner denial and administrator recovery passed");
            DISPLAY_EVENTS.clear();
            NEARBY.clear();
            var lamps = new JsonObject();
            lamps.addProperty("label", LOST_LABEL);
            lamps.add("options", JsonParser.parseString("{\"pace\":1,\"depends\":[[18,108,0]]}"));
            lamps.add("parts", JsonParser.parseString("""
                    [{"from":[18,108,1],"to":[18,108,16],"block":"sea_lantern"}]
                    """));
            int previousCount;
            String request;
            try (var peer = new StdioClient(context, process.descriptor())) {
                checkPickerTargets(context, server, owner, administratorId);
                sharedPermissions(context, server, owner, peer, process);
                sharedClaims(context, owner, peer);
                previousCount = peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt();
                claim(peer, PeerClient.ANCHOR);
                var site = peer.call("survey", """
                        {"from":[18,108,0],"to":[18,108,16]}
                        """);
                require(site.getAsJsonObject("volume").get("unknown").getAsInt() == 0,
                        "Peer could not read the site before submitting: " + site);
                DesignTest.claimArea(context, owner, new BlockPos(12, 108, 1), new BlockPos(12, 108, 16));
                var fountain = owner.call("build", """
                        {"options":{"pace":1},"parts":[{"from":[12,108,1],"to":[12,108,16],"block":"prismarine"}]}
                        """).get("action").getAsString();
                DesignTest.approve(context, owner);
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
                require(!DISPLAY_EVENTS.contains(request), "Observer saw an unapproved draft");
                lamps.getAsJsonObject("options").addProperty("request", request);

                var retry = peer.call("build", lamps.toString());
                require(request.equals(retry.get("action").getAsString())
                        && "preview".equals(retry.get("phase").getAsString()),
                        "Draft recovery changed its ID: " + retry);
                commitPeer(peer);
                require(owner.raw("action", operation("details", request)).has("isError"),
                        "Observer could read the other player's action");
                require(peer.raw("action", operation("stop", fountain)).has("isError"),
                        "Peer could control a different player's action");
                await(context, owner, fountain, 16, 0);
                HistoryProbe.awaitVerified(context);
                // Closing the MCP host cancels genuinely pending work. Here the world has already settled.
                context.waitFor(client -> client.level.getBlockState(new BlockPos(18, 108, 16)).is(Blocks.SEA_LANTERN),
                        200);
                context.waitTicks(3);
            }

            try (var peer = new StdioClient(context, process.descriptor())) {
                process.resumeIfPaused(peer);
                ScratchTest.diskReview(context, server, peer);
                checkRecoveredReceipt(context, server, owner, peer, request, lamps);
                require(peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt() == previousCount + 1,
                        "The peer's action was counted twice");
                String draft = """
                        {"parts":[{"from":[15,108,3],"to":[16,108,3],"block":"copper_block"}]}
                        """;
                claim(peer, PeerClient.RACE);
                peer.call("build", draft);
                var selection = context.computeOnClient(c -> {
                    var anchors = AtelierClient.session().anchors();
                    anchors.add(PeerClient.RACE);
                    return anchors.lastId();
                });
                require(owner.raw("action", claimArgs(selection)).toString().contains("overlap"),
                        "A second AI acquired an active peer site");
                SiteAuditTest.manualEdit(context, PeerClient.RACE, Blocks.EMERALD_BLOCK);
                var stale = toolError(peer.raw("action", "{\"op\":\"present\"}"));
                require(stale.toString().contains("world_changed"),
                        "Unreviewed human edit did not block the draft: " + stale);
                server.runOnServer(game -> require(game.overworld().getBlockState(PeerClient.RACE.east()).isAir(),
                        "A stale submission partially wrote its neighbor"));
                peer.reread(PeerClient.RACE, PeerClient.RACE.east());
                var revised = peer.call("build", """
                        {"parts":[{"from":[15,108,3],"block":"emerald_block"},
                                  {"from":[16,108,3],"block":"copper_block"}]}
                        """);
                commitPeer(peer);
                await(context, peer, revised.get("action").getAsString(), 1, 0);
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
                lateObserver(context, server, peer);
                PeerPlayerScenario.run(context, server, owner, peer);
                namedProtectionOwnership(context, server, peer, process);
                LOGGER.info("Atelier peer verified named protection and manual edits");
                permissionRevoked(context, server, owner);
                observerVisibility(context, server, peer);
                LOGGER.info("Atelier peer verified disjoint writes, lost receipt recovery, stale read, conflicts,"
                        + " native undo, observer privacy, independent editing and permission revocation");
            }

            stoppedTail(context, server, process);
            var saved = context.computeOnClient(c -> SelectionSyncChecks.prepare()
                    .thenCompose(ignored -> SelectionSyncChecks.checkConflictingSnapshot(c.player.getUUID()))
                    .thenCompose(ignored -> SelectionSyncChecks.queryUnconfirmed(c.player.getUUID())));
            context.waitFor(c -> saved.isDone(), 240);
            saved.join();
            server.runOnServer(game -> SelectionRestrictionChecks.check(
                    game.getPlayerList().getPlayerByName("AtelierPeer"), true));
            LOGGER.info("Atelier peer verified reversed selection after a lost save acknowledgement");
        } finally {
            DISPLAY_EVENTS.clear();
            NEARBY.clear();
        }
    }

    private static void checkPickerTargets(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, UUID visitorId) {
        var home = context.computeOnClient(client -> client.level);
        var connection = context.computeOnClient(client -> client.getConnection());
        var session = AtelierClient.session();
        var draft = owner.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}");
        String lease = Values.required(draft, "lease");
        try {
            require("ready".equals(Values.required(draft, "state")), "Picker draft was not ready: " + draft);
            var visit = new JsonObject();
            visit.addProperty("op", "visitDraft");
            visit.addProperty("lease", lease);
            context.runOnClient(client -> AtelierClient.scratch(visit));
            context.waitFor(client -> client.level != null && ScratchSpace.isScratch(client.level.dimension())
                    && client.player != null && client.player.isSpectator() && client.screen == null
                    && client.getConnection() == connection && AtelierClient.workLevel() == home
                    && session.connected(), 180);
            String peerName = server.computeOnServer(game -> {
                var players = game.getPlayerList();
                var visitor = players.getPlayer(visitorId);
                var peer = players.getPlayerByName("AtelierPeer");
                require(visitor != null && visitor.isSpectator() && ScratchSpace.temporary(visitor.level())
                        && AtelierPermission.SELECTION_MANAGE.allowed(visitor)
                        && AtelierPermission.SCRATCH_MANAGE.allowed(visitor),
                        "Expected a visitor with selection and draft management access");
                require(peer != null && peer != visitor && !peer.hasDisconnected(), "Expected the live peer");
                return peer.getGameProfile().getName();
            });
            LayoutChecks.checkPlayerPicker(context, peerName);
        } finally {
            var back = new JsonObject();
            back.addProperty("op", "back");
            context.runOnClient(client -> AtelierClient.scratch(back));
            context.waitFor(client -> client.level != null && client.level.dimension().equals(home.dimension())
                    && client.player != null && client.player.isCreative() && client.getConnection() == connection
                    && AtelierClient.workLevel() == client.level && session.connected(), 180);
            owner.call("scratch", "{\"op\":\"release\",\"lease\":\"" + lease + "\"}");
        }
        LOGGER.info("Atelier picker targets verified with online peer");
    }

    static int region(JsonArray points, BlockPos origin) {
        for (var point : points) {
            var entry = point.getAsJsonObject();
            if (Values.point(origin).equals(entry.get("from"))) {
                return entry.get("id").getAsInt();
            }
        }

        return 0;
    }

    static String claimArgs(int id) {
        if (id < 1) {
            throw new AssertionError("Missing selection");
        }
        return "{\"op\":\"claim\",\"regions\":[" + id + "]}";
    }

    static int claim(StdioClient peer, BlockPos start) {
        int id = region(peer.call("context", "{}").getAsJsonArray("points"), start);
        require(id > 0, "Peer selection missing at " + start);
        peer.call("action", claimArgs(id));
        return id;
    }

    static void commitPeer(StdioClient peer) {
        var receipt = peer.call("action", "{\"op\":\"present\"}");
        require(Values.flag(receipt, "started", false) && !receipt.has("awaitingPlayer"),
                "Automatic approval prompted the peer: " + receipt);
    }

    private static void sharedClaims(ClientGameTestContext context, StdioClient owner, StdioClient peer) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var area = context.computeOnClient(c -> {
            anchors.add(PeerClient.ANCHOR.west());
            anchors.extend(PeerClient.ANCHOR);
            return anchors.managed().getLast();
        });
        context.waitFor(c -> session.link().idle(), 80);
        int remote = region(peer.call("context", "{}").getAsJsonArray("points"), PeerClient.ANCHOR);
        String claim = "{\"op\":\"claim\",\"regions\":[%d]}";
        String finish = "{\"op\":\"finish\"}";
        owner.call("action", claim.formatted(area.id()));
        var denied = peer.raw("action", claim.formatted(remote));
        require(denied.has("isError") && denied.toString().contains("overlap"),
                "Overlapping peer claim succeeded: " + denied);

        var rejected = toolError(peer.raw("build", "{\"parts\":[{\"from\":[18,108,1],\"block\":\"gold_block\"}]}"));
        require(rejected.toString().contains("reserved"), "Peer bypassed the reservation: " + rejected);
        peer.call("action", finish);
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

    private static void sharedPermissions(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, StdioClient peer, PeerClient process) {
        aiSelectionScope(context, server, owner, peer, process);
        var session = AtelierClient.session();
        var anchors = session.anchors();
        String region = "{\"from\":[18,108,1],\"to\":[18,108,1]}";
        String plan = "{\"parts\":[{\"from\":[18,108,1],\"block\":\"gold_block\"}]}";
        context.runOnClient(c -> {
            anchors.add(PeerClient.ANCHOR);
            anchors.permission(anchors.managed().getLast(), Anchors.Permission.READ);
        });

        HistoryProbe.awaitSite(context, true);
        peer.call("survey", region);
        claim(peer, PeerClient.ANCHOR);
        var rejected = peer.call("build", plan);
        var external = toolError(peer.raw("action", "{\"op\":\"present\"}"));
        require(external.toString().contains("read-only"), "Other AI could confirm read-only draft: " + external);
        process.discardRejected(peer, rejected.get("action").getAsString());
        owner.call("action", claimArgs(context.computeOnClient(c -> anchors.lastId())));
        owner.call("build", plan);
        var local = toolError(owner.raw("action", "{\"op\":\"present\"}"));
        require(local.toString().contains("read-only"), "Own AI could confirm read-only draft: " + local);
        context.runOnClient(c -> session.design().discard());
        context.waitFor(c -> !anchors.hasLocks() && session.link().idle(), 100);
        context.runOnClient(c -> require(c.level.isEmptyBlock(PeerClient.ANCHOR), "Read-only draft touched the world"));
        context.runOnClient(c -> anchors.permission(anchors.managed().getLast(),
                Anchors.Permission.DENY));
        HistoryProbe.awaitSite(context, true);
        context.waitTicks(8);
        require(peer.raw("survey", region).toString().contains("Private"), "Peer read private region");

        var capture = peer.raw("capture", region);
        require(Values.flag(capture, "isError", false) && capture.toString().contains("Private"),
                "Expected capture blocked on private area: "
                        + capture.toString().substring(0, Math.min(capture.toString().length(), 200)));
        var visible = peer.call("context", "{}").getAsJsonArray("points");
        require(region(visible, PeerClient.ANCHOR) == 0 && visible.size() == PeerClient.AREAS.size() - 1,
                "Unexpected private region visibility " + visible);
        context.runOnClient(c -> anchors.remove(anchors.managed().size() - 1));
        HistoryProbe.awaitSite(context, true);
        context.waitTicks(8);
        require(region(peer.call("context", "{}").getAsJsonArray("points"), PeerClient.ANCHOR) > 0,
                "Stale peer mask after removal");
        LOGGER.info("Atelier peer shared read-only and private region checks passed");
    }

    private static void aiSelectionScope(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, StdioClient peer, PeerClient process) {
        // The peer already has a selection here, but its later stamp uses only even Z coordinates.
        var at = PeerClient.STAMP.south();
        var bounds = BlockBox.of(at);
        String area = Values.box(bounds).toString();
        String plan = "{\"parts\":[{\"from\":" + Values.point(at) + ",\"block\":\"%s\"}]}";
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var mark = Values.box(bounds);
        mark.addProperty("name", "AI permission boundary");
        server.runOnServer(game -> require(game.overworld().isEmptyBlock(at), "AI selection fixture must be empty"));
        var created = owner.call("mark", mark.toString());
        int id = created.get("id").getAsInt();
        try {
            require("AI".equals(Values.text(created, "creator", "")) && Values.flag(created, "readOnly", false)
                    && bounds.equals(Values.box(created)), "AI selection did not start read-only: " + created);
            requireMaterial(owner, bounds, "air");
            owner.call("action", claimArgs(id));
            owner.call("build", plan.formatted("gold_block"));
            var ownReadOnly = toolError(owner.raw("action", "{\"op\":\"present\"}"));
            require(ownReadOnly.toString().contains("read-only"), "Author bypassed AI read-only: " + ownReadOnly);
            context.runOnClient(c -> session.design().discard());
            context.waitFor(c -> !anchors.locked(anchors.find(id)) && session.link().idle(), 100);

            decidePromotion(context, owner, id, false);
            require(region(peer.call("context", "{}").getAsJsonArray("points"), PeerClient.STAMP) > 0,
                    "Peer lost its selection before adoption");
            writePeerCell(context, peer, plan.formatted("gold_block"));

            context.runOnClient(c -> anchors.permission(anchors.find(id), Anchors.Permission.DENY));
            HistoryProbe.awaitSite(context, true);
            requirePrivate(owner, "survey", area);
            requireMaterial(peer, bounds, "gold_block");
            writePeerCell(context, peer, plan.formatted("diamond_block"));

            context.runOnClient(c -> anchors.permission(anchors.find(id), Anchors.Permission.READ));
            HistoryProbe.awaitSite(context, true);
            decidePromotion(context, owner, id, true);
            requireMaterial(peer, bounds, "diamond_block");
            int peerId = claim(peer, PeerClient.STAMP);
            var draft = peer.call("build", plan.formatted("gold_block"));
            var adoptedReadOnly = toolError(peer.raw("action", "{\"op\":\"present\"}"));
            require(adoptedReadOnly.toString().contains("read-only"),
                    "Peer bypassed adopted read-only: " + adoptedReadOnly);
            process.discardRejected(peer, draft.get("action").getAsString());
            peer.call("action", "{\"op\":\"finish\"}");
            process.resumeIfPaused(peer);

            context.runOnClient(c -> anchors.permission(anchors.find(id), Anchors.Permission.DENY));
            HistoryProbe.awaitSite(context, true);
            awaitPeerSelection(context, peer, 0);
            requirePrivate(peer, "survey", area);
            requirePrivate(peer, "capture", area);
            requirePrivate(peer, "build", plan.formatted("gold_block"));
            requireMaterial(peer, BlockBox.of(PeerClient.STAMP), "air");

            context.runOnClient(c -> anchors.remove(anchors.managed().indexOf(anchors.find(id))));
            HistoryProbe.awaitSite(context, true);
            awaitPeerSelection(context, peer, peerId);
            requireMaterial(peer, bounds, "diamond_block");
            writePeerCell(context, peer, plan.formatted("air"));
            requireMaterial(peer, bounds, "air");
        } finally {
            context.runOnClient(c -> {
                var selection = anchors.find(id);
                if (selection != null) {
                    session.design().discard();
                    anchors.remove(anchors.managed().indexOf(selection));
                }
            });
            server.runOnServer(game -> {
                var level = game.overworld();
                if (!level.isEmptyBlock(at)) {
                    level.setBlock(at, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            });
        }
        LOGGER.info("Atelier peer AI selection scope, adoption and release passed");
    }

    private static void decidePromotion(ClientGameTestContext context, StdioClient owner, int id, boolean approve) {
        var session = AtelierClient.session();
        context.runOnClient(c -> {
            require(promotion == null && session.team().question() == null, "Unexpected pending owner decision");
            promotion = new Promotion(id, approve ? 0 : 1);
        });
        try {
            var answer = owner.call("team", "{\"op\":\"promote\",\"region\":" + id + "}");
            context.runOnClient(c -> require(promotion == null && answer.has("adopted")
                    && answer.get("adopted").getAsBoolean() == approve
                    && session.anchors().adopted(session.anchors().find(id)) == approve,
                    "Adoption did not follow the owner's decision: " + answer));
        } finally {
            context.runOnClient(c -> promotion = null);
        }
    }

    private static void requireMaterial(StdioClient client, BlockBox bounds, String block) {
        var args = Values.box(bounds);
        args.addProperty("mode", "match");
        args.addProperty("block", block);
        args.add("options", JsonParser.parseString("{\"source\":\"world\"}"));
        var survey = client.call("survey", args.toString());
        require(survey.get("matched").getAsInt() == 1, "Expected one readable " + block + " cell: " + survey);
    }

    private static void requirePrivate(StdioClient client, String tool, String args) {
        var error = toolError(client.raw(tool, args));
        require(error.toString().contains("Private"), tool + " did not enforce the private selection: " + error);
    }

    private static void writePeerCell(ClientGameTestContext context, StdioClient peer, String plan) {
        claim(peer, PeerClient.STAMP);
        writeClaimedCell(context, peer, plan);
    }

    private static String writeClaimedCell(ClientGameTestContext context, StdioClient peer, String plan) {
        var previous = peer.call("context", "{}").getAsJsonObject("lastVerification");
        String action = peer.call("build", plan).get("action").getAsString();
        commitPeer(peer);
        await(context, peer, action, 1, 0);
        for (int tick = 0; tick < 120; tick += 2) {
            var readback = peer.call("context", "{}").getAsJsonObject("lastVerification");
            if (readback != null && !readback.equals(previous)) {
                require(Values.flag(readback, "verified", false) && !Values.flag(readback, "interrupted", false)
                        && readback.get("remaining").getAsInt() == 0, "Peer cell readback failed: " + readback);
                peer.call("action", "{\"op\":\"finish\"}");
                return action;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Peer cell readback did not finish: " + action);
    }

    private static void awaitPeerSelection(ClientGameTestContext context, StdioClient peer, int expected) {
        for (int tick = 0; tick < 80; tick += 2) {
            var raw = peer.raw("context", "{}");
            var reply = StdioClient.read(raw, 0);
            if (Values.flag(raw, "isError", false)) {
                // A mask broadcast can invalidate an in-flight read. Never accept stale context or retry a write.
                require(Values.text(reply, "error", "").startsWith("Selection access changed after dispatch.")
                        && !reply.has("points"), "Unexpected peer visibility failure: " + reply);
            } else if (region(reply.getAsJsonArray("points"), PeerClient.STAMP) == expected) {
                return;
            }
            context.waitTicks(2);
        }
        throw new AssertionError("Peer's private selection visibility did not settle: " + expected);
    }

    private static void namedProtectionOwnership(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient peer, PeerClient process) {
        var handEdit = PeerClient.PROTECTION;
        var neighbor = handEdit.east();
        var area = Values.box(BlockBox.of(handEdit, neighbor));
        server.runOnServer(game -> require(game.overworld().getBlockState(handEdit).isAir()
                && game.overworld().getBlockState(neighbor).isAir(), "Named protection fixture must be empty"));
        String author = context.computeOnClient(client -> client.player.getUUID().toString());
        int region = claim(peer, handEdit);
        process.approveProtectionChange();
        var protection = peer.call("project", """
                {"op":"put","kind":"protect","name":"unsurveyed","area":%s}
                """.formatted(area));
        require(area.equals(protection.get("area")),
                "Peer did not register the intended protection: " + protection);
        SiteAuditTest.manualEdit(context, handEdit, Blocks.GOLD_BLOCK);
        process.approveProtectionChange();
        var removed = peer.call("project", """
                {"op":"remove","kind":"protect","name":"unsurveyed","region":%d}
                """.formatted(region));
        require(removed.get("removed").getAsBoolean(), "Peer did not remove the named protection: " + removed);

        var report = peer.call("project", """
                {"op":"resume","area":%s}
                """.formatted(area));
        require(report.has("playerChanges") && report.get("playerChanges").getAsInt() == 1
                && Values.point(handEdit).equals(report.getAsJsonArray("changedPositions").get(0))
                && author.equals(report.getAsJsonArray("changedBy").get(0).getAsString())
                && "minecraft:gold_block".equals(report.getAsJsonArray("changedStates").get(0).getAsString()),
                "Removing the peer's unsurveyed protection lost the other player's edit or author: " + report);

        var part = area.deepCopy();
        part.addProperty("block", "diamond_block");
        String both = "{\"parts\":[" + part + "]}";
        peer.expectChanged(both, handEdit);
        peer.reread(handEdit, handEdit);
        var receipt = peer.call("build", both);
        commitPeer(peer);
        await(context, peer, receipt.get("action").getAsString(), 2, 0);
        server.runOnServer(game -> require(game.overworld().getBlockState(handEdit).is(Blocks.DIAMOND_BLOCK)
                && game.overworld().getBlockState(neighbor).is(Blocks.DIAMOND_BLOCK),
                "Peer could not revise both targets after reading the hand edit"));
    }

    private static void stoppedTail(ClientGameTestContext context, TestDedicatedServerContext server,
            PeerClient process) {
        Path descriptor = process.descriptor();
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
        TailSlice slice;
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
                process.resumeIfPaused(peer);
                claim(peer, TAIL_AREA.min());
                var accepted = peer.call("build", order.toString());
                commitPeer(peer);
                require(id.equals(accepted.get("action").getAsString()) && accepted.get("planned").getAsInt() == 100,
                        "The paced tail fixture did not plan 100 cells: " + accepted);
                slice = awaitNativeTailHold(context, server);
                assertTailBlocks(server, slice, null);

                var running = peer.call("action", operation("status", id));
                requireTailStatus(running, "running", slice.confirmed(), slice.pending());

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
                requireTailStatus(peer.call("action", operation("status", id)), "stopping", slice.confirmed(),
                        slice.pending());
                awaitReportedTail(context, peer, id, "unconfirmed", "stopping", slice.confirmed(), slice.pending());
                assertTailBlocks(server, slice, null);
                releaseNativeTail(server);
                var settled = awaitTailStop(context, peer, id, slice);
                awaitReportedTail(context, peer, id, "confirmed", "stopped", slice.written(), 0);
                var recorded = peer.call("action", operation("details", id));
                assertTailHistory(settled, recorded, slice);
                assertTailBlocks(server, slice, null);

                var handEdit = TAIL_MARKER;
                SiteAuditTest.manualEdit(context, handEdit, Blocks.GOLD_BLOCK);
                var report = peer.call("project", """
                        {"op":"resume","area":{"from":[6,112,34],"to":[15,112,43]}}
                        """);
                String author = context.computeOnClient(client -> client.player.getUUID().toString());
                require(report.get("playerChanges").getAsInt() == 1
                        && Values.point(report.getAsJsonArray("changedPositions").get(0), "at").equals(handEdit)
                        && "minecraft:gold_block".equals(report.getAsJsonArray("changedStates").get(0).getAsString())
                        && author.equals(report.getAsJsonArray("changedBy").get(0).getAsString()),
                        "The later native edit was not listed separately from the action history: " + report);

                process.resumeIfPaused(peer);
                claim(peer, TAIL_AREA.min());
                var retry = peer.call("build", order.toString());
                require(id.equals(retry.get("action").getAsString()), "Retry returned a different action: " + retry);
                requireTailStatus(retry, "stopped", slice.written(), 0);
                require(recorded.equals(peer.call("action", operation("details", id)))
                        && settled.equals(peer.call("action", operation("status", id)))
                        && peer.call("action", "{\"op\":\"list\"}").get("total").getAsInt() == previousCount + 1,
                        "Reconnecting or retrying rewrote the original action history");
                context.waitTicks(15);
                assertTailBlocks(server, slice, handEdit);
            }
        } finally {
            releaseNativeTail(server);
        }

        LOGGER.info("Atelier peer stopped a 100-cell job with {} confirmed and {} pending native results;"
                + " a fresh MCP host recovered {} edits and left the later manual change intact",
                slice.confirmed(), slice.pending(), slice.written());
    }

    private record TailSlice(Set<BlockPos> cells, int pending) {
        int confirmed() {
            return written() - pending;
        }

        int written() {
            return cells.size();
        }
    }

    private static TailSlice awaitNativeTailHold(ClientGameTestContext context, TestDedicatedServerContext server) {
        for (int tries = 0; tries < 100; tries++) {
            var slice = server.computeOnServer(game -> tailHold.slice);
            if (slice != null) {
                return slice;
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

    private static JsonObject awaitTailStop(ClientGameTestContext context, StdioClient peer, String id,
            TailSlice slice) {
        for (int tries = 0; tries < 80; tries++) {
            var status = peer.call("action", operation("status", id));
            if ("stopped".equals(status.get("phase").getAsString())) {
                requireTailStatus(status, "stopped", slice.written(), 0);
                return status;
            }

            requireTailStatus(status, "stopping", slice.confirmed(), slice.pending());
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

    private static void assertTailBlocks(TestDedicatedServerContext server, TailSlice slice, BlockPos handEdit) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : TAIL_AREA) {
                var expected = pos.equals(handEdit)
                        ? Blocks.GOLD_BLOCK
                        : slice.cells().contains(pos) ? Blocks.QUARTZ_BLOCK : Blocks.AIR;
                require(level.getBlockState(pos).is(expected), "Unexpected stopped-tail block at " + pos);
            }
        });
    }

    private static void assertTailHistory(JsonObject status, JsonObject details, TailSlice slice) {
        requireTailStatus(details, "stopped", slice.written(), 0);
        var history = details.getAsJsonArray("changes");
        var actual = new HashSet<BlockPos>();
        for (var cell : history) {
            var change = cell.getAsJsonObject();
            require(actual.add(Values.point(change.get("at"), "at"))
                    && "minecraft:air".equals(change.get("from").getAsString())
                    && "minecraft:quartz_block".equals(change.get("to").getAsString()),
                    "Missing or repeated state transition in the native receipt: " + change);
        }

        require(actual.equals(slice.cells()), "Action history differs from the native changes: " + actual);
        require(actual.size() == slice.written() && !details.has("nextOffset")
                && status.get("lastChanged").equals(history.get(slice.written() - 1).getAsJsonObject().get("at")),
                "The summary did not match the last confirmed world edit: " + status);
    }

    private static final class TailHold {
        private final UUID player;
        private final Set<BlockPos> cells = new HashSet<>();
        private TailSlice slice;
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
        var dependency = PeerClient.ANCHOR.north();
        DesignTest.claimArea(context, owner, dependency, dependency);
        var reference = owner.call("build", """
                {"parts":[{"from":[18,108,0],"block":"gold_block"}]}
                """).get("action").getAsString();
        DesignTest.approve(context, owner);
        await(context, owner, reference, 1, 0);
        HistoryProbe.awaitVerified(context);
        claim(peer, PeerClient.ANCHOR);
        var newNumber = lamps.deepCopy();
        newNumber.getAsJsonArray("parts").get(0).getAsJsonObject().addProperty("block", "glowstone");
        String wrongId = UUID.randomUUID().toString();
        newNumber.getAsJsonObject("options").addProperty("request", wrongId);
        var stale = toolError(peer.raw("build", newNumber.toString()));
        require("world_changed".equals(stale.get("code").getAsString()),
                "A new request used an obsolete dependency: " + stale);
        toolError(peer.raw("action", operation("status", wrongId)));

        require(confirmed.equals(peer.call("build", lamps.toString())),
                "A same-id retry should return the original receipt even when the dependency changed");
        peer.call("action", "{\"op\":\"finish\"}");
        require(details.equals(peer.call("action", operation("details", request))),
                "Retry changed the original world history");
        server.runOnServer(
                game -> require(game.overworld().getBlockState(new BlockPos(18, 108, 0)).is(Blocks.GOLD_BLOCK),
                        "An unverified retry changed another player's reference block"));
    }

    private static void selectiveUndo(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner, StdioClient peer) {
        DesignTest.claimArea(context, owner, new BlockPos(8, 108, 9), new BlockPos(8, 108, 12));
        var build = owner.call("build", """
                {"parts":[{"from":[8,108,9],"to":[8,108,12],"block":"stone_bricks"}]}
                """).get("action").getAsString();
        DesignTest.approve(context, owner);
        await(context, owner, build, 4, 0);
        HistoryProbe.awaitVerified(context);
        context.waitFor(c -> !AtelierClient.session().anchors().hasLocks(), 120);
        claim(peer, PeerClient.LATER_EDIT);
        peer.reread(PeerClient.LATER_EDIT, PeerClient.LATER_EDIT);
        // Action completion precedes peer verification and release of the overlapping reservation.
        var other = writeClaimedCell(context, peer, """
                {"parts":[{"from":[8,108,10],"block":"diamond_block"}]}
                """);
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
        require(changes.get("playerChanges").getAsInt() == 2,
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
        require(peer.rejectedAction(operation("undo", build)).has("isError"), "Peer could undo owner edits");
        var response = HistoryProbe.playerAction(context, operation("undo", build));
        require(response.has("action") && !response.has("error"), "Owner undo rejected: " + response);
        String inverse = response.get("action").getAsString();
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

    private static Set<Integer> observedRow() {
        var seen = new HashSet<Integer>();
        for (var event : NEARBY) {
            require(event.size() == 1, "Another player's action metadata leaked: " + event);
            for (var sample : event.getAsJsonArray("effects")) {
                var point = sample.getAsJsonArray();
                if (point.get(0).getAsInt() != 18 || point.get(1).getAsInt() != 108 || point.get(2).getAsInt() < 20) {
                    continue;
                }

                require(point.size() == 5
                        && point.get(3).getAsInt() == Block.getId(Blocks.QUARTZ_BLOCK.defaultBlockState())
                        && !point.get(4).getAsBoolean(), "Wrong nearby placement sample: " + point);
                require(seen.add(point.get(2).getAsInt()), "Replayed an old placement sample");
            }
        }

        return seen;
    }

    private static void lateObserver(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient peer) {
        NEARBY.clear();
        moveObserver(server, 272.5);
        context.waitFor(client -> client.player.getX() > 260, 100);
        claim(peer, PeerClient.EFFECTS);
        String id = peer.call("build", """
                {"label":"Private late observer test","options":{"pace":1,"interval":45},
                 "parts":[{"from":[18,108,20],"to":[18,108,24],"block":"quartz_block"}]}
                """).get("action").getAsString();
        try {
            commitPeer(peer);
            awaitProgress(context, peer, id, 5);
            context.waitTicks(3);
            require(!DISPLAY_EVENTS.contains(id) && observedRow().isEmpty(), "Distant player saw a private phase");
            // The snake order changes with section parity. Capture the actual boundary on the
            // server thread, not a presumed start or end coordinate.
            var expected = server.computeOnServer(game -> {
                var remaining = new HashSet<Integer>();
                for (int z = 20; z <= 24; z++) {
                    if (game.overworld().getBlockState(new BlockPos(18, 108, z)).isAir()) {
                        remaining.add(z);
                    }
                }
                require(!remaining.isEmpty() && remaining.size() < 5, "Expected a partially completed row");
                game.getPlayerList().getPlayers().stream()
                        .filter(p -> !p.getScoreboardName().equals("AtelierPeer")).findFirst().orElseThrow()
                        .teleportTo(15.5, 80, -1.5);
                return remaining;
            });
            context.waitFor(client -> client.player.getX() < 20 && !observedRow().isEmpty(), 160);
            var first = observedRow();
            server.runOnServer(game -> {
                for (var z : first) {
                    require(game.overworld().getBlockState(new BlockPos(18, 108, z)).is(Blocks.QUARTZ_BLOCK),
                            "Effect preceded application");
                }
            });

            await(context, peer, id, 5, 0);
            context.waitTicks(3);
            var shown = observedRow();
            require(shown.equals(expected) && !DISPLAY_EVENTS.contains(id),
                    "Late observer saw old geometry or missed a nearby placement: " + shown);
        } finally {
            moveObserver(server, 15.5);
        }
    }

    private static String stageCell(StdioClient peer, int z) {
        claim(peer, PeerClient.EFFECTS);
        return peer.call("build", """
                {"label":"Private effect","parts":[{"from":[18,108,%d],"block":"quartz_block"}]}
                """.formatted(z)).get("action").getAsString();
    }

    private static void finishCell(ClientGameTestContext context, StdioClient peer, String id,
            int z, boolean visible) {
        commitPeer(peer);
        await(context, peer, id, 1, 0);
        context.waitTicks(6);
        require(observedRow().contains(z) == visible && !DISPLAY_EVENTS.contains(id),
                "Placement or private proposal sent to the wrong observer: " + z);
    }

    private static void observerVisibility(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient peer) {
        String name = context.computeOnClient(client -> client.player.getScoreboardName());
        try {
            NEARBY.clear();
            moveObserver(server, 15.5);
            context.waitFor(c -> c.player.getX() < 20, 100);
            var blueprints = PeerBlueprintChecks.observe(context, server);
            try (var notes = PeerNoteChecks.observe(context, server)) {
                var departed = stageCell(peer, 25);
                context.waitTicks(4);
                require(!DISPLAY_EVENTS.contains(departed) && observedRow().isEmpty(), "An unconfirmed design leaked");
                moveObserver(server, 272.5);
                context.waitFor(c -> c.player.getX() > 260, 100);
                finishCell(context, peer, departed, 25, false);
                moveObserver(server, 15.5);
                context.waitFor(c -> c.player.getX() < 20, 100);
                finishCell(context, peer, stageCell(peer, 26), 26, true);

                var revoked = stageCell(peer, 27);
                server.runCommand("deop " + name);
                try {
                    context.waitFor(client -> AxiomClient.serverConfig == null, 200);
                    require(server
                            .computeOnServer(game -> !WorldSurvey.canRead(game.getPlayerList().getPlayerByName(name))),
                            "The deopped observer retained Axiom chunk privileges");
                    finishCell(context, peer, revoked, 27, false);
                    blueprints.checkRevoked(context);
                    notes.checkRevoked(context);
                } finally {
                    server.runCommand("op " + name);
                }

                context.waitFor(client -> AxiomClient.serverConfig != null
                        && AxiomClient.hasPermission(AxiomPermission.CHUNK_REQUEST)
                        && AxiomClient.hasPermission(AxiomPermission.BUILD_SECTION), 200);
                notes.finish(context, server);
            }
            LOGGER.info("Atelier peer shared blueprints, stale revisions, read-only annotation access and same-tick"
                    + " annotation read recovery passed");
        } finally {
            moveObserver(server, 15.5);
        }
    }

    private static void moveObserver(TestDedicatedServerContext server, double x) {
        server.runOnServer(game -> game.getPlayerList().getPlayers().stream()
                .filter(player -> !player.getScoreboardName().equals("AtelierPeer")).findFirst().orElseThrow()
                .teleportTo(x, 80, -1.5));
    }

    private static Set<Integer> confirmedRow(TestDedicatedServerContext server) {
        return server.computeOnServer(game -> {
            var confirmed = new HashSet<Integer>();
            for (int z = 24; z <= 29; z++) {
                var state = game.overworld().getBlockState(new BlockPos(11, 108, z));
                if (z < 29 && state.is(Blocks.REDSTONE_BLOCK)) {
                    confirmed.add(z);
                } else {
                    require(state.isAir(), "Unexpected permission fixture state at " + z + ": " + state);
                }
            }
            return confirmed;
        });
    }

    private static void permissionRevoked(ClientGameTestContext context, TestDedicatedServerContext server,
            StdioClient owner) {
        String name = context.computeOnClient(client -> client.player.getScoreboardName());
        String id = UUID.randomUUID().toString();
        String request = """
                {"options":{"request":"%s","pace":1,"interval":100},
                 "parts":[{"from":[11,108,24],"to":[11,108,28],"block":"redstone_block"}]}
                """.formatted(id);
        DesignTest.claimArea(context, owner, new BlockPos(11, 108, 24), new BlockPos(11, 108, 29));
        owner.call("build", request);
        DesignTest.approve(context, owner);
        require(awaitProgress(context, owner, id, 5).get("changed").getAsInt() == 1,
                "Permission scenario should reach its first batch before revocation");
        var first = confirmedRow(server);
        require(first.size() == 1, "First confirmed batch was not written: " + first);
        Set<Integer> placed;
        server.runCommand("gamemode spectator " + name);

        try {
            context.waitTicks(3);
            require(server.computeOnServer(game -> NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                    "Spectating with Axiom privileges should not prevent building");
            require(awaitProgress(context, owner, id, 5, 2).get("changed").getAsInt() == 2,
                    "Switching to spectator interrupted the build");
            placed = confirmedRow(server);
            require(placed.size() == 2 && placed.containsAll(first), "Wrong spectator batch: " + placed);
            server.runCommand("deop " + name);
            context.waitTicks(4);
            require(server.computeOnServer(game -> !NativeBatch.canBuild(game.getPlayerList().getPlayerByName(name))),
                    "The player still has build authorization after deop");
            context.waitFor(c -> !AtelierClient.session().connected()
                    && !Files.exists(AtelierClient.session().descriptor()), 100);
            context.runOnClient(c -> {
                try {
                    AtelierClient.session().connectMcp();
                    throw new AssertionError("A deopped player reconnected to Atelier");
                } catch (IOException expected) {
                    require(I18n.get("atelier.access.revoked").equals(expected.getMessage()),
                            "Unexpected connection error: " + expected.getMessage());
                }
            });
        } finally {
            server.runCommand("op " + name);
            server.runCommand("gamemode creative " + name);
            context.waitFor(c -> AxiomClient.serverConfig != null
                    && AxiomClient.hasPermission(AxiomPermission.BUILD_SECTION), 200);
        }

        try (var restored = DimensionHandoffTest.reconnect(context, server)) {
            var status = restored.call("action", operation("status", id));
            require("stopped".equals(status.get("phase").getAsString())
                    && status.get("changed").getAsInt() == 2 && status.get("unconfirmed").getAsInt() == 0
                    && Set.of("Atelier access revoked", "Owner left the world or lost permission")
                            .contains(status.get("reason").getAsString()),
                    "Revocation did not retain only the confirmed batches: " + status);
            require(restored.raw("build", request).has("isError"), "Regaining permission resumed a stopped job");
        }

        context.waitTicks(105);
        require(confirmedRow(server).equals(placed), "Revocation changed the two confirmed cells: " + placed);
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

            if (changed >= minimum && changed < total) {
                return status;
            }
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
