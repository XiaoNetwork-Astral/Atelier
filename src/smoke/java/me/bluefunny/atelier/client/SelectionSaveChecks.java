package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.protocol.Values;

public final class SelectionSaveChecks {
    private SelectionSaveChecks() {
    }

    /** Exercise the registered manager; a replacement server starts with a younger tick clock. */
    public static CompletableFuture<Integer> save(int previousTick) {
        var get = new JsonObject();
        get.addProperty("op", "get");
        return AtelierClient.management(get).thenCompose(settings -> {
            int tick = Minecraft.getInstance().getSingleplayerServer().getTickCount();
            if (tick >= previousTick || !settings.has("selectionLimit")) {
                throw new AssertionError("Expected a younger server and current selection settings: " + tick
                        + " after " + previousTick + ", " + settings);
            }
            int limit = settings.get("selectionLimit").getAsInt();
            int revision = settings.get("revision").getAsInt();
            var saved = submit(limit, revision);
            var stale = submit(limit, revision);
            var early = submit(limit, revision + 1);
            return CompletableFuture.allOf(saved, stale, early).thenApply(ignored -> {
                var reply = saved.join();
                if (!reply.has("revision") || reply.get("revision").getAsInt() != revision + 1
                        || reply.get("selectionLimit").getAsInt() != limit
                        || !"revision_conflict".equals(Values.text(stale.join(), "code", ""))
                        || !"rate_limited".equals(Values.text(early.join(), "code", ""))) {
                    throw new AssertionError("Save, revision or clock isolation failed: " + reply + "; "
                            + stale.join() + "; " + early.join());
                }
                return tick;
            });
        });
    }

    private static CompletableFuture<JsonObject> submit(int limit, int revision) {
        var request = new JsonObject();
        request.addProperty("op", "save");
        request.addProperty("selectionLimit", limit);
        request.addProperty("revision", revision);
        return AtelierClient.management(request);
    }
}
