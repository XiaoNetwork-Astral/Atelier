package me.bluefunny.atelier.server;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.WallSide;

import me.bluefunny.atelier.edit.BiomePatch;
import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class ConnectionShapeTest {
    private final ServerPlayer player;
    private final Worksite site;
    private final UUID conversation = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private UUID id = UUID.randomUUID();
    private final Set<String> ids = new LinkedHashSet<>();
    private static final BlockPos A = new BlockPos(15, 158, 3);
    private static final BlockPos B = A.east();
    private static final BlockPos WALL = A.south(3);
    private static final BlockPos PRIOR = A.above(8);
    private static final BlockPos TARGET = PRIOR.east();

    private ConnectionShapeTest(ServerPlayer player) {
        this.player = player;
        site = new Worksite(player);
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        BiomeRevisionTest.run(context, server);
        var fixture = server.computeOnServer(s -> new ConnectionShapeTest(s.getPlayerList().getPlayers().getFirst()));
        try {
            server.runOnServer(s -> {
                fixture.stackedWalls();
                fixture.worldBorder();
                fixture.paintedFence();
            });
            fixture.releaseCompleted(context, world);
            server.runOnServer(s -> fixture.filteredNeighbor());
            server.runOnServer(s -> fixture.projectedFilter());
            var solid = server.computeOnServer(s -> fixture.startRevision("stone"));
            context.waitTick();
            server.runOnServer(s -> {
                fixture.interruptPrior(solid);
                fixture.discard();
            });
            var prior = server.computeOnServer(s -> fixture.startRevision("iron_bars"));
            context.waitTick();
            server.runOnServer(s -> fixture.interruptPrior(prior));
            var pending = server.computeOnServer(s -> fixture.submit(fixture.request(TARGET, "iron_bars")));
            context.waitTick();
            server.runOnServer(s -> fixture.interruptRevision(pending));
            var layer = server.computeOnServer(s -> fixture.startLayer());
            context.waitTick();
            server.runOnServer(s -> fixture.revokeLayer(layer));
            server.runOnServer(s -> fixture.first());
            fixture.waitForCommit(context, world);
            server.runOnServer(s -> fixture.remove());
            fixture.waitForCommit(context, world);
            server.runOnServer(s -> fixture.boundary());
        } finally {
            server.runOnServer(s -> {
                SelectionAccess.leave(fixture.player.getUUID());
                fixture.site.stop("end shape test");
            });
        }
    }

    private void discard() {
        site.design(player, "design_discard", args());
        ids.clear();
        id = UUID.randomUUID();
    }

    private void stackedWalls() {
        for (int height : new int[]{174, 175}) {
            var lower = new BlockPos(6, height, 7);
            var upper = lower.above();
            AccessTest.claim(site, player, conversation, task, lower, upper, lower.east(), upper.east());
            add(lower, "stone_brick_wall");
            add(upper, "stone_brick_wall");
            add(lower.east(), "stone");
            require(site.projection(args()).get(lower).getValue(WallBlock.EAST) == WallSide.LOW,
                    "Unexpected initial wall cap");
            add(upper.east(), "stone");
            require(site.projection(args()).get(lower).getValue(WallBlock.EAST) == WallSide.TALL,
                    "The lower wall did not follow the upper arm at " + height);
            discard();
        }
    }

    private void worldBorder() {
        var inside = new BlockPos(8, 177, 2);
        var outside = inside.east();
        var level = player.level();
        var border = level.getWorldBorder();
        double x = border.getCenterX();
        double z = border.getCenterZ();
        double size = border.getSize();
        var saved = level.getBlockState(outside);
        try {
            level.setBlock(outside, Blocks.STONE.defaultBlockState(), 2);
            border.setCenter(0, 0);
            border.setSize(18);
            require(border.isWithinBounds(inside) && !border.isWithinBounds(outside), "Invalid border fixture");
            AccessTest.claim(site, player, conversation, task, inside);
            add(inside, "oak_fence");
            require(!site.projection(args()).get(inside).getValue(CrossCollisionBlock.EAST),
                    "A fence exposed a block beyond the world border");
            var review = args();
            review.add("actions", AtelierPackets.designActions(ids));
            require(site.design(player, "design_present", review).has("presented"), "Border recheck read beyond edge");
            discard();
        } finally {
            border.setSize(size);
            border.setCenter(x, z);
            level.setBlock(outside, saved, 2);
        }
    }

    private void paint(BlockPos origin) {
        var cell = BlockBox.of(origin, origin.offset(3, 3, 3));
        var paint = args();
        Values.box(cell).entrySet().forEach(e -> paint.add(e.getKey(), e.getValue()));
        paint.addProperty("request", UUID.randomUUID().toString());
        paint.addProperty("op", "set_biome");
        var config = new JsonObject();
        config.addProperty("biome", player.level().getBiome(origin).is(Biomes.DESERT)
                ? "forest"
                : "desert");
        paint.add("config", config);
        paint.addProperty("partIndex", 0);
        var query = AccessTest.await(site, site.readCanvas(player, paint));
        paint.add("canvas", query.get("canvas"));
        paint.addProperty("window", 0);
        paint.addProperty("data", BiomePatch.encode(Set.of(origin)));
        var receipt = AccessTest.await(site, site.receiveCanvas(player, paint, true));
        require(receipt.has("action"), receipt.toString());
        ids.add(Values.required(receipt, "action"));
    }

    private BlockPos claimForPaint(int height) {
        var origin = new BlockPos(4, height, 4);
        var cells = BlockPos.betweenClosedStream(origin, origin.offset(4, 3, 3))
                .map(BlockPos::immutable).toArray(BlockPos[]::new);
        AccessTest.claim(site, player, conversation, task, cells);
        return origin;
    }

    private void protectedFence(BlockPos fence) {
        var placement = request(fence, "oak_fence");
        var protect = new JsonArray();
        protect.add("gold_block");
        placement.add("protect", protect);
        ids.add(Values.required(AccessTest.await(site, submit(placement)), "action"));
    }

    private void paintedFence() {
        var level = player.level();
        var origin = claimForPaint(180);
        var fence = origin.east(3);
        protectedFence(fence);
        paint(origin);
        add(fence.east(), "stone");
        require(site.projection(args()).get(fence).getValue(CrossCollisionBlock.EAST),
                "The biome overlay discarded an earlier fence's automatic connections");
        rejectPaintConflict(fence, Blocks.GOLD_BLOCK.defaultBlockState(), false);

        var earlier = claimForPaint(196);
        var occupied = earlier.east(3);
        protectedFence(occupied);
        level.setBlock(occupied, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
        try {
            AccessTest.read(site, player, conversation, occupied);
            paint(earlier);
            var review = args();
            review.add("actions", AtelierPackets.designActions(ids));
            var result = AccessTest.await(site, site.prepareDesign(player, "design_present", review));
            require("world_changed".equals(Values.text(result, "code", "")) && !result.has("confirm")
                    && !result.has("presented") && level.getBlockState(occupied).is(Blocks.GOLD_BLOCK),
                    "Painting after a survey silently accepted an overwrite of protected gold: " + result);
            discard();
        } finally {
            level.setBlock(occupied, Blocks.AIR.defaultBlockState(), 2);
        }

        var live = claimForPaint(184);
        var existing = live.east(3);
        level.setBlock(existing, Blocks.OAK_FENCE.defaultBlockState(), 2);
        try {
            paint(live);
            var biome = site.projection(args()).find(existing).target().biome();
            add(existing.east(), "stone");
            var target = site.projection(args()).find(existing).target();
            require(target.state().getValue(CrossCollisionBlock.EAST) && target.biome() == biome && biome != null,
                    "Joining a painted physical fence lost the connection or its biome");
            discard();
        } finally {
            level.setBlock(existing, Blocks.AIR.defaultBlockState(), 2);
        }
        for (boolean streamed : new boolean[]{false, true}) {
            var painted = claimForPaint(streamed ? 192 : 188);
            var neighbor = painted.east(3);
            add(neighbor.east(), "oak_fence");
            paint(painted);
            rejectPaintConflict(neighbor, Blocks.STONE.defaultBlockState(), streamed);
        }
    }

    private void rejectPaintConflict(BlockPos pos, BlockState replacement,
            boolean streamed) {
        var review = args();
        review.add("actions", AtelierPackets.designActions(ids));
        require(site.design(player, "design_present", review).has("presented"), "Paint review failed");
        var level = player.level();
        level.setBlock(pos, replacement, 2);
        try {
            var result = streamed
                    ? AccessTest.await(site, site.prepareDesign(player, "design_approve", review))
                    : site.design(player, "design_approve", review);
            require("world_changed".equals(Values.text(result, "code", "")) && !result.has("confirm")
                    && !result.has("started") && level.getBlockState(pos) == replacement,
                    "Protected or stale shape conflict could be confirmed: " + result);
            discard();
        } finally {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private void releaseCompleted(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var a = new BlockPos(5, 172, 3);
        var b = a.east();
        var key = server.computeOnServer(s -> {
            AccessTest.claim(site, player, conversation, task, a, b);
            var request = request(a, "stone");
            request.getAsJsonArray("parts").get(0).getAsJsonObject().add("to", Values.point(b));
            request.addProperty("pace", 1);
            request.addProperty("interval", 120);
            var result = AccessTest.await(site, submit(request));
            String action = Values.required(result, "action");
            ids.add(action);
            commit();
            return action;
        });
        for (int i = 0; i < 80; i++) {
            context.waitTick();
            if (server.computeOnServer(s -> {
                site.tick();
                var status = args();
                status.addProperty("action", key);
                if (site.action(player, status).get("changed").getAsInt() != 1) {
                    return false;
                }
                var completed = s.overworld().getBlockState(a).is(Blocks.STONE) ? a : b;
                var remaining = completed.equals(a) ? b : a;
                AccessTest.claim(site, player, conversation, task, remaining);
                var peer = UUID.randomUUID();
                var peerTask = UUID.randomUUID();
                AccessTest.claim(site, player, peer, peerTask, completed);
                var next = request(completed, "iron_bars");
                var version = UUID.randomUUID().toString();
                next.addProperty("review", version);
                next.addProperty("version", version);
                next.addProperty("conversation", peer.toString());
                next.addProperty("agent", "MCP@" + peer);
                var stale = AccessTest.await(site, submit(next));
                require("world_changed".equals(Values.text(stale, "code", "")),
                        "A handoff bypassed the receiving conversation's survey: " + stale);
                AccessTest.read(site, player, peer, completed);
                next.addProperty("request", UUID.randomUUID().toString());
                var received = AccessTest.await(site, submit(next));
                require(received.has("action"), "Peer could not use a released cell: " + received);
                require(!site.action(player, status).get("phase").getAsString().equals("stopped"),
                        "Handing off a completed cell stopped the remaining work");
                site.design(player, "design_discard", next);
                AccessTest.claim(site, player, peer, peerTask);
                AccessTest.claim(site, player, conversation, task);
                id = UUID.randomUUID();
                ids.clear();
                s.overworld().setBlock(completed, Blocks.AIR.defaultBlockState(), 2);
                return true;
            })) {
                return;
            }
        }
        throw new AssertionError("No confirmed first cell to hand over");
    }

    private void filteredNeighbor() {
        var bars = PRIOR.below(2);
        var air = bars.east();
        AccessTest.claim(site, player, conversation, task, bars, air);
        var level = player.level();
        require(level.getBlockState(bars).isAir() && level.getBlockState(air).isAir(), "Occupied filter fixture");
        level.setBlock(bars, Blocks.IRON_BARS.defaultBlockState(), 2);
        try {
            for (boolean wholeBatch : new boolean[]{true, false}) {
                var request = request(air, "stone");
                var part = request.getAsJsonArray("parts").get(0).getAsJsonObject();
                if (wholeBatch) {
                    request.addProperty("only", "air");
                } else {
                    part.add("from", Values.point(bars));
                    part.addProperty("only", "air");
                }
                var receipt = AccessTest.await(site, submit(request));
                var projection = site.projection(args());
                require(receipt.has("action") && projection.size() == 1 && projection.get(air).is(Blocks.STONE)
                        && !projection.containsKey(bars), "An excluded neighbor was rewritten: " + receipt);
                discard();
            }
        } finally {
            level.setBlock(bars, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private void projectedFilter() {
        var left = PRIOR.below(4);
        var right = left.east();
        AccessTest.claim(site, player, conversation, task, left, right);
        var level = player.level();
        require(level.getBlockState(left).isAir() && level.getBlockState(right).isAir(), "Occupied projected filter");
        level.setBlock(left, Blocks.IRON_BARS.defaultBlockState(), 2);
        try {
            add(right, "iron_bars");
            require(site.projection(args()).get(right).getValue(CrossCollisionBlock.WEST), "Missing initial join");
            var protectedRequest = request(left, "stone_slab");
            protectedRequest.addProperty("only", "iron_bars");
            var protectedMaterials = new JsonArray();
            protectedMaterials.add("air");
            protectedRequest.add("protect", protectedMaterials);
            reject(submit(protectedRequest), "protected or unassigned");
            require(site.projection(args()).get(right).getValue(CrossCollisionBlock.WEST), "Changed a protected bar");

            var requested = request(left, "stone_slab");
            requested.addProperty("only", "iron_bars");
            var pending = submit(requested);
            require(!pending.isDone(), "Expected a pending projected connection");
            AccessTest.claim(site, player, conversation, task, left, right, left.south());
            var receipt = AccessTest.await(site, pending);
            var result = site.projection(args());
            require(receipt.has("action") && result.get(left).is(Blocks.STONE_SLAB)
                    && !result.get(right).getValue(CrossCollisionBlock.WEST) && level.getBlockState(right).isAir(),
                    "A harmless claim expansion or the hidden air blocked a visible bar: " + receipt);
            discard();
        } finally {
            level.setBlock(left, Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private CompletableFuture<JsonObject> startRevision(String material) {
        // The adjacent column is readable at x=15, but its second cell (x=14) is private.
        hide(PRIOR.west());
        AccessTest.claim(site, player, conversation, task, PRIOR, TARGET);
        add(PRIOR, material);
        if (material.equals("iron_bars")) {
            var restricted = request(TARGET, "iron_bars");
            restricted.add("assignment", Values.box(BlockBox.of(TARGET)));
            reject(submit(restricted), "protected or unassigned");
            checkOriginal();
        }
        var pending = submit(request(TARGET, "iron_bars"));
        require(!pending.isDone(), "Expected an outstanding connection pass");
        return pending;
    }

    private void interruptPrior(CompletableFuture<JsonObject> pending) {
        var previous = site.projection(args()).get(PRIOR);
        var level = player.level();
        require(level.getBlockState(PRIOR).isAir(), "The old preview must still be virtual");
        level.setBlock(PRIOR, Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(PRIOR, Blocks.AIR.defaultBlockState(), 2);

        // A separate read can acknowledge the current state, but cannot repair a mixed proposal.
        var marks = SiteMarks.get(level);
        var scope = new SiteMarks.Scope(player.getUUID(), ProjectBook.get(level, player.getUUID()).selected());
        var reader = conversation.toString();
        require(marks.stale(scope, reader, PRIOR), "Expected a changed old target");
        var match = Values.box(BlockBox.of(PRIOR));
        match.addProperty("mode", "match");
        match.addProperty("block", "air");
        match.addProperty("load", false);
        var read = WorldSurvey.measure(player, match, (view, cells) -> marks.observe(scope, reader, view, cells));
        require(read.isDone() && read.join().get("matched").getAsInt() == 1 && !marks.stale(scope, reader, PRIOR),
                "The independent survey did not acknowledge the restored cell");
        reject(pending, "changed between pages");
        var projection = site.projection(args());
        require(projection.size() == 1 && previous != null && projection.get(PRIOR) == previous,
                "The stale operation changed an earlier preview");
    }

    private void interruptRevision(CompletableFuture<JsonObject> pending) {
        var level = player.level();
        require(level.getBlockState(TARGET).isAir(), "Expected an empty connection target");
        level.setBlock(TARGET, Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(TARGET, Blocks.AIR.defaultBlockState(), 2);
        reject(pending, "changed between pages");
        checkOriginal();

        // The rejected request must not leave a permanent watch on this previously untouched cell.
        level.setBlock(TARGET, Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(TARGET, Blocks.AIR.defaultBlockState(), 2);
        add(TARGET, "iron_bars");
        var projection = site.projection(args());
        require(projection.get(PRIOR).getValue(CrossCollisionBlock.EAST)
                && projection.get(TARGET).getValue(CrossCollisionBlock.WEST), "Retry lost the connection");
        discard();
        SelectionAccess.leave(player.getUUID());
    }

    private static final BlockPos LAYER = new BlockPos(0, 176, 0);

    private JsonObject layer(int parity) {
        var request = args();
        request.add("assignment", Values.box(BlockBox.of(LAYER, LAYER.offset(63, 0, 31))));
        request.addProperty("request", UUID.randomUUID().toString());
        var parts = new JsonArray();
        for (int z = parity; z < 32; z += 2) {
            var row = Values.box(BlockBox.of(LAYER.south(z), LAYER.south(z).east(63)));
            row.addProperty("block", "iron_bars");
            parts.add(row);
        }
        request.add("parts", parts);
        return request;
    }

    private CompletableFuture<JsonObject> startLayer() {
        var selection = args();
        selection.addProperty("task", task.toString());
        var area = Values.box(BlockBox.of(LAYER, LAYER.offset(63, 0, 31)));
        area.addProperty("id", 1);
        var regions = new JsonArray();
        regions.add(area);
        selection.add("regions", regions);
        site.selection(player, "selection_claim", selection);
        var original = AccessTest.await(site, submit(layer(0)));
        require(original.has("action") && site.projection(args()).size() == 1024, original.toString());
        var pending = submit(layer(1));
        require(!pending.isDone() && !site.slices.idle(), "The thin-layer request was not queued");
        site.slices.advance();
        require(!pending.isDone(), "The thin-layer connection pass must yield before installation");
        return pending;
    }

    private void revokeLayer(CompletableFuture<JsonObject> pending) {
        AccessTest.claim(site, player, conversation, task);
        reject(pending, "Writable selections changed");
        var projection = site.projection(args());
        require(projection.size() == 1024 && !projection.get(LAYER).getValue(CrossCollisionBlock.SOUTH),
                "A released selection changed the old layer");
        site.design(player, "design_discard", args());
        id = UUID.randomUUID();
    }

    private void checkOriginal() {
        var projection = site.projection(args());
        require(projection.size() == 1 && !projection.get(PRIOR).getValue(CrossCollisionBlock.EAST),
                "Failed revision changed the old projection");
    }

    private void reject(CompletableFuture<JsonObject> request, String reason) {
        try {
            AccessTest.await(site, request);
            throw new AssertionError("Expected " + reason);
        } catch (CompletionException ex) {
            require(ex.getCause().getMessage().contains(reason), ex.toString());
        }
    }

    private void first() {
        var level = player.level();
        level.setBlock(A, Blocks.OAK_FENCE.defaultBlockState(), 2);
        level.setBlock(A.west(), Blocks.OAK_FENCE.defaultBlockState(), 2);
        AccessTest.claim(site, player, conversation, task, A, B, B.east(), WALL, WALL.east(), WALL.west(),
                WALL.above());
        add(B, "oak_fence[east=false]");
        add(B.east(), "oak_fence");
        add(WALL, "stone_brick_wall");
        add(WALL.east(), "stone");
        add(WALL.west(), "stone");
        add(WALL.above(), "stone");
        var proposed = site.projection(args());
        require(proposed.get(A).getValue(CrossCollisionBlock.EAST), "Existing player fence missing");
        require(!proposed.containsKey(A.west()), "Neighbor outside claim");
        require(!proposed.get(B).getValue(CrossCollisionBlock.EAST), "Explicit false lost");
        require(proposed.get(B.east()).getValue(CrossCollisionBlock.WEST), "Second action not connected");
        require(proposed.get(WALL).getValue(WallBlock.EAST) == WallSide.TALL, "Missing wall cap");
        require(!level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "Projection mutated the world");
        commit();
    }

    private void remove() {
        var level = player.level();
        require(level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "First half not connected");
        require(!level.getBlockState(B).getValue(CrossCollisionBlock.EAST), "Pinned false lost on write");
        add(B, "air");
        add(WALL.above(), "air");
        var proposed = site.projection(args());
        require(!proposed.get(A).getValue(CrossCollisionBlock.EAST), "Removal did not disconnect west");
        require(!proposed.get(B.east()).getValue(CrossCollisionBlock.WEST), "Removal did not disconnect east");
        require(proposed.get(WALL).getValue(WallBlock.EAST) == WallSide.LOW
                && !proposed.get(WALL).getValue(WallBlock.UP),
                "No straight low wall after removal");
        commit();
    }

    private void hide(BlockPos position) {
        var masks = new JsonObject();
        masks.add("read_only", new JsonArray());
        var hidden = new JsonArray();
        hidden.add(Values.box(BlockBox.of(position)));
        masks.add("private", hidden);
        SelectionAccess.install(player.level(), player.getUUID(), masks);
    }

    private void boundary() {
        var level = player.level();
        require(!level.getBlockState(A).getValue(CrossCollisionBlock.EAST), "Stale physical connection");
        AccessTest.claim(site, player, conversation, task, B);
        hide(A);
        add(B, "spruce_fence");
        var proposed = site.projection(args());
        require(proposed.size() == 1 && !proposed.get(B).getValue(CrossCollisionBlock.WEST),
                "Private neighbor exposed");
        require(proposed.get(B).getValue(CrossCollisionBlock.EAST), "Readable neighbor outside claim ignored");

        var review = args();
        review.add("actions", AtelierPackets.designActions(ids));
        require(site.design(player, "design_present", review).has("presented"), "Private edge blocked submission");
        level.setBlock(B.east(), Blocks.AIR.defaultBlockState(), 2);
        require(!site.design(player, "design_approve", review).has("started"), "Approved changed connection");
    }

    private JsonObject args() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("agent", "Codex@" + conversation);
        args.addProperty("review", id.toString());
        args.addProperty("version", id.toString());
        return args;
    }

    private JsonObject request(BlockPos pos, String state) {
        var args = args();
        args.addProperty("request", UUID.randomUUID().toString());
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", state);
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        return args;
    }

    private CompletableFuture<JsonObject> submit(JsonObject args) {
        return site.submit(player, args,
                () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), args)));
    }

    private void add(BlockPos pos, String state) {
        var result = AccessTest.await(site, submit(request(pos, state)));
        require(result.has("action"), result.toString());
        ids.add(Values.required(result, "action"));
    }

    private void commit() {
        var review = args();
        review.add("actions", AtelierPackets.designActions(ids));
        require(site.design(player, "design_present", review).has("presented"), "Presentation rejected");
        require(site.design(player, "design_approve", review).has("started"), "Design approval rejected");
    }

    private void waitForCommit(ClientGameTestContext context, TestSingleplayerContext world) {
        for (int i = 0; i < 120; i++) {
            if (world.getServer().computeOnServer(s -> {
                site.tick();
                for (var action : ids) {
                    var query = args();
                    query.addProperty("action", action);
                    var receipt = site.action(player, query);
                    if (!Values.text(receipt, "phase", "").equals("complete")) {
                        return false;
                    }
                }

                id = UUID.randomUUID();
                ids.clear();
                return true;
            })) {
                return;
            }

            context.waitTick();
        }
        throw new AssertionError("Shape commit timed out");
    }

    private static void require(boolean check, String why) {
        if (!check) {
            throw new AssertionError(why);
        }
    }
}
