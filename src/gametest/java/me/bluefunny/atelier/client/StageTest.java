package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.LayoutChecks;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

public final class StageTest {
    private final ClientGameTestContext ctx;
    private final TestServerContext server;
    private final AtelierSession session = AtelierClient.session();
    private final Design design = session.design();
    private final Anchors anchors = session.anchors();
    private final Model model = new Model();

    private enum Abandonment {
        DISCARD,
        INTERRUPT,
        DENY
    }

    private StageTest(ClientGameTestContext ctx, TestServerContext server) {
        this.ctx = ctx;
        this.server = server;
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server) {
        var test = new StageTest(ctx, server);
        test.setup();
        var receipts = ctx.computeOnClient(
                c -> PersistentNameChecks.verifyDecisionCards(test.session, new BlockPos(44, 194, 4)));
        ctx.waitFor(c -> receipts.isDone(), 140);
        receipts.join();
        ctx.runOnClient(c -> {
            test.session.conversations().select(test.session);
            c.setScreen(new AtelierScreen(test.session, test.anchors));
        });
        LayoutChecks.showPersistenceReceipt(ctx);
        ctx.runOnClient(c -> c.setScreen(null));
        test.selectionDecisions();
        test.idleReadOnly();
        test.modeChanges();
        test.schedule();
        test.discussionKeepsReview();
        test.filteredWitnesses();
        test.stalled();
        test.repairs();
        test.protectedRepairs();
        test.independentChecks();
        test.retainedPreparation();
        test.overlappingChecks();
        test.revisedTicket();
        test.crossPageDecision();
        test.declineRenewal();
        test.discardPagedRepair(true);
        test.discardPagedRepair(false);
        for (var mode : Abandonment.values()) {
            test.abandonReadOnly(mode);
        }
        test.stopDuringReadback();
        ctx.runOnClient(c -> test.session.disconnect());
    }

    static final class Model implements ModelConnection {
        int requests;
        JsonObject lastMessage;
        CompletableFuture<JsonObject> response;

        public String provider() {
            return "Stage fixture";
        }

        public ModelConnection fork() {
            return new Model();
        }

        @Override
        public CompletableFuture<JsonObject> condense(JsonArray history, boolean nativeRequest) {
            require(!nativeRequest, "This provider only summarizes earlier messages");
            var summary = new JsonObject();
            summary.addProperty("role", "assistant");
            summary.addProperty("content", "Earlier construction exchanges: " + history.size());
            return CompletableFuture.completedFuture(summary);
        }

        public CompletableFuture<JsonObject> complete(JsonArray history) {
            requests++;
            lastMessage = history.asList().getLast().getAsJsonObject();
            return response = new CompletableFuture<>();
        }

        void done() {
            var answer = new JsonObject();
            answer.addProperty("role", "assistant");
            answer.addProperty("content", "ok");
            require(response.complete(answer), "No active turn");
        }

        public void close() {
            if (response != null) {
                response.cancel(false);
            }
        }
    }

    private static void require(boolean ok, String why) {
        if (!ok) {
            throw new AssertionError(why);
        }
    }

    private JsonObject tool(String name, String payload) {
        return ConversationTest.tool(ctx, session, name, payload);
    }

    private JsonObject ok(String name, String payload) {
        var result = tool(name, payload);
        require(!result.has("isError"), name + " " + result);
        return result;
    }

    private JsonObject action(String op) {
        return ok("action", "{'op':'" + op + "'}");
    }

