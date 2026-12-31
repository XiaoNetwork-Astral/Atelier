package me.bluefunny.atelier.test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.hooks.ServerLevelExt;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.phys.Vec3;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.Atelier;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AccessTest;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;
import me.bluefunny.atelier.test.mixin.TestDispatch;

/** Exercise the registered worksite and a single live stdio connection across actual visitor teleports. */
final class VisitPermissionTest {
    private static final BlockBox ROW = BlockBox.of(new BlockPos(0, 174, 6), new BlockPos(31, 174, 6));
    private static final BlockPos MARKER = ROW.min().south();
    private static final int INTERVAL = 30;
    private final ClientGameTestContext context;
    private final TestDedicatedServerContext server;
    private final StdioClient mcp;
    private final String lease;

    private record QueryFailure(String node, Vec3 position) {
    }

    private record Secondary(String node, Decision decision) {
    }

    private record Home(Vec3 position, float yaw, float pitch, GameType mode, GameType previous,
            Abilities.Packed abilities) {
        Home(ServerPlayer player) {
            this(player.position(), player.getYRot(), player.getXRot(), player.gameMode.getGameModeForPlayer(),
                    player.gameMode.getPreviousGameModeForPlayer(), player.getAbilities().pack());
        }

        void check(ServerPlayer player) {
            require(player.position().distanceToSqr(position) < 0.000001
                    && Math.abs(Mth.wrapDegrees(player.getYRot() - yaw)) < 0.01
                    && Math.abs(player.getXRot() - pitch) < 0.01 && player.gameMode.getGameModeForPlayer() == mode
                    && player.gameMode.getPreviousGameModeForPlayer() == previous
                    && player.getAbilities().pack().equals(abilities),
                    "Return position, view, modes or abilities changed");
        }
    }

