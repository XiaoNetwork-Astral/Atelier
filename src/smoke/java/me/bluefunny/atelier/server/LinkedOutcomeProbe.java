package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Exercise the native write, ownership, and acceptance paths in a disposable integrated world. */
public final class LinkedOutcomeProbe {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private final Set<BlockPos> fixture = new LinkedHashSet<>();
    private ServerLevel level;
    private ServerPlayer player;
    private Worksite site;
    private BlockPos origin;
    private UUID conversation;
    private UUID design;
    private CompletableFuture<Void> run;
    private CompletableFuture<Void> idle;
    private String scenario = "readiness";
    private int ticks;
    private boolean done;

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done) {
            return true;
        }
        try {
            require(++ticks <= 3600, "Timed out in " + scenario);
            if (run == null) {
                if (!NativeBatch.canBuild(player) || !WorldSurvey.canRequestChunks(player)) {
                    return false;
                }
                var start = new BlockPos((player.getBlockX() & ~15) + 3, 176, (player.getBlockZ() & ~15) + 3);
                if (loaded(level, start) == null || loaded(level, start.east(16)) == null) {
                    return false;
                }
                this.level = level;
                this.player = player;
                origin = start;
                site = new Worksite(player);
                run = supports().thenCompose(ignored -> linked()).thenCompose(ignored -> referenceWindows())
                        .thenCompose(ignored -> protectedCycle());
                return false;
            }
            require(this.level == level && this.player == player, "Integrated fixture lost its owner or level");
            site.tick();
            if (idle != null && !site.active()) {
                var ready = idle;
                idle = null;
                ready.complete(null);
            }
            if (!run.isDone()) {
                return false;
            }
            run.join();
            close();
            done = true;
            return true;
        } catch (RuntimeException | AssertionError failure) {
            try {
                close();
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new AssertionError("Linked outcome probe failed in " + scenario, failure);
        }
    }

    private CompletableFuture<Void> supports() {
        begin("ground support and excluded neighbors");
        var source = origin;
        var left = origin.east(2);
        var right = origin.east(5);
        var support = left.below();
        var otherSupport = right.below();
        var first = origin.south(3);
        var second = first.east(2);
        var kept = first.south();
        var masked = first.east();
        var matched = second.south();
        reserve(source, left, right, support, otherSupport, first, second, kept, masked, matched);
        put(source, Blocks.BRICKS);
        for (var pos : List.of(support, otherSupport, kept, masked, matched)) {
            put(pos, Blocks.STONE);
        }
        var otherGround = observe(otherSupport);
        claim(BlockBox.of(left), BlockBox.of(right), BlockBox.of(first), BlockBox.of(second));

        var stamp = request("Stamp");
        stamp.add("source", Values.box(BlockBox.of(source)));
        stamp.add("path", points(List.of(left, right)));
        var ground = new JsonObject();
        ground.addProperty("minY", support.getY());
        ground.addProperty("maxY", support.getY());
        stamp.add("ground", ground);

        var filtered = part(masked, "diamond_block");
        filtered.addProperty("only", "air");
        var dependent = build("First", List.of(support), part(first, "diamond_block"),
                part(kept, "diamond_block"), filtered, part(matched, "iron_block"));
        var protect = new JsonArray();
        protect.add(Values.box(BlockBox.of(kept)));
        dependent.add("protect", protect);
        var shared = build("Second", List.of(support), part(second, "emerald_block"));

        var keptCells = List.of(kept, masked, matched);
        return measure(BlockBox.of(first, matched)).thenCompose(ignored -> {
            // These candidates are stale to this reader, but none is a write or an explicit dependency.
            put(kept, Blocks.GRANITE);
            put(masked, Blocks.GOLD_BLOCK);
            put(matched, Blocks.IRON_BLOCK);
            var witnesses = keptCells.stream().map(this::observe).toList();
            return preview(stamp, site.stamp(player, stamp), Set.of(left, right))
                    .thenCompose(result -> preview(dependent, site.build(player, dependent), Set.of(first)))
                    .thenAccept(result -> require(reasons(result, "excluded").equals(
                            Map.of(kept, "protected", masked, "filtered by only")),
                            "Excluded neighbors lost their exact footprint: " + result))
                    .thenCompose(result -> preview(shared, site.build(player, shared), Set.of(second)))
                    .thenCompose(result -> approve(stamp, dependent, shared))
                    .thenCompose(result -> {
                        put(support, Blocks.GRANITE);
                        return afterWrites();
                    }).thenCompose(result -> {
                        var placed = receipt(stamp, "conflict", 2, 2, Set.of(right));
                        require(reasons(placed, "conflicts").equals(Map.of(left, "terrain support changed since read")),
                                "A changed support escaped its own placement: " + placed);
                        for (var req : List.of(dependent, shared)) {
                            var stopped = receipt(req, "stopped", 1, 0, Set.of());
                            require(stopped.has("referencePoint") && point(stopped, "referencePoint").equals(support)
                                    && !Values.flag(stopped, "referenceUnloaded", true),
                                    "Shared support was not revalidated at its actual position: " + stopped);
                        }
                        require(keptCells.stream().map(this::observe).toList().equals(witnesses)
                                && observe(otherSupport).equals(otherGround),
                                "Native placement wrote a support or a non-participating neighbor");
                        expectBlock(support, Blocks.GRANITE);
                        expectBlock(left, Blocks.AIR);
                        expectBlock(right, Blocks.BRICKS);
                        expectBlock(first, Blocks.AIR);
                        expectBlock(second, Blocks.AIR);
                        put(right, Blocks.AIR);
                        return verify();
                    }).thenAccept(report -> differences(report, Map.of(left, Blocks.AIR.defaultBlockState(),
                            right, Blocks.AIR.defaultBlockState(), first, Blocks.AIR.defaultBlockState(),
                            second, Blocks.AIR.defaultBlockState()), Set.of(left, first, second)));
        });
    }

    private CompletableFuture<Void> linked() {
        begin("split native update and guarded rewind");
        var broken = origin.above(31);
        var healthy = broken.east(6);
        var neighbor = broken.south();
        reserve(broken.below(), broken, broken.above(), healthy.below(), healthy, healthy.above(), neighbor);
        put(broken.below(), Blocks.STONE);
        put(healthy.below(), Blocks.STONE);
        put(broken, door(Blocks.OAK_DOOR, DoubleBlockHalf.LOWER));
        put(broken.above(), door(Blocks.OAK_DOOR, DoubleBlockHalf.UPPER));
        put(neighbor, Blocks.GRANITE);
        claim(BlockBox.of(broken, broken.above()), BlockBox.of(healthy, healthy.above()));
        var rewind = context();
        rewind.addProperty("marker", UUID.randomUUID().toString());
        rewind.addProperty("request", UUID.randomUUID().toString());
        require(Values.flag(site.markRewind(player, rewind), "available", false), "No rewind boundary");
        // Both components have the same two action owners, so failure must follow the real link, not the batch.
        var lower = build("Lower", List.of(), part(broken, "birch_door[facing=north,half=lower]"),
                part(healthy, "birch_door[facing=north,half=lower]"));
        var upper = build("Upper", List.of(), part(broken.above(), "birch_door[facing=north,half=upper]"),
                part(healthy.above(), "birch_door[facing=north,half=upper]"));
        return measure(BlockBox.of(broken, healthy.above()))
                .thenCompose(ignored -> preview(lower, site.build(player, lower), Set.of(broken, healthy)))
                .thenCompose(
                        ignored -> preview(upper, site.build(player, upper), Set.of(broken.above(), healthy.above())))
                .thenCompose(ignored -> approve(lower, upper))
                .thenCompose(ignored -> {
                    // Lose exactly one original half after approval, before either action can dispatch.
                    put(broken.above(), Blocks.AIR);
                    put(neighbor, Blocks.GOLD_BLOCK);
                    return afterWrites();
                }).thenCompose(ignored -> {
                    var bottom = receipt(lower, "conflict", 2, 2, Set.of(healthy));
                    var top = receipt(upper, "conflict", 2, 2, Set.of(healthy.above()));
                    require(reasons(bottom, "conflicts").equals(Map.of(broken, "linked block changed"))
                            && reasons(top, "conflicts").equals(Map.of(broken.above(), "changed since read")),
                            "Failed member or propagated conflict was attributed to the wrong action: " + bottom
                                    + " / " + top);
                    expect(broken, door(Blocks.OAK_DOOR, DoubleBlockHalf.LOWER));
                    expectBlock(broken.above(), Blocks.AIR);
                    expect(healthy, door(Blocks.BIRCH_DOOR, DoubleBlockHalf.LOWER));
                    expect(healthy.above(), door(Blocks.BIRCH_DOOR, DoubleBlockHalf.UPPER));
                    expectBlock(neighbor, Blocks.GOLD_BLOCK);
                    return verify();
                }).thenCompose(report -> {
                    differences(report, Map.of(broken, door(Blocks.OAK_DOOR, DoubleBlockHalf.LOWER),
                            broken.above(), Blocks.AIR.defaultBlockState()), Set.of(broken, broken.above()));
                    return interruptVerification(broken);
                }).thenCompose(ignored -> site.rewind(player, rewind, true)).thenCompose(queued -> {
                    require("queued".equals(Values.required(queued, "phase")) && count(queued, "planned") == 2
                            && count(queued, "changed") == 0, "Rewind included unowned effects: " + queued);
                    // Simulate a third-party edit after rewind preflight on one of the recorded cells.
                    put(healthy.above(), Blocks.EMERALD_BLOCK);
                    return afterWrites();
                }).thenAccept(ignored -> {
                    var result = receipt(rewind, "stopped", 2, 0, Set.of());
                    require("world_changed".equals(Values.required(result, "reasonCode"))
                            && count(result, "conflict") == 1 && count(result, "remaining") == 2,
                            "Stale rewind did not stop as one linked group: " + result);
                    expect(healthy, door(Blocks.BIRCH_DOOR, DoubleBlockHalf.LOWER));
                    expectBlock(healthy.above(), Blocks.EMERALD_BLOCK);
                    expectBlock(broken, Blocks.OBSIDIAN);
                    expectBlock(broken.above(), Blocks.GOLD_BLOCK);
                    expectBlock(neighbor, Blocks.GOLD_BLOCK);
                });
    }

    private CompletableFuture<Void> interruptVerification(BlockPos broken) {
        require(site.slices.idle(), "Acceptance was not the only pending scan");
        var pending = verify();
        require(!site.slices.idle(), "Split actions did not queue a scan");
        site.slices.advance();
        require(!pending.isDone() && !site.slices.idle(), "Expected a loaded range and another pending range");
        // One of these cells was already read. The second range must not erase that observation's invalidation.
        put(broken, Blocks.OBSIDIAN);
        put(broken.above(), Blocks.GOLD_BLOCK);
        return pending.handle((report, failure) -> {
            while (failure instanceof CompletionException && failure.getCause() != null) {
                failure = failure.getCause();
            }
            require(failure != null && failure.getMessage() != null
                    && failure.getMessage().startsWith("World changed during verification"),
                    "Acceptance mixed observations across ranges: " + (failure == null ? report : failure));
            return null;
        });
    }

    private CompletableFuture<Void> referenceWindows() {
        begin("four independent reference groups");
        var target = origin.above(64);
        var targets = List.of(target, target.east(), target.south(), target.south().east());
        var changedReference = target.east(16);
        reserve(targets.get(0), targets.get(1), targets.get(2), targets.get(3), changedReference);
        claim(BlockBox.of(target, targets.getLast()));
        var references = new ArrayList<BlockPos>(256);
        references.add(changedReference);
        // Only observations are requested outside the home column, via the normal bounded Axiom loader.
        for (int z = -8; z < 8; z++) {
            for (int x = -8; x < 8; x++) {
                var pos = target.offset(x * 16, 0, z * 16);
                if (!pos.equals(target) && !pos.equals(changedReference)) {
                    references.add(pos);
                }
            }
        }
        references.add(target.east(128));
        require(references.size() == 256 && references.stream().mapToLong(ChunkPos::asLong).distinct().count() == 256
                && references.stream().noneMatch(pos -> ChunkPos.asLong(pos) == ChunkPos.asLong(target)),
                "Expected 256 disjoint reference columns and a 257th target column");

        var requests = new JsonObject[4];
        CompletableFuture<Void> drafts = CompletableFuture.completedFuture(null);
        for (int i = 0; i < requests.length; i++) {
            var pos = targets.get(i);
            var req = build("Window" + i, references.subList(i * 64, (i + 1) * 64), part(pos, "glass"));
            requests[i] = req;
            drafts = drafts.thenCompose(ignored -> preview(req, site.build(player, req), Set.of(pos)))
                    .thenAccept(ignored -> {
                    });
        }
        var first = targets.getFirst();
        var second = targets.get(1);
        return drafts.thenCompose(ignored -> approve(requests)).thenCompose(ignored -> afterWrites())
                .thenCompose(ignored -> {
                    for (int i = 0; i < requests.length; i++) {
                        receipt(requests[i], "complete", 1, 1, Set.of(targets.get(i)));
                        expectBlock(targets.get(i), Blocks.GLASS);
                    }
                    put(changedReference, Blocks.STONE);
                    put(first, Blocks.AIR);
                    put(second, Blocks.GOLD_BLOCK);
                    return verify();
                }).thenAccept(report -> {
                    differences(report, Map.of(first, Blocks.AIR.defaultBlockState(),
                            second, Blocks.GOLD_BLOCK.defaultBlockState()), Set.of(first));
                    expectBlock(targets.get(2), Blocks.GLASS);
                    expectBlock(targets.get(3), Blocks.GLASS);
                });
    }

    private CompletableFuture<Void> protectedCycle() {
        begin("private protection survives restored access");
        var visible = origin.above(95);
        var filtered = visible.east(2);
        var hidden = visible.south(2);
        var extra = hidden.east();
        var protectedArea = BlockBox.of(hidden, extra);
        reserve(visible, filtered, hidden, extra);
        put(filtered, Blocks.STONE);
        claim(BlockBox.of(visible, filtered), protectedArea);
        var approval = design;
        var onlyAir = part(filtered, "bricks");
        onlyAir.addProperty("only", "air");
        var original = build("Protected", List.of(), part(visible, "stone"), part(hidden, "gold_block"), onlyAir);
        var protects = new JsonArray();
        protects.add(Values.box(protectedArea));
        original.add("protect", protects);

        var prior = SelectionAccess.current(player);
        mask(prior, protectedArea);
        return measure(BlockBox.of(visible, filtered))
                .thenCompose(ignored -> preview(original, site.build(player, original), Set.of(visible)))
                .thenAccept(result -> {
                    var receipt = details(original);
                    require(reasons(receipt, "excluded").equals(Map.of(filtered, "filtered by only"))
                            && !result.toString().contains(Values.point(hidden).toString())
                            && !receipt.toString().contains(Values.point(hidden).toString()),
                            "Private protected candidate leaked into a footprint: " + receipt);
                })
                .thenCompose(ignored -> approve(original))
                .thenCompose(ignored -> afterWrites())
                .thenCompose(ignored -> {
                    receipt(original, "complete", 1, 1, Set.of(visible));
                    put(visible, Blocks.GLASS);
                    return verify();
                }).thenCompose(report -> {
                    differences(report, Map.of(visible, Blocks.GLASS.defaultBlockState()), Set.of());
                    mask(prior, null);
                    design = UUID.randomUUID();
                    var decision = context();
                    decision.addProperty("design", approval.toString());
                    decision.addProperty("review", design.toString());
                    decision.add("ticket", report.get("ticket"));
                    decision.add("positions", points(List.of(visible)));
                    decision.addProperty("reason", "Repair the visible difference");
                    require(Values.flag(site.repairReport(player, "repair_replan", decision), "replan", false),
                            "The original cycle did not open a replan");
                    return measure(protectedArea).thenCompose(ignored -> measure(BlockBox.of(visible, filtered)));
                }).thenCompose(ignored -> rejectProtected(visible, hidden))
                .thenCompose(ignored -> rejectProtected(visible, extra))
                .thenCompose(ignored -> {
                    var correction = build("Correction", List.of(), part(visible, "quartz_block"),
                            part(filtered, "bricks"));
                    return preview(correction, site.build(player, correction), Set.of(visible, filtered))
                            .thenCompose(result -> approve(correction))
                            .thenCompose(result -> afterWrites())
                            .thenCompose(result -> {
                                receipt(correction, "complete", 2, 2, Set.of(visible, filtered));
                                design = approval;
                                return verify();
                            });
                }).thenAccept(report -> {
                    require(count(report, "remaining") == 0 && report.has("verifiedAtTick"),
                            "The original cycle did not verify after the permitted replan: " + report);
                    expectBlock(visible, Blocks.QUARTZ_BLOCK);
                    expectBlock(filtered, Blocks.BRICKS);
                    expectBlock(hidden, Blocks.AIR);
                    expectBlock(extra, Blocks.AIR);
                }).whenComplete((result, failure) -> mask(prior, null));
    }

    private CompletableFuture<Void> rejectProtected(BlockPos visible, BlockPos protectedPoint) {
        var forbidden = build("Forbidden addition", List.of(), part(visible, "quartz_block"),
                part(protectedPoint, "gold_block"));
        try {
            return site.build(player, forbidden).handle((result, failure) -> {
                while (failure instanceof CompletionException && failure.getCause() != null) {
                    failure = failure.getCause();
                }
                require(failure != null && "Repair cannot override original protections".equals(failure.getMessage()),
                        "Restoring access lifted the original spatial protection: "
                                + (failure == null ? result : failure));
                return null;
            });
        } catch (IllegalStateException denied) {
            require("Repair cannot override original protections".equals(denied.getMessage()),
                    "The protected target failed for the wrong reason: " + denied);
            return CompletableFuture.completedFuture(null);
        }
    }

    private void mask(SelectionAccess prior, BlockBox additional) {
        var rule = new JsonObject();
        var hidden = new JsonArray();
        prior.hidden().forEach(area -> hidden.add(Values.box(area)));
        if (additional != null) {
            hidden.add(Values.box(additional));
        }
        var readOnly = new JsonArray();
        prior.readOnly().forEach(area -> readOnly.add(Values.box(area)));
        rule.add("private", hidden);
        rule.add("read_only", readOnly);
        SelectionAccess.install(level, player.getUUID(), rule);
        site.restrict(SelectionAccess.current(player));
    }

    private void begin(String name) {
        scenario = name;
        site.clearClaims();
        conversation = UUID.randomUUID();
        design = UUID.randomUUID();
    }

    private CompletableFuture<Void> afterWrites() {
        require(idle == null, "Already waiting for native writes");
        idle = new CompletableFuture<>();
        return idle;
    }

    private CompletableFuture<Void> measure(BlockBox area) {
        var args = Values.box(area);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        return site.measure(player, args)
                .thenAccept(result -> require(!result.has("error"), "Survey failed: " + result));
    }

    private void claim(BlockBox... areas) {
        var args = context();
        args.addProperty("task", UUID.randomUUID().toString());
        var regions = new JsonArray();
        for (var area : areas) {
            var box = Values.box(area);
            box.addProperty("id", regions.size() + 1);
            regions.add(box);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private CompletableFuture<JsonObject> approve(JsonObject... requests) {
        var review = context();
        review.addProperty("version", design.toString());
        var ids = new LinkedHashSet<String>();
        for (var request : requests) {
            ids.add(Values.required(request, "request"));
        }
        review.add("actions", AtelierPackets.designActions(ids));
        return site.prepareDesign(player, "design_present", review).thenCompose(presented -> {
            require(Values.flag(presented, "presented", false), "Design did not present: " + presented);
            return site.prepareDesign(player, "design_approve", review);
        }).thenApply(approved -> {
            require(Values.flag(approved, "started", false), "Design did not start: " + approved);
            return approved;
        });
    }

    private CompletableFuture<JsonObject> verify() {
        var args = context();
        args.addProperty("design", design.toString());
        return site.verify(player, args);
    }

    private CompletableFuture<JsonObject> preview(JsonObject request, CompletableFuture<JsonObject> pending,
            Set<BlockPos> expected) {
        return pending.thenApply(result -> {
            require("preview".equals(Values.text(result, "phase", "")) && count(result, "planned") == expected.size(),
                    "Unexpected proposal: " + result);
            var details = details(request);
            require(rows(details, "proposed").keySet().equals(expected), "Wrong proposed writes: " + details);
            return result;
        });
    }

    private JsonObject receipt(JsonObject request, String phase, int planned, int processed, Set<BlockPos> changes) {
        var result = details(request);
        require(phase.equals(Values.required(result, "phase")) && count(result, "planned") == planned
                && count(result, "processed") == processed && count(result, "changed") == changes.size()
                && count(result, "unconfirmed") == 0 && count(result, "skipped") == processed - changes.size()
                && rows(result, "changes").keySet().equals(changes), "Incorrect native receipt: " + result);
        return result;
    }

    private JsonObject details(JsonObject request) {
        var args = context();
        args.addProperty("op", "details");
        args.add("action", request.get("request"));
        return site.action(player, args);
    }

    private static void differences(JsonObject report, Map<BlockPos, BlockState> actual, Set<BlockPos> blocked) {
        var rows = rows(report, "differences");
        require(count(report, "remaining") == actual.size() && count(report, "blocked") == blocked.size()
                && rows.keySet().equals(actual.keySet()) && !report.has("nextOffset") && report.has("ticket"),
                "Incorrect acceptance footprint: " + report);
        rows.forEach((pos, row) -> {
            require(BlockStateParser.serialize(actual.get(pos)).equals(Values.required(row, "actual"))
                    && Values.flag(row, "requiresReplan", false) == blocked.contains(pos),
                    "Wrong actual block or replan status at " + pos + ": " + row);
        });
    }

    private static Map<BlockPos, JsonObject> rows(JsonObject report, String key) {
        var result = new LinkedHashMap<BlockPos, JsonObject>();
        var rows = report.getAsJsonArray(key);
        if (rows != null) {
            for (var element : rows) {
                var row = element.getAsJsonObject();
                require(result.putIfAbsent(point(row, "at"), row) == null, "Repeated receipt position: " + report);
            }
        }
        return result;
    }

    private static Map<BlockPos, String> reasons(JsonObject report, String key) {
        var reasons = new LinkedHashMap<BlockPos, String>();
        rows(report, key).forEach((pos, row) -> reasons.put(pos, Values.required(row, "reason")));
        return reasons;
    }

    private JsonObject context() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private JsonObject request(String name) {
        var args = context();
        args.addProperty("agent", name + "@" + conversation);
        args.addProperty("review", design.toString());
        args.addProperty("request", UUID.randomUUID().toString());
        return args;
    }

    private JsonObject build(String name, List<BlockPos> refs, JsonObject... parts) {
        var args = request(name);
        var array = new JsonArray();
        for (var part : parts) {
            array.add(part);
        }
        args.add("parts", array);
        if (!refs.isEmpty()) {
            args.add("depends", points(refs));
        }
        return args;
    }

    private static JsonObject part(BlockPos pos, String material) {
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", material);
        return part;
    }

    private static JsonArray points(List<BlockPos> positions) {
        var result = new JsonArray();
        positions.forEach(pos -> result.add(Values.point(pos)));
        return result;
    }

    private static BlockPos point(JsonObject row, String key) {
        return Values.point(row.get(key), key);
    }

    private static int count(JsonObject result, String key) {
        return result.has(key) ? result.get(key).getAsInt() : -1;
    }

    private static BlockState door(Block block, DoubleBlockHalf half) {
        return block.defaultBlockState().setValue(DoorBlock.FACING, Direction.NORTH).setValue(DoorBlock.HALF, half);
    }

    private void reserve(BlockPos... cells) {
        for (var pos : cells) {
            require(loaded(level, pos) != null && level.isEmptyBlock(pos) && fixture.add(pos),
                    "Expected a fresh, loaded fixture cell at " + pos);
        }
    }

    private ObservedBlock observe(BlockPos pos) {
        var chunk = loaded(level, pos);
        require(chunk != null, "Fixture chunk is no longer loaded at " + pos);
        return ObservedBlock.read(chunk, pos);
    }

    private static LevelChunk loaded(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private void put(BlockPos pos, Block block) {
        put(pos, block.defaultBlockState());
    }

    private void put(BlockPos pos, BlockState state) {
        require(fixture.contains(pos) && loaded(level, pos) != null && level.setBlock(pos, state, FLAGS),
                "Could not set fixture block at " + pos + " to " + state);
    }

    private void expectBlock(BlockPos pos, Block block) {
        expect(pos, block.defaultBlockState());
    }

    private void expect(BlockPos pos, BlockState state) {
        var actual = observe(pos).image().state();
        require(actual == state, "Expected " + state + " at " + pos + ", got " + actual);
    }

    private void close() {
        if (site == null) {
            return;
        }
        var current = site;
        site = null;
        try {
            current.stop("End linked outcome probe");
        } finally {
            try {
                current.clearClaims();
            } finally {
                for (var pos : fixture) {
                    if (loaded(level, pos) != null) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS);
                    }
                }
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