    private static JsonObject data(JsonObject result) {
        var text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private void setup() {
        ctx.runOnClient(c -> {
            session.connectApi(model);
            anchors.clear();
            anchors.add(new BlockPos(0, 160, 0));
            anchors.extend(new BlockPos(31, 190, 31));
        });
        ctx.waitFor(c -> session.link().idle(), 80);
    }

    private void selectionDecisions() {
        var regions = ctx.computeOnClient(c -> {
            var selections = new ArrayList<Anchors.Anchor>();
            for (int x = 2; x <= 26; x += 6) {
                require(anchors.add(new BlockPos(x, 194, 4)), "Could not add a batch fixture");
                var anchor = anchors.find(anchors.lastId());
                require(anchors.rename(anchor, "Batch selection " + x), "Could not name batch fixture");
                selections.add(anchors.find(anchor.id()));
            }
            return selections;
        });
        var ids = new JsonArray();
        regions.forEach(region -> ids.add(region.id()));
        var request = new JsonObject();
        request.add("regions", ids);
        var claim = ctx.computeOnClient(c -> session.results().claim(request));
        ctx.waitFor(c -> claim.isDone(), 100);
        require(!claim.join().has("error"), "Could not claim batch fixtures: " + claim.join());

        var replies = ctx.computeOnClient(c -> {
            var repliesInOrder = new ArrayList<CompletableFuture<JsonObject>>();
            var team = session.team();
            var first = regions.getFirst();
            repliesInOrder.add(resize(first, first.from(), first.to().east()));
            var stale = team.question().batch();
            require(stale.equals(List.of(team.question())), "Ordinary single decision did not stand alone");
            for (var region : regions.subList(1, regions.size())) {
                repliesInOrder.add(resize(region, region.from(), region.to().east()));
            }

            var head = team.question();
            var shown = head.batch();
            require(shown.size() == regions.size()
                    && session.lines().stream().filter(line -> line.status().equals("question")).count() == 1,
                    "Non-overlapping selections did not produce one review");
            require(!head.answerBatch(stale, stale, true) && !head.answerBatch(shown, List.of(), true),
                    "A stale or empty choice authorized changes");
            for (int i = 0; i < regions.size(); i++) {
                var region = regions.get(i);
                var item = shown.get(i);
                require(item.region() == region.id() && item.originalBounds().equals(region.bounds())
                        && item.proposedBounds().equals(BlockBox.of(region.from(), region.to().east()))
                        && anchors.find(region.id()) == region
                        && anchors.permission(region) == Anchors.Permission.WRITE,
                        "Review lost the exact before/after ranges or changed live access");
            }

            session.conversations().select(session);
            c.setScreen(new AtelierScreen(session, anchors));
            var last = shown.getLast();
            LayoutChecks.openSelectionDecisions(c, head);
            LayoutChecks.selectDecision(c, last);
            LayoutChecks.cancelSelectionDecisions(c);
            require(repliesInOrder.stream().noneMatch(CompletableFuture::isDone)
                    && head.batch().size() == regions.size(), "Closing review answered a decision");

            LayoutChecks.openSelectionDecisions(c, head);
            LayoutChecks.selectDecision(c, last);
            LayoutChecks.approveSelectionDecisions(c, false);
            return repliesInOrder;
        });
        ctx.waitFor(c -> {
            var question = session.team().question();
            return replies.getLast().isDone() && (question == null || !question.batchSubmitting());
        }, 100);
        ctx.runOnClient(c -> {
            var head = session.team().question();
            require(replies.getLast().join().has("selection") && head != null
                    && head.batch().size() == regions.size() - 1
                    && replies.subList(0, replies.size() - 1).stream().noneMatch(CompletableFuture::isDone),
                    "Approving the checked item answered unchecked requests");
            for (var region : regions.subList(0, regions.size() - 1)) {
                require(anchors.find(region.id()) == region, "Submitting a subset changed an unchecked selection");
            }
            require(anchors.find(regions.getLast().id()).to().equals(regions.getLast().to().east()),
                    "The checked range did not change to the displayed proposal");
            c.screen.tick();
            LayoutChecks.openSelectionDecisions(c, head);
            LayoutChecks.approveSelectionDecisions(c, true);
        });
        ctx.waitFor(c -> replies.stream().allMatch(CompletableFuture::isDone), 140);
        ctx.runOnClient(c -> {
            require(session.team().question() == null && replies.stream().allMatch(r -> r.join().has("selection")),
                    "Approve all did not execute each remaining approval");
            for (var region : regions) {
                require(anchors.find(region.id()).to().equals(region.to().east())
                        && anchors.permission(anchors.find(region.id())) == Anchors.Permission.WRITE,
                        "Bulk approval changed a different range or granted different access");
            }

            var first = anchors.find(regions.getFirst().id());
            var second = anchors.find(regions.get(1).id());
            var ordinary = resize(first, first.from(), first.to().east(2));
            var stash = new JsonObject();
            stash.addProperty("op", "stash");
            stash.addProperty("region", regions.getLast().id());
            var saved = session.team().call(null, stash);
            var mixed = session.team().question();
            var items = mixed.batch();
            require(items.size() == 2 && items.getLast().region() == regions.getLast().id()
                    && mixed.answerBatch(items, items, false), "Distinct save and resize decisions did not combine");
            require(ordinary.isDone() && saved.isDone() && !Values.flag(ordinary.join(), "allowed", true)
                    && !Values.flag(saved.join(), "saved", true) && anchors.find(first.id()) == first,
                    "Rejecting combined decisions saved or changed a selection");

            var refused = resize(first, first.from(), first.to().east(2));
            var expiring = resize(second, second.from().west(3), second.to());
            var question = session.team().question();
            require(question.batch().equals(List.of(question)), "Intersecting proposals shared an approval");
            question.answer(1);
            require(refused.isDone() && !Values.flag(refused.join(), "allowed", true)
                    && anchors.find(first.id()) == first,
                    "Rejecting the first range applied it or answered the overlapping request");

            var pending = session.team().question();
            require(pending.region() == second.id() && !expiring.isDone(), "Other approval was lost");
            var cleared = PreviewMotionChecks.adjustment(anchors, pending, Team.AdjustmentState.INVALID);
            session.results().cancelDraft();
            pending.answer(0);
            cleared.run();
            require(expiring.isDone() && expiring.join().has("error") && anchors.find(second.id()) == second
                    && pending.adjustmentState() == Team.AdjustmentState.INVALID && session.team().question() == null,
                    "A released claim still authorized an old proposal");
            require(session.lines().stream().anyMatch(line -> line.status().equals("expired")),
                    "Expired approval disappeared without a history outcome");
            for (var region : regions) {
                anchors.removeAnchor(anchors.find(region.id()));
            }
            c.setScreen(null);
        });
        ctx.waitFor(c -> session.link().idle(), 100);
    }

    private CompletableFuture<JsonObject> resize(Anchors.Anchor region, BlockPos from, BlockPos to) {
        var args = new JsonObject();
        args.addProperty("op", "resize");
        args.addProperty("region", region.id());
        args.add("area", Values.box(BlockBox.of(from, to)));
        return session.team().call(null, args);
    }

    private void idleReadOnly() {
        var untouched = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
        var target = ctx.computeOnClient(c -> {
            require(anchors.add(new BlockPos(2, 194, 8)), "Could not add an idle writable fixture");
            return anchors.find(anchors.lastId());
        });
        ctx.waitFor(c -> session.consentReady(), 80);
        checkReadOnlyReceipt(decideReadOnly(target, false), target, false, false);
        ctx.runOnClient(c -> {
            var response = requestReadOnly(target);
            var stale = readOnlyQuestion(target, response);
            require(anchors.rename(target, "Revised idle selection"), "Could not invalidate the request");
            stale.answer(0);
            require(response.isDone() && response.join().has("isError") && session.team().question() == null
                    && session.lines().getLast().status().equals("expired")
                    && anchors.permission(anchors.find(target.id())) == Anchors.Permission.WRITE,
                    "A stale read-only request changed access instead of expiring");
        });
        ctx.waitFor(c -> session.consentReady(), 80);
        var current = ctx.computeOnClient(c -> anchors.find(target.id()));
        checkReadOnlyReceipt(decideReadOnly(current, true), current, true, false);
        ctx.runOnClient(c -> {
            require(anchors.permission(current) == Anchors.Permission.READ && !anchors.locked(current)
                    && anchors.permission(untouched) == Anchors.Permission.WRITE && !session.constructionPaused(),
                    "Idle approval did not downgrade only the requested selection");
            anchors.removeAnchor(current);
        });
        ctx.waitFor(c -> session.selectionReady() && session.link().idle(), 80);
    }

    private CompletableFuture<JsonObject> requestReadOnly(Anchors.Anchor region) {
        var args = new JsonObject();
        args.addProperty("op", "read_only");
        args.addProperty("region", region.id());
        return session.invoke("atelier_team", args);
    }

    private Team.Question readOnlyQuestion(Anchors.Anchor region, CompletableFuture<JsonObject> response) {
        var question = session.team().question();
        require(question != null && question.region() == region.id() && question.approval()
                && !response.isDone() && anchors.permission(region) == Anchors.Permission.WRITE,
                "The lead changed access without the player's approval");
        return question;
    }

    private JsonObject decideReadOnly(Anchors.Anchor region, boolean approve) {
        ctx.waitFor(c -> session.consentReady(), 80);
        var response = ctx.computeOnClient(c -> requestReadOnly(region));
        ctx.waitTick();
        ctx.runOnClient(c -> readOnlyQuestion(region, response).answer(approve ? 0 : 1));
        ctx.waitFor(c -> response.isDone(), 100);
        var answer = response.join();
        require(!answer.has("isError"), "Read-only decision failed: " + answer);
        return data(answer);
    }

    private static void checkReadOnlyReceipt(JsonObject receipt, Anchors.Anchor region, boolean readOnly,
            boolean scheduled) {
        require("read_only".equals(Values.required(receipt, "op")) && receipt.get("region").getAsInt() == region.id()
                && receipt.has("readOnly") && Values.flag(receipt, "readOnly", !readOnly) == readOnly
                && Values.flag(receipt, "scheduled", false) == scheduled, "Wrong read-only receipt: " + receipt);
    }

    private void claim() {
        ConversationTest.claim(ctx, session, anchors.lastId());
    }

    private void startTurn() {
        int count = ctx.computeOnClient(c -> model.requests);
        ctx.runOnClient(c -> require(session.send("plan"), "Task rejected"));
        ctx.waitFor(c -> session.busy() && model.requests == count + 1, 80);
    }

    private void complete() {
        ctx.runOnClient(c -> model.done());
    }

    private void schedule() {
        String a = "{'id':'a','title':'外墙'}";
        String b = "{'id':'b','title':'屋顶'}";
        String lights = "{'id':'lights','title':'照明'}";
        String write = "{'parts':[{'from':[3,161,2],'block':'stone'}]}";
        var plan = session.tasks();
        int before = ctx.computeOnClient(c -> model.requests);
        var region = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[" + a + "," + b + "]}");
        ok("task", "{'op':'set','steps':[" + a + "," + b + "]}");
        ConnectionScreenTest.schedule(ctx);
        ok("build", write);
        action("present");
        ok("task", "{'op':'set','steps':[" + lights + "," + a + "," + b + "]}");
        ctx.runOnClient(c -> require(plan.active().equals("a") && design.canApprove(), "Stage binding changed"));
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        ctx.waitFor(c -> plan.completed() == 1 && session.busy(), 160);
        ctx.waitTicks(108);
        ctx.runOnClient(c -> {
            require(anchors.hasLocks() && session.runState() == AtelierSession.RunState.WORKING,
                    "Between stages the job became idle");
            require(plan.active().equals("lights") && session.snapshot().steps().get(1).receipt() != null,
                    "Active stage or archive does not match receipt");
            require(c.level.getBlockState(new BlockPos(3, 161, 2)).is(Blocks.STONE),
                    "No real work on the claimed site before the permission request");
            design.automatic(true);
        });

        checkReadOnlyReceipt(decideReadOnly(region, true), region, false, true);
        ctx.runOnClient(c -> require(anchors.locked(region) && session.busy() && !session.constructionPaused()
                && anchors.permission(region) == Anchors.Permission.WRITE,
                "Scheduling read-only stopped work or downgraded the claim immediately"));
        ok("build", write.replace("[3,", "[4,"));
        require(action("present").toString().contains("started"), "No automatic second stage");
        complete();
        ctx.waitFor(c -> plan.completed() == 2 && session.busy(), 160);
        ctx.runOnClient(c -> require(plan.active().equals("b") && !design.ready(), "Bad next stage"));
        ok("build", write.replace("[3,", "[5,"));
        action("present");
        complete();
        ctx.waitFor(c -> plan.completed() == 3 && session.busy(), 160);
        ctx.runOnClient(c -> require(anchors.locked(region) && anchors.permission(region) == Anchors.Permission.WRITE,
                "Read-only applied before the job released its verified site"));
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks() && session.link().idle(), 120);
        ctx.runOnClient(c -> {
            require(model.requests == before + 4 && !plan.running(), "Unexpected continuation count");
            require(c.level.getBlockState(new BlockPos(5, 161, 2)).is(Blocks.STONE), "Last stage missing");
            require(anchors.permission(region) == Anchors.Permission.READ && !session.constructionPaused(),
                    "Verified and released work did not become read-only");
            anchors.permission(region, Anchors.Permission.WRITE);
            design.automatic(false);
        });
        ctx.waitFor(c -> session.consentReady(), 80);
    }

    private void stalled() {
        int before = ctx.computeOnClient(c -> model.requests);
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[{'id':'d','title':'unfinished'}]}");
        complete();
        ctx.waitFor(c -> model.requests == before + 2, 80);
        complete();
        ctx.waitFor(c -> session.tasks().paused() && !anchors.hasLocks() && !session.busy(), 120);
        ctx.runOnClient(c -> require(model.requests == before + 2, "Stalled task loop"));
    }

    private void discussionKeepsReview() {
        var pos = new BlockPos(12, 161, 2);
        startTurn();
        claim();
        String id = UUID.randomUUID().toString();
        String write = "{'options':{'request':'" + id + "'},'parts':[{'from':[12,161,2],'block':'cobblestone'}]}";
        ok("build", write);
        require(tool("action", "{'op':'finish'}").has("isError") && ctx.computeOnClient(c -> design.hasDraft()),
                "Model finish replaced the required draft submission");
        action("present");
        long revision = ctx.computeOnClient(c -> design.rewindRevision());
        var replay = data(ok("build", write));
        require(id.equals(Values.required(replay, "action")), "Fixed request did not replay its staged action");
        String oversized = "{'label':'" + "x".repeat(AtelierPackets.argumentLimit("atelier_build") + 1)
                + "','parts':[{'from':[12,161,2],'block':'stone'}]}";
        var rejected = ctx.computeOnClient(c -> session.invoke("atelier_build", JsonParser.parseString(oversized)
                .getAsJsonObject()).handle((reply, failure) -> failure));
        ctx.waitFor(c -> rejected.isDone(), 80);
        var failure = rejected.join();
        while (failure instanceof java.util.concurrent.CompletionException) {
            failure = failure.getCause();
        }
        require(failure instanceof ServerLink.UnsentRequest, "Oversized edit did not reach the unsent packet path");
        ctx.runOnClient(c -> require(design.canApprove() && design.rewindRevision() == revision,
                "A staged replay or an edit that was never sent revoked the original approval"));
        complete();
        ctx.waitFor(c -> !session.busy() && design.canApprove(), 80);

        ctx.runOnClient(c -> {
            require(session.send("Which material did you choose? Please explain without changing the design."),
                    "Discussion rejected");
        });
        ctx.waitFor(c -> session.busy() && model.response != null && !model.response.isDone(), 80);
        ctx.runOnClient(c -> {
            require(design.canApprove() && design.projectionVisible() && c.level.isEmptyBlock(pos),
                    "A material question withdrew the reviewed design or started it");
            design.approve();
        });
        ctx.waitFor(c -> !design.hasDraft() && c.level.getBlockState(pos).is(Blocks.COBBLESTONE), 120);
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks(), 120);
    }

    private void filteredWitnesses() {
        var target = new BlockPos(20, 172, 0);
        var only = target.east();
        var protect = target.east(2);
        var changed = target.east(3);
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(only, Blocks.IRON_BLOCK.defaultBlockState(), 2);
            level.setBlock(protect, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        });

        startTurn();
        claim();
        ok("survey", "{'from':[20,172,0],'to':[23,172,0],'options':{'source':'world'}}");
        server.runOnServer(game -> {
            var level = game.overworld();
            level.setBlock(only, Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            level.setBlock(protect, Blocks.COPPER_BLOCK.defaultBlockState(), 2);
            level.setBlock(protect, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            level.setBlock(changed, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        });

        require(tool("build", """
                {"options":{"only":["air","gold_block"]},
                  "parts":[{"from":[23,172,0],"block":"stone"}]}
                """).toString().contains("world_changed"), "A participating stale cell was allowed");
        var draft = data(ok("build", """
                {"options":{"only":["air","gold_block"]},"protect":[{"from":[22,172,0]}],
                  "parts":[{"from":[20,172,0],"to":[22,172,0],"block":"stone"}]}
                """));
        require(draft.get("planned").getAsInt() == 1 && draft.get("excludedTotal").getAsInt() == 2,
                "Excluded witnesses blocked or expanded the draft: " + draft);
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        ctx.waitFor(c -> !anchors.hasLocks(), 160);
        require(server.computeOnServer(game -> {
            var level = game.overworld();
            return level.getBlockState(target).is(Blocks.STONE)
                    && level.getBlockState(only).is(Blocks.COPPER_BLOCK)
                    && level.getBlockState(protect).is(Blocks.GOLD_BLOCK)
                    && level.getBlockState(changed).is(Blocks.GOLD_BLOCK);
        }), "A filtered, protected, or stale cell was written");
    }

    private void damage(BlockPos min, BlockPos max, Block material) {
        ctx.waitFor(
                c -> !session.results().building() && !design.hasDraft() && c.level.getBlockState(max).is(Blocks.STONE),
                500);
        server.runOnServer(s -> {
            for (var pos : BlockPos.betweenClosed(min, max)) {
                s.overworld().setBlock(pos.immutable(), material.defaultBlockState(), 2);
            }
        });
    }

    private String repairTicket(int count) {
        return repairReport(count).get("ticket").getAsString();
    }

    private JsonObject repairReport(int count) {
        ctx.waitFor(c -> session.busy() && model.response != null && !model.response.isDone(), 160);
        return ctx.computeOnClient(c -> {
            var input = JsonParser.parseString(model.lastMessage.get("content").getAsString()).getAsJsonObject();
            String prompt = input.get("text").getAsString();
            require(prompt.contains("自动验收"), "Expected a repair report: " + prompt);
            var report = JsonParser.parseString(prompt.substring(prompt.indexOf('{')))
                    .getAsJsonObject();
            require(report.get("remaining").getAsInt() == count, "Wrong defect count: " + report);
            return report;
        });
    }

    private void requestRenewal(BlockPos acceptable) {
        var report = repairReport(1);
        require(report.get("rounds").getAsInt() == 3 && report.get("roundsLeft").getAsInt() == 0,
                "Unexpected round limit " + report);
        String ticket = Values.required(report, "ticket");
        JsonObject result;
        if (acceptable == null) {
            result = data(ok("action", "{'op':'repair','ticket':'" + ticket + "'}"));
        } else {
            var difference = report.getAsJsonArray("differences").get(0).getAsJsonObject();
            require(Values.flag(difference, "canAccept", false)
                    && Values.point(difference, "at").equals(acceptable), "Expected only an acceptable connection");
            result = data(ok("action", """
                    {"op":"repair_accept","ticket":"%s","positions":[%s],"reason":"Keep the live connection"}
                    """.formatted(ticket, Values.point(acceptable))));
        }
        require(Values.flag(result, "waitingForPlayer", false) && !result.has("pendingVerification"),
                "Fourth decision bypassed the player: " + result);
        complete();
        ctx.waitFor(c -> session.team().question() != null && !session.busy(), 120);
        ctx.runOnClient(c -> require(session.runState() == AtelierSession.RunState.APPROVAL && anchors.hasLocks()
                && !design.hasDraft(), "Renewal released the job or staged an unapproved repair"));
    }

    private void repairs() {
        var min = new BlockPos(0, 179, 0);
        var max = new BlockPos(31, 190, 31);
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[{'id':'verify','title':'修复施工'}]}");
        ok("build", "{'parts':[{'from':[0,179,0],'to':[31,190,31],'block':'stone'}]}");
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        damage(min, max, Blocks.AIR);
        String previous = "";

        for (int round = 0; round < 4; round++) {
            int count = round == 0 ? 12288 : 1;
            String ticket = repairTicket(count);
            require(!ticket.equals(previous), "Reused repair ticket");
            previous = ticket;
            if (round == 0) {
                var tail = ok("action", "{'op':'repair_page','ticket':'" + ticket + "','options':{'offset':12280}}");
                String page = tail.toString();
                require(page.contains("minecraft:stone") && !page.contains("nextOffset"), "Missing last page " + page);
            }

            ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
            ctx.runOnClient(c -> require(design.size() == count && !design.ready(), "Missing repair preview"));
            var receipt = action("present");
            complete();
            if (round == 0 || round == 3) {
                ctx.waitFor(c -> design.canApprove(), 80);
                ctx.runOnClient(c -> {
                    require(c.level.isEmptyBlock(min) && design.projectionVisible(), "Repair before review");
                    design.approve();
                });
            } else {
                String result = receipt.toString();
                require(result.contains("started") && !result.contains("awaitingPlayer"), "Auto repair waited");
            }

            if (round != 3) {
                damage(min, min, Blocks.AIR);
                if (round == 0) {
                    ctx.runOnClient(c -> design.automatic(true));
                }
            }

            if (round == 2) {
                requestRenewal(null);
                ctx.runOnClient(c -> {
                    design.automatic(false);
                    session.team().question().answer(0);
                });
            }
        }

        ctx.waitFor(c -> session.busy() && session.tasks().completed() == 1, 160);
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks(), 120);
        ctx.runOnClient(
                c -> require(session.results().residuals().isEmpty() && c.level.getBlockState(max).is(Blocks.STONE),
                        "False residual after repairs"));
    }

    private void protectedRepairs() {
        for (int i = 0; i < 2; i++) {
            var min = new BlockPos(0, 169 + i, 0);
            var max = new BlockPos(16, 169 + i, 18);
            startTurn();
            claim();
            ctx.runOnClient(c -> design.automatic(true));
            String guard = i == 0 ? "'protect':['gold_block']" : "'options':{'depends':[[20,170,20]]}";
            ok("build", "{" + guard + ",'parts':[{'from':[0," + min.getY() + ",0],'to':[16," + min.getY()
                    + ",18],'block':'stone'}]}");
            action("present");
            var region = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
            checkReadOnlyReceipt(decideReadOnly(region, true), region, false, true);
            complete();
            damage(min, max, i == 0 ? Blocks.GOLD_BLOCK : Blocks.AIR);
            if (i == 1) {
                server.runOnServer(s -> s.overworld().setBlock(new BlockPos(20, 170, 20),
                        Blocks.GOLD_BLOCK.defaultBlockState(), 2));
            }

            var blocked = repairReport(323);
            require(blocked.get("blocked").getAsInt() == 323, "Unguarded repair targets " + blocked);
            var ticket = blocked.get("ticket").getAsString();
            var refused = tool("action", "{'op':'repair','ticket':'" + ticket + "'}");
            require(refused.has("isError"), "Bypassed repair protection " + refused);
            ok("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'保护条件或依赖已变化，需重新核对'}");
            complete();
            ctx.waitFor(c -> !anchors.hasLocks(), 160);
            int residuals = 323 * (i + 1);
            ctx.runOnClient(c -> {
                var marks = session.results().residuals();
                require(!session.busy() && !design.hasDraft() && marks.size() == residuals
                        && anchors.permission(region) == Anchors.Permission.WRITE,
                        "Protected residuals were overwritten or treated as verified: " + marks);
            });
        }
    }

    private void independentChecks() {
        startTurn();
        claim();
        for (int i = 0; i < 2; i++) {
            ok("build", "{'parts':[{'from':[" + i + ",174,0],'block':'stone'}]}");
            action("present");
        }

        complete();
        var min = new BlockPos(0, 174, 0);
        damage(min, min.east(), Blocks.AIR);
        var first = repairTicket(1);
        ok("action", "{'op':'repair_end','ticket':'" + first + "','reason':'保留第一处差异待复核'}");
        complete();
        var second = repairTicket(1);
        require(!first.equals(second), "Two verifications fused");
        ok("action", "{'op':'repair','ticket':'" + second + "'}");
        ok("build", "{'parts':[{'from':[1,173,0],'block':'cobblestone'}]}");
        action("present");
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> {
            var missed = session.results().residuals();
            require(missed.contains(min) && !missed.contains(min.east())
                    && c.level.getBlockState(min.east().below()).is(Blocks.COBBLESTONE),
                    "Independent stages lost outcomes");
        });
    }

    private void retainedPreparation() {
        ctx.runOnClient(c -> design.automatic(false));
        var first = new BlockPos(25, 173, 4);
        var other = first.east();
        var second = other.east();
        startTurn();
        claim();
        ok("task", "{'op':'set','steps':[{'id':'first','title':'First'},{'id':'second','title':'Second'}]}");
        ok("build", "{'parts':[{'from':[25,173,4],'block':'stone'}]}");
        ok("build", "{'parts':[{'from':[26,173,4],'block':'stone'}]}");
        action("present");
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        damage(first, other, Blocks.AIR);
        var preparation = data(ok("build", "{'parts':[{'from':[27,173,4],'block':'glass'}]}"));
        String version = ctx.computeOnClient(c -> design.rewindVersion());
        require(tool("action", "{'op':'present'}").has("isError"), "Preparation bypassed the earlier readback");
        complete();

        String ticket = repairTicket(2);
        var apply = new AtomicLong();
        var repair = new AtomicReference<String>();
        var requests = new AtomicInteger();
        var failedPage = new AtomicInteger();
        var recoveredPage = new AtomicInteger();
        var changes = new AtomicInteger();
        try (var incoming = truncateManifestReply(apply, changes)) {
            try (var outgoing = faultManifestRequests(apply, repair, requests, failedPage, recoveredPage)) {
                awaitChannel(changes);
                var receipt = data(ok("action", "{'op':'repair','ticket':'" + ticket + "'}"));
                require(Values.flag(receipt, "manifestComplete", false) && receipt.get("manifestCount").getAsInt() == 2
                        && requests.get() == 1 && failedPage.get() == 1 && recoveredPage.get() == 1,
                        "A missing manifest page did not recover the same staged repair: " + receipt);
                ctx.runOnClient(c -> require(repair.get().equals(design.rewindVersion())
                        && !version.equals(design.rewindVersion()) && design.size() == 2,
                        "Repair overwrote the independent preparation or duplicated a recovered action"));
            }
            awaitChannel(changes);
        }
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        ctx.waitFor(c -> session.tasks().completed() == 1 && session.busy(), 160);
        ctx.runOnClient(c -> require(version.equals(design.rewindVersion()) && design.size() == 1
                && !design.canApprove() && c.level.getBlockState(first).is(Blocks.STONE)
                && c.level.getBlockState(other).is(Blocks.STONE) && c.level.isEmptyBlock(second),
                "Independent preparation did not return in its original unapproved state"));
        var loaded = data(ok("action", "{'op':'status','action':'" + Values.required(preparation, "action") + "'}"));
        require("preview".equals(Values.required(loaded, "phase")), "Original prepared action is not reusable");
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());
        ctx.waitFor(c -> session.tasks().completed() == 2 && session.busy(), 160);
        complete();
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks() && c.level.getBlockState(second).is(Blocks.GLASS), 120);
    }

    @FunctionalInterface
    private interface ManifestTap extends AutoCloseable {
        @Override
        void close();
    }

    @SuppressWarnings("unchecked")
    private ManifestTap faultManifestRequests(AtomicLong apply, AtomicReference<String> repair,
            AtomicInteger requests, AtomicInteger failedPage, AtomicInteger recoveredPage) {
        return server.computeOnServer(game -> {
            var connection = game.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                if (packet.tool().equals("repair_apply") || packet.tool().equals("repair_manifest")) {
                    var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                    String review = Values.required(args, "review");
                    if (packet.tool().equals("repair_apply")) {
                        requests.incrementAndGet();
                        apply.set(packet.id());
                        repair.set(review);
                    } else {
                        require(review.equals(repair.get()), "Manifest query used a new repair version");
                        int offset = args.get("offset").getAsInt();
                        if (offset == 1) {
                            failedPage.incrementAndGet();
                            ServerPlayNetworking.send(handler.player(), new AtelierPackets.Reply(packet.id(),
                                    "{\"error\":\"Synthetic missing continuation\"}"));
                            return;
                        }
                        require(offset == 0, "Recovery did not restart at the confirmed manifest root");
                        recoveredPage.incrementAndGet();
                    }
                }
                original.receive(packet, handler);
            });
            return () -> server.runOnServer(gameOnClose -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            });
        });
    }

    private void awaitChannel(AtomicInteger changes) {
        // A true canSend may still belong to the previous receiver. Observe a packet ordered after the swap.
        int next = changes.get() + 1;
        server.runOnServer(game -> ServerPlayNetworking.send(game.getPlayerList().getPlayers().getFirst(),
                new AtelierPackets.Reply(-1, "{}")));
        ctx.waitFor(c -> changes.get() == next && ClientPlayNetworking.canSend(AtelierPackets.REQUEST_TYPE), 100);
    }

    @SuppressWarnings("unchecked")
    private ManifestTap truncateManifestReply(AtomicLong apply, AtomicInteger changes) {
        return ctx.computeOnClient(game -> {
            var type = AtelierPackets.REPLY_TYPE;
            var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            require(original != null, "Missing reply receiver");
            ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                if (packet.id() == -1) {
                    changes.incrementAndGet();
                } else if (packet.id() == apply.get() && !AtelierPackets.WORKING.equals(packet.json())) {
                    var first = JsonParser.parseString(packet.json()).getAsJsonObject();
                    require(first.getAsJsonArray("parts").size() == 1, "Wrong fixture repair action count");
                    first.add("parts", new JsonArray());
                    first.addProperty("nextOffset", 1);
                    original.receive(new AtelierPackets.Reply(packet.id(), first.toString()), handler);
                } else {
                    original.receive(packet, handler);
                }
            });
            return () -> ctx.runOnClient(gameOnClose -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            });
        });
    }

    private void overlappingChecks() {
        ctx.runOnClient(c -> design.automatic(true));
        startTurn();
        claim();
        var first = new BlockPos(0, 175, 0);
        var shared = first.east();
        ok("build", "{'parts':[{'from':[0,175,0],'to':[1,175,0],'block':'stone'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(shared).is(Blocks.STONE), 120);
        ok("build", "{'parts':[{'from':[1,175,0],'block':'glass'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(shared).is(Blocks.GLASS), 120);
        damage(first, first, Blocks.AIR);
        complete();
        var ticket = repairTicket(1);
        ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
        action("present");
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> require(c.level.getBlockState(first).is(Blocks.STONE)
                && c.level.getBlockState(shared).is(Blocks.GLASS), "Repair reversed the later approved design"));
    }

    private void revisedTicket() {
        startTurn();
        claim();
        // Overwrite one whole disk page plus a strip of its neighbour after a ticket was issued.
        var pos = new BlockPos(0, 162, 0);
        ok("build", "{'parts':[{'from':[0,160,0],'to':[31,168,31],'block':'stone'}]}");
        action("present");
        complete();
        damage(pos, pos, Blocks.AIR);
        var old = repairTicket(1);
        ok("survey", "{'from':[0,162,0],'options':{'source':'world'}}");
        ok("build", "{'parts':[{'from':[0,160,0],'to':[16,168,15],'block':'glass'}]}");
        action("present");
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(pos).is(Blocks.GLASS), 120);
        ctx.runOnClient(c -> {
            var request = new JsonObject();
            request.addProperty("op", "repair");
            request.addProperty("ticket", old);

            try {
                session.invoke("atelier_action", request);
                throw new AssertionError("Old ticket accepted over an approved replacement");
            } catch (IllegalArgumentException expected) {
                require("Expired ticket".equals(expected.getMessage()), "Unexpected rejection " + expected);
            }
        });
        complete();
        ctx.waitFor(c -> !anchors.hasLocks(), 180);
        ctx.runOnClient(c -> require(c.level.getBlockState(pos).is(Blocks.GLASS)
                && c.level.getBlockState(pos.east(16)).is(Blocks.GLASS)
                && c.level.getBlockState(pos.east(17)).is(Blocks.STONE)
                && !session.results().residuals().contains(pos), "New stage reported as a defect"));
    }

    private void crossPageDecision() {
        var first = new BlockPos(0, 178, 0);
        var last = first.offset(0, 0, 31);
        var independent = last.east();
        var dependency = first.offset(20, -1, 0);
        var footprint = new JsonArray();
        for (var pos : BlockPos.betweenClosed(first, first.offset(31, 0, 30))) {
            footprint.add(Values.point(pos));
        }
        footprint.add(Values.point(last));

        startTurn();
        claim();
        ctx.runOnClient(c -> design.automatic(false));
        ok("build", """
                {"options":{"depends":[[20,177,0]]},
                  "parts":[{"from":[0,178,0],"to":[31,178,30],"block":"stone"},
                           {"from":[0,178,31],"block":"stone"}]}
                """);
        ok("build", "{'parts':[{'from':[1,178,31],'block':'stone'}]}");
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 80);
        ctx.runOnClient(c -> design.approve());

        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(last).is(Blocks.STONE)
                && c.level.getBlockState(independent).is(Blocks.STONE), 300);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var at : footprint) {
                var pos = Values.point(at, "fixture");
                require(level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2), "No approved target at " + pos);
            }
            require(level.setBlock(independent, Blocks.AIR.defaultBlockState(), 2), "No independent target");
            level.setBlock(dependency, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        });

        var report = repairReport(footprint.size() + 1);
        String ticket = Values.required(report, "ticket");
        require(report.get("blocked").getAsInt() == footprint.size() && report.get("rounds").getAsInt() == 0,
                "The changed reference blocked a different action: " + report);
        var selected = new JsonArray();
        var page = report;
        do {
            for (var entry : page.getAsJsonArray("differences")) {
                var diff = entry.getAsJsonObject();
                if (!diff.get("at").equals(Values.point(independent))) {
                    require(Values.flag(diff, "canReplan", false) && !Values.flag(diff, "canAccept", false),
                            "Unsafe original target lacked a replan or offered acceptance: " + diff);
                    selected.add(diff.get("at"));
                }
            }
            page = page.has("nextOffset") ? data(ok("action", """
                    {"op":"repair_page","ticket":"%s","options":{"offset":%s}}
                    """.formatted(ticket, page.get("nextOffset")))) : null;
        } while (page != null);
        require(selected.size() == footprint.size() && selected.asList().containsAll(footprint.asList())
                && selected.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH,
                "Cross-page evidence omitted targets or did not force a bounded selection upload");

        String decision = """
                {"op":"repair_replan","ticket":"%s","positions":%s,"reason":"Replace the blocked surface"}
                """;
        var unknown = Values.point(independent.east());
        selected.add(unknown);
        var invalid = data(tool("action", decision.formatted(ticket, selected)));
        selected.remove(selected.size() - 1);
        var unselectable = invalid.getAsJsonArray("unselectable");
        require(unselectable != null && unselectable.size() == 1 && unselectable.get(0).equals(unknown)
                && !ctx.computeOnClient(c -> design.hasDraft()), "Mixed decision staged unseen targets: " + invalid);

        var chosen = data(ok("action", decision.formatted(ticket, selected)));
        require(Values.flag(chosen, "replan", false), "The cross-page decision did not stage: " + chosen);
        ok("survey", "{'from':[0,177,0],'to':[31,178,31],'options':{'source':'world'}}");
        ok("build", """
                {"parts":[{"from":[0,178,0],"to":[31,178,30],"block":"glass"},
                           {"from":[0,178,31],"block":"glass"}]}
                """);
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 120);
        ctx.runOnClient(c -> {
            require(c.level.isEmptyBlock(first) && c.level.isEmptyBlock(last),
                    "Page decisions wrote before their shared approval");
            design.approve();
        });

        var checked = repairReport(1);
        require(!ticket.equals(Values.required(checked, "ticket"))
                && checked.get("rounds").getAsInt() == 1 && checked.get("roundsLeft").getAsInt() == 2
                && checked.get("blocked").getAsInt() == 0
                && checked.getAsJsonArray("differences").get(0).getAsJsonObject().get("at")
                        .equals(Values.point(independent)),
                "Replan skipped readback or consumed page rounds: " + checked);
        ok("action", "{'op':'repair','ticket':'" + Values.required(checked, "ticket") + "'}");
        action("present");
        complete();
        ctx.waitFor(c -> design.canApprove(), 120);
        ctx.runOnClient(c -> {
            require(c.level.isEmptyBlock(independent), "Ordinary repair skipped manual approval");
            design.approve();
        });
        ctx.waitFor(c -> !session.busy() && !anchors.hasLocks(), 180);
        require(server.computeOnServer(game -> {
            var level = game.overworld();
            for (var at : footprint) {
                if (!level.getBlockState(Values.point(at, "fixture")).is(Blocks.GLASS)) {
                    return false;
                }
            }
            return level.getBlockState(independent).is(Blocks.STONE)
                    && level.getBlockState(dependency).is(Blocks.GOLD_BLOCK);
        }), "Cross-page correction rewrote a reference or lost an approved goal");
        ctx.runOnClient(c -> design.automatic(true));
    }

    private void declineRenewal() {
        var min = new BlockPos(0, 177, 0);
        var fence = new BlockPos(6, 177, 0);
        startTurn();
        claim();
        ok("build", """
                {"parts":[{"from":[0,177,0],"block":"stone"},{"from":[6,177,0],"block":"oak_fence"}]}
                """);
        action("present");
        complete();

        for (int i = 0; i < 3; i++) {
            damage(min, min, Blocks.AIR);
            var ticket = repairTicket(1);
            ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
            action("present");
            complete();
        }

        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(min).is(Blocks.STONE), 160);
        server.runOnServer(game -> {
            var level = game.overworld();
            require(level.setBlock(fence.east(), Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_ALL)
                    && level.getBlockState(fence).getValue(BlockStateProperties.EAST),
                    "Fixture fence did not naturally connect");
        });
        requestRenewal(fence);
        ctx.runOnClient(c -> session.team().question().answer(1));
        ctx.waitFor(c -> !anchors.hasLocks() && !session.busy(), 120);
        ctx.runOnClient(c -> {
            var region = anchors.find(anchors.lastId());
            var unresolved = session.results().residuals();
            require(c.level.getBlockState(min).is(Blocks.STONE)
                    && c.level.getBlockState(fence).getValue(BlockStateProperties.EAST)
                    && unresolved.contains(fence) && !unresolved.contains(min) && !session.tasks().running(),
                    "Declining renewal accepted or rewrote the remaining connection");
            require(anchors.resultSource(region.id()) == session && !session.results().canAcknowledge(region)
                    && !session.conversations().removable(session), "Unresolved evidence could be cleared or orphaned");
            session.results().acknowledge(region);
            require(session.results().residuals().equals(unresolved) && anchors.resultSource(region.id()) == session,
                    "Acknowledging the result erased unresolved evidence");
        });
    }

    private void discardPagedRepair(boolean replan) {
        var min = new BlockPos(0, replan ? 171 : 180, 1);
        var max = min.offset(31, 2, 30);
        int count = 32 * 3 * 31;
        startTurn();
        claim();
        ctx.runOnClient(c -> design.automatic(true));
        ok("build", "{'parts':[{'from':[0," + min.getY() + ",1],'to':[31," + max.getY()
                + ",31],'block':'end_stone'}]}");
        String stage = ctx.computeOnClient(c -> design.rewindVersion());
        action("present");
        complete();
        ctx.waitFor(c -> !session.results().building() && !design.hasDraft()
                && c.level.getBlockState(max).is(Blocks.END_STONE), 240);
        server.runOnServer(game -> {
            for (var pos : BlockPos.betweenClosed(min, max)) {
                require(game.overworld().setBlock(pos.immutable(), Blocks.AIR.defaultBlockState(), 2),
                        "Missing target before discarding a paged repair");
            }
        });
        var report = repairReport(count);
        var ticket = report.get("ticket").getAsString();
        var region = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
        if (!replan) {
            checkReadOnlyReceipt(decideReadOnly(region, true), region, false, true);
        }
        if (replan) {
            var at = report.getAsJsonArray("differences").get(0).getAsJsonObject().get("at");
            ok("action", "{'op':'repair_replan','ticket':'" + ticket + "','positions':[" + at
                    + "],'reason':'核对首处差异'}");
            ok("action", "{'op':'repair_end','ticket':'" + ticket + "','reason':'保留全部差异'}");
            complete();
        } else {
            ctx.runOnClient(c -> design.automatic(false));
            ok("action", "{'op':'repair','ticket':'" + ticket + "'}");
            action("present");
            complete();
            ctx.waitFor(c -> design.canApprove() && !design.locked(), 120);
            ctx.runOnClient(c -> design.discard());
        }

        ctx.waitFor(c -> verifiedStage(stage, false, count) && !anchors.hasLocks() && session.link().idle(), 180);
        ctx.runOnClient(c -> {
            require(!design.hasDraft() && !session.busy() && anchors.permission(region) == Anchors.Permission.WRITE,
                    "Discarded repair is still active or changed access without acceptance");
            var residuals = session.results().residuals();
            for (var pos : BlockPos.betweenClosed(min, max)) {
                if (!residuals.contains(pos) || !c.level.isEmptyBlock(pos)) {
                    throw new AssertionError("Discarded repair lost or rewrote " + pos);
                }
            }
        });
    }

    private static int pacedWrites(BlockGetter level, BlockPos from, BlockPos to) {
        int written = 0;
        for (var at : BlockPos.betweenClosed(from, to)) {
            var state = level.getBlockState(at);
            require(state.isAir() || state.is(Blocks.STONE), "Unexpected state in paced row at " + at);
            written += state.is(Blocks.STONE) ? 1 : 0;
        }
        return written;
    }

    private void abandonReadOnly(Abandonment mode) {
        var from = new BlockPos(2, 195, 8);
        var to = from.east(4);
        var untouched = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
        var region = ctx.computeOnClient(c -> {
            require(anchors.add(from) && anchors.extend(to), "Could not select the disposable paced row");
            return anchors.find(anchors.lastId());
        });
        server.runOnServer(game -> {
            for (var at : BlockPos.betweenClosed(from, to)) {
                require(game.overworld().isEmptyBlock(at), "Paced fixture is occupied at " + at);
            }
        });
        startTurn();
        claim();
        ok("survey",
                "{'from':%s,'to':%s,'options':{'source':'world'}}".formatted(Values.point(from), Values.point(to)));
        ctx.runOnClient(c -> design.automatic(false));
        ok("build", """
                {"parts":[{"from":%s,"to":%s,"block":"stone"}],"options":{"pace":1,"interval":60}}
                """.formatted(Values.point(from), Values.point(to)));
        action("present");
        ctx.waitFor(c -> design.canApprove(), 80);
        if (mode != Abandonment.DISCARD) {
            ctx.runOnClient(c -> design.approve());
            // Native writes can begin at either end of the strip.
            ctx.waitFor(c -> session.results().building() && pacedWrites(c.level, from, to) > 0, 120);
        }
        checkReadOnlyReceipt(decideReadOnly(region, true), region, false, true);
        ctx.runOnClient(c -> {
            require(anchors.locked(region) && anchors.permission(region) == Anchors.Permission.WRITE
                    && !session.constructionPaused(), "The scheduled request changed the live worksite: " + mode);
            int written = pacedWrites(c.level, from, to);
            if (mode == Abandonment.DISCARD) {
                require(design.canApprove() && written == 0, "Unaccepted design started work");
                design.discard();
            } else {
                require(session.results().building() && written > 0 && written < 5,
                        "Expected a partial paced row before stopping: " + mode + ", " + written);
                if (mode == Abandonment.DENY) {
                    anchors.permission(region, Anchors.Permission.DENY);
                    require(anchors.permission(region) == Anchors.Permission.DENY, "DENY did not take effect");
                } else {
                    session.interrupt();
                }
                require(session.constructionPaused(), "The player did not stop construction immediately: " + mode);
            }
        });
        if (mode == Abandonment.DISCARD) {
            complete();
        }
        ctx.waitFor(c -> !session.busy() && !session.results().active() && !anchors.hasLocks()
                && session.link().idle(), 160);
        server.runOnServer(game -> {
            var level = game.overworld();
            int written = pacedWrites(level, from, to);
            require(mode == Abandonment.DISCARD ? written == 0 : written > 0 && written < 5,
                    "Abandoned work reached an unexpected total: " + mode + ", " + written);
            for (var at : BlockPos.betweenClosed(from, to)) {
                level.setBlock(at, Blocks.AIR.defaultBlockState(), 2);
            }
        });
        ctx.runOnClient(c -> {
            var expected = mode == Abandonment.DENY ? Anchors.Permission.DENY : Anchors.Permission.WRITE;
            require(anchors.permission(region) == expected && anchors.permission(untouched) == Anchors.Permission.WRITE,
                    "The old appointment weakened DENY or changed a writable selection: " + mode);
            anchors.removeAnchor(region);
        });
        ctx.waitFor(c -> session.selectionReady() && session.link().idle(), 100);
    }

    private void stopDuringReadback() {
        var end = new BlockPos(25, 176, 26);
        var damaged = end.east();
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : BlockPos.betweenClosed(end.west(5), damaged)) {
                level.setBlock(pos.immutable(), Blocks.AIR.defaultBlockState(), 2);
            }
        });
        startTurn();
        claim();
        ctx.runOnClient(c -> design.automatic(true));
        ok("build", """
                {"parts":[{"from":[20,176,26],"to":[25,176,26],"block":"stone"}],"options":{"pace":1,"interval":8}}
                """);
        String first = ctx.computeOnClient(c -> design.rewindVersion());
        action("present");
        ok("build", "{'parts':[{'from':[26,176,26],'block':'stone'}]}");
        String second = ctx.computeOnClient(c -> design.rewindVersion());
        action("present");
        var region = ctx.computeOnClient(c -> anchors.find(anchors.lastId()));
        checkReadOnlyReceipt(decideReadOnly(region, true), region, false, true);

        ctx.waitFor(c -> c.level.getBlockState(end).is(Blocks.STONE) && !session.results().building()
                && !design.hasDraft() && session.link().idle(), 160);
        server.runOnServer(game -> game.overworld().setBlock(damaged, Blocks.AIR.defaultBlockState(), 2));
        int modelRequests = ctx.computeOnClient(c -> {
            // Dispatch readback and stop on one client turn, before the real readback reply can be consumed.
            var results = session.results();
            for (int i = 0; i < 20 && session.link().idle(); i++) {
                results.tick(true);
            }
            require(results.verifying() && !session.link().idle(), "No readback in flight at stop");
            session.interrupt();
            return model.requests;
        });

        ctx.waitFor(c -> verifiedStage(first, true, 0), 100);
        ctx.waitFor(c -> verifiedStage(second, false, 1) && !anchors.hasLocks(), 160);
        ctx.runOnClient(c -> require(!session.busy() && !design.hasDraft() && model.requests == modelRequests
                && session.constructionPaused() && session.results().residuals().contains(damaged)
                && anchors.permission(region) == Anchors.Permission.WRITE,
                "Stop dispatched repair, lost the residual or applied the deferred downgrade"));
        require(server.computeOnServer(game -> game.overworld().getBlockState(end).is(Blocks.STONE)
                && game.overworld().getBlockState(damaged).isAir()), "Stopped readback wrote to the world");
    }

    private boolean verifiedStage(String stage, boolean verified, int remaining) {
        var snapshot = new JsonObject();
        session.results().describe(snapshot);
        var result = snapshot.getAsJsonObject("lastVerification");
        return result != null && stage.equals(result.get("stage").getAsString())
                && result.get("verified").getAsBoolean() == verified && result.has("remaining")
                && result.get("remaining").getAsInt() == remaining;
    }

    private void modeChanges() {
        var pos = new BlockPos(1, 161, 2);
        String write = "{'parts':[{'from':[1,161,2],'block':'stone'}]}";
        ctx.runOnClient(c -> require(session.send("test"), "Task rejected"));
        ctx.waitFor(c -> session.busy() && model.response != null, 80);
        claim();
        ok("build", write);
        ctx.runOnClient(c -> {
            design.automatic(true);
            design.projectionVisible(true);
            require(!design.projectionVisible() && !design.ready() && !design.canApprove(), "Automatic preview leaked");
            design.automatic(false);
            require(design.projected() && !design.ready(), "Switch delivered an unfinished stage");
        });

        require(action("present").toString().contains("awaitingPlayer"), "No manual approval");
        ctx.runOnClient(c -> {
            require(session.busy() && design.canApprove() && session.waitingForPlayer(),
                    "An active non-mutating response blocked the submitted review");
            model.done();
        });
        ctx.waitFor(c -> design.ready() && design.canApprove() && !session.busy(), 80);
        ctx.runOnClient(c -> {
            require(c.level.isEmptyBlock(pos), "Premature world mutation");
            design.automatic(true);
            require(!design.ready() && !design.projectionVisible(), "Automatic review");
        });

        ctx.waitFor(c -> !design.hasDraft(), 80);
        ctx.runOnClient(c -> design.automatic(false));
        ctx.waitFor(c -> c.level.getBlockState(pos).is(Blocks.STONE) && !anchors.hasLocks(), 120);
        claim();
        ctx.runOnClient(c -> design.automatic(true));
        String next = write.replace("[1,", "[2,");
        ok("survey", "{'from':[2,161,2],'options':{'source':'world'}}");
        server.runOnServer(s -> s.overworld().setBlock(pos.east(), Blocks.GOLD_BLOCK.defaultBlockState(), 2));
        require(tool("build", next).toString().contains("world_changed"), "Unnoticed site change");
        ok("survey", "{'from':[2,161,2],'options':{'source':'world'}}");
        ok("build", next);
        var receipt = action("present");
        String result = receipt.toString();
        require(result.contains("started") && !result.contains("awaitingPlayer"),
                "Retry incorrectly required approval " + result);
        ctx.waitFor(c -> c.level.getBlockState(pos.east()).is(Blocks.STONE) && !anchors.hasLocks(), 120);
        ctx.runOnClient(c -> design.automatic(false));
    }
}
