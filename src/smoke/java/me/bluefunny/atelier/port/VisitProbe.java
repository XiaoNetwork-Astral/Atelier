package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

/** A high, entirely unsupported selection in the disposable flat world. */
final class VisitProbe {
    private CompletableFuture<JsonObject> reply;
    private int stage;
    private int waiting;

    boolean tick(Minecraft client) {
        var session = AtelierClient.session();
        var server = client.getSingleplayerServer();
        if (reply != null && !reply.isDone()) {
            return false;
        }
        if (stage == 3 && (!client.player.getAbilities().flying || client.player.getY() < 100) && ++waiting < 40) {
            return false;
        }

        var result = reply == null ? null : reply.join();
        switch (stage++) {
            case 0 -> {
                TestWorld.resume(client);
                reply = server.submit(() -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    require(player.isCreative() && player.getAbilities().mayfly, "Missing creative flight");
                    player.getAbilities().flying = false;
                    player.onUpdateAbilities();
                    return null;
                });
            }

            case 1 -> reply = session.link().call("selection_visit", destination());
            case 2 -> {
                require("unsafe".equals(Values.text(result, "error", "")), "Grounded player in void: " + result);
                reply = server.submit(() -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    player.getAbilities().flying = true;
                    player.onUpdateAbilities();
                    player.teleportTo(.5, 145, .5);
                    return null;
                });
            }

            case 3 -> {
                require(client.player.getAbilities().flying, "Flight cleared before visit");
                reply = session.link().call("selection_visit", destination());
            }
            case 4 -> {
                require(Values.flag(result, "visited", false), "Flight denied: " + result);
                reply = server.submit(() -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    require(player.getAbilities().flying && player.blockPosition().equals(new BlockPos(0, 160, -35)),
                            "Did not hover at side center: " + player.position());
                    return null;
                });
            }

            default -> {
                return true;
            }
        }
        return false;
    }

    private static JsonObject destination() {
        var request = Values.box(BlockBox.of(new BlockPos(-32, 100, -32), new BlockPos(32, 220, 32)));
        request.addProperty("dimension", "minecraft:overworld");
        return request;
    }

    static final class Picker {
        private final ClientLevel home;
        private final String peer;
        private CompletableFuture<JsonObject> reply;
        private FeedbackWindows windows;
        private boolean returning;
        private int transferTicks;

        Picker(Minecraft client, String lease, String peer) {
            home = client.level;
            require(!ScratchSpace.isScratch(home.dimension()) && AtelierClient.workLevel() == home,
                    "Expected the original world before visiting a draft");
            this.peer = peer;

            var args = new JsonObject();
            args.addProperty("op", "visitDraft");
            args.addProperty("lease", lease);
            reply = AtelierClient.scratch(args);
        }

        boolean tick(Minecraft client) {
            var world = client.level;
            var work = AtelierClient.workLevel();
            if ((returning || windows == null) && ++transferTicks >= 360) {
                var screen = TestWorld.screen(client);
                throw new AssertionError("Picker transfer stalled: returning=" + returning + ", reply=" + reply.isDone()
                        + ", spectator=" + client.player.isSpectator() + ", scratch="
                        + ScratchSpace.isScratch(world.dimension())
                        + ", home=" + (work == home) + ", current=" + (work == world)
                        + ", screen=" + (screen == null ? "gameplay" : screen.getClass().getSimpleName()));
            }
            if (returning) {
                if (!reply.isDone()) {
                    return false;
                }
                var result = reply.join();
                require(!result.has("error"), "Draft return failed: " + result);
                return world.dimension().equals(home.dimension()) && work == world
                        && AtelierClient.inWorkLevel(home) && !client.player.isSpectator();
            }

            boolean visiting = ScratchSpace.isScratch(world.dimension()) && work == home && client.player.isSpectator();
            if (windows == null) {
                if (!reply.isDone()) {
                    return false;
                }
                var result = reply.join();
                require(!result.has("error") && Values.flag(result, "allowed", false)
                        && Values.flag(result, "admin", false), "Draft visit denied: " + result);
                if (!visiting || TestWorld.screen(client) != null) {
                    return false;
                }
                windows = new FeedbackWindows();
            }

            require(visiting, "Left the scratch dimension during the picker check");
            if (windows.checkPlayerPicker(client, peer)) {
                var args = new JsonObject();
                args.addProperty("op", "back");
                reply = AtelierClient.scratch(args);
                returning = true;
                transferTicks = 0;
            }
            return false;
        }
    }
}
