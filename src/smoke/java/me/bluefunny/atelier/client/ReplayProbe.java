package me.bluefunny.atelier.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.axiom.ToolBehaviorChecks;
import me.bluefunny.atelier.protocol.Values;

/** Exercise the public read-only rebuild tool and sample its actual world rendering. */
final class ReplayProbe {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private AtelierSession session;
    private MinecraftServer server;
    private UUID playerId;
    private int region;
    private BlockBox row;
    private final Map<BlockPos, BlockState> input = new HashMap<>();
    private CompletableFuture<Origin> fixture;
    private CompletableFuture<Void> restored;
    private CompletableFuture<?> pending;
    private JsonObject history;
    private Frame baseline;
    private long deadline;
    private long expires;
    private int ticks;
    private boolean attemptedPlay;
    private String phase = "setup";
    private AssertionError failure;

    private record Step(String name, BooleanSupplier run) {
    }

    private record Origin(Vec3 position, Vec3 movement, float yaw, float pitch, boolean flying,
            Map<BlockPos, BlockState> states) {
    }

    boolean tick(Minecraft client, AtelierSession active) {
        if (failure != null) {
            if (restored != null) {
                if (!restored.isDone()) {
                    return false;
                }
                try {
                    restored.join();
                } catch (RuntimeException cleanupError) {
                    failure.addSuppressed(cleanupError);
                }
            }
            throw failure;
        }
        try {
            if (deadline == 0) {
                deadline = System.nanoTime() + 30_000_000_000L;
            }
            require(System.nanoTime() - deadline < 0, "Timed out");
            if (fixture == null) {
                if (!ReachProbe.prepareWorld(client)) {
                    return false;
                }
                session = active;
                start(client);
            }
            ++ticks;
            if (pending != null) {
                if (!pending.isDone()) {
                    return false;
                }
                pending.join();
                pending = null;
            }
            if (steps.isEmpty()) {
                return true;
            }
            var step = steps.getFirst();
            phase = step.name();
            if (step.run().getAsBoolean()) {
                steps.removeFirst();
            }
            return false;
        } catch (RuntimeException | AssertionError error) {
            failure = new AssertionError("Rebuild playback probe: " + phase, error);
            if (attemptedPlay) {
                try {
                    cancel();
                } catch (RuntimeException cleanupError) {
                    failure.addSuppressed(cleanupError);
                }
            }
            if (fixture != null && restored == null) {
                restore();
            }
            if (region != 0) {
                releaseRegion();
            }
            return false;
        }
    }

