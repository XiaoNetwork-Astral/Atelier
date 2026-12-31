package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession.Mode;
import me.bluefunny.atelier.client.FeedbackProbe;
import me.bluefunny.atelier.client.camera.WorldMesh;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.port.WorkflowProbe.Scenario;

/** Exercise both entrypoints and actual server edits without a player installation or an AI provider. */
public final class PortSmoke implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPortSmoke");
    private static final long TIMEOUT_NANOS = 180_000_000_000L;
    private String world = "atelier-test-" + UUID.randomUUID();
    private String connectWorld;
    private List<Scenario> scenarios = List.of();
    private WorkflowProbe workflowProbe;
    private Predicate<Minecraft> workflow;
    private Runnable restoreConversationHud;
    private int workflowIndex;
    private boolean workflowComplete;
    private long deadline = System.nanoTime() + TIMEOUT_NANOS;
    private boolean started;
    private boolean done;
    private int ticks;
    private boolean reloadApproved;
    private CompletableFuture<Void> capture = CompletableFuture.completedFuture(null);
    private CompletableFuture<Boolean> permissions;
    private CompletableFuture<Boolean> edits;
    private final ScratchProbe scratch = new ScratchProbe();
    private final SimulationProbe simulation = Boolean.getBoolean("atelier.scratchProbe")
            || Boolean.getBoolean("atelier.createProbe")
                    ? new SimulationProbe(Boolean.getBoolean("atelier.createProbe"),
                            name -> capture(Minecraft.getInstance(), name))
                    : null;
    private final boolean ponderProbe = Boolean.getBoolean("atelier.ponderProbe");
    private PonderProbe ponder;
    private boolean scratchComplete;
    private final VisitProbe visit = new VisitProbe();
    private ProjectionProbe stress;
    private GridProbe grid = Boolean.getBoolean("atelier.gridProbe") ? new GridProbe() : null;
    private FeedbackProbe feedback;
    private final RoundTrip trip = new RoundTrip();

    @Override
    public void onInitializeClient() {
        if (!Boolean.getBoolean("atelier.portSmoke")) {
            throw new IllegalStateException("The port test mod belongs only in the isolated verification instance");
        }
        String requested = System.getProperty("atelier.workflow");
        boolean peer = System.getProperty("atelier.peer") != null;
        boolean projection = Boolean.getBoolean("atelier.projectionStress");
        if (ponderProbe && (peer || requested != null || simulation != null || projection || grid != null)) {
            throw new IllegalArgumentException("The Ponder probe must run alone in a disposable integrated world");
        }
        if (requested != null && (!peer || requested.contains(",")
                || Scenario.INTRO.label.equalsIgnoreCase(requested.strip()))) {
            scenarios = WorkflowProbe.parse(requested);
            if (scenarios.contains(Scenario.INTRO) && (batch() || peer || simulation != null
                    || projection || grid != null)) {
                throw new IllegalArgumentException("The intro workflow must run alone in a disposable game directory");
            }
            if (scenarios.contains(Scenario.CONNECT) && scenarios.getFirst() != Scenario.CONNECT) {
                throw new IllegalArgumentException("The connect workflow must run first in a fresh game directory");
            }
            if (batch() && (peer || simulation != null || projection || grid != null)) {
                throw new IllegalArgumentException("A workflow suite cannot run with peer, scratch, create, "
                        + "projection stress or grid probes");
            }
            if (scenarios.contains(Scenario.CONVERSATIONS)) {
                // Check before the first client tick can join a world or restore a provider.
                requireCleanGameDirectory();
            }
            workflowProbe = new WorkflowProbe();
        }
        if (projection) {
            stress = new ProjectionProbe();
            TestWorld.onFrame(stress::frame);
        }

        if (peer) {
            ClientTickEvents.END_CLIENT_TICK.register(new PeerProbe()::tick);
        } else {
            ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        }
    }

    private boolean batch() {
        return scenarios.size() > 1;
    }

    private Scenario scenario() {
        return scenarios.get(workflowIndex);
    }

    private String workflowPhase() {
        if (!started) {
            return "creating a disposable world";
        }
        if (!capture.isDone() || capture.isCompletedExceptionally() || workflowComplete) {
            return "writing screenshots";
        }
        return workflow == null ? "loading the work world" : "running the scenario";
    }

    private void tick(Minecraft client) {
        if (done) {
            return;
        }
        try {
            if (System.nanoTime() - deadline >= 0) {
                if (ponderProbe) {
                    throw new AssertionError("Atelier Ponder probe timed out "
                            + (ponder == null ? "waiting for the disposable world" : "running the scratch checks"));
                }
                if (!scenarios.isEmpty()) {
                    throw new AssertionError("Atelier workflow " + scenario().label + " timed out while "
                            + workflowPhase() + " at world tick " + ticks);
                }
                throw new AssertionError("Port test timed out at tick " + ticks + ", stage " + trip.stage);
            }
            advance(client);
        } catch (RuntimeException | AssertionError failure) {
            try {
                closeWorkflow();
            } catch (RuntimeException | AssertionError cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (!batch()) {
                throw failure;
            }
            throw new AssertionError("Atelier workflow " + scenario().label + " failed while "
                    + workflowPhase() + " at world tick " + ticks, failure);
        }
    }

    private void advance(Minecraft client) {
        if (!started) {
            if (!TestWorld.ready(client) || batch() && (client.level != null || client.player != null
                    || client.getSingleplayerServer() != null)) {
                return;
            }

            if (ponderProbe || workflowIndex == 0 && !scenarios.isEmpty()
                    && (scenario() == Scenario.CONNECT || scenario() == Scenario.INTRO)) {
                requireCleanGameDirectory();
            }
            started = true;
            if (Boolean.getBoolean("atelier.improvedTransparency")) {
                client.options.improvedTransparency().set(true);
            }
            if (batch()) {
                LOGGER.info("Creating disposable flat world {} for Atelier workflow {}", world, scenario().label);
            } else {
                LOGGER.info("Creating disposable flat world");
            }
            TestWorld.create(client, world);
            return;
        }

        var server = client.getSingleplayerServer();
        if (workflow != null && scenario() == Scenario.PERSIST && server == null && !reloadApproved
                && TestWorld.ready(client) && TestWorld.screen(client) != null
                && TestWorld.screen(client).getTitle()
                        .equals(Component.translatable("selectWorld.backupQuestion.experimental"))) {
            reloadApproved = true;
            click(client, Button.class, "selectWorld.backupJoinSkipButton");
        }
        if (client.level == null || client.player == null || server == null || !TestWorld.ready(client)) {
            return;
        }
        require(world.equals(server.getWorldData().getLevelName()), "Unexpected world");
        if (ponderProbe) {
            TestWorld.resume(client);
            if (ponder == null && AtelierClient.session().usageAllowed() && AtelierClient.workLevel() == client.level) {
                deadline = System.nanoTime() + TIMEOUT_NANOS;
                ponder = PonderProbe.start(client);
            }
            if (ponder != null && ponder.tick()) {
                LOGGER.info("Atelier port verification passed");
                done = true;
                client.stop();
            }
            return;
        }
        if (ticks == 0 && scenarios.isEmpty() && simulation == null && stress == null && grid == null) {
            if (permissions == null) {
                var playerId = client.player.getUUID();
                permissions = server.submit(() -> PermissionProbe.integrated(server, playerId));
            }
            if (!permissions.isDone()) {
                return;
            }

            boolean flying = permissions.join();
            // The initial creative state must not satisfy the restoration check before the mode packets arrive.
            if (client.gameMode.getPreviousPlayerMode() != GameType.SPECTATOR || !client.player.isCreative()
                    || client.player.getAbilities().flying != flying) {
                return;
            }

            LOGGER.info("Integrated owner Atelier permissions passed");
        }
        if (!capture.isDone()) {
            return;
        }

        capture.join();
        if (ticks < (scenarios.isEmpty() ? 92 : 32)) {
            TestWorld.resume(client);
            client.player.setYRot(ticks < 75 ? 0.0F : -90.0F);
            client.player.setXRot(0.0F);
        }

        if (++ticks == 25 && workflowIndex == 0) {
            capture(client, "world");
        }
        if (ticks < 32) {
            return;
        }
        if (!scenarios.isEmpty()) {
            tickWorkflow(client);
            return;
        }
        if (simulation != null) {
            if (ticks == 32) {
                // World creation and mod initialization have their own deadline, before any simulation steps.
                deadline = System.nanoTime() + TIMEOUT_NANOS;
            }
            if (simulation.tick()) {
                LOGGER.info("Atelier port verification passed");
                done = true;
                client.stop();
            }

            return;
        }
        if (ticks == 32) {
            if (Boolean.getBoolean("atelier.improvedTransparency")) {
                require(client.gameRenderer.useImprovedTransparency(), "Improved transparency was not active");
                LOGGER.info("Improved transparency is active");
            }
            PreviewMotionChecks.run();
            var anchor = client.player.blockPosition().offset(-1, 0, 4);
            var anchors = AtelierClient.session().anchors();
            require(anchors.add(anchor) && anchors.extend(anchor.offset(3, 3, 3)), "Selection failed");
            checkCamera(client, anchor);
        }

        if (edits == null || edits.isDone() && !edits.join()) {
            edits = server.submit(() -> trip.step(server.overworld(), server.getPlayerList().getPlayers().getFirst(),
                    null, true));
        }
        if (!scratchComplete && scratch.tick(ticks)) {
            scratchComplete = true;
            LOGGER.info("Scratch packets, redstone lamp and piston passed");
        }

        if (ticks == 75) {
            capture(client, "projection");
        }
        if (ticks == 90) {
            capture(client, "pages");
        }

        if (ticks == 92) {
            TestWorld.settings(client);
        }
        if (ticks == 108) {
            capture(client, "settings");
        }

        switch (ticks) {
            case 120 -> click(client, Button.class, "atelier.modes");
            case 132 -> click(client, Button.class, "atelier.api");
            case 144 -> click(client, Button.class, "atelier.advanced");
            case 150 -> {
                require(!hasButton(client, "atelier.settings.admin") && !hasButton(client, "atelier.management.limit")
                        && !hasButton(client, "atelier.scratch.perPlayer"), "AI advanced contains server settings");
                click(client, Button.class, "atelier.selections");
            }
            case 152 -> {
                revealSetting(client, "atelier.advanced", -1);
                click(client, Button.class, "atelier.advanced");
                require(hasButton(client, "atelier.management.limit") && hasButton(client, "atelier.selection.reach")
                        && !hasButton(client, "atelier.scratch.perPlayer"), "Selection advanced mixed server groups");
            }
            case 156 -> click(client, Button.class, "atelier.scratch.tab");
            case 160 -> {
                require(hasButton(client, "atelier.scratch.manage"), "Draft category not active before advanced");
                click(client, Button.class, "atelier.advanced");
            }
            case 166 -> {
                require(!hasButton(client, "atelier.management.limit"), "Selection setting on draft advanced");
                require(hasButton(client, "atelier.scratch.lifetimeMinutes")
                        && hasButton(client, "atelier.scratch.queueMinutes"), "Missing separate draft clocks");
                capture(client, "draft-advanced");
            }
            case 168 -> revealSetting(client, "atelier.scratch.maxChunks", -1);
            case 171 -> capture(client, "draft-advanced-limits");
            case 173 -> {
                revealSetting(client, "atelier.scratch.perPlayer", 1);
                click(client, Button.class, "atelier.scratch.perPlayer");
            }
            case 176 -> {
                var screen = TestWorld.screen(client);
                for (int i = 0; i < 20; i++) {
                    screen.mouseScrolled(0, 0, 0, -1);
                }
                click(client, Button.class, "20");
            }
            case 184 -> {
                TestWorld.screen(client).onClose();
                require(hasButton(client, "atelier.scratch.manage"), "Draft advanced returned to the wrong category");
            }
            case 190 -> click(client, Button.class, "atelier.tab.ai");
            case 193 -> click(client, Button.class, "atelier.advanced");
            case 196 -> click(client, Button.class, "atelier.api.interface");
            case 208 -> {
                var input = click(client, EditBox.class, "atelier.api.key");
                require(input.isFocused() && input.getValue().isEmpty(), "Expected a fresh API profile");
                TestWorld.type(TestWorld.screen(client), "port-test!");
                require(input.getValue().equals("port-test"), "Failed to type or backspace in an API field");
                LOGGER.info("Settings, mode change and text input passed");
                LOGGER.info("Separate advanced settings, maximum draft quota and back navigation passed");
            }

            case 220 -> capture(client, "endpoint");
        }
        if (feedback == null && scratchComplete && edits.isDone() && edits.join() && ticks > 226
                && visit.tick(client)) {
            feedback = new FeedbackProbe();
            LOGGER.info("Safe landing and creative flight passed");
        }

        if (feedback != null && stress != null) {
            if (stress.tick(client, name -> capture(client, name))) {
                stress = null;
            }
            return;
        }
        if (feedback != null && grid != null) {
            if (grid.tick(client, name -> capture(client, name))) {
                grid = null;
            }

            return;
        }
        if (feedback != null
                && feedback.tick(client, screen -> TestWorld.show(client, screen), name -> capture(client, name))) {
            LOGGER.info("Atelier port verification passed");
            done = true;
            client.stop();
        }
    }

    private void tickWorkflow(Minecraft client) {
        var current = scenario();
        if (workflow == null) {
            if (batch() && (!AtelierClient.session().usageAllowed() || AtelierClient.workLevel() != client.level)) {
                return;
            }
            if (connectWorld != null) {
                var root = AtelierClient.session();
                require(!world.equals(connectWorld) && root.workspace().selectedMode() == Mode.MCP
                        && Mode.MCP.name().equals(root.workspace().selectedProvider()),
                        "The selected MCP mode did not survive joining a different world");
                require(!root.connected() && !root.connecting() && root.activeMode() == null && root.http() == null
                        && root.chatApi() == null && root.planProvider() == null && root.subscriptionLogin() == null
                        && root.conversations().active() == root && root.conversations().all().isEmpty()
                        && root.draft().isEmpty() && root.lines().isEmpty() && !root.stoppable(),
                        "The previous world's connection or history was active in the new world");
                LOGGER.info(
                        "Global MCP choice survived a new world without restoring the previous connection or history");
                connectWorld = null;
            }
            if (batch()) {
                LOGGER.info("Starting Atelier workflow {} in {}", current.label, world);
            }
            if (current == Scenario.CONVERSATIONS) {
                restoreConversationHud = FeedbackWindows.prepareConversationHud(client, AtelierClient.session());
            }
            workflow = workflowProbe.start(current, name -> capture(client, name));
        }
        if (!workflowComplete) {
            workflowComplete = workflow.test(client);
        }
        if (!workflowComplete || !capture.isDone()) {
            return;
        }
        capture.join();
        closeWorkflow();
        LOGGER.info("Atelier workflow {} passed", current.label);
        if (workflowIndex + 1 == scenarios.size()) {
            if (batch()) {
                LOGGER.info("Atelier workflow suite passed");
            }
            done = true;
            client.stop();
            return;
        }

        ++workflowIndex;
        workflow = null;
        workflowComplete = false;
        deadline = System.nanoTime() + TIMEOUT_NANOS;
        var next = scenario();
        if (current == Scenario.CONNECT && next == Scenario.SCOPE) {
            connectWorld = world;
        }
        // This transition observes the persisted choice across worlds, not a reset of that choice.
        if (connectWorld != null || !current.sharesWorldWith(next)) {
            started = false;
            ticks = 0;
            world = "atelier-test-" + UUID.randomUUID();
            client.disconnectWithSavingScreen();
        }
    }

    private void closeWorkflow() {
        if (workflow instanceof IntroProbe intro) {
            intro.close();
        }
        if (restoreConversationHud != null) {
            var restore = restoreConversationHud;
            restoreConversationHud = null;
            restore.run();
        }
    }

    private static void requireCleanGameDirectory() {
        try {
            var loader = FabricLoader.getInstance();
            var game = loader.getGameDir().toRealPath();
            var config = loader.getConfigDir().toAbsolutePath().normalize();
            require(config.equals(game.resolve("config")) && (Files.notExists(config, LinkOption.NOFOLLOW_LINKS)
                    || config.toRealPath().equals(config)),
                    "Smoke requires an unlinked configuration directory inside the disposable game directory");
            var current = AtelierPaths.configuration(config);
            var legacy = AtelierPaths.legacy(config);

            require(Files.notExists(config.resolve("atelier-selections.txt"), LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(config.resolve("atelier-scratch.properties"), LinkOption.NOFOLLOW_LINKS),
                    "Smoke refuses legacy Atelier settings");
            // The Atelier entrypoints write these defaults before the first client tick.
            var defaults = Set.of(current.resolve("selection-limits.toml"), current.resolve("connection.toml"),
                    current.resolve("interface.toml"), current.resolve("selection.toml"),
                    current.resolve("state/guidance.toml"));
            long startedAt = ManagementFactory.getRuntimeMXBean().getStartTime();
            for (var directory : List.of(current, legacy)) {
                if (!Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                    try (var entries = Files.walk(directory)) {
                        var paths = entries.iterator();
                        while (paths.hasNext()) {
                            var path = paths.next();
                            var attributes = Files.readAttributes(path, BasicFileAttributes.class,
                                    LinkOption.NOFOLLOW_LINKS);
                            require(attributes.isDirectory() && path.toRealPath().equals(path)
                                    || defaults.contains(path) && attributes.isRegularFile()
                                            && attributes.creationTime().toMillis() >= startedAt
                                            && attributes.lastModifiedTime().toMillis() >= startedAt,
                                    "Smoke refuses existing Atelier configuration or history");
                        }
                    }
                }
            }

            var saves = game.resolve("saves");
            if (!Files.notExists(saves, LinkOption.NOFOLLOW_LINKS)) {
                require(Files.isDirectory(saves, LinkOption.NOFOLLOW_LINKS) && saves.toRealPath().equals(saves),
                        "Smoke refuses a linked saves directory");
                try (var worlds = Files.list(saves)) {
                    require(worlds.findAny().isEmpty(), "Smoke refuses existing worlds");
                }
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not check the disposable smoke directory", failure);
        }
    }

    static void revealSetting(Minecraft client, String key, int direction) {
        var screen = TestWorld.screen(client);
        var label = Component.translatable(key);
        for (int i = 0; i <= 20; i++) {
            if (screen.children().stream().anyMatch(child -> child instanceof Button button && button.visible
                    && button.active && button.getMessage().equals(label))) {
                return;
            }
            screen.mouseScrolled(screen.width / 2.0, screen.height / 2.0, 0, direction);
        }
        throw new AssertionError("Unreachable setting: " + key);
    }

    private static boolean hasButton(Minecraft client, String key) {
        var label = Component.translatable(key);
        return TestWorld.screen(client).children().stream()
                .anyMatch(child -> child instanceof Button button && button.getMessage().equals(label));
    }

    private static <T extends AbstractWidget> T click(Minecraft client, Class<T> type, String key) {
        var screen = TestWorld.screen(client);
        String label = Component.translatable(key).getString();
        var target = screen.children().stream().filter(type::isInstance).map(type::cast)
                .filter(widget -> widget.visible && widget.active && widget.getMessage().getString().equals(label))
                .findFirst().orElseThrow(() -> new AssertionError("Unreachable setting " + key));
        require(TestWorld.click(screen, target.getX() + target.getWidth() / 2, target.getY() + target.getHeight() / 2),
                "Click ignored for " + key);
        return target;
    }

    private void capture(Minecraft client, String name) {
        var writing = new CompletableFuture<Void>();
        capture = CompletableFuture.allOf(capture, writing);
        TestWorld.capture(client, image -> {
            try (image) {
                var dir = Files.createDirectories(Path.of("verification"));
                image.writeToFile(dir.resolve(name + ".png"));
            } catch (IOException | RuntimeException | AssertionError error) {
                writing.completeExceptionally(error);
                return;
            }
            writing.complete(null);
        });
    }

    static void checkCamera(Minecraft client, BlockPos pos) {
        var snapshot = new HashMap<BlockPos, BlockState>();
        for (var block : List.of(TestWorld.bed(), Blocks.GRASS_BLOCK, Blocks.WATER, Blocks.LAVA, Blocks.STONE)) {
            var state = block.defaultBlockState();
            var at = pos.east(snapshot.size());
            require(WorldMesh.capture(client.level, Map.of(at, state)).quadCount() > 0, "Empty mesh for " + block);
            snapshot.put(at, state);
        }

        var mesh = WorldMesh.capture(client.level, snapshot);
        var view = new RasterCamera.View(pos.getX() + 2, pos.getY() + 3, pos.getZ() - 4,
                pos.getX() + 2, pos.getY(), pos.getZ(), 60, 0, 128, 96);
        var image = mesh.render(view);
        var empty = new RasterCamera(view).image();
        int pixels = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) != empty.getRGB(x, y)) {
                    pixels++;
                }
            }
        }

        require(pixels > 100, "Empty camera image");
        LOGGER.info("Camera captured {} quads, {} pixels", mesh.quadCount(), pixels);
    }
}
