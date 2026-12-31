package me.bluefunny.atelier.server;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.ProjectRegions;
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

        var site = new Worksite(player);
        var unrelatedRoots = new JsonArray();
        unrelatedRoots.add(new ProjectRegions.Root(1, UUID.randomUUID(), BlockBox.of(target.below())).encode());
        var unrelated = historyRequest(unrelatedRoots, 1);
        var before = site.project(player, unrelated);
        try {
            verify(site, player, target);
            verifyPendingRevocation(new Worksite(player), player, target);
            site.clearClaims();
            verifyRepeatedStop(site, player, target);
        } finally {
            site.action(player, action("stop", null));
        }

        require(before.equals(site.project(player, unrelated)), "An unrelated project gained stop receipts");
        require(level.getBlockState(target).isAir() && level.getBlockState(target.above()).isAir(),
                "The test must stop its actions before any dispatch");
        LoggerFactory.getLogger(StopReceiptTest.class).info("Atelier stop receipt regression passed");
    }

    private static void verifyRepeatedStop(Worksite site, ServerPlayer player, BlockPos target) {
        var conversation = UUID.randomUUID();
        var version = UUID.randomUUID();
        var retired = buildAt(target, conversation);
        var current = buildAt(target, conversation);
        retired.addProperty("review", version.toString());
        current.addProperty("review", version.toString());
        AccessTest.claim(site, player, conversation, UUID.randomUUID(), target);
        AccessTest.read(site, player, conversation, target);
        var first = AccessTest.await(site, site.submit(player, retired,
                () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), retired))));
        var stop = action("stop", first.get("action").getAsString());
        stop.addProperty("conversation", conversation.toString());
        var terminal = site.action(player, stop);
        requireReceipt(terminal, first.get("action").getAsString(), "stopped", 1);

        var replacement = AccessTest.await(site, site.submit(player, current,
                () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), current))));
        var approval = new JsonObject();
        approval.addProperty("conversation", conversation.toString());
        approval.addProperty("version", version.toString());
        var actions = new JsonArray();
        actions.add(replacement.get("action"));
        approval.add("actions", actions);
        require(Values.flag(AccessTest.await(site, site.prepareDesign(player, "design_present", approval)),
                "presented", false), "Replacement could not be reviewed");
        require(terminal.equals(site.action(player, stop)), "A repeated stop changed a terminal receipt");
        require(Values.flag(AccessTest.await(site, site.prepareDesign(player, "design_approve", approval)),
                "started", false), "Stopping the old terminal action invalidated the replacement review");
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
            delayed.complete(BuildPlan.request(player.level(), args));
        }

        requireReceipt(submitted.join(), args.get("request").getAsString(), "stopped", 0);
        site.tick();
    }

    private static void verify(Worksite site, ServerPlayer player, BlockPos target) {
        var conversation = UUID.randomUUID();
        AccessTest.claim(site, player, conversation, UUID.randomUUID(), target, target.above());
        var roots = new JsonArray();
        roots.add(new ProjectRegions.Root(1, UUID.randomUUID(), BlockBox.of(target)).encode());
        roots.add(new ProjectRegions.Root(2, UUID.randomUUID(), BlockBox.of(target.above())).encode());
        var lower = historyRequest(roots, 1);
        var upper = historyRequest(roots, 2);

        var cancelled = buildAt(target, conversation);
        var cancelledId = cancelled.get("request").getAsString();
        var delayed = new CompletableFuture<BuildPlan>();
        // Hold the server's plan future. The retry uses no data from the original reply.
        var first = site.submit(player, cancelled, () -> delayed);
        try {
            require(!first.isDone() && site.action(player, action("list", null)).get("planning").getAsInt() == 1,
                    "Expected one request to be preparing at stop");
            require(receiptIn(verifyProjectsWhileBusy(site, player, lower), cancelledId) == null,
                    "An unplanned request appeared in project history");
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
                    () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), fresh)));
            requireReceipt(accepted.getNow(null), freshId, "queued", 1);
            requireReceipt(receiptIn(verifyProjectsWhileBusy(site, player, upper), freshId), freshId, "queued", 1);

            requireReceipt(site.action(player, action("status", cancelledId)), cancelledId, "stopped", 0);
            requireReceipt(retry(site, player, cancelled), cancelledId, "stopped", 0);
            require(delayed.complete(BuildPlan.request(player.level(), cancelled)), "Expected the late plan to finish");
            require(site.action(player, action("list", null)).get("planning").getAsInt() == 0,
                    "A stopped plan returned to the preparation queue");
            requireReceipt(first.getNow(null), cancelledId, "stopped", 0);

            site.action(player, action("stop", null));
            requireReceipt(retry(site, player, fresh), freshId, "stopped", 1);

            var preview = buildAt(target, conversation);
            preview.addProperty("preview", true);
            var previewId = preview.get("request").getAsString();
            requireReceipt(site.submit(player, preview,
                    () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), preview))).getNow(null),
                    previewId, "preview", 1);
            var active = verifyProjectsWhileBusy(site, player, lower);
            requireReceipt(receiptIn(active, previewId), previewId, "preview", 1);
            requireReceipt(site.action(player, action("status", previewId)), previewId, "preview", 1);
            requireReceipt(site.action(player, action("stop", previewId)), previewId, "stopped", 1);
            requireReceipt(retry(site, player, preview), previewId, "stopped", 1);

            var lowerHistory = site.project(player, lower);
            var upperHistory = site.project(player, upper);
            requireReceipt(receiptIn(lowerHistory, previewId), previewId, "stopped", 1);
            requireReceipt(receiptIn(upperHistory, freshId), freshId, "stopped", 1);
            require(receiptIn(lowerHistory, freshId) == null && receiptIn(upperHistory, previewId) == null,
                    "Touching faces joined unrelated project histories");

            roots.add(new ProjectRegions.Root(3, UUID.randomUUID(), BlockBox.of(target, target.above())).encode());
            var merged = site.project(player, upper);
            var project = merged.getAsJsonObject("project");
            require(project.get("region").getAsInt() == 1 && project.getAsJsonArray("members").size() == 3,
                    "The bridge did not merge the two projects under the oldest root");
            requireReceipt(receiptIn(merged, previewId), previewId, "stopped", 1);
            requireReceipt(receiptIn(merged, freshId), freshId, "stopped", 1);
            require(receiptIn(merged, cancelledId) == null, "An unplanned stop was assigned a footprint");
            roots.remove(2);
            require(lowerHistory.equals(site.project(player, lower))
                    && upperHistory.equals(site.project(player, upper)),
                    "Removing the bridge did not restore the original project histories");

            var recovered = new Worksite(player);
            var saved = recovered.action(player, action("status", cancelledId));
            requireReceipt(saved, cancelledId, "stopped", 0);
            require(saved.get("archived").getAsBoolean(), "Expected the saved receipt after recreating the worksite");
            requireReceipt(retry(recovered, player, cancelled), cancelledId, "stopped", 0);
            var archived = receiptIn(recovered.project(player, upper), freshId);
            requireReceipt(archived, freshId, "stopped", 1);
            require(archived.get("archived").getAsBoolean(), "Grouped history did not recover the stopped action");
        } finally {
            delayed.cancel(false);
        }
    }

    private static JsonObject verifyProjectsWhileBusy(Worksite site, ServerPlayer player, JsonObject query) {
        var list = new JsonObject();
        list.addProperty("op", "projects");
        var roots = query.getAsJsonArray("projectRoots");
        list.add("projectRoots", roots);
        var actions = site.action(player, action("list", null));
        var projects = site.project(player, list);
        require(projects.getAsJsonArray("projects").size() == 2, "Expected two visible projects while busy");
        var history = site.project(player, query);

        var invalid = historyRequest(roots, query.get("region").getAsInt());
        invalid.addProperty("offset", -1);
        try {
            site.project(player, invalid);
        } catch (IllegalArgumentException expected) {
            require(projects.equals(site.project(player, list)) && history.equals(site.project(player, query))
                    && actions.equals(site.action(player, action("list", null))),
                    "Project queries changed grouping, history or pending work");
            return history;
        }

        throw new AssertionError("A negative history offset should have failed");
    }

    private static JsonObject historyRequest(JsonArray roots, int region) {
        var args = new JsonObject();
        args.addProperty("op", "history");
        args.addProperty("region", region);
        args.add("projectRoots", roots);
        return args;
    }

    private static JsonObject receiptIn(JsonObject history, String id) {
        for (var item : history.getAsJsonArray("history")) {
            var receipt = item.getAsJsonObject();
            if (id.equals(Values.required(receipt, "action"))) {
                return receipt;
            }
        }

        return null;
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
