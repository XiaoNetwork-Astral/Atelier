package dev.axiomatelier.client;

import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientWorldEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

import dev.axiomatelier.client.preview.PreviewRenderer;
import dev.axiomatelier.client.ui.AtelierControls;
import dev.axiomatelier.network.AtelierPackets;

public final class AxiomAtelierClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Axiom Atelier");
    private static final AtelierSession SESSION = new AtelierSession();

    public static AtelierSession session() {
        return SESSION;
    }

    @Override
    public void onInitializeClient() {
        var previews = new PreviewRenderer(SESSION.anchors());
        previews.register();
        new AtelierControls(SESSION, SESSION.anchors()).register();
        ClientPlayNetworking.registerGlobalReceiver(AtelierPackets.REPLY_TYPE,
                (reply, context) -> SESSION.link().receive(reply));
        ClientPlayNetworking.registerGlobalReceiver(AtelierPackets.DISPLAY_TYPE, (event, context) -> {
            var change = JsonParser.parseString(event.json()).getAsJsonObject();
            SESSION.link().progress(change);
            SESSION.historyProgress(change);
            previews.receive(change);
        });
        ClientWorldEvents.AFTER_CLIENT_WORLD_CHANGE.register((client, world) -> {
            previews.clear();
            SESSION.join(world);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            previews.clear();
            SESSION.leave();
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> SESSION.link().tick());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SESSION.leave());
        LOGGER.info("Axiom Atelier client initialized");
    }
}
