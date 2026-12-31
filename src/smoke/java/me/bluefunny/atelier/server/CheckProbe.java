package me.bluefunny.atelier.server;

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

/** Verify the surviving part of a shared approval through the real worksite. */
public final class CheckProbe {
    private enum Stage {
        BUILD,
        BASELINE,
        MASKED,
        CORRECTION,
        RECHECK,
        DONE
    }

    private final UUID conversation = UUID.randomUUID();
    private final UUID claim = UUID.randomUUID();
    private final UUID design = UUID.randomUUID();
    private final UUID revision = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID correction = UUID.randomUUID();
    private Stage stage = Stage.BUILD;
    private BlockPos hidden;
    private BlockPos visible;
    private Worksite site;
    private SelectionAccess priorAccess;
    private JsonObject oldTicket;
    private CompletableFuture<JsonObject> pending;

    public boolean step(ServerLevel level, ServerPlayer player) {
        if (stage == Stage.DONE) {
            return true;
        }
        try {
            if (site == null) {
                start(level, player);
                return false;
            }
            site.tick();
            if (!pending.isDone()) {
                return false;
            }
            var result = pending.join();
            switch (stage) {
                case BUILD -> {
                    if (!completed(player, first) || !completed(player, second)) {
                        return false;
                    }
                    require(level.getBlockState(hidden).is(Blocks.STONE)
                            && level.getBlockState(visible).is(Blocks.BRICKS), "Both approved actions must write");
                    require(level.setBlock(hidden, Blocks.COAL_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS)
                            && level.setBlock(visible, Blocks.GLASS.defaultBlockState(), Block.UPDATE_CLIENTS),
                            "Could not diverge both approval targets");
                    pending = site.verify(player, check());
                    stage = Stage.BASELINE;
                }
                case BASELINE -> {
                    require(result.has("ticket") && result.get("remaining").getAsInt() == 2
                            && result.getAsJsonArray("differences").size() == 2,
                            "Expected both differences: " + result);
                    difference(result, hidden, "minecraft:stone", "minecraft:coal_block");
                    difference(result, visible, "minecraft:bricks", "minecraft:glass");
                    oldTicket = ticket(result);
                    priorAccess = SelectionAccess.current(level);
                    var privateAreas = boxes(priorAccess.hidden());
                    privateAreas.add(Values.box(BlockBox.of(hidden)));
                    install(level, player, privateAreas, boxes(priorAccess.readOnly()));
                    require(SelectionAccess.current(level).hiddenCell(hidden)
                            && !SelectionAccess.current(level).hiddenCell(visible),
                            "Mask did not isolate the first action");
                    rejectOldTicket(player);
                    pending = site.verify(player, check());
                    stage = Stage.MASKED;
                }
                case MASKED -> {
                    redacted(result, 1, 0);
                    difference(result, visible, "minecraft:bricks", "minecraft:glass");
                    var decision = ticket(result);
                    var page = site.repairReport(player, "repair_page", decision);
                    redacted(page, 1, 0);
                    difference(page, visible, "minecraft:bricks", "minecraft:glass");
                    var points = ticket(result);
                    points.addProperty("points", true);
                    var markers = site.repairReport(player, "repair_page", points).getAsJsonArray("points");
                    require(markers.size() == 1 && markers.get(0).getAsLong() == visible.asLong(),
                            "Redacted marker page must contain only the visible target: " + markers);
                    decision.addProperty("review", revision.toString());
                    decision.addProperty("reason", "Choose a replacement for the visible target");
                    var positions = new JsonArray();
                    positions.add(Values.point(visible));
                    decision.add("positions", positions);
                    var replan = site.repairReport(player, "repair_replan", decision);
                    require(Values.flag(replan, "replan", false), "Visible revision was rejected: " + replan);
                    pending = measure(player, BlockBox.of(visible))
                            .thenCompose(ignored -> build(player, visible, "gold_block", revision, correction))
                            .thenCompose(ignored -> approve(player, revision, Set.of(correction.toString())));
                    stage = Stage.CORRECTION;
                }
                case CORRECTION -> {
                    if (!completed(player, correction)) {
                        return false;
                    }
                    require(level.getBlockState(visible).is(Blocks.GOLD_BLOCK)
                            && level.getBlockState(hidden).is(Blocks.COAL_BLOCK), "Revision wrote the wrong targets");
                    restoreAccess(level, player);
                    require(!SelectionAccess.current(level).hiddenCell(hidden), "Permission was not restored");
                    rejectOldTicket(player);
                    pending = site.verify(player, check());
                    stage = Stage.RECHECK;
                }
                case RECHECK -> {
                    redacted(result, 0, 1);
                    require(!result.has("ticket"), "The revised approval republished hidden evidence: " + result);
                    clean(level, player);
                    stage = Stage.DONE;
                    return true;
                }
                default -> throw new AssertionError("Unexpected shared approval stage: " + stage);
            }
            return false;
        } catch (RuntimeException | AssertionError problem) {
            var failure = new AssertionError("Shared approval check failed at " + stage, problem);
            try {
                clean(level, player);
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void start(ServerLevel level, ServerPlayer player) {
        hidden = new BlockPos((player.getBlockX() & ~15) + 4, 92, (player.getBlockZ() & ~15) + 4);
        visible = hidden.east(6);
        require(level.isEmptyBlock(hidden) && level.isEmptyBlock(visible), "Shared approval fixtures are occupied");
        site = new Worksite(player);
        var args = conversation();
        args.addProperty("task", claim.toString());
        var regions = new JsonArray();
        for (var pos : List.of(hidden, visible)) {
            var region = Values.box(BlockBox.of(pos));
            region.addProperty("id", regions.size() + 1);
            regions.add(region);
        }
        args.add("regions", regions);
        site.claimSelection(player, args);
        pending = measure(player, BlockBox.of(hidden, visible))
                .thenCompose(ignored -> build(player, hidden, "stone", design, first))
                .thenCompose(ignored -> build(player, visible, "bricks", design, second))
                .thenCompose(ignored -> approve(player, design, Set.of(first.toString(), second.toString())));
    }

    private CompletableFuture<JsonObject> measure(ServerPlayer player, BlockBox area) {
        var args = Values.box(area);
        args.addProperty("conversation", conversation.toString());
        args.addProperty("mode", "section");
        return site.measure(player, args).thenApply(result -> {
            require(!result.has("error"), "Survey failed: " + result);
            return result;
        });
    }

    private CompletableFuture<JsonObject> build(ServerPlayer player, BlockPos pos, String block, UUID version,
            UUID request) {
        var args = conversation();
        args.addProperty("request", request.toString());
        args.addProperty("review", version.toString());
        args.addProperty("agent", "CheckProbe@" + conversation);
        var part = Values.box(BlockBox.of(pos));
        part.addProperty("block", block);
        var parts = new JsonArray();
        parts.add(part);
        args.add("parts", parts);
        return site.build(player, args).thenApply(receipt -> {
            require("preview".equals(Values.required(receipt, "phase")) && request.equals(Values.id(receipt, "action")),
                    "Expected a distinct draft action: " + receipt);
            return receipt;
        });
    }

    private CompletableFuture<JsonObject> approve(ServerPlayer player, UUID version, Set<String> actions) {
        var args = conversation();
        args.addProperty("version", version.toString());
        args.add("actions", AtelierPackets.designActions(actions));
        return site.prepareDesign(player, "design_present", args).thenCompose(presented -> {
            require(Values.flag(presented, "presented", false), "Draft presentation failed: " + presented);
            return site.prepareDesign(player, "design_approve", args);
        }).thenApply(approved -> {
            require(Values.flag(approved, "started", false), "Approval did not start: " + approved);
            return approved;
        });
    }

    private boolean completed(ServerPlayer player, UUID action) {
        var args = conversation();
        args.addProperty("action", action.toString());
        var receipt = site.action(player, args);
        String phase = Values.required(receipt, "phase");
        if (phase.equals("queued") || phase.equals("running")) {
            return false;
        }
        require(phase.equals("complete") && receipt.get("changed").getAsInt() == 1, "Unexpected receipt: " + receipt);
        return true;
    }

    private JsonObject conversation() {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        return args;
    }

    private JsonObject check() {
        var args = conversation();
        args.addProperty("design", design.toString());
        return args;
    }

    private JsonObject ticket(JsonObject report) {
        var args = check();
        args.addProperty("ticket", Values.required(report, "ticket"));
        return args;
    }

    private void rejectOldTicket(ServerPlayer player) {
        try {
            site.repairReport(player, "repair_page", oldTicket);
            throw new AssertionError("Pre-mask repair ticket survived");
        } catch (IllegalStateException expired) {
            require("Expired repair ticket".equals(expired.getMessage()), "Unexpected ticket rejection: " + expired);
        }
    }

    private static void redacted(JsonObject report, int remaining, int rounds) {
        require(Values.flag(report, "interrupted", false) && Values.flag(report, "redacted", false)
                && report.get("remaining").getAsInt() == remaining && report.get("rounds").getAsInt() == rounds
                && report.get("blocked").getAsInt() == 0 && report.get("accepted").getAsInt() == 0
                && report.getAsJsonArray("differences").size() == remaining, "Incorrect redacted check: " + report);
    }

    private static void difference(JsonObject report, BlockPos pos, String target, String actual) {
        for (var entry : report.getAsJsonArray("differences")) {
            var difference = entry.getAsJsonObject();
            if (pos.equals(Values.point(difference, "at"))) {
                require(target.equals(Values.required(difference, "target"))
                        && actual.equals(Values.required(difference, "actual")), "Incorrect difference: " + difference);
                return;
            }
        }
        throw new AssertionError("Missing difference at " + pos + ": " + report);
    }

    private void install(ServerLevel level, ServerPlayer player, JsonArray privateAreas, JsonArray readOnly) {
        var args = new JsonObject();
        args.add("private", privateAreas);
        args.add("read_only", readOnly);
        SelectionAccess.install(level, player.getUUID(), args);
        site.restrict(SelectionAccess.current(level));
    }

    private static JsonArray boxes(List<BlockBox> areas) {
        var result = new JsonArray();
        areas.forEach(area -> result.add(Values.box(area)));
        return result;
    }

    private void restoreAccess(ServerLevel level, ServerPlayer player) {
        if (priorAccess != null) {
            install(level, player, boxes(priorAccess.hidden()), boxes(priorAccess.readOnly()));
            priorAccess = null;
        }
    }

    private void clean(ServerLevel level, ServerPlayer player) {
        if (site != null) {
            restoreAccess(level, player);
            site.stop("End shared approval probe");
            site.clearClaims();
            level.setBlock(hidden, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(visible, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
