package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.PlayerEdit;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorldAssetProbe;

final class ResumeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ResumeTest.class);
    private static final UUID ACTION_REQUEST = UUID.fromString("8f1f38d9-4f9a-44db-b841-5ef0a2f25c14");
    private static final BlockBox ACTION_AREA = BlockBox.of(new BlockPos(13, 109, 0), new BlockPos(17, 109, 0));
    private static final BlockPos MANUAL_POSITION = new BlockPos(15, 109, 0);
    private static final BlockBox PROTECTED_AREA = BlockBox.of(new BlockPos(14, 110, 2), new BlockPos(18, 110, 2));
    private static final BlockPos PROTECTED_MARKER = new BlockPos(16, 110, 2);
    private static final BlockPos PROTECTED_MANUAL = new BlockPos(17, 110, 2);
    // Keep these plots above the LargeBuildTest panel and its preview.
    private static final int UNBUILT_PLOT_Y = 311;
    private static final BlockBox SURVEYED_PLOT = BlockBox.of(new BlockPos(8, UNBUILT_PLOT_Y, -7),
            new BlockPos(10, UNBUILT_PLOT_Y, -7));
    private static final BlockBox TASK_PLOT = BlockBox.of(new BlockPos(19, UNBUILT_PLOT_Y, -7),
            new BlockPos(21, UNBUILT_PLOT_Y, -7));
    private static final BlockBox REMOTE_PLOT = BlockBox.of(new BlockPos(1537, 264, -71), new BlockPos(1539, 264, -71));
    private static final ChunkPos REMOTE_CHUNK = new ChunkPos(REMOTE_PLOT.min());
    private static final String OWNERSHIP_PROTECTION = "unsurveyed-plot";
    private static final BlockBox OWNERSHIP_PLOT = BlockBox.of(new BlockPos(6, 313, 13), new BlockPos(10, 313, 13));
    private static final BlockBox REMOTE_PROTECTION = BlockBox.of(new BlockPos(3072, 184, -1024),
            new BlockPos(3583, 279, -513));
    private static final BlockBox SITE = BlockBox.of(new BlockPos(-32, 60, -513), new BlockPos(3072, 319, 32));
    private static final BlockPos PENDING_VIEW_EDIT = new BlockPos(3, 305, 11);
    private static final BlockPos REOPENED_VIEW_EDIT = new BlockPos(3, 307, 11);
    private static final BlockPos OUTSIDE_VIEW_EDIT = new BlockPos(3, 307, 13);
    private static final BlockPos MOVED_VIEW_EDIT = new BlockPos(3, 309, 11);
    private static final BlockPos REMOTE_VIEW_EDIT = new BlockPos(1539, 307, -71);
    private static final BlockPos REVIEW_CHEST = new BlockPos(3, 311, 11);
    private static final String CHEST_STATE = BlockStateParser.serialize(Blocks.CHEST.defaultBlockState());
    private static final String BUILD_REQUEST = """
            {"label":"Saved bridge segment","options":{"request":"%s","pace":8},
             "protect":[{"from":[0,190,0],"to":[12,190,9]}],
             "parts":[{"block":"stone_bricks","from":[13,109,0],"to":[17,109,0]},
                      {"block":"gold_block","from":[0,190,0],"to":[12,190,9]}]}
            """.formatted(ACTION_REQUEST);

    private static UUID preparedOwner;
    private static HistoryProbe savedWorkPoint;
    private static String savedActionSource;
    private static long savedActionCount;
    private static JsonObject savedCamera;
    private static JsonArray savedProjectPage;
    private static JsonArray savedExclusionPage;
    private static Runnable checkOldConnection;
    private static WorldAssetProbe worldAssets;

    private ResumeTest() {
    }

    static void prepare(ClientGameTestContext context, TestServerContext world) {
        AtelierSession session = AtelierClient.session();
        preparedOwner = context.computeOnClient(client -> client.player.getUUID());
        world.runOnServer(server -> {
            BrushTest.checkDecorativeLeaf(server.overworld());
            for (BlockPos position : ACTION_AREA) {
                require(server.overworld().getBlockState(position).isAir(),
                        "Resume test area is not clear at " + position);
            }
        });

        Path descriptor = connect(context, session);
        try (var mcp = new StdioClient(context, descriptor)) {
            var before = mcp.call("context", "{}");
            if (before.get("constructionPaused").getAsBoolean()) {
                WorkflowTest.resume(context, mcp);
            }
            context.waitFor(c -> !session.anchors().hasLocks(), 240);
            context.runOnClient(c -> session.anchors().clear());
            CityTest.prepare(context, world, mcp);
            HistoryProbe.stash(context, context.computeOnClient(c -> session.anchors().lastId()));
            context.runOnClient(c -> session.anchors().clear());
            DesignTest.claimArea(context, mcp, SITE.min(), SITE.max());
            var initial = mcp.call("project", "{\"op\":\"resume\"}");
            long previousActionCount = initial.get("actionCount").getAsLong();

            var savedShot = mcp.raw("capture", """
                    {"from":[8,64,-3],"to":[21,82,19],"save":"resume-river",
                    "options":{"eye":[23,84,7],"target":[14,68,7],"quality":"draft"}}
                    """);
            require(!savedShot.has("isError"), "Resume camera could not be saved: " + savedShot);
            JsonObject camera = getProjectEntry(mcp, "camera", "resume-river");
            savedCamera = camera.getAsJsonObject("data").deepCopy();
            require(savedCamera.has("eye") && savedCamera.has("target"),
                    "Saved camera resume-river has no saved viewpoint");

            putProjectEntry(mcp, "goal", "bridge-crossing", "Connect the two banks at the saved joint.",
                    "active", null, "{\"span\":\"north-south\",\"width\":5}");
            putProjectEntry(mcp, "task", "continue-deck", "Continue the saved span after checking the site.",
                    "pending", ACTION_AREA, "{\"request\":\"%s\",\"resumeAfter\":\"site check\"}"
                            .formatted(ACTION_REQUEST));
            putProjectEntry(mcp, "joint", "west-bank", "Saved approach and deck connection.", "ready",
                    BlockBox.of(new BlockPos(13, 109, 0)),
                    "{\"bank\":\"west\",\"deckY\":109}");
            putProjectEntry(mcp, "protect", "marker-zone", "Leave this area until the next phase.", "protected",
                    PROTECTED_AREA, "{\"phase\":\"first\"}");
            putProjectEntry(mcp, "protect", "marker", "Keep this marker clear.", "protected",
                    BlockBox.of(PROTECTED_MARKER), "{}");
            requirePlotSurvey(mcp, PROTECTED_AREA, "minecraft:air");
            // The earlier skyline scenario also visited this exclusion sample.
            mcp.reread(new BlockPos(0, 190, 0), new BlockPos(12, 190, 9));

            savedWorkPoint = new HistoryProbe(context);
            JsonObject planned = mcp.call("build", BUILD_REQUEST);
            String action = planned.get("action").getAsString();
            DesignTest.approve(context, mcp);
            JsonObject completed = await(context, mcp, action);
            HistoryProbe.awaitVerified(context);
            require(completed.get("phase").getAsString().equals("complete")
                    && completed.get("changed").getAsInt() == ACTION_AREA.sizeX(),
                    "Saved action did not complete: " + completed);
            require(action.equals(ACTION_REQUEST.toString()), "Build reply did not retain its request UUID");
            require(completed.get("undoAvailable").getAsBoolean() && !completed.get("persistentUndo").getAsBoolean(),
                    "The unlicensed test owner should have live undo only: " + completed);
            savedWorkPoint.checkWorkAvailable(true);
            savedActionSource = Values.required(completed, "source");
            savedExclusionPage = exclusionDetails(mcp).getAsJsonArray("excluded");

            world.runOnServer(server -> {
                for (BlockPos position : ACTION_AREA) {
                    require(server.overworld().getBlockState(position).is(Blocks.STONE_BRICKS),
                            "Saved action missed " + position);
                }

                require(server.getPlayerList().getPlayers().getFirst().gameMode.destroyBlock(MANUAL_POSITION.east()),
                        "Player could not remove scaffolding");
            });
            SiteAuditTest.manualEdit(context, MANUAL_POSITION, Blocks.GOLD_BLOCK);
            SiteAuditTest.manualEdit(context, MANUAL_POSITION.west(), Blocks.RED_CONCRETE);
            SiteAuditTest.manualUndo(context, MANUAL_POSITION.west(), Blocks.STONE_BRICKS);

            JsonObject saved = mcp.call("project", """
                    {"op":"resume"}
                    """);
            require(saved.get("actionCount").getAsLong() == previousActionCount + 1,
                    "Project receipt count did not include exactly one new action");
            savedProjectPage = projectPage(mcp, true);
            prepareUnbuiltPlots(context, world, mcp);
            savedActionCount = verifyRejectedSelection(context, world, mcp);
            prepareReviewRecords(world, mcp);
            prepareNamedProtection(context, world, mcp);
            DesignTest.release(context, mcp);
            SiteAuditTest.manualEdit(context, PENDING_VIEW_EDIT, Blocks.GOLD_BLOCK);
            HistoryProbe.stash(context, context.computeOnClient(c -> session.anchors().entries().stream()
                    .filter(a -> a.bounds().equals(SITE)).findFirst().orElseThrow().id()));
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
        worldAssets = world.computeOnServer(
                game -> WorldAssetProbe.publish(game.getPlayerList().getPlayers().getFirst()));
        checkOldConnection = CodexGameTest.awaitServerReplacement(context);
    }

    static void resume(ClientGameTestContext context, TestServerContext server) {
        var beforeClose = checkOldConnection;
        checkOldConnection = null;
        beforeClose.run();
        UUID reopenedOwner = server.computeOnServer(
                reopened -> reopened.getPlayerList().getPlayers().getFirst().getUUID());
        require(preparedOwner != null && preparedOwner.equals(reopenedOwner),
                "Game test player identity changed across reopen: prepared=" + preparedOwner
                        + ", reopened=" + reopenedOwner);
        server.runOnServer(game -> {
            BrushTest.checkDecorativeLeaf(game.overworld());
            game.overworld().setBlock(BrushTest.DECORATIVE_LEAF, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        });

        editNamedProtection(context, server);
        changeUnbuiltPlots(context, server);
        var assets = worldAssets;
        worldAssets = null;
        for (int ticks = 0; !server.computeOnServer(
                game -> assets.verifyWhenLoaded(game.getPlayerList().getPlayers().getFirst())); ticks++) {
            require(ticks < 240, "Timed out waiting for the reopened world asset chunk and Marker");
            context.waitTick();
        }
        SiteAuditTest.manualEdit(context, REOPENED_VIEW_EDIT, Blocks.GOLD_BLOCK);
        SiteAuditTest.manualEdit(context, OUTSIDE_VIEW_EDIT, Blocks.GOLD_BLOCK);
        SiteAuditTest.manualEdit(context, PROTECTED_MANUAL, Blocks.GOLD_BLOCK);
        changeReviewContents(server, false);
        AtelierSession session = AtelierClient.session();
        Path descriptor = connect(context, session);
        try (var mcp = new StdioClient(context, descriptor)) {
            mcp.call("context", "{}");
            HistoryProbe.awaitSite(context, true);
            context.runOnClient(c -> {
                var anchors = session.anchors();
                var saved = anchors.entries().stream().filter(anchors::persistent).toList();
                var expected = List.of(PROTECTED_AREA, BlockBox.of(PROTECTED_MARKER), OWNERSHIP_PLOT,
                        REMOTE_PROTECTION);
                require(anchors.all().size() == 6 && saved.size() == expected.size()
                        && saved.stream().allMatch(a -> a.ai() && !anchors.adopted(a) && anchors.readOnly(a))
                        && expected.stream().allMatch(area -> saved.stream().anyMatch(a -> a.bounds().equals(area)))
                        && anchors.all().contains(SITE), "Wrong restored selections: " + anchors.entries());
            });
            require(context.computeOnClient(c -> !session.anchors().hasLocks() && !session.design().hasDraft()),
                    "Restored selection carried a live claim or draft");
            var projects = mcp.call("project", "{\"op\":\"projects\"}").getAsJsonArray("projects");
            require(projects.size() == 1 && projects.get(0).getAsJsonObject().getAsJsonArray("members").size() == 6,
                    "Overlapping saved selections were not merged after rejoining: " + projects);
            verifyReviewRecords(context, server, mcp);
            requirePlotSurvey(mcp, REMOTE_PLOT, "minecraft:air");
            JsonObject overview = mcp.call("project", """
                    {"op":"resume"}
                    """);
            require(overview.get("project").equals(projects.get(0)), "Unexpected restored project: " + overview);
            require(getProjectEntry(mcp, "goal", "crossing").has("data"), "Missing city records after merge");
            require(overview.get("actionCount").getAsLong() == savedActionCount,
                    "Reopened project lost or duplicated its action receipt: " + overview);
            require(Values.text(overview, "hint", "").contains("kind=protect"),
                    "Reopened project did not flag its long-term protections: " + overview);
            JsonObject goal = getProjectEntry(mcp, "goal", "bridge-crossing");
            require(goal.get("state").getAsString().equals("active")
                    && goal.getAsJsonObject("data").get("width").getAsInt() == 5,
                    "Saved project goal did not survive world reopen: " + goal);
            JsonObject task = getProjectEntry(mcp, "task", "continue-deck");
            require(task.get("state").getAsString().equals("pending")
                    && task.getAsJsonObject("data").get("request").getAsString()
                            .equals(ACTION_REQUEST.toString()),
                    "Saved project task did not survive world reopen: " + task);
            JsonObject joint = getProjectEntry(mcp, "joint", "west-bank");
            require(joint.get("area").getAsJsonObject().equals(Values.box(BlockBox.of(new BlockPos(13, 109, 0))))
                    && joint.getAsJsonObject("data").get("bank").getAsString().equals("west"),
                    "Saved project joint did not survive world reopen: " + joint);
            JsonObject protection = getProjectEntry(mcp, "protect", "marker-zone");
            require(protection.getAsJsonObject("area").equals(Values.box(PROTECTED_AREA)),
                    "Saved protection area did not survive world reopen: " + protection);

            JsonObject actionList = mcp.call("action", """
                    {"op":"list"}
                    """);
            require(actionList.get("total").getAsInt() == 0,
                    "In-memory undo history unexpectedly survived reopening: " + actionList);
            savedWorkPoint.checkWorkAvailable(false);
            for (String operation : List.of("undo", "redo")) {
                String args = "{\"op\":\"" + operation + "\"}";
                require(mcp.rejectedAction(args).has("isError"), "Model can use " + operation);
                var empty = HistoryProbe.playerAction(context, args);
                require(Values.text(empty, "error", "").contains("Nothing to " + operation + " in this project"),
                        "Implicit " + operation + " did not report empty live history: " + empty);
            }

            JsonObject archived = actionStatus(mcp);
            require(archived.get("archived").getAsBoolean()
                    && savedActionSource.equals(Values.required(archived, "source"))
                    && !archived.get("persistentUndo").getAsBoolean()
                    && !archived.get("undoAvailable").getAsBoolean()
                    && archived.get("checkWorld").getAsBoolean()
                    && archived.get("changed").getAsInt() == ACTION_AREA.sizeX(),
                    "Saved receipt did not clearly mark history as unavailable: " + archived);
            var details = exclusionDetails(mcp);
            var excluded = details.getAsJsonArray("excluded");
            require(details.get("excludedTotal").getAsInt() == 130 && !details.get("changesAvailable").getAsBoolean()
                    && !details.has("changes") && details.get("conflictsAvailable").getAsBoolean()
                    && excluded.size() == 4 && excluded.equals(savedExclusionPage)
                    && !details.has("excludedNextOffset"),
                    "Archived exclusions did not continue across a storage page: " + details);

            claimMain(context, mcp);
            JsonObject duplicate = mcp.call("build", BUILD_REQUEST);
            require(duplicate.get("action").getAsString().equals(ACTION_REQUEST.toString())
                    && duplicate.equals(archived),
                    "Retry of the same request did not return its archived receipt: " + duplicate);
            server.runOnServer(level -> {
                for (BlockPos position : ACTION_AREA) {
                    if (position.equals(MANUAL_POSITION)) {
                        require(level.overworld().getBlockState(position).is(Blocks.GOLD_BLOCK),
                                "Idempotent retry overwrote a player's manual change");
                    } else if (position.equals(MANUAL_POSITION.east())) {
                        require(level.overworld().getBlockState(position).isAir(), "A manual opening was filled");
                    } else {
                        require(level.overworld().getBlockState(position).is(Blocks.STONE_BRICKS),
                                "Idempotent retry changed a completed block at " + position);
                    }
                }
            });

            assertUndoUnavailable(context, mcp);
            JsonObject afterUndoAttempt = actionStatus(mcp);
            require(afterUndoAttempt.get("archived").getAsBoolean()
                    && !afterUndoAttempt.get("undoAvailable").getAsBoolean(),
                    "Unavailable action history was not kept non-reversible");
            server.runOnServer(level -> require(level.overworld().getBlockState(MANUAL_POSITION).is(Blocks.GOLD_BLOCK),
                    "An undo request changed the player's manual block"));

            JsonObject savedCameraRecord = getProjectEntry(mcp, "camera", "resume-river");
            require(savedCameraRecord.getAsJsonObject("data").equals(savedCamera),
                    "Saved camera resume-river changed across reopen");
            JsonObject replay = mcp.raw("capture", """
                    {"camera":"resume-river"}
                    """);
            require(!replay.has("isError") && replay.getAsJsonArray("content").size() >= 2
                    && replay.getAsJsonArray("content").get(1).getAsJsonObject()
                            .get("type").getAsString().equals("image"),
                    "Saved river camera did not produce an image after reopen: " + replay);
            JsonObject replayInfo = StdioClient.read(replay, 0);
            require(replayInfo.getAsJsonArray("eye").equals(savedCamera.getAsJsonArray("eye"))
                    && replayInfo.getAsJsonArray("target").equals(savedCamera.getAsJsonArray("target")),
                    "River camera replay changed its saved viewpoint: " + replayInfo);
            var restoredPage = projectPage(mcp, false);
            require(restoredPage.equals(savedProjectPage),
                    "Project entry page changed after reopening: " + restoredPage);
            verifyOwnership(context, mcp);
            require(getProjectEntry(mcp, "goal", "00-q").has("review"), "Bridge edit did not flag the last page");
            verifyCameraContents(context, server, mcp, reopenedOwner);
            verifyUnbuiltPlots(context, server, mcp, reopenedOwner);
            verifyRemotePlot(context, server, mcp, reopenedOwner);
            verifyProtectedContinuation(context, server, mcp, reopenedOwner);
            verifyNamedProtectionOwnership(context, server, mcp, reopenedOwner);
            DesignTest.release(context, mcp);
            context.runOnClient(c -> {
                var regions = session.anchors().managed();
                session.anchors().remove(regions
                        .indexOf(regions.stream().filter(a -> a.bounds().equals(SITE)).findFirst().orElseThrow()));
            });

            CityTest.resume(context, server, mcp);
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
    }

    static void verifyOfflineCompletion(ClientGameTestContext context, CodexFixture.Offline fixture, String thread) {
        var session = AtelierClient.session();
        var first = new BlockPos(11, 112, 4);
        var last = first.south(8);
        int region = context.computeOnClient(c -> {
            require(c.level.getBlockState(first).isAir() && c.level.getBlockState(last).isAir(),
                    "The Codex completion fixture is not clear");
            session.anchors().add(first);
            session.anchors().extend(last);
            session.design().automatic(false);
            session.tasks().update(JsonParser.parseString("""
                    {"op":"set","steps":[{"id":"deck","title":"Place the deck"},
                    {"id":"check","title":"Check the approaches"}]}
                    """).getAsJsonObject(), false);
            return session.anchors().lastId();
        });
        ConversationTest.claim(context, session, region);
        var proposed = fixture.tool(thread, thread, "build", """
                {"parts":[{"from":[11,112,4],"to":[11,112,12],"block":"polished_andesite"}],
                "options":{"pace":1,"interval":6}}
                """);
        context.waitFor(c -> proposed.isDone(), 120);
        require("preview".equals(Values.text(StdioClient.read(proposed.join(), 0), "phase", "")),
                "The paced build was not previewed");
        var presented = fixture.tool(thread, thread, "action", "{\"op\":\"present\"}");
        context.waitFor(c -> presented.isDone() && session.design().canApprove(), 120);
        require(Values.flag(StdioClient.read(presented.join(), 0), "awaitingPlayer", false),
                "The paced stage bypassed player confirmation");
        context.runOnClient(c -> session.design().approve());

        context.waitFor(c -> session.tasks().awaitingVerification()
                && c.level.getBlockState(first).is(Blocks.POLISHED_ANDESITE), 120);
        context.runOnClient(c -> require(c.level.getBlockState(last).isAir(), "Stage finished before the outage"));
        var probe = fixture.pauseProbe();
        fixture.drop();
        try {
            context.waitFor(c -> !session.ready() && c.level.getBlockState(last).is(Blocks.POLISHED_ANDESITE), 200);
        } finally {
            probe.release().complete(null);
        }
        context.waitFor(c -> thread.equals(session.connectedThread()) && session.ready()
                && session.tasks().completed() == 1 && !session.tasks().awaitingVerification(), 240);
        context.runOnClient(c -> {
            require(session.tasks().steps().getFirst().receipt() != null, "Verified stage has no recovered receipt");
            require(session.tasks().active().equals("check") && ConversationTest.paused(session)
                    && c.level.getBlockState(last.south()).isAir(), "Readback resumed unfinished work");
        });
        context.waitFor(c -> !session.busy(), 120);
    }

    static void selectedCodexHistory(ClientGameTestContext context, CodexFixture.Offline fixture) {
        var root = AtelierClient.session();
        var book = root.conversations();
        String draft = "Keep the selected Codex draft unsent";
        String hostThread = context.computeOnClient(c -> {
            require(root.anchors().hasSelection() || root.anchors().add(BlockPos.ZERO),
                    "No selection for the independent Codex history");
            book.create();
            return root.connectedThread();
        });
        context.waitFor(c -> book.active() != root && book.active().ready(), 120);
        String thread = context.computeOnClient(c -> {
            var child = book.active();
            child.draft(draft);
            book.select(root);
            ConversationTest.rejoin(c.level);
            return child.lastThread();
        });
        context.waitFor(c -> root.usageAllowed() && hostThread.equals(root.lastThread()), 120);
        require(hostThread.equals(CodexGameTest.attach(context, fixture.endpoint(), hostThread)),
                "Could not reattach the same-provider controller");
        int starts = fixture.starts.get();
        int resumes = fixture.resumes.size();
        fixture.missing = thread;
        var history = context.computeOnClient(c -> {
            var child = book.all().stream().filter(chat -> draft.equals(chat.draft()))
                    .findFirst().orElseThrow();
            require(!child.connected() && !child.connecting() && fixture.resumes.size() == resumes,
                    "Unopened Codex history attached in the background");
            book.select(child);
            c.setScreen(new AtelierScreen(root, root.anchors()));
            return child;
        });
        context.waitFor(c -> history.connectionFailure() != null && !book.opening(), 120);
        context.waitTicks(3);
        context.runOnClient(c -> require(!history.connected() && !history.connecting() && book.canResume(history)
                && fixture.starts.get() == starts && fixture.resumes.size() == resumes + 1
                && fixture.resumes.getLast().equals(thread),
                "A failed automatic resume retried by itself, replaced the thread, or lost the manual retry"));

        fixture.missing = "";
        var verify = fixture.pauseProbe();
        try {
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.conversation.resume"));
            context.waitFor(c -> verify.arrived().isDone(), 120);
            context.waitTick();
            context.runOnClient(c -> {
                String label = Component.translatable("atelier.conversation.resuming").getString();
                require(c.screen.children().stream().filter(AbstractWidget.class::isInstance)
                        .map(AbstractWidget.class::cast)
                        .anyMatch(widget -> label.equals(widget.getMessage().getString()) && !widget.active),
                        "The resume in progress did not show a disabled action");
                book.resume(history);
                book.select(root);
            });
        } finally {
            verify.release().complete(null);
        }
        context.waitFor(c -> history.ready() && !book.opening(), 120);
        context.runOnClient(c -> {
            require(book.active() == root && thread.equals(history.connectedThread()) && draft.equals(history.draft())
                    && ConversationTest.paused(history) && history.queued().isEmpty()
                    && fixture.starts.get() == starts && fixture.resumes.size() == resumes + 2
                    && fixture.resumes.getLast().equals(thread) && fixture.submittedTo(thread).isEmpty(),
                    "Retry stole focus, duplicated the attach or failed to restore the original stopped Codex chat");
            c.setScreen(null);
        });
    }

    private static void claimMain(ClientGameTestContext context, StdioClient mcp) {
        var id = context.computeOnClient(c -> AtelierClient.session().anchors().entries().stream()
                .filter(a -> a.bounds().equals(SITE)).findFirst().orElseThrow().id());
        mcp.call("action", "{\"op\":\"claim\",\"regions\":[" + id + "]}");
    }

    private static void discardDraft(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.runOnClient(c -> session.design().discard());
        context.waitFor(c -> session.link().idle() && !session.design().hasDraft(), 240);
    }

    private static JsonObject complete(ClientGameTestContext context, StdioClient mcp, String action) {
        DesignTest.approve(context, mcp);
        var status = await(context, mcp, action);
        HistoryProbe.awaitVerified(context);
        return status;
    }

    private static long verifyRejectedSelection(ClientGameTestContext context, TestServerContext world,
            StdioClient mcp) {
        var projects = mcp.call("project", "{\"op\":\"projects\"}");
        var recent = mcp.call("action", "{\"op\":\"list\"}");
        var overview = mcp.call("project", "{\"op\":\"resume\"}");
        var protection = getProjectEntry(mcp, "protect", "marker");
        require(protection.getAsJsonObject("area").equals(Values.box(BlockBox.of(PROTECTED_MARKER)))
                && recent.get("total").getAsInt() > 0 && projects.getAsJsonArray("projects").size() == 1,
                "The source project needs its live history and named marker protection");

        for (var refused : List.of(
                mcp.rejectedOperation("project", "{\"op\":\"select\",\"project\":\"invalid-selection\"}"),
                mcp.raw("project",
                        "{\"op\":\"get\",\"kind\":\"protect\",\"name\":\"marker\",\"region\":2147483647}"))) {
            require(refused.has("isError") && refused.get("isError").getAsBoolean(),
                    "Invalid selection should fail: " + refused);
            require(projects.equals(mcp.call("project", "{\"op\":\"projects\"}"))
                    && recent.equals(mcp.call("action", "{\"op\":\"list\"}"))
                    && overview.equals(mcp.call("project", "{\"op\":\"resume\"}"))
                    && protection.equals(getProjectEntry(mcp, "protect", "marker")),
                    "Invalid selection changed the current project, history or protection: " + refused);
        }

        claimMain(context, mcp);
        var attempt = mcp.call("build", """
                {"parts":[{"block":"stone","from":%s}]}
                """.formatted(Values.point(PROTECTED_MARKER)));
        require(attempt.get("excludedTotal").getAsInt() == 1,
                "The failed switch bypassed the named marker protection: " + attempt);
        requireZeroWritable(attempt, "project protection");
        requireZeroWritable(await(context, mcp, attempt.get("action").getAsString()), "project protection");
        discardDraft(context);
        require(world.computeOnServer(game -> game.overworld().getBlockState(PROTECTED_MARKER).isAir()),
                "The first build after invalid selection overwrote the marker");
        var saved = mcp.call("project", "{\"op\":\"resume\"}");
        long count = saved.get("actionCount").getAsLong();
        require(count == overview.get("actionCount").getAsLong(), "Blocked proposal became completed work");
        return count;
    }

    private static void prepareReviewRecords(TestServerContext world, StdioClient mcp) {
        var top = world.computeOnServer(game -> {
            for (var pos : List.of(PENDING_VIEW_EDIT, REOPENED_VIEW_EDIT, OUTSIDE_VIEW_EDIT, MOVED_VIEW_EDIT)) {
                require(game.overworld().getBlockState(pos).isAir(), "Review fixture is occupied: " + pos);
            }

            require(game.overworld().getBlockState(REVIEW_CHEST).isAir()
                    && game.overworld().setBlock(REVIEW_CHEST, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS),
                    "Could not place the camera fixture chest");
            return new BlockPos(3, game.overworld().getMaxY(), 13);
        });
        putReviewCamera(mcp, "pending-view", 0, 305, 11);
        putReviewCamera(mcp, "reopened-view", 0, 307, 11);
        putReviewCamera(mcp, "adjacent-view", 0, 307, 14);
        putReviewCamera(mcp, "chest-view", 0, 311, 11);
        putProjectEntry(mcp, "camera", "chest-ortho", "Review the chest and its approach.", "ready",
                BlockBox.of(REVIEW_CHEST, REVIEW_CHEST.east()), "{\"orthoWidth\":8}");
        putProjectEntry(mcp, "component", "chest-record", "Review the chest contents.", "ready",
                BlockBox.of(REVIEW_CHEST), "{}");
        requirePlotSurvey(mcp, BlockBox.of(REVIEW_CHEST), CHEST_STATE);
        putProjectEntry(mcp, "component", "view-target", "Check the visible target.", "ready",
                BlockBox.of(REOPENED_VIEW_EDIT), "{}");
        putProjectEntry(mcp, "component", "boundary-range", "Check the street block.", "ready",
                BlockBox.of(new BlockPos(3, 306, 13), new BlockPos(130, 313, 268)), "{}");
        putProjectEntry(mcp, "component", "large-range", "Check the taller street block.", "ready",
                BlockBox.of(new BlockPos(3, 306, 13), new BlockPos(130, 314, 268)), "{}");
        var highest = putProjectEntry(mcp, "component", "highest-range", "Check the top layer.", "ready",
                BlockBox.of(top), "{}");
        var tooHigh = putProjectEntry(mcp, "component", "higher-range", "Planned addition.", "ready",
                BlockBox.of(top, top.above()), "{}");
        var outside = putProjectEntry(mcp, "component", "outside-world", "Planned extension.", "ready",
                BlockBox.of(top, new BlockPos(31_000_000, top.getY(), top.getZ())), "{}");
        require(!highest.has("reviewUnavailable") && tooHigh.has("reviewUnavailable")
                && outside.has("reviewUnavailable"), "Incorrect review coverage at world limits");
        world.runOnServer(game -> require(game.overworld().setBlock(top, Blocks.STONE.defaultBlockState(),
                Block.UPDATE_CLIENTS), "Could not place a block at the highest valid position"));
        require(!remoteLoaded(world), "The camera chunk must be unloaded before the record is saved");
        putReviewCamera(mcp, "remote-view", 1536, 307, -71);
        require(!remoteLoaded(world), "Saving a camera loaded its chunk");
    }

    private static void putReviewCamera(StdioClient mcp, String name, int x, int y, int z) {
        var area = BlockBox.of(new BlockPos(x, y - 16, z - 63), new BlockPos(x + 127, y, z + 64));
        putProjectEntry(mcp, "camera", name, "Review the approach.", "ready", area, """
                {"eye":[%s,%s,%s],"target":[%s,%s,%s],"focus":{"from":[%d,%d,%d]}}
                """.formatted(x + 0.5, y + 0.5, z + 0.5, x + 8.5, y + 0.5, z + 0.5, x + 8, y, z));
    }

    private static void verifyReviewRecords(ClientGameTestContext context, TestServerContext world, StdioClient mcp) {
        world.runOnServer(game -> {
            for (var pos : List.of(PENDING_VIEW_EDIT, REOPENED_VIEW_EDIT, OUTSIDE_VIEW_EDIT, REMOTE_VIEW_EDIT)) {
                require(game.overworld().getBlockState(pos).is(Blocks.GOLD_BLOCK),
                        "Saved or new edit is missing: " + pos);
            }
        });

        for (String camera : List.of("pending-view", "reopened-view", "remote-view")) {
            var entry = getProjectEntry(mcp, "camera", camera);
            require(entry.has("review"), "A changed view did not request a review: " + entry);
        }
        for (String component : List.of("view-target", "boundary-range", "large-range", "highest-range")) {
            var entry = getProjectEntry(mcp, "component", component);
            require(entry.has("review"), "A changed component did not request a review: " + entry);
        }

        for (String component : List.of("higher-range", "outside-world")) {
            var entry = getProjectEntry(mcp, "component", component);
            require(entry.has("area") && !entry.has("review"),
                    "Recording an out-of-world area should retain the note without a review: " + entry);
        }

        var adjacent = getProjectEntry(mcp, "camera", "adjacent-view");
        require(!adjacent.has("review"), "An edit outside the sightline flagged the camera: " + adjacent);
        var local = mcp.call("project", """
                {"op":"resume","area":{"from":[0,305,8],"to":[8,309,17]}}
                """);
        require(!local.has("playerChanges"), "Review-only positions became protected edits: " + local);

        putReviewCamera(mcp, "reopened-view", 0, 309, 11);
        SiteAuditTest.manualEdit(context, REOPENED_VIEW_EDIT, Blocks.STONE);
        require(!getProjectEntry(mcp, "camera", "reopened-view").has("review"),
                "An edit to the old camera range flagged its replacement");
        SiteAuditTest.manualEdit(context, MOVED_VIEW_EDIT, Blocks.GOLD_BLOCK);
        require(getProjectEntry(mcp, "camera", "reopened-view").has("review"),
                "The replacement camera did not observe its new range");
        mcp.call("project", "{\"op\":\"remove\",\"kind\":\"camera\",\"name\":\"reopened-view\"}");
        SiteAuditTest.manualEdit(context, MOVED_VIEW_EDIT, Blocks.STONE);
        putReviewCamera(mcp, "reopened-view", 0, 309, 11);
        require(!getProjectEntry(mcp, "camera", "reopened-view").has("review"),
                "A new camera inherited changes recorded after its predecessor was removed");
    }

    private static void changeReviewContents(TestServerContext server, boolean manual) {
        server.runOnServer(game -> {
            var level = game.overworld();
            var chunk = level.getChunkAt(REVIEW_CHEST);
            var previousState = chunk.getBlockState(REVIEW_CHEST);
            long previousRevision = BlockRevisions.at(chunk, REVIEW_CHEST);
            var chest = (ChestBlockEntity) level.getBlockEntity(REVIEW_CHEST);
            require(chest != null, "The camera fixture chest is missing");

            if (manual) {
                var owner = game.getPlayerList().getPlayers().getFirst().getUUID();
                PlayerEdit.by(owner, () -> {
                    chest.setItem(1, new ItemStack(Items.GOLD_INGOT));
                    chest.setChanged();
                    return null;
                });
            } else {
                chest.setItem(0, new ItemStack(Items.IRON_INGOT));
                chest.setChanged();
            }

            require(chunk.getBlockState(REVIEW_CHEST) == previousState
                    && BlockRevisions.at(chunk, REVIEW_CHEST) != previousRevision,
                    "Changing chest contents must advance the revision without changing block state");
        });
    }

    private static void verifyCameraContents(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp, UUID owner) {
        var component = getProjectEntry(mcp, "component", "chest-record");
        require(component.has("review"), "An entity change did not flag its component: " + component);
        claimMain(context, mcp);
        mcp.expectChanged("""
                {"parts":[{"from":%s,"block":"stone"}]}
                """.formatted(Values.point(REVIEW_CHEST)), REVIEW_CHEST);
        requirePlotSurvey(mcp, BlockBox.of(REVIEW_CHEST), CHEST_STATE);
        changeReviewContents(server, true);
        requirePlotOwner(mcp, BlockBox.of(REVIEW_CHEST), owner, CHEST_STATE);
        for (String camera : List.of("chest-view", "chest-ortho")) {
            var entry = getProjectEntry(mcp, "camera", camera);
            require(!entry.has("review"), "Changing only chest contents flagged a camera: " + entry);
        }

        SiteAuditTest.manualEdit(context, REVIEW_CHEST.east(), Blocks.GOLD_BLOCK);
        for (String camera : List.of("chest-view", "chest-ortho")) {
            var entry = getProjectEntry(mcp, "camera", camera);
            require(entry.has("review"), "An obstruction did not flag the camera: " + entry);
        }
    }

    private static void requireZeroWritable(JsonObject receipt, String cause) {
        String reason = Values.text(receipt, "reason", "");
        require(receipt.get("planned").getAsInt() == 0 && receipt.get("changed").getAsInt() == 0
                && reason.contains("0 格可写") && reason.contains(cause)
                && (!receipt.has("feedback") || !receipt.getAsJsonObject("feedback").has("alreadyMatched")),
                "Missing or misleading zero-write summary for " + cause + ": " + receipt);
    }

    private static void verifyProtectedContinuation(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp, UUID owner) {
        requirePlotOwner(mcp, BlockBox.of(PROTECTED_MANUAL), owner, "minecraft:gold_block");
        mcp.reread(PROTECTED_MANUAL, PROTECTED_MANUAL);
        mcp.reread(new BlockPos(0, 190, 0), new BlockPos(10, 190, 2));
        claimMain(context, mcp);
        var blocked = mcp.call("build", """
                {"protect":[{"from":[0,190,0],"to":[10,190,2]},{"from":[18,110,2]}],
                 "parts":[{"from":[0,190,0],"to":[10,190,2],"block":"diamond_block"},
                          {"from":[14,110,2],"to":[18,110,2],"block":"diamond_block"}]}
                """);
        require(blocked.get("excludedTotal").getAsInt() == 38
                && blocked.getAsJsonArray("excluded").size() == 32
                && blocked.getAsJsonArray("excluded").asList().stream()
                        .allMatch(entry -> "protected".equals(entry.getAsJsonObject().get("reason").getAsString())),
                "Reopened protection zone did not exclude the proposed writes: " + blocked);
        requireZeroWritable(blocked, "project protection");
        var namedAreas = new HashMap<String, JsonObject>();

        for (var value : blocked.getAsJsonObject("feedback").getAsJsonObject("projectProtection")
                .getAsJsonArray("entries")) {
            var entry = value.getAsJsonObject();
            namedAreas.put(entry.get("name").getAsString(), entry.getAsJsonObject("area"));
        }

        require(namedAreas.equals(Map.of("marker-zone", Values.box(PROTECTED_AREA),
                "marker", Values.box(BlockBox.of(PROTECTED_MARKER)))),
                "Overlapping project records were missing from the immediate feedback: " + blocked);

        var record = getProjectEntry(mcp, "protect", "marker-zone");
        require(record.getAsJsonObject("area").equals(namedAreas.get("marker-zone")),
                "The named project record did not match the receipt: " + record);
        var remaining = BlockBox.of(PROTECTED_AREA.min());
        var update = record.deepCopy();
        update.remove("revision");
        update.addProperty("op", "put");
        update.add("area", Values.box(remaining));
        mcp.changeProtection(update.toString());
        update.remove("op");
        var revised = getProjectEntry(mcp, "protect", "marker-zone");
        revised.remove("revision");
        require(revised.equals(update),
                "Shrinking one record changed its other fields");

        String oldAction = blocked.get("action").getAsString();
        require(mcp.rejectedAction("{\"op\":\"start\",\"action\":\"" + oldAction + "\"}").has("isError"),
                "Model started construction without approval");
        var oldResult = await(context, mcp, oldAction);
        requireZeroWritable(oldResult, "project protection");
        discardDraft(context);
        require(oldResult.get("excludedTotal").getAsInt() == 38,
                "The earlier preview changed after revising the project record: " + oldResult);

        claimMain(context, mcp);
        var continuation = mcp.call("build", """
                {"protect":[{"from":[17,110,2]},{"from":[18,110,2]}],
                 "parts":[{"from":[14,110,2],"to":[18,110,2],"block":"diamond_block"}]}
                """);
        require(continuation.get("planned").getAsInt() == 1 && !continuation.has("reason")
                && exclusions(continuation).equals(Map.of(
                        remaining.min(), "project protection", PROTECTED_MARKER, "project protection",
                        PROTECTED_MANUAL, "protected", PROTECTED_AREA.max(), "protected")),
                "A new action did not separate the released cell from the remaining protections: " + continuation);
        require(complete(context, mcp, continuation.get("action").getAsString()).get("changed").getAsInt() == 1,
                "The newly commissioned cell was not built");
        requirePlotSurvey(mcp, PROTECTED_AREA, "minecraft:air", "minecraft:diamond_block", "minecraft:air",
                "minecraft:gold_block", "minecraft:air");
        server.runOnServer(game -> require(
                game.overworld().getBlockState(PROTECTED_MANUAL).is(Blocks.GOLD_BLOCK),
                "Revising the project protection overwrote the player's block"));

        claimMain(context, mcp);
        var protectedCell = mcp.call("build", """
                {"parts":[{"from":[14,110,2],"block":"air"}]}
                """);
        requireZeroWritable(protectedCell, "project protection");
        discardDraft(context);
        claimMain(context, mcp);
        var unchanged = mcp.call("build", """
                {"parts":[{"from":[15,110,2],"block":"diamond_block"}]}
                """);
        var feedback = unchanged.getAsJsonObject("feedback");
        require(unchanged.get("planned").getAsInt() == 0 && !unchanged.has("reason") && !unchanged.has("excludedTotal")
                && feedback != null && !feedback.has("projectProtection")
                && Values.text(feedback, "alreadyMatched", "").contains("规划时所有目标均已是指定状态"),
                "An already matching block was not identified as a successful no-op: " + unchanged);
        verifyMaterialFilters(context, server, mcp);
    }

    private static void verifyMaterialFilters(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        String encoded = new JsonPrimitive("[\"diamond_block\"]").toString();
        for (String invalid : List.of("[]", "[\"all\",3]", "null", encoded)) {
            var error = mcp.raw("build", """
                    {"options":{"only":%s},"parts":[{"from":[15,110,2],"block":"stone"}]}
                    """.formatted(invalid));
            require(error.has("isError") && error.get("isError").getAsBoolean() && error.toString().contains("only"),
                    "Invalid batch filter was not rejected: " + error);
            if (invalid.equals(encoded)) {
                require(error.toString().contains("实际数组"), "Missing guidance for a stringified array: " + error);
            }
        }
        // The MCP schema exposes the batch filter under options. Also test the server's flat input directly.
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var plan = BuildPlan.request(player.level(), JsonParser.parseString("""
                    {"only":"solid","parts":[{"from":[15,110,2],"to":[17,110,2],
                     "block":"stone","only":["air","diamond_block"]}]}
                    """).getAsJsonObject());
            var view = plan.survey(player).getNow(null);
            require(view != null, "The surveyed marker area must already be loaded");
            var draft = plan.prepare(player, view);
            require(draft.edits().size() == 1 && draft.edits().getFirst().pos().equals(PROTECTED_MARKER.west())
                    && draft.excluded().equals(Map.of(PROTECTED_MARKER, "filtered by only",
                            PROTECTED_MANUAL, "filtered by only")),
                    "The flat batch filter did not intersect the local filter");
        });
        var filtered = mcp.call("build", """
                {"options":{"only":"stone"},"parts":[{"from":[14,110,2],"to":[15,110,2],"block":"air"}]}
                """);
        var replayed = await(context, mcp, filtered.get("action").getAsString());
        for (var receipt : List.of(filtered, replayed)) {
            requireZeroWritable(receipt, "filtered by only");
            requireZeroWritable(receipt, "project protection");
        }
        discardDraft(context);

        // Only the diamond matches both arrays. The second part has no local filter.
        claimMain(context, mcp);
        var mixed = mcp.call("build", """
                {"options":{"only":["gold_block","diamond_block"]},
                 "parts":[{"from":[15,110,2],"to":[17,110,2],"block":"emerald_block","only":["air","diamond_block"]},
                          {"from":[18,110,2],"block":"emerald_block"}]}
                """);
        String rejected = "filtered by only";
        var markers = mixed.getAsJsonObject("feedback").getAsJsonObject("projectProtection").getAsJsonArray("entries");
        require(mixed.get("planned").getAsInt() == 1 && markers.size() == 1
                && "marker".equals(Values.text(markers.get(0).getAsJsonObject(), "name", ""))
                && Values.box(BlockBox.of(PROTECTED_MARKER)).equals(markers.get(0).getAsJsonObject().get("area"))
                && exclusions(mixed).equals(Map.of(PROTECTED_MARKER, "project protection", PROTECTED_MANUAL, rejected,
                        PROTECTED_AREA.max(), rejected)),
                "Batch and part filters were not intersected against the original materials: " + mixed);
        var expanded = mcp.call("action", """
                {"op":"parameters","action":%s}
                """.formatted(mixed.get("action")));
        require(!expanded.has("options")
                && JsonParser.parseString("[\"gold_block\",\"diamond_block\"]").equals(expanded.get("only")),
                "Batch filter lost during options expansion: " + expanded);
        require(complete(context, mcp, mixed.get("action").getAsString()).get("changed").getAsInt() == 1,
                "The one jointly eligible cell was not built");
        requirePlotSurvey(mcp, PROTECTED_AREA, "minecraft:air", "minecraft:emerald_block", "minecraft:air",
                "minecraft:gold_block", "minecraft:air");

        claimMain(context, mcp);
        var shape = mcp.call("shape", """
                {"type":"cuboid","center":[16,110,2],"size":[5,1,1],"block":"diamond_block",
                 "options":{"only":"emerald_block"}}
                """);
        require(shape.get("planned").getAsInt() == 1 && shape.get("excludedTotal").getAsInt() == 4
                && exclusions(shape).equals(Map.of(PROTECTED_AREA.min(), "project protection", PROTECTED_MARKER,
                        "project protection", PROTECTED_MANUAL, rejected, PROTECTED_AREA.max(), rejected)),
                "Native shape lost its original material filter: " + shape);
        var converted = mcp.call("action", """
                {"op":"parameters","action":%s}
                """.formatted(shape.get("action")));
        require(!converted.has("options") && "emerald_block".equals(Values.text(converted, "only", ""))
                && !converted.getAsJsonArray("parts").get(0).getAsJsonObject().has("only"),
                "Native shape did not preserve the batch filter exactly once: " + converted);
        require(complete(context, mcp, shape.get("action").getAsString()).get("changed").getAsInt() == 1,
                "Filtered native shape missed the matching material");
        requirePlotSurvey(mcp, PROTECTED_AREA, "minecraft:air", "minecraft:diamond_block", "minecraft:air",
                "minecraft:gold_block", "minecraft:air");
    }

    private static void prepareUnbuiltPlots(ClientGameTestContext context, TestServerContext world, StdioClient mcp) {
        world.runOnServer(server -> {
            var level = server.overworld();
            for (var area : List.of(SURVEYED_PLOT, TASK_PLOT)) {
                for (var pos : area) {
                    require(level.getBlockState(pos).isAir(), "Unbuilt plot fixture is occupied at " + pos);
                }
            }

            level.setBlock(TASK_PLOT.min(), Blocks.COBBLESTONE.defaultBlockState(), 2);
        });
        requirePlotSurvey(mcp, SURVEYED_PLOT, "minecraft:air");
        // Leave the task plot unsurveyed, with no build or preview in either plot.
        putProjectEntry(mcp, "task", "unbuilt-plot", "Continue the east plot when ready.", "pending", TASK_PLOT, "{}");

        require(!remoteLoaded(world), "Remote task chunk was already loaded before registration");
        putProjectEntry(mcp, "task", "remote-plot", "Continue the remote plot later.", "pending", REMOTE_PLOT, "{}");
        require(!remoteLoaded(world), "Registering the remote task synchronously loaded its chunk");
        context.waitTicks(10);
        require(!remoteLoaded(world), "Registering the remote task loaded its chunk in the background");
    }

    private static void changeUnbuiltPlots(ClientGameTestContext context, TestServerContext server) {
        require(!remoteLoaded(server), "The remote task chunk should still be unloaded just after reopening");
        server.runOnServer(game -> {
            var level = game.overworld();
            var player = game.getPlayerList().getPlayers().getFirst();
            require(level.getBlockState(TASK_PLOT.min()).is(Blocks.COBBLESTONE), "Saved scaffolding is missing");
            require(player.gameMode.destroyBlock(TASK_PLOT.min()), "Player could not clear the unsurveyed task plot");
            require(level.setBlock(SURVEYED_PLOT.min().east(), Blocks.STONE.defaultBlockState(), 2),
                    "Could not simulate a non-player world change in the surveyed plot");
            require(level.setBlock(TASK_PLOT.min().east(), Blocks.STONE.defaultBlockState(), 2),
                    "Could not simulate a non-player world change in the unsurveyed task plot");
        });

        SiteAuditTest.manualEdit(context, SURVEYED_PLOT.min(), Blocks.GOLD_BLOCK);

        server.runOnServer(game -> {
            var level = game.overworld();
            var pos = REMOTE_PLOT.min();
            RemoteChunkProbe.track(level);
            level.getChunkAt(pos);
            require(RemoteChunkProbe.loaded
                    && level.getChunkSource().getChunkNow(REMOTE_CHUNK.x, REMOTE_CHUNK.z) != null,
                    "The on-demand load did not expose the remote task chunk");

            for (var cell : REMOTE_PLOT) {
                require(level.getBlockState(cell).isAir(), "Remote unbuilt plot fixture is occupied at " + cell);
            }
            require(level.setBlock(pos, Blocks.COBBLESTONE.defaultBlockState(), 2),
                    "Could not seed the remote scaffolding before the player's edit");
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.gameMode.destroyBlock(pos) && level.getBlockState(pos).isAir(),
                    "Player could not clear the now-loaded remote task plot");
            require(level.getBlockState(REMOTE_VIEW_EDIT).isAir()
                    && level.setBlock(REMOTE_VIEW_EDIT, Blocks.GOLD_BLOCK.defaultBlockState(), 2),
                    "Could not change the view in the now-loaded remote camera chunk");
        });
    }

    private static boolean remoteLoaded(TestServerContext server) {
        return server.computeOnServer(game -> game.overworld().getChunkSource()
                .getChunkNow(REMOTE_CHUNK.x, REMOTE_CHUNK.z) != null);
    }

    private static void requirePlotSurvey(StdioClient mcp, BlockBox area, String... expectedStates) {
        var args = Values.box(area);
        var survey = mcp.call("section", args.toString());
        var runs = survey.getAsJsonArray("runs");
        require(survey.getAsJsonObject("volume").get("known").getAsInt() == area.sizeX()
                && runs.size() == expectedStates.length,
                "Unbuilt plot survey did not cover its expected states: " + survey);

        for (int i = 0; i < expectedStates.length; i++) {
            require(expectedStates[i].equals(runs.get(i).getAsJsonArray().get(4).getAsString()),
                    "Unbuilt plot survey saw an unexpected block: " + survey);
        }
    }

    private static void verifyUnbuiltPlots(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            UUID owner) {
        requirePlotOwner(mcp, SURVEYED_PLOT, owner, "minecraft:gold_block");
        requirePlotOwner(mcp, TASK_PLOT, owner, "minecraft:air");
        var parts = new JsonArray();
        for (var area : List.of(SURVEYED_PLOT, TASK_PLOT)) {
            var part = Values.box(area);
            part.addProperty("block", "smooth_stone");
            parts.add(part);
        }

        var build = new JsonObject();
        build.add("parts", parts);
        var request = build.toString();
        claimMain(context, mcp);
        mcp.expectChanged(request, SURVEYED_PLOT.min(), SURVEYED_PLOT.min().east(), TASK_PLOT.min());
        mcp.reread(SURVEYED_PLOT.min(), SURVEYED_PLOT.max());
        mcp.expectChanged(request, TASK_PLOT.min());
        requirePlotOwner(mcp, TASK_PLOT, owner, "minecraft:air");
        server.runOnServer(game -> require(game.overworld().getBlockState(SURVEYED_PLOT.min()).is(Blocks.GOLD_BLOCK)
                && game.overworld().getBlockState(TASK_PLOT.min()).isAir()
                && game.overworld().getBlockState(SURVEYED_PLOT.max()).isAir(), "Stale request was partly accepted"));
        mcp.reread(TASK_PLOT.min(), TASK_PLOT.min());
        var accepted = mcp.call("build", request);
        require(accepted.get("planned").getAsInt() == 6 &&
                complete(context, mcp, accepted.get("action").getAsString()).get("changed").getAsInt() == 6,
                "Fresh reads did not allow both plots");
        server.runOnServer(game -> {
            for (var area : List.of(SURVEYED_PLOT, TASK_PLOT)) {
                for (var pos : area) {
                    require(game.overworld().getBlockState(pos).is(Blocks.SMOOTH_STONE), "Missing edit at " + pos);
                }
            }
        });
    }

    private static Map<BlockPos, String> exclusions(JsonObject receipt) {
        var reasons = new HashMap<BlockPos, String>();
        for (var value : receipt.getAsJsonArray("excluded")) {
            var cell = value.getAsJsonObject();
            reasons.put(Values.point(cell, "at"), cell.get("reason").getAsString());
        }

        return reasons;
    }

    private static void requirePlotOwner(StdioClient mcp, BlockBox area, UUID owner, String state) {
        var args = new JsonObject();
        args.addProperty("op", "resume");
        args.add("area", Values.box(area));
        var resume = mcp.call("project", args.toString());
        require(resume.has("playerChanges") && resume.get("playerChanges").getAsInt() == 1
                && Values.point(resume.getAsJsonArray("changedPositions").get(0), "changedPositions")
                        .equals(area.min())
                && owner.toString().equals(resume.getAsJsonArray("changedBy").get(0).getAsString())
                && state.equals(resume.getAsJsonArray("changedStates").get(0).getAsString()),
                "Reopened plot did not remember the player's edit and its author: " + resume);
    }

    private static void verifyRemotePlot(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            UUID owner) {
        requirePlotSurvey(mcp, REMOTE_PLOT, "minecraft:air");
        requirePlotOwner(mcp, REMOTE_PLOT, owner, "minecraft:air");
        var part = Values.box(REMOTE_PLOT);
        part.addProperty("block", "smooth_stone");
        var parts = new JsonArray();
        parts.add(part);
        var build = new JsonObject();
        build.add("parts", parts);
        claimMain(context, mcp);
        build.add("protect", JsonParser.parseString("[{\"from\":[1537,264,-71]}]"));
        var receipt = mcp.call("build", build.toString());
        require(receipt.get("planned").getAsInt() == 2 && receipt.get("excludedTotal").getAsInt() == 1,
                "Remote task did not retain only the player's opening: " + receipt);
        var action = receipt.get("action").getAsString();
        var plannedChunk = remoteSnapshot(server);
        var settled = complete(context, mcp, action);
        requireRemoteReceipt(mcp, server, receipt, settled, plannedChunk, "complete", 2, 0);
        requireRemoteBlocks(server, Blocks.SMOOTH_STONE, Blocks.SMOOTH_STONE);

        part.addProperty("block", "stone_bricks");
        claimMain(context, mcp);
        var preview = mcp.call("build", build.toString());
        require(preview.get("phase").getAsString().equals("preview") && preview.get("planned").getAsInt() == 2,
                "Remote preview did not retain both editable neighbors: " + preview);
        plannedChunk = remoteSnapshot(server);
        var eviction = awaitRemoteUnload(context, server);
        action = preview.get("action").getAsString();
        settled = complete(context, mcp, action);
        requireRemoteReceipt(mcp, server, preview, settled, plannedChunk + eviction.transition(), "complete", 2, 0);
        eviction.verifyReplacement();
        requireRemoteBlocks(server, Blocks.STONE_BRICKS, Blocks.STONE_BRICKS);

        eviction = awaitRemoteUnload(context, server);
        var inverse = HistoryProbe.playerAction(context, "{\"op\":\"undo\",\"action\":\"" + action + "\"}");
        settled = await(context, mcp, inverse.get("action").getAsString());
        requireRemoteReceipt(mcp, server, inverse, settled, "unloaded before undo" + eviction.transition(), "complete",
                2, 0);
        eviction.verifyReplacement();
        requireRemoteBlocks(server, Blocks.SMOOTH_STONE, Blocks.SMOOTH_STONE);

        claimMain(context, mcp);
        mcp.reread(REMOTE_PLOT.min(), REMOTE_PLOT.max());
        var abaPreview = mcp.call("build", build.toString());
        require(abaPreview.get("planned").getAsInt() == 2, "Remote ABA preview omitted a neighbor: " + abaPreview);
        server.runOnServer(game -> {
            var level = game.overworld();
            var player = game.getPlayerList().getPlayers().getFirst();
            var position = REMOTE_PLOT.min().east();
            var neighbor = REMOTE_PLOT.max();
            require(player.gameMode.destroyBlock(position) && level.getBlockState(position).isAir(),
                    "Player could not remove the remote ABA block");
            player.gameMode.useItemOn(player, level, new ItemStack(Blocks.SMOOTH_STONE), InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(neighbor), Direction.WEST, neighbor, false));
            require(level.getBlockState(position).is(Blocks.SMOOTH_STONE),
                    "Player could not restore the remote ABA block");
        });

        eviction = awaitRemoteUnload(context, server);
        var rejected = mcp.raw("action", "{\"op\":\"present\"}");
        require(rejected.has("isError") && rejected.toString().contains("1538"),
                "Remote ABA did not invalidate the whole proposal at the edited position: " + rejected);
        eviction.verifyReplacement();
        discardDraft(context);
        requireRemoteBlocks(server, Blocks.SMOOTH_STONE, Blocks.SMOOTH_STONE);
        LOGGER.info("Atelier verified remote preview, undo and rejection after a same-material player change");
        RemoteChunkProbe.stop();
    }

    private static RemoteEviction awaitRemoteUnload(ClientGameTestContext context, TestServerContext server) {
        int flushes = 0;
        int nextFlush = 0;
        for (int ticks = 0; ticks < 200; ticks++) {
            if (!remoteLoaded(server)) {
                var eviction = RemoteChunkProbe.eviction;
                if (!RemoteChunkProbe.loaded && eviction != null) {
                    return eviction;
                }

                if (ticks >= nextFlush && flushes < 2) {
                    // Flush the normal unload queue once the remote chunk has lost its FULL ticket.
                    server.runOnServer(game -> game.overworld().getChunkSource().save(true));
                    flushes++;
                    nextFlush = ticks + 5;
                }
            }

            context.waitTick();
        }
        throw new AssertionError(
                "Remote chunk did not unload after " + flushes + " save flushes: " + remoteSnapshot(server));
    }

    private static String remoteSnapshot(TestServerContext server) {
        return server.computeOnServer(game -> {
            var level = game.overworld();
            var chunk = level.getChunkSource().getChunkNow(REMOTE_CHUNK.x, REMOTE_CHUNK.z);
            String tick = "tick=" + level.getGameTime() + " loadEventActive=" + RemoteChunkProbe.loaded;
            if (chunk == null) {
                return tick + " unloaded";
            }

            var section = chunk.getSection(chunk.getSectionIndex(REMOTE_PLOT.min().getY()));
            var states = new JsonArray();
            for (var pos : REMOTE_PLOT) {
                states.add(BlockStateParser.serialize(chunk.getBlockState(pos)));
            }

            return tick + " chunk=" + System.identityHashCode(chunk) + " section=" + System.identityHashCode(section)
                    + " states=" + states;
        });
    }

    private static final class RemoteChunkProbe {
        private static volatile WeakReference<ServerLevel> watched = new WeakReference<>(null);
        private static volatile boolean loaded;
        private static volatile RemoteEviction eviction;

        static {
            ServerChunkEvents.CHUNK_LOAD.register((level, chunk) -> update(level, chunk, true));
            ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> update(level, chunk, false));
        }

        static void track(ServerLevel level) {
            watched = new WeakReference<>(level);
            loaded = false;
            eviction = null;
        }

        static void stop() {
            watched.clear();
            eviction = null;
        }

        private static void update(ServerLevel level, LevelChunk chunk, boolean present) {
            if (watched.get() != level || !REMOTE_CHUNK.equals(chunk.getPos())) {
                return;
            }
            if (!present) {
                eviction = new RemoteEviction(chunk);
            } else if (eviction != null) {
                eviction.reloaded(chunk);
            }

            loaded = present;
        }
    }

    private record RemoteEviction(WeakReference<LevelChunk> chunk, WeakReference<LevelChunkSection> section,
            CompletableFuture<Boolean> replaced) {
        RemoteEviction(LevelChunk chunk) {
            this(new WeakReference<>(chunk), new WeakReference<>(sectionAtPlot(chunk)), new CompletableFuture<>());
        }

        void reloaded(LevelChunk replacement) {
            replaced.complete(chunk.get() != replacement && section.get() != sectionAtPlot(replacement));
        }

        String transition() {
            return ", after unload new chunk and section=" + replaced.getNow(null);
        }

        void verifyReplacement() {
            require(replaced.getNow(false), "Remote write did not use a newly loaded chunk and section" + transition());
        }

        private static LevelChunkSection sectionAtPlot(LevelChunk chunk) {
            return chunk.getSection(chunk.getSectionIndex(REMOTE_PLOT.min().getY()));
        }
    }

    private static JsonObject remoteDetails(StdioClient mcp, String action) {
        return mcp.call("action", "{\"op\":\"details\",\"action\":\"" + action + "\"}");
    }

    private static void requireRemoteReceipt(StdioClient mcp, TestServerContext server, JsonObject receipt,
            JsonObject settled, String plannedChunk, String phase, int changed, int skipped) {
        if (!phase.equals(settled.get("phase").getAsString()) || settled.get("changed").getAsInt() != changed
                || settled.get("skipped").getAsInt() != skipped || settled.get("unconfirmed").getAsInt() != 0) {
            var currentChunk = remoteSnapshot(server);
            var details = remoteDetails(mcp, receipt.get("action").getAsString());
            throw new AssertionError("Remote action expected " + phase + " with " + changed + " writes and " + skipped
                    + " conflicts. Receipt=" + receipt + ", settled=" + settled + ", details=" + details
                    + ", planning snapshot=" + plannedChunk + ", settlement snapshot=" + currentChunk);
        }
    }

    private static void requireRemoteBlocks(TestServerContext server, Block middle, Block last) {
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.getBlockState(REMOTE_PLOT.min()).isAir()
                    && level.getBlockState(REMOTE_PLOT.min().east()).is(middle)
                    && level.getBlockState(REMOTE_PLOT.max()).is(last),
                    "Remote readback changed the player's opening or diverged from the confirmed neighbors");
        });
    }

    private static JsonObject exclusionDetails(StdioClient mcp) {
        return mcp.call("action", """
                {"op":"details","action":"%s","options":{"offset":126,"limit":4}}
                """.formatted(ACTION_REQUEST));
    }

    private static JsonArray projectPage(StdioClient mcp, boolean prepare) {
        if (prepare) {
            for (char name = 'q'; name >= 'a'; name--) {
                mcp.call("project", """
                        {"op":"put","kind":"goal","name":"00-%c","area":{"from":[14,109,0]}}
                        """.formatted(name));
            }
        }
        var first = mcp.call("project", "{\"op\":\"list\",\"kind\":\"goal\"}");
        var page = new JsonArray();
        for (;;) {
            for (var value : first.getAsJsonArray("entries")) {
                var entry = value.getAsJsonObject();
                if (entry.get("name").getAsString().startsWith("00-")) {
                    page.add(entry);
                }
            }

            if (!first.has("nextOffset")) {
                break;
            }
            int offset = first.get("nextOffset").getAsInt();
            require(offset % 16 == 0, "Incomplete project page: " + first);
            first = mcp.call("project", "{\"op\":\"list\",\"kind\":\"goal\",\"offset\":" + offset + "}");
        }

        require(page.size() == 17, "Missing project entries across pages: " + page);
        for (int i = 0; i < page.size(); i++) {
            require(page.get(i).getAsJsonObject().get("name").getAsString().equals("00-" + (char) ('a' + i)),
                    "Project page did not follow stable name order: " + page);
        }

        return page;
    }

    private static void verifyOwnership(ClientGameTestContext context, StdioClient mcp) {
        var nearby = mcp.call("project", """
                {"op":"resume","area":{"from":[13,109,0],"to":[17,109,0]}}
                """);
        var positions = nearby.getAsJsonArray("changedPositions");
        var states = nearby.getAsJsonArray("changedStates");
        require(positions.size() == 3 && states.size() == positions.size(), "Missing resumed hand edits: " + nearby);
        var changes = new HashMap<BlockPos, String>();
        for (int i = 0; i < positions.size(); i++) {
            changes.put(Values.point(positions.get(i), "changedPositions"), states.get(i).getAsString());
        }

        var expected = Map.of(MANUAL_POSITION, "minecraft:gold_block", MANUAL_POSITION.east(), "minecraft:air",
                MANUAL_POSITION.west(), "minecraft:stone_bricks");
        for (var entry : expected.entrySet()) {
            String actual = changes.get(entry.getKey());
            require(entry.getValue().equals(actual), "Resumed hand edit at " + entry.getKey() + " should be "
                    + entry.getValue() + " but was " + actual + ": " + changes);
        }

        String edit = """
                {"parts":[{"from":[13,109,0],"to":[17,109,0],"block":"smooth_stone"}]}
                """;
        claimMain(context, mcp);
        // Reopening drops the old reader's acknowledgements, including its own two untouched writes.
        // Only the three positions checked above have a recorded player edit.
        mcp.expectChanged(edit, ACTION_AREA.min(), ACTION_AREA.max(), MANUAL_POSITION, MANUAL_POSITION.east(),
                MANUAL_POSITION.west());
        mcp.reread(ACTION_AREA.min(), ACTION_AREA.min());
        mcp.reread(ACTION_AREA.max(), ACTION_AREA.max());
        mcp.reread(MANUAL_POSITION.east(), MANUAL_POSITION.east());
        mcp.expectChanged(edit, MANUAL_POSITION, MANUAL_POSITION.west());
        mcp.reread(MANUAL_POSITION.west(), MANUAL_POSITION);
        var fresh = mcp.call("build", edit);
        require(fresh.get("planned").getAsInt() == 5 &&
                complete(context, mcp, fresh.get("action").getAsString()).get("changed").getAsInt() == 5,
                "Reopened targets should be writable after rereading all changes");
    }

    private static void prepareNamedProtection(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : OWNERSHIP_PLOT) {
                require(level.getBlockState(pos).isAir(), "Named protection fixture is occupied at " + pos);
            }

            require(level.setBlock(OWNERSHIP_PLOT.min().east(), Blocks.COBBLESTONE.defaultBlockState(),
                    Block.UPDATE_CLIENTS),
                    "Could not seed the block the player will remove");
        });
        require(!namedProtectionChunkLoaded(server), "Remote protection fixture must start unloaded");
        putProjectEntry(mcp, "protect", OWNERSHIP_PROTECTION, "Keep this unsurveyed plot.", "active", OWNERSHIP_PLOT,
                "{}");
        long started = System.nanoTime();
        putProjectEntry(mcp, "protect", "remote", "Keep this distant plot.", "active", REMOTE_PROTECTION, "{}");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        LOGGER.info("Atelier registered a {} x {} x {} protection in {} ms (including tool round trip)",
                REMOTE_PROTECTION.sizeX(), REMOTE_PROTECTION.sizeY(), REMOTE_PROTECTION.sizeZ(), elapsedMs);
        require(!namedProtectionChunkLoaded(server), "Registering the named protection loaded its distant chunk");
        context.waitTicks(10);
        require(!namedProtectionChunkLoaded(server),
                "Registering or leaving the project loaded its distant protection");
    }

    private static void editNamedProtection(ClientGameTestContext context, TestServerContext server) {
        require(!namedProtectionChunkLoaded(server), "Restoring a named protection loaded its distant chunk");
        server.runOnServer(game -> {
            var level = game.overworld();
            var cleared = OWNERSHIP_PLOT.min().east();
            require(level.getBlockState(cleared).is(Blocks.COBBLESTONE)
                    && game.getPlayerList().getPlayers().getFirst().gameMode.destroyBlock(cleared),
                    "The player did not clear the unsurveyed named protection");
            require(level.setBlock(OWNERSHIP_PLOT.min().east(2), Blocks.STONE.defaultBlockState(),
                    Block.UPDATE_CLIENTS),
                    "Could not simulate a non-player change inside the protection");
        });

        SiteAuditTest.manualEdit(context, OWNERSHIP_PLOT.min(), Blocks.GOLD_BLOCK);
    }

    private static void verifyNamedProtectionOwnership(ClientGameTestContext context, TestServerContext server,
            StdioClient mcp, UUID owner) {

        require(getProjectEntry(mcp, "protect", "remote").getAsJsonObject("area")
                .equals(Values.box(REMOTE_PROTECTION)),
                "The distant protection bounds changed across reopen");
        var placed = OWNERSHIP_PLOT.min();
        var cleared = placed.east();
        var kept = OWNERSHIP_PLOT.max();
        requirePlotOwner(mcp, BlockBox.of(placed), owner, "minecraft:gold_block");
        requirePlotOwner(mcp, BlockBox.of(cleared), owner, "minecraft:air");
        mcp.changeProtection("""
                {"op":"put","kind":"protect","name":"%s","note":"Keep only the far end.","state":"active","area":%s}
                """.formatted(OWNERSHIP_PROTECTION, Values.box(BlockBox.of(kept))));

        var part = Values.box(OWNERSHIP_PLOT);
        part.addProperty("block", "diamond_block");
        var build = new JsonObject();
        var parts = new JsonArray();
        parts.add(part);
        build.add("parts", parts);
        claimMain(context, mcp);
        mcp.expectChanged(build.toString(), placed, cleared);
        mcp.reread(placed, cleared);
        var afterShrink = mcp.call("build", build.toString());
        require(afterShrink.get("planned").getAsInt() == 4
                && exclusions(afterShrink).equals(Map.of(kept, "project protection")),
                "Fresh read must retain the explicit protection: " + afterShrink);
        require(complete(context, mcp, afterShrink.get("action").getAsString()).get("changed").getAsInt() == 4,
                "Unprotected targets were not built");
        mcp.changeProtection("{\"op\":\"remove\",\"kind\":\"protect\",\"name\":\"" + OWNERSHIP_PROTECTION + "\"}");
        claimMain(context, mcp);

        var afterRemoval = mcp.call("build", build.toString());
        require(afterRemoval.get("planned").getAsInt() == 1 &&
                complete(context, mcp, afterRemoval.get("action").getAsString()).get("changed").getAsInt() == 1,
                "Removing the explicit protection did not allow construction");
        server.runOnServer(game -> {
            for (var pos : OWNERSHIP_PLOT) {
                require(game.overworld().getBlockState(pos).is(Blocks.DIAMOND_BLOCK), "Missing edit at " + pos);
            }
        });

        require(!namedProtectionChunkLoaded(server), "Local work loaded the untouched remote protection");

    }

    private static boolean namedProtectionChunkLoaded(TestServerContext server) {
        var center = REMOTE_PROTECTION.min().offset(REMOTE_PROTECTION.sizeX() / 2, 0, REMOTE_PROTECTION.sizeZ() / 2);
        var chunks = List.of(new ChunkPos(REMOTE_PROTECTION.min()), new ChunkPos(center),
                new ChunkPos(REMOTE_PROTECTION.max()));
        return server.computeOnServer(game -> {
            var source = game.overworld().getChunkSource();
            return chunks.stream().anyMatch(chunk -> source.getChunkNow(chunk.x, chunk.z) != null);
        });
    }

    private static Path connect(ClientGameTestContext context, AtelierSession session) {
        return context.computeOnClient(client -> {
            session.join(client.level);
            session.disconnect();
            try {
                session.connectMcp();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            return session.descriptor().toAbsolutePath();
        });
    }

    private static JsonObject putProjectEntry(
            StdioClient mcp,
            String kind,
            String name,
            String note,
            String state,
            BlockBox area,
            String data) {
        JsonObject args = new JsonObject();
        args.addProperty("op", "put");
        args.addProperty("kind", kind);
        args.addProperty("name", name);
        args.addProperty("note", note);
        args.addProperty("state", state);
        if (area != null) {
            args.add("area", Values.box(area));
        }

        args.add("data", JsonParser.parseString(data));
        return kind.equals("protect") ? mcp.changeProtection(args.toString()) : mcp.call("project", args.toString());
    }

    private static JsonObject getProjectEntry(StdioClient mcp, String kind, String name) {
        return mcp.call("project", """
                {"op":"get","kind":"%s","name":"%s"}
                """.formatted(kind, name));
    }

    private static JsonObject actionStatus(StdioClient mcp) {
        return mcp.call("action", """
                {"op":"status","action":"%s"}
                """.formatted(ACTION_REQUEST));
    }

    private static JsonObject await(ClientGameTestContext context, StdioClient mcp, String action) {
        for (int i = 0; i < 40; i++) {
            JsonObject status = mcp.call("action", """
                    {"op":"status","action":"%s"}
                    """.formatted(action));
            String phase = status.get("phase").getAsString();
            if (!phase.equals("queued") && !phase.equals("running")) {
                return status;
            }

            context.waitTicks(2);
        }
        throw new AssertionError("Saved test action did not finish: " + action);
    }

    private static void assertUndoUnavailable(ClientGameTestContext context, StdioClient mcp) {
        String input = "{\"op\":\"undo\",\"action\":\"%s\"}".formatted(ACTION_REQUEST);
        require(mcp.rejectedAction(input).has("isError"), "Model gained access to archived undo");
        var error = HistoryProbe.playerAction(context, input);
        require(Values.text(error, "error", "").contains("No recoverable history for this action")
                && !error.has("action") && !error.has("conflict"),
                "Expected unavailable history without a new action or world conflicts: " + error);
    }

    private static void require(boolean pass, String reason) {
        if (!pass) {
            throw new AssertionError(reason);
        }
    }
}
