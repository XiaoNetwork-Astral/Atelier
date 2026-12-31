package me.bluefunny.atelier.test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLHandshakeException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.AtelierSession.RewindScope;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

final class ApiRecoveryTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiRecoveryTest.class);
    private static final int PLANNED = 8;
    private static final int STOP_AFTER = 2;
    private static final int RECOVERY_INTERVAL = 200;
    private static final int PRIVACY_INTERVAL = 80;
    private static final String REQUEST = "Build the eight-cell quartz strip in the recovery fixture.";
    private static final String RESUME = "Check the existing action and retry the original request number.";
    private static final String FAILED_QUEUE = "Queued while the inference retry was pending.";
    private static final String RECOVERED = "I found the stopped action and recovered its receipt.";
    private static final String BEFORE_STOP = "Read the result of the rewind.";
    private static final String STOPPED_QUEUE = "Queued before stopping the rewind review.";
    private static final String STOPPED_PENDING = "Still pending when the rewind review was stopped.";
    private static final String STOPPED_EDIT = "Keep this edit only as a draft.";
    private static final String AFTER_STOP = "Check the result without making any changes.";
    private static final String STOPPED_REPLY = "No changes were requested.";
    private static final String REVIEW_REMAINDER = "Present the unaffected block for manual review.";

    private ApiRecoveryTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var start = world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var chunk = server.getPlayerList().getPlayers().getFirst().chunkPosition();
            var from = new BlockPos(chunk.getMinBlockX() + 2, level.getMaxY() - 4, chunk.getMinBlockZ() + 2);
            for (int i = 0; i < PLANNED; i++) {
                require(level.getBlockState(from.east(i)).isAir(), "API fixture cell occupied: " + from.east(i));
            }

            return from;
        });
        String id = UUID.randomUUID().toString();
        // The server may split a two-cell pace. Stop after two acknowledged single-cell steps.
        String build = buildRequest(start, id, RECOVERY_INTERVAL);

        var session = AtelierClient.session();
        context.waitFor(c -> !session.anchors().hasLocks(), 240);
        int area = context.computeOnClient(c -> {
            session.anchors().clear();
            session.anchors().add(start);
            session.anchors().extend(start.east(PLANNED - 1));
            return session.anchors().lastId();
        });
        boolean automatic = context.computeOnClient(c -> session.design().automatic());
        var model = new RecoveryModel(build, id, area, start, true);
        String status = actionArgs("status", id);
        String details = actionArgs("details", id);

        try {
            context.runOnClient(client -> session.connectApi(model));
            HistoryProbe.awaitSite(context, true);
            int previousCount = query(context, "action", "{\"op\":\"list\"}").get("total").getAsInt();
            require(previousCount == 0, "The new recovery conversation inherited earlier actions");
            long displayStart = context.computeOnClient(client -> {
                session.design().automatic(true);
                require(session.send(REQUEST), "The API did not accept the build request");
                require(session.status().endsWith(I18n.get("atelier.thinking")),
                        "Unexpected initial API timer: " + session.status() + " after " + model.step + " requests");
                // Age only the display timestamp, keeping the model and server on their normal schedules.
                long timestamp = System.nanoTime() - TimeUnit.SECONDS.toNanos(38);
                try {
                    var startTime = session.getClass().getDeclaredField("apiTurnStartedNanos");
                    startTime.setAccessible(true);
                    startTime.setLong(session, timestamp);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError("Could not simulate a long API turn", failure);
                }

                require(session.status().endsWith(I18n.get("atelier.api.elapsed", 38)), "API elapsed time missing");
                return timestamp;
            });
            var end = start.east(PLANNED - 1);
            context.waitFor(client -> model.accepted != null && placed(client, start, end), 120 + RECOVERY_INTERVAL);
            boolean forward = context
                    .computeOnClient(client -> client.level.getBlockState(start).is(Blocks.QUARTZ_BLOCK));
            requireRunningBatch(context, status, id);
            context.runOnClient(client -> {
                long before = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - displayStart);
                String label = session.status();
                long after = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - displayStart);
                require(label.contains(I18n.get("atelier.thinking"))
                        && (label.endsWith(I18n.get("atelier.api.elapsed", before))
                                || label.endsWith(I18n.get("atelier.api.elapsed", after))),
                        "The next model request reset the turn timer: " + label);
                session.draft("Unsubmitted recovery note");
                model.outage.completeExceptionally(new IOException("Fixture outage"));
            });
            context.waitFor(client -> model.step == 7, 100);
            context.runOnClient(client -> {
                require(session.busy() && session.send(FAILED_QUEUE), "Could not queue during the inference retry");
                model.failedRetry.completeExceptionally(new SSLHandshakeException("Fixture TLS failure"));
            });

            context.waitFor(client -> !session.busy() && session.link().idle()
                    && session.status().contains(I18n.get("atelier.failed", "SSLHandshakeException")), 80);
            var stopped = query(context, "action", status);
            requireReceipt(stopped, id, "stopped");
            var recorded = query(context, "action", details);
            String attribution = Values.required(recorded, "agent");
            require(recorded.entrySet().containsAll(stopped.entrySet())
                    && attribution.startsWith("API-") && !attribution.contains("@"),
                    "Action details differ from the stopped summary or the API attribution: " + recorded);

            context.runOnClient(client -> {
                require(model.step == 7 && !session.status().contains(I18n.get("atelier.thinking")),
                        "Terminal API failure retried again or still looks active");
                require(session.draft().equals("Unsubmitted recovery note"),
                        "A provider outage cleared the unsent player draft");
                require(session.lines().stream().filter(Line::player).filter(line -> line.text().equals(REQUEST))
                        .count() == 1, "Inference recovery replayed the player line");
                requireUndelivered(session, FAILED_QUEUE);
                require(session.send(RESUME), "The new player message did not reach the recovered API");
                require(session.status().endsWith(I18n.get("atelier.thinking")),
                        "New API turn inherited the old timer");
            });
            context.waitFor(client -> !session.busy() && session.lines().getLast().text().equals(RECOVERED), 100);
            context.runOnClient(client -> {
                require(model.step == 11 && !session.status().contains(I18n.get("atelier.thinking")),
                        "Recovery duplicated an inference or still looks active");
                require(session.draft().equals("Unsubmitted recovery note"),
                        "Explicit recovery consumed an unrelated unsent draft");
                require(recorded.equals(model.recovered) && stopped.equals(model.retry),
                        "Resumed API returned different details or receipt: " + model.recovered + " / " + model.retry);
            });

            require(recorded.equals(query(context, "action", details)), "Retry rewrote the stopped action");
            checkHistoryViews(context, area, id, stopped, recorded, true);
            int afterRetry = query(context, "action", "{\"op\":\"list\"}").get("total").getAsInt();
            require(afterRetry == previousCount + 1, "Expected exactly one API action, got " + afterRetry);

            context.runOnClient(c -> require(!session.design().hasDraft(),
                    "A receipt replay opened an empty draft after the model finished"));
            context.waitFor(c -> !session.anchors().hasLocks(), 100);
            verifyWrittenCells(world, start, forward, stopped, recorded);
            HistoryProbe.awaitVerified(context);
            var line = requestLine(context);
            var available = context.computeOnClient(c -> session.checkWorkRewind(line));
            context.waitFor(c -> available.isDone(), 180);
            require(available.join().scope() == RewindScope.WORK && available.join().conflicts() == 0,
                    "A stopped build must offer only world rewind");
            verifyWrittenCells(world, start, forward, stopped, recorded);

            var rewind = context.computeOnClient(c -> session.rewind(line, false, available.join()));
            context.waitFor(c -> rewind.isDone(), 240);
            require(rewind.join() == 0, "The verified API batch could not be rewound");
            context.runOnClient(c -> require(session.lines().contains(line) && !session.design().hasDraft(),
                    "World-only rewind truncated the chat or recreated the draft"));
            checkHeldQueueStop(context, session, model);

            String originalScope = HistoryProbe.scope(context);
            HistoryProbe.startFreshConversation(context);
            require(!originalScope.equals(HistoryProbe.scope(context)), "The API history check reused its old scope");
            var ownHistory = query(context, "action", details);
            requireReceipt(ownHistory, id, "stopped");
            checkHistoryViews(context, area, id, query(context, "action", status), ownHistory, false);
            require(ownHistory.get("changes").equals(recorded.get("changes"))
                    && attribution.equals(Values.required(ownHistory, "agent"))
                    && Values.required(ownHistory, "source").equals(Values.required(recorded, "source")),
                    "The new conversation lost the owner's readable live history: " + ownHistory);
            var rejected = HistoryProbe.playerAction(context, actionArgs("undo", id));
            require(rejected.has("error") && !rejected.has("action") && !rejected.has("conflict"),
                    "Reading history transferred permission to undo it: " + rejected);
            context.waitFor(c -> !session.anchors().hasLocks(), 100);
            context.runOnClient(c -> {
                var region = session.anchors().find(area);
                session.anchors().permission(region, Permission.DENY);
                require(session.anchors().permission(region) == Permission.DENY, "History area was not hidden");
            });
            context.waitFor(c -> session.link().idle(), 100);
            var hidden = query(context, "action", details);
            var unknown = query(context, "action", actionArgs("details", UUID.randomUUID().toString()));
            require(hidden.has("error") && hidden.equals(unknown),
                    "History revealed a receipt after its read permission was withdrawn: " + hidden);
            verifyStrip(world, start, forward, 0);
        } finally {
            context.runOnClient(client -> {
                session.disconnect();
                session.draft("");
                session.design().automatic(automatic);
                session.anchors().clear();
            });
        }

        checkPrivacyStop(context, world, start);
        checkApprovalRevocation(context, world, start);

        LOGGER.info("Atelier standard API outage stopped action {} after {}/{} real game writes."
                + " The next player message read the saved details and replayed the same number after simulated"
                + " inference failure. The world-only rewind restored those writes.", id, STOP_AFTER, PLANNED);
    }

    private static void checkHeldQueueStop(ClientGameTestContext context, AtelierSession session, RecoveryModel model) {
        context.runOnClient(client -> {
            require(session.send(BEFORE_STOP), "Could not start the rewind review");
            require(session.busy() && session.send(STOPPED_QUEUE), "Could not queue behind the rewind review");
            var edit = session.editQueued(false);
            require(edit != null && edit.active() && edit.text().equals(STOPPED_QUEUE) && session.queued().isEmpty(),
                    "Editing did not immediately withdraw the pending instruction");
            String draft = session.draft();
            require(draft.equals("Unsubmitted recovery note"), "The ordinary recovery draft was already lost");
            session.draft("");
            edit.text(STOPPED_EDIT);
            require(edit.valid() && session.send(STOPPED_PENDING) && session.queued().size() == 1
                    && session.queued().getFirst().text().equals(STOPPED_PENDING),
                    "Editing did not leave later pending input independent");
            session.interrupt();
            require(!edit.active() && !edit.finish(true) && session.draft().equals(STOPPED_EDIT),
                    "Stopping did not retire the edit and preserve its latest text as the draft");
            requireUndelivered(session, STOPPED_QUEUE);
            requireUndelivered(session, STOPPED_PENDING);
            require(model.step == 12 && !session.busy(), "Stopping restarted a withdrawn or pending request");
            session.draft(draft);
        });
        context.waitFor(client -> session.link().idle(), 100);
        context.runOnClient(client -> require(session.send(AFTER_STOP), "Could not send fresh input after stopping"));
        context.waitFor(client -> model.step == 13 && !session.busy()
                && session.lines().stream().anyMatch(line -> !line.player() && line.text().equals(STOPPED_REPLY)), 100);
        context.runOnClient(client -> {
            requireUndelivered(session, STOPPED_QUEUE);
            requireUndelivered(session, STOPPED_PENDING);
            require(session.draft().equals("Unsubmitted recovery note"),
                    "Fresh input after stop replaced the independent draft");
        });
    }

    private static void requireUndelivered(AtelierSession session, String text) {
        require(session.queued().isEmpty() && session.lines().stream().filter(line -> line.player()
                && line.text().equals(text) && !line.delivered()
                && line.statusText().equals(I18n.get("atelier.undelivered"))).count() == 1,
                "Missing undelivered player message: " + text);
    }

    private static void checkPrivacyStop(ClientGameTestContext context, TestSingleplayerContext world, BlockPos start) {
        var session = AtelierClient.session();
        var end = start.east(PLANNED - 1);
        String id = UUID.randomUUID().toString();
        int area = context.computeOnClient(c -> {
            session.anchors().add(start);
            session.anchors().extend(end);
            return session.anchors().lastId();
        });
        boolean automatic = context.computeOnClient(c -> session.design().automatic());
        var model = new RecoveryModel(buildRequest(start, id, PRIVACY_INTERVAL), id, area, start, false);
        var status = actionArgs("status", id);
        var details = actionArgs("details", id);
        try {
            context.runOnClient(c -> session.connectApi(model));
            HistoryProbe.awaitSite(context, true);
            context.waitFor(c -> session.ready() && session.link().idle(), 100);
            context.runOnClient(c -> {
                session.design().automatic(true);
                require(session.send(REQUEST), "The API did not accept the privacy fixture");
            });
            context.waitFor(c -> !session.busy() && placed(c, start, end), 200 + PRIVACY_INTERVAL);
            boolean forward = context.computeOnClient(c -> c.level.getBlockState(start).is(Blocks.QUARTZ_BLOCK));
            requireRunningBatch(context, status, id);

            try {
                // Exercise server-side revocation independently of the owner's selection controls.
                var terminal = HistoryProbe.restrictRunningAction(context, id, BlockBox.of(start, end));
                requireRedacted(context, terminal);
                var hidden = query(context, "action", details);
                require(hidden.has("error"), "A running privacy change still exposed the stopped action: " + hidden);
                context.waitFor(c -> !session.anchors().hasLocks(), 160);
                HistoryProbe.awaitVerified(context);
                context.runOnClient(c -> require(session.connected(), "Privacy stop disconnected the conversation"));
                context.waitTicks(PRIVACY_INTERVAL + 1);
                verifyStrip(world, start, forward, STOP_AFTER);
            } finally {
                HistoryProbe.privateArea(context, null);
            }

            var stopped = query(context, "action", status);
            var recorded = query(context, "action", details);
            requireReceipt(stopped, id, "stopped");
            verifyWrittenCells(world, start, forward, stopped, recorded);
            var line = requestLine(context);
            var rewind = context.computeOnClient(c -> session.checkWorkRewind(line));
            context.waitFor(c -> rewind.isDone(), 180);
            require(rewind.join().scope() == RewindScope.WORK && rewind.join().conflicts() == 0,
                    "The redacted terminal left the stopped conversation unable to rewind");
            checkHistoryViews(context, area, id, stopped, recorded, true);

            var accepted = HistoryProbe.playerAction(context, actionArgs("undo", id));
            String inverse = Values.required(accepted, "action");
            require(!inverse.equals(id), "Undo reused the original action ID");
            var done = context.computeOnClient(c -> session.link().waitForAction(inverse));
            context.waitFor(c -> done.isDone(), 180);
            var inverseStatus = done.join();
            var inverseDetails = query(context, "action", actionArgs("details", inverse));
            var inverseChanges = inverseDetails.getAsJsonArray("changes");
            require("complete".equals(Values.text(inverseStatus, "phase", ""))
                    && inverseStatus.get("changed").getAsInt() == STOP_AFTER
                    && inverseChanges != null && inverseChanges.size() == STOP_AFTER,
                    "Same-conversation undo did not record the actual reversal: " + inverseDetails);
            for (var change : recorded.getAsJsonArray("changes")) {
                var written = change.getAsJsonObject();
                var restored = new JsonObject();
                restored.add("at", written.get("at"));
                restored.add("from", written.get("to"));
                restored.add("to", written.get("from"));
                require(inverseChanges.contains(restored), "Undo detail missed restored cell: " + restored);
            }
            checkHistoryViews(context, area, inverse, inverseStatus, inverseDetails, false);
            var list = query(context, "action", "{\"op\":\"list\"}");
            checkHistoryRow(list, "actions", inverse, false);
            var rejected = HistoryProbe.playerAction(context, actionArgs("undo", inverse));
            require(rejected.has("error") && !rejected.has("action") && !rejected.has("conflict"),
                    "The inverse action was accepted as a new undo source: " + rejected);
            verifyStrip(world, start, forward, 0);
        } finally {
            context.runOnClient(c -> {
                session.disconnect();
                session.design().automatic(automatic);
                session.anchors().clear();
            });
        }
    }

    private static void checkApprovalRevocation(ClientGameTestContext context, TestSingleplayerContext world,
            BlockPos origin) {
        var session = AtelierClient.session();
        var min = origin.offset(-2, -4, -2);
        // This action alone exceeds the approval scanner's 1,024-cell range.
        var withdrawn = BlockBox.of(min, min.offset(15, 7, 15));
        // A directly adjacent action observes the withdrawn draft as a connection input.
        var surviving = min.east(17);
        verifyApprovalWorld(world, withdrawn, surviving);

        var regions = context.computeOnClient(c -> {
            require(session.anchors().add(min) && session.anchors().extend(withdrawn.max()),
                    "Could not select the multi-range approval fixture");
            int large = session.anchors().lastId();
            require(session.anchors().add(surviving), "Could not select the independent approval cell");
            return new int[]{large, session.anchors().lastId()};
        });
        boolean automatic = context.computeOnClient(c -> session.design().automatic());
        var model = new ApprovalModel(withdrawn, surviving, regions);
        try {
            context.runOnClient(c -> session.connectApi(model));
            HistoryProbe.awaitSite(context, true);
            context.waitFor(c -> session.ready() && session.link().idle(), 100);
            context.runOnClient(c -> {
                session.design().automatic(true);
                require(session.send("Prepare the two approval fixtures."), "The API rejected the approval fixture");
            });
            context.waitFor(c -> model.staged.isDone(), 240);
            model.staged.join();
            context.runOnClient(c -> {
                require(session.design().size() == ApprovalModel.LARGE + 1 && session.design().projected(),
                        "Both designs must have complete projection data before approval");
                requireApprovalPreviews(model, true, true);
            });

            try {
                var terminal = HistoryProbe.restrictApproval(context, world.getServer(), model.withdrawnId, withdrawn,
                        () -> context.runOnClient(c -> model.releaseApproval()), model.cancelled,
                        () -> requireSurvivingDesign(session, model));
                requireRedacted(context, terminal);
                verifyApprovalWorld(world, withdrawn, surviving);
            } finally {
                HistoryProbe.privateArea(context, null);
            }

            var stopped = query(context, "action", actionArgs("status", model.withdrawnId));
            require("stopped".equals(Values.text(stopped, "phase", "")) && stopped.get("processed").getAsInt() == 0
                    && stopped.get("changed").getAsInt() == 0, "The hidden draft crossed into execution: " + stopped);
            context.runOnClient(c -> {
                session.design().automatic(false);
                require(session.send(REVIEW_REMAINDER), "The player could not request the surviving draft");
            });
            context.waitFor(c -> model.reviewed.isDone()
                    && (model.reviewed.isCompletedExceptionally() || session.design().canApprove()), 160);
            model.reviewed.join();
            context.runOnClient(c -> requireApprovalPreviews(model, false, false));
            var preview = query(context, "action", actionArgs("status", model.survivingId));
            require("preview".equals(Values.text(preview, "phase", "")) && preview.get("planned").getAsInt() == 1,
                    "Re-presenting the independent action changed or replaced it: " + preview);
            verifyApprovalWorld(world, withdrawn, surviving);

            context.runOnClient(c -> session.design().discard());
            context.waitFor(c -> !session.design().hasDraft() && !session.design().projected()
                    && !session.anchors().hasLocks() && session.link().idle(), 100);
            verifyApprovalWorld(world, withdrawn, surviving);
        } finally {
            context.runOnClient(c -> {
                session.disconnect();
                session.design().automatic(automatic);
                session.anchors().clear();
            });
        }
    }

    private static void requireSurvivingDesign(AtelierSession session, ApprovalModel model) {
        var design = session.design();
        boolean automatic = design.automatic();
        boolean locked = design.locked();
        int size = design.size();
        boolean projected = design.projected();
        boolean draft = design.hasDraft();
        boolean connected = session.connected();
        require(automatic && !locked && size == 1 && projected && draft && connected,
                ("Incorrect design after approval cancellation: automatic=%b, locked=%b, size=%d, projected=%b, "
                        + "hasDraft=%b, connected=%b").formatted(automatic, locked, size, projected, draft, connected));
        requireApprovalPreviews(model, false, true);
    }

    private static void requireApprovalPreviews(ApprovalModel model, boolean withdrawnPresent, boolean automatic) {
        try {
            var field = PreviewRenderer.class.getDeclaredField("previews");
            field.setAccessible(true);
            var rendered = (Map<?, ?>) field.get(PreviewTest.liveRenderer());
            boolean withdrawn = rendered.keySet().stream().anyMatch(key -> model.withdrawnId.equals(key)
                    || key.toString().startsWith(model.withdrawnId + "/"));
            var surviving = rendered.get(model.survivingId);
            require(withdrawn == withdrawnPresent && surviving != null,
                    "Incorrect renderer state: withdrawn=%b (expected %b), surviving=%b"
                            .formatted(withdrawn, withdrawnPresent, surviving != null));
            if (automatic) {
                var visibility = surviving.getClass().getDeclaredMethod("projectionVisible");
                visibility.setAccessible(true);
                require(!Boolean.TRUE.equals(visibility.invoke(surviving)),
                        "Automatic approval exposed the construction projection");
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not inspect the live approval projections", failure);
        }
    }

    private static void requireRedacted(ClientGameTestContext context, JsonObject terminal) {
        require(terminal.keySet().equals(Set.of("action", "agent", "personal", "phase", "redacted"))
                && Values.flag(terminal, "personal", false) && Values.flag(terminal, "redacted", false)
                && Values.required(terminal, "agent").endsWith("@" + HistoryProbe.scope(context)),
                "The server sent an unredacted or unroutable terminal: " + terminal);
    }

    private static void verifyApprovalWorld(TestSingleplayerContext world, BlockBox withdrawn, BlockPos surviving) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (var pos : withdrawn) {
                require(level.getBlockState(pos).isAir(), "Approval changed the private fixture at " + pos);
            }
            require(level.getBlockState(surviving).isAir(), "Approval wrote the unaffected cell prematurely");
        });
    }

    private static Line requestLine(ClientGameTestContext context) {
        return context.computeOnClient(c -> AtelierClient.session().lines().reversed().stream()
                .filter(entry -> entry.player() && REQUEST.equals(entry.text())).findFirst().orElseThrow());
    }

    private static boolean placed(Minecraft client, BlockPos start, BlockPos end) {
        return client.level.getBlockState(start.east(STOP_AFTER - 1)).is(Blocks.QUARTZ_BLOCK)
                || client.level.getBlockState(end.west(STOP_AFTER - 1)).is(Blocks.QUARTZ_BLOCK);
    }

    private static void requireRunningBatch(ClientGameTestContext context, String status, String id) {
        var running = query(context, "action", status);
        for (int attempt = 0; attempt < 8 && running.get("processed").getAsInt() < STOP_AFTER; attempt++) {
            running = query(context, "action", status);
        }

        requireReceipt(running, id, "running");
    }

    private static String buildRequest(BlockPos start, String id, int interval) {
        return """
                {"label":"Standard API recovery","options":{"pace":1,"interval":%d,"request":"%s"},
                 "parts":[{"block":"minecraft:quartz_block","from":%s,"to":%s}]}
                """.formatted(interval, id, Values.point(start), Values.point(start.east(PLANNED - 1)));
    }

    private static void checkHistoryViews(ClientGameTestContext context, int region, String id, JsonObject status,
            JsonObject details, boolean undo) {
        checkAvailability(status, id, undo);
        checkAvailability(details, id, undo);
        checkHistoryRow(query(context, "project", "{\"op\":\"history\",\"region\":" + region + "}"),
                "history", id, undo);
        checkHistoryRow(query(context, "project", "{\"op\":\"resume\",\"region\":" + region + "}"),
                "recent", id, undo);
    }

    private static void checkHistoryRow(JsonObject page, String field, String id, boolean undo) {
        var rows = page.getAsJsonArray(field);
        require(rows != null, "Missing " + field + " history rows: " + page);
        for (var item : rows) {
            var row = item.getAsJsonObject();
            if (id.equals(Values.text(row, "action", ""))) {
                checkAvailability(row, id, undo);
                return;
            }
        }
        throw new AssertionError("Missing " + id + " in " + field + ": " + page);
    }

    private static void checkAvailability(JsonObject action, String id, boolean undo) {
        require(id.equals(Values.text(action, "action", "")) && Values.flag(action, "changesAvailable", false)
                && action.has("undoAvailable") && action.get("undoAvailable").getAsBoolean() == undo,
                "Incorrect history capability for " + id + ": " + action);
    }

    private static void verifyWrittenCells(TestSingleplayerContext world, BlockPos start, boolean forward,
            JsonObject status, JsonObject details) {
        var first = forward ? start : start.east(PLANNED - 1);
        var last = Values.point(first.east(forward ? STOP_AFTER - 1 : 1 - STOP_AFTER));
        var expected = JsonParser.parseString("""
                [{"at":%s,"from":"minecraft:air","to":"minecraft:quartz_block"},
                 {"at":%s,"from":"minecraft:air","to":"minecraft:quartz_block"}]
                """.formatted(Values.point(first), last));
        require(expected.equals(details.get("changes")) && !details.has("nextOffset")
                && last.equals(status.get("lastChanged")), "Unexpected confirmed API changes: " + details);
        verifyStrip(world, start, forward, STOP_AFTER);
    }

    private static void verifyStrip(TestSingleplayerContext world, BlockPos start, boolean forward, int written) {
        var first = forward ? start : start.east(PLANNED - 1);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (int i = 0; i < PLANNED; i++) {
                var pos = first.east(forward ? i : -i);
                var state = level.getBlockState(pos);
                require(i < written ? state.is(Blocks.QUARTZ_BLOCK) : state.isAir(),
                        "API history does not match the world at " + pos + ": " + state);
            }
        });
    }

    private static JsonObject query(ClientGameTestContext context, String tool, String args) {
        var result = context.computeOnClient(client -> AtelierClient.session().link()
                .call("atelier_" + tool, JsonParser.parseString(args).getAsJsonObject()));
        context.waitFor(client -> result.isDone(), 60);
        return result.join();
    }

    private static String actionArgs(String operation, String id) {
        return "{\"op\":\"%s\",\"action\":\"%s\"}".formatted(operation, id);
    }

    private static void requireReceipt(JsonObject receipt, String id, String phase) {
        require(id.equals(Values.text(receipt, "action", "")) && phase.equals(Values.text(receipt, "phase", ""))
                && receipt.get("planned").getAsInt() == PLANNED
                && receipt.get("processed").getAsInt() == STOP_AFTER
                && receipt.get("changed").getAsInt() == STOP_AFTER
                && receipt.get("unconfirmed").getAsInt() == 0 && receipt.get("skipped").getAsInt() == 0,
                "Expected " + phase + " API receipt after two confirmed writes: " + receipt);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class ApprovalModel implements ModelConnection {
        private static final int LARGE = 16 * 8 * 16;
        final String withdrawnId = UUID.randomUUID().toString();
        final String survivingId = UUID.randomUUID().toString();
        final CompletableFuture<JsonObject> present = new CompletableFuture<>();
        final BlockBox withdrawn;
        final BlockPos surviving;
        final int[] regions;
        final CompletableFuture<Void> staged = new CompletableFuture<>();
        final CompletableFuture<Void> cancelled = new CompletableFuture<>();
        final CompletableFuture<Void> reviewed = new CompletableFuture<>();
        int step;

        ApprovalModel(BlockBox withdrawn, BlockPos surviving, int[] regions) {
            this.withdrawn = withdrawn;
            this.surviving = surviving;
            this.regions = regions;
        }

        void releaseApproval() {
            require(present.complete(RecoveryModel.toolMessage("approve", "atelier_action", "{\"op\":\"present\"}")),
                    "The automatic approval had already been released");
        }

        @Override
        public String provider() {
            return "Approval fixture";
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            try {
                return reply(history.get(history.size() - 1).getAsJsonObject());
            } catch (AssertionError | RuntimeException failure) {
                staged.completeExceptionally(failure);
                cancelled.completeExceptionally(failure);
                reviewed.completeExceptionally(failure);
                return CompletableFuture.failedFuture(failure);
            }
        }

        private CompletableFuture<JsonObject> reply(JsonObject last) {
            if (step == 7 && "user".equals(Values.text(last, "role", ""))
                    && Values.text(RecoveryModel.content(last), "text", "").startsWith("[Atelier]")) {
                return RecoveryModel.reply("{\"role\":\"assistant\",\"content\":\"Awaiting a player request.\"}");
            }
            return switch (step++) {
                case 0 -> RecoveryModel.tool("reserve", "atelier_action",
                        "{\"op\":\"claim\",\"regions\":[%d,%d]}".formatted(regions[0], regions[1]));
                case 1 -> {
                    var receipt = RecoveryModel.result(last, "reserve");
                    var claims = receipt.getAsJsonArray("regions");
                    require(claims != null && claims.size() == 2 && claims.contains(new JsonPrimitive(regions[0]))
                            && claims.contains(new JsonPrimitive(regions[1])),
                            "Approval claim was not granted: " + receipt);
                    // Re-read the previous scenario's writes in this conversation, even though undo restored air.
                    yield RecoveryModel.tool("read-wide", "atelier_survey", match(withdrawn, "air", "world"));
                }
                case 2 -> {
                    requireMatch(RecoveryModel.result(last, "read-wide"), "world", LARGE, 0);
                    yield RecoveryModel.tool("read-single", "atelier_survey",
                            match(BlockBox.of(surviving), "air", "world"));
                }
                case 3 -> {
                    requireMatch(RecoveryModel.result(last, "read-single"), "world", 1, 0);
                    yield RecoveryModel.tool("wide", "atelier_build", build(withdrawn, withdrawnId));
                }
                case 4 -> {
                    requirePreview(RecoveryModel.result(last, "wide"), withdrawnId, LARGE);
                    yield RecoveryModel.tool("single", "atelier_build", build(BlockBox.of(surviving), survivingId));
                }
                case 5 -> {
                    requirePreview(RecoveryModel.result(last, "single"), survivingId, 1);
                    staged.complete(null);
                    yield present;
                }
                case 6 -> {
                    var result = RecoveryModel.result(last, "approve");
                    require(!result.has("started") && !result.has("awaitingPlayer")
                            && (result.has("error") || Values.flag(result, "cancelled", false)),
                            "Cancelled automatic approval was reported as usable: " + result);
                    cancelled.complete(null);
                    yield RecoveryModel.reply("{\"role\":\"assistant\",\"content\":\"Approval cancelled.\"}");
                }
                case 7 -> {
                    require("user".equals(Values.text(last, "role", ""))
                            && REVIEW_REMAINDER.equals(Values.text(RecoveryModel.content(last), "text", "")),
                            "The remaining draft was presented without a new player request");
                    yield RecoveryModel.tool("withdrawn", "atelier_survey",
                            match(BlockBox.of(withdrawn.min()), "quartz_block", "design"));
                }
                case 8 -> {
                    requireMatch(RecoveryModel.result(last, "withdrawn"), "design", 0, 1);
                    yield RecoveryModel.tool("surviving", "atelier_survey",
                            match(BlockBox.of(surviving), "quartz_block", "design"));
                }
                case 9 -> {
                    requireMatch(RecoveryModel.result(last, "surviving"), "design", 1, 0);
                    yield RecoveryModel.tool("review", "atelier_action", "{\"op\":\"present\"}");
                }
                case 10 -> {
                    var result = RecoveryModel.result(last, "review");
                    require(Values.flag(result, "awaitingPlayer", false) && !result.has("started"),
                            "The unaffected draft could not be presented for manual review: " + result);
                    reviewed.complete(null);
                    yield RecoveryModel.reply("{\"role\":\"assistant\",\"content\":\"The surviving block is ready.\"}");
                }
                default -> throw new IllegalStateException("Unexpected approval fixture request");
            };
        }

        @Override
        public void close() {
            present.cancel(false);
        }

        private static void requirePreview(JsonObject receipt, String id, int planned) {
            require(id.equals(Values.text(receipt, "action", "")) && "preview".equals(Values.text(receipt, "phase", ""))
                    && receipt.get("planned").getAsInt() == planned, "Unexpected approval draft: " + receipt);
        }

        private static void requireMatch(JsonObject result, String source, int matched, int different) {
            require(source.equals(Values.text(result, "source", "")) && result.has("matched")
                    && result.get("matched").getAsInt() == matched && result.get("different").getAsInt() == different
                    && result.get("unknown").getAsInt() == 0, "Incorrect " + source + " approval survey: " + result);
        }

        private static String build(BlockBox bounds, String id) {
            return """
                    {"options":{"request":"%s"},
                     "parts":[{"block":"minecraft:quartz_block","from":%s,"to":%s}]}
                    """.formatted(id, Values.point(bounds.min()), Values.point(bounds.max()));
        }

        private static String match(BlockBox bounds, String block, String source) {
            return """
                    {"mode":"match","block":"minecraft:%s","from":%s,"to":%s,"options":{"source":"%s"}}
                    """.formatted(block, Values.point(bounds.min()), Values.point(bounds.max()), source);
        }
    }

    private static final class RecoveryModel implements ModelConnection {
        private final String build;
        private final String id;
        private final CompletableFuture<JsonObject> outage = new CompletableFuture<>();
        private final CompletableFuture<JsonObject> failedRetry = new CompletableFuture<>();
        private final CompletableFuture<JsonObject> rewindReview = new CompletableFuture<>();
        private int step;
        private JsonObject accepted;
        private JsonObject recovered;
        private JsonObject retry;

        private final int area;
        private final BlockPos start;
        private final boolean outageExpected;

        RecoveryModel(String build, String id, int area, BlockPos start, boolean outageExpected) {
            this.area = area;
            this.build = build;
            this.id = id;
            this.start = start;
            this.outageExpected = outageExpected;
        }

        private String survey(String source) {
            return """
                    {"mode":"match","block":"minecraft:quartz_block","from":%s,"to":%s,"options":{"source":"%s"}}
                    """.formatted(Values.point(start), Values.point(start.east(PLANNED - 1)), source);
        }

        @Override
        public String provider() {
            return "Recovery fixture";
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            var last = history.get(history.size() - 1).getAsJsonObject();
            return switch (step++) {
                case 0 -> tool("reserve", "atelier_action", "{\"op\":\"claim\",\"regions\":[" + area + "]}");
                case 1 -> {
                    var claim = result(last, "reserve");
                    require(claim.has("regions") && claim.getAsJsonArray("regions").contains(new JsonPrimitive(area)),
                            "API recovery did not claim the requested region: " + claim);
                    yield tool("build", "atelier_build", build);
                }

                case 2 -> {
                    var receipt = result(last, "build");
                    if (!receipt.has("action") || !id.equals(receipt.get("action").getAsString())
                            || receipt.get("planned").getAsInt() != PLANNED) {
                        throw new IllegalStateException("Wrong API build acceptance: " + receipt);
                    }

                    accepted = last;
                    yield tool("projection", "atelier_survey", survey("design"));
                }
                case 3 -> {
                    requireSurvey(result(last, "projection"), "design", PLANNED);
                    yield tool("before", "atelier_survey", survey("world"));
                }
                case 4 -> {
                    requireSurvey(result(last, "before"), "world", 0);
                    yield tool("start", "atelier_action", "{\"op\":\"present\"}");
                }
                case 5 -> {
                    var submitted = result(last, "start");
                    require(submitted.has("started"), "Automatic design was not started: " + submitted);
                    yield outageExpected
                            ? outage
                            : reply("{\"role\":\"assistant\",\"content\":\"Construction started.\"}");
                }

                case 6 -> {
                    // A dropped inference retries the same input. A TLS failure must stop it and the active build.
                    require(history.contains(accepted) && result(last, "start").has("started"),
                            "Inference retry lost the submitted action");
                    yield failedRetry;
                }
                case 7 -> {
                    if (!"user".equals(last.get("role").getAsString())
                            || !RESUME.equals(content(last).get("text").getAsString())
                            || !history.contains(accepted)) {
                        throw new IllegalStateException("Resume input or original API receipt is missing");
                    }
                    requirePrompts(history, REQUEST, RESUME);
                    yield tool("read", "atelier_action", actionArgs("details", id));
                }
                case 8 -> {
                    recovered = result(last, "read");
                    yield tool("reclaim", "atelier_action", "{\"op\":\"claim\",\"regions\":[" + area + "]}");
                }

                case 9 -> {
                    result(last, "reclaim");
                    yield tool("retry", "atelier_build", build);
                }
                case 10 -> {
                    retry = result(last, "retry");
                    yield reply("{\"role\":\"assistant\",\"content\":" + new JsonPrimitive(RECOVERED) + "}");
                }
                case 11 -> {
                    requirePrompts(history, REQUEST, RESUME, BEFORE_STOP);
                    yield rewindReview;
                }
                case 12 -> {
                    requirePrompts(history, REQUEST, RESUME, BEFORE_STOP, AFTER_STOP);
                    yield reply("{\"role\":\"assistant\",\"content\":" + new JsonPrimitive(STOPPED_REPLY) + "}");
                }

                default -> throw new IllegalStateException("Unexpected model request");
            };
        }

        private static void requirePrompts(JsonArray history, String... expected) {
            var prompts = history.asList().stream().map(entry -> entry.getAsJsonObject())
                    .filter(entry -> "user".equals(Values.text(entry, "role", ""))
                            && entry.get("content").isJsonPrimitive())
                    .map(entry -> Values.text(content(entry), "text", "")).toList();
            require(prompts.equals(List.of(expected)), "Unexpected model prompts: " + prompts);
        }

        private static void requireSurvey(JsonObject report, String source, int matched) {
            require(source.equals(Values.text(report, "source", "")) && report.get("matched").getAsInt() == matched
                    && report.get("different").getAsInt() == PLANNED - matched && report.get("unknown").getAsInt() == 0,
                    "Quartz survey did not match its " + source + " source: " + report);
        }

        @Override
        public void close() {
            outage.cancel(true);
            failedRetry.cancel(true);
            rewindReview.cancel(true);
        }

        private static CompletableFuture<JsonObject> tool(String id, String name, String args) {
            return CompletableFuture.completedFuture(toolMessage(id, name, args));
        }

        private static JsonObject toolMessage(String id, String name, String args) {
            return JsonParser.parseString("""
                    {"role":"assistant","tool_calls":[{"id":"%s","type":"function",
                     "function":{"name":"%s","arguments":%s}}]}
                    """.formatted(id, name, new JsonPrimitive(args))).getAsJsonObject();
        }

        private static CompletableFuture<JsonObject> reply(String json) {
            return CompletableFuture.completedFuture(JsonParser.parseString(json).getAsJsonObject());
        }

        private static JsonObject result(JsonObject message, String call) {
            if (!"tool".equals(message.get("role").getAsString())
                    || !call.equals(message.get("tool_call_id").getAsString())) {
                throw new IllegalStateException("Expected tool result for " + call);
            }

            return content(message);
        }

        private static JsonObject content(JsonObject message) {
            return JsonParser.parseString(message.get("content").getAsString()).getAsJsonObject();
        }
    }
}
