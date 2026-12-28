package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.camera.RasterCamera;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.FeedbackProbe;
import me.bluefunny.atelier.client.camera.WorldMesh;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;

/** Exercise both entrypoints and actual server edits without a player installation or an AI provider. */
public final class PortSmoke implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierPortSmoke");
    private final String world = "atelier-test-" + UUID.randomUUID();
    private final long deadline = System.nanoTime() + 180_000_000_000L;
    private boolean started;
    private boolean done;
    private int ticks;
    private CompletableFuture<Void> capture = CompletableFuture.completedFuture(null);
    private CompletableFuture<Boolean> edits;
    private final ScratchProbe scratch = new ScratchProbe();
    private final SimulationProbe simulation = Boolean.getBoolean("atelier.scratchProbe")
            || Boolean.getBoolean("atelier.createProbe")
                    ? new SimulationProbe(Boolean.getBoolean("atelier.createProbe"))
                    : null;
    private boolean scratchComplete;
    private final VisitProbe visit = new VisitProbe();
    private boolean flightChecked;
    private ProjectionProbe stress;
    private GridProbe grid = Boolean.getBoolean("atelier.gridProbe") ? new GridProbe() : null;
    private FeedbackProbe feedback;
    private final RoundTrip trip = new RoundTrip();

    @Override
    public void onInitializeClient() {
        if (!Boolean.getBoolean("atelier.portSmoke")) {
            throw new IllegalStateException("The port test mod belongs only in the isolated verification instance");
        }
        if (Boolean.getBoolean("atelier.projectionStress")) {
            stress = new ProjectionProbe();
            TestWorld.onFrame(stress::frame);
        }

        if (System.getProperty("atelier.peer") != null) {
            ClientTickEvents.END_CLIENT_TICK.register(new PeerProbe()::tick);
        } else {
            ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        }
    }

    private void tick(Minecraft client) {
        if (done) {
            return;
        }
        if (System.nanoTime() >= deadline) {
            throw new AssertionError("Port test timed out at tick " + ticks + ", stage " + trip.stage);
        }
        if (!started) {
            if (!TestWorld.ready(client)) {
                return;
            }

            started = true;
            if (Boolean.getBoolean("atelier.improvedTransparency")) {
                client.options.improvedTransparency().set(true);
            }
            LOGGER.info("Creating disposable flat world");
            TestWorld.create(client, world);
            return;
        }

        var server = client.getSingleplayerServer();
        if (client.level == null || client.player == null || server == null || !TestWorld.ready(client)) {
            return;
        }
        require(world.equals(server.getWorldData().getLevelName()), "Unexpected world");
        if (!capture.isDone()) {
            return;
        }

        capture.join();
        if (ticks < 92) {
            TestWorld.resume(client);
            client.player.setYRot(ticks < 75 ? 0.0F : -90.0F);
            client.player.setXRot(0.0F);
        }

        if (++ticks == 25) {
            capture(client, "world");
        }
        if (ticks < 32) {
            return;
        }
        if (simulation != null) {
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
            case 156 -> click(client, Button.class, "atelier.settings.admin");
            case 166 -> capture(client, "admin");
            case 168 -> click(client, Button.class, "atelier.scratch.perPlayer");
            case 176 -> {
                var screen = TestWorld.screen(client);
                for (int i = 0; i < 20; i++) {
                    screen.mouseScrolled(0, 0, 0, -1);
                }
                click(client, Button.class, "20");
            }
            case 184 -> TestWorld.screen(client).onClose();
            case 196 -> click(client, Button.class, "atelier.api.interface");
            case 208 -> {
                var input = click(client, EditBox.class, "atelier.api.key");
                require(input.isFocused() && input.getValue().isEmpty(), "Expected a fresh API profile");
                TestWorld.type(TestWorld.screen(client), "port-test!");
                require(input.getValue().equals("port-test"), "Failed to type or backspace in an API field");
                LOGGER.info("Settings, mode change and text input passed");
                LOGGER.info("API advanced settings, maximum draft quota and back navigation passed");
            }

            case 220 -> capture(client, "endpoint");
        }
        if (scratchComplete && edits.isDone() && edits.join() && ticks > 226 && !flightChecked && visit.tick(client)) {
            flightChecked = true;
            feedback = new FeedbackProbe();
            LOGGER.info("Safe landing and creative flight passed");
        }

        if (flightChecked && stress != null) {
            if (stress.tick(client, name -> capture(client, name))) {
                stress = null;
            }
            return;
        }
        if (flightChecked && grid != null) {
            if (grid.tick(client, name -> capture(client, name))) {
                grid = null;
            }

            return;
        }
        if (flightChecked
                && feedback.tick(client, screen -> TestWorld.show(client, screen), name -> capture(client, name))) {
            LOGGER.info("Atelier port verification passed");
            done = true;
            client.stop();
        }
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
        capture = writing;
        TestWorld.capture(client, image -> {
            try (image) {
                var dir = Files.createDirectories(Path.of("verification"));
                image.writeToFile(dir.resolve(name + ".png"));
                writing.complete(null);
            } catch (IOException error) {
                writing.completeExceptionally(error);
            }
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
