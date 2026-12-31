package me.bluefunny.atelier.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.LoggerFactory;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.protocol.Values;

/** Both connected players have a single plot and waiting slot. Ignore the legacy global limit of one. */
public final class ScratchQueueProbe {
    private static volatile ServerPlayer suspended;

    private ScratchQueueProbe() {
    }

    public static boolean suspended(ServerPlayer player) {
        return player == suspended;
    }

    public static void check(ServerPlayer builder, ServerPlayer observer) {
        var space = new ScratchSpace();
        try {
            resume(space, builder, observer, false);
            resume(space, builder, observer, true);
            expire(space, builder, observer);
            LoggerFactory.getLogger("AtelierPortServer").info(
                    "Scratch queue permission recovery passed; two-player expiry, renewal and release contracts passed");
        } finally {
            suspended = null;
            space.leave(null);
        }
    }

    private static void resume(ScratchSpace space, ServerPlayer builder, ServerPlayer observer, boolean poll) {
        var first = call(space, builder, "allocate", null);
        expect(first, "ready");
        var current = call(space, observer, "allocate", null);
        expect(current, "ready");
        int height = observer.serverLevel().dimensionType().height();
        var corner = new BlockPos(31, height - 1, 15);
        if (!corner.equals(Values.point(first, "to")) || !corner.equals(Values.point(current, "to"))) {
            throw new AssertionError("Each player must receive a full-height two-chunk draft: " + first + " / "
                    + current);
        }
        if (space.world(builder) == space.world(observer)) {
            throw new AssertionError("Players shared a private draft dimension");
        }
        // Even an identical session string and a valid lease cannot cross the UUID boundary.
        try {
            call(space, observer, "release", first);
            throw new AssertionError("Another player released the builder's draft");
        } catch (IllegalArgumentException expected) {
            if (!"Invalid lease".equals(expected.getMessage())) {
                throw expected;
            }
        }
        var earlier = call(space, observer, "allocate", null);
        expect(earlier, "waiting_space");

        suspended = observer;
        var query = new JsonObject();
        query.addProperty("op", "list");
        var rows = space.manage(observer, query).getAsJsonArray("entries");
        var lease = current.get("lease");
        var draft = rows.asList().stream().map(row -> row.getAsJsonObject())
                .filter(row -> lease.equals(row.get("lease"))).findFirst()
                .orElseThrow(() -> new AssertionError("Missing current scratch lease: " + rows));
        var destroy = new JsonObject();
        destroy.addProperty("op", "destroy");
        destroy.add("lease", lease);
        destroy.addProperty("destroyVersion", Values.required(draft, "destroyVersion"));
        var list = space.manage(observer, destroy).getAsJsonArray("entries");
        if (ScratchSpace.canUse(observer) || list.size() != 1 || list.get(0).getAsJsonObject()
                .get("allocated").getAsBoolean()) {
            throw new AssertionError("The suspended player received a slot: " + list);
        }

        suspended = null;
        if (poll) {
            expect(call(space, observer, "read", earlier), "ready");
        } else {
            var world = builder.serverLevel().getServer().overworld();
            space.advance(world, world.getGameTime());
            var restored = space.manage(observer, query).getAsJsonArray("entries");
            if (restored.size() != 1 || !restored.get(0).getAsJsonObject().get("allocated").getAsBoolean()) {
                throw new AssertionError("Access returned but the queue still required a tool call: " + restored);
            }
        }
        var later = call(space, observer, "allocate", null);
        expect(later, "waiting_space");
        expect(call(space, observer, "read", earlier), "ready");
        call(space, observer, "release", earlier);
        expect(call(space, observer, "read", later), "ready");
        call(space, observer, "release", later);
        expect(call(space, builder, "read", first), "ready");
        call(space, builder, "release", first);
    }

