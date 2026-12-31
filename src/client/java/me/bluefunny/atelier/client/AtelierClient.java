package me.bluefunny.atelier.client;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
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
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockBox;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.axiom.SharedOverlays;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.ui.AtelierControls;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.SelectionOutlineMessage;

public final class AtelierClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Atelier");
    private static final AtelierSession SESSION = new AtelierSession();
    private static final PeerOutlines OUTLINES = new PeerOutlines();

    static final ServerLink ADMIN = new ServerLink();
    private static boolean reportedCommercialLicense;

    static void syncUndoPreference() {
        var client = Minecraft.getInstance();
        if (client.getConnection() == null || client.level == null
                || !ClientPlayNetworking.canSend(AtelierPackets.HISTORY_TYPE)) {
            return;
        }

        // Axiom may learn about a commercial server license after the player has joined.
        boolean current = Authorization.hasCommercialLicense();
        if (reportedCommercialLicense != current) {
            ClientPlayNetworking.send(new AtelierPackets.HistoryPreference(current));
            reportedCommercialLicense = current;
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
    private static BlockBox visitBounds;

    public static Vec3 limitFlight(LocalPlayer player, Vec3 motion) {
        var box = visitBounds;
        if (box == null || !player.isSpectator() || !ScratchSpace.isScratch(player.level().dimension())) {
            return motion;
        }
        double half = player.getBbWidth() * .5;
        double x = player.getX() + motion.x;
        double z = player.getZ() + motion.z;
        double cx = ScratchSpace.clampToPlot(x, box.min().getX(), box.max().getX(), half);
        double cz = ScratchSpace.clampToPlot(z, box.min().getZ(), box.max().getZ(), half);
        return x == cx && z == cz ? motion : new Vec3(cx - player.getX(), motion.y, cz - player.getZ());
    }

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

    public static PeerOutlines outlines() {
        return OUTLINES;
    }

    private static void selectionAdjustments(PreviewRenderer previews, ClientLevel world) {
        boolean available = world != null && world == SESSION.workLevel(world)
                && !ScratchSpace.isScratch(world.dimension()) && SESSION.siteReadable();
        previews.selectionAdjustments(available ? SESSION.conversations().active() : null);
    }

    @Override
    public void onInitializeClient() {
        var annotations = new SharedOverlays(url -> SESSION.conversations().active().playerImage(url));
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
            if (world == null) {
                return;
            }

            returnedLevels.clear();
            SESSION.workspace().notices().progress().clear();
            previews.clear();
            SESSION.join(world);
        };
        ClientPlayNetworking.registerGlobalReceiver(AtelierPackets.DISPLAY_TYPE, (event, context) -> {
            JsonObject change;
            try {
                if (!(JsonParser.parseString(event.json()) instanceof JsonObject parsed)) {
                    return;
                }
                change = parsed;
            } catch (JsonParseException invalid) {
                return;
            }
            if (change.has(SelectionOutlineMessage.EVENT)) {
                OUTLINES.receive(change);
                return;
            }
            if (change.has("annotationSync")) {
                var level = Minecraft.getInstance().level;
                if (level != null && !ScratchSpace.isScratch(level.dimension())
                        && level.dimension().identifier().toString().equals(Values.required(change, "dimension"))) {
                    annotations.update(change);
                }
                return;
            }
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
                if (SESSION.usage(change)) {
                    ADMIN.accessChanged();
                    TRIALS.accessChanged();
                }
                if (!SESSION.canViewOutlines()) {
                    OUTLINES.withdraw();
                }
                if (!SESSION.siteReadable()) {
                    annotations.clear();
                    previews.clear();
                }

                return;
            }
            if (change.has("scratchState") || change.has("scratchReset") || change.has("scratchUnavailable")) {
                var session = SESSION.conversations().recipient(change);
                if (session != null) {
                    if (change.has("scratchState")) {
                        session.scratchControl(change);
                    } else if (change.has("scratchUnavailable")) {
                        session.scratchUnavailable();
                    } else {
                        session.scratchReset(change.has("diskMiB") ? change.get("diskMiB").getAsInt() : 0);
                    }
                }

                return;
            }
            if (change.has("scratchReturn")) {
                var world = Minecraft.getInstance().level;
                boolean original = change.get("scratchReturn").getAsBoolean();
                if (original && SESSION.returnFromVisit(world)) {
                    ADMIN.returned(world);
                    TRIALS.returned(world);
                    SESSION.resubscribeOutlines(world);
                } else if (original && SESSION.workLevel(world) == world) {
                    joinWorld.accept(world);
                } else {
                    // A replacement world cannot inherit the original session or its pending replies.
                    ADMIN.disconnect();
                    TRIALS.disconnect();
                    SESSION.leave();
                    joinWorld.accept(world);
                }
                return;
            }
            if (change.has("scratchHidden")) {
                visitBounds = null;
                // Losing access to a view does not move the original work site.
                previews.scratch(null);
                return;
            }
            if (change.has("scratchPlot")) {
                visitOrigin = change.getAsJsonObject("visitOrigin");
                visitBounds = Values.box(change.getAsJsonObject("draft"));
                previews.scratch(change);
                return;
            }
            if (change.has("hidden")) {
                SESSION.masks(change);
                selectionAdjustments(previews, Minecraft.getInstance().level);
                return;
            }

            var session = SESSION.conversations().recipient(change);
            var progress = SESSION.workspace().notices().progress();
            if (Values.flag(change, "redacted", false)) {
                if (Values.flag(change, "personal", false) && "stopped".equals(Values.text(change, "phase", ""))) {
                    String id = Values.required(change, "action");
                    if (session != null) {
                        session.results().actionRedacted(id, Values.text(change, "verify", ""),
                                Values.flag(change, "interrupted", false));
                        String cancelledReview = Values.text(change, "cancelledReview", "");
                        if (!cancelledReview.isEmpty()) {
                            session.design().cancelReview(cancelledReview);
                        }
                        session.design().receive(change);
                        session.link().actionRedacted(id);
                        session.actionRedacted(id);
                    }
                    progress.dismiss(id);
                    var dismissal = new JsonObject();
                    dismissal.addProperty("dismiss", id);
                    previews.receive(dismissal);
                }
                return;
            }

            if (!SESSION.siteReadable()) {
                return;
            }

            progress.receive(change, System.nanoTime());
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
            OUTLINES.enter(world);
            annotations.clear();
            previews.scratch(null);
            previews.selectionAdjustments(null);
            visitOrigin = null;
            visitBounds = null;
            if (world == null) {
                return;
            }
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
            OUTLINES.leave();
            annotations.clear();
            previews.scratch(null);
            previews.clear();
            returnedLevels.clear();
            visitOrigin = null;
            visitBounds = null;
            ADMIN.disconnect();
            TRIALS.disconnect();
            SESSION.leave();
            reportedCommercialLicense = false;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            syncUndoPreference();
            ADMIN.tick();
            TRIALS.tick();
            SESSION.conversations().tick();
            PonderReader.tick();
            annotations.tick(SESSION.anchors(), client.level != null && client.level == workLevel()
                    && SESSION.siteReadable() && SESSION.selectionReady());
            selectionAdjustments(previews, client.level);
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SESSION.leave());
        LOGGER.info("[Atelier] Atelier client initialized");
    }
}
