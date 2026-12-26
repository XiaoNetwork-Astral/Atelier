package me.bluefunny.atelier.server;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.test.TestAccess;

public final class StopReceiptTest {
    private StopReceiptTest() {
    }

    public static void run(ServerPlayer player) {
        var level = player.level();
        var target = new BlockPos(player.getBlockX(), level.getMaxY() - 8, player.getBlockZ());
        require(NativeBatch.canBuild(player) && level.getChunkSource().getChunkNow(target.getX() >> 4,
                target.getZ() >> 4) != null && level.getBlockState(target).isAir()
                && level.getBlockState(target.above()).isAir(), "Expected permission and two loaded air blocks");

        var book = ProjectBook.get(level, player.getUUID());
        var originalProject = book.selected();
        var overview = ProjectBook.Overview.parse(new JsonObject(), false);
        var emptyHistory = new BuildHistory(player.getUUID());
        var before = book.overview(overview, emptyHistory);
        try {
            select(book, "stop-receipt-test-" + UUID.randomUUID());
            var site = new Worksite(player);

            try {
                verify(site, player, target);
                verifyPendingRevocation(new Worksite(player), player, target);
            } finally {
                site.action(player, action("stop", null));
            }
        } finally {
            select(book, originalProject);
        }

        require(before.equals(book.overview(overview, emptyHistory)), "The original project changed");
        require(level.getBlockState(target).isAir() && level.getBlockState(target.above()).isAir(),
                "The test must stop its actions before any dispatch");
        LoggerFactory.getLogger(StopReceiptTest.class).info("Atelier stop receipt regression passed");
    }

    private static void verifyPendingRevocation(Worksite site, ServerPlayer player, BlockPos target) {
        var conversation = UUID.randomUUID();
        AccessTest.claim(site, player, conversation, UUID.randomUUID(), target);
        var args = buildAt(target, conversation);
        var delayed = new CompletableFuture<BuildPlan>();
        var submitted = site.submit(player, args, () -> delayed);
        try {
            require(!submitted.isDone(), "Test requires a pending plan");
            TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
            site.tick();
            require(submitted.isDone(), "Revocation left a plan awaiting survey");
        } finally {
            TestAccess.restore();
            delayed.complete(BuildPlan.parse(player.level(), args));
        }

        requireReceipt(submitted.join(), args.get("request").getAsString(), "stopped", 0);
        site.tick();
    }

