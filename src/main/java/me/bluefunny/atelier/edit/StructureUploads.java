package me.bluefunny.atelier.edit;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;

/** Uploads belong to one player and dimension. Nothing is staged before the final packet. */
public final class StructureUploads {
    private static final class Upload {
        final JsonObject parameters;
        final BuildPlan.Import draft = new BuildPlan.Import();
        long expires;
        int next;

        Upload(JsonObject parameters) {
            this.parameters = parameters;
        }
    }

    private final Map<UUID, Upload> incoming = new HashMap<>();

    public void expire(long now) {
        incoming.values().removeIf(x -> now >= x.expires);
    }

    public void stop(String conversation) {
        incoming.values().removeIf(x -> conversation.isEmpty()
                || conversation.equals(Values.required(x.parameters, "conversation")));
    }

    public BuildPlan receive(ServerPlayer player, JsonObject args, JsonObject parameters) {
        var request = Values.id(args, "request");
        int part = Values.integer(args, "partIndex", 0, 0, Integer.MAX_VALUE);
        var pending = incoming.remove(request);
        parameters.remove("data");
        parameters.remove("partAt");
        parameters.remove("partIndex");
        parameters.remove("lastPart");
        if (parameters.toString().length() > AtelierPackets.MAX_ARGUMENTS_LENGTH) {
            throw new IllegalArgumentException("Too many structure options");
        }

        Values.id(parameters, "conversation");
        if (pending == null && part == 0 && incoming.size() < 4) {
            pending = new Upload(parameters);
        }
        if (pending == null || part != pending.next || !pending.parameters.equals(parameters)) {
            throw new IllegalArgumentException("Invalid or expired structure transfer. Retry the import.");
        }

        var page = args.deepCopy();
        page.add("at", Values.point(Values.point(args, "partAt")));
        pending.draft.append(Structures.decode(player, page));
        if (Values.flag(args, "lastPart", false)) {
            return pending.draft.finish(parameters);
        }

        pending.expires = WorkOrigin.level(player).getGameTime() + 1200;
        pending.next++;
        incoming.put(request, pending);
        return null;
    }
}
