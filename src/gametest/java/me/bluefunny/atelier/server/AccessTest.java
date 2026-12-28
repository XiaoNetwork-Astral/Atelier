package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.HistoryStorageProbe;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class AccessTest {
    private AccessTest() {
    }

    public static void leaveBeforePoll(ServerPlayer player) {
        require(WorkOrigin.finishDeparture(player), "The forced visit did not return synchronously");
    }

    public static void run(ServerPlayer player) {
        var peers = new HashMap<UUID, Worksite>();
        var site = new Worksite(player, peers);
        peers.put(player.getUUID(), site);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var task = UUID.randomUUID();
        var target = new BlockPos(12, player.level().getMaxY() - 8, 4);

        try {
            read(site, player, first, target);
            denied("claim", () -> build(site, player, first, target, target, null));
            claim(site, player, first, task, target);
            denied("overlap", () -> claim(site, player, second, UUID.randomUUID(), target));
            // A different player's site must contend even if the conversation ID is identical.
            var other = new Worksite(player, peers);
            peers.put(UUID.randomUUID(), other);
            denied("overlap", () -> claim(other, player, first, task, target));
            denied("claim", () -> build(site, player, first, target, target.east(), null));
            HistoryStorageProbe.run(player);
            verifyPagedTargets(player);
            verifyPageProtections(player);
            verifyCancellation(site, player, first, task, target);
            var version = UUID.randomUUID();
            var draft = build(site, player, first, target, target.east(), version);
            var review = new JsonObject();
            review.addProperty("version", version.toString());
            review.addProperty("conversation", first.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(draft, "action"))));
            var foreign = new JsonObject();
            foreign.addProperty("conversation", second.toString());
            foreign.add("action", draft.get("action"));
            foreign.addProperty("review", version.toString());
            denied("conversation", () -> site.action(player, foreign));
            denied("conversation", () -> site.projection(foreign));

            var protect = new JsonObject();
            protect.addProperty("op", "put");
            protect.addProperty("name", "foreign");
            protect.addProperty("kind", "protect");
            protect.addProperty("conversation", second.toString());
            protect.add("area", Values.box(BlockBox.of(target)));
            denied("overlap", () -> site.project(player, protect));
            foreign.add("request", draft.get("action"));
            denied("conversation", () -> site.submit(player, foreign, () -> null));
            denied("claim", () -> site.design(player, "design_present", review));
            claim(site, player, first, task, target, target.east());
            require(site.design(player, "design_present", review).has("presented"), "Union of claimed cells");
            claim(site, player, first, task);
            denied("claim", () -> site.design(player, "design_approve", review));
            claim(site, player, first, task, target, target.east());
            require(site.design(player, "design_approve", review).has("started"), "Valid approval");
            claim(site, player, first, task);

            var status = new JsonObject();
            status.addProperty("conversation", first.toString());
            status.add("action", draft.get("action"));
            require("stopped".equals(Values.text(site.action(player, status), "phase", "")), "Late queued write");
            require(player.level().getBlockState(target).isAir(), "Unexpected mutation");

            var masks = new JsonObject();
            masks.add("read_only", new JsonArray());
            var denied = new JsonArray();
            denied.add(Values.box(BlockBox.of(target.below(), target.above())));
            masks.add("private", denied);
            SelectionAccess.install(player.level(), player.getUUID(), masks);
            denied("private", () -> read(site, player, first, target));
            denied("private", () -> claim(site, player, second, task, target));
            read(site, player, first, target.east());
            claim(site, player, first, task, target.west(), target.east());
            var sparse = UUID.randomUUID();
            var sparseDraft = build(site, player, first, target.west(), target.east(), sparse, true);
            review.addProperty("version", sparse.toString());
            review.add("actions", AtelierPackets.designActions(Set.of(Values.required(sparseDraft, "action"))));
            require(site.design(player, "design_present", review).has("presented"),
                    "Private hole blocked sparse design");
            site.design(player, "design_discard", review);
            claim(site, player, first, task);
            SelectionAccess.leave(player.getUUID());
            claim(site, player, second, task, target);
            read(site, player, second, target);
            verifyProjects(site, player, second, target, Values.id(sparseDraft, "action"));
            verifyStops(site, player, second, target);
            verifyReads(site, player, first, second, target);
        } finally {
            SelectionAccess.leave(player.getUUID());
            site.stop("End test");
        }
    }

    private static void verifyPagedTargets(ServerPlayer player) {
        var owner = player.getUUID();
        var history = new BuildHistory(owner);
        var air = new ObservedBlock(BlockImage.of(Blocks.AIR.defaultBlockState()), 0);
        var stone = BlockImage.of(Blocks.STONE.defaultBlockState());
        var edits = new ArrayList<NativeBatch.Edit>();
        for (var pos : BlockPos.betweenClosed(0, 100, 0, 31, 115, 15)) {
            edits.add(new NativeBatch.Edit(pos.immutable(), air, stone));
        }

        var door = new BlockPos(32, 100, 0);
        for (var half : DoubleBlockHalf.values()) {
            edits.add(new NativeBatch.Edit(
                    half == DoubleBlockHalf.LOWER
                            ? door
                            : door.above(),
                    air, BlockImage.of(Blocks.OAK_DOOR.defaultBlockState()
                            .setValue(DoorBlock.HALF, half))));
        }

        var goal = history.add(new BuildAction(UUID.randomUUID(), owner, "test", "door", 1,
                edits, Map.of()));
        goal.stage(UUID.randomUUID());
        var occupied = goal.targetsFrom(0);
        BuildAction.approveDesign(List.of(goal), 0);
        require(goal.pages().size() == 8192 && goal.edits().size() == 8194 && goal.targetsFrom(8192).contains(door),
                "Door not in linked tail");
        var remaining = goal.targetsFrom(1);
        require(remaining.size() == 8193 && !remaining.contains(goal.edits().getFirst().pos())
                && remaining.contains(goal.edits().get(1).pos()) && goal.targetsFrom(8193).size() == 1,
                "Cursor page or linked tail omitted");
        var far = List.of(BlockBox.of(door.offset(800, 0, 0)));
        var masked = List.of(BlockBox.of(door));
        require(!new SelectionAccess(far, far).privateAction(goal) && !new SelectionAccess(far, far).restricted(goal)
                && new SelectionAccess(masked, far).privateAction(goal)
                && new SelectionAccess(far, masked).restricted(goal),
                "Wrong access for a paged action");

        var cycle = new RepairCycle(history, List.of(goal), Map.of(), occupied);
        var changed = new SectionCells();
        changed.add(door);
        var extra = new BuildAction(UUID.randomUUID(), owner, "test", "extra", 1,
                List.of(new NativeBatch.Edit(door, air, stone)), Map.of());
        denied("original targets", () -> cycle.checkAddition(extra, changed));
        verifyReplannedDoor(player, cycle, goal, door);
        goal.stop("Test complete");
        require(goal.intersects(changed), "Archived door lost");
    }

    private static void verifyReplannedDoor(ServerPlayer player, RepairCycle cycle, BuildAction goal, BlockPos door) {
        var top = door.above();
        var both = Set.of(door, top);
        var mask = new SelectionAccess(List.of(), List.of());
        player.level().getChunkAt(door);
        var view = WorldSurvey.read(player, BlockBox.of(door, top), false).join();
        var halves = goal.edits().subList(goal.pages().size(), goal.edits().size());
        cycle.inspect(goal, halves, view, mask, p -> false, both);
        var decision = cycle.finish(player);
        var positions = new JsonArray();
        positions.add(Values.point(door));
        positions.add(Values.point(top));
        decision.add("positions", positions);
        decision.addProperty("reason", "Replace both oak halves with spruce");
        var version = UUID.randomUUID();
        cycle.decide(player, decision, version);

        var replacements = halves.stream().map(e -> new NativeBatch.Edit(e.pos(), e.before(),
                BlockImage.of(Blocks.SPRUCE_DOOR.defaultBlockState().setValue(DoorBlock.HALF,
                        e.target().state().getValue(DoorBlock.HALF)))))
                .toList();
        var correction = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "spruce", 1,
                EditPages.store(replacements), Map.of());
        try {
            correction.stage(version);
            var occupied = correction.targetsFrom(0);
            var references = BuildAction.approveDesign(List.of(correction), 0);
            require(correction.pages() != null && correction.pages().isEmpty(), "Expected a detached pair");
            cycle.start(List.of(correction), references, occupied);
            cycle.inspect(goal, halves, view, mask, p -> false, both);
            cycle.inspect(correction, correction.edits(), view, mask, p -> false, both);
            var result = cycle.finish(player);
            require(result.get("remaining").getAsInt() == 2 && result.get("blocked").getAsInt() == 2,
                    result.toString());
            for (var entry : result.getAsJsonArray("differences")) {
                require(entry.getAsJsonObject().get("target").getAsString().contains("spruce_door"), result.toString());
            }
        } finally {
            correction.stop("Test complete");
            correction.releaseStorage();
            cycle.clear();
        }
    }

    private static void verifyPageProtections(ServerPlayer player) {
        var start = new BlockPos(2, 200, 2);
        var next = start.above(16);
        var part = Values.box(BlockBox.of(start, start.offset(15, 33, 15)));
        part.addProperty("block", "stone");
        var args = new JsonObject();
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        var plan = BuildPlan.request(player.level(), args);
        require(plan.paged(), "Need multiple pages");

        var protectedAreas = Map.of("A", BlockBox.of(start), "B", BlockBox.of(next), "C", BlockBox.of(next));
        while (plan.nextPage()) {
            var draft = plan.prepare(player, plan.survey(player).join(), protectedAreas);
            require(draft.edits().stream().noneMatch(e -> e.pos().equals(start) || e.pos().equals(next)),
                    "Protected target not excluded");
        }

        require(plan.feedback().getAsJsonObject("projectProtection").getAsJsonArray("entries").size() == 3,
                "Cross-page overlapping protection missing");
    }

    private static void verifyCancellation(Worksite site, ServerPlayer player, UUID first, UUID task, BlockPos target) {
        var version = UUID.randomUUID();
        claim(site, player, first, task, target, target.east());
        var left = build(site, player, first, target, target, version);
        var right = build(site, player, first, target.east(), target.east(), version);
        var review = new JsonObject();
        review.addProperty("version", version.toString());
        review.addProperty("conversation", first.toString());
        review.add("actions", AtelierPackets
                .designActions(Set.of(Values.required(left, "action"), Values.required(right, "action"))));
        require(site.design(player, "design_present", review).has("presented"), "Two-action review");
        review.addProperty("automaticApproval", UUID.randomUUID().toString());
        var pending = site.prepareDesign(player, "design_approve", review);
        require(!pending.isDone(), "Expected deferred approval");

        var stale = review.deepCopy();
        stale.addProperty("automaticApproval", UUID.randomUUID().toString());
        require(!site.prepareDesign(player, "design_cancel_approval", stale).join().has("cancelled"), "Stale cancel");
        require(site.prepareDesign(player, "design_cancel_approval", review).join().has("cancelled"), "Cancel failed");
        site.tick();
        require(pending.isDone() && pending.join().has("awaitingPlayer") && player.level().isEmptyBlock(target),
                "Cancelled preflight mutated world");
        review.remove("automaticApproval");
        require(site.design(player, "design_approve", review).has("started"), "Manual approval unavailable");
        require(!site.prepareDesign(player, "design_cancel_approval", stale).join().has("cancelled"),
                "Late cancellation");
        claim(site, player, first, task, target);
        claim(site, player, first, task);
        claim(site, player, first, task, target);
    }

    private static void verifyProjects(Worksite site, ServerPlayer player, UUID caller, BlockPos target, UUID sparse) {
        var roots = new JsonArray();
        var args = new JsonObject();
        args.addProperty("conversation", caller.toString());
        args.addProperty("op", "history");
        args.add("projectRoots", roots);
        roots.add(new ProjectRegions.Root(42, UUID.randomUUID(), BlockBox.of(target)).encode());
        roots.add(new ProjectRegions.Root(3, UUID.randomUUID(), BlockBox.of(target.west())).encode());
        args.addProperty("region", 42);
        require(!site.project(player, args).toString().contains(sparse.toString()),
                "Sparse hole counted as construction");
        args.addProperty("region", 3);
        var result = site.project(player, args);
        require(result.toString().contains(sparse.toString()) && !result.toString().contains("agent"),
                "Missing shared receipt or leaked agent");
        roots.add(new ProjectRegions.Root(13, UUID.randomUUID(), BlockBox.of(target.west(), target)).encode());

        var merged = site.project(player, args);
        require(merged.getAsJsonObject("project").get("region").getAsInt() == 42, "Wrong project leader");
        args.addProperty("op", "put");
        args.addProperty("kind", "protect");
        args.addProperty("name", "watch");
        args.add("area", Values.box(BlockBox.of(target.west())));
        site.project(player, args);
        args.addProperty("op", "remove");
        var request = site.project(player, args);
        require(request.has("protectionVersion") && !request.has("removed"), "Silent removal");
        args.add("protectionVersion", request.get("protectionVersion"));
        require(Values.flag(site.project(player, args), "removed", false), "Approval did not apply");
    }

    private static void verifyStops(Worksite site, ServerPlayer player, UUID conversation, BlockPos target) {
        var stop = new JsonObject();
        stop.addProperty("conversation", conversation.toString());
        stop.addProperty("op", "stop");
        var status = new JsonObject();
        status.addProperty("conversation", conversation.toString());
        for (var source : List.of("model", "player")) {
            var action = build(site, player, conversation, target, target, null).get("action");
            status.add("action", action);
            if (source.equals("model")) {
                stop.add("action", action);
            } else {
                stop.remove("action");
                stop.addProperty("stopSource", source);
            }

            site.action(player, stop);
            var receipt = site.action(player, status);
            require(("Stopped by " + source).equals(Values.text(receipt, "reason", "")), receipt.toString());
        }
        require(player.level().getBlockState(target).isAir(), "Stopped work was committed");
    }

    private static void verifyReads(Worksite site, ServerPlayer player, UUID first, UUID second, BlockPos target) {
        var level = player.level();
        var marks = SiteMarks.get(level);
        var scope = new SiteMarks.Scope(player.getUUID(), ProjectBook.get(level, player.getUUID()).selected());
        var chunk = level.getChunkAt(target);
        var before = ObservedBlock.read(chunk, target);
        level.setBlock(target, Blocks.STONE.defaultBlockState(), 2);
        var change = new NativeBatch.Change(target, before, ObservedBlock.read(chunk, target), null);
        marks.confirm(scope, second.toString(), level, change);
        require(!marks.stale(scope, second.toString(), target), "Writer did not receive the resulting state");
        require(marks.stale(scope, first.toString(), target), "Receipt silently refreshed a different reader");
        read(site, player, second, target);
        require(!marks.stale(scope, second.toString(), target), "A real read did not acknowledge the cell");
        require(marks.stale(scope, first.toString(), target), "Another reader's survey counted");
        read(site, player, first, target);
        require(!marks.stale(scope, first.toString(), target), "First reader still stale");
        level.setBlock(target, Blocks.AIR.defaultBlockState(), 2);
        require(marks.stale(scope, first.toString(), target), "Missed next edit");
    }

    static void claim(Worksite site, ServerPlayer player, UUID conversation, UUID task, BlockPos... cells) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("task", task.toString());
        var regions = new JsonArray();
        for (var cell : cells) {
            var region = Values.box(BlockBox.of(cell));
            region.addProperty("id", regions.size() + 1);
            regions.add(region);
        }

        args.add("regions", regions);
        site.selection(player, "selection_claim", args);
    }

    // These fixtures own a worksite in already loaded chunks. Joining on the server thread
    // before advancing its queue would block the very slices the request is waiting for.
    static JsonObject await(Worksite site, CompletableFuture<JsonObject> request) {
        for (int i = 0; i < 100 && !request.isDone(); i++) {
            site.tick();
        }
        require(request.isDone(), "Local worksite did not finish the request");
        return request.join();
    }

    static void read(Worksite site, ServerPlayer player, UUID conversation, BlockPos pos) {
        var args = Values.box(BlockBox.of(pos));
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        var result = await(site, site.measure(player, args));
        require(!result.has("error"), result.toString());
    }

    private static JsonObject build(Worksite site, ServerPlayer player, UUID conversation, BlockPos from, BlockPos to,
            UUID version) {
        return build(site, player, conversation, from, to, version, false);
    }

    private static JsonObject build(Worksite site, ServerPlayer player, UUID conversation, BlockPos from, BlockPos to,
            UUID version, boolean sparse) {
        var args = new JsonObject();
        var parts = new JsonArray();
        for (var box : sparse
                ? List.of(BlockBox.of(from), BlockBox.of(to))
                : List.of(BlockBox.of(from, to))) {
            var part = Values.box(box);
            part.addProperty("block", "stone");
            parts.add(part);
        }

        args.add("parts", parts);
        args.addProperty("agent", "Codex@" + conversation);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("request", UUID.randomUUID().toString());
        if (version != null) {
            args.addProperty("review", version.toString());
        }

        return await(site, site.submit(player, args,
                () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), args))));
    }

    private static void denied(String reason, Runnable request) {
        try {
            request.run();
        } catch (RuntimeException failure) {
            var cause = failure instanceof CompletionException ? failure.getCause() : failure;
            if (cause.getMessage().toLowerCase(Locale.ROOT).contains(reason)) {
                return;
            }

            throw failure;
        }
        throw new AssertionError("Expected rejection for " + reason);
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
