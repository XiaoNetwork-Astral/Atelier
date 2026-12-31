package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;

public final class FootprintProbe {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private final UUID conversation = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private final List<BlockBox> rows = new ArrayList<>();
    private final List<BlockPos> dependencies = new ArrayList<>();
    private final Set<BlockPos> fixture = new HashSet<>();
    private Worksite site;
    private SelectionAccess originalAccess;
    private BlockPos origin;
    private BlockPos hole;
    private List<BlockPos> writes;
    private List<BlockPos> lanterns;
    private CompletableFuture<UUID> request;
    private boolean done;

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done) {
            return true;
        }
        try {
            if (site == null) {
                initialize(level, player);
                return false;
            }

            site.tick();
            if (!request.isDone()) {
                return false;
            }
            var id = request.join();
            if (site.active()) {
                return false;
            }

            var status = action(player, id);
            require("complete".equals(Values.text(status, "phase", "")) && status.get("planned").getAsInt() == 2
                    && status.get("changed").getAsInt() == 2 && status.get("skipped").getAsInt() == 0,
                    "Expected precisely two native writes: " + status);
            if (lanterns == null) {
                checkFootprint(level, player, id);
                startLanterns(level, player);
                return false;
            }
            checkSupport(level, player, id, status);
            done = true;
            clean(level, player);
            return true;
        } catch (RuntimeException | AssertionError failure) {
            if (!done) {
                try {
                    clean(level, player);
                } catch (RuntimeException | AssertionError cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw new AssertionError("Worksite footprint probe failed", failure);
        }
    }

    private void initialize(ServerLevel level, ServerPlayer player) {
        origin = new BlockPos((player.getBlockX() & ~15) - 28, 225, (player.getBlockZ() & ~15) - 28);
        writes = List.of(origin.north(3), origin.offset(8, 0, 3));
        hole = origin.offset(4, 0, 2);
        for (int z = 0; z < 6; z++) {
            var start = origin.south(z * 16);
            int width = z < 4 ? 6 : 5;
            rows.add(BlockBox.of(start, start.east((width - 1) * 16)));
            for (int x = 0; x < width; x++) {
                dependencies.add(start.east(x * 16));
            }
        }
        require(dependencies.stream().mapToLong(SectionPos::asLong).distinct().count() == 34,
                "Expected one change in each of 34 sections");
        originalAccess = SelectionAccess.current(player);
        site = new Worksite(player);
        writes.forEach(pos -> reserve(level, pos));
        reserve(level, hole);
        level.setBlock(hole, Blocks.GRANITE.defaultBlockState(), FLAGS);
        for (var pos : dependencies) {
            reserve(level, pos);
            level.setBlock(pos, Blocks.STONE.defaultBlockState(), FLAGS);
        }
        mask(level, player, hole);
        reject("Private selection", () -> measure(player, BlockBox.of(writes.getFirst(), writes.getLast())));
        claim(player, writes);
        var version = UUID.randomUUID();
        request = readRows(player)
                .thenCompose(ignored -> draft(player, version, writes, "diamond_block", dependencies))
                .thenCompose(id -> {
                    for (var pos : dependencies) {
                        level.setBlock(pos, Blocks.IRON_BLOCK.defaultBlockState(), FLAGS);
                    }
                    level.setBlock(hole, Blocks.GOLD_BLOCK.defaultBlockState(), FLAGS);
                    return review(player, "design_present", version, id).thenCompose(first -> {
                        checkPages(player, first);
                        return site.build(player, build(version, writes, "diamond_block", dependencies));
                    }).thenCompose(stillStale -> {
                        checkPrivateTicket(level, player, stillStale);
                        site.design(player, "design_discard", design(version, id));
                        return readRows(player);
                    });
                })
                .thenCompose(ignored -> approved(player, writes, "diamond_block", dependencies));
    }

    private CompletableFuture<Void> readRows(ServerPlayer player) {
        var reads = CompletableFuture.<Void>completedFuture(null);
        for (var row : rows) {
            reads = reads.thenCompose(ignored -> measure(player, row)
                    .thenAccept(result -> require(!result.has("error"), "Exact dependency survey failed: " + result)));
        }
        return reads;
    }

    private CompletableFuture<JsonObject> measure(ServerPlayer player, BlockBox area) {
        var args = Values.box(area);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        return site.measure(player, args);
    }

    private void checkPages(ServerPlayer player, JsonObject first) {
        require("world_changed".equals(Values.text(first, "code", "")) && first.has("ticket")
                && first.has("nextOffset") && first.get("nextOffset").getAsInt() == 32,
                "Missing sparse recheck ticket: " + first);
        var args = page(first);
        var last = site.changePage(player, args);
        require(!last.has("nextOffset") && first.get("ticket").equals(last.get("ticket")),
                "Ticket did not end on its second page: " + last);
        var actual = new HashSet<BlockPos>();
        for (var result : List.of(first, last)) {
            var changes = result.getAsJsonArray("changes");
            require(result.get("total").getAsInt() == 34 && changes.size() == (result == first ? 32 : 2)
                    && !result.has("from") && !result.has("to"), "Incorrect sparse change page: " + result);
            for (var point : changes) {
                require(actual.add(Values.point(point, "changes")), "Duplicate change in " + result);
            }
        }
        require(actual.equals(Set.copyOf(dependencies)), "Wrong recheck footprint: " + actual);
        args.addProperty("conversation", UUID.randomUUID().toString());
        reject("Change list unavailable", () -> site.changePage(player, args));
    }

    private void checkPrivateTicket(ServerLevel level, ServerPlayer player, JsonObject stillStale) {
        // Paging a ticket is not a world observation and must not clear the stale dependencies.
        checkPages(player, stillStale);
        require(writes.stream().allMatch(level::isEmptyBlock), "Recheck performed a world write");
        var hidden = dependencies.getLast();
        mask(level, player, hole, hidden);
        reject("Private selection", () -> measure(player, BlockBox.of(hidden)));
        reject("Change list unavailable", () -> site.changePage(player, page(stillStale)));
        mask(level, player, hole);
    }

    private JsonObject page(JsonObject result) {
        var args = context();
        args.add("ticket", result.get("ticket"));
        args.add("offset", result.get("nextOffset"));
        return args;
    }

    private void checkFootprint(ServerLevel level, ServerPlayer player, UUID id) {
        var details = context();
        details.addProperty("op", "details");
        details.addProperty("action", id.toString());
        var receipt = site.action(player, details);
        require(Values.integer(receipt, "excludedTotal", 0, 0, Integer.MAX_VALUE) == 0
                && !receipt.toString().contains(Values.point(hole).toString()),
                "The write receipt exposed its private protected candidate: " + receipt);
        require(writes.stream().allMatch(pos -> level.getBlockState(pos).is(Blocks.DIAMOND_BLOCK))
                && dependencies.stream().allMatch(pos -> level.getBlockState(pos).is(Blocks.IRON_BLOCK))
                && level.getBlockState(hole).is(Blocks.GOLD_BLOCK), "Approval wrote outside its two targets");
        var book = ProjectBook.get(level, player.getUUID());
        require(book.historySummary(id, null, SelectionAccess.current(player), conversation.toString()) != null,
                "An unrelated private hole hid the stored receipt");
        require(projectHas(player, writes.getFirst(), id), "The writing project lost its sparse receipt");
        require(!projectHas(player, dependencies.getFirst(), id), "A read reference counted as construction");

        mask(level, player, hole, dependencies.getLast());
        reject("Action unavailable", () -> action(player, id));
        require(book.historySummary(id, null, SelectionAccess.current(player), conversation.toString()) == null
                && !projectHas(player, writes.getFirst(), id), "A hidden read reference leaked the stored receipt");
        mask(level, player, hole);
        require(projectHas(player, writes.getFirst(), id), "Restoring access did not restore the receipt");
    }

    private boolean projectHas(ServerPlayer player, BlockPos point, UUID id) {
        var roots = new JsonArray();
        roots.add(new ProjectRegions.Root(1, UUID.randomUUID(), BlockBox.of(point)).encode());
        var args = context();
        args.addProperty("op", "history");
        args.addProperty("region", 1);
        args.add("projectRoots", roots);
        return site.project(player, args).getAsJsonArray("history").asList().stream()
                .anyMatch(row -> id.equals(Values.id(row.getAsJsonObject(), "action")));
    }

    private void startLanterns(ServerLevel level, ServerPlayer player) {
        var first = origin.offset(32, 7, 32);
        lanterns = List.of(first, first.east(4));
        for (var pos : lanterns) {
            reserve(level, pos);
            reserve(level, pos.above());
            level.setBlock(pos.above(), Blocks.STONE.defaultBlockState(), FLAGS);
        }
        claim(player, lanterns);
        request = approved(player, lanterns, "lantern[hanging=true]", List.of());
    }

    private void checkSupport(ServerLevel level, ServerPlayer player, UUID id, JsonObject before) {
        require(!before.has("supportCheck") && lanterns.stream().allMatch(pos -> {
            var state = level.getBlockState(pos);
            return state.is(Blocks.LANTERN) && state.canSurvive(level, pos);
        }), "Lanterns did not start supported: " + before);
        // Hanging lanterns use the block above, not a connection input read by the planner.
        var hiddenSupport = lanterns.getFirst().above();
        var unsupported = lanterns.getLast();
        level.setBlock(unsupported.above(), Blocks.AIR.defaultBlockState(), FLAGS);
        mask(level, player, hole, hiddenSupport);
        reject("Private selection", () -> measure(player, BlockBox.of(hiddenSupport)));
        var report = action(player, id);
        var check = report.getAsJsonObject("supportCheck");
        require(check != null && check.has("unknown") && check.get("unknown").getAsInt() == 1
                && check.has("unsupported") && check.get("unsupported").getAsInt() == 1
                && !check.has("unsampled"), "Unknown support was not distinguished from missing support: " + report);
        var samples = check.getAsJsonArray("samples");
        require(samples.size() == 1 && unsupported.equals(Values.point(samples.get(0).getAsJsonObject(), "at")),
                "Support report disclosed the private sample or missed the visible one: " + check);
        require(level.getBlockState(hiddenSupport).is(Blocks.STONE)
                && lanterns.stream().allMatch(pos -> level.getBlockState(pos).is(Blocks.LANTERN)),
                "Support recheck changed the world");
    }

    private CompletableFuture<UUID> approved(ServerPlayer player, List<BlockPos> cells, String block,
            List<BlockPos> references) {
        var version = UUID.randomUUID();
        return draft(player, version, cells, block, references)
                .thenCompose(id -> review(player, "design_present", version, id).thenCompose(presentation -> {
                    require(Values.flag(presentation, "presented", false), "Presentation failed: " + presentation);
                    return review(player, "design_approve", version, id);
                }).thenApply(approval -> {
                    require(Values.flag(approval, "started", false), "Approval failed: " + approval);
                    return id;
                }));
    }

    private CompletableFuture<UUID> draft(ServerPlayer player, UUID version, List<BlockPos> cells, String block,
            List<BlockPos> references) {
        return site.build(player, build(version, cells, block, references)).thenApply(result -> {
            require("preview".equals(Values.text(result, "phase", "")) && result.get("planned").getAsInt() == 2,
                    "Two-target draft failed: " + result);
            if (cells.equals(writes)) {
                require(Values.integer(result, "excludedTotal", 0, 0, Integer.MAX_VALUE) == 0
                        && !result.toString().contains(Values.point(hole).toString()),
                        "A private protected candidate escaped the sparse preview: " + result);
            }
            return Values.id(result, "action");
        });
    }

    private JsonObject build(UUID version, List<BlockPos> cells, String block, List<BlockPos> references) {
        var args = context();
        args.addProperty("agent", "FootprintProbe@" + conversation);
        args.addProperty("request", UUID.randomUUID().toString());
        args.addProperty("review", version.toString());
        var parts = new JsonArray();
        for (var pos : cells) {
            var part = Values.box(BlockBox.of(pos));
            part.addProperty("block", block);
            parts.add(part);
        }
        if (cells.equals(writes)) {
            var protectedHole = Values.box(BlockBox.of(hole));
            var candidate = protectedHole.deepCopy();
            candidate.addProperty("block", block);
            parts.add(candidate);
            var protects = new JsonArray();
            protects.add(protectedHole);
            args.add("protect", protects);
        }
        args.add("parts", parts);
        var depends = new JsonArray();
        references.forEach(pos -> depends.add(Values.point(pos)));
        args.add("depends", depends);
        return args;
    }

    private CompletableFuture<JsonObject> review(ServerPlayer player, String operation, UUID version, UUID id) {
        return site.prepareDesign(player, operation, design(version, id));
    }

    private JsonObject design(UUID version, UUID id) {
        var args = context();
        args.addProperty("version", version.toString());
        args.add("actions", AtelierPackets.designActions(Set.of(id.toString())));
        return args;
    }

    private void claim(ServerPlayer player, List<BlockPos> cells) {
        var args = context();
        args.addProperty("task", task.toString());
        var regions = new JsonArray();
        for (var pos : cells) {
            var region = Values.box(BlockBox.of(pos));
            region.addProperty("id", regions.size() + 1);
            regions.add(region);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
    }

    private JsonObject action(ServerPlayer player, UUID id) {
        var args = context();
        args.addProperty("action", id.toString());
        return site.action(player, args);
    }

    private JsonObject context() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private void mask(ServerLevel level, ServerPlayer player, BlockPos... hidden) {
        var args = new JsonObject();
        var denied = new JsonArray();
        originalAccess.hidden().forEach(box -> denied.add(Values.box(box)));
        for (var pos : hidden) {
            denied.add(Values.box(BlockBox.of(pos)));
        }
        var readOnly = new JsonArray();
        originalAccess.readOnly().forEach(box -> readOnly.add(Values.box(box)));
        args.add("private", denied);
        args.add("read_only", readOnly);
        SelectionAccess.install(level, player.getUUID(), args);
        site.restrict(SelectionAccess.current(player));
    }

    private void reserve(ServerLevel level, BlockPos pos) {
        require(level.hasChunkAt(pos) && level.isEmptyBlock(pos), "Fixture unavailable at " + pos);
        fixture.add(pos);
    }

    private void clean(ServerLevel level, ServerPlayer player) {
        if (site == null) {
            return;
        }
        try {
            site.stop("Footprint probe finished");
            site.clearClaims();
        } finally {
            mask(level, player);
            BlockState air = Blocks.AIR.defaultBlockState();
            for (var pos : fixture) {
                level.setBlock(pos, air, FLAGS);
            }
        }
    }

    private static void reject(String reason, Runnable request) {
        try {
            request.run();
        } catch (IllegalArgumentException failure) {
            require(failure.getMessage().contains(reason), "Wrong rejection: " + failure);
            return;
        }
        throw new AssertionError("Expected rejection: " + reason);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