    private static void verify(Worksite site, ServerPlayer player, BlockPos target) {
        var conversation = UUID.randomUUID();
        AccessTest.claim(site, player, conversation, UUID.randomUUID(), target, target.above());
        var cancelled = buildAt(target, conversation);
        var cancelledId = cancelled.get("request").getAsString();
        var delayed = new CompletableFuture<BuildPlan>();
        // Hold the server's plan future. The retry uses no data from the original reply.
        var first = site.submit(player, cancelled, () -> delayed);
        try {
            require(!first.isDone() && site.action(player, action("list", null)).get("planning").getAsInt() == 1,
                    "Expected one request to be preparing at stop");
            verifySelectionWhileBusy(site, player);
            var stop = site.action(player, action("stop", null));
            require(stop.get("cancelledPlans").getAsInt() == 1 && stop.getAsJsonArray("actions").size() == 1,
                    "The all-stop reply did not record the preparing request");
            requireReceipt(stop.getAsJsonArray("actions").get(0).getAsJsonObject(), cancelledId, "stopped", 0);

            var fresh = buildAt(target.above(), conversation);
            var freshId = fresh.get("request").getAsString();
            var failed = site.submit(player, fresh,
                    () -> CompletableFuture.failedFuture(new IllegalStateException("Test plan failure")));
            require(failed.isCompletedExceptionally(), "Expected the ordinary planning failure");
            var accepted = site.submit(player, fresh,
                    () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), fresh)));
            requireReceipt(accepted.getNow(null), freshId, "queued", 1);
            verifySelectionWhileBusy(site, player);

            requireReceipt(site.action(player, action("status", cancelledId)), cancelledId, "stopped", 0);
            requireReceipt(retry(site, player, cancelled), cancelledId, "stopped", 0);
            require(delayed.complete(BuildPlan.parse(player.level(), cancelled)), "Expected the late plan to finish");
            require(site.action(player, action("list", null)).get("planning").getAsInt() == 0,
                    "A stopped plan returned to the preparation queue");
            requireReceipt(first.getNow(null), cancelledId, "stopped", 0);

            site.action(player, action("stop", null));
            requireReceipt(retry(site, player, fresh), freshId, "stopped", 1);

            var preview = buildAt(target.above(), conversation);
            preview.addProperty("preview", true);
            var previewId = preview.get("request").getAsString();
            requireReceipt(site.submit(player, preview,
                    () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), preview))).getNow(null),
                    previewId, "preview", 1);
            verifySelectionWhileBusy(site, player);
            requireReceipt(site.action(player, action("status", previewId)), previewId, "preview", 1);
            requireReceipt(site.action(player, action("stop", previewId)), previewId, "stopped", 1);

            var project = site.project(player, new JsonObject()).get("project").getAsString();
            var other = "settled-stop-" + UUID.randomUUID();
            require(other.equals(site.project(player, projectSelection(other)).get("project").getAsString()),
                    "A finished preview still blocked switching projects");
            site.project(player, projectSelection(project));

            var recovered = new Worksite(player);
            var saved = recovered.action(player, action("status", cancelledId));
            requireReceipt(saved, cancelledId, "stopped", 0);
            require(saved.get("archived").getAsBoolean(), "Expected the saved receipt after recreating the worksite");
            requireReceipt(retry(recovered, player, cancelled), cancelledId, "stopped", 0);
        } finally {
            delayed.cancel(false);
        }
    }

    private static void verifySelectionWhileBusy(Worksite site, ServerPlayer player) {
        var overview = site.project(player, new JsonObject());
        var current = overview.get("project").getAsString();
        var list = action("projects", null);
        var projects = site.project(player, list);
        var actions = site.action(player, action("list", null));
        var same = projectSelection(current);
        require(overview.equals(site.project(player, same)), "Reselecting did not return the current overview");
        var other = projectSelection("blocked-switch-" + UUID.randomUUID());
        requireSelectionFailure(site, player, other, IllegalStateException.class);
        other.addProperty("offset", -1);
        requireSelectionFailure(site, player, other, IllegalArgumentException.class);
        same.addProperty("offset", -1);
        requireSelectionFailure(site, player, same, IllegalArgumentException.class);
        require(projects.equals(site.project(player, list)) && actions.equals(site.action(player, action("list", null)))
                && overview.equals(site.project(player, new JsonObject())),
                "Selection attempts changed project registration, history or pending work");
    }

    private static JsonObject projectSelection(String project) {
        var args = action("select", null);
        args.addProperty("project", project);
        return args;
    }

    private static void requireSelectionFailure(Worksite site, ServerPlayer player, JsonObject selection,
            Class<? extends RuntimeException> expected) {
        try {
            site.project(player, selection);
        } catch (RuntimeException failure) {
            require(expected.isInstance(failure), "Unexpected selection failure: " + failure);
            return;
        }

        throw new AssertionError("Selection should have failed: " + selection);
    }

    private static JsonObject retry(Worksite site, ServerPlayer player, JsonObject original) {
        return site.submit(player, original.deepCopy(), () -> {
            throw new AssertionError("A stopped request called its plan supplier");
        }).getNow(null);
    }

    private static JsonObject buildAt(BlockPos pos, UUID conversation) {
        var part = new JsonObject();
        part.add("from", Values.point(pos));
        part.addProperty("block", "minecraft:stone");
        var parts = new JsonArray();
        parts.add(part);
        var args = new JsonObject();
        args.addProperty("request", UUID.randomUUID().toString());
        args.add("parts", parts);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("agent", "MCP@" + conversation);
        return args;
    }

    private static JsonObject action(String operation, String id) {
        var args = new JsonObject();
        args.addProperty("op", operation);
        if (id != null) {
            args.addProperty("action", id);
        }

        return args;
    }

    private static void select(ProjectBook book, String project) {
        var args = new JsonObject();
        args.addProperty("project", project);
        book.select(ProjectBook.Overview.parse(args, true));
    }

    private static void requireReceipt(JsonObject receipt, String id, String phase, int planned) {
        require(receipt != null && id.equals(Values.text(receipt, "action", ""))
                && phase.equals(Values.text(receipt, "phase", "")) && receipt.get("planned").getAsInt() == planned
                && receipt.get("changed").getAsInt() == 0 && receipt.get("processed").getAsInt() == 0
                && receipt.get("unconfirmed").getAsInt() == 0,
                "Unexpected " + phase + " receipt for " + id + ": " + receipt);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
