package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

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

        var result = reply == null ? new JsonObject() : reply.join();
        switch (stage++) {
            case 0 -> {
                TestWorld.resume(client);
                reply = server.submit(() -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    require(player.isCreative() && player.getAbilities().mayfly, "Missing creative flight");
                    player.getAbilities().flying = false;
                    player.onUpdateAbilities();
                    return new JsonObject();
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
                    return new JsonObject();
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
                    return new JsonObject();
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
}