    // Isolated server contract: the clients are connected, but execute management directly instead of clicking.
    private static void expire(ScratchSpace space, ServerPlayer builder, ServerPlayer observer) {
        var frozen = call(space, builder, "allocate", null);
        var queued = call(space, builder, "allocate", null);
        var active = call(space, observer, "allocate", null);
        expect(frozen, "ready");
        expect(queued, "waiting_space");
        expect(active, "ready");
        var run = request("run", active);
        run.addProperty("ticks", 400);
        run.addProperty("async", true);
        expect(space.call(observer, null, run).join(), "running");

        space.manage(builder, request("freeze", frozen));
        var world = builder.serverLevel().getServer().overworld();
        long now = world.getGameTime();
        space.advance(world, now + 11999);
        for (var receipt : new JsonObject[]{call(space, builder, "read", frozen),
                call(space, builder, "read", queued), call(space, observer, "read", active)}) {
            if (Values.flag(receipt, "expired", true)) {
                throw new AssertionError("Lease expired before ten minutes: " + receipt);
            }
        }
        int frame = call(space, observer, "read", active).get("elapsed").getAsInt();

        space.advance(world, now + 12000);
        expired(call(space, builder, "read", frozen), "player", false);
        expired(call(space, builder, "read", queued), "expired", true);
        var retained = call(space, observer, "read", active);
        expired(retained, "expired", false);
        if (retained.get("elapsed").getAsInt() != frame) {
            throw new AssertionError("An expired run advanced another frame: " + retained);
        }
        if (managed(space, builder, frozen).get("remaining").getAsInt() != 0
                || managed(space, builder, queued).get("remaining").getAsInt() != 0
                || managed(space, observer, active).get("remaining").getAsInt() != 0) {
            throw new AssertionError("Expired drafts still advertised time before renewal");
        }
        rejected(() -> space.manage(observer, request("resume", active)), "cannot resume");
        expired(call(space, observer, "read", active), "expired", false);

        var group = drafts(space, builder);
        var foreign = drafts(space, observer);
        if (group.size() != 2 || foreign.size() != 1
                || !foreign.get(0).getAsJsonObject().get("lease").equals(active.get("lease"))) {
            throw new AssertionError(
                    "Expired drafts were hidden or crossed player boundaries: " + group + " / " + foreign);
        }
        var freeze = request("freeze", frozen);
        rejected(() -> space.call(observer, null, freeze).join(), "Invalid lease");
        var resume = request("resume", frozen);
        rejected(() -> space.call(observer, null, resume).join(), "Invalid lease");
        rejected(() -> space.call(builder, null, resume).join(), "protected freeze");

        var direct = request("renew", frozen);
        rejected(() -> space.call(builder, null, direct).join(), "player approval");
        var review = request("renewReview", frozen);
        rejected(() -> space.manage(observer, review), "Invalid lease");
        var consent = space.manage(builder, review);
        if (!Values.flag(consent, "allocated", false)
                || !managed(space, builder, frozen).get("number").equals(consent.get("number"))) {
            throw new AssertionError("Review selected the wrong expired plot: " + consent);
        }
        var approve = request("renewApprove", frozen);
        approve.add("renewVersion", consent.get("renewVersion"));
        rejected(() -> space.manage(observer, approve), "Invalid lease");
        var remoteList = request("list", null);
        remoteList.addProperty("owner", builder.getUUID().toString());
        var listed = space.manage(observer, remoteList);
        if (Values.flag(listed, "allowed", false) && listed.getAsJsonArray("entries").asList().stream()
                .map(row -> row.getAsJsonObject()).anyMatch(row -> row.has("renewVersion"))) {
            throw new AssertionError("A delegated manager received owner-only renewal versions: " + listed);
        }
        remoteRejected(space, observer, builder, approve);
        remoteRejected(space, observer, builder, review);
        approve.addProperty("conversation", "unrelated");
        rejected(() -> space.manage(builder, approve), "Invalid lease");
        approve.addProperty("conversation", "queue");
        renewed(space.manage(builder, approve));
        rejected(() -> space.manage(builder, approve), "expired draft");
        var stillFrozen = call(space, builder, "read", frozen);
        expect(stillFrozen, "frozen");
        if (Values.flag(stillFrozen, "expired", true)
                || !"player".equals(Values.required(stillFrozen, "freezeReason"))) {
            throw new AssertionError("Renewal cleared an independent player freeze: " + stillFrozen);
        }
        var activeSeconds = managed(space, builder, frozen).get("remaining");
        space.manage(builder, resume);
        expect(call(space, builder, "read", frozen), "ready");
        if (activeSeconds.getAsInt() != 600
                || !activeSeconds.equals(managed(space, builder, frozen).get("remaining"))) {
            throw new AssertionError("Manual resume changed the active renewal clock");
        }

        var waitingReview = space.manage(builder, request("renewReview", queued));
        if (Values.flag(waitingReview, "allocated", true)) {
            throw new AssertionError("Review misreported an expired queue entry: " + waitingReview);
        }
        var waitingApprove = request("renewApprove", queued);
        waitingApprove.add("renewVersion", waitingReview.get("renewVersion"));
        space.manage(builder, request("freeze", queued));
        rejected(() -> space.manage(builder, waitingApprove), "changed");
        var queuedRow = managed(space, builder, queued);
        waitingApprove.remove("conversation");
        waitingApprove.add("renewVersion", queuedRow.get("renewVersion"));
        renewed(space.manage(builder, waitingApprove));
        var renewedQueue = managed(space, builder, queued);
        if (!"frozen".equals(Values.required(renewedQueue, "state"))
                || !"player".equals(Values.required(renewedQueue, "freezeReason"))
                || Values.flag(renewedQueue, "expired", true) || Values.flag(renewedQueue, "allocated", true)
                || renewedQueue.get("remaining").getAsInt() != 600) {
            throw new AssertionError("Management renewal did not preserve the queued player freeze: " + renewedQueue);
        }

        var release = request("releaseDrafts", null);
        release.add("drafts", group);
        rejected(() -> space.manage(builder, release), "changed");
        var current = drafts(space, builder);
        release.add("drafts", current);
        rejected(() -> space.manage(observer, release), "changed");
        remoteRejected(space, observer, builder, release);
        var partial = new JsonArray();
        partial.add(current.get(0));
        release.add("drafts", partial);
        rejected(() -> space.manage(builder, release), "changed");
        if (!current.equals(drafts(space, builder)) || !foreign.equals(drafts(space, observer))) {
            throw new AssertionError("Rejected group release changed retained drafts");
        }
        release.add("drafts", current);
        var released = space.manage(builder, release);
        if (released.get("released").getAsInt() != 2 || !drafts(space, builder).isEmpty()
                || !foreign.equals(drafts(space, observer))) {
            throw new AssertionError("Group release did not release exactly the confirmed set: " + released);
        }
        rejected(() -> space.manage(builder, release), "changed");
        call(space, observer, "release", active);
        if (!drafts(space, observer).isEmpty()) {
            throw new AssertionError("Manual release left the expired active lease in draft management");
        }
    }

