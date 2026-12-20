package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

/** Authorize the actual operator. The online owner keeps their selection data and applies guarded edits. */
final class ManagementServer {
    private static final Set<String> OPERATIONS = Set.of("list", "inspect", "visit", "rename", "permission", "remove");
    private record Pending(ServerPlayer actor, ServerPlayer owner, boolean listing, long deadline,
            CompletableFuture<JsonObject> result) {
    }
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("atelier-selections.txt");
    private int limit = load();
    private int revision;
    private long nextSave;

    private int load() {
        try {
            if (!Files.exists(file))
                return 32;
            int value = Integer.parseInt(Files.readString(file).strip());
            if (value >= 0 && value <= 256)
                return value;
            throw new IllegalArgumentException("Expected 0 through 256");
        } catch (RuntimeException | IOException e) {
            LoggerFactory.getLogger("Atelier").warn("Invalid AI selection limit. New AI selections disabled.", e);
            return 0;
        }
    }

    void settings(JsonObject reply) {
        reply.addProperty("selectionLimit", limit);
    }

    private void save(MinecraftServer server, JsonObject args) {
        int value = Values.integer(args, "selectionLimit", -1, 0, 256);
        if (value < 0 || Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision
                || server.getTickCount() < nextSave)
            throw new IllegalStateException("Refresh selection settings");
        try {
            var tmp = Files.createTempFile(file.getParent(), "atelier-selections-", ".tmp");
            try {
                Files.writeString(tmp, value + System.lineSeparator());
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot save selection settings", e);
        }
        revision++;
        nextSave = server.getTickCount() + 3;
        limit = value;
        var event = new JsonObject();
        settings(event);
        for (var p : server.getPlayerList().getPlayers())
            if (ServerPlayNetworking.canSend(p, AtelierPackets.DISPLAY_TYPE))
                ServerPlayNetworking.send(p, new AtelierPackets.Display(event.toString()));
    }

    void tick(MinecraftServer server) {
        var expired = new java.util.ArrayList<Pending>();
        pending.values().removeIf(p -> {
            if (p.deadline > server.getTickCount() && !p.actor.hasDisconnected() && !p.owner.hasDisconnected())
                return false;
            expired.add(p);
            return true;
        });
        expired.forEach(p -> p.result.complete(Values.error("Owner unavailable. Refresh the player list.")));
    }

    private static boolean allowed(ServerPlayer actor, String kind) {
        return kind.equals("scratch")
                ? ScratchPermission.allowed(actor)
                : kind.equals("selection") && ScratchPermission.allowed(actor, "atelier.selection.manage", 4);
    }

    CompletableFuture<JsonObject> handle(ServerPlayer actor, JsonObject args) {
        String op = Values.required(args, "op");
        var reply = new JsonObject();
        var server = actor.level().getServer();
        if (op.equals("response")) {
            var ticket = Values.id(args, "ticket");
            var request = pending.get(ticket);
            if (request == null || request.owner != actor)
                throw new IllegalStateException("No matching management request");
            pending.remove(ticket);
            var data = args.get("data");
            if (request.actor.hasDisconnected() || !allowed(request.actor, "selection")
                    || data == null || !data.isJsonObject() || request.deadline <= server.getTickCount())
                request.result.complete(Values.error("Management session expired"));
            else
                request.result.complete(data.getAsJsonObject());
            return CompletableFuture.completedFuture(reply);
        }
        String kind = Values.text(args, "kind", "selection");
        boolean allowed = allowed(actor, kind);
        reply.addProperty("allowed", allowed);
        if (!allowed)
            return CompletableFuture.completedFuture(reply);
        if (op.equals("players")) {
            var rows = new JsonArray();
            for (var p : server.getPlayerList().getPlayers()) {
                if (!ServerPlayNetworking.canSend(p, AtelierPackets.DISPLAY_TYPE))
                    continue;
                var row = new JsonObject();
                row.addProperty("id", p.getUUID().toString());
                row.addProperty("name", p.getGameProfile().getName());
                rows.add(row);
            }
            reply.add("players", rows);
            return CompletableFuture.completedFuture(reply);
        }
        if (!kind.equals("selection"))
            throw new IllegalArgumentException("Unsupported management request");
        if (op.equals("get") || op.equals("save")) {
            if (op.equals("save"))
                save(server, args);
            settings(reply);
            reply.addProperty("revision", revision);
            return CompletableFuture.completedFuture(reply);
        }
        if (!OPERATIONS.contains(op))
            throw new IllegalArgumentException("Unsupported management operation");
        var owner = server.getPlayerList().getPlayer(Values.id(args, "owner"));
        if (owner == null || !ServerPlayNetworking.canSend(owner, AtelierPackets.DISPLAY_TYPE))
            throw new IllegalStateException("Owner unavailable");
        if (pending.values().stream().anyMatch(
                request -> request.actor == actor && request.owner == owner
                        && request.listing == (op.equals("list") || op.equals("inspect")))
                || pending.values().stream().filter(request -> request.owner == owner).count() >= 8)
            throw new IllegalStateException("Management request in progress");
        var ticket = UUID.randomUUID();
        var packet = new JsonObject();
        packet.addProperty("selectionRequest", ticket.toString());
        packet.addProperty("operator", actor.getGameProfile().getName());
        packet.add("action", args);
        var result = new CompletableFuture<JsonObject>();
        pending.put(ticket, new Pending(actor, owner, (op.equals("list") || op.equals("inspect")),
                server.getTickCount() + 100, result));
        ServerPlayNetworking.send(owner, new AtelierPackets.Display(packet.toString()));
        return result;
    }
}