    private VisitPermissionTest(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient mcp) {
        this.context = context;
        this.server = server;
        this.mcp = mcp;
        lease = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}").get("lease").getAsString();
    }

    static void run(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient mcp) {
        var grants = new AtomicReference<Set<String>>();
        var failure = new AtomicReference<QueryFailure>();
        var secondary = new AtomicReference<Secondary>();
        var profile = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.isCreative() && game.getPlayerList().isOp(player.getGameProfile())
                    && written(game.overworld()) == 0 && game.overworld().getBlockState(MARKER).isAir(),
                    "Expected an empty worksite and creative operator");
            return player.getGameProfile();
        });
        PermissionCheckEvent.EVENT.register((source, node) -> {
            if (!(source instanceof CommandSourceStack stack) || !(stack.getEntity() instanceof ServerPlayer player)
                    || !profile.getId().equals(player.getUUID())) {
                return TriState.DEFAULT;
            }
            var operation = secondary.get();
            if (operation != null && operation.node().equals(node)) {
                if (operation.decision() == Decision.UNAVAILABLE) {
                    throw new IllegalStateException("Secondary permission query unavailable");
                }
                return TriState.FALSE;
            }
            var allowed = grants.get();
            if (allowed == null) {
                return TriState.DEFAULT;
            }
            boolean camera = ScratchSpace.isScratch(stack.getLevel().dimension());
            var unavailable = failure.get();
            if (unavailable != null && !camera && unavailable.position().distanceToSqr(stack.getPosition()) < 0.000001
                    && (node.equals("atelier.use") || unavailable.node().equals(node)
                            && ScratchSpace.isScratch(player.level().dimension()))) {
                // Axiom disables its own provider permanently if a native query fails after returning home.
                throw new IllegalStateException("Home permission query failed");
            }
            if (!node.startsWith("axiom.")) {
                return TriState.DEFAULT;
            }
            return camera || allowed.contains(node) ? TriState.TRUE : TriState.FALSE;
        });
        var test = new VisitPermissionTest(context, server, mcp);
        try {
            var scope = HistoryProbe.scope(context);
            test.visitLedger();
            test.secondaryVisit(secondary);
            test.secondaryWrites(secondary);
            String action = test.start();
            test.cameraGrants(action);
            test.delayedHandshake(action);
            test.lateReceipt();
            test.forcedReturn(action, List.of());
            test.forcedReturn(action, List.of(Level.OVERWORLD));
            test.forcedReturn(action, List.of(Level.NETHER));
            test.forcedReturn(action, List.of(Level.OVERWORLD, Level.NETHER));
            require(HistoryProbe.scope(context).equals(scope), "Returning from the visit changed the session");
            test.revoke(action, grants, failure);
        } finally {
            server.runOnServer(game -> {
                grants.set(null);
                failure.set(null);
                secondary.set(null);
                TestAccess.restore();
                if (!game.getPlayerList().isOp(profile)) {
                    game.getPlayerList().op(profile);
                }
            });
        }
        require(ScratchTest.admin(context, "destroy", test.lease, null).get("allowed").getAsBoolean(),
                "Could not release the test lease");
        System.out
                .println("Atelier live visit: scoped grants, handshake delay, continued writes and revocation passed");
    }

    private void secondaryVisit(AtomicReference<Secondary> secondary) {
        var home = enter();
        server.runOnServer(game -> secondary.set(new Secondary("atelier.scratch.visit", Decision.UNAVAILABLE)));
        context.waitTicks(12);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.isSpectator() && ScratchSpace.temporary(player.level())
                    && WorkOrigin.level(player) == game.overworld(),
                    "Temporary visit-node outage returned the visitor or lost the origin");
            secondary.set(null);
        });
        context.waitTicks(8);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.isSpectator() && ScratchSpace.temporary(player.level()),
                    "The same visit was not retained after recovery");
            secondary.set(new Secondary("atelier.scratch.visit", Decision.DENIED));
        });
        awaitReturn(home);
        server.runOnServer(game -> secondary.set(null));
    }

    private void secondaryWrites(AtomicReference<Secondary> secondary) {
        var saved = ScratchTest.admin(context, "get", null, null);
        boolean enabled = Values.flag(saved.getAsJsonObject("limits"), "nbtEdit", false);
        var from = MARKER.south(3);
        var to = from.east(4);
        try {
            if (!enabled) {
                NbtTest.settings(context, true, true);
            }
            DesignTest.claimArea(context, mcp, from, to);
            var test = mcp.call("build", """
                    {"label":"Retain an NBT action through provider outage","options":{"pace":1,"interval":45},
                     "parts":[{"from":%s,"to":%s,"block":"barrel",
                               "nbt":{"set":[{"path":["CustomName"],"value":"'Retained Draft'"}]}}]}
                    """.formatted(Values.point(from), Values.point(to)));
            String id = Values.required(test, "action");
            DesignTest.approve(context, mcp);
            awaitNbtProgress(id, 1);
            server.runOnServer(game -> secondary.set(new Secondary("atelier.nbt.edit", Decision.UNAVAILABLE)));
            context.waitTicks(55);
            var paused = status(id);
            require("running".equals(Values.required(paused, "phase")) && paused.get("changed").getAsInt() == 1
                    && paused.get("skipped").getAsInt() == 0, paused.toString());
            server.runOnServer(game -> {
                require(game.overworld().getBlockState(from).is(Blocks.BARREL)
                        && game.overworld().getBlockState(from.east()).isAir(),
                        "Live contents were written during the permission outage");
                secondary.set(null);
            });
            awaitNbtProgress(id, 2);
            server.runOnServer(game -> secondary.set(new Secondary("atelier.nbt.edit", Decision.DENIED)));
            context.waitTicks(55);
            var stopped = status(id);
            require("stopped".equals(Values.required(stopped, "phase")) && stopped.get("changed").getAsInt() == 2,
                    stopped.toString());
            server.runOnServer(game -> secondary.set(null));
            context.waitTicks(50);
            server.runOnServer(game -> {
                var level = game.overworld();
                require(level.getBlockEntity(from) instanceof BarrelBlockEntity a
                        && a.getCustomName() != null && "Retained Draft".equals(a.getCustomName().getString())
                        && level.getBlockState(from.east()).is(Blocks.BARREL)
                        && level.getBlockState(from.east(2)).isAir()
                        && level.getBlockState(to).isAir(), "Revoked work resumed or wrote incorrect contents");
            });
            secondaryLiveTrial(secondary, from);
            DesignTest.release(context, mcp);
        } finally {
            server.runOnServer(game -> {
                secondary.set(null);
                var player = game.getPlayerList().getPlayers().getFirst();
                if (!player.isCreative()) {
                    player.setGameMode(GameType.CREATIVE);
                }
                for (int i = 0; i <= 4; i++) {
                    game.overworld().setBlock(from.east(i), Blocks.AIR.defaultBlockState(), 2);
                }
            });
            if (!enabled) {
                NbtTest.settings(context, false, false);
            }
        }
    }

    private void secondaryLiveTrial(AtomicReference<Secondary> secondary, BlockPos at) {
        server.runOnServer(game -> game.getPlayerList().getPlayers().getFirst().setGameMode(GameType.SURVIVAL));
        var trial = startLiveTrial(at);
        var running = runningValidation();
        server.runOnServer(game -> {
            game.getPlayerList().getPlayers().getFirst().setGameMode(GameType.SPECTATOR);
            secondary.set(new Secondary("atelier.structure.contents", Decision.UNAVAILABLE));
        });
        context.waitTicks(14);
        var paused = ScratchTest.admin(context, "list", null, null).getAsJsonArray("validations");
        require(!trial.isDone() && paused.size() == 1
                && running.equals(Values.required(paused.get(0).getAsJsonObject(), "id")),
                "Contents permission outage retired the live-source trial: " + paused);
        server.runOnServer(game -> secondary.set(null));
        context.waitFor(c -> trial.isDone(), 400);
        var resumed = trial.join();
        require(Values.flag(resumed, "accepted", false) && resumed.get("reloadedAfterTicks").getAsInt() == 150,
                resumed.toString());
        var denied = startLiveTrial(at);
        runningValidation();
        server.runOnServer(game -> secondary.set(new Secondary("atelier.structure.contents", Decision.DENIED)));
        context.waitFor(c -> denied.isDone(), 120);
        var revoked = denied.join();
        require(revoked.has("error") && !revoked.has("reloaded") && !revoked.has("accepted"), revoked.toString());
        server.runOnServer(game -> {
            secondary.set(null);
            game.getPlayerList().getPlayers().getFirst().setGameMode(GameType.CREATIVE);
        });
    }

    private CompletableFuture<JsonObject> startLiveTrial(BlockPos at) {
        var request = JsonParser.parseString("""
                {"op":"simulate","at":%s,"ticks":150,
                 "nbt":{"set":[{"path":["CustomName"],"value":"'Live trial'"}]}}
                """.formatted(Values.point(at))).getAsJsonObject();
        request.addProperty("conversation", HistoryProbe.scope(context));
        return context.computeOnClient(c -> AtelierClient.session().link().call("atelier_nbt", request));
    }

    private String runningValidation() {
        for (int i = 0; i < 100; i++) {
            var validations = ScratchTest.admin(context, "list", null, null).getAsJsonArray("validations");
            if (validations.size() == 1) {
                var request = validations.get(0).getAsJsonObject();
                if ("running".equals(Values.required(request, "state"))) {
                    return Values.required(request, "id");
                }
            }
            context.waitTick();
        }
        throw new AssertionError("No running live-source validation");
    }

    private void awaitNbtProgress(String id, int changed) {
        for (int i = 0; i < 120; i++) {
            var current = status(id);
            require(!"stopped".equals(Values.required(current, "phase")) && current.get("skipped").getAsInt() == 0,
                    current.toString());
            int written = current.get("changed").getAsInt();
            if (written >= changed && current.get("unconfirmed").getAsInt() == 0) {
                require(written == changed, "Expected to catch construction between batches: " + current);
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("No NBT construction progress on " + id);
    }

    private String start() {
        DesignTest.claimArea(context, mcp, ROW.min(), ROW.max().south());
        var part = Values.box(ROW);
        part.addProperty("block", "sea_lantern");
        var draft = mcp.call("build", """
                {"label":"Visit during construction","options":{"pace":1,"interval":%d},"parts":[%s]}
                """.formatted(INTERVAL, part));
        String action = draft.get("action").getAsString();
        DesignTest.approve(context, mcp);
        progress(action);
        return action;
    }

    private void cameraGrants(String action) {
        server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                AxiomPermission.PLAYER_TELEPORT));
        var home = enter();
        context.waitFor(c -> TestDispatch.atelier$credits() > 1, 60);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            TestAccess.deny(player, AxiomPermission.BUILD_SECTION);
            require(AxiomServer.hasPermission(player, AxiomPermission.USE)
                    && AxiomServer.hasPermission(player, AxiomPermission.PLAYER_TELEPORT)
                    && !AxiomServer.hasPermission(player, AxiomPermission.BUILD_SECTION), "Unexpected camera grants");
            require(WorkOrigin.level(player) == game.overworld() && NativeBatch.canBuild(player)
                    && !WorkOrigin.hasPermission(player, AxiomPermission.PLAYER_TELEPORT), "Camera grant leaked");
        });
        int away = progress(action);
        remoteSurvey();
        var survey = mcp.call("survey", """
                {"from":[0,174,6],"to":[31,174,6],"mode":"match","block":"sea_lantern","options":{"source":"world"}}
                """);
        require(survey.get("matched").getAsInt() >= away, survey.toString());
        var extra = mcp.call("build", """
                {"label":"Submitted while visiting","parts":[{"from":[0,174,7],"block":"gold_block"}]}
                """);
        DesignTest.approve(context, mcp);
        String marker = extra.get("action").getAsString();
        var receipt = status(marker);
        for (int i = 0; i < 80 && !receipt.get("phase").getAsString().equals("complete"); i++) {
            context.waitTick();
            receipt = status(marker);
        }
        require(receipt.get("phase").getAsString().equals("complete") && receipt.get("changed").getAsInt() == 1
                && receipt.get("skipped").getAsInt() == 0 && receipt.get("unconfirmed").getAsInt() == 0,
                receipt.toString());
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.isSpectator() && game.overworld().getBlockState(MARKER).is(Blocks.GOLD_BLOCK),
                    "New construction missed the original world");
            var camera = player.level().getChunkSource().getChunkNow(0, 0);
            require(camera == null || camera.getBlockState(MARKER).isAir(), "A write reached the camera world");
        });
        back(home);
        progress(action);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(NativeBatch.canBuild(player) && !WorkOrigin.hasPermission(player, AxiomPermission.PLAYER_TELEPORT),
                    "An active USE flag prematurely ended the return guard");
            TestAccess.restore();
        });
        context.waitTicks(3);
    }

    private void remoteSurvey() {
        var cold = new BlockPos(3072, 176, -3072);
        var pending = server.computeOnServer(game -> remoteSurvey(game.getPlayerList().getPlayers().getFirst(),
                game.overworld(), cold));
        for (int i = 0; i < 240 && !pending.isDone(); i++) {
            context.waitTick();
        }
        require(pending.isDone() && pending.join(), "A queued visitor survey missed the original world");
    }

    private static CompletableFuture<Boolean> remoteSurvey(ServerPlayer player, ServerLevel home, BlockPos cold) {
        require(home.getChunkSource().getChunkNow(cold.getX() >> 4, cold.getZ() >> 4) == null,
                "The remote survey needs an unloaded home chunk");
        return WorldSurvey.read(player, BlockBox.of(cold), true).thenApply(view -> {
            var chunk = view.chunk(cold);
            return chunk != null && chunk.getLevel() == home && player.isSpectator()
                    && ScratchSpace.temporary(player.level()) && view.state(cold) == chunk.getBlockState(cold);
        });
    }

    private void visitLedger() {
        var ledger = server.computeOnServer(game -> {
            var account = new VisitLedger(game.getPlayerList().getPlayers().getFirst());
            account.arm(true);
            return account;
        });
        try {
            var home = enter();
            ledger.checkCrossed();
            var surveyed = server.computeOnServer(game -> {
                TestAccess.deny(game.getPlayerList().getPlayers().getFirst(), AxiomPermission.USE);
                return ledger.requestSurvey();
            });
            context.waitFor(c -> surveyed.isDone(), 240);
            surveyed.join();
            int activations = server.computeOnServer(game -> {
                TestAccess.restore();
                ledger.arm(false);
                return TestAccess.activations(game.getPlayerList().getPlayers().getFirst());
            });
            back(home);
            ledger.checkCrossed();
            awaitActivation(activations);
            server.runOnServer(game -> ledger.checkLimiter());
        } finally {
            server.runOnServer(game -> ledger.close());
        }
    }

    private static final class VisitLedger {
        private static final int MAX_SENDS = 1024;
        private static final int CREDITS_PER_SEND = 20;
        private static final int CAPACITY = MAX_SENDS * CREDITS_PER_SEND;
        private static final int REFILL = 1024;
        private static final BlockPos COLD = new BlockPos(4096, 176, -4096);
        private static final ResourceLocation BEFORE = ResourceLocation.fromNamespaceAndPath("atelier",
                "visit_ledger_before");

        private ServerPlayer player;
        private final Object limiter;
        private CompletableFuture<Void> crossing;
        private boolean entering;
        private int before;
        private CompletableFuture<Void> surveyed;
        private CompletableFuture<Boolean> survey;
        private int partial;
        private boolean sawPending;

        VisitLedger(ServerPlayer player) {
            this.player = player;
            limiter = AxiomServer.getBlockEntityDecompressionLimiter(player);
            var change = ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD;
            // Bracket Axiom's default-phase dimension change listener without allowing a refill tick.
            change.addPhaseOrdering(BEFORE, Event.DEFAULT_PHASE);
            change.register(BEFORE, (actor, from, to) -> {
                if (boundary(actor, from, to)) {
                    before = TestAccess.credits(actor);
                }
            });
            change.register((actor, from, to) -> {
                if (boundary(actor, from, to)) {
                    try {
                        checkPartial(before);
                        require(TestAccess.credits(actor) == before,
                                "Dispatch balance changed on " + (entering ? "entry" : "return"));
                        checkLimiter();
                        crossing.complete(null);
                    } catch (AssertionError failure) {
                        crossing.completeExceptionally(failure);
                    }
                }
            });
            var start = ServerTickEvents.START_WORLD_TICK;
            // The server tick has accounted for the player; the home level has not processed its queue yet.
            start.addPhaseOrdering(BEFORE, Event.DEFAULT_PHASE);
            start.register(BEFORE, this::checkSurvey);
            ServerTickEvents.END_SERVER_TICK.register(this::endTick);
        }

        void arm(boolean entering) {
            require(ScratchSpace.temporary(player.level()) != entering, "Wrong side of the visit boundary");
            this.entering = entering;
            debit();
            crossing = new CompletableFuture<>();
        }

        void checkCrossed() {
            require(crossing.isDone(), "Did not observe the expected visit boundary");
            crossing.join();
        }

        private boolean boundary(ServerPlayer actor, ServerLevel from, ServerLevel to) {
            if (actor != player || crossing == null || crossing.isDone()) {
                return false;
            }
            var home = from.getServer().overworld();
            return entering ? from == home && ScratchSpace.temporary(to) : ScratchSpace.temporary(from) && to == home;
        }

        private void debit() {
            int balance = TestAccess.credits(player);
            int sends = Math.max(1, balance / CREDITS_PER_SEND - 80);
            require(AxiomServer.consumeDispatchSends(player, sends, MAX_SENDS), "Could not debit native dispatch");
            int remaining = TestAccess.credits(player);
            checkPartial(remaining);
            require(remaining < balance, "Native dispatch was not debited");
            checkLimiter();
        }

        private static void checkPartial(int balance) {
            require(balance > 0 && balance < CAPACITY, "Expected a partial dispatch balance: " + balance);
        }

        private void checkLimiter() {
            require(limiter != null && AxiomServer.getBlockEntityDecompressionLimiter(player) == limiter,
                    "The visitor lost its native decompression limiter");
        }

        CompletableFuture<Void> requestSurvey() {
            surveyed = new CompletableFuture<>();
            return surveyed;
        }

        private void endTick(MinecraftServer game) {
            if (player == null || game != player.level().getServer()) {
                return;
            }
            if (crossing != null && !crossing.isDone() && TestAccess.credits(player) >= CAPACITY - REFILL) {
                // Keep headroom if the live packet has not arrived before the bucket nearly refills.
                try {
                    debit();
                } catch (AssertionError failure) {
                    crossing.completeExceptionally(failure);
                }
            }
            if (surveyed == null || surveyed.isDone() || survey != null || AxiomServer.canUseAxiom(player)
                    || pending(player.level())) {
                return;
            }
            try {
                var home = game.overworld();
                require(player.isSpectator() && ScratchSpace.temporary(player.level())
                        && WorkOrigin.level(player) == home && WorldSurvey.canRead(player),
                        "Camera denial removed original-world read access");
                debit();
                partial = TestAccess.credits(player);
                survey = remoteSurvey(player, home, COLD);
                require(!survey.isDone() && pending(home), "The cold read did not enter the original native queue");
            } catch (RuntimeException | AssertionError failure) {
                surveyed.completeExceptionally(failure);
            }
        }

        private void checkSurvey(ServerLevel home) {
            if (player == null || surveyed == null || surveyed.isDone() || survey == null
                    || home != player.level().getServer().overworld()) {
                return;
            }
            try {
                require(player.isSpectator() && player.level() != home && !AxiomServer.canUseAxiom(player)
                        && !pending(player.level()), "Expected only the inactive visitor's original queue to be busy");
                checkLimiter();
                int credits = TestAccess.credits(player);
                if (pending(home)) {
                    require(credits == partial, "Dispatch refilled during an original-world load: " + credits);
                    sawPending |= !survey.isDone();
                } else {
                    require(sawPending && survey.isDone() && survey.join(),
                            "The visitor did not finish a queued read in the original world");
                    require(credits > partial && credits <= partial + REFILL,
                            "Dispatch did not resume with one normal refill: " + credits + " after " + partial);
                    surveyed.complete(null);
                }
            } catch (RuntimeException | AssertionError failure) {
                surveyed.completeExceptionally(failure);
            }
        }

        private boolean pending(ServerLevel level) {
            return ((ServerLevelExt) level).axiom$getChunkLoadProvider().hasPendingTasks(player.getUUID());
        }

        void close() {
            player = null;
        }
    }

    private void lateReceipt() {
        var home = enter();
        // TestPeerLinkMixin drops the submission reply and holds the real lookup reply until return.
        var draft = mcp.call("build", """
                {"label":"%s","parts":[{"from":[1,174,7],"block":"iron_block"}]}
                """.formatted(HistoryProbe.VISIT_LABEL));
        awaitReturn(home);
        String id = Values.required(draft, "action");
        require("preview".equals(Values.text(draft, "phase", "")), "Lost the recovered draft: " + draft);
        DesignTest.approve(context, mcp);
        for (int i = 0; i < 80; i++) {
            var result = status(id);
            if ("complete".equals(Values.text(result, "phase", ""))) {
                require(result.get("changed").getAsInt() == 1 && server
                        .computeOnServer(game -> game.overworld().getBlockState(MARKER.east()).is(Blocks.IRON_BLOCK)),
                        "Recovered receipt did not identify the original write: " + result);
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("Timed out waiting for the recovered visit draft");
    }

    private void forcedReturn(String action, List<ResourceKey<Level>> destinations) {
        var home = enter();
        var changed = new CompletableFuture<Boolean>();
        // Run after the server's permission poll but before the native queue and lease maintenance.
        server.runOnServer(game -> ServerTickEvents.START_WORLD_TICK.register(level -> {
            if (changed.isDone() || level.dimension() != Level.OVERWORLD) {
                return;
            }
            var player = level.getServer().getPlayerList().getPlayers().getFirst();
            var point = home.position();
            boolean success = !destinations.isEmpty() || player.setGameMode(GameType.SURVIVAL);
            for (var destination : destinations) {
                success &= player.teleportTo(level.getServer().getLevel(destination), point.x + 1, point.y, point.z,
                        Set.of(), 35, 15, false);
            }
            changed.complete(success && !Atelier.canUse(player));
        }));
        context.waitFor(c -> changed.isDone(), 80);
        require(changed.join(), "Forced departure failed or exposed work access before return");
        awaitReturn(home);
        progress(action);
        var trial = mcp.call("scratch", "{\"op\":\"read\",\"lease\":\"" + lease + "\"}");
        require("ready".equals(trial.get("state").getAsString()), "Prematurely frozen trial: " + trial);
    }

    private void delayedHandshake(String action) {
        var home = enter();
        var accounted = new CompletableFuture<Boolean>();
        int count = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var limiter = AxiomServer.getBlockEntityDecompressionLimiter(player);
            // Observe the very next server tick, independently of the client's frame rate.
            int tick = game.getTickCount();
            require(AxiomServer.consumeDispatchSends(player, 0, 80), "Could not establish dispatch balance");
            int balance = TestAccess.credits(player);
            TestAccess.deny(player, AxiomPermission.USE);
            ServerTickEvents.START_WORLD_TICK.register(level -> {
                if (!accounted.isDone() && level == game.overworld() && game.getTickCount() > tick
                        && !AxiomServer.canUseAxiom(player)) {
                    int current = TestAccess.credits(player);
                    accounted.complete(current > balance && current <= balance + 1024
                            && AxiomServer.getBlockEntityDecompressionLimiter(player) == limiter);
                }
            });
            return TestAccess.activations(player);
        });
        context.waitFor(c -> accounted.isDone(), 80);
        require(accounted.join(), "Camera denial reset or froze the native accounting buckets");
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            TestAccess.delayHandshake(player);
            require(AxiomServer.hasPermission(player, AxiomPermission.USE) && !AxiomServer.canUseAxiom(player)
                    && NativeBatch.canBuild(player), "A delayed reactivation invalidated home access");
        });
        progress(action);
        back(home);
        progress(action);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(TestAccess.activations(player) == count && !AxiomServer.canUseAxiom(player)
                    && !AxiomServer.canUseAxiom(player, AxiomPermission.USE), "Activation escaped the delay");
            TestAccess.restore();
        });
        awaitActivation(count);
        context.waitFor(c -> TestDispatch.atelier$credits() > 1, 60);
    }

    private void awaitActivation(int previous) {
        for (int i = 0; i < 120; i++) {
            if (server.computeOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                return TestAccess.activations(player) > previous && AxiomServer.canUseAxiom(player, AxiomPermission.USE)
                        && Atelier.canUse(player) && WorldSurvey.canRead(player);
            })) {
                return;
            }
            context.waitTick();
        }
        throw new AssertionError(server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            return "Expected a fresh home activation after " + previous + ", actual=" + TestAccess.activations(player)
                    + ", native=" + AxiomServer.canUseAxiom(player, AxiomPermission.USE)
                    + ", use=" + Atelier.useDecision(player) + ", read=" + WorldSurvey.canRead(player);
        }));
    }

    private Home enter() {
        var home = server.computeOnServer(game -> new Home(game.getPlayerList().getPlayers().getFirst()));
        var request = new JsonObject();
        request.addProperty("op", "visitDraft");
        request.addProperty("lease", lease);
        context.runOnClient(c -> AtelierClient.scratch(request));
        context.waitFor(c -> c.level != null && c.player != null && AtelierClient.session().connected()
                && ScratchSpace.isScratch(c.level.dimension()) && c.player.isSpectator(), 180);
        context.waitTicks(3);
        return home;
    }

    private void back(Home home) {
        var request = new JsonObject();
        request.addProperty("op", "back");
        context.runOnClient(c -> AtelierClient.scratch(request));
        awaitReturn(home);
    }

    private void awaitReturn(Home home) {
        context.waitFor(c -> c.level != null && c.player != null && !ScratchSpace.isScratch(c.level.dimension())
                && c.player.isCreative() && AtelierClient.workLevel() == c.level, 180);
        context.waitTicks(3);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.level() == game.overworld(), "Visitor returned to the wrong world");
            home.check(player);
        });
    }

    private static int written(ServerLevel level) {
        int count = 0;
        for (var pos : ROW) {
            var state = level.getBlockState(pos);
            require(state.isAir() || state.is(Blocks.SEA_LANTERN), "Unexpected row material at " + pos);
            if (state.is(Blocks.SEA_LANTERN)) {
                count++;
            }
        }
        return count;
    }

    private JsonObject status(String id) {
        return mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
    }

    private int progress(String action) {
        int before = server.computeOnServer(game -> written(game.overworld()));
        for (int i = 0; i < INTERVAL * 3; i++) {
            var status = status(action);
            int changed = status.get("changed").getAsInt();
            var phase = status.get("phase").getAsString();
            require((phase.equals("running") || phase.equals("queued")) && status.get("skipped").getAsInt() == 0,
                    status.toString());
            if (changed > before && status.get("unconfirmed").getAsInt() == 0) {
                require(server.computeOnServer(game -> written(game.overworld())) >= changed, status.toString());
                return changed;
            }
            context.waitTick();
        }
        throw new AssertionError("No confirmed construction progress across the visit");
    }

    private void permissionOutage(String action, Home home, String use, AtomicReference<QueryFailure> failure) {
        var scope = HistoryProbe.scope(context);
        int pausedAt = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            failure.set(new QueryFailure(use, home.position()));
            require(WorkOrigin.axiomDecision(player, AxiomPermission.USE) == Decision.UNAVAILABLE
                    && !NativeBatch.canBuild(player), "An unavailable home provider permitted a live write");
            return written(game.overworld());
        });
        awaitReturn(home);
        context.waitFor(c -> !AtelierClient.session().usageAllowed(), 100);
        var denied = mcp.raw("action", "{\"op\":\"status\",\"action\":\"" + action + "\"}");
        var error = StdioClient.read(denied, 0);
        require(denied.get("isError").getAsBoolean() && "access_pending".equals(Values.required(error, "code"))
                && !error.has("changed"), "Outage disclosed action progress: " + denied);
        context.waitTicks(INTERVAL + 5);
        server.runOnServer(game -> {
            require(written(game.overworld()) == pausedAt, "Construction advanced during a home permission outage");
            failure.set(null);
        });
        context.waitFor(c -> AtelierClient.session().ready() && AtelierClient.session().link().idle(), 100);
        require(HistoryProbe.scope(context).equals(scope), "A temporary query failure changed the session");
        require(progress(action) > pausedAt, "Restoring the provider did not resume the existing action");
    }

    private void revoke(String action, AtomicReference<Set<String>> grants, AtomicReference<QueryFailure> failure) {
        String use = AxiomPermission.USE.getPermissionNode();
        String read = AxiomPermission.CHUNK_REQUEST.getPermissionNode();
        String build = AxiomPermission.BUILD_SECTION.getPermissionNode();
        var all = Set.of(use, read, build);
        context.waitTicks(3);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            grants.set(all);
            game.getPlayerList().deop(player.getGameProfile());
            TestAccess.retainCameraGrants(player);
            require(player.getPermissionLevel() < 2
                    && AxiomServer.hasPermission(player, AxiomPermission.PLAYER_TELEPORT),
                    "Expected an obsolete teleport grant at entry");
            require(AtelierPermission.NBT_CONFIGURE.decision(player) == Decision.DENIED,
                    "Unprivileged visitor acquired Atelier administration");
        });
        var home = enter();
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(NativeBatch.canBuild(player), "Lost live home grants");
            grants.set(Set.of(use, read, build, AxiomPermission.PLAYER_TELEPORT.getPermissionNode()));
            require(!WorkOrigin.hasPermission(player, AxiomPermission.PLAYER_TELEPORT),
                    "A stale entry grant expanded after the visit began");
            grants.set(all);
        });
        progress(action);
        permissionOutage(action, home, use, failure);
        var returned = enter();
        int stoppedAt = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            grants.set(Set.of(use, read));
            require(WorldSurvey.canRead(player) && !NativeBatch.canBuild(player), "Revoked home BUILD was retained");
            return written(game.overworld());
        });
        context.waitTicks(INTERVAL + 5);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(player.isSpectator() && player.setGameMode(GameType.SURVIVAL), "Could not force departure");
            require(!Atelier.canUse(player), "Non-spectator in a scratch level retained work access");
        });
        awaitReturn(returned);
        var status = status(action);
        require(status.get("phase").getAsString().equals("stopped") && status.get("changed").getAsInt() == stoppedAt
                && server.computeOnServer(game -> written(game.overworld())) == stoppedAt, status.toString());
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(AxiomServer.hasPermission(player, AxiomPermission.BUILD_SECTION) && !NativeBatch.canBuild(player),
                    "Stale camera cache restored revoked home BUILD");
        });
        var lastHome = enter();
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(AxiomServer.consumeDispatchSends(player, 0, 240), "Could not set a partial visit balance");
            grants.set(Set.of());
            require(!Atelier.canUse(player), "Home USE revocation missed");
            grants.set(all);
            require(!Atelier.canUse(player), "A same-tick grant revived a revoked visit");
            require(player.setGameMode(GameType.SURVIVAL), "Could not interrupt the last visit");
            AccessTest.leaveBeforePoll(player);
            require(player.level() == game.overworld(), "Forced departure did not restore the home level");
            int previous = TestAccess.activations(player);
            AxiomServer.onAxiomActive(game, player);
            require(TestAccess.activations(player) == previous + 1 && !Atelier.canUse(player),
                    "An early activation bypassed the pending stop and access-generation change");
            grants.set(Set.of());
        });
        awaitReturn(lastHome);
        context.waitFor(c -> TestDispatch.atelier$credits() == 1024, 60);
        context.waitFor(c -> !AtelierClient.session().connected(), 100);
        int activations = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(AxiomServer.hasPermission(player, AxiomPermission.USE) && !Atelier.canUse(player),
                    "Stale camera cache restored revoked USE");
            grants.set(all);
            require(!Atelier.canUse(player), "Restoring nodes revived revoked access without a handshake");
            var point = player.position();
            require(player.teleportTo(game.getLevel(Level.NETHER), 0, 110, 0, Set.of(), 0, 0, false)
                    && !Atelier.canUse(player) && !WorldSurvey.canRead(player), "Dimension change revived revoked USE");
            require(player.teleportTo(game.overworld(), point.x, point.y, point.z, Set.of(), 0, 0, false)
                    && !Atelier.canUse(player), "Returning to the original dimension revived revoked USE");
            TestAccess.restore();
            return TestAccess.activations(player);
        });
        awaitActivation(activations);
        server.runOnServer(game -> require(written(game.overworld()) == stoppedAt,
                "A new grant resumed a stopped action"));
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
