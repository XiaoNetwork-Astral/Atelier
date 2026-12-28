package me.bluefunny.atelier.client;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.utils.Authorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.AtelierControls;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.server.ScratchSpace;

public final class AtelierClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    private static final AtelierSession SESSION = new AtelierSession();

    private static final ServerLink ADMIN = new ServerLink();
    private static boolean persistentUndo;

    static boolean persistentUndo() {
        return persistentUndo && Authorization.hasCommercialLicense();
    }

    static void syncUndoPreference() {
        var client = Minecraft.getInstance();
        if (client.getConnection() == null || client.level == null
                || !ClientPlayNetworking.canSend(AtelierPackets.HISTORY_TYPE)) {
            return;
        }

        // Axiom may learn about a commercial server license after the player has joined.
        boolean current = Authorization.hasCommercialLicense();
        if (persistentUndo != current) {
            ClientPlayNetworking.send(new AtelierPackets.HistoryPreference(current));
            persistentUndo = current;
        }
    }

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
        var link = AtelierPackets.visit(args) ? TRIALS : ADMIN;
        return link.call("scratch_settings", args).thenCompose(reply -> scratchPages(args, reply, 0));
    }

    private static CompletableFuture<JsonObject> scratchPages(JsonObject args, JsonObject reply, int previous) {
        if (!reply.has("entries")) {
            return CompletableFuture.completedFuture(reply);
        }
        var rows = reply.getAsJsonArray("entries");
        if (!reply.has("after")) {
            DraftLabel.disambiguate(rows);
            return CompletableFuture.completedFuture(reply);
        }

        int after = reply.remove("after").getAsInt();
        int until = reply.remove("until").getAsInt();
        if (after <= previous || after > until) {
            return CompletableFuture.failedFuture(new IllegalStateException("Invalid scratch list cursor"));
        }
        // A freeze, destroy or resume also returns the first page. Never replay the original action.
        var next = new JsonObject();
        next.addProperty("op", "list");
        if (args.has("owner")) {
            next.add("owner", args.get("owner"));
        }

        next.addProperty("after", after);
        next.addProperty("until", until);
        return ADMIN.call("scratch_settings", next).thenCompose(page -> {
            if (!page.has("entries")) {
                return CompletableFuture.completedFuture(page);
            }

            rows.addAll(page.getAsJsonArray("entries"));
            page.add("entries", rows);
            return scratchPages(args, page, after);
        });
    }

    private static final Set<ClientLevel> returnedLevels = Collections.newSetFromMap(new WeakHashMap<>());
    private static JsonObject visitOrigin;

    /** Use only for work metadata and request identity. Original-world block reads still go through the server. */
    public static ClientLevel workLevel() {
        return SESSION.workLevel(Minecraft.getInstance().level);
    }

    public static boolean inWorkLevel(ClientLevel expected) {
        var current = workLevel();
        return current != null && (current == expected || returnedLevels.contains(expected));
    }

    static void returned(ClientLevel previous) {
        returnedLevels.add(previous);
    }

    static JsonObject visitOrigin() {
        return visitOrigin;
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

        Consumer<ClientLevel> joinWorld = world -> {
            returnedLevels.clear();
            SESSION.workspace().notices().progress().clear();
            previews.clear();
            SESSION.join(world);
        };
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
                    SESSION.workspace().notices().progress().clear();
                }

                return;
            }
            if (change.has("scratchReset") || change.has("scratchUnavailable")) {
                var session = SESSION.conversations().recipient(change);
                if (session != null) {
                    if (change.has("scratchUnavailable")) {
                        session.scratchUnavailable();
                    } else {
                        session.scratchReset(change.has("diskMiB") ? change.get("diskMiB").getAsInt() : 0);
                    }
                }

                return;
            }
            if (change.has("scratchReturn")) {
                var world = Minecraft.getInstance().level;
                if (change.get("scratchReturn").getAsBoolean() && SESSION.returnFromVisit(world)) {
                    ADMIN.returned(world);
                    TRIALS.returned(world);
                } else {
                    // A replacement world cannot inherit the original session or its pending replies.
                    joinWorld.accept(world);
                }
                return;
            }
            if (change.has("scratchPlot")) {
                visitOrigin = change.getAsJsonObject("visitOrigin");
                previews.scratch(change);
                return;
            }
            if (change.has("hidden")) {
                SESSION.masks(change);
                return;
            }

            SESSION.workspace().notices().progress().receive(change, System.nanoTime());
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
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            if (ScratchSpace.isScratch(level.dimension())) {
                // Virtual blocks can arrive before vanilla drains its light queue for the empty visitor chunk.
                level.getLightEngine().setLightEnabled(chunk.getPos(), true);
            }
        });
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client, world) -> {
            previews.scratch(null);
            visitOrigin = null;
            if (ScratchSpace.isScratch(world.dimension())) {
                SESSION.visiting();
                return;
            }
            // Only the server can distinguish a completed visit from an intermediate teleport.
            if (SESSION.workLevel(world) == world) {
                joinWorld.accept(world);
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            previews.scratch(null);
            previews.clear();
            returnedLevels.clear();
            visitOrigin = null;
            ADMIN.disconnect();
            TRIALS.disconnect();
            SESSION.leave();
            persistentUndo = false;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            syncUndoPreference();
            ADMIN.tick();
            TRIALS.tick();
            SESSION.conversations().tick();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SESSION.leave());
        LOGGER.info("Atelier client initialized");
    }
}
