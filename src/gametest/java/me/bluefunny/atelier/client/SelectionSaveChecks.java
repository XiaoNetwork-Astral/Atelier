package me.bluefunny.atelier.client;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.config.Toml;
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
                checkSavedLimit(limit);
                return tick;
            });
        });
    }

    private static void checkSavedLimit(int limit) {
        var game = Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
        var file = FabricLoader.getInstance().getConfigDir().resolve("atelier/selection-limits.toml")
                .toAbsolutePath().normalize();
        if (!file.startsWith(game)) {
            throw new AssertionError("Selection save checks require configuration inside the game test directory");
        }
        try {
            var config = Toml.read(file);
            var value = config == null ? null : config.get("selectionLimit");
            if (value == null || config.size() != 1 || !value.isJsonPrimitive()
                    || !value.getAsJsonPrimitive().isNumber() || !(value.getAsNumber() instanceof Long number)
                    || number != limit) {
                throw new AssertionError("Selection save did not persist a TOML integer limit of " + limit);
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not read the saved selection limits fixture", failure);
        }
    }

    private static CompletableFuture<JsonObject> submit(int limit, int revision) {
        var request = new JsonObject();
        request.addProperty("op", "save");
        request.addProperty("selectionLimit", limit);
        request.addProperty("revision", revision);
        return AtelierClient.management(request);
    }
}
