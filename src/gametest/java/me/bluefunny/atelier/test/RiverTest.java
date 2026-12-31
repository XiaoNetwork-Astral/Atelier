package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.screen.AxiomIntroductionScreen;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AnchorsTest;
import me.bluefunny.atelier.client.ArchiveTest;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ConnectionScopeChecks;
import me.bluefunny.atelier.client.ConversationTest;
import me.bluefunny.atelier.client.EditorWriteTest;
import me.bluefunny.atelier.client.NativeToolTest;
import me.bluefunny.atelier.client.SelectionSaveChecks;
import me.bluefunny.atelier.client.SelectionStopChecks;
import me.bluefunny.atelier.client.SelectionSyncChecks;
import me.bluefunny.atelier.client.StageTest;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.LayoutChecks;
import me.bluefunny.atelier.client.ui.SuitePreferences;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.server.AccessTest;
import me.bluefunny.atelier.server.ConnectionShapeTest;
import me.bluefunny.atelier.server.NbtLoadProbe;
import me.bluefunny.atelier.server.PermissionTest;
import me.bluefunny.atelier.server.RepairManifestProbe;
import me.bluefunny.atelier.server.RewindTest;
import me.bluefunny.atelier.server.StopReceiptTest;

public final class RiverTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(RiverTest.class);
    private static final String TEST_PROPERTY = "atelier.test.";
    private static final List<String> SCENARIO_FLAGS = List.of("peer", "native", "archive", "mega", "windows",
            "batches", "stages", "nbtLoad", "repairManifest", "access", "nbt", "scratch", "materialize",
            "integrations", "probe", "liveResume", "conversations", "regions");
    private static final Set<String> SUITE_WORKFLOW_CASES = Set.of("first", "selective", "stop", "preview");

    @FunctionalInterface
    private interface SuiteClientState extends AutoCloseable {
        @Override
        void close();
    }

    @Override
    public void runTest(ClientGameTestContext context) {
        // Both standalone and suite tests can persist settings or auto-attach on world entry.
        context.runOnClient(SuitePreferences::requireFreshDirectory);
        String suite = System.getProperty(TEST_PROPERTY + "suite");
        if (suite != null) {
            runSuite(context, suite);
            return;
        }

        String workflow = System.getProperty(TEST_PROPERTY + "workflow", "");
        int port = Integer.parseInt(System.getProperty(TEST_PROPERTY + "peerPort", "0"));
        var editorTools = requireStandalone(workflow, port);
        prepareClient(context);
        if (port != 0) {
            PeerClient.join(context, port);
            return;
        }
        if (Boolean.getBoolean("atelier.test.peer")) {
            DedicatedTest.run(context);
            return;
        }

        runWorld(context, workflow, null, editorTools);
    }

    private static boolean enabled(String flag) {
        String value = System.getProperty(TEST_PROPERTY + flag, "false");
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("Invalid Atelier test flag: " + flag);
    }

    private static Set<AxiomTool> requireStandalone(String workflow, int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid Atelier peer port");
        }
        int selected = port == 0 ? 0 : 1;
        for (String flag : SCENARIO_FLAGS) {
            if (enabled(flag)) {
                selected++;
            }
        }
        if (!workflow.isEmpty()) {
            selected++;
        }
        if (System.getProperty(TEST_PROPERTY + "creative") != null) {
            selected++;
        }
        if (System.getProperty(TEST_PROPERTY + "codex") != null && !workflow.equals("codex-child")) {
            selected++;
        }
        if (selected > 1 || enabled("channelProbe") && !enabled("probe")) {
            throw new IllegalArgumentException("Conflicting Atelier test selectors");
        }
        if (workflow.equals("editor")) {
            var allowed = EnumSet.allOf(AxiomTool.class);
            allowed.removeIf(tool -> !liveEditorTool(tool));
            return allowed;
        }
        if (workflow.startsWith("editor:")) {
            var subset = EnumSet.noneOf(AxiomTool.class);
            for (String id : workflow.substring("editor:".length()).split(",", -1)) {
                var tool = AxiomTool.find(id);
                if (!liveEditorTool(tool)) {
                    throw new IllegalArgumentException("Unsupported live editor tool: " + id);
                }
                subset.add(tool);
            }
            return subset;
        }
        switch (workflow) {
            case "", "shader", "layers", "codex-child", "belt", "placement", "history", "large", "provider",
                    "furniture", "permissions", "resume", "dedicated" ->
                {
                }
            default -> WorkflowTest.scenarios(workflow);
        }
        return Set.of();
    }

    private static boolean liveEditorTool(AxiomTool tool) {
        // The biome pair needs aligned bounds and is covered by NativeToolTest.
        return tool.edit() && tool != AxiomTool.SET_BIOME && tool != AxiomTool.BIOME_PAINTER;
    }

    private static void prepareClient(ClientGameTestContext context) {
        context.runOnClient(client -> {
            ConnectionScreenTest.prepare();
            long handle = client.getWindow().getWindow();
            if (GLFW.glfwGetWindowAttrib(handle, GLFW.GLFW_VISIBLE) != GLFW.GLFW_FALSE) {
                throw new AssertionError("Game tests must not expose a foreground window");
            }
        });
        LOGGER.info("Atelier test window is hidden");
    }

    private static void runSuite(ClientGameTestContext context, String suite) {
        var groups = new LinkedHashMap<String, String>();
        for (String raw : suite.split(";", -1)) {
            String name = raw.strip();
            if (name.isEmpty() || groups.containsKey(name)) {
                throw new IllegalArgumentException("Empty or repeated Atelier suite group: '" + name + "'");
            }

            String workflow = switch (name) {
                case "stages", "repairManifest", "batches", "conversations", "regions", "integrations",
                        "windows", "materialize", "ponder", "selectionRead", "selectionDeny" ->
                    "";
                case "login" -> {
                    if (!groups.isEmpty()) {
                        throw new IllegalArgumentException("Run the login fixture first in a fresh game directory");
                    }
                    yield name;
                }
                case "provider", "codex-child", "layers", "shader" -> name;
                case "liveResume" -> throw new IllegalArgumentException(
                        "liveResume must run standalone because fixture approval requires atelier.test.liveResume=true");
                case "resume" -> throw new IllegalArgumentException(
                        "resume must run standalone: its save/reopen fixture retains static state and a Codex probe");
                default -> {
                    var cases = List.of(name.split(",", -1));
                    if (!SUITE_WORKFLOW_CASES.containsAll(cases)) {
                        throw new IllegalArgumentException("Unsupported offline Atelier suite group: " + name);
                    }
                    yield name;
                }
            };
            groups.put(name, workflow);
        }

        requireOfflineSuite();
        for (var group : groups.entrySet()) {
            String name = group.getKey();
            try (var state = suiteClientState(context)) {
                prepareClient(context);
                runWorld(context, group.getValue(), name, Set.of());
                awaitSuiteExit(context);
                if (name.equals("login")) {
                    // Keep the chosen provider but create a different save before restoring suite preferences.
                    runWorld(context, "scope", name, Set.of());
                    awaitSuiteExit(context);
                }
            } catch (RuntimeException | AssertionError failure) {
                throw new AssertionError("Atelier suite failed: " + name, failure);
            }
            LOGGER.info("Atelier suite passed: {}", name);
        }
        LOGGER.info("Atelier suite complete");
    }

    private static void requireOfflineSuite() {
        if (!Boolean.getBoolean(TEST_PROPERTY + "offline")) {
            throw new IllegalArgumentException("Atelier suite requires atelier.test.offline=true");
        }

        for (String flag : SCENARIO_FLAGS) {
            requireDisabled(flag);
        }
        for (String flag : List.of("dedicated", "profile", "channelProbe", "promptRead")) {
            requireDisabled(flag);
        }

        String workflow = System.getProperty(TEST_PROPERTY + "workflow", "");
        if (!workflow.isEmpty() && !"false".equalsIgnoreCase(workflow)) {
            throw new IllegalArgumentException("Select workflows in atelier.test.suite, not atelier.test.workflow");
        }
        if (!"0".equals(System.getProperty(TEST_PROPERTY + "peerPort", "0"))) {
            throw new IllegalArgumentException("Atelier suite requires atelier.test.peerPort=0");
        }
        for (String option : List.of("codex", "creative")) {
            if (System.getProperty(TEST_PROPERTY + option) != null) {
                throw new IllegalArgumentException("Atelier suite requires " + TEST_PROPERTY + option + " to be unset");
            }
        }

        String keyFile = System.getenv("ATELIER_TEST_DEEPSEEK_KEY_FILE");
        if (keyFile != null && !keyFile.isBlank()) {
            throw new IllegalArgumentException("Atelier suite cannot run with ATELIER_TEST_DEEPSEEK_KEY_FILE");
        }
    }

    private static void requireDisabled(String flag) {
        if (enabled(flag)) {
            throw new IllegalArgumentException("Atelier suite requires " + TEST_PROPERTY + flag + "=false");
        }
    }

    private static SuiteClientState suiteClientState(ClientGameTestContext context) {
        return context.computeOnClient(client -> {
            var restore = SuitePreferences.capture();
            int scale = client.options.guiScale().get();
            boolean hideGui = client.options.hideGui;
            var clouds = client.options.cloudStatus().get();
            return () -> context.runOnClient(c -> {
                restore.run();
                c.options.hideGui = hideGui;
                c.options.cloudStatus().set(clouds);
                if (c.options.guiScale().get() != scale) {
                    c.options.guiScale().set(scale);
                    c.resizeDisplay();
                }
            });
        });
    }

    private static void awaitSuiteExit(ClientGameTestContext context) {
        var session = AtelierClient.session();
        context.waitFor(c -> c.level == null && c.getSingleplayerServer() == null && c.getConnection() == null
                && !session.connected() && !session.connecting() && session.link().idle(), 120);
    }

    private static boolean selected(String group, String name) {
        return group == null ? Boolean.getBoolean(TEST_PROPERTY + name) : group.equals(name);
    }

    private static void withTestSelector(String property, String value, Runnable run) {
        // Only adapt existing test-only selectors, never service configuration or credentials.
        String key = TEST_PROPERTY + property;
        String previous = System.setProperty(key, value);
        try {
            run.run();
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    private static void runWorld(ClientGameTestContext context, String workflow, String group,
            Set<AxiomTool> editorTools) {
        var builder = context.worldBuilder().adjustSettings(settings -> {
            settings.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
            settings.setAllowCommands(true);
        });
        boolean dedicatedOnly = workflow.equals("dedicated");
        if (dedicatedOnly && !Boolean.getBoolean("atelier.test.dedicated")) {
            throw new IllegalArgumentException("Dedicated workflow requires the isolated server EULA");
        }

        TestWorldSave save;
        int previousSave = Integer.MAX_VALUE;
        Runnable checkReceipt;
        try (var world = builder.create()) {
            save = world.getWorldSave();
            if (!workflow.equals("belt")) {
                world.getServer().runOnServer(server -> {
                    RiverFixture.reset(server.overworld(), false);
                    var player = server.getPlayerList().getPlayers().getFirst();
                    player.teleportTo(15.5, 80, -1.5);
                });
                context.waitFor(
                        client -> client.level.getBlockState(RiverFixture.PROTECTED).is(Blocks.GOLD_BLOCK), 200);
            }
            awaitAxiom(context, world.getServer());
            // Fresh test profiles see the Axiom tutorial after the permission handshake.
            context.waitTicks(5);
            if (!Boolean.getBoolean("atelier.test.probe") && System.getProperty("atelier.test.codex") == null
                    && System.getProperty("atelier.test.creative") == null
                    && !Boolean.getBoolean("atelier.test.liveResume")) {
                boolean shown = context.computeOnClient(client -> client.screen instanceof AxiomIntroductionScreen);
                LOGGER.info("Atelier Axiom introduction already on screen: {}", shown);
                if (group != null && selected(group, "regions")) {
                    withTestSelector("regions", "true", () -> ConnectionScreenTest.introduction(context));
                } else {
                    ConnectionScreenTest.introduction(context);
                }
            } else {
                context.runOnClient(client -> {
                    if (client.screen instanceof AxiomIntroductionScreen tutorial) {
                        tutorial.onClose();
                    }
                });
            }
            // A resource reload started by the introduction can keep the integrated server paused.
            context.waitFor(client -> client.getOverlay() == null && !client.isPaused(), 160);
            if ("selectionRead".equals(group) || "selectionDeny".equals(group)) {
                var target = "selectionRead".equals(group) ? Anchors.Permission.READ : Anchors.Permission.DENY;
                context.waitFor(new SelectionStopChecks(target)::tick, 600);
                return;
            }
            if ("ponder".equals(group)) {
                PonderTest.run(context);
                return;
            }
            if ("login".equals(group)) {
                var session = AtelierClient.session();
                context.waitFor(c -> session.usageAllowed() && AtelierClient.workLevel() == c.level, 200);
                if (workflow.equals("login")) {
                    ConnectionScreenTest.savedLogin(context);
                    context.waitFor(c -> session.usageAllowed() && AtelierClient.workLevel() == c.level, 200);
                    context.runOnClient(c -> {
                        try {
                            session.connectMcp();
                        } catch (IOException failure) {
                            throw new UncheckedIOException("Could not prepare a first-world conversation", failure);
                        }
                        session.draft("Unsent first-world fixture draft");
                    });
                } else {
                    ConnectionScopeChecks.run(context);
                }
                return;
            }
            if (workflow.equals("shader")) {
                ShaderTrial.run(context, world);
                return;
            }
            if (workflow.equals("layers")) {
                context.runOnClient(c -> {
                    c.options.guiScale().set(1);
                    c.resizeDisplay();
                });
                var writes = new ArrayList<CompletableFuture<Void>>();
                var done = context.computeOnClient(client -> LayoutChecks.visual(name -> {
                    var write = new CompletableFuture<Void>();
                    writes.add(write);
                    Screenshot.takeScreenshot(client.getMainRenderTarget(), image -> {
                        try (image) {
                            var directory = group == null
                                    ? Path.of("verification")
                                    : client.gameDirectory.toPath().resolve("verification");
                            image.writeToFile(Files.createDirectories(directory).resolve(name + ".png"));
                            write.complete(null);
                        } catch (IOException failure) {
                            write.completeExceptionally(failure);
                        }
                    });
                }));
                context.waitFor(c -> done.test(c) && writes.stream().allMatch(CompletableFuture::isDone), 1000);
                writes.forEach(CompletableFuture::join);
                LOGGER.info("Atelier window layer checks passed");
                return;
            }
            if (workflow.equals("codex-child")) {
                CodexGameTest.run(context);
                return;
            }
            if (!editorTools.isEmpty()) {
                EditorWriteTest.run(context, world.getServer(), editorTools);
                return;
            }
            if (!workflow.isEmpty() && !workflow.equals("resume") && !dedicatedOnly) {
                if (!workflow.equals("belt")) {
                    context.runOnClient(client -> AnchorsTest.run(client, RiverFixture.NORTH));
                    ConnectionScreenTest.run(context);
                    checkRiver(context, world);
                }

                switch (workflow) {
                    case "belt" -> BeltTest.run(context, world);
                    case "placement" -> placement(context, world);
                    case "history" -> {
                        world.getServer().runOnServer(server -> {
                            SceneDataTest.run(server.getPlayerList().getPlayers().getFirst());
                            RevisionTest.run(server.overworld());
                        });
                        HistoryTest.run(context, world);
                    }
                    case "large" -> LargeBuildTest.run(context, world);
                    case "provider" -> ProviderTest.run(context, world);
                    case "furniture" -> FurnitureTest.run(context, world);
                    case "permissions" -> RemoteSurveyTest.run(context, world);
                    default -> {
                        if (group == null) {
                            WorkflowTest.run(context, world);
                        } else {
                            withTestSelector("workflow", workflow, () -> WorkflowTest.run(context, world));
                        }
                    }
                }

                LOGGER.info("Atelier workflow test passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.native")) {
                NativeToolTest.run(context, world.getServer());
                LOGGER.info("Atelier native tool isolation passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.archive")) {
                ArchiveTest.run(context, world.getServer());
                LOGGER.info("Atelier native blueprint and schematic exchange passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.mega")) {
                MegaTest.run(context, world);
                LOGGER.info("Atelier million-cell design checks passed");
                return;
            }

            if (selected(group, "windows")) {
                WindowTest.run(context, world);
                LOGGER.info("Atelier streaming projection and visibility checks passed");
                return;
            }
            if (selected(group, "batches")) {
                BatchTest.run(context, world);
                ConnectionShapeTest.run(context, world);
                LOGGER.info("Atelier linked and chunk-local batches passed");
                return;
            }
            if (selected(group, "stages")) {
                StageTest.run(context, world.getServer());
                LOGGER.info("Atelier stage and permission checks passed");
                return;
            }
            if (Boolean.getBoolean("atelier.test.nbtLoad")) {
                var probe = new NbtLoadProbe();
                try {
                    for (int tick = 0; tick < 1200; tick++) {
                        if (world.getServer().computeOnServer(server -> probe.step(server.overworld(),
                                server.getPlayerList().getPlayers().getFirst()))) {
                            LOGGER.info("Atelier NBT sample load checks passed");
                            return;
                        }
                        context.waitTick();
                    }
                    throw new AssertionError("NBT sample load timed out");
                } finally {
                    world.getServer().runOnServer(server -> probe.close());
                }
            }
            if (selected(group, "repairManifest")) {
                var probe = new RepairManifestProbe();
                try {
                    for (int tick = 0; tick < 800; tick++) {
                        if (world.getServer().computeOnServer(server -> probe.step(server.overworld(),
                                server.getPlayerList().getPlayers().getFirst()))) {
                            LOGGER.info("Atelier repair manifest recovery checks passed");
                            return;
                        }
                        context.waitTick();
                    }
                    throw new AssertionError("Repair manifest recovery timed out");
                } finally {
                    world.getServer().runOnServer(server -> probe.close(server.overworld()));
                }
            }
            if (Boolean.getBoolean("atelier.test.access")) {
                world.getServer().runOnServer(server -> PermissionTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                world.getServer().runOnServer(server -> AccessTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                world.getServer().runOnServer(server -> StopReceiptTest.run(
                        server.getPlayerList().getPlayers().getFirst()));
                RewindTest.run(context, world);
                ChannelTest.stopBoundary(context);
                ScratchTest.revokeAccess(context, world.getServer());
                LOGGER.info("Atelier access checks passed");
                return;
            }

            if (Boolean.getBoolean("atelier.test.nbt")) {
                NbtTest.run(context, world);
                return;
            }
            if (Boolean.getBoolean("atelier.test.scratch")) {
                ScratchTest.run(context, world);
                return;
            }
            if (selected(group, "materialize")) {
                PreviewTest.materialize(context, world.getServer());
                return;
            }
            if (selected(group, "integrations")) {
                context.runOnClient(client -> AnchorsTest.run(client, RiverFixture.NORTH));
                world.getServer().runOnServer(server -> {
                    SurveyTest.run(server.overworld());
                    StampTest.run(server.getPlayerList().getPlayers().getFirst());
                });
                if (group == null) {
                    ChannelTest.run(context, world.getServer());
                } else {
                    withTestSelector("integrations", "true", () -> ChannelTest.run(context, world.getServer()));
                }
                ConversationTest.conflicts(context, world.getServer());
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                LOGGER.info("Atelier isolated selections, surveys, Channel and ordinary MCP passed");
                return;
            }

            if (Boolean.getBoolean("atelier.test.probe")) {
                ChannelTest.external(context);
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                return;
            }
            if (System.getProperty("atelier.test.codex") != null) {
                CodexGameTest.run(context);
                context.waitFor(client -> AtelierClient.session().link().idle(), 60);
                return;
            }
            if (System.getProperty("atelier.test.creative") != null) {
                CreativeTest.prepare(context, world.getServer());
                if (!CreativeTest.requiresReopen()) {
                    return;
                }
            } else if (Boolean.getBoolean("atelier.test.liveResume")) {
                LiveResumeTest.prepare(context, world.getServer());
            } else {
                if (selected(group, "conversations")) {
                    ConversationTest.run(context, world.getServer());
                } else if (selected(group, "regions")) {
                    context.runOnClient(client -> AnchorsTest.run(client, RiverFixture.NORTH));
                    ConnectionScreenTest.run(context);
                    RegionTest.run(context, world);
                    LOGGER.info("Atelier region and window tests passed");
                    return;
                } else {
                    if (dedicatedOnly) {
                        ConnectionScreenTest.run(context);
                        WorkflowTest.run(context, world);
                    } else if (workflow.equals("resume")) {
                        ConnectionScreenTest.run(context);
                        BrushTest.run(context, world);
                        ResumeTest.prepare(context, world.getServer());
                    } else {
                        integrated(context, world);
                    }
                }
            }

            context.waitFor(client -> AtelierClient.session().link().idle(), 60);
            if (workflow.equals("resume")) {
                var first = context.computeOnClient(c -> SelectionSaveChecks.save(Integer.MAX_VALUE));
                context.waitFor(c -> first.isDone(), 120);
                previousSave = first.join();
                checkReceipt = context.computeOnClient(c -> SelectionSyncChecks.checkAfterExit());
            } else {
                checkReceipt = null;
            }
        }
        if (dedicatedOnly) {
            DedicatedTest.run(context);
            LOGGER.info("Atelier cross-world dedicated server workflow passed");
            return;
        }

        if (group != null || checkReceipt != null) {
            awaitSuiteExit(context);
        }
        if (checkReceipt != null) {
            context.runOnClient(c -> checkReceipt.run());
        }
        try (var reopened = save.open()) {
            awaitAxiom(context, reopened.getServer());
            if (workflow.equals("resume")) {
                int prior = previousSave;
                var next = context.computeOnClient(c -> SelectionSaveChecks.save(prior));
                context.waitFor(c -> next.isDone(), 120);
                next.join();
            }
            if (System.getProperty("atelier.test.creative") != null) {
                CreativeTest.resume(context, reopened.getServer());
            } else if (Boolean.getBoolean("atelier.test.liveResume")) {
                LiveResumeTest.run(context, reopened.getServer());
            } else if (selected(group, "conversations")) {
                ConversationTest.restored(context);
                LOGGER.info("Atelier concurrent session and selection restore tests passed");
            } else {
                ResumeTest.resume(context, reopened.getServer());
            }

            context.waitFor(client -> AtelierClient.session().link().idle(), 60);
        }
        if (Boolean.getBoolean("atelier.test.dedicated")) {
            DedicatedTest.run(context);
        }

        LOGGER.info("Atelier river test passed");
    }

    private static void integrated(ClientGameTestContext context, TestSingleplayerContext world) {
        context.runOnClient(client -> AnchorsTest.run(client, RiverFixture.NORTH));
        ConnectionScreenTest.run(context);
        checkRiver(context, world);
        world.getServer().runOnServer(server -> {
            SurveyTest.run(server.overworld());
            SceneDataTest.run(server.getPlayerList().getPlayers().getFirst());
            StampTest.run(server.getPlayerList().getPlayers().getFirst());
            LinksTest.run(server.getPlayerList().getPlayers().getFirst());
            StructuresTest.run(server.getPlayerList().getPlayers().getFirst());
            TerrainTest.run(server.getPlayerList().getPlayers().getFirst());
            RevisionTest.run(server.overworld());
        });

        AxiomBaseline.run(context, world);
        NativeEditTest.run(context, world);
        RemoteSurveyTest.run(context, world);
        HistoryTest.run(context, world);
        CameraTest.run(context, world);
        if (Boolean.getBoolean("atelier.test.profile")) {
            CameraProfile.run(context, world.getServer());
        }

        WorkflowTest.run(context, world);
        placement(context, world);
        ResumeTest.prepare(context, world.getServer());
    }

    private static void placement(ClientGameTestContext context, TestSingleplayerContext world) {
        ChannelTest.run(context, world.getServer());
        context.runOnClient(client -> NativeShapeTest.run());
        BrushTest.run(context, world);
        LargeBuildTest.run(context, world);
        ProviderTest.run(context, world);
    }

    static void awaitAxiom(ClientGameTestContext context, TestServerContext serverContext) {
        for (int i = 0; i < 120; i++) {
            if (serverContext.computeOnServer(server -> !server.getPlayerList().getPlayers().isEmpty()
                    && NativeBatch.canBuild(server.getPlayerList().getPlayers().getFirst()))) {
                LOGGER.info("Atelier test player ready after {} ticks", i);
                return;
            }

            context.waitTick();
        }
        serverContext.runOnServer(server -> {
            var player = server.getPlayerList().getPlayers().getFirst();
            throw new AssertionError("Axiom unavailable: creative=" + player.isCreative()
                    + ", active=" + AxiomServer.canUseAxiom(player)
                    + ", build=" + AxiomServer.hasPermission(player, AxiomPermission.BUILD_SECTION));
        });
    }

    private static void checkRiver(ClientGameTestContext context, TestSingleplayerContext world) {
        world.getServer().runOnServer(server -> checkTerrain(server.overworld()));
        context.runOnClient(client -> checkTerrain(client.level));
    }

    private static void checkTerrain(Level level) {
        if (!level.getBlockState(RiverFixture.NORTH).is(Blocks.GRASS_BLOCK)
                || !level.getBlockState(RiverFixture.SOUTH).is(Blocks.GRASS_BLOCK)
                || !level.getBlockState(new BlockPos(15, 72, 8)).is(Blocks.WATER)
                || level.getBlockState(RiverFixture.WEST) != RiverFixture.TARGET
                || !level.getBlockState(RiverFixture.EAST).isAir()
                || !level.getBlockState(RiverFixture.PROTECTED).is(Blocks.GOLD_BLOCK)) {
            throw new AssertionError("Unexpected river, bank or marker at chunk border");
        }

        for (var pos : BlockBox.of(new BlockPos(13, 65, -2), new BlockPos(17, 67, 18))) {
            if (!level.getBlockState(pos).isAir()) {
                throw new AssertionError("Tunnel obstructed at " + pos);
            }
        }
    }
}
