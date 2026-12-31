package me.bluefunny.atelier.test;

import java.util.List;
import java.util.Properties;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.Workspace;

/** Captures a fixed End view with and without the native overlays. The PNGs are manual comparisons. */
public final class ShaderTrial {
    private static final String ACTION = "shader-trial-preview";
    private static final int READY_TICKS = 400;
    private static final Vec3 FEET = new Vec3(583.5, 149, -34.5);
    private static final Vec3 EYE = FEET.add(0, 1.62, 0);
    private static final BlockBox SELECTION = box(576, 145, -14, 590, 156, -8);
    private static final BlockBox BUILD = box(577, 147, -12, 587, 154, -12);
    private static final List<Panel> PANELS = List.of(
            new Panel(box(576, 145, -19, 580, 154, -19), Blocks.POLISHED_BLACKSTONE, Blocks.LIGHT_GRAY_CONCRETE),
            new Panel(box(582, 144, 0, 591, 151, 0), Blocks.BLACK_CONCRETE, Blocks.SEA_LANTERN),
            new Panel(box(589, 147, -12, 590, 152, -12), Blocks.QUARTZ_BLOCK, Blocks.ORANGE_CONCRETE));
    private static final List<String> DISPLAY_KEYS = List.of("hideRegions", "hideProjection", "throughBlocks");
    private static FrameGate gate;

    private record Panel(BlockBox area, Block first, Block second) {
        Block material(BlockPos pos) {
            int x = (pos.getX() - area.min().getX()) / 2;
            int y = (pos.getY() - area.min().getY()) / 2;
            return (x + y) % 2 == 0 ? first : second;
        }
    }

    private static final class FrameGate {
        final long earliest;
        final int minimum;
        int frames;
        boolean settled;

        FrameGate(int minimum, long millis) {
            this.minimum = minimum;
            earliest = System.nanoTime() + millis * 1_000_000L;
        }
    }

    static {
        WorldRenderEvents.END.register(render -> {
            var await = gate;
            if (await != null && cameraMatches(render.camera())) {
                await.settled = ++await.frames >= await.minimum && System.nanoTime() >= await.earliest;
            }
        });
    }

    private ShaderTrial() {
    }

    public static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var display = context.computeOnClient(client -> WindowTest.renderer());
        var settings = settings(session.workspace());
        var saved = new Properties();
        boolean guiWasHidden = context.computeOnClient(client -> {
            require(client.getSingleplayerServer() != null && client.level != null
                    && Level.OVERWORLD.equals(client.level.dimension()), "Shader trial needs a new integrated world");
            require(client.options.getCameraType() == CameraType.FIRST_PERSON, "Shader trial needs first-person view");
            require(anchors.size() == 0 && session.design().size() == 0, "Shader trial needs a clean Atelier session");
            for (String key : DISPLAY_KEYS) {
                if (settings.containsKey(key)) {
                    saved.put(key, settings.get(key));
                }
            }
            return client.options.hideGui;
        });

