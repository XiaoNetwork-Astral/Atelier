package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Stages a multipart retry and recovers its manifest without submitting it again. */
public final class RepairManifestProbe {
    private static final int ACTIONS = 65;
    private static final int ROW = 16;
    private final UUID conversation = UUID.randomUUID();
    private final UUID original = UUID.randomUUID();
    private final UUID review = UUID.randomUUID();
    private final Set<String> originals = new LinkedHashSet<>();
    private final List<BlockPos> cells = new ArrayList<>();
    private Worksite site;
    private CompletableFuture<Void> done;
    private final CompletableFuture<Void> built = new CompletableFuture<>();

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (done != null && site == null) {
            return true;
        }
        try {
            if (done == null) {
                if (!level.hasChunkAt(player.blockPosition())) {
                    return false;
                }
                done = begin(level, player);
            }
            site.tick();
            if (!built.isDone() && originals.size() == ACTIONS && originals.stream().allMatch(id -> {
                var args = context();
                args.addProperty("action", id);
                return "complete".equals(Values.required(site.action(player, args), "phase"));
            })) {
                built.complete(null);
            }
            if (!done.isDone()) {
                return false;
            }
            done.join();
        } catch (RuntimeException | AssertionError failure) {
            try {
                close(level);
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        close(level);
        return true;
    }

    private CompletableFuture<Void> begin(ServerLevel level, ServerPlayer player) {
        var base = new BlockPos(player.getBlockX() & ~15, 216, player.getBlockZ() & ~15);
        site = new Worksite(player);
        var claim = context();
        claim.addProperty("task", UUID.randomUUID().toString());
        var region = Values.box(BlockBox.of(base, base.offset(15, 4, 15)));
        region.addProperty("id", 1);
        var regions = new JsonArray();
        regions.add(region);
        claim.add("regions", regions);
        site.claimSelection(player, claim);

        var drafts = CompletableFuture.<Void>completedFuture(null);
        for (int i = 0; i < ACTIONS; ++i) {
            var start = base.offset(0, i / 16, i % 16);
            var end = start.east(ROW - 1);
            for (int x = 0; x < ROW; x++) {
                var pos = start.east(x);
                require(level.isEmptyBlock(pos), "Fixture obstructed at " + pos);
                cells.add(pos);
            }
            var part = Values.box(BlockBox.of(start, end));
            part.addProperty("block", "stone");
            var args = context();
            args.addProperty("review", original.toString());
            args.addProperty("request", UUID.randomUUID().toString());
            args.addProperty("agent", "RepairManifestProbe@" + conversation);
            var parts = new JsonArray();
            parts.add(part);
            args.add("parts", parts);
            drafts = drafts.thenCompose(ignored -> site.build(player, args)).thenAccept(receipt -> {
                require("preview".equals(Values.required(receipt, "phase")) && number(receipt, "planned") == ROW,
                        "Original row not staged: " + receipt);
                require(originals.add(Values.required(receipt, "action")), "Duplicate original action");
            });
        }
        var approval = context();
        approval.addProperty("version", original.toString());
        return drafts.thenCompose(ignored -> {
            approval.add("actions", AtelierPackets.designActions(originals));
            return site.prepareDesign(player, "design_present", approval);
        }).thenCompose(result -> {
            require(Values.flag(result, "presented", false), "Original design not presented: " + result);
            return site.prepareDesign(player, "design_approve", approval);
        }).thenCompose(result -> {
            require(Values.flag(result, "started", false), "Original construction did not start: " + result);
            return built;
        }).thenCompose(ignored -> {
            for (var pos : cells) {
                require(level.getBlockState(pos).is(Blocks.STONE), "Original row not written at " + pos);
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
            return site.verify(player, design());
        }).thenCompose(report -> {
            readEvidence(player, report);
            var invalid = new ArrayList<>(cells);
            var unrelated = base.east().above(5);
            invalid.set(invalid.size() - 1, unrelated);
            var selection = upload(player, report, invalid);
            var wrongTicket = selection.deepCopy();
            wrongTicket.addProperty("ticket", UUID.randomUUID().toString());
            expectCode("repair_expired", () -> site.repair(player, wrongTicket));
            return site.repair(player, selection).thenCompose(rejected -> {
                require(!rejected.has("action") && rejected.getAsJsonArray("unselectable").size() == 1
                        && Values.point(rejected.getAsJsonArray("unselectable").get(0), "unselectable")
                                .equals(unrelated),
                        "Mixed decision staged part of a repair: " + rejected);
                expectCode("repair_expired", () -> site.repairManifest(player, manifest(report)));
                return site.repair(player, upload(player, report, cells));
            }).thenAccept(first -> recover(level, player, report, first));
        });
    }

    private void readEvidence(ServerPlayer player, JsonObject report) {
        require(number(report, "remaining") == cells.size() && number(report, "rounds") == 0,
                "Wrong initial audit: " + report);
        var page = report;
        var shown = new HashSet<BlockPos>();
        while (true) {
            for (var item : page.getAsJsonArray("differences")) {
                require(shown.add(Values.point(item.getAsJsonObject(), "at")), "Repeated evidence");
            }
            if (!page.has("nextOffset")) {
                break;
            }
            var args = ticket(report);
            args.addProperty("offset", number(page, "nextOffset"));
            page = site.repairReport(player, "repair_page", args);
        }
        require(shown.equals(Set.copyOf(cells)), "Incomplete evidence");
    }

    private JsonObject upload(ServerPlayer player, JsonObject report, List<BlockPos> selected) {
        var id = UUID.randomUUID().toString();
        var page = ticket(report);
        page.addProperty("selection", id);
        page.addProperty("decision", "repair_apply");
        for (int offset = 0; offset < selected.size();) {
            int end = Math.min(selected.size(), offset + AtelierPackets.MAX_REPAIR_SELECTION_PAGE);
            var points = new JsonArray(end - offset);
            for (int i = offset; i < end; i++) {
                points.add(Values.point(selected.get(i)));
            }
            page.add("positions", points);
            page.addProperty("offset", offset);
            var reply = site.repairReport(player, "repair_select", page);
            require(number(reply, "nextOffset") == end, "Wrong upload acknowledgement: " + reply);
            if (offset == 0) {
                require(reply.equals(site.repairReport(player, "repair_select", page)), "Upload replay advanced");
            }
            offset = end;
        }
        var commit = manifest(report);
        commit.addProperty("selection", id);
        commit.addProperty("count", selected.size());
        return commit;
    }

    private void recover(ServerLevel level, ServerPlayer player, JsonObject report, JsonObject first) {
        var query = manifest(report);
        var wrong = query.deepCopy();
        wrong.addProperty("review", UUID.randomUUID().toString());
        expectCode("repair_expired", () -> site.repairManifest(player, wrong));
        level.setBlock(cells.getFirst(), Blocks.GLASS.defaultBlockState(), Block.UPDATE_CLIENTS);
        var page = site.repairManifest(player, query);
        require(page.equals(first) && page.has("nextOffset"), "Could not recover the paged original manifest");
        var recovered = new HashSet<UUID>();
        addAction(page, recovered);
        while (true) {
            require(number(page, "manifestCount") == ACTIONS && Values.id(page, "design").equals(review),
                    "Manifest changed version or size: " + page);
            page.getAsJsonArray("parts").forEach(row -> addAction(row.getAsJsonObject(), recovered));
            if (!page.has("nextOffset")) {
                break;
            }
            int offset = number(page, "nextOffset");
            require(offset == recovered.size(), "Manifest skipped actions");
            query.addProperty("offset", offset);
            page = site.repairManifest(player, query);
            require(page.equals(site.repairManifest(player, query)), "Recovered page was not stable");
        }
        require(recovered.size() == ACTIONS, "Original action partitions were lost");
        require(level.getBlockState(cells.getFirst()).is(Blocks.GLASS)
                && cells.subList(1, cells.size()).stream().allMatch(level::isEmptyBlock), "Recovery wrote blocks");
        site.stop("Cancel the staged retry");
        expectCode("repair_expired", () -> site.repairManifest(player, query));
        var marker = ticket(report);
        marker.addProperty("points", true);
        require(number(site.repairReport(player, "repair_page", marker), "rounds") == 0,
                "Transport or staging consumed a round");
        site.discardRepairs();
        expectCode("repair_expired", () -> site.repairReport(player, "repair_page", marker));
    }

    private void addAction(JsonObject row, Set<UUID> found) {
        require("preview".equals(Values.required(row, "phase")) && number(row, "planned") == ROW
                && Values.id(row, "design").equals(review) && found.add(Values.id(row, "action")),
                "Manifest repeated or lost an original preview: " + row);
    }

    private JsonObject context() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private JsonObject design() {
        var args = context();
        args.addProperty("design", original.toString());
        return args;
    }

    private JsonObject ticket(JsonObject report) {
        var args = design();
        args.add("ticket", report.get("ticket"));
        return args;
    }

    private JsonObject manifest(JsonObject report) {
        var args = ticket(report);
        args.addProperty("review", review.toString());
        return args;
    }

    private static void expectCode(String code, Runnable request) {
        try {
            request.run();
        } catch (IllegalStateException failure) {
            require(code.equals(Worksite.repairErrorCode(failure)), "Wrong repair error: " + failure);
            return;
        }
        throw new AssertionError("Expected repair error " + code);
    }

    public void close(ServerLevel level) {
        if (site != null) {
            var closing = site;
            site = null;
            try {
                closing.close();
            } finally {
                closing.clearClaims();
                for (var pos : cells) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }
    }

    private static int number(JsonObject object, String field) {
        require(object.has(field), "Missing " + field + ": " + object);
        return object.get(field).getAsInt();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
