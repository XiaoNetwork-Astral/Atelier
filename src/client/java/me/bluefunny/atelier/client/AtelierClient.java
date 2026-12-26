package me.bluefunny.atelier.client;

import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientWorldEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.AtelierControls;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.server.ScratchSpace;

public final class AtelierClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    private static final AtelierSession SESSION = new AtelierSession();

    private static final ServerLink ADMIN = new ServerLink();

    public static CompletableFuture<JsonObject> management(
            JsonObject args) {
        return ADMIN.call("management", args);
    }

    private static final ServerLink TRIALS = new ServerLink();

    static CompletableFuture<JsonObject> trial(JsonObject args) {
        return TRIALS.call("atelier_scratch", args);
    }

    public static CompletableFuture<JsonObject> scratch(
            JsonObject args) {
        return ADMIN.call("scratch_settings", args);
    }

    public static AtelierSession session() {
        return SESSION;
    }

    @Override
    public void onInitializeClient() {
        var previews = new PreviewRenderer(SESSION.anchors(), SESSION.workspace());
        previews.register();
        SESSION.renderer(previews::receive);
        new AtelierControls(SESSION, SESSION.anchors()).register(previews);
        ClientPlayNetworking.registerGlobalReceiver(AtelierPackets.REPLY_TYPE,
                (reply, context) -> {
                    ADMIN.receive(reply);
                    TRIALS.receive(reply);
                    SESSION.conversations().clients().forEach(s -> s.link().receive(reply));
                });

        ClientPlayNetworking.registerGlobalReceiver(AtelierPackets.DISPLAY_TYPE, (event, context) -> {
            var change = JsonParser.parseString(event.json()).getAsJsonObject();
            if (change.has("selectionRequest")) {
                SelectionPanelData.receive(change);
                return;
            }
            if (change.has("selectionLimit")) {
                SESSION.anchors().selectionLimit(change.get("selectionLimit").getAsInt());
                if (!change.has("usageAllowed")) {
                    return;
                }
            }

            if (change.has("usageAllowed")) {
                boolean allowed = change.get("usageAllowed").getAsBoolean();
                SESSION.usage(allowed, change.get("accessGeneration").getAsLong());
                if (!allowed) {
                    previews.clear();
                }

                return;
            }
            if (change.has("scratchPlot")) {
                previews.scratch(change);
                return;
            }
            if (change.has("hidden")) {
                SESSION.masks(change);
                return;
            }

            var session = SESSION.conversations().recipient(change);
            if (session == null) {
                previews.receive(change);
                return;
            }
            if (!session.design().receive(change)) {
                return;
            }

            session.results().receive(change);
            session.link().progress(change);
            session.historyProgress(change);
            previews.receive(change);
        });
        ClientWorldEvents.AFTER_CLIENT_WORLD_CHANGE.register((client, world) -> {
            previews.scratch(null);
            TRIALS.followVisit(world);
            if (ScratchSpace.isScratch(world.dimension())) {
                SESSION.visiting();
                return;
            }
            if (SESSION.returnFromVisit(world)) {
                return;
            }

            previews.clear();
            SESSION.join(world);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            previews.scratch(null);
            previews.clear();
            ADMIN.disconnect();
            TRIALS.disconnect();
            SESSION.leave();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ADMIN.tick();
            TRIALS.tick();
            if (client.level == null || !ScratchSpace.isScratch(client.level.dimension())) {
                SESSION.conversations().tick();
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SESSION.leave());
        LOGGER.info("Atelier client initialized");
    }
}
