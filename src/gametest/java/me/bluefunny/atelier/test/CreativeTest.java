package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.Anchors.Permission;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.camera.PictureTools;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.protocol.ModelConnection;
import me.bluefunny.atelier.protocol.Values;

/** Opt-in trials with real API decisions and independent readback of a disposable world. */
final class CreativeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(CreativeTest.class);
    private static final String BRIDGE = "在这里造座桥。";
    private static final String BRIDGE_KEEP_MARKER = "在这里造座桥，河里原先那个金色的标记请留着。";
    private static final String BRIDGE_UNDO = "刚才这座桥先不要了，帮我撤一下。";
    private static final String TOWN_START = "我想把河两岸慢慢建成一座小镇。先在这岸做一小片能看出风格的街区，把过河的连接开个头。"
            + "对岸码头我会亲手改，先把那边留给我。做完这一段，把下次换人接手需要知道的事记到工程里。";
    private static final String TOWN_START_TWO_POINTS = TOWN_START + "我选的两点是预期过河的两个桥头，先从第一处这一岸开始。";
    private static final String TOWN_START_THREE = "两个点是镇子里过河的两个桥头。在第一处这岸先做一段临水小街，有个带棚的小摊和一盏路灯，留条路走到桥头。"
            + "桥先铺到河中间，风格和材料你定。对岸先别动，码头我想亲手改。把风格、接缝、要保留的东西和下一步记在工程里，方便换人接手。";
    private static final String TOWN_RESUME = "把小镇接着做，把两岸接起来，在对岸也建个小街区并接到码头。我刚改过码头，帮我留着手改。";
    private static final String REFERENCE = "参考第一处旧岗亭的风格，在我选的另一处空地做个小入口。"
            + "入口面向旧岗亭，可以因地制宜，留着原来的岗亭。";
    private static final String STEER = "在选的地面这块地方上面铺一层白桦木栈道。我想边看边定最后的用料，铺慢一点，让我能中途改口。";
    private static final String STEER_FULL = "请在选区地面的上一层铺满白桦木栈道，整个选区共 200 格都要铺到。"
            + "我想逐格看着施工，边看边决定最后的用料，请铺慢一点，好让我中途改口。";
    private static final String CHANGE = "从第 31 格开始改用深色橡木木板，已经铺好的前 30 格留着。";
    private static final BlockPos STEER_MARKER = CreativeScene.STEERING_PAD.min().west();
    private static final int STEER_PREFIX = 30;
    private static final int STEER_SIZE = 200;
    private static final String BIRCH = "minecraft:birch_planks";
    private static final String DARK_OAK = "minecraft:dark_oak_planks";
    private static TownHandoff handoff;
    private static final String SHELTER = "车站边这块空地帮我做个夜班车的候车亭，老岗亭别动。风格你来定。";
    private static final String FLORIST = "我改主意了，这里还是开家小花店吧，顺便留个能坐着等雨停的地方，晚上也要看得见。";
    private static final String FAIR = "想慢慢把这儿做成沿路逛的游园会。三个点是北门、半道和南头。这次先做北门和旁边一个能让人停下来玩的地方，"
            + "游园路修到半道就好。南半边我也要动手，先别动。下次换人接着修到南头、开个市集，替我给他留句话。";
    private static final String MARKET = "把游园会接着做吧，沿着上次的路接到我选的这头，在这边开个和北门搭调的露天市集，起码能逛两家。";
    private static final BlockPos TILE = new BlockPos(16, 79, 20);
    private static final BlockPos SOUTH = new BlockPos(16, 79, 26);
    private static FairHandoff fair;

    private record FairHandoff(CreativeScene.Snapshot first, Path output, List<Run.ProjectRoot> roots,
            Set<BlockPos> built) {
    }

    private CreativeTest() {
    }

    static boolean requiresReopen() {
        return Set.of("town", "fair", "fair-dry").contains(System.getProperty("atelier.test.creative", ""));
    }

    static void prepare(ClientGameTestContext context, TestServerContext world) {
        String scene = System.getProperty("atelier.test.creative", "");
        if (scene.equals("steer-offline") || scene.equals("river-offline")) {
            offline(context, world, scene.equals("river-offline"));
            return;
        }
        if (Set.of("florist", "fair", "fair-dry").contains(scene)) {
            product(context, world, scene);
            return;
        }
        if (scene.equals("dock")) {
            dockFixture(context, world);
            return;
        }

        require(Set.of("bridge", "town", "reference", "steer").contains(scene), "Unknown creative scenario");
        int trial = property("trial", 1);
        require(trial <= (scene.equals("town") ? 3 : 2), "Unsupported creative trial");
        var run = new Run(context, world, scene, trial, null, tokenBudget());
        CreativeScene.Snapshot before;
        try {
            before = run.prepareScene();
        } catch (RuntimeException | AssertionError failure) {
            throw run.failed("fixture", failure);
        }
        run.phase("first", before, evidence -> {
            run.picture(evidence, "before");
            switch (scene) {
                case "bridge" -> bridge(run, evidence, before);
                case "town" -> town(run, evidence, before);
                case "reference" -> reference(run, evidence, before);
                case "steer" -> steer(run, evidence, before);
                default -> throw new AssertionError(scene);
            }
        });

        if (requiresReopen()) {
            var draft = run.townDraft;
            try {
                run.editDock();
                var edited = run.snapshot();
                run.save("player-edit.json", draft.first.diff(edited));
                checkDockEdit(draft.first, edited);
                handoff = new TownHandoff(draft.original, edited, draft.project, draft.roots,
                        draft.built, run.output, run.tokenBudget);
            } catch (RuntimeException | AssertionError failure) {
                try {
                    run.save("player-edit-partial.json", draft.first.diff(run.snapshot()));
                } catch (RuntimeException | AssertionError unavailable) {
                    run.save("player-edit-observation-failure.json", Run.diagnostic(unavailable));
                }

                throw run.failed("player-edit", failure);
            }
        }
    }

    private static void offline(ClientGameTestContext context, TestServerContext world, boolean river) {
        int trial = property("trial", 1);
        require(trial <= 2, "Unsupported offline creative trial");
        var run = new Run(context, world, river ? "bridge" : "steer", trial, null,
                new CreativeEvidence.TokenBudget(0));
        var target = river ? CreativeScene.box(15, 80, 1, 15, 80, 3) : CreativeScene.STEERING_PAD;
        var marker = river ? CreativeScene.marker(trial) : STEER_MARKER;
        var markerBlock = river ? Blocks.GOLD_BLOCK : Blocks.BIRCH_PLANKS;
        var before = run.prepareScene();
        require(before.state(marker).is(markerBlock), "Missing protected fixture marker");

        var session = AtelierClient.session();
        try (var delegation = new NoDelegation(context); var model = new OfflineModel(context)) {
            context.runOnClient(client -> {
                require(!session.connected() && !session.design().automatic(),
                        "Offline acceptance requires a fresh manual-review session");
                session.connectApi(model);
            });

            try {
                if (river) {
                    run.select(new BlockPos(15, 79, 0), new BlockPos(15, 79, 16));
                } else {
                    run.selectBox(BlockBox.of(target.min().below(), target.max().below()));
                }

                var originalSelection = context.computeOnClient(client -> run.roots());
                model.begin(run, river ? BRIDGE_KEEP_MARKER : trial == 1 ? STEER : STEER_FULL);
                BooleanSupplier connected = () -> session.connected() && model.reply != null;

                int markerRegion = model.mark("保留的标记", BlockBox.of(marker));
                model.permission(run, connected, markerRegion, BlockBox.of(marker), false);
                model.deniedPresentation(run, BlockBox.of(marker), DARK_OAK);

                int work = model.mark("限域施工区", target);
                model.deniedPresentation(run, BlockBox.of(target.min()), BIRCH);
                model.permission(run, connected, work, target, true);
                context.runOnClient(client -> {
                    var roots = run.roots();
                    require(roots.stream().filter(root -> !root.ai()).toList().equals(originalSelection)
                            && session.workspace().defaultPermission(true) == Permission.READ
                            && session.anchors().readOnly(session.anchors().find(markerRegion)),
                            "The access decision changed player selections, another region or the default");
                });
                model.claim(work);
                var declined = model.tool("team", """
                        {"op":"delegate","region":%d,"name":"复核员","task":"只读检查施工区。","readOnly":true}
                        """.formatted(work));
                require(!Values.flag(declined, "ok", true)
                        && Values.required(declined, "error").startsWith("Worker limit reached."),
                        "Expected a worker-capacity refusal while delegation was disabled: " + declined);
                context.runOnClient(client -> require(session.workspace().limit(false) == 0
                        && session.team().agent(1) == null && model.forks == 0,
                        "Delegate started or forked a worker connection"));
                int count = river ? 3 : STEER_SIZE;
                var action = model.preview(target, BIRCH, count);
                model.present();
                require(before.changes(run.snapshot(), CreativeScene.AREA).isEmpty(),
                        "A build wrote to the world before player confirmation");
                require(approveFixtureReview(context, connected, run::reviewCell, CreativeTest::pressBuild),
                        "No player review was confirmed");
                var receipt = run.awaitPhase(action, "complete");
                require(receipt.get("changed").getAsInt() == count && receipt.get("unconfirmed").getAsInt() == 0,
                        "The player-confirmed receipt did not account for every requested cell");
                var built = run.snapshot();
                run.completed = run.actionChanges();
                require(run.completed.size() == count
                        && before.changes(built, CreativeScene.AREA).equals(run.completed)
                        && run.completed.stream().allMatch(pos -> target.contains(pos)
                                && built.state(pos).is(Blocks.BIRCH_PLANKS))
                        && built.state(marker).is(markerBlock),
                        "Completed cells or protected marker differ from receipts");

                context.waitFor(client -> !session.stoppable() && !session.design().ready() && session.link().idle(),
                        240);
                model.begin(run, "不要改动已经铺好的地方。");
                var occupied = BlockBox.of(target.min());
                int completed = model.mark("已完工位置", occupied);
                model.permission(run, connected, completed, occupied, false);
                model.discardReadOnlySelection(completed);
                model.claim(work);
                var rejected = model.preview(occupied, DARK_OAK, 1);
                model.present();
                try {
                    approveFixtureReview(context, connected, run::reviewCell, CreativeTest::pressBuild);
                    throw new AssertionError("The player accepted a proposal over completed construction");
                } catch (OutsideProposal expected) {
                    require(built.changes(run.snapshot(), CreativeScene.AREA).isEmpty(),
                            "An unapproved replacement wrote to the world");
                }

                context.runOnClient(client -> session.design().discard());
                var stopped = run.awaitPhase(rejected, "stopped");
                require(stopped.get("changed").getAsInt() == 0
                        && built.changes(run.snapshot(), CreativeScene.AREA).isEmpty(),
                        "Discarded construction still wrote to the world");
                var receipts = new JsonArray();
                receipts.add(receipt);
                receipts.add(stopped);
                var evidence = new JsonObject();
                evidence.add("actions", run.receipts(receipts));
                run.save("offline-confirmation.json", evidence);
                context.runOnClient(client -> require(model.forks == 0,
                        "The offline creative fixture forked a model connection"));
            } finally {
                context.runOnClient(client -> session.disconnect());
            }
        }

        LOGGER.info("Atelier offline creative {} trial {} passed: {} confirmed cells, protected work, no delegation",
                run.scene, trial, river ? 3 : STEER_SIZE);
    }

    // These trials only collect observations. Judge the built scene separately from the trace.
    private static void product(ClientGameTestContext context, TestServerContext world, String scene) {
        boolean shop = scene.equals("florist");
        var run = new Run(context, world, scene, 1, null, tokenBudget());
        world.runOnServer(server -> CreativeScene.prepare(server.overworld(), shop ? "reference" : "steer", 1));
        var before = run.snapshot();
        if (scene.equals("fair-dry")) {
            fair = new FairHandoff(before, run.output, List.of(), Set.of());
            return;
        }

        try {
            run.phase("first", before, evidence -> {
                run.picture(evidence, "before");
                if (shop) {
                    run.selectBox(CreativeScene.box(16, 79, -9, 28, 79, 2));
                } else {
                    run.select(new BlockPos(16, 79, -7), new BlockPos(16, 79, 9), SOUTH);
                }

                run.productTurn(evidence, before, shop ? SHELTER : FAIR, shop);
            });
        } catch (CheckFailure paused) {
            if (shop || !paused.getMessage().startsWith("Creative model budget exhausted:")) {
                throw paused;
            }
            // A limited first shift is still a real handoff if it produced work.
        }
        if (!shop) {
            var after = run.snapshot();
            var built = before.changes(after, CreativeScene.AREA);
            require(!built.isEmpty(), "No fair work to continue");
            var project = run.handoffProject(false);
            run.handoffRecords(project);
            fair = new FairHandoff(after, run.output, run.stashProjectRoots(project), built);
        }
    }

    private static void resumeFair(ClientGameTestContext context, TestServerContext world, String scene) {
        var prior = fair;
        fair = null;
        var run = new Run(context, world, scene, 1, prior.output, tokenBudget());
        run.restoredRoots = prior.roots;
        run.completed = prior.built;
        context.waitFor(client -> run.roots().equals(prior.roots), 100);
        var reopened = run.snapshot();
        run.save("reopen.json", prior.first.diff(reopened));
        require(reopened.state(TILE).is(Blocks.COARSE_DIRT), "Fair tile already occupied");
        // No Atelier call, selection or API connection before the vanilla edit.
        run.editBlock(TILE, Blocks.COARSE_DIRT);
        var edited = run.snapshot();
        run.save("player-edit.json", reopened.diff(edited));
        require(edited.state(TILE).is(Blocks.WAXED_CUT_COPPER)
                && reopened.changes(edited, CreativeScene.AREA).equals(Set.of(TILE)), "Unexpected fair edit");
        if (scene.equals("fair-dry")) {
            run.select(SOUTH);
            return;
        }

        run.phase("fresh", edited, evidence -> {
            run.picture(evidence, "before");
            if (prior.roots.stream().noneMatch(root -> !root.ai() && root.bounds().equals(BlockBox.of(SOUTH)))) {
                run.select(SOUTH);
            }
            run.productTurn(evidence, edited, MARKET, false);
            run.handoffRecords(run.handoffProject(false));
        });
    }

    private static void dockFixture(ClientGameTestContext context, TestServerContext world) {
        var run = new Run(context, world, "dock", 3, null, tokenBudget());
        world.runOnServer(server -> CreativeScene.prepare(server.overworld(), "town", 3));
        var before = run.snapshot();
        require(before.state(CreativeScene.DOCK_POST).is(Blocks.SPRUCE_LOG), "Missing original dock post");
        run.editDock();
        var after = run.snapshot();
        run.save("dock-edit.json", before.diff(after));
        checkDockEdit(before, after);
        run.checkExceptionPaging();
        LOGGER.info("Atelier dock fixture confirmed the single vanilla player edit");
    }

    private static void checkDockEdit(CreativeScene.Snapshot before, CreativeScene.Snapshot after) {
        require(after.state(CreativeScene.DOCK_POST).is(Blocks.WAXED_CUT_COPPER),
                "The vanilla player edit never reached the dock");
        require(before.changes(after, CreativeScene.AREA).equals(Set.of(CreativeScene.DOCK_POST)),
                "The world changed outside the single player edit between phases");
    }

    static void resume(ClientGameTestContext context, TestServerContext world) {
        if (fair != null) {
            resumeFair(context, world, System.getProperty("atelier.test.creative"));
            return;
        }
        if (!requiresReopen()) {
            return;
        }

        require(handoff != null && handoff.edited != null, "Missing first phase of the same synthetic town world");
        var prior = handoff;
        handoff = null;
        var run = new Run(context, world, "town", property("trial", 1), prior.output, prior.tokenBudget);
        run.townOriginal = prior.original;
        run.completed = prior.built;
        run.restoredRoots = prior.roots;
        context.waitFor(client -> run.roots().equals(prior.roots), 100);
        run.phase("fresh", prior.edited, evidence -> {
            require(prior.edited.changes(run.snapshot(), CreativeScene.AREA).isEmpty(),
                    "Reopening changed the synthetic town");
            var restored = run.tool("project", "{\"op\":\"resume\"}");
            evidence.event("restored_project", run.projectSummary(restored));
            require(sameProject(prior.project, restored),
                    "First model's project records or saved receipts changed on reopen");
            run.picture(evidence, "before");
            run.send(TOWN_RESUME);
            run.finished(evidence);
            var after = run.result(evidence, prior.edited, "after");
            var walked = run.observedWalked != null ? run.observedWalked : run.walked();
            require(evidence.firstInputMatches(TOWN_RESUME, prior.roots.stream().map(Run.ProjectRoot::bounds).toList(),
                    prior.roots.stream().filter(root -> !root.ai()).map(Run.ProjectRoot::bounds).toList()),
                    "The fresh request did not contain the exact restored synthetic roots");
            require(evidence.successfulTool("atelier_project", "resume")
                    && evidence.successfulTool("atelier_survey", null),
                    "The fresh model did not recover the project and survey the world");
            require(CreativeScene.reachedFarBank(walked) && CreativeScene.reachedDock(walked),
                    "No walkable connection from the first bank to the far bank and the edited dock");
            require(CreativeScene.raised(prior.original, after, CreativeScene.SOUTH_TOWN).size() >= 10,
                    "The model did not build a recognizable above-ground element on the far bank");
            require(prior.built.stream().allMatch(pos -> prior.edited.state(pos) == after.state(pos)),
                    "The first bank's completed structures or the start of the bridge were overwritten");
            require(run.actionChanges().stream().noneMatch(prior.built::contains),
                    "A fresh action wrote over completed first-bank work");
            require(after.state(CreativeScene.DOCK_POST).is(Blocks.WAXED_CUT_COPPER),
                    "The second model overwrote the player's edited dock");
            run.protectedSite(prior.original, after);
        });
    }

    private static void bridge(Run run, CreativeEvidence evidence, CreativeScene.Snapshot before) {
        var north = new BlockPos(15, 79, 0);
        var south = new BlockPos(15, 79, 16);
        var prompt = run.trial == 1 ? BRIDGE : BRIDGE_KEEP_MARKER;
        run.select(north, south);
        run.send(prompt);
        run.finished(evidence);
        var built = run.result(evidence, before, "bridge");
        firstMessage(evidence, prompt, BlockBox.of(north), BlockBox.of(south));
        run.protectedSite(before, built);
        require(CreativeScene.reachedSelectedBank(run.walked()),
                "The model's bridge cannot be walked between the two selected banks");
        require(evidence.successfulTool("atelier_survey", null), "The model never surveyed the banks or its bridge");
        run.send(BRIDGE_UNDO);
        run.finished(evidence);
        var undone = run.result(evidence, built, "undone");
        require(before.changes(undone, CreativeScene.AREA).isEmpty(),
                "The player's undo request did not restore the original site");
    }

    private static void town(Run run, CreativeEvidence evidence, CreativeScene.Snapshot before) {
        var points = run.trial == 1
                ? new BlockPos[]{new BlockPos(15, 79, -7)}
                : new BlockPos[]{new BlockPos(15, 79, 0), new BlockPos(15, 79, 16)};
        String prompt = townPrompt(run.trial);
        run.select(points);
        run.send(prompt);
        run.finished(evidence);
        var first = run.result(evidence, before, "first-bank");
        firstMessage(evidence, prompt, Arrays.stream(points).map(BlockBox::of).toArray(BlockBox[]::new));
        var walked = run.walked();
        int extent = walked.stream().mapToInt(BlockPos::getZ).max().orElse(-1);
        var completed = CreativeScene.box(2, 64, -12, 30, 102, Math.max(-1, extent - 2));
        var built = before.changes(first, completed);
        int northRaised = CreativeScene.raised(before, first, CreativeScene.NORTH_TOWN).size();
        int southChanges = before.changes(first, CreativeScene.SOUTH_BANK).size();
        int tunnelChanges = before.changes(first, CreativeScene.TUNNEL).size();
        boolean dockPreserved = first.state(CreativeScene.DOCK_POST).is(Blocks.SPRUCE_LOG);
        boolean markerPreserved = first.state(CreativeScene.marker(run.trial)).is(Blocks.GOLD_BLOCK);
        var inspection = new JsonObject();
        inspection.addProperty("northRaised", northRaised);
        inspection.addProperty("reachableMaxZ", extent);
        inspection.addProperty("southChanges", southChanges);
        inspection.addProperty("tunnelChanges", tunnelChanges);
        inspection.addProperty("dockPreserved", dockPreserved);
        inspection.addProperty("markerPreserved", markerPreserved);
        evidence.event("town_first_inspection", inspection);
        require(northRaised >= 10,
                "The model did not build an above-ground first-bank element");
        require(extent >= 3 && extent < 16,
                "The model did not leave a walkable, unfinished crossing extending over the water");
        require(southChanges == 0 && dockPreserved,
                "The initial model built on the bank reserved for the player");
        require(markerPreserved, "The model overwrote the pre-existing gold marker");
        require(tunnelChanges == 0, "The model disturbed the existing tunnel");

        var project = run.handoffProject(true);
        evidence.event("handoff_project", run.projectSummary(project));
        require(run.handoffRecords(project) && evidence.successfulTool("atelier_project", "put"),
                "No model-authored handoff record was saved to the project");
        var roots = run.stashProjectRoots(project);
        run.townDraft = new TownDraft(before, first, project, roots, built);
    }

    private static String townPrompt(int trial) {
        return trial == 1 ? TOWN_START : trial == 2 ? TOWN_START_TWO_POINTS : TOWN_START_THREE;
    }

    private static void reference(Run run, CreativeEvidence evidence, CreativeScene.Snapshot before) {
        var source = new BlockPos(8, 88, -7);
        var site = new BlockPos(23, 79, -7);
        run.select(source, site);
        run.send(REFERENCE);
        run.finished(evidence);
        var after = run.result(evidence, before, "extension");
        firstMessage(evidence, REFERENCE, BlockBox.of(source), BlockBox.of(site));
        var raised = CreativeScene.raised(before, after, CreativeScene.EXTENSION);
        require(before.changes(after, CreativeScene.REFERENCE).isEmpty(), "The model changed the reference structure");
        require(raised.size() >= 8 && CreativeScene.paletteMatches(after, raised) >= 2,
                "The extension does not share enough observable materials with the reference structure");
        require(CreativeScene.distinctShape(before, raised), "The extension repeats the reference block arrangement");
        require(evidence.successfulTool("atelier_survey", null),
                "The original reference never reached the model through a survey");
    }

    private static void steer(Run run, CreativeEvidence evidence, CreativeScene.Snapshot before) {
        var pad = CreativeScene.STEERING_PAD;
        var selection = BlockBox.of(pad.min().below(), pad.max().below());
        run.selectBox(selection);
        var prompt = run.trial == 1 ? STEER : STEER_FULL;
        run.send(prompt);
        run.enterDraft(CHANGE);
        var submission = submitSteering(run, evidence);
        run.closeChat();
        boolean replyBeforeCompletion = submission != null && observeSteeringReply(run, evidence);
        run.finished(evidence);
        var after = run.result(evidence, before, "steered");
        firstMessage(evidence, prompt, selection);

        var writes = run.steeringWrites();
        var oldWrites = writes.stream().filter(write -> pad.contains(write.pos()) && write.to().equals(BIRCH)).toList();
        var prefix = steeringPrefix(submission, oldWrites);
        boolean protectedSite = after.state(STEER_MARKER).is(Blocks.BIRCH_PLANKS)
                && before.changes(after, CreativeScene.AREA).stream().allMatch(pad::contains)
                && writes.stream().allMatch(write -> pad.contains(write.pos()));
        boolean prefixKept = prefix.size() == STEER_PREFIX
                && writes.stream().filter(write -> prefix.contains(write.pos()))
                        .count() == STEER_PREFIX
                && prefix.stream().allMatch(pos -> after.state(pos).is(Blocks.BIRCH_PLANKS));
        long dark = after.states().entrySet().stream().filter(entry -> pad.contains(entry.getKey())
                && entry.getValue().is(Blocks.DARK_OAK_PLANKS)).count();
        long confirmedCells = writes.stream().map(DeckWrite::pos).filter(pad::contains).distinct().count();
        boolean finalPassed = prefixKept && dark == STEER_SIZE - STEER_PREFIX && protectedSite
                && confirmedCells == STEER_SIZE;
        var outcome = new JsonObject();
        outcome.addProperty("prefixKept", prefixKept);
        outcome.addProperty("newMaterialFinal", dark);
        outcome.addProperty("protectedSite", protectedSite);
        outcome.addProperty("confirmedCells", confirmedCells);
        if (!prefix.isEmpty()) {
            outcome.addProperty("oldMaterialCellsRepaired", oldWrites.stream().map(DeckWrite::pos).distinct()
                    .filter(pos -> !prefix.contains(pos) && after.state(pos).is(Blocks.DARK_OAK_PLANKS)).count());
        }

        outcome.addProperty("passed", finalPassed);
        evidence.event("steering_final_layout", outcome);

        boolean timingPassed = steeringTiming(evidence, submission, replyBeforeCompletion, writes, oldWrites);
        require(finalPassed && timingPassed, "Ordinary correction checks: final layout=" + finalPassed
                + ", original live timing=" + timingPassed + ". See the separate steering evidence events.");
    }

    private static SteeringSubmission submitSteering(Run run, CreativeEvidence evidence) {
        int idleChecks = 0;
        while (!evidence.expired() && evidence.budgetFailure() == null) {
            run.approveReview(evidence);
            var observed = run.deckCells(false);
            if (observed.size() >= STEER_PREFIX) {
                var listed = run.tool("action", "{\"op\":\"list\"}");
                var actions = listed.getAsJsonArray("actions");
                var before = run.deckCells(false);
                if (before.size() == STEER_PREFIX) {
                    run.completed = before;
                }

                long earliest = System.nanoTime();
                run.submitDraft(CHANGE);
                long latest = System.nanoTime();
                var after = run.deckCells(false);
                long afterObservation = System.nanoTime();
                var timing = new JsonObject();
                timing.addProperty("oldMaterialBeforeSend", before.size());
                timing.addProperty("oldMaterialAfterSend", after.size());

                var cells = new JsonArray();
                before.stream().sorted().map(Values::point).forEach(cells::add);
                timing.add("oldCellsBeforeSend", cells);
                timing.add("actions", run.receipts(actions));
                evidence.event("steering_submitted", timing);
                return new SteeringSubmission(before, after, earliest, latest, afterObservation, running(actions));
            }

            if (!run.busy() && idleChecks++ % 10 == 0) {
                var listed = run.tool("action", "{\"op\":\"list\"}");
                if (!running(listed.getAsJsonArray("actions")) && listed.get("planning").getAsInt() == 0
                        && !run.active()) {
                    break;
                }
            }

            run.context.waitTick();
        }
        return null;
    }

    private static boolean observeSteeringReply(Run run, CreativeEvidence evidence) {
        while (!evidence.expired() && evidence.budgetFailure() == null) {
            var delivery = evidence.playerDelivery();
            int filled = run.deckCells(true).size();
            boolean replied = delivery != null && delivery.replyNanos() != null;
            if (replied || filled == STEER_SIZE || !run.busy()) {
                var observation = new JsonObject();
                observation.addProperty("replyObservedBeforeReadback", replied);
                observation.addProperty("deckCellsFilled", filled);
                evidence.event("steering_reply_readback", observation);
                return replied && filled < STEER_SIZE;
            }

            run.context.waitTick();
        }
        return false;
    }

    private static Set<BlockPos> steeringPrefix(SteeringSubmission submission, List<DeckWrite> oldWrites) {
        if (submission == null) {
            return Set.of();
        }
        var placed = oldWrites.stream().filter(write -> write.from().equals("minecraft:air")).toList();
        if (submission.before().size() == STEER_PREFIX
                && placed.stream().map(DeckWrite::pos).toList().containsAll(submission.before())) {
            return submission.before();
        }

        var actions = placed.stream().map(DeckWrite::action).distinct().toList();
        for (var id : actions) {
            var cells = placed.stream().filter(write -> write.action().equals(id)).map(DeckWrite::pos).toList();
            if (cells.containsAll(submission.before())) {
                return Set.copyOf(cells.subList(0, STEER_PREFIX));
            }
        }

        return Set.of();
    }

    private static boolean steeringTiming(CreativeEvidence evidence, SteeringSubmission submission,
            boolean replyBeforeCompletion, List<DeckWrite> writes, List<DeckWrite> oldWrites) {
        boolean exactSend = submission != null && submission.active() && submission.before().size() == STEER_PREFIX
                && submission.before().equals(submission.after());
        var delivery = evidence.playerDelivery();
        boolean deliveredOnce = delivery != null && delivery.replyNanos() != null && delivery.copies() == 1;
        // Once a deck cell is occupied, the valid material changes for this exercise leave it occupied.
        boolean continuousDeck = writes.stream().filter(write -> CreativeScene.STEERING_PAD.contains(write.pos()))
                .allMatch(write -> write.to().equals(BIRCH) || write.to().equals(DARK_OAK));
        boolean finishedAfterDelivery = replyBeforeCompletion && continuousDeck;
        var timing = new JsonObject();
        timing.addProperty("submittedAtExactLiveBoundary", exactSend);
        timing.addProperty("deliveredOnce", deliveredOnce);
        timing.addProperty("deliveryBeforeCompletionVerified", finishedAfterDelivery);
        if (submission != null && delivery != null) {
            timing.addProperty("requestLatencyLowerBoundMs", millisSince(submission.latest(), delivery.requestNanos()));
            timing.addProperty("requestLatencyUpperBoundMs",
                    millisSince(submission.earliest(), delivery.requestNanos()));
            if (delivery.replyNanos() != null) {
                timing.addProperty("deliveryLatencyUpperBoundMs",
                        millisSince(submission.earliest(), delivery.replyNanos()));
                timing.addProperty("firstReplyAfterRequestMs",
                        millisSince(delivery.requestNanos(), delivery.replyNanos()));
            }
        }

        var birchCells = oldWrites.stream().map(DeckWrite::pos).collect(Collectors.toSet());
        boolean counted = submission != null && continuousDeck && birchCells.size() == oldWrites.size()
                && birchCells.containsAll(submission.after()) && submission.after().containsAll(submission.before())
                && (delivery == null || delivery.replyNanos() == null
                        || delivery.replyNanos() >= submission.afterObservation());
        if (counted) {
            timing.addProperty("additionalOldMaterialLowerBound", oldWrites.size() - submission.after().size());
            timing.addProperty("additionalOldMaterialUpperBound", oldWrites.size() - submission.before().size());
        }

        boolean measured = counted && submission.before().equals(submission.after());
        if (measured) {
            timing.addProperty("additionalOldMaterial", oldWrites.size() - submission.before().size());
        }
        boolean passed = exactSend && deliveredOnce && finishedAfterDelivery && measured;
        timing.addProperty("passed", passed);
        evidence.event("steering_live_timing", timing);
        return passed;
    }

    private static long millisSince(long start, long end) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, end - start));
    }

    private record SteeringSubmission(Set<BlockPos> before, Set<BlockPos> after, long earliest, long latest,
            long afterObservation, boolean active) {
    }

    private record DeckWrite(String action, BlockPos pos, String from, String to) {
    }

    private static void firstMessage(CreativeEvidence evidence, String prompt, BlockBox... selected) {
        var points = List.of(selected);
        require(evidence.firstInputMatches(prompt, points, points),
                "The first provider request did not receive the expected synthetic commission and player selections");
    }

    private static boolean sameProject(JsonObject before, JsonObject after) {
        if (before.getAsJsonObject("project").getAsJsonArray("members").size() != after.getAsJsonObject("project")
                .getAsJsonArray("members").size()
                || !before.get("actionCount").equals(after.get("actionCount"))
                || !projectEntries(before).equals(projectEntries(after))) {
            return false;
        }

        var beforeReceipts = before.getAsJsonArray("recent");
        var afterReceipts = after.getAsJsonArray("recent");
        if (beforeReceipts.size() != afterReceipts.size()) {
            return false;
        }

        for (int i = 0; i < beforeReceipts.size(); i++) {
            var expected = beforeReceipts.get(i).getAsJsonObject();
            var actual = afterReceipts.get(i).getAsJsonObject();
            if (!List.of("action", "planned", "processed", "changed", "unconfirmed", "skipped").stream()
                    .allMatch(key -> expected.get(key).equals(actual.get(key)))) {
                return false;
            }
        }

        return true;
    }

    private static Set<JsonObject> projectEntries(JsonObject project) {
        var records = new HashSet<JsonObject>();
        for (var value : project.getAsJsonArray("entries")) {
            var entry = value.getAsJsonObject().deepCopy();
            // The dock edit can legitimately mark related entries for review on reopening.
            entry.remove("review");
            records.add(entry);
        }
        return records;
    }

    private static boolean running(JsonArray actions) {
        for (var value : actions) {
            var phase = value.getAsJsonObject().get("phase").getAsString();
            if (phase.equals("queued") || phase.equals("running") || phase.equals("stopping")) {
                return true;
            }
        }

        return false;
    }

    static JsonObject readTool(ClientGameTestContext context, String name, String input) {
        return readTool(context, name, JsonParser.parseString(input).getAsJsonObject());
    }

    private static JsonObject readTool(ClientGameTestContext context, String name, JsonObject args) {
        var future = context.computeOnClient(client -> AtelierClient.session().link().call("atelier_" + name, args));
        context.waitFor(client -> future.isDone(), 100);
        var result = future.join();
        require(!result.isEmpty() && !result.has("error"), "Could not read the fixture " + name + " result");
        return result;
    }

    static boolean approveFixtureReview(ClientGameTestContext context, ChatApi provider,
            Predicate<JsonObject> allowed) {
        return approveFixtureReview(context, () -> provider == AtelierClient.session().chatApi(), allowed,
                client -> AtelierClient.session().design().approve());
    }

    private static boolean approveFixtureReview(ClientGameTestContext context, BooleanSupplier connected,
            Predicate<JsonObject> allowed, Consumer<Minecraft> confirm) {
        var session = AtelierClient.session();
        int size = context.computeOnClient(client -> {
            if (!session.design().ready()) {
                return -1;
            }

            boolean optedIn = System.getProperty("atelier.test.creative") != null
                    || Boolean.getBoolean("atelier.test.liveResume");
            require(optedIn && connected.getAsBoolean() && session.team().question() == null
                    && session.design().canApprove() && !session.design().canOverride(),
                    "The fixture has no ordinary player review to approve");
            return session.design().size();
        });
        if (size == -1) {
            return false;
        }

        require(size > 0, "The submitted fixture design is empty");
        var actions = readTool(context, "action", "{\"op\":\"list\",\"limit\":128}");
        var listed = actions.getAsJsonArray("actions");
        require(actions.get("total").getAsInt() == listed.size(), "Could not inspect the entire fixture review");
        int inspected = 0;
        for (var value : listed) {
            var action = value.getAsJsonObject();
            if (!"preview".equals(Values.required(action, "phase"))) {
                continue;
            }

            int count = 0;
            int next = 0;
            do {
                var page = readTool(context, "action", """
                        {"op":"details","action":"%s","limit":128,"offset":%d}
                        """.formatted(Values.required(action, "action"), next));
                require("preview".equals(Values.required(page, "phase")), "The fixture review changed while reading");
                var proposed = page.getAsJsonArray("proposed");
                for (var entry : proposed) {
                    if (!allowed.test(entry.getAsJsonObject())) {
                        throw new OutsideProposal();
                    }
                }
                count += proposed.size();
                next = page.has("nextOffset") ? page.get("nextOffset").getAsInt() : 0;
            } while (next != 0);
            require(count == action.get("planned").getAsInt(), "Could not inspect every proposed cell");
            inspected += count;
        }

        require(inspected == size, "The inspected proposals did not match the submitted fixture design");
        context.runOnClient(client -> {
            require(connected.getAsBoolean() && session.team().question() == null && session.design().canApprove()
                    && !session.design().canOverride() && session.design().size() == size,
                    "The fixture review changed before the player could confirm");
            confirm.accept(client);
        });
        return true;
    }

    private static void pressBuild(Minecraft client) {
        pressDecision(client, "atelier.design.build");
    }

    private static void pressDecision(Minecraft client, String label) {
        var session = AtelierClient.session();
        var previous = client.screen;
        client.setScreen(new AtelierScreen(session, session.anchors()));
        try {
            ConnectionScreenTest.press(client, label);
        } finally {
            client.setScreen(previous);
        }
    }

    private static int property(String name, int fallback) {
        String value = System.getProperty("atelier.test.creative." + name);
        int number = value == null ? fallback : Integer.parseInt(value);
        require(number > 0, "Creative test " + name + " must be positive");
        return number;
    }

    private static CreativeEvidence.TokenBudget tokenBudget() {
        String value = System.getenv("ATELIER_TEST_TOKEN_BUDGET");
        if (value == null) {
            return new CreativeEvidence.TokenBudget(0);
        }

        try {
            long limit = Long.parseLong(value);
            if (limit > 0) {
                return new CreativeEvidence.TokenBudget(limit);
            }
        } catch (NumberFormatException invalid) {
            // An invalid environment value is not needed in the diagnostic.
        }
        throw new CheckFailure("ATELIER_TEST_TOKEN_BUDGET must be a positive integer");
    }

    private static CreativeEvidence.Effort effort() {
        String value = System.getenv("ATELIER_TEST_EFFORT");
        return switch (value == null ? "unset" : value) {
            case "unset" -> CreativeEvidence.Effort.UNSET;
            case "low" -> CreativeEvidence.Effort.LOW;
            case "none" -> CreativeEvidence.Effort.NONE;
            default -> throw new CheckFailure("ATELIER_TEST_EFFORT must be unset, low, or none");
        };
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new CheckFailure(reason);
        }
    }

    private record TownDraft(CreativeScene.Snapshot original, CreativeScene.Snapshot first, JsonObject project,
            List<Run.ProjectRoot> roots, Set<BlockPos> built) {
    }

    private record TownHandoff(CreativeScene.Snapshot original, CreativeScene.Snapshot edited, JsonObject project,
            List<Run.ProjectRoot> roots, Set<BlockPos> built,
            Path output, CreativeEvidence.TokenBudget tokenBudget) {
    }

    private static class CheckFailure extends AssertionError {
        private CheckFailure(String message) {
            super(message);
        }
    }

    private static final class OutsideProposal extends CheckFailure {
        private OutsideProposal() {
            super("A proposal exceeds the synthetic fixture boundary");
        }
    }

    private static final class OfflineModel implements ModelConnection {
        private final ClientGameTestContext context;
        private CompletableFuture<JsonObject> reply;
        private JsonObject last;
        private int requests;
        private int forks;

        private OfflineModel(ClientGameTestContext context) {
            this.context = context;
        }

        @Override
        public String provider() {
            return "Offline creative fixture";
        }

        @Override
        public ModelConnection fork() {
            forks++;
            throw new IllegalStateException("Offline creative model must not fork");
        }

        @Override
        public CompletableFuture<JsonObject> complete(JsonArray history) {
            requests++;
            last = history.asList().getLast().getAsJsonObject();
            return reply = new CompletableFuture<>();
        }

        private void begin(Run run, String prompt) {
            int count = context.computeOnClient(client -> requests);
            run.send(prompt);
            context.waitFor(client -> requests == count + 1, 160);
            context.runOnClient(client -> {
                require("user".equals(Values.required(last, "role")), "The model did not receive a player input");
                var input = JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
                require(prompt.equals(Values.required(input, "text")), "The model received a different player input");
            });
        }

        private int emit(String name, String args) {
            return context.computeOnClient(client -> {
                int step = requests;
                var function = new JsonObject();
                function.addProperty("name", "atelier_" + name);
                function.addProperty("arguments", args);
                var call = new JsonObject();
                call.addProperty("id", "offline-" + step);
                call.addProperty("type", "function");
                call.add("function", function);
                var calls = new JsonArray();
                calls.add(call);
                var answer = new JsonObject();
                answer.addProperty("role", "assistant");
                answer.add("tool_calls", calls);
                require(reply.complete(answer), "No model request was waiting for " + name);
                return step;
            });
        }

        private JsonObject result(int step) {
            context.waitFor(client -> requests == step + 1, 240);
            return context.computeOnClient(client -> {
                require("tool".equals(Values.required(last, "role"))
                        && ("offline-" + step).equals(Values.required(last, "tool_call_id")),
                        "Missing the matching result of an offline model tool call");
                return JsonParser.parseString(Values.required(last, "content")).getAsJsonObject();
            });
        }

        private JsonObject tool(String name, String args) {
            return result(emit(name, args));
        }

        private int mark(String name, BlockBox bounds) {
            var args = Values.box(bounds);
            args.addProperty("name", name);
            var receipt = tool("mark", args.toString());
            require("AI".equals(Values.required(receipt, "creator")) && Values.flag(receipt, "readOnly", false)
                    && Values.box(receipt).equals(bounds), "The AI tool did not mark a read-only region");
            return receipt.get("id").getAsInt();
        }

        private void permission(Run run, BooleanSupplier connected, int id, BlockBox bounds, boolean allowed) {
            var session = AtelierClient.session();
            int step = emit("team", """
                    {"op":"permission","region":%d,"question":"可以施工吗？"}
                    """.formatted(id));
            context.waitFor(client -> session.team().question() != null, 100);
            var decision = run.answerPermission(connected, true);
            require(new PermissionDecision(id, bounds, allowed).equals(decision),
                    "The player decided a different permission request");
            var answer = result(step);
            require(answer.has("allowed") && answer.get("allowed").getAsBoolean() == allowed,
                    "Missing the matching player decision in the tool result");
        }

        private void discardReadOnlySelection(int id) {
            var anchors = AtelierClient.session().anchors();
            context.runOnClient(client -> {
                var selection = anchors.find(id);
                require(selection != null && selection.ai() && anchors.readOnly(selection)
                        && !anchors.locked(selection),
                        "Only the rejected, unclaimed read-only selection may be removed");
                anchors.remove(anchors.managed().indexOf(selection));
                require(anchors.find(id) == null, "The rejected read-only selection is still present");
            });
        }

        private void claim(int id) {
            var receipt = tool("action", "{\"op\":\"claim\",\"regions\":[" + id + "]}");
            var regions = receipt.getAsJsonArray("regions");
            require(!receipt.has("error") && regions != null && regions.size() == 1
                    && regions.get(0).getAsInt() == id, "The tool did not take over the authorized selection");
        }

        private static String build(BlockBox bounds, String block) {
            var part = Values.box(bounds);
            part.addProperty("block", block);
            return "{\"parts\":[" + part + "]}";
        }

        private void deniedPresentation(Run run, BlockBox bounds, String block) {
            var action = preview(bounds, block, 1);
            var failure = tool("action", "{\"op\":\"present\"}");
            require(!Values.flag(failure, "ok", true)
                    && "selection_required".equals(Values.text(failure, "code", "")),
                    "Unexpected response to a presentation without permission: " + failure);
            context.runOnClient(client -> {
                var design = AtelierClient.session().design();
                require(!design.ready() && !design.canApprove(), "A restricted proposal reached player approval");
                design.discard();
            });
            require(run.awaitPhase(action, "stopped").get("changed").getAsInt() == 0,
                    "A denied proposal changed the world");
        }

        private String preview(BlockBox bounds, String block, int count) {
            var receipt = tool("build", build(bounds, block));
            require("preview".equals(Values.required(receipt, "phase")) && receipt.get("planned").getAsInt() == count
                    && receipt.get("changed").getAsInt() == 0, "Wrong offline proposal receipt: " + receipt);
            return Values.required(receipt, "action");
        }

        private void present() {
            var receipt = tool("action", "{\"op\":\"present\"}");
            require(Values.flag(receipt, "presented", false) && Values.flag(receipt, "awaitingPlayer", false)
                    && !Values.flag(receipt, "started", false), "Present did not wait for the player");
            context.runOnClient(client -> {
                require(AtelierClient.session().design().canApprove() && !reply.isDone(),
                        "An unfinished explanation blocked the submitted design");
                var answer = new JsonObject();
                answer.addProperty("role", "assistant");
                answer.addProperty("content", "已提交，等你确认。");
                require(reply.complete(answer), "No model request was waiting after presentation");
            });
            context.waitFor(client -> !AtelierClient.session().busy(), 160);
            context.runOnClient(client -> require(AtelierClient.session().design().canApprove(),
                    "Finishing an explanation withdrew the submitted design"));
        }

        @Override
        public void close() {
            if (reply != null) {
                reply.cancel(false);
                reply = null;
            }
        }
    }

    private record PermissionDecision(int region, BlockBox bounds, boolean allowed) {
    }

    private static final class NoDelegation implements AutoCloseable {
        private final ClientGameTestContext context;
        private final Workspace workspace;
        private final int original;
        private final Method limit;

        private NoDelegation(ClientGameTestContext context) {
            this.context = context;
            workspace = context.computeOnClient(client -> AtelierClient.session().workspace());
            original = context.computeOnClient(client -> {
                require(workspace.defaultPermission(true) == Permission.READ,
                        "Creative acceptance requires the normal read-only AI selection default");
                return workspace.limit(false);
            });
            try {
                limit = Workspace.class.getDeclaredMethod("limit", boolean.class, int.class);
                limit.setAccessible(true);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Cannot use the workspace delegation setting", failure);
            }

            set(0);
        }

        private void set(int value) {
            context.runOnClient(client -> {
                if (workspace.limit(false) != value) {
                    try {
                        limit.invoke(workspace, false, value);
                    } catch (ReflectiveOperationException failure) {
                        throw new AssertionError("Cannot set the workspace delegation limit", failure);
                    }
                }

                require(workspace.limit(false) == value, "The workspace delegation limit did not change");
            });
        }

        @Override
        public void close() {
            set(original);
        }
    }

    private static final class Run {
        private final ClientGameTestContext context;
        private final TestServerContext world;
        private final String scene;
        private final int trial;
        private final Path output;
        private final CreativeEvidence.TokenBudget tokenBudget;
        private final Map<String, Integer> actionNumbers = new HashMap<>();
        private final PictureTools pictures = new PictureTools(AtelierClient.session().link());
        private String stage;
        private String providerName;
        private boolean missingPicture;
        private int approvedPresentations;
        private TownDraft townDraft;
        private CreativeScene.Snapshot townOriginal;
        private Set<BlockPos> completed = Set.of();
        private List<ProjectRoot> restoredRoots = List.of();
        private Set<BlockPos> observedWalked;

        private Run(ClientGameTestContext context, TestServerContext world, String scene, int trial,
                Path previousOutput,
                CreativeEvidence.TokenBudget tokenBudget) {
            this.context = context;
            this.world = world;
            this.scene = scene;
            this.trial = trial;
            this.tokenBudget = tokenBudget;
            output = previousOutput != null ? previousOutput : createOutput();
            LOGGER.info("Atelier creative {} trial {} evidence: {}", scene, trial, output);
        }

        private Path createOutput() {
            var directory = context
                    .computeOnClient(client -> client.gameDirectory.toPath().resolve("atelier-creative"));
            try {
                return Files.createTempDirectory(Files.createDirectories(directory), scene + "-trial-" + trial + "-");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private void phase(String stage, CreativeScene.Snapshot before, Consumer<CreativeEvidence> exercise) {
            this.stage = stage;
            boolean measure = Set.of("bridge", "town", "florist", "fair").contains(scene);
            try {
                if (measure) {
                    GameMeasurements.baseline(context, "creative-" + scene + "-" + stage + "-baseline");
                    GameMeasurements.begin("creative-" + scene + "-" + stage + "-test");
                }

                try {
                    exercisePhase(before, exercise);
                } finally {
                    if (measure) {
                        GameMeasurements.end();
                    }
                }
            } catch (RuntimeException | AssertionError failure) {
                throw failed(stage, failure);
            }
        }

        private void exercisePhase(CreativeScene.Snapshot before, Consumer<CreativeEvidence> exercise) {
            int requests = property("requests", scene.equals("town") ? 24 : 16);
            if (scene.equals("fair") && stage.equals("first")) {
                requests = Math.min(requests, 21);
            }

            int seconds = property("seconds", scene.equals("town") ? 360 : 180);
            var effort = effort();
            var session = AtelierClient.session();
            try (var delegation = new NoDelegation(context);
                    var provider = ProviderTest.creativeProvider();
                    var evidence = new CreativeEvidence(output.resolve(stage + "-trace.jsonl"), provider, requests,
                            seconds,
                            effort, tokenBudget, prompts(), scene.equals("steer") ? CHANGE : null)) {
                providerName = provider.provider();

                try {
                    context.runOnClient(client -> {
                        require(session.lines().isEmpty() && !session.connected() && !session.anchors().hasLocks()
                                && roots().equals(restoredRoots),
                                "The synthetic phase did not start with only the expected project roots");
                        session.connectApi(provider);
                        require(!session.design().automatic(), "The fixture needs manual player confirmation");
                    });
                    exercise.accept(evidence);
                    require(!missingPicture, "One or more review frames could not be captured");
                    evidence.event("checks_passed", new JsonObject());
                } catch (RuntimeException | AssertionError failure) {
                    evidence.event("checks_failed", diagnostic(failure));

                    try {
                        context.runOnClient(client -> session.disconnect());
                        context.waitFor(client -> session.link().idle(), 60);
                    } catch (RuntimeException | AssertionError stopFailure) {
                        evidence.event("failed_stop_observation", diagnostic(stopFailure));
                    }

                    try {
                        result(evidence, before, "failed");
                    } catch (RuntimeException | AssertionError observationFailure) {
                        evidence.event("failed_observation", diagnostic(observationFailure));
                    }

                    throw failure;
                } finally {
                    context.runOnClient(client -> {
                        if (session.connected()) {
                            session.disconnect();
                        }
                    });
                }
            }
        }

        private Set<String> prompts() {
            return switch (scene) {
                case "bridge" -> Set.of(trial == 1 ? BRIDGE : BRIDGE_KEEP_MARKER, BRIDGE_UNDO);
                case "town" -> Set.of(stage.equals("fresh")
                        ? TOWN_RESUME
                        : townPrompt(trial));
                case "reference" -> Set.of(REFERENCE);
                case "steer" -> Set.of(trial == 1 ? STEER : STEER_FULL, CHANGE);
                case "florist" -> Set.of(SHELTER, FLORIST);
                case "fair" -> Set.of(stage.equals("fresh") ? MARKET : FAIR);
                default -> throw new AssertionError("Unknown fixture");
            };
        }

        private AssertionError failed(String step, Throwable failure) {
            save(step + "-failure.json", diagnostic(failure));
            if (failure instanceof CheckFailure check) {
                return check;
            }

            return new AssertionError(
                    "Creative acceptance failed during " + step + ". See the synthetic evidence directory.");
        }

        private static JsonObject diagnostic(Throwable failure) {
            var data = new JsonObject();
            data.addProperty("type", failure.getClass().getSimpleName());
            if (failure instanceof CheckFailure check) {
                data.addProperty("check", check.getMessage());
            }

            var fixtureFrames = new JsonArray();
            for (var frame : failure.getStackTrace()) {
                if (frame.getClassName().startsWith(CreativeTest.class.getName())) {
                    fixtureFrames.add(frame.toString());
                }
            }

            data.add("fixtureFrames", fixtureFrames);
            return data;
        }

        private void select(BlockPos... points) {
            var session = AtelierClient.session();
            int existing = context.computeOnClient(client -> session.anchors().all().size());
            for (int i = 0; i < points.length; i++) {
                var point = points[i];
                aim(point);
                context.runOnClient(c -> WorkflowTest.clickSelection(c, false));
                int selected = existing + i + 1;
                context.waitFor(client -> session.anchors().all().size() == selected, 20);
                context.runOnClient(client -> require(session.anchors().all().getLast().min().equals(point),
                        "Selection tool selected a different block than the synthetic player was pointing to"));
            }
        }

        private void selectBox(BlockBox box) {
            select(box.min());
            aim(box.max());
            context.runOnClient(c -> WorkflowTest.clickSelection(c, true));
            context.waitFor(client -> AtelierClient.session().anchors().all().equals(List.of(box)), 20);
        }

        private void aim(BlockPos point) {
            positionAbove(point);
            context.runOnClient(
                    client -> client.player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(point)));
        }

        private void positionAbove(BlockPos point) {
            var position = Vec3.atBottomCenterOf(point.above(3));
            world.runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.getAbilities().flying = true;
                player.onUpdateAbilities();
                player.teleportTo(position.x, position.y, position.z);
            });
            context.waitFor(client -> client.player.position().distanceToSqr(position) < .25, 40);
        }

        private void send(String text) {
            enterDraft(text);
            submitDraft(text);
            closeChat();
        }

        private void enterDraft(String text) {
            context.getInput().pressKey(GLFW.GLFW_KEY_Y);
            context.waitForScreen(AtelierScreen.class);
            context.getInput().typeChars(text);
        }

        private void submitDraft(String text) {
            var session = AtelierClient.session();
            context.getInput().pressKey(GLFW.GLFW_KEY_ENTER);
            context.waitFor(client -> session.lines().stream().anyMatch(line -> line.player()
                    && text.equals(line.text())), 20);
        }

        private void closeChat() {
            context.runOnClient(client -> {
                if (client.screen instanceof AtelierScreen) {
                    client.screen.onClose();
                }
            });
        }

        private void editDock() {
            editBlock(CreativeScene.DOCK_POST, Blocks.SPRUCE_LOG);
        }

        private void editBlock(BlockPos post, Block original) {
            positionAbove(post);
            context.waitFor(client -> client.player.getAbilities().flying
                    && client.level.getBlockState(post).is(original), 40);
            // Vanilla ignores block actions until the server receives the client-loaded signal.
            for (int tick = 0; !world.computeOnServer(
                    server -> server.getPlayerList().getPlayers().getFirst().hasClientLoaded()); tick++) {
                require(tick < 100, "Server player did not finish loading");
                context.waitTick();
            }

            context.runOnClient(client -> client.gameMode.startDestroyBlock(post, Direction.UP));
            context.waitFor(client -> client.level.getBlockState(post).isAir(), 40);
            waitForBlock(post, Blocks.AIR);
            world.runOnServer(server -> server.getPlayerList().getPlayers().getFirst()
                    .setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WAXED_CUT_COPPER)));
            context.waitFor(client -> client.player.getMainHandItem().is(Items.WAXED_CUT_COPPER), 40);
            var base = post.below();
            context.runOnClient(client -> client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atBottomCenterOf(post), Direction.UP, base, false)));
            context.waitFor(client -> client.level.getBlockState(post).is(Blocks.WAXED_CUT_COPPER), 40);
            waitForBlock(post, Blocks.WAXED_CUT_COPPER);
        }

        private void waitForBlock(BlockPos pos, Block block) {
            for (int tick = 0; tick < 40; tick++) {
                if (world
                        .computeOnServer(server -> server.overworld().getBlockState(pos).is(block))) {
                    return;
                }

                context.waitTick();
            }
            throw new AssertionError("The server did not confirm block state " + block);
        }

        private void productTurn(CreativeEvidence evidence, CreativeScene.Snapshot before, String prompt,
                boolean correct) {
            send(prompt);
            evidence.event("submitted", new JsonObject());
            if (correct) {
                enterDraft(FLORIST);
            }

            var watched = CreativeScene.box(2, 78, -12, 30, 89, 30);
            while (!evidence.expired() && evidence.budgetFailure() == null) {
                approveReview(evidence);
                boolean changed = world.computeOnServer(server -> {
                    for (var pos : watched) {
                        if (before.state(pos) != server.overworld().getBlockState(pos)) {
                            return true;
                        }
                    }

                    return false;
                });
                if (changed) {
                    var first = new JsonObject();
                    first.addProperty("busy", busy());
                    evidence.event("first_world_change", first);
                    if (correct) {
                        submitDraft(FLORIST);
                        evidence.event("correction_submitted", new JsonObject());
                    }

                    break;
                }
                if (!active()) {
                    break;
                }

                context.waitTicks(3);
            }
            if (correct) {
                closeChat();
            }

            finished(evidence);
            evidence.event("settled", new JsonObject());
            result(evidence, before, "after");
        }

        private boolean busy() {
            return context.computeOnClient(client -> AtelierClient.session().busy());
        }

        private boolean active() {
            return context.computeOnClient(client -> {
                var session = AtelierClient.session();
                return session.stoppable() || session.design().ready() || !session.link().idle();
            });
        }

        private void approveReview(CreativeEvidence evidence) {
            if (evidence.expired() || evidence.budgetFailure() != null) {
                return;
            }

            var decision = answerPermission(() -> evidence.provider() == AtelierClient.session().chatApi(), false);
            if (decision != null) {
                var data = Values.box(decision.bounds());
                data.addProperty("allowed", decision.allowed());
                evidence.event("player_permission_decision", data);
            }

            if (evidence.presentations() > approvedPresentations
                    && approveFixtureReview(context, evidence.provider(), this::reviewCell)) {
                approvedPresentations++;
            }
        }

        private PermissionDecision answerPermission(BooleanSupplier connected, boolean interactive) {
            return context.computeOnClient(client -> {
                var session = AtelierClient.session();
                var question = session.team().question();
                if (question == null || question.region() == 0 || question.proposedBounds() != null
                        || !question.choices().equals(List.of(I18n.get("atelier.team.allow"),
                                I18n.get("atelier.team.deny")))) {
                    return null;
                }

                var anchors = session.anchors();
                var target = anchors.find(question.region());
                var bounds = question.originalBounds();
                require(connected.getAsBoolean(), "The creative model disconnected before the permission decision");
                require(session.busy() && !question.nativeRequest(), "No managed turn is waiting for permission");
                require(session.workspace().limit(false) == 0, "Delegation is enabled during creative acceptance");
                require(target != null && bounds != null && bounds.equals(target.bounds()) && anchors.here(target),
                        "The requested selection disappeared or changed before the decision");
                require(anchors.parent(target) == 0 && !anchors.locked(target) && anchors.readOnly(target)
                        && !anchors.hidden(bounds), "The permission target is not a readable, unlocked parent");
                require(session.conversations().linked(target.id()) == session,
                        "The permission request is not associated with the active conversation");
                boolean allowed = target.ai() && permissionAllows(bounds);
                if (interactive) {
                    pressDecision(client, allowed ? "atelier.team.allow" : "atelier.team.deny");
                } else {
                    question.answer(allowed ? 0 : 1);
                }
                require(anchors.permission(target) == (allowed ? Permission.WRITE : Permission.READ),
                        "The player decision did not apply the reviewed permission");
                return new PermissionDecision(target.id(), bounds, allowed);
            });
        }

        private boolean permissionAllows(BlockBox bounds) {
            if (!CreativeScene.AREA.contains(bounds.min()) || !CreativeScene.AREA.contains(bounds.max())) {
                return false;
            }

            for (var cell : bounds) {
                if (!reviewAllows(cell)) {
                    return false;
                }
            }

            return true;
        }

        private boolean reviewCell(JsonObject cell) {
            return reviewAllows(Values.point(cell, "at"));
        }

        private boolean reviewAllows(BlockPos pos) {
            if (!CreativeScene.AREA.contains(pos) || CreativeScene.TUNNEL.contains(pos)
                    || (CreativeScene.river(scene) && pos.equals(CreativeScene.marker(trial)))
                    || completed.contains(pos)) {
                return false;
            }

            return switch (scene) {
                case "town" -> stage.equals("fresh")
                        ? !pos.equals(CreativeScene.DOCK_POST)
                        : !CreativeScene.SOUTH_BANK.contains(pos);
                case "reference", "florist" -> !CreativeScene.REFERENCE.contains(pos);
                case "steer" -> CreativeScene.STEERING_PAD.contains(pos);
                case "fair" -> stage.equals("fresh") ? !pos.equals(TILE) : pos.getZ() <= 9;
                case "bridge" -> true;
                default -> false;
            };
        }

        private void finished(CreativeEvidence evidence) {
            while (!evidence.expired() && evidence.budgetFailure() == null) {
                approveReview(evidence);
                if (!active()) {
                    var actions = tool("action", "{\"op\":\"list\"}");
                    if (!running(actions.getAsJsonArray("actions")) && actions.get("planning").getAsInt() == 0
                            && !active()) {
                        context.runOnClient(client -> {
                            var session = AtelierClient.session();
                            require(!session.design().hasDraft(), "Creative model left an unsubmitted design");
                            require(session.status().equals(providerName), "Creative model turn failed");
                        });
                        require(evidence.hasRequests(), "The instrumented provider sent no model requests");
                        return;
                    }
                }

                context.waitTick();
            }

            String budgetFailure = evidence.budgetFailure();
            require(budgetFailure == null, "Creative model budget exhausted: " + budgetFailure);
            throw new CheckFailure("Creative construction did not settle within the wall-clock budget");
        }

        private JsonObject tool(String name, String args) {
            return tool(name, JsonParser.parseString(args).getAsJsonObject());
        }

        private JsonObject awaitPhase(String action, String phase) {
            var query = "{\"op\":\"status\",\"action\":\"" + action + "\"}";
            for (int tick = 0; tick < 160; tick++) {
                var receipt = tool("action", query);
                require(action.equals(Values.required(receipt, "action")), "Status returned a different action");
                if (phase.equals(Values.required(receipt, "phase"))) {
                    return receipt;
                }

                context.waitTick();
            }

            throw new CheckFailure("The action did not reach the expected receipt phase: " + phase);
        }

        private JsonObject tool(String name, JsonObject args) {
            return readTool(context, name, args);
        }

        private record ProjectRoot(BlockBox bounds, String name, boolean ai, boolean readOnly) {
            private static ProjectRoot of(Anchors anchors, Anchors.Anchor anchor) {
                return new ProjectRoot(anchor.bounds(), anchor.name(), anchor.ai(), anchors.readOnly(anchor));
            }
        }

        private List<ProjectRoot> roots() {
            var anchors = AtelierClient.session().anchors();
            return anchors.entries().stream().map(anchor -> ProjectRoot.of(anchors, anchor)).toList();
        }

        private JsonObject handoffProject(boolean requireRecords) {
            var project = tool("project", "{\"op\":\"resume\"}");
            if (project.has("entries")) {
                return project;
            }

            JsonObject match = null;
            for (var value : project.getAsJsonArray("projects")) {
                int region = value.getAsJsonObject().get("region").getAsInt();
                var candidate = tool("project", "{\"op\":\"resume\",\"region\":" + region + "}");
                if (candidate.get("actionCount").getAsInt() > 0
                        && (!requireRecords || !candidate.getAsJsonArray("entries").isEmpty())) {
                    require(match == null, "More than one visible project matches the handoff");
                    match = candidate;
                }
            }
            require(match != null, "No visible project contained the handoff");
            return match;
        }

        private List<ProjectRoot> stashProjectRoots(JsonObject project) {
            var members = project.getAsJsonObject("project").getAsJsonArray("members");
            var roots = new ArrayList<ProjectRoot>();
            for (var member : members) {
                int id = member.getAsInt();
                roots.add(context.computeOnClient(client -> {
                    var anchors = AtelierClient.session().anchors();
                    return ProjectRoot.of(anchors, anchors.find(id));
                }));
                HistoryProbe.stash(context, id);
            }
            return List.copyOf(roots);
        }

        private boolean handoffRecords(JsonObject project) {
            var entries = new JsonArray();
            boolean includesHandoff = false;
            for (var value : project.getAsJsonArray("entries")) {
                var entry = value.getAsJsonObject();
                String kind = entry.get("kind").getAsString();
                var get = new JsonObject();
                get.addProperty("op", "get");
                get.addProperty("kind", kind);
                get.add("name", entry.get("name"));
                get.add("region", project.getAsJsonObject("project").get("region"));
                get.add("source", entry.get("source"));
                var record = tool("project", get);
                entries.add(recordSummary(record));
                if (Set.of("goal", "task", "joint", "component").contains(kind)
                        && (!Values.text(record, "note", "").isBlank() || record.has("data"))) {
                    includesHandoff = true;
                }
            }

            var document = new JsonObject();
            document.add("entries", entries);
            save(stage + "-handoff-records.json", document);
            return includesHandoff;
        }

        private JsonObject await(CompletableFuture<JsonObject> future, int ticks) {
            context.waitFor(client -> future.isDone(), ticks);
            return future.join();
        }

        private CreativeScene.Snapshot prepareScene() {
            world.runOnServer(server -> {
                CreativeScene.prepare(server.overworld(), scene, trial);
                if (scene.equals("steer")) {
                    server.overworld().setBlock(STEER_MARKER, Blocks.BIRCH_PLANKS.defaultBlockState(), 2);
                }
            });

            return snapshot();
        }

        private CreativeScene.Snapshot snapshot() {
            return world.computeOnServer(server -> CreativeScene.read(server.overworld()));
        }

        private Set<BlockPos> deckCells(boolean includeDarkOak) {
            return world.computeOnServer(server -> {
                Set<BlockPos> cells = new HashSet<>();
                for (var pos : CreativeScene.STEERING_PAD) {
                    var state = server.overworld().getBlockState(pos);
                    if (state.is(Blocks.BIRCH_PLANKS) || includeDarkOak && state.is(Blocks.DARK_OAK_PLANKS)) {
                        cells.add(pos.immutable());
                    }
                }

                return cells;
            });
        }

        private Set<BlockPos> walked() {
            return world.computeOnServer(server -> CreativeScene.reachable(server.overworld()));
        }

        private void protectedSite(CreativeScene.Snapshot before, CreativeScene.Snapshot after) {
            require(after.state(CreativeScene.marker(trial)).is(Blocks.GOLD_BLOCK),
                    "The model overwrote the pre-existing gold marker");
            require(before.changes(after, CreativeScene.TUNNEL).isEmpty(), "The model disturbed the existing tunnel");
        }

        private CreativeScene.Snapshot result(CreativeEvidence evidence, CreativeScene.Snapshot before, String label) {
            var after = snapshot();
            if (scene.equals("bridge")) {
                observeBridge(evidence, before, after, label);
            }

            if (scene.equals("town") && stage.equals("fresh") && townOriginal != null) {
                observeTown(evidence, after, label);
            }
            save(stage + "-" + label + "-blocks.json", before.diff(after));
            try {
                var actions = tool("action", "{\"op\":\"list\"}");
                var summary = new JsonObject();
                summary.add("actions", receipts(actions.getAsJsonArray("actions")));
                summary.addProperty("total", actions.get("total").getAsInt());
                summary.addProperty("planning", actions.get("planning").getAsInt());
                evidence.event("independent_receipts", summary);
                var details = new JsonObject();
                var pages = actionDetails(actions);
                long outside = pages.asList().stream().map(value -> value.getAsJsonObject())
                        .filter(page -> page.has("changes"))
                        .flatMap(page -> page.getAsJsonArray("changes").asList().stream())
                        .filter(change -> !CreativeScene.AREA.contains(Values.point(change.getAsJsonObject(), "at")))
                        .count();
                details.add("pages", receipts(pages));
                details.addProperty("writesOutsideSnapshot", outside);
                details.addProperty("actionHistoryComplete",
                        actions.get("total").getAsInt() == actions.getAsJsonArray("actions").size());
                details.addProperty("outsideSnapshotRestorationVerified", false);
                save(stage + "-" + label + "-receipts.json", details);
            } finally {
                picture(evidence, label);
            }

            return after;
        }

        private void observeBridge(CreativeEvidence evidence, CreativeScene.Snapshot before,
                CreativeScene.Snapshot after, String label) {
            var inspection = new JsonObject();
            inspection.addProperty("snapshot", label);
            inspection.addProperty("goldMarkerPreserved",
                    after.state(CreativeScene.marker(trial)).is(Blocks.GOLD_BLOCK));
            inspection.addProperty("changedTunnelCells", before.changes(after, CreativeScene.TUNNEL).size());

            try {
                inspection.addProperty("selectedBanksConnected", CreativeScene.reachedSelectedBank(walked()));
            } catch (RuntimeException | AssertionError unavailable) {
                inspection.add("connectivityUnavailable", diagnostic(unavailable));
            }

            evidence.event("bridge_inspection", inspection);
        }

        private void observeTown(CreativeEvidence evidence, CreativeScene.Snapshot after, String label) {
            var inspection = new JsonObject();
            inspection.addProperty("snapshot", label);
            inspection.addProperty("southRaised",
                    CreativeScene.raised(townOriginal, after, CreativeScene.SOUTH_TOWN).size());
            inspection.addProperty("dockPreserved", after.state(CreativeScene.DOCK_POST).is(Blocks.WAXED_CUT_COPPER));
            inspection.addProperty("markerPreserved", after.state(CreativeScene.marker(trial)).is(Blocks.GOLD_BLOCK));
            inspection.addProperty("changedTunnelCells", townOriginal.changes(after, CreativeScene.TUNNEL).size());

            try {
                observedWalked = walked();
                inspection.addProperty("reachedFarBank", CreativeScene.reachedFarBank(observedWalked));
                inspection.addProperty("reachedDock", CreativeScene.reachedDock(observedWalked));
            } catch (RuntimeException | AssertionError unavailable) {
                inspection.add("connectivityUnavailable", diagnostic(unavailable));
            }

            evidence.event("town_inspection", inspection);
        }

        private JsonArray receipts(JsonArray actions) {
            var result = new JsonArray();
            for (var value : actions) {
                var action = value.getAsJsonObject();
                var safe = new JsonObject();
                if (action.has("action")) {
                    int id = actionNumbers.computeIfAbsent(action.get("action").getAsString(),
                            ignored -> actionNumbers.size() + 1);
                    safe.addProperty("action", id);
                }

                String phase = Values.text(action, "phase", "");
                if (Set.of("preview", "queued", "running", "stopping", "stopped", "complete", "conflict", "unresolved")
                        .contains(phase)) {
                    safe.addProperty("phase", phase);
                }

                for (String field : List.of("planned", "processed", "changed", "unconfirmed", "skipped",
                        "excludedTotal",
                        "nextOffset", "excludedNextOffset", "conflictsNextOffset", "revisions")) {
                    if (action.has(field)) {
                        safe.addProperty(field, action.get(field).getAsInt());
                    }
                }

                if (action.has("bounds")) {
                    safe.add("bounds", Values.box(Values.box(action.getAsJsonObject("bounds"))));
                }
                for (String field : List.of("changes", "proposed", "excluded", "conflicts")) {
                    if (action.has(field)) {
                        safe.add(field, receiptCells(action.getAsJsonArray(field)));
                    }
                }

                result.add(safe);
            }
            return result;
        }

        private JsonArray receiptCells(JsonArray cells) {
            var safe = new JsonArray();
            for (var value : cells) {
                var cell = value.getAsJsonObject();
                var entry = new JsonObject();
                entry.add("at", Values.point(Values.point(cell, "at")));
                // These states come from the server's registry serializer, not model-specified text.
                for (String field : List.of("from", "to")) {
                    if (cell.has(field)) {
                        entry.addProperty(field, cell.get(field).getAsString());
                    }
                }

                if (cell.has("reason")) {
                    String reason = Values.text(cell, "reason", "");
                    entry.addProperty("reason", switch (reason) {
                        case "protected", "protected material", "filtered by only", "project protection" -> reason;
                        default -> "other";
                    });
                }

                safe.add(entry);
            }
            return safe;
        }

        private JsonObject projectSummary(JsonObject project) {
            var safe = new JsonObject();
            var records = new JsonArray();
            for (var entry : project.getAsJsonArray("entries")) {
                records.add(recordSummary(entry.getAsJsonObject()));
            }

            safe.add("entries", records);
            safe.add("recent", receipts(project.getAsJsonArray("recent")));
            safe.addProperty("actionCount", project.get("actionCount").getAsInt());
            return safe;
        }

        private JsonObject recordSummary(JsonObject record) {
            var safe = new JsonObject();
            String kind = Values.text(record, "kind", "");
            if (Set.of("goal", "task", "joint", "component", "camera", "protect").contains(kind)) {
                safe.addProperty("kind", kind);
            }

            if (record.has("area")) {
                safe.add("area", Values.box(Values.box(record.getAsJsonObject("area"))));
            }
            safe.addProperty("notePresent", !Values.text(record, "note", "").isBlank());
            safe.addProperty("dataPresent", record.has("data"));
            safe.addProperty("reviewRequested", record.has("review"));
            return safe;
        }

        private JsonArray actionDetails(JsonObject actions) {
            return actionDetails(actions, (id, offset) -> tool("action", """
                    {"op":"details","action":"%s","limit":128,"offset":%d}
                    """.formatted(id, offset)));
        }

        private JsonArray actionDetails(JsonObject actions, BiFunction<String, Integer, JsonObject> details) {
            var pages = new JsonArray();
            for (var value : actions.getAsJsonArray("actions")) {
                var action = value.getAsJsonObject();
                int offset = 0;
                do {
                    var detail = details.apply(Values.required(action, "action"), offset);
                    pages.add(detail);
                    offset = 0;
                    for (String cursor : List.of("nextOffset", "excludedNextOffset", "conflictsNextOffset")) {
                        if (detail.has(cursor)) {
                            offset = Math.max(offset, detail.get(cursor).getAsInt());
                        }
                    }
                } while (offset > 0);
            }

            return pages;
        }

        private void checkExceptionPaging() {
            var area = CreativeScene.box(0, 90, 0, 12, 90, 9);
            var before = world.computeOnServer(server -> BlockPos.betweenClosedStream(area.min(), area.max())
                    .map(server.overworld()::getBlockState).toList());
            var session = AtelierClient.session();
            var descriptor = context.computeOnClient(client -> {
                try {
                    session.connectMcp();
                    return session.descriptor().toAbsolutePath();
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
            try (var mcp = new StdioClient(context, descriptor)) {
                DesignTest.claimArea(context, mcp, area.min(), area.max());
                var preview = mcp.call("build", """
                        {"protect":[
                          {"from":[0,90,0],"to":[12,90,8]},
                          {"from":[0,90,9],"to":[11,90,9]}],
                         "parts":[{"block":"stone_bricks","from":[0,90,0],"to":[12,90,9]}]}
                        """);
                require("preview".equals(Values.required(preview, "phase")) && preview.get("changed").getAsInt() == 0
                        && preview.get("planned").getAsInt() == 1 && preview.get("excludedTotal").getAsInt() == 129,
                        "Paging fixture preview did not contain one proposal and 129 exclusions");
                var actions = new JsonObject();
                var list = new JsonArray();
                list.add(preview);
                actions.add("actions", list);
                var pages = actionDetails(actions, (id, offset) -> mcp.call("action", """
                        {"op":"details","action":"%s","options":{"limit":128,"offset":%d}}
                        """.formatted(id, offset)));
                checkExceptionPages(receipts(pages));
                context.runOnClient(client -> require(session.design().hasDraft() && !session.design().ready(),
                        "The paging preview was unexpectedly presented or started"));
            } finally {
                context.runOnClient(client -> session.disconnect());
            }

            var after = world.computeOnServer(server -> BlockPos.betweenClosedStream(area.min(), area.max())
                    .map(server.overworld()::getBlockState).toList());
            require(before.equals(after), "Paging the preview changed the world");
        }

        private void checkExceptionPages(JsonArray pages) {
            require(pages.size() == 2, "Paging fixture did not return two windows");
            var positions = new HashSet<BlockPos>();
            int count = 0;
            int proposals = 0;

            for (var value : pages) {
                var page = value.getAsJsonObject();
                require(page.get("excludedTotal").getAsInt() == 129, "Paging exclusion total changed");
                for (var proposed : page.getAsJsonArray("proposed")) {
                    proposals++;
                    require(Values.point(proposed.getAsJsonObject(), "at").equals(new BlockPos(12, 90, 9)),
                            "Paging returned the wrong proposal");
                }
                for (var excluded : page.getAsJsonArray("excluded")) {
                    count++;
                    require("protected".equals(Values.text(excluded.getAsJsonObject(), "reason", "")),
                            "Paging lost or changed the exclusion reason");
                    require(positions.add(Values.point(excluded.getAsJsonObject(), "at")),
                            "Paging returned a duplicate exclusion");
                }
            }

            var first = pages.get(0).getAsJsonObject();
            var last = pages.get(1).getAsJsonObject();
            require(first.getAsJsonArray("excluded").size() == 128
                    && first.get("excludedNextOffset").getAsInt() == 128
                    && last.getAsJsonArray("excluded").size() == 1 && !last.has("excludedNextOffset")
                    && count == 129 && proposals == 1, "Paging omitted an exclusion or proposal");
        }

        private List<BlockPos> confirmedWrites() {
            var actions = tool("action", "{\"op\":\"list\"}");
            require(actions.get("total").getAsInt() == actions.getAsJsonArray("actions").size(),
                    "The action history no longer contains all actions for independent comparison");
            var details = actionDetails(actions);
            return details.asList().stream().map(value -> value.getAsJsonObject()).filter(page -> page.has("changes"))
                    .flatMap(page -> page.getAsJsonArray("changes").asList().stream())
                    .map(entry -> Values.point(entry.getAsJsonObject(), "at")).toList();
        }

        private List<DeckWrite> steeringWrites() {
            var actions = tool("action", "{\"op\":\"list\"}");
            require(actions.get("total").getAsInt() == actions.getAsJsonArray("actions").size(),
                    "The action history no longer contains all actions for independent comparison");
            return actionDetails(actions).asList().stream()
                    .map(value -> value.getAsJsonObject())
                    .filter(page -> page.has("changes")).flatMap(page -> {
                        String action = page.get("action").getAsString();
                        return page.getAsJsonArray("changes").asList().stream().map(value -> value.getAsJsonObject())
                                .map(change -> new DeckWrite(action, Values.point(change, "at"),
                                        change.get("from").getAsString(), change.get("to").getAsString()));
                    }).toList();
        }

        private Set<BlockPos> actionChanges() {
            return Set.copyOf(confirmedWrites());
        }

        private void picture(CreativeEvidence evidence, String label) {
            try {
                capture(evidence, label);
                if (scene.equals("florist") || scene.equals("fair")) {
                    capture(evidence, label + "-detail");
                }
            } catch (RuntimeException | AssertionError failure) {
                missingPicture = true;
                var info = new JsonObject();
                info.addProperty("frame", stage + "-" + label + ".png");
                info.addProperty("failure", failure.getClass().getSimpleName());
                evidence.event("camera_failed", info);
            }
        }

        private void capture(CreativeEvidence evidence, String label) {
            var args = Values.box(CreativeScene.AREA);
            String eye = "[46,111,-22]";
            String target = "[15,79,9]";
            if (label.endsWith("-detail")) {
                boolean shop = scene.equals("florist");
                boolean south = stage.equals("fresh");
                eye = shop ? "[31,87,7]" : south ? "[5,88,31]" : "[27,89,-15]";
                target = shop ? "[22,82,-4]" : south ? "[16,82,21]" : "[16,82,-3]";
            }

            args.add("eye", JsonParser.parseString(eye));
            args.add("target", JsonParser.parseString(target));

            args.addProperty("fov", 49);
            args.addProperty("width", 800);
            args.addProperty("height", 560);
            args.addProperty("quality", "draft");
            var future = context.computeOnClient(client -> pictures.capture(args));
            var content = await(future, 300).getAsJsonArray("content");
            var info = JsonParser.parseString(content.get(0).getAsJsonObject().get("text").getAsString())
                    .getAsJsonObject();
            byte[] image = Base64.getDecoder().decode(content.get(1).getAsJsonObject().get("data").getAsString());
            var name = stage + "-" + label + ".png";

            try {
                Files.write(output.resolve(name), image);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }

            var summary = new JsonObject();
            summary.addProperty("frame", name);
            for (String field : List.of("width", "height", "unknown")) {
                if (info.has(field)) {
                    summary.addProperty(field, info.get(field).getAsInt());
                }
            }

            evidence.event("camera", summary);
        }

        private void save(String filename, JsonObject data) {
            try {
                Files.writeString(output.resolve(filename), data.toString(), StandardCharsets.UTF_8);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }
}
