package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.network.AtelierPackets;

/** Derive each delta from that viewer's last visible set, never the full server ledger. */
final class AnnotationStream {
    private final Set<UUID> subscribers = new HashSet<>();
    private final Map<UUID, View> viewers = new HashMap<>();
    private final Set<ServerLevel> damaged = new HashSet<>();

    private static final class View {
        final ServerPlayer player;
        final ServerLevel level;
        final AnnotationLedger ledger;
        final Map<UUID, Long> sent = new HashMap<>();
        SelectionAccess mask;
        long revision = -1;

        View(ServerPlayer player, ServerLevel level, AnnotationLedger ledger) {
            this.player = player;
            this.level = level;
            this.ledger = ledger;
        }

        void publish(SelectionAccess current) {
            boolean replace = revision == -1;
            JsonArray removed = null;
            JsonArray changed = null;
            for (var iterator = sent.keySet().iterator(); iterator.hasNext();) {
                var id = iterator.next();
                var item = ledger.find(id);
                if (item == null || !AnnotationWork.visible(level, current, item)) {
                    iterator.remove();
                    if (removed == null) {
                        removed = new JsonArray();
                    }
                    removed.add(id.toString());
                }
            }
            for (var item : ledger.entries()) {
                var previous = sent.get(item.id());
                if (!replace && previous != null && previous == item.revision()
                        || !AnnotationWork.visible(level, current, item)) {
                    continue;
                }
                var entry = new JsonObject();
                entry.addProperty("id", item.id().toString());
                entry.addProperty("revision", item.revision());
                entry.add("config", item.spec().config());
                if (changed == null) {
                    changed = new JsonArray();
                }
                changed.add(entry);
                sent.put(item.id(), item.revision());
            }
            if (replace || removed != null || changed != null) {
                send(player, replace, changed, removed);
            }
            revision = ledger.revision();
            mask = current;
        }
    }

    void subscribe(ServerPlayer player) {
        var owner = player.getUUID();
        subscribers.add(owner);
        var view = viewers.get(owner);
        if (view != null) {
            view.revision = -1;
        }
    }

    void invalidateBaseline(ServerPlayer player) {
        var view = viewers.get(player.getUUID());
        if (view != null && view.player == player) {
            // The access event clears the client. Keep the view so recovery needs no periodic scan.
            view.sent.clear();
            view.revision = -1;
        }
    }

    void tick(ServerPlayer player, boolean readable, boolean periodic) {
        var owner = player.getUUID();
        if (!subscribers.contains(owner)) {
            return;
        }
        var view = viewers.get(owner);
        var level = player.serverLevel();
        if (view != null && (player != view.player || level != view.level)) {
            viewers.remove(owner);
            view = null;
        }
        if (!readable || ScratchSpace.isScratch(level.dimension()) || WorkOrigin.level(player) != level
                || damaged.contains(level)) {
            withdraw(player);
            return;
        }
        var mask = SelectionAccess.current(player);
        if (view != null && !periodic && view.mask == mask && view.ledger.revision() == view.revision) {
            return;
        }
        if (view == null && !periodic || !ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            return;
        }
        if (!AxiomTool.ANNOTATION.allowed(player)) {
            withdraw(player);
            return;
        }
        if (view == null) {
            try {
                view = new View(player, level, AnnotationLedger.get(level));
            } catch (IllegalStateException damagedData) {
                damaged.add(level);
                LoggerFactory.getLogger(AnnotationStream.class).warn(
                        "[Atelier] Shared annotations unavailable in {} until world reload", level.dimension());
                return;
            }
            viewers.put(owner, view);
        }
        // The periodic pass also rechecks the live border and external permission providers.
        view.publish(mask);
    }

    private static void send(ServerPlayer player, boolean replace, JsonArray changed, JsonArray removed) {
        var event = new JsonObject();
        event.addProperty("annotationSync", true);
        event.addProperty("dimension", player.serverLevel().dimension().location().toString());
        event.addProperty("replace", replace);
        event.add("entries", changed != null ? changed : new JsonArray());
        event.add("removed", removed != null ? removed : new JsonArray());
        ServerPlayNetworking.send(player, new AtelierPackets.Display(event.toString()));
    }

    void withdraw(ServerPlayer player) {
        var view = viewers.remove(player.getUUID());
        if (view != null && !view.sent.isEmpty() && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
            send(player, true, null, null);
        }
    }

    void leave(UUID owner) {
        subscribers.remove(owner);
        viewers.remove(owner);
    }

    void unload(ServerLevel level) {
        viewers.values().removeIf(view -> view.level == level);
        damaged.remove(level);
    }

    void clear() {
        subscribers.clear();
        viewers.clear();
        damaged.clear();
    }
}
