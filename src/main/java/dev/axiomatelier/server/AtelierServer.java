package dev.axiomatelier.server;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import dev.axiomatelier.edit.BuildPlan;
import dev.axiomatelier.edit.Stamp;
import dev.axiomatelier.edit.Structures;
import dev.axiomatelier.edit.Terrain;
import dev.axiomatelier.network.AtelierPackets;
import dev.axiomatelier.protocol.Values;
import dev.axiomatelier.survey.SceneData;

public final class AtelierServer {
    private final Map<ServerLevel, Map<UUID, Worksite>> worlds = new HashMap<>();

    public void register() {
        AtelierPackets.register();
        ServerChunkEvents.CHUNK_LOAD.register(SiteMarks::loaded);
        ServerChunkEvents.CHUNK_UNLOAD.register(SiteMarks::unloaded);
        ServerPlayNetworking.registerGlobalReceiver(AtelierPackets.REQUEST_TYPE,
                (packet, context) -> receive(context.player(), packet));
        ServerTickEvents.END_WORLD_TICK.register(level -> {
            var sites = worlds.get(level);
            if (sites != null) {
                sites.values().forEach(Worksite::tick);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            for (var sites : worlds.values()) {
                var site = sites.get(handler.player.getUUID());
                if (site != null) {
                    site.stop("Disconnected");
                }
            }
        });
        ServerWorldEvents.UNLOAD.register((server, level) -> {
            var sites = worlds.remove(level);
            if (sites != null) {
                sites.values().forEach(site -> site.stop("World closed"));
            }
        });
    }

    private void receive(ServerPlayer player, AtelierPackets.Request request) {
        var level = player.level();
        CompletableFuture<JsonObject> result;
        try {
            if (!level.dimension().location().equals(request.dimension())) {
                throw new IllegalStateException("Player changed dimension");
            }
            var args = JsonParser.parseString(request.arguments()).getAsJsonObject();
            result = dispatch(player, request.tool(), args);
        } catch (RuntimeException failure) {
            result = CompletableFuture.failedFuture(failure);
        }
        result.whenComplete((reply, failure) -> {
            if (player.hasDisconnected() || player.level() != level) {
                return;
            }
            String json = (failure == null ? reply : failed(failure)).toString();
            if (json.length() > 200_000) {
                json = Values.error("Split this request into smaller regions").toString();
            }
            ServerPlayNetworking.send(player, new AtelierPackets.Reply(request.id(), json));
        });
    }

    private CompletableFuture<JsonObject> dispatch(ServerPlayer player, String tool, JsonObject args) {
        return switch (tool) {
            case "scene" -> SceneData.read(player, args);
            case "atelier_survey" -> site(player).measure(player, args);
            case "atelier_build" -> site(player).submit(player, args,
                    () -> CompletableFuture.completedFuture(BuildPlan.parse(player.level(), args)));
            case "atelier_stamp" -> site(player).submit(player, args, () -> Stamp.plan(player, args));
            case "atelier_terrain" -> site(player).submit(player, args, () -> Terrain.plan(player, args));
            case "structure_export" -> Structures.export(player, args);
            case "structure_import" -> {
                // Project history keeps the file reference but never embeds the transported structure.
                var parameters = args.deepCopy();
                parameters.remove("data");
                if (parameters.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
                    throw new IllegalArgumentException("Too many structure options");
                }
                yield site(player).submit(player, parameters,
                        () -> CompletableFuture.completedFuture(Structures.importPlan(player, args)));
            }
            case "atelier_action" -> CompletableFuture.completedFuture(site(player).action(player, args));
            case "atelier_project" -> CompletableFuture.completedFuture(site(player).project(player, args));
            default -> throw new IllegalArgumentException("The server does not support this tool");
        };
    }

    private Worksite site(ServerPlayer player) {
        return worlds.computeIfAbsent(player.level(), level -> new HashMap<>())
                .computeIfAbsent(player.getUUID(), ignored -> new Worksite(player));
    }

    private static JsonObject failed(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            return Values.error(failure.getMessage());
        }
        return Values.error("Unable to complete request. Check the tool parameters and survey the area again.");
    }
}
