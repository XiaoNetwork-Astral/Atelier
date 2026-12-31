package me.bluefunny.atelier.server;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.test.TestAccess;

public final class RewindTest {
    private RewindTest() {
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var site = server.computeOnServer(s -> new Worksite(s.getPlayerList().getPlayers().getFirst()));
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var a = new BlockPos(15, 305, 8);
        var b = a.east();
        var c = b.east();
        var point = mark(first);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            AccessTest.claim(site, player, first, UUID.randomUUID(), a, b);
            AccessTest.claim(site, player, second, UUID.randomUUID(), c);
            require(site.markRewind(player, point).get("available").getAsBoolean(), "Missing marker receipt");
            submit(site, player, a, first, "Codex");
            submit(site, player, b, first, "Codex/worker-1");
            submit(site, player, c, second, "Codex");

            var impostor = point.deepCopy();
            impostor.addProperty("conversation", second.toString());
            require(!site.rewind(player, impostor, false).join().get("available").getAsBoolean(), "Foreign marker");
            try {
                site.rewind(player, impostor, true);
                throw new AssertionError("Another session can use the marker");
            } catch (IllegalStateException expected) {
                require(expected.getMessage().contains("conversation"), "Unexpected error " + expected);
            }
        });

        finish(context, world, site);
        var late = mark(first);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(a).is(Blocks.STONE) && level.getBlockState(b).is(Blocks.STONE)
                    && level.getBlockState(c).is(Blocks.STONE), "Missing test edits");
            var applied = AccessTest.await(site, site.rewind(player, point, true));
            require(applied.get("planned").getAsInt() == 2, "Expected both lead and worker edits");
            require(site.rewind(player, point, true).join().get("action").equals(applied.get("action")),
                    "Rewind retry duplicated");
        });

        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(a).isAir() && level.getBlockState(b).isAir()
                    && level.getBlockState(c).is(Blocks.STONE), "Cross-session rewind");
            site.markRewind(player, late);
            submit(site, player, a, first, "Codex");
            submit(site, player, b, first, "Codex/worker-1");
        });

        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var applied = AccessTest.await(site, site.rewind(player, late, true));
            require(applied.has("action"), "No pending rewind");
            player.level().setBlock(b, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            player.level().setBlock(b, Blocks.STONE.defaultBlockState(), 2);
        });
        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            require(player.level().getBlockState(a).is(Blocks.STONE)
                    && player.level().getBlockState(b).is(Blocks.STONE),
                    "Restoring the material after preflight concealed a revision conflict");
            var stopped = AccessTest.await(site, site.rewind(player, late, true));
            require(stopped.get("conflict").getAsInt() == 1 && stopped.get("changed").getAsInt() == 0
                    && Values.text(stopped, "reasonCode", "").equals("world_changed"), stopped.toString());
            late.addProperty("request", UUID.randomUUID().toString());
            var conflict = AccessTest.await(site, site.rewind(player, late, true));
            require(conflict.get("conflict").getAsInt() == 1, "Missing exact preflight conflict");
            require(!AccessTest.await(site, site.rewind(player, late, false)).get("available").getAsBoolean(),
                    "Point with broken history offered world recovery");
        });

        verifyInterruption(context, world, site, first, a, b);
        verifyNetZeroConflict(context, world, site, first, a, b);

        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            verifyDraft(site, player, first, a, b);
            var newestFirst = mark(first);
            var oldestSecond = mark(second);
            var newestSecond = mark(second);
            require(site.markRewind(player, newestFirst).get("available").getAsBoolean(), "Missing latest first point");
            site.markRewind(player, oldestSecond);
            for (int i = 0; i < 4096; i++) {
                site.markRewind(player, mark(second));
            }
            site.markRewind(player, newestSecond);

            require(!AccessTest.await(site, site.rewind(player, oldestSecond, false)).get("available").getAsBoolean()
                    && AccessTest.await(site, site.rewind(player, newestFirst, false)).get("available").getAsBoolean()
                    && AccessTest.await(site, site.rewind(player, newestSecond, false)).get("available").getAsBoolean(),
                    "The busy session did not retire its own old points or evicted the quiet session");
            site.stop("End rewind test");
        });
        verifyRepairStops(context, world, site);
        verifyRepairAdditions(context, world, site);
        verifyReferenceWindows(context, world, site);
        verifyConnectionAcceptance(context, world, site);
        LoggerFactory.getLogger("RewindTest").info("Atelier prompt rewind checks passed");
    }

    private record RepairStopFixture(JsonObject independent, BlockPos corrected) {
    }

    private static void verifyRepairStops(ClientGameTestContext context, TestSingleplayerContext world, Worksite site) {
        var server = world.getServer();
        var conversation = UUID.randomUUID();
        var large = UUID.randomUUID();
        var independent = UUID.randomUUID();
        var kept = UUID.randomUUID();
        var origin = new BlockPos(0, 256, 0);
        var area = BlockBox.of(origin, origin.offset(15, 32, 15));
        var separate = origin.above(34);
        int count = 16 * 33 * 16;
        var largeCheck = repairArgs(conversation, large);
        var independentCheck = repairArgs(conversation, independent);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            AccessTest.claimAreas(site, player, conversation, UUID.randomUUID(), area, BlockBox.of(separate));
            approve(site, player, conversation, large,
                    submit(site, player, area, conversation, "Codex", "stone", large));
            approve(site, player, conversation, independent,
                    submit(site, player, separate, conversation, "Codex", "stone", independent));
        });
        finish(context, world, site);
        var fixture = server.computeOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
                require(level.setBlock(pos.immutable(), Blocks.AIR.defaultBlockState(), 2),
                        "Missing approved repair target");
            }
            require(level.setBlock(separate, Blocks.AIR.defaultBlockState(), 2), "Missing independent target");
            var independentBefore = checkedRepair(site, player, independentCheck, 1);
            var first = checkedRepair(site, player, largeCheck, count);
            var abandoned = replan(site, player, first, UUID.randomUUID());
            int receipts = repairReceipts(site, player, conversation);
            stop(site, player, conversation, null);
            rejectRepair(() -> site.repairReport(player, "repair_page", first));
            require(repairReceipts(site, player, conversation) == receipts && level.getBlockState(abandoned).isAir(),
                    "Stopping an unsubmitted replan registered an action or changed the site");

            var fresh = checkedRepair(site, player, largeCheck, count);
            require(!fresh.get("ticket").equals(first.get("ticket")), "Replan stop reused the original ticket");
            var corrected = replan(site, player, fresh, kept);
            stop(site, player, conversation, kept);
            var correction = submit(site, player, corrected, conversation, "Codex", "gold_block", kept);
            approve(site, player, conversation, kept, correction);
            return new RepairStopFixture(independentBefore, corrected);
        });

        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(fixture.corrected()).is(Blocks.GOLD_BLOCK),
                    "The explicitly kept correction did not write");
            var pendingCheck = checkedRepair(site, player, largeCheck, count - 1);
            var repair = pendingCheck.deepCopy();
            repair.addProperty("review", UUID.randomUUID().toString());
            int receipts = repairReceipts(site, player, conversation);
            var selection = site.repair(player, repair);
            require(!selection.isDone(), "Repair selection was not deferred");
            site.slices.advance();
            require(!selection.isDone(), "Repair selection did not cross a page boundary");

            stop(site, player, conversation, null);
            var fresh = checkedRepair(site, player, largeCheck, count - 1);
            require(selection.isCompletedExceptionally() && !fresh.get("ticket").equals(pendingCheck.get("ticket"))
                    && repairReceipts(site, player, conversation) == receipts,
                    "A cancelled paged selection published a draft or interfered with fresh verification");
            rejectRepair(() -> site.repairReport(player, "repair_page", pendingCheck));
            var settled = verifyReadbackRetry(site, player, largeCheck, fresh, area, fixture.corrected(), count - 1);
            verifyRepairDiscards(site, player, conversation, largeCheck, settled, count - 1);
            var independentPage = site.repairReport(player, "repair_page", fixture.independent());
            require(independentPage.get("ticket").equals(fixture.independent().get("ticket"))
                    && independentPage.get("remaining").getAsInt() == 1,
                    "Stopping another repair invalidated an independent acceptance report");
            var difference = independentPage.getAsJsonArray("differences").get(0).getAsJsonObject();
            require(difference.get("at").equals(Values.point(separate))
                    && Values.required(difference, "target").equals("minecraft:stone")
                    && Values.required(difference, "actual").equals("minecraft:air"),
                    "The independent acceptance report no longer describes the actual target");
            require(Values.flag(independentPage, "stale", false) && !Values.flag(difference, "canReplan", true),
                    "A stopped conversation kept a writable report");
            var stale = fixture.independent().deepCopy();
            stale.addProperty("review", UUID.randomUUID().toString());
            rejectRepair(() -> AccessTest.await(site, site.repair(player, stale)));
            require(repairReceipts(site, player, conversation) == receipts, "A stopped ticket created an action");
            for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
                require(level.getBlockState(pos).is(pos.equals(fixture.corrected()) ? Blocks.GOLD_BLOCK : Blocks.AIR),
                        "Cancelled repair changed its target cells");
            }
            require(level.getBlockState(separate).isAir(), "Stopping another repair wrote an independent target");
            site.stop("End repair-stop test");
        });
    }

    private static void verifyRepairAdditions(ClientGameTestContext context, TestSingleplayerContext world,
            Worksite site) {
        var server = world.getServer();
        var conversation = UUID.randomUUID();
        var original = UUID.randomUUID();
        var repair = UUID.randomUUID();
        var independent = UUID.randomUUID();
        var target = new BlockPos(8, 307, 8);
        var filtered = target.east();
        var protectedCell = target.east(2);
        var area = BlockBox.of(target, protectedCell);

        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            player.level().setBlock(filtered, Blocks.GOLD_BLOCK.defaultBlockState(), 2);
            var rules = new JsonObject();
            rules.addProperty("only", "air");
            var keep = new JsonArray();
            keep.add(Values.box(BlockBox.of(protectedCell)));
            rules.add("protect", keep);
            AccessTest.claimAreas(site, player, conversation, UUID.randomUUID(), area);
            var draft = submit(site, player, area, conversation, "Codex", "stone", original, rules);
            require(draft.get("planned").getAsInt() == 1 && draft.get("excludedTotal").getAsInt() == 2,
                    "Expected a protection and a material exclusion: " + draft);
            approve(site, player, conversation, original, draft);
        });

        finish(context, world, site);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.level().setBlock(target, Blocks.AIR.defaultBlockState(), 2), "No approved target");
            var check = checkedRepair(site, player, repairArgs(conversation, original), 1);
            check.addProperty("review", repair.toString());
            var retry = AccessTest.await(site, site.repair(player, check));
            require(retry.get("planned").getAsInt() == 1, "Did not continue the original goals: " + retry);
            var addition = submit(site, player, filtered, conversation, "Codex", "glass", repair);
            int before = repairReceipts(site, player, conversation);
            rejectRepair(() -> submit(site, player, protectedCell, conversation, "Codex", "glass", repair));
            require(repairReceipts(site, player, conversation) == before,
                    "A protected position was added to the existing approval");

            String retryId = Values.required(retry, "action");
            approve(site, player, conversation, repair, Set.of(retryId, Values.required(addition, "action")));
            var amend = new JsonObject();
            amend.addProperty("op", "replace_remaining");
            amend.addProperty("conversation", conversation.toString());
            amend.addProperty("action", retryId);
            amend.addProperty("block", "gold_block");
            try {
                site.action(player, amend);
                throw new AssertionError("An approved repair could be amended without a fresh review");
            } catch (IllegalStateException denied) {
                require(denied.getMessage().contains("reviewed design"), "Unexpected amendment rejection: " + denied);
            }
        });

        finish(context, world, site);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(target).is(Blocks.STONE) && level.getBlockState(filtered).is(Blocks.GLASS)
                    && level.getBlockState(protectedCell).isAir(), "Repair lost its goal, addition, or protection");
            var checked = AccessTest.await(site, site.verify(player, repairArgs(conversation, original)));
            require(checked.get("remaining").getAsInt() == 0 && checked.get("rounds").getAsInt() == 1,
                    "The approved addition did not verify within the original cycle: " + checked);
            var fresh = submit(site, player, protectedCell, conversation, "Codex", "gold_block", independent);
            approve(site, player, conversation, independent, fresh);
        });

        finish(context, world, site);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var checked = AccessTest.await(site, site.verify(player, repairArgs(conversation, independent)));
            require(checked.get("remaining").getAsInt() == 0 && checked.get("rounds").getAsInt() == 0
                    && player.level().getBlockState(protectedCell).is(Blocks.GOLD_BLOCK),
                    "Independent approval inherited the previous cycle's protection or round: " + checked);
        });
    }

    private static void verifyReferenceWindows(ClientGameTestContext context, TestSingleplayerContext world,
            Worksite site) {
        var server = world.getServer();
        var conversation = UUID.randomUUID();
        var design = UUID.randomUUID();
        var origin = new BlockPos(8, 312, -8);
        var area = BlockBox.of(origin, origin.east(3));
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            AccessTest.claimAreas(site, player, conversation, UUID.randomUUID(), area);
        });

        var actions = new HashSet<String>();
        for (int action = 0; action < 4; action++) {
            var target = origin.east(action);
            var request = buildArgs(BlockBox.of(target), conversation, "Codex", "stone", design);
            var depends = new JsonArray();
            for (int i = action * 64; i < (action + 1) * 64; i++) {
                int x = i % 16 - 8;
                int z = i / 16 - 8;
                // Keep the target column separate even though it lies inside the reference grid.
                var reference = x == 0 && z == -1
                        ? new BlockPos(8 * 16 + 8, 309, 8)
                        : new BlockPos(x * 16 + 8, 309, z * 16 + 8);
                depends.add(Values.point(reference));
            }
            request.add("depends", depends);
            var draft = awaitWindow(context, world, site, server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                return site.submit(player, request,
                        () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), request)));
            }));
            require(draft.get("planned").getAsInt() == 1, "A legal dependency window failed to draft: " + draft);
            actions.add(Values.required(draft, "action"));
        }

        var approval = designArgs(conversation, design, actions);
        for (String operation : List.of("design_present", "design_approve")) {
            var result = awaitWindow(context, world, site, server.computeOnServer(
                    game -> site.prepareDesign(game.getPlayerList().getPlayers().getFirst(), operation, approval)));
            require(Values.flag(result, operation.equals("design_present") ? "presented" : "started", false),
                    "A legal dependency window failed approval: " + result);
        }

        finish(context, world, site);
        require(server.computeOnServer(game -> {
            for (var pos : area) {
                if (!game.overworld().getBlockState(pos).is(Blocks.STONE)) {
                    return false;
                }
            }
            return true;
        }), "The four actions did not complete before verification");
        var checked = awaitWindow(context, world, site, server.computeOnServer(
                game -> site.verify(game.getPlayerList().getPlayers().getFirst(), repairArgs(conversation, design))));
        require(checked.get("remaining").getAsInt() == 0 && !checked.has("ticket"),
                "Verification combined 257 distinct columns into one window: " + checked);
    }

    private static JsonObject awaitWindow(ClientGameTestContext context, TestSingleplayerContext world, Worksite site,
            CompletableFuture<JsonObject> request) {
        for (int i = 0; i < 1200 && !request.isDone(); i++) {
            world.getServer().runOnServer(game -> site.tick());
            context.waitTick();
        }
        require(request.isDone(), "Reference window did not finish loading");
        return request.join();
    }

    private static void verifyConnectionAcceptance(ClientGameTestContext context, TestSingleplayerContext world,
            Worksite site) {
        var server = world.getServer();
        var conversation = UUID.randomUUID();
        var design = UUID.randomUUID();
        var fence = new BlockPos(4, 310, 8);
        var other = fence.south(3);
        var args = repairArgs(conversation, design);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            AccessTest.claim(site, player, conversation, UUID.randomUUID(), fence, other);
            var rail = submit(site, player, fence, conversation, "Codex", "oak_fence", design);
            var target = submit(site, player, other, conversation, "Codex", "stone", design);
            approve(site, player, conversation, design,
                    Set.of(Values.required(rail, "action"), Values.required(target, "action")));
        });

        finish(context, world, site);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            level.setBlock(fence.east(), Blocks.STONE.defaultBlockState(), 3);
            require(level.getBlockState(fence).is(Blocks.OAK_FENCE)
                    && level.getBlockState(fence).getValue(CrossCollisionBlock.EAST),
                    "The expected east fence connection did not form");
            require(level.setBlock(other, Blocks.AIR.defaultBlockState(), 2), "No independent approved target");

            int writes = repairReceipts(site, player, conversation);
            var checked = checkedRepair(site, player, args, 2);
            var page = site.repairReport(player, "repair_page", checked);
            require(page.getAsJsonArray("differences").asList().stream().map(row -> row.getAsJsonObject())
                    .anyMatch(row -> Values.point(row, "at").equals(fence) && Values.flag(row, "canAccept", false)),
                    "A valid connection did not offer acceptance: " + page);
            var positions = new JsonArray();
            positions.add(Values.point(fence));
            checked.add("positions", positions);
            checked.addProperty("reason", "Keep the verified east connection");
            var accepted = site.repairReport(player, "repair_accept", checked);
            require(accepted.get("pendingVerification").getAsInt() == 1,
                    "Connection acceptance did not request readback: " + accepted);

            var verified = AccessTest.await(site, site.verify(player, args));
            require(verified.get("remaining").getAsInt() == 1 && verified.get("accepted").getAsInt() == 1
                    && Values.point(verified.getAsJsonArray("differences").get(0).getAsJsonObject(), "at")
                            .equals(other),
                    "Acceptance left the original connection pending or hid the real difference: " + verified);

            level.setBlock(fence.east(), Blocks.AIR.defaultBlockState(), 3);
            level.setBlock(fence.west(), Blocks.STONE.defaultBlockState(), 3);
            require(level.getBlockState(fence).getValue(CrossCollisionBlock.WEST)
                    && !level.getBlockState(fence).getValue(CrossCollisionBlock.EAST),
                    "The expected west fence connection did not form");
            var changed = AccessTest.await(site, site.verify(player, args));
            require(changed.get("remaining").getAsInt() == 2 && changed.get("accepted").getAsInt() == 0
                    && repairReceipts(site, player, conversation) == writes,
                    "A new connection inherited stale acceptance or acceptance scheduled a write: " + changed);
        });
    }

    private static JsonObject verifyReadbackRetry(Worksite site, ServerPlayer player, JsonObject originalCheck,
            JsonObject previous, BlockBox area, BlockPos corrected, int remaining) {
        var level = player.level();
        var conversation = Values.id(originalCheck, "conversation");
        int receipts = repairReceipts(site, player, conversation);
        var read = site.verify(player, originalCheck);
        site.slices.advance();
        require(!read.isDone(), "Expected a second verification window");
        int x = corrected.getX() == area.max().getX() ? area.min().getX() : area.max().getX();
        for (int y = area.min().getY(); y <= area.max().getY(); y += 16) {
            var pos = new BlockPos(x, y, area.max().getZ());
            require(level.setBlock(pos, Blocks.GOLD_BLOCK.defaultBlockState(), 2), "Could not revise witness " + pos);
        }

        try {
            AccessTest.await(site, read);
            throw new AssertionError("A multi-window check accepted stale observations");
        } catch (CompletionException failure) {
            require("repair_changed".equals(Worksite.repairErrorCode(failure.getCause())),
                    "Readback did not report a recoverable world change: " + failure.getCause());
        }

        var markers = previous.deepCopy();
        markers.addProperty("points", true);
        var stale = site.repairReport(player, "repair_page", markers);
        require(Values.flag(stale, "stale", false) && stale.get("remaining").getAsInt() == remaining,
                "Failed recheck lost the retained differences: " + stale);
        for (int y = area.min().getY(); y <= area.max().getY(); y += 16) {
            var pos = new BlockPos(x, y, area.max().getZ());
            require(level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2), "Could not restore witness " + pos);
        }
        var retry = checkedRepair(site, player, originalCheck, remaining);
        require(!retry.get("ticket").equals(previous.get("ticket"))
                && repairReceipts(site, player, conversation) == receipts,
                "The retry reused stale evidence or scheduled a write");
        return retry;
    }

    private static void verifyRepairDiscards(Worksite site, ServerPlayer player, UUID conversation,
            JsonObject originalCheck, JsonObject checked, int remaining) {
        var before = repairActions(site, player, conversation);
        require(before.get("planning").getAsInt() == 0 && site.slices.idle(),
                "Expected no queued work before starting paged selection");
        var version = UUID.randomUUID();
        var repair = checked.deepCopy();
        repair.addProperty("review", version.toString());
        var selection = site.repair(player, repair);
        require(!selection.isDone(), "Expected deferred repair selection");
        site.slices.advance();
        require(!selection.isDone(), "Expected another page after selecting the first page");

        discard(site, player, conversation, UUID.randomUUID());
        try {
            discard(site, player, UUID.randomUUID(), version);
        } catch (IllegalArgumentException | IllegalStateException denied) {
            // Rejecting a mismatched conversation is also valid, but it must not cancel the selection.
        }
        site.slices.advance();
        require(!selection.isDone(), "Discarding the wrong version or conversation interrupted selection");

        discard(site, player, conversation, version);
        var renewed = checkedRepair(site, player, originalCheck, remaining);
        require(selection.isCompletedExceptionally() && !renewed.get("ticket").equals(checked.get("ticket"))
                && repairActions(site, player, conversation).equals(before),
                "Discarding a paged selection published a receipt or left a plan behind");

        var markers = renewed.deepCopy();
        markers.addProperty("points", true);
        var firstMarkers = site.repairReport(player, "repair_page", markers);
        require(firstMarkers.has("nextOffset"), "Expected a continuation page for repair markers");
        markers.add("offset", firstMarkers.get("nextOffset"));
        var observed = site.repairReport(player, "repair_page", markers);
        var replanVersion = UUID.randomUUID();
        var pos = replan(site, player, renewed, replanVersion);
        discard(site, player, conversation, replanVersion);

        var retained = site.repairReport(player, "repair_page", markers);
        require(retained.get("remaining").getAsInt() == remaining
                && retained.getAsJsonArray("points").equals(observed.getAsJsonArray("points"))
                && retained.has("nextOffset") && retained.get("nextOffset").equals(observed.get("nextOffset"))
                && !retained.has("differences"),
                "Discarding a pending replan did not preserve its marker page");
        rejectRepair(() -> site.repairReport(player, "repair_page", renewed));
        var staleDecision = renewed.deepCopy();
        staleDecision.addProperty("review", UUID.randomUUID().toString());
        var positions = new JsonArray();
        positions.add(Values.point(pos));
        staleDecision.add("positions", positions);
        staleDecision.addProperty("reason", "Decide using the discarded ticket");
        for (var operation : Set.of("repair_replan", "repair_accept", "repair_extend")) {
            rejectRepair(() -> site.repairReport(player, operation, staleDecision));
        }
        rejectRepair(() -> AccessTest.await(site, site.repair(player, staleDecision)));
        site.repairReport(player, "repair_close", renewed);
        rejectRepair(() -> site.repairReport(player, "repair_page", markers));
        require(repairActions(site, player, conversation).equals(before) && site.slices.idle(),
                "A discarded ticket changed action history or left work queued");
    }

    private static void discard(Worksite site, ServerPlayer player, UUID conversation, UUID version) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("version", version.toString());
        AccessTest.await(site, site.prepareDesign(player, "design_discard", args));
    }

    private static JsonObject repairArgs(UUID conversation, UUID design) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("design", design.toString());
        return args;
    }

    private static JsonObject checkedRepair(Worksite site, ServerPlayer player, JsonObject args, int count) {
        var report = AccessTest.await(site, site.verify(player, args));
        require(report.has("ticket") && report.get("remaining").getAsInt() == count, report.toString());
        var checked = args.deepCopy();
        checked.add("ticket", report.get("ticket"));
        return checked;
    }

    private static BlockPos replan(Worksite site, ServerPlayer player, JsonObject args, UUID review) {
        var page = site.repairReport(player, "repair_page", args);
        var point = page.getAsJsonArray("differences").get(0).getAsJsonObject().get("at");
        var decision = args.deepCopy();
        decision.addProperty("review", review.toString());
        decision.addProperty("reason", "Replace the selected goal");
        var positions = new JsonArray();
        positions.add(point);
        decision.add("positions", positions);
        require(Values.flag(site.repairReport(player, "repair_replan", decision), "replan", false),
                "Replan decision did not establish an unsubmitted review");
        return Values.point(point, "at");
    }

    private static void stop(Worksite site, ServerPlayer player, UUID conversation, UUID keep) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("op", "stop");
        args.addProperty("stopSource", "player");
        if (keep != null) {
            args.addProperty("keepDesign", keep.toString());
        }
        site.action(player, args);
    }

    private static int repairReceipts(Worksite site, ServerPlayer player, UUID conversation) {
        return repairActions(site, player, conversation).get("total").getAsInt();
    }

    private static JsonObject repairActions(Worksite site, ServerPlayer player, UUID conversation) {
        var args = new JsonObject();
        args.addProperty("op", "list");
        args.addProperty("conversation", conversation.toString());
        return site.action(player, args);
    }

    private static void rejectRepair(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalStateException rejected) {
            return;
        } catch (CompletionException rejected) {
            if (rejected.getCause() instanceof IllegalStateException) {
                return;
            }
            throw rejected;
        }
        throw new AssertionError("An expired repair ticket remained usable");
    }

    private static void approve(Worksite site, ServerPlayer player, UUID conversation, UUID version, JsonObject draft) {
        approve(site, player, conversation, version, Set.of(Values.required(draft, "action")));
    }

    private static void approve(Worksite site, ServerPlayer player, UUID conversation, UUID version,
            Set<String> actions) {
        var args = designArgs(conversation, version, actions);
        var presentation = AccessTest.await(site, site.prepareDesign(player, "design_present", args));
        require(Values.flag(presentation, "presented", false), presentation.toString());
        var approval = AccessTest.await(site, site.prepareDesign(player, "design_approve", args));
        require(Values.flag(approval, "started", false), approval.toString());
    }

    private static JsonObject designArgs(UUID conversation, UUID version, Set<String> actions) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        args.addProperty("version", version.toString());
        args.add("actions", AtelierPackets.designActions(actions));
        return args;
    }

    private static void verifyInterruption(ClientGameTestContext context, TestSingleplayerContext world, Worksite site,
            UUID conversation, BlockPos a, BlockPos b) {
        var server = world.getServer();
        var point = mark(conversation);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            player.level().setBlock(a, Blocks.AIR.defaultBlockState(), 2);
            player.level().setBlock(b, Blocks.AIR.defaultBlockState(), 2);
            site.markRewind(player, point);
            submit(site, player, a, conversation, "Codex");
            submit(site, player, b, conversation, "Codex/worker-1");
        });
        finish(context, world, site);
        var action = server.computeOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            return AccessTest.await(site, site.rewind(player, point, true)).get("action").getAsString();
        });
        context.waitTick();
        server.runOnServer(s -> site.tick(1, Long.MAX_VALUE));
        for (int i = 0; i < 40 && !server.computeOnServer(s -> s.overworld().getBlockState(a).isAir()); i++) {
            context.waitTick();
        }

        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            require(level.getBlockState(a).isAir() && level.getBlockState(b).is(Blocks.STONE),
                    "The fixture must interrupt after exactly one verified write");
            var recovery = point.deepCopy();
            recovery.addProperty("request", UUID.randomUUID().toString());
            recovery.addProperty("compensate", action);
            try {
                TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
                site.tick();
                var interrupted = status(site, player, conversation, action);
                require("access_changed".equals(Values.text(interrupted, "reasonCode", ""))
                        && interrupted.get("changed").getAsInt() == 1 && interrupted.get("remaining").getAsInt() == 1
                        && !interrupted.has("conflict") && !Values.flag(interrupted, "compensatable", false),
                        interrupted.toString());
                try {
                    site.rewind(player, recovery, true);
                    throw new AssertionError("Permission loss still allowed compensation");
                } catch (IllegalStateException denied) {
                    require(level.getBlockState(a).isAir() && level.getBlockState(b).is(Blocks.STONE),
                            "Permission loss changed the remaining world state");
                }
            } finally {
                TestAccess.restore();
            }
            require(Values.flag(status(site, player, conversation, action), "compensatable", false),
                    "Confirmed partial rewind could not be compensated after permission returned");
            var applied = AccessTest.await(site, site.rewind(player, recovery, true));
            require(applied.get("planned").getAsInt() == 1, "Compensation replayed an unconfirmed edit");
        });
        finish(context, world, site);
        server.runOnServer(s -> require(s.overworld().getBlockState(a).is(Blocks.STONE)
                && s.overworld().getBlockState(b).is(Blocks.STONE), "Recovery failed to restore the original world"));
    }

    private static void verifyNetZeroConflict(ClientGameTestContext context, TestSingleplayerContext world,
            Worksite site,
            UUID conversation, BlockPos a, BlockPos b) {
        var server = world.getServer();
        var point = mark(conversation);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            site.markRewind(player, point);
            submit(site, player, a, conversation, "Codex", "gold_block");
        });
        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            submit(site, player, a, conversation, "Codex");
            submit(site, player, b, conversation, "Codex", "gold_block");
        });
        finish(context, world, site);
        server.runOnServer(s -> {
            var player = s.getPlayerList().getPlayers().getFirst();
            var level = player.level();
            level.setBlock(a, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(a, Blocks.STONE.defaultBlockState(), 2);
            var result = AccessTest.await(site, site.rewind(player, point, true));
            require(result.has("conflict") && result.get("conflict").getAsInt() == 1 && !result.has("action")
                    && level.getBlockState(b).is(Blocks.GOLD_BLOCK),
                    "A stale net-zero witness allowed a different part of the rewind to write: " + result);
        });
    }

    private static void verifyDraft(Worksite site, ServerPlayer player, UUID conversation, BlockPos a, BlockPos b) {
        var version = UUID.randomUUID();
        var kept = submit(site, player, a, conversation, "Codex", "gold_block", version);
        var point = mark(conversation);
        point.addProperty("version", version.toString());
        require(site.markRewind(player, point).get("draftAvailable").getAsBoolean(), "Editable draft was not marked");

        var added = submit(site, player, b, conversation, "Codex", "stone", version);
        var addedId = added.get("action").getAsString();
        var workOnly = point.deepCopy();
        workOnly.addProperty("request", UUID.randomUUID().toString());
        var keptDraft = AccessTest.await(site, site.rewind(player, workOnly, true));
        require(!keptDraft.has("error") && !keptDraft.has("conflict")
                && "complete".equals(Values.text(keptDraft, "phase", "complete"))
                && !Values.flag(keptDraft, "restoredDraft", false)
                && status(site, player, conversation, addedId).get("planned").getAsInt() == 1,
                "An apply without draft opt-in changed the current editable version");

        var check = AccessTest.await(site, site.rewind(player, point, false));
        require(check.get("draftAvailable").getAsBoolean()
                && status(site, player, conversation, addedId).get("planned").getAsInt() == 1,
                "Checking the rewind did not leave the current editable version intact");

        point.addProperty("restoreDraft", true);
        point.add("draftTicket", check.get("draftTicket"));
        var restored = AccessTest.await(site, site.rewind(player, point, true));
        require(Values.flag(restored, "restoredDraft", false)
                && status(site, player, conversation, kept.get("action").getAsString()).get("planned").getAsInt() == 1
                && status(site, player, conversation, addedId).get("planned").getAsInt() == 0
                && player.level().getBlockState(a).is(Blocks.STONE)
                && player.level().getBlockState(b).is(Blocks.GOLD_BLOCK),
                "Draft rewind did not restore just the draft");
    }

    private static JsonObject status(Worksite site, ServerPlayer player, UUID conversation, String action) {
        var query = new JsonObject();
        query.addProperty("action", action);
        query.addProperty("conversation", conversation.toString());
        return site.action(player, query);
    }

    private static JsonObject mark(UUID id) {
        var marker = new JsonObject();
        marker.addProperty("conversation", id.toString());
        marker.addProperty("marker", UUID.randomUUID().toString());
        marker.addProperty("request", UUID.randomUUID().toString());
        return marker;
    }

    private static void submit(Worksite site, ServerPlayer player, BlockPos pos, UUID conversation, String agent) {
        submit(site, player, pos, conversation, agent, "stone");
    }

    private static void submit(Worksite site, ServerPlayer player, BlockPos pos, UUID conversation, String agent,
            String block) {
        submit(site, player, pos, conversation, agent, block, null);
    }

    private static JsonObject submit(Worksite site, ServerPlayer player, BlockPos pos, UUID conversation, String agent,
            String block, UUID draft) {
        return submit(site, player, BlockBox.of(pos), conversation, agent, block, draft);
    }

    private static JsonObject submit(Worksite site, ServerPlayer player, BlockBox area, UUID conversation, String agent,
            String block, UUID draft) {
        return submit(site, player, area, conversation, agent, block, draft, null);
    }

    private static JsonObject submit(Worksite site, ServerPlayer player, BlockBox area, UUID conversation, String agent,
            String block, UUID draft, JsonObject rules) {
        var survey = Values.box(area);
        survey.addProperty("conversation", conversation.toString());
        survey.addProperty("mode", "section");
        AccessTest.await(site, site.measure(player, survey));
        var args = buildArgs(area, conversation, agent, block, draft);
        if (rules != null) {
            rules.entrySet().forEach(entry -> args.add(entry.getKey(), entry.getValue()));
        }
        var result = AccessTest.await(site, site.submit(player, args,
                () -> CompletableFuture.completedFuture(BuildPlan.request(player.level(), args))));
        require((draft == null ? "queued" : "preview").equals(Values.text(result, "phase", "")), result.toString());
        return result;
    }

    private static JsonObject buildArgs(BlockBox area, UUID conversation, String agent, String block, UUID draft) {
        var args = new JsonObject();
        args.addProperty("conversation", conversation.toString());
        var parts = new JsonArray();
        var part = Values.box(area);
        part.addProperty("block", block);
        parts.add(part);
        args.add("parts", parts);
        args.addProperty("agent", agent + "@" + conversation);
        args.addProperty("request", UUID.randomUUID().toString());
        if (draft != null) {
            args.addProperty("review", draft.toString());
        }
        return args;
    }

    private static void finish(ClientGameTestContext context, TestSingleplayerContext world, Worksite site) {
        for (int i = 0; i < 100; i++) {
            if (world.getServer().computeOnServer(s -> {
                site.tick();
                var args = new JsonObject();
                args.addProperty("op", "list");
                var list = site.action(s.getPlayerList().getPlayers().getFirst(), args).getAsJsonArray("actions");

                for (var item : list) {
                    if (Set.of("running", "queued", "stopping")
                            .contains(Values.required(item.getAsJsonObject(), "phase"))) {
                        return false;
                    }
                }

                return true;
            })) {
                return;
            }
            context.waitTick();
        }

        throw new AssertionError("Rewind did not finish");
    }

    private static void require(boolean yes, String text) {
        if (!yes) {
            throw new AssertionError(text);
        }
    }
}