        try {
            server.runOnServer(game -> {
                var players = game.getPlayerList().getPlayers();
                var end = game.getLevel(Level.END);
                require(players.size() == 1 && end != null, "Shader trial needs one player and the End");
                var player = players.getFirst();
                require(player.getAbilities().instabuild && player.getAbilities().mayfly
                        && player.getAbilities().invulnerable, "Shader trial needs a creative player");
                player.getAbilities().flying = true;
                require(player.teleportTo(end, FEET.x, FEET.y, FEET.z, Set.of(), 0, 0, false),
                        "Could not enter the End for the shader trial");
                player.onUpdateAbilities();
                player.setDeltaMovement(Vec3.ZERO);
            });

            context.waitFor(client -> inView(client) && chunksPresent(client.level) && session.usageAllowed(),
                    READY_TICKS);
            server.runOnServer(game -> {
                var end = game.getLevel(Level.END);
                require(end != null && chunksPresent(end), "End fixture chunks did not load on the server");
                require(end.isInWorldBounds(SELECTION.min()) && end.isInWorldBounds(SELECTION.max())
                        && end.isInWorldBounds(BlockPos.containing(FEET)), "Shader trial exceeds the End build height");
                requireAir(end, BUILD);
                for (var panel : PANELS) {
                    require(end.isInWorldBounds(panel.area().min()) && end.isInWorldBounds(panel.area().max()),
                            "Shader trial panel exceeds the End build height: " + panel.area());
                    requireAir(end, panel.area());
                }
                for (var panel : PANELS) {
                    for (var pos : panel.area()) {
                        if (!end.setBlock(pos, panel.material(pos).defaultBlockState(), Block.UPDATE_CLIENTS)) {
                            throw new AssertionError("Could not place shader trial backdrop at " + pos);
                        }
                    }
                }
            });
            context.runOnClient(client -> {
                // Override only the live renderer's preferences; the normal setters persist them.
                settings.setProperty("hideRegions", "false");
                settings.setProperty("hideProjection", "false");
                settings.setProperty("throughBlocks", "false");
                client.options.hideGui = true;
                require(session.workspace().showRegions() && session.design().projectionVisible(),
                        "Shader trial overlays are disabled");
            });
            context.waitFor(client -> inView(client) && panelsReady(client), READY_TICKS);

            // Give the End shader several complete frames at the final framing and exposure.
            capture(context, "01-baseline", 8, 1000);
            context.runOnClient(client -> {
                settings.setProperty("throughBlocks", "true");
                require(session.workspace().throughBlocks() && anchors.add(SELECTION.min())
                        && anchors.extend(SELECTION.max()) && anchors.entries().size() == 1
                        && anchors.entries().getFirst().bounds().equals(SELECTION)
                        && Level.END.location().toString().equals(anchors.entries().getFirst().dimension()),
                        "Could not select the End trial bounds");
            });
            capture(context, "02-outline-through", 2, 0);
            context.runOnClient(client -> {
                settings.setProperty("throughBlocks", "false");
                require(!session.workspace().throughBlocks(), "Shader trial could not disable through-block outlines");
            });
            capture(context, "03-outline-depth", 2, 0);

            try {
                context.runOnClient(client -> display.receive(projection(), session.design()));
                // The native reveal runs for at most 460 ms; capture a composited frame after it completes.
                capture(context, "04-preview-depth", 2, 480);
                verifyServer(server);
            } finally {
                context.runOnClient(client -> display.receive(dismissal(), session.design()));
            }
            capture(context, "05-preview-dismissed", 2, 0);
            context.runOnClient(client -> {
                anchors.clear();
                require(anchors.size() == 0, "Could not clear the shader trial selection");
            });
            capture(context, "06-cleared", 2, 0);
            verifyServer(server);
        } finally {
            context.runOnClient(client -> {
                gate = null;
                if (anchors.hasSelection()) {
                    anchors.clear();
                }
                for (String key : DISPLAY_KEYS) {
                    if (saved.containsKey(key)) {
                        settings.put(key, saved.get(key));
                    } else {
                        settings.remove(key);
                    }
                }
                client.options.hideGui = guiWasHidden;
            });
        }
    }

    private static void capture(ClientGameTestContext context, String name, int frames, long millis) {
        context.runOnClient(client -> gate = new FrameGate(frames, millis));
        context.waitFor(client -> gate.settled && inView(client), READY_TICKS);
        GameMeasurements.baseline(context, "end-" + name);
        context.runOnClient(client -> {
            gate = null;
            require(inView(client) && panelsReady(client), "End scene was not ready for " + name);
            requireAir(client.level, BUILD);
        });
        context.takeScreenshot("atelier-end-shader-" + name);
    }

    private static boolean inView(Minecraft client) {
        return client.level != null && Level.END.equals(client.level.dimension()) && client.player != null
                && client.getCameraEntity() == client.player
                && client.options.getCameraType() == CameraType.FIRST_PERSON
                && client.player.getAbilities().flying && client.player.position().distanceToSqr(FEET) < 1e-4
                && client.screen == null && client.getOverlay() == null && !client.isPaused()
                && cameraMatches(client.gameRenderer.getMainCamera());
    }

    private static boolean cameraMatches(Camera camera) {
        return camera != null && camera.getPosition().distanceToSqr(EYE) < 1e-4
                && Math.abs(camera.getYRot()) < .01f && Math.abs(camera.getXRot()) < .01f;
    }

    private static boolean chunksPresent(Level level) {
        // Each panel and the selection fit in one chunk column apiece, all at x-chunk 36.
        return level.hasChunkAt(BlockPos.containing(FEET)) && level.hasChunkAt(SELECTION.min())
                && PANELS.stream().allMatch(panel -> level.hasChunkAt(panel.area().min()));
    }

    private static boolean panelsReady(Minecraft client) {
        if (!chunksPresent(client.level)) {
            return false;
        }
        for (var panel : PANELS) {
            if (!client.levelRenderer.isSectionCompiled(panel.area().min())) {
                return false;
            }
            for (var pos : panel.area()) {
                if (!client.level.getBlockState(pos).is(panel.material(pos))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void verifyServer(TestServerContext server) {
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            require(Level.END.equals(player.level().dimension()) && player.getAbilities().flying
                    && player.getAbilities().invulnerable
                    && player.position().distanceToSqr(FEET) < 1e-4
                    && Math.abs(player.getYRot()) < .01f && Math.abs(player.getXRot()) < .01f,
                    "Shader trial server player left the fixed End view");
            requireAir(player.level(), BUILD);
            for (var panel : PANELS) {
                for (var pos : panel.area()) {
                    if (!player.level().getBlockState(pos).is(panel.material(pos))) {
                        throw new AssertionError("Shader trial changed the opaque fixture at " + pos);
                    }
                }
            }
        });
    }

    private static JsonObject projection() {
        var event = new JsonObject();
        event.addProperty("action", ACTION);
        event.addProperty("design", ACTION);
        event.addProperty("phase", "preview");
        var cells = new JsonArray();
        int quartz = Block.getId(Blocks.QUARTZ_BLOCK.defaultBlockState());
        int orange = Block.getId(Blocks.ORANGE_CONCRETE.defaultBlockState());
        int air = Block.getId(Blocks.AIR.defaultBlockState());
        for (var pos : BUILD) {
            var cell = new JsonArray();
            cell.add(pos.getX());
            cell.add(pos.getY());
            cell.add(pos.getZ());
            cell.add((pos.getX() - BUILD.min().getX()) / 3 % 2 == 0 ? quartz : orange);
            cell.add(air);
            cells.add(cell);
        }
        event.addProperty("planned", cells.size());
        event.add("cells", cells);
        return event;
    }

    private static JsonObject dismissal() {
        var event = new JsonObject();
        event.addProperty("dismiss", ACTION);
        return event;
    }

    private static Properties settings(Workspace workspace) {
        return (Properties) ownField(Workspace.class, workspace, "settings");
    }

    private static Object ownField(Class<?> owner, Object object, String name) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(object);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not access Atelier trial hook " + name, failure);
        }
    }

    private static BlockBox box(int x, int y, int z, int x2, int y2, int z2) {
        return BlockBox.of(new BlockPos(x, y, z), new BlockPos(x2, y2, z2));
    }

    private static void requireAir(Level level, BlockBox bounds) {
        for (var pos : bounds) {
            if (!level.getBlockState(pos).isAir()) {
                throw new AssertionError("Shader trial expected air at " + pos);
            }
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