    private void start(Minecraft client) {
        server = client.getSingleplayerServer();
        require(session.ready(), "Expected the active selection conversation");
        require(client.player.isCreative() && AtelierClient.workLevel() == client.level
                && client.gui.screen() == null && !client.gui.hud.isHidden(),
                "Expected a visible creative work world: creative=" + client.player.isCreative()
                        + ", screen=" + client.gui.screen() + ", hidden=" + client.gui.hud.isHidden());
        require(!session.design().hasDraft(), "Expected an idle design");
        playerId = client.player.getUUID();
        var center = client.player.blockPosition().north(5);
        row = BlockBox.of(center.west(), center.east());
        input.put(center.west(), Blocks.STONE.defaultBlockState());
        input.put(center, Blocks.STRUCTURE_BLOCK.defaultBlockState());
        input.put(center.east(), Blocks.DIRT.defaultBlockState());
        // Keep moving clouds and distant mobs out of the pixel comparison. The backdrop is
        // outside the tool's three-cell workspace and must survive playback unchanged.
        var backdrop = ToolBehaviorChecks.material("black_concrete");
        for (var p : BlockPos.betweenClosed(center.offset(-4, 0, -2), center.offset(4, 3, -2))) {
            input.put(p.immutable(), backdrop);
        }
        float yaw = client.player.getYRot();
        float pitch = client.player.getXRot();
        fixture = server.submit(() -> install(yaw, pitch));
        pending = fixture;

        await("receive world states at the original camera position", () -> {
            var origin = fixture.join();
            return client.player.position().distanceToSqr(origin.position) < .0001
                    && client.player.getAbilities().flying == origin.flying
                    && matches(client.level, input);
        });
        // Aim before creating the selection: briefly targeting its far wall opens a fading card
        // that changes the same pixels as the right-hand outline.
        step("aim at the structure seed", () -> client.player.lookAt(EntityAnchorArgument.Anchor.EYES,
                Vec3.atCenterOf(center)));
        waitFrames("allow the camera and new blocks to render");
        step("create the visible project for history comparison", () -> {
            var anchors = session.anchors();
            require(anchors.add(center.offset(-5, -3, -2)), "Could not create the replay selection");
            region = anchors.lastId();
            require(anchors.extend(center.offset(5, 3, 7)), "Could not enclose the camera and replay row");
            pending = session.accessReady();
        });
        step("read initial construction history", () -> pending = history().thenAccept(initial -> history = initial));
        await("let prior construction notices finish", () -> client.gui.screen() == null && !client.gui.hud.isHidden()
                && session.workspace().notices().hudBounds(client.getWindow().getGuiScaledWidth()) == null);
        step("sample unlit world", () -> pending = frame(client, "baseline").thenAccept(image -> baseline = image));
        step("play slow replay", () -> pending = play(.05));
        waitFrames("allow the first slow flash to render");
        step("check that only the two sides illuminate", () -> pending = frame(client, "two-sides")
                .thenAccept(image -> baseline.checkFlashes(image, true)));
        step("cancel active replay", () -> pending = cancel().thenAccept(reply -> require(
                reply.get("local").getAsBoolean() && reply.get("cancelled").getAsBoolean(), reply)));
        waitFrames("allow the cancelled frame to clear");
        step("verify that cancellation clears both outlines", () -> pending = frame(client, "cancelled")
                .thenAccept(image -> baseline.checkFlashes(image, false)));
        step("verify server input after cancellation", () -> pending = server.submit(this::unchanged));
        step("play short replay", () -> pending = play(.5));
        waitFrames("allow the first short flash to render");
        step("verify the short replay becomes visible", () -> pending = frame(client, "short")
                .thenAccept(image -> baseline.checkFlashes(image, true)));
        await("wait for natural expiry", () -> System.nanoTime() - expires >= 0);
        waitFrames("allow expiry to clear normal rendering");
        step("verify expiry before sending any cancellation", () -> pending = frame(client, "expired")
                .thenAccept(image -> baseline.checkFlashes(image, false)));
        step("query cancellation after expiry", () -> pending = cancel().thenAccept(reply -> require(
                reply.get("local").getAsBoolean() && !reply.get("cancelled").getAsBoolean(), reply)));
        step("compare construction history", () -> pending = history().thenAccept(after -> require(
                history.get("actionCount").equals(after.get("actionCount"))
                        && history.get("history").equals(after.get("history")),
                after)));
        step("verify no design was staged", () -> require(!session.design().hasDraft(), "Playback staged a design"));
        step("verify server input after expiry", () -> pending = server.submit(this::unchanged));
        step("release the replay selection", this::releaseRegion);
        step("restore the world and player", () -> {
            restore();
            pending = restored;
        });
        await("receive restored blocks, flight and view", () -> {
            var before = fixture.join();
            return client.player.position().distanceToSqr(before.position) < .25
                    && client.player.getAbilities().flying == before.flying
                    && Math.abs(Math.IEEEremainder(client.player.getYRot() - before.yaw, 360)) < .01
                    && Math.abs(client.player.getXRot() - before.pitch) < .01
                    && matches(client.level, before.states);
        });
    }

    private Origin install(float yaw, float pitch) {
        var player = owner();
        var world = server.overworld();
        var states = new HashMap<BlockPos, BlockState>();
        for (var p : input.keySet()) {
            var state = world.getBlockState(p);
            require(state.isAir(), "Replay fixture is not empty: " + p + " " + state);
            states.put(p, state);
        }
        var origin = new Origin(player.position(), player.getDeltaMovement(), yaw, pitch, player.getAbilities().flying,
                states);
        try {
            setCells(input);
            return origin;
        } catch (RuntimeException | AssertionError setupError) {
            restore(origin);
            throw setupError;
        }
    }

    private ServerPlayer owner() {
        var player = server.getPlayerList().getPlayer(playerId);
        require(player != null && player.level() == server.overworld(), "Replay owner left the work world");
        return player;
    }