    private static JsonArray drafts(ScratchSpace space, ServerPlayer owner) {
        return space.manage(owner, request("conversationDrafts", null)).getAsJsonArray("drafts");
    }

    private static JsonObject managed(ScratchSpace space, ServerPlayer owner, JsonObject lease) {
        return space.manage(owner, request("list", null)).getAsJsonArray("entries").asList().stream()
                .map(row -> row.getAsJsonObject()).filter(row -> lease.get("lease").equals(row.get("lease")))
                .findFirst().orElseThrow(() -> new AssertionError("Missing managed draft " + lease));
    }

    private static void renewed(JsonObject result) {
        if (!Values.flag(result, "renewed", false)) {
            throw new AssertionError("Owner-approved renewal failed: " + result);
        }
    }

    private static void expired(JsonObject receipt, String reason, boolean queued) {
        expect(receipt, "frozen");
        if (!Values.flag(receipt, "expired", false) || !reason.equals(Values.required(receipt, "freezeReason"))
                || Values.flag(receipt, "queued", !queued) != queued || receipt.has("leaseTicks")
                || receipt.has("renewVersion") || receipt.has("destroyVersion")) {
            throw new AssertionError("Wrong expired state or exposed management details: " + receipt);
        }
    }

    private static void remoteRejected(ScratchSpace space, ServerPlayer caller, ServerPlayer owner, JsonObject args) {
        var remote = args.deepCopy();
        remote.addProperty("owner", owner.getUUID().toString());
        try {
            var reply = space.manage(caller, remote);
            if (Values.flag(reply, "allowed", true)) {
                throw new AssertionError("A delegated manager performed an owner-only action: " + reply);
            }
        } catch (IllegalArgumentException failure) {
            if (!failure.getMessage().contains("Only the owner")) {
                throw failure;
            }
        }
    }

    private static void rejected(Runnable action, String reason) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            if (!failure.getMessage().contains(reason)) {
                throw failure;
            }
            return;
        }
        throw new AssertionError("Expected scratch rejection: " + reason);
    }

    private static JsonObject call(ScratchSpace space, ServerPlayer player, String operation, JsonObject lease) {
        var args = request(operation, lease);
        if ("allocate".equals(operation)) {
            args.add("chunks", JsonParser.parseString("[2,1]"));
        }
        return space.call(player, null, args).join();
    }

    private static JsonObject request(String operation, JsonObject lease) {
        var args = new JsonObject();
        args.addProperty("conversation", "queue");
        args.addProperty("op", operation);
        if (lease != null) {
            args.add("lease", lease.get("lease"));
        }
        return args;
    }

    private static void expect(JsonObject lease, String expected) {
        if (!expected.equals(lease.get("state").getAsString())) {
            throw new AssertionError("Expected " + expected + ", received " + lease);
        }
    }
}
