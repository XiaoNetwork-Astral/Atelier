package me.bluefunny.atelier.test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BlockRevisions;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.Stamp;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class StampTest {
    private StampTest() {
    }

    public static void run(ServerPlayer player) {
        var level = player.level();
        BlockPos first = new BlockPos(10, 122, 2);
        BlockPos second = first.east();
        BlockPos groundA = new BlockPos(10, 120, 6);
        BlockPos groundB = new BlockPos(14, 121, 6);
        BlockPos lowGround = new BlockPos(10, 119, 7);
        var fixture = BlockBox.of(new BlockPos(10, 119, 2), new BlockPos(15, 122, 11));
        var original = new LinkedHashMap<BlockPos, BlockState>();

        for (BlockPos pos : fixture) {
            var state = level.getBlockState(pos);
            require(!state.hasBlockEntity(),
                    "Stamp fixture cannot temporarily replace a block entity at " + pos.toShortString());
            original.put(pos.immutable(), state);
        }

        try {
            original.keySet().forEach(pos -> level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2));
            level.setBlock(first, Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST), 2);
            level.setBlock(second, Blocks.STONE.defaultBlockState(), 2);
            JsonObject args = new JsonObject();
            JsonObject source = new JsonObject();
            source.add("from", Values.point(first));
            source.add("to", Values.point(second));
            args.add("source", source);
            args.add("at", Values.point(new BlockPos(10, 122, 6)));
            args.addProperty("mirror", "x");
            args.addProperty("rotate", 90);
            args.addProperty("count", 2);
            args.add("step", Values.point(new BlockPos(4, 0, 0)));
            var future = Stamp.plan(player, args);
            require(future.isDone(), "Fixture source chunks must already be loaded");

            var plan = future.join();
            var view = WorldSurvey.read(player, plan.bounds(), false);
            require(view.isDone(), "Fixture target chunks must already be loaded");
            var edits = plan.prepare(player, view.join()).edits();
            require(edits.size() == 4, "Expected four array targets");
            for (int x : new int[]{10, 14}) {
                BlockPos stair = new BlockPos(x, 122, 7);
                BlockPos stone = new BlockPos(x, 122, 6);
                require(edits.stream().anyMatch(edit -> edit.pos().equals(stair)
                        && edit.target().state().is(Blocks.OAK_STAIRS)
                        && edit.target().state().getValue(StairBlock.FACING) == Direction.NORTH),
                        "Mirrored and rotated stair was incorrect");
                require(edits.stream().anyMatch(edit -> edit.pos().equals(stone)
                        && edit.target().state().is(Blocks.STONE)), "Array position was incorrect");
            }

            level.setBlock(groundA, Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(groundB, Blocks.STONE.defaultBlockState(), 2);
            JsonObject routed = args.deepCopy();
            routed.remove("at");
            routed.remove("count");
            routed.remove("step");
            var path = new JsonArray();
            path.add(Values.point(new BlockPos(10, 122, 6)));
            path.add(Values.point(new BlockPos(14, 122, 6)));
            routed.add("path", path);
            var ground = new JsonObject();
            ground.addProperty("minY", 120);
            ground.addProperty("maxY", 121);
            routed.add("ground", ground);
            var routePlan = Stamp.plan(player, routed).join();
            var placements = routePlan.feedback().getAsJsonArray("placements");
            require(placements.size() == 2 && Values.point(placements.get(0).getAsJsonObject().get("actual"), "actual")
                    .equals(new BlockPos(10, 121, 6)), "Actual ground-aligned placement was not reported");

            var routeView = WorldSurvey.read(player, routePlan.bounds(), false).join();
            var routeDraft = routePlan.prepare(player, routeView);
            require(routeDraft.edits().size() == 4 && routeDraft.dependencies().isEmpty()
                    && routeDraft.edits().stream().map(edit -> edit.support().pos()).distinct().toList()
                            .equals(List.of(groundA, groundB)),
                    "Ground-aligned placements need anchor support dependencies");
            level.setBlock(groundA, Blocks.STONE_BRICKS.defaultBlockState(), 2);

            try {
                routePlan.prepare(player, routeView);
                throw new AssertionError("A changed anchor must reject the draft");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().startsWith("Support changed at " + groundA.toShortString()),
                        "The draft was rejected for a reason other than anchor drift");
            } finally {
                level.setBlock(groundA, Blocks.STONE.defaultBlockState(), 2);
            }

            JsonObject facing = routed.deepCopy();
            facing.remove("rotate");
            facing.addProperty("orient", "path");
            var facingPlan = Stamp.plan(player, facing).join();
            require(facingPlan.feedback().getAsJsonArray("placements").get(0).getAsJsonObject()
                    .get("rotate").getAsInt() == 270, "Path orientation did not face east");
            JsonObject corner = facing.deepCopy();
            corner.remove("ground");
            corner.getAsJsonArray("path").add(Values.point(new BlockPos(14, 122, 10)));
            var corners = Stamp.plan(player, corner).join().feedback().getAsJsonArray("placements");
            require(corners.get(1).getAsJsonObject().get("corner").getAsBoolean()
                    && corners.get(1).getAsJsonObject().get("rotate").getAsInt() == 0
                    && corners.get(2).getAsJsonObject().get("rotate").getAsInt() == 0,
                    "Corner and terminal direction were not reported");
            JsonObject local = routed.deepCopy();
            local.remove("rotate");

            var angles = new JsonArray();
            angles.add(0);
            angles.add(180);
            local.add("rotations", angles);
            require(Stamp.plan(player, local).join().feedback().getAsJsonArray("placements")
                    .get(1).getAsJsonObject().get("rotate").getAsInt() == 180,
                    "Explicit local angle was not reported");
            level.setBlock(lowGround, Blocks.STONE.defaultBlockState(), 2);
            JsonObject assessed = routed.deepCopy();
            assessed.getAsJsonObject("ground").addProperty("minY", 119);
            assessed.getAsJsonObject("ground").addProperty("footprint", true);
            var matchingTarget = groundB.above();
            level.setBlock(matchingTarget, Blocks.STONE.defaultBlockState(), 2);
            var assessedPlan = Stamp.plan(player, assessed).join();
            var assessedDraft = prepare(player, assessedPlan);
            var report = assessedPlan.feedback().getAsJsonObject("footprint");
            require(report.get("columns").getAsInt() == 4 && assessedDraft.edits().size() == 3
                    && report.get("gapColumns").getAsInt() == 1 && report.get("unknownColumns").getAsInt() == 1,
                    "Footprint must include matching targets and report the gap and unsampled ground");
            level.setBlock(matchingTarget, Blocks.AIR.defaultBlockState(), 2);
            assessed.add("tile", Values.box(BlockBox.of(groundA.above(), groundA.above().south())));

            var trimmedPlan = Stamp.plan(player, assessed).join();
            var trimmed = prepare(player, trimmedPlan);
            require(trimmed.edits().size() == 2 && trimmed.dependencies().isEmpty()
                    && trimmed.edits().stream().allMatch(edit -> edit.support().pos().equals(groundA))
                    && trimmedPlan.feedback().getAsJsonObject("footprint").get("columns").getAsInt() == 2,
                    "Trimmed grounding must check only the selected footprint and keep its actual anchor");
            croppedPlacements(player, routed, groundA, groundB);
            rejectsOverwrittenSupport(player, first, second, groundA);
            croppedCapacity(player);
            prepareWithoutUnusedRevisions(player, second);
            level.setBlock(groundA, Blocks.WATER.defaultBlockState(), 2);
            var dryRoute = Stamp.plan(player, routed).join();
            var skipped = dryRoute.feedback().getAsJsonArray("skippedPlacements");
            var dryPositions = prepare(player, dryRoute).edits().stream().map(NativeBatch.Edit::pos).toList();
            require(skipped.size() == 1
                    && Values.point(skipped.get(0).getAsJsonObject().get("observedAt"), "observedAt").equals(groundA)
                    && Set.copyOf(dryPositions).equals(Set.of(groundB.above(), groundB.above().south())),
                    "An unsafe anchor must not stop the independent route placement");
            level.setBlock(groundA, Blocks.STONE.defaultBlockState(), 2);
            BlockPos wetTarget = new BlockPos(10, 121, 7);
            var oldWetTarget = level.getBlockState(wetTarget);
            require(oldWetTarget.isAir(), "Stamp target fixture requires an empty cell");

            try {
                level.setBlock(wetTarget, Blocks.WATER.defaultBlockState(), 2);
                var dryTargets = prepare(player, Stamp.plan(player, routed).join());
                require(dryTargets.edits().size() == 3 && dryTargets.excluded().containsKey(wetTarget)
                        && dryTargets.edits().stream().noneMatch(edit -> edit.pos().equals(wetTarget)),
                        "A wet target must stay untouched without stopping the rest of the route");
            } finally {
                level.setBlock(wetTarget, oldWetTarget, 2);
            }

            projectedGround(player, routed, groundA);
            level.setBlock(groundA.above(), Blocks.SHORT_GRASS.defaultBlockState(), 2);
            try {
                var dryDecoration = prepare(player, Stamp.plan(player, routed).join());
                require(dryDecoration.edits().size() == 3 && dryDecoration.excluded().containsKey(groundA.above())
                        && dryDecoration.edits().stream().anyMatch(edit -> edit.pos().equals(groundA.above().south())
                                && edit.support().pos().equals(groundA)),
                        "Ground scan should find stone through dry decoration without replacing the decoration");
            } finally {
                level.setBlock(groundA.above(), Blocks.AIR.defaultBlockState(), 2);
            }

            JsonObject ambiguous = routed.deepCopy();
            ambiguous.add("at", Values.point(new BlockPos(10, 122, 6)));
            rejects(() -> completed(Stamp.plan(player, ambiguous)));

            JsonObject outside = args.deepCopy();
            outside.add("inside", Values.box(BlockBox.of(new BlockPos(10, 122, 6))));
            rejects(() -> completed(Stamp.plan(player, outside)));
            JsonObject limit = args.deepCopy();
            limit.getAsJsonObject("source").add("to", Values.point(first.offset(60_000_000, 0, 0)));
            rejects(() -> completed(Stamp.plan(player, limit)));
            excludedPathTargets(player, second);
            entitySources(player, first, second);
        } finally {
            original.forEach((pos, state) -> level.setBlock(pos, state, 2));
        }
    }

    private static void projectedGround(ServerPlayer player, JsonObject routed, BlockPos anchor) {
        var level = player.level();
        level.setBlock(anchor, Blocks.AIR.defaultBlockState(), 2);
        try {
            var request = routed.deepCopy();
            request.add("select", positions(anchor.above()));
            var projection = Map.of(anchor, Blocks.STONE.defaultBlockState());
            var plan = Stamp.plan(player, request, projection).join();
            var draft = plan.prepare(player, plan.survey(player).join().withProjection(projection));
            require(draft.edits().size() == 1 && draft.edits().getFirst().pos().equals(anchor.above()),
                    "A projected foundation must position the stamp without claiming a live write");
            var support = draft.edits().getFirst().support();
            require(support.pos().equals(anchor) && support.observed().image().state().isAir()
                    && support.projectedState().is(Blocks.STONE),
                    "The anchor must retain live air and the distinct foundation that execution must verify");
        } finally {
            level.setBlock(anchor, Blocks.STONE.defaultBlockState(), 2);
        }
    }

    private static void croppedPlacements(ServerPlayer player, JsonObject routed, BlockPos groundA, BlockPos groundB) {
        var level = player.level();
        var tile = routed.deepCopy();
        tile.add("tile", Values.box(BlockBox.of(groundA.above())));
        var select = routed.deepCopy();
        select.add("select", positions(groundA.above()));
        var oldB = level.getBlockState(groundB);

        try {
            for (var state : List.of(Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState())) {
                level.setBlock(groundB, state, 2);
                requireOnlyA(prepare(player, Stamp.plan(player, tile).join()), groundA.above(), Map.of());
                requireOnlyA(prepare(player, Stamp.plan(player, select).join()), groundA.above(), Map.of());
                var mixedPlan = Stamp.plan(player, routed).join();
                var missed = mixedPlan.feedback().getAsJsonArray("skippedPlacements");
                require(missed.size() == 1 && prepare(player, mixedPlan).edits().size() == 2,
                        "An unusable routed anchor must affect only that placement");
            }
        } finally {
            level.setBlock(groundB, oldB, 2);
        }

        var outside = tile.deepCopy();
        outside.getAsJsonArray("path").set(1, Values.point(new BlockPos(30_000_000, 122, 6)));
        requireOnlyA(prepare(player, Stamp.plan(player, outside).join()), groundA.above(), Map.of());
        var high = outside.deepCopy();
        high.remove("ground");
        high.getAsJsonArray("path").set(0, Values.point(groundA.above()));
        high.getAsJsonArray("path").set(1, Values.point(new BlockPos(14, level.getMaxY() + 1, 6)));
        requireOnlyA(prepare(player, Stamp.plan(player, high).join()), groundA.above(), Map.of());
        high.remove("tile");
        rejects(() -> completed(Stamp.plan(player, high)));

        var anchor = new BlockPos(15, 120, 8);
        var crossChunk = routed.deepCopy();
        crossChunk.remove("rotate");
        crossChunk.remove("mirror");
        crossChunk.getAsJsonArray("path").set(0, Values.point(anchor));
        var angles = new JsonArray();
        angles.add(180);
        angles.add(0);
        crossChunk.add("rotations", angles);
        var target = anchor.above().east();
        crossChunk.add("select", positions(target));
        var oldAnchor = level.getBlockState(anchor);

        try {
            level.setBlock(anchor, Blocks.STONE.defaultBlockState(), 2);
            var draft = prepare(player, Stamp.plan(player, crossChunk).join());
            require(draft.edits().size() == 1 && draft.edits().getFirst().pos().equals(target)
                    && draft.edits().getFirst().support().pos().equals(anchor)
                    && draft.edits().getFirst().target().state().getValue(StairBlock.FACING) == Direction.WEST,
                    "The selected rotated cell must keep its anchor across the chunk boundary");
            level.setBlock(anchor, Blocks.WATER.defaultBlockState(), 2);
            rejects(() -> completed(Stamp.plan(player, crossChunk)));
        } finally {
            level.setBlock(anchor, oldAnchor, 2);
        }
    }

    private static void croppedCapacity(ServerPlayer player) {
        var level = player.level();
        var source = new BlockPos(0, 180, 0);
        var target = new BlockPos(10, 123, 10);
        var oldSource = level.getBlockState(source);
        require(oldSource.isAir(), "Capacity fixture needs an empty source starting cell");
        var args = new JsonObject();
        args.add("source", Values.box(BlockBox.of(source, source.offset(7, 15, 7))));
        args.add("at", Values.point(target));
        args.addProperty("air", true);
        args.addProperty("count", 40);
        args.add("step", Values.point(new BlockPos(8, 0, 0)));
        args.add("tile", Values.box(BlockBox.of(target)));

        try {
            level.setBlock(source, Blocks.STONE.defaultBlockState(), 2);
            requireOnlyA(prepare(player, Stamp.plan(player, args).join()), target, Map.of());
            args.remove("tile");
            var repeated = Stamp.plan(player, args).join();
            require(repeated.paged(), "All forty copies must share a paged plan");
            int count = 0;
            while (repeated.nextPage()) {
                require(repeated.targets().size() <= 4096, "Expanded more than one section");
                count += repeated.targets().size();
            }
            require(count == 40 * 8 * 16 * 8, "Lost stamp destinations across pages");

            args.add("tile", Values.box(BlockBox.of(target)));
            args.add("source", Values.box(BlockBox.of(source, source.offset(15, 128, 15))));
            var cropped = Stamp.plan(player, args).join();
            requireOnlyA(prepare(player, cropped), target, Map.of());

            args.remove("tile");
            args.remove("count");
            args.remove("step");
            var large = Stamp.plan(player, args).join();
            require(large.paged(), "Source larger than a read window should be paged");
            var unique = new java.util.HashSet<BlockPos>();
            while (large.nextPage()) {
                for (var point : large.targets()) {
                    require(unique.add(point), "Repeated stamp position " + point);
                }
            }
            require(unique.size() == 16 * 129 * 16 && unique.contains(target.offset(15, 128, 15)),
                    "Missing distant corner of a paged stamp");
        } finally {
            level.setBlock(source, oldSource, 2);
        }
    }

    private static void rejectsOverwrittenSupport(ServerPlayer player, BlockPos sourceMin, BlockPos sourceMax,
            BlockPos anchorA) {
        var level = player.level();
        var anchorB = anchorA.above().east();
        var oldB = level.getBlockState(anchorB);
        var args = route(sourceMin, sourceMax, anchorA, anchorB);
        var ground = new JsonObject();
        ground.addProperty("minY", anchorA.getY());
        ground.addProperty("maxY", anchorB.getY());
        args.add("ground", ground);

        try {
            level.setBlock(anchorB, Blocks.DIRT.defaultBlockState(), 2);
            var plan = Stamp.plan(player, args).join();
            try {
                prepare(player, plan);
                throw new AssertionError("A stamp attempted to overwrite another placement's support");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().equals("Placement overlaps ground support at " + anchorB.toShortString()),
                        "The stamp failed for a reason other than a write overlapping its support");
            }
        } finally {
            level.setBlock(anchorB, oldB, 2);
        }
    }

    private static void prepareWithoutUnusedRevisions(ServerPlayer player, BlockPos source) {
        var level = player.level();
        var matching = new BlockPos(9, 205, 12);
        var edited = matching.east();
        var writable = edited.east();
        var reference = writable.east();
        var chunk = level.getChunkAt(matching);
        var revisions = (BlockRevisions) chunk.getSection(chunk.getSectionIndex(matching.getY()));
        var cells = List.of(matching, edited, writable, reference);
        require(cells.stream().allMatch(pos -> level.getBlockState(pos).isAir() && !hasRevision(revisions, pos)),
                "Version fixture needs empty, previously unobserved cells");
        var args = route(source, source, matching, edited, writable);
        var depends = new JsonArray();
        depends.add(Values.point(reference));
        args.add("depends", depends);

        try {
            level.setBlock(matching, Blocks.STONE.defaultBlockState(), 2);
            var plan = Stamp.plan(player, args).join();
            var draft = plan.prepare(player, plan.survey(player).join(), Map.of("site", BlockBox.of(edited)));
            requireOnlyA(draft, writable, Map.of(edited, "project protection"));
            require(!hasRevision(revisions, matching) && !hasRevision(revisions, edited)
                    && hasRevision(revisions, writable) && hasRevision(revisions, reference),
                    "Only edits and true dependencies should allocate block revisions");
        } finally {
            level.setBlock(matching, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private static boolean hasRevision(BlockRevisions revisions, BlockPos pos) {
        var entries = revisions.atelier$detachRevisions();
        if (entries == null) {
            return false;
        }

        try {
            return entries.containsKey(SectionPos.sectionRelativePos(pos));
        } finally {
            revisions.atelier$restoreRevisions(entries);
        }
    }

    static void paced(ClientGameTestContext context, TestSingleplayerContext world) {
        enum Drift {
            COMPLETED,
            PARTIAL,
            UNTOUCHED
        }

        var source = new BlockPos(10, 151, 2);
        var anchorA = new BlockPos(15, 150, 8);
        var anchorB = new BlockPos(18, 150, 8);
        var a = anchorA.above();
        var b = anchorB.above();
        var targets = List.of(a, b, a.east(), b.east());
        var server = world.getServer();
        var originals = server.computeOnServer(game -> {
            Map<BlockPos, BlockState> states = new LinkedHashMap<>();

            for (var pos : List.of(source, source.east(), anchorA, anchorB, a, a.east(), b, b.east())) {
                var state = game.overworld().getBlockState(pos);
                require(state.isAir(), "Paced stamp fixture needs empty space at " + pos.toShortString());
                states.put(pos, state);
            }

            return states;
        });
        var args = route(source, source.east(), anchorA, anchorB);
        var ground = new JsonObject();
        ground.addProperty("minY", 150);
        ground.addProperty("maxY", 150);
        args.add("ground", ground);

        try {
            for (var drift : Drift.values()) {
                var request = args.deepCopy();
                if (drift == Drift.COMPLETED) {
                    request.add("select", positions(a.east(), b.east()));
                }

                var action = server.computeOnServer(game -> {
                    var player = game.getPlayerList().getPlayers().getFirst();
                    var level = player.level();
                    targets.forEach(pos -> level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2));
                    for (var pos : List.of(source, source.east(), anchorA, anchorB)) {
                        level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
                    }

                    var draft = prepare(player, Stamp.plan(player, request).join());
                    var build = new BuildAction(UUID.randomUUID(), player.getUUID(), "test", "Grounded stamp", 1, 1,
                            draft.edits(), draft.dependencies());
                    build.start(level.getGameTime());
                    return build;
                });
                tickStamp(context, world, action, 1);
                var selected = drift == Drift.COMPLETED ? List.of(a.east(), b.east()) : targets;
                var skipped = server.computeOnServer(game -> {
                    require(action.processed() == 1 && action.changes().size() == 1,
                            "Paced stamp must confirm exactly one cell before a support changes");
                    // The section walk can reverse the order of the two copies after selection.
                    var first = action.changes().getFirst().pos();
                    require(selected.contains(first), "Paced stamp wrote outside the selection");
                    var active = first.equals(a) || first.equals(a.east()) ? a : b;
                    var other = active.equals(a) ? b : a;
                    var affected = drift == Drift.UNTOUCHED ? other : active;
                    game.overworld().setBlock(affected.below(), Blocks.DIRT.defaultBlockState(), 2);
                    return switch (drift) {
                        case COMPLETED -> Set.<BlockPos>of();
                        case PARTIAL -> Set.of(first.equals(active) ? active.east() : active);
                        case UNTOUCHED -> Set.of(other, other.east());
                    };
                });

                tickStamp(context, world, action, selected.size());
                server.runOnServer(game -> {
                    require(action.finished() && action.skipped().keySet().equals(skipped)
                            && action.changes().size() == selected.size() - skipped.size(),
                            "A changed anchor must affect only its remaining dependent cells");
                    for (var pos : targets) {
                        var state = game.overworld().getBlockState(pos);
                        boolean placed = selected.contains(pos) && !skipped.contains(pos);
                        require(placed ? state.is(Blocks.STONE) : state.isAir(),
                                "Wrong paced stamp result at " + pos.toShortString());
                    }
                });
            }

            var writeGuard = server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                var level = player.level();
                targets.forEach(pos -> level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2));
                level.setBlock(anchorA, Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(anchorB, Blocks.STONE.defaultBlockState(), 2);
                args.add("select", positions(a.east(), b));
                var draft = prepare(player, Stamp.plan(player, args).join());
                var alreadySubmitted = new AtomicBoolean();
                return NativeBatch.submit(player, draft.edits(), () -> {
                    if (alreadySubmitted.getAndSet(true)) {
                        level.setBlock(anchorA, Blocks.DIRT.defaultBlockState(), 2);
                    }

                    return true;
                });
            });
            var result = NativeEditTest.await(context, writeGuard);
            require(result.skipped().keySet().equals(Set.of(a.east())) && result.changes().size() == 1
                    && result.changes().getFirst().pos().equals(b),
                    "The native write guard must recheck a cross-chunk anchor after dispatch");
        } finally {
            server.runOnServer(game -> originals.forEach((pos, state) -> game.overworld().setBlock(pos, state, 2)));
        }
    }

    private static void tickStamp(ClientGameTestContext context, TestSingleplayerContext world, BuildAction action,
            int processed) {
        for (int tick = 0; tick < 120; tick++) {
            if (world.getServer().computeOnServer(game -> {
                action.tick(game.overworld(), game.getPlayerList().getPlayers().getFirst());
                return action.processed() >= processed;
            })) {
                return;
            }

            context.waitTick();
        }
        throw new AssertionError("Timed out waiting for " + processed + " processed stamp cells");
    }

    private static JsonArray positions(BlockPos... points) {
        var positions = new JsonArray();
        for (var point : points) {
            positions.add(Values.point(point));
        }

        var selector = new JsonObject();
        selector.add("positions", positions);
        var selection = new JsonArray();
        selection.add(selector);
        return selection;
    }

    private static JsonObject route(BlockPos from, BlockPos to, BlockPos... points) {
        var args = new JsonObject();
        args.add("source", Values.box(BlockBox.of(from, to)));
        var path = new JsonArray();
        for (var point : points) {
            path.add(Values.point(point));
        }

        args.add("path", path);
        return args;
    }

    private static void excludedPathTargets(ServerPlayer player, BlockPos source) {
        var level = player.level();
        var a = new BlockPos(14, 122, 10);
        var b = new BlockPos(18, 122, 10);
        var chunks = level.getChunkSource();
        require(chunks.getChunkNow(a.getX() >> 4, a.getZ() >> 4) != null
                && chunks.getChunkNow(b.getX() >> 4, b.getZ() >> 4) != null,
                "Path fixture needs both destination chunks loaded");
        var oldB = level.getBlockState(b);
        require(level.getBlockState(a).isAir() && !oldB.hasBlockEntity(), "Path fixture needs safe temporary cells");

        try {
            level.setBlock(b, Blocks.WATER.defaultBlockState(), 2);
            require(level.getBlockState(b).is(Blocks.WATER), "Path fixture needs water at the filtered destination");
            var args = new JsonObject();
            args.add("source", Values.box(BlockBox.of(source)));
            var path = new JsonArray();
            path.add(Values.point(a));
            path.add(Values.point(b));
            args.add("path", path);
            var clip = Values.box(BlockBox.of(a));
            var tiled = args.deepCopy();
            tiled.add("tile", clip);
            requireOnlyA(prepare(player, Stamp.plan(player, tiled).join()), a, Map.of());
            var selected = args.deepCopy();
            var selection = new JsonArray();
            selection.add(clip);
            selected.add("select", selection);
            requireOnlyA(prepare(player, Stamp.plan(player, selected).join()), a, Map.of());

            var protectedPath = args.deepCopy();
            var protections = new JsonArray();
            protections.add(Values.box(BlockBox.of(b)));
            protectedPath.add("protect", protections);
            var spatialPlan = Stamp.plan(player, protectedPath).join();
            var spatialView = spatialPlan.survey(player).join();
            require(spatialView.chunk(b) == null, "A spatially protected target does not need a destination read");
            requireOnlyA(spatialPlan.prepare(player, spatialView), a, Map.of(b, "protected"));
            protections.set(0, new JsonPrimitive("minecraft:water"));
            requireOnlyA(prepare(player, Stamp.plan(player, protectedPath).join()), a, Map.of(b, "protected material"));

            var plan = Stamp.plan(player, args).join();
            var view = plan.survey(player).join();
            requireOnlyA(plan.prepare(player, view, Map.of("pond", BlockBox.of(b))),
                    a, Map.of(b, "project protection"));
            rejectsSensitive(() -> plan.prepare(player, view), b);
        } finally {
            level.setBlock(b, oldB, 2);
        }
    }

    private static void entitySources(ServerPlayer player, BlockPos chest, BlockPos stone) {
        var level = player.level();
        var west = new BlockPos(15, 122, 11);
        var east = west.east();
        var rotatedAnchor = east.north();
        var outside = level.getBlockState(east);
        var outsideNorth = level.getBlockState(rotatedAnchor);
        require(!outside.hasBlockEntity() && !outsideNorth.hasBlockEntity() && level.getBlockState(west).isAir(),
                "Cross-chunk stamp fixture needs clear destinations");
        level.setBlock(east, Blocks.AIR.defaultBlockState(), 2);
        level.setBlock(rotatedAnchor, Blocks.AIR.defaultBlockState(), 2);
        level.setBlock(chest, Blocks.CHEST.defaultBlockState(), 2);
        var container = (Container) level.getBlockEntity(chest);
        container.setItem(0, new ItemStack(Items.DIAMOND, 3));

        try {
            var all = route(chest, stone, west);
            var tile = all.deepCopy();
            tile.add("tile", Values.box(BlockBox.of(east)));
            requireOnlyA(prepare(player, Stamp.plan(player, tile).join()), east, Map.of());

            var masked = all.deepCopy();
            masked.add("select", positions(east, east.south(), east.south().east()));
            requireOnlyA(prepare(player, Stamp.plan(player, masked).join()), east, Map.of());

            var overlap = route(chest, stone, east, west);
            overlap.add("select", positions(east, east.south()));
            requireOnlyA(prepare(player, Stamp.plan(player, overlap).join()), east, Map.of());

            var protectedCopy = all.deepCopy();
            var protect = new JsonArray();
            protect.add(Values.box(BlockBox.of(west)));
            protectedCopy.add("protect", protect);
            requireOnlyA(prepare(player, Stamp.plan(player, protectedCopy).join()), east, Map.of(west, "protected"));

            var rotated = route(chest, stone, rotatedAnchor);
            rotated.addProperty("mirror", "x");
            rotated.addProperty("rotate", 90);
            try {
                prepare(player, Stamp.plan(player, rotated).join());
                throw new AssertionError("A stamp cannot silently drop the contents of an effective source");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("block entity at " + chest.toShortString()),
                        "The transformed source rejection must name the real chest");
            }

            require(level.getBlockEntity(chest) == container && container.getItem(0).is(Items.DIAMOND)
                    && container.getItem(0).getCount() == 3 && level.getBlockState(west).isAir()
                    && level.getBlockState(east).isAir() && level.getBlockState(rotatedAnchor).isAir(),
                    "Stamp planning or rejection changed a source or destination");

            var ontoChest = new JsonObject();
            ontoChest.add("source", Values.box(BlockBox.of(stone)));
            ontoChest.add("at", Values.point(chest));
            rejectsSensitive(() -> prepare(player, Stamp.plan(player, ontoChest).join()), chest);
            require(level.getBlockEntity(chest) == container && container.getItem(0).is(Items.DIAMOND)
                    && container.getItem(0).getCount() == 3, "A fixed stamp discarded the target container");
        } finally {
            level.setBlock(east, outside, 2);
            level.setBlock(rotatedAnchor, outsideNorth, 2);
        }
    }

    private static BuildPlan.Draft prepare(ServerPlayer player, BuildPlan plan) {
        var view = plan.survey(player);
        require(view.isDone(), "Fixture target chunks must already be loaded");
        return plan.prepare(player, view.join());
    }

    private static void requireOnlyA(BuildPlan.Draft draft, BlockPos a, Map<BlockPos, String> excluded) {
        require(draft.edits().size() == 1 && draft.edits().getFirst().pos().equals(a)
                && draft.edits().getFirst().target().state().is(Blocks.STONE) && draft.excluded().equals(excluded),
                "Expected one stone placement and exactly the requested exclusions");
    }

    private static void rejectsSensitive(Runnable action, BlockPos pos) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            require(("Placement would replace a sensitive block at " + pos.toShortString())
                    .equals(expected.getMessage()), "Sensitive stamp was rejected for an unexpected reason");
            return;
        }

        throw new AssertionError("Expected stamp rejection for an unprotected sensitive target");
    }

    private static void completed(CompletableFuture<?> future) {
        require(future.isDone(), "Test must not wait on chunk loading");
        future.join();
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        } catch (CompletionException expected) {
            if (expected.getCause() instanceof IllegalArgumentException) {
                return;
            }

            throw expected;
        }
        throw new AssertionError("Expected stamp rejection");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