    private static boolean matches(Level level, Map<BlockPos, BlockState> states) {
        for (var entry : states.entrySet()) {
            if (level.getBlockState(entry.getKey()) != entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    private void setCells(Map<BlockPos, BlockState> states) {
        var level = server.overworld();
        states.forEach((pos, state) -> level.setBlock(pos, state, FLAGS));
    }

    private void unchanged() {
        require(matches(server.overworld(), input), "Playback changed the server input or backdrop");
        var before = fixture.join();
        var player = owner();
        require(player.position().distanceToSqr(before.position) < .0001
                && player.getAbilities().flying == before.flying, "Replay changed the camera station");
    }

    private void restore() {
        restored = fixture.thenCompose(origin -> server.submit(() -> restore(origin)));
    }

    private void restore(Origin origin) {
        setCells(origin.states);
        var player = owner();
        var pos = origin.position;
        require(player.teleportTo(server.overworld(), pos.x, pos.y, pos.z, Set.of(), origin.yaw, origin.pitch, true),
                "Could not restore the player's position and view");
        player.setDeltaMovement(origin.movement);
        player.getAbilities().flying = origin.flying;
        player.onUpdateAbilities();
    }

    private CompletableFuture<Void> play(double speed) {
        attemptedPlay = true;
        var args = Values.box(row);
        args.addProperty("op", "rebuild");
        args.addProperty("source", "world");
        var config = json("{'mode':'play','startDelay':0,'differentBlockDelay':0,'randomExtraDelay':0,'seed':7}");
        config.addProperty("speed", speed);
        args.add("config", config);
        return tool("atelier_axiom_query", args).thenAccept(reply -> {
            double duration = reply.get("duration").getAsDouble();
            require(reply.get("local").getAsBoolean() && reply.get("blocks").getAsInt() == 2
                    && reply.get("seed").getAsInt() == 7 && Math.abs(duration - .65 / speed) < 1e-9
                    && !reply.has("data") && !reply.has("action"), reply);
            expires = System.nanoTime() + Math.round(duration * 1e9);
        });
    }

    private CompletableFuture<JsonObject> cancel() {
        return tool("atelier_axiom_query", json("{'op':'rebuild','config':{'mode':'cancel'}}"));
    }

    private CompletableFuture<JsonObject> history() {
        var args = json("{'op':'history'}");
        args.addProperty("region", region);
        return tool("atelier_project", args);
    }

    private void releaseRegion() {
        var anchors = session.anchors();
        anchors.removeAnchor(anchors.find(region));
        require(anchors.find(region) == null, "Could not release the replay selection");
        region = 0;
        pending = session.accessReady();
    }

    private CompletableFuture<JsonObject> tool(String name, JsonObject args) {
        return session.invoke(name, args).thenApply(reply -> {
            require(!reply.has("isError"), reply);
            var result = json(reply.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
            require(!result.has("error"), result);
            return result;
        });
    }

    private void waitFrames(String name) {
        var earliest = new int[1];
        await(name, () -> {
            if (earliest[0] == 0) {
                earliest[0] = ticks + 3;
            }
            return ticks >= earliest[0];
        });
    }

    private void step(String name, Runnable run) {
        await(name, () -> {
            run.run();
            return true;
        });
    }

    private void await(String name, BooleanSupplier run) {
        steps.addLast(new Step(name, run));
    }

    private static CompletableFuture<Frame> frame(Minecraft client, String name) {
        var result = new CompletableFuture<Frame>();
        Screenshot.takeScreenshot(client.gameRenderer.mainRenderTarget(), image -> {
            try (image) {
                var dir = Files.createDirectories(Path.of("verification"));
                image.writeToFile(dir.resolve("atelier-replay-" + name + ".png"));
                result.complete(Frame.read(image));
            } catch (IOException | RuntimeException | AssertionError error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    private record Frame(int radius, int height, int seedBand, int sideBand, int[] pixels) {
        private static Frame read(NativeImage image) {
            int size = image.getHeight();
            int radius = Math.min(image.getWidth() / 2, size / 3);
            int height = size / 7 * 2;
            int x0 = image.getWidth() / 2 - radius;
            int y0 = size / 2 - height / 2;
            var pixels = new int[2 * radius * height];
            int index = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < 2 * radius; x++) {
                    pixels[index++] = image.getPixel(x0 + x, y0 + y);
                }
            }
            return new Frame(radius, height, size * 4 / 100, size * 9 / 100, pixels);
        }

        private void checkFlashes(Frame current, boolean expected) {
            require(radius == current.radius && height == current.height, "Replay frame was resized");
            int left = 0, seed = 0, right = 0;
            for (int i = 0; i < pixels.length; i++) {
                int before = pixels[i];
                int now = current.pixels[i];
                int green = now >>> 8 & 255;
                int blue = now & 255;
                if (green < 175 || blue < 195 || green - (before >>> 8 & 255) < 25 || blue - (before & 255) < 25) {
                    continue;
                }
                // Ignore where the two neighboring boxes share the seed's projected side edges.
                int x = i % (radius * 2) - radius;
                if (x < -sideBand) {
                    left++;
                } else if (x > sideBand) {
                    right++;
                } else if (Math.abs(x) <= seedBand) {
                    seed++;
                }
            }
            require(seed <= 2 && (expected ? left >= 8 && right >= 8 : left <= 2 && right <= 2),
                    "Unexpected highlight pixels (left/seed/right): " + left + "/" + seed + "/" + right);
        }
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static void require(boolean condition, Object detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
