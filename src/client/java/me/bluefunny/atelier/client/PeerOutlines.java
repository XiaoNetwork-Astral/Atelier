package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockBox;

import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.SelectionOutlineMessage;

/** Display-only state; hiding an outline does not change any server or selection state. */
public final class PeerOutlines {
    public record Outline(UUID owner, UUID key, String creator, BlockBox bounds) {
    }

    private final SelectionOutlineMessage.Receiver<Outline> receiver = new SelectionOutlineMessage.Receiver<>(
            row -> new Outline(row.owner(), row.key(), row.creator(), row.bounds()));
    private final Map<String, Map<UUID, Set<UUID>>> hidden = new HashMap<>();
    private List<Outline> entries = List.of();
    private ClientLevel world;
    private String dimension;
    private long epoch;
    private boolean supported;

    public List<Outline> entries() {
        return entries.isEmpty() || canDisplay() ? entries : List.of();
    }

    public boolean shown(Outline outline) {
        var local = hidden.get(dimension);
        var keys = local == null ? null : local.get(outline.owner());
        return keys == null || !keys.contains(outline.key());
    }

    public void shown(Outline outline, boolean visible) {
        if (!canDisplay()) {
            return;
        }
        if (visible) {
            var local = hidden.get(dimension);
            if (local == null) {
                return;
            }
            var keys = local.get(outline.owner());
            if (keys != null && keys.remove(outline.key()) && keys.isEmpty()) {
                local.remove(outline.owner());
                if (local.isEmpty()) {
                    hidden.remove(dimension);
                }
            }
        } else {
            hidden.computeIfAbsent(dimension, ignored -> new HashMap<>())
                    .computeIfAbsent(outline.owner(), ignored -> new HashSet<>()).add(outline.key());
        }
    }

    void enter(ClientLevel level) {
        if (world != level) {
            world = level;
            dimension = level == null || ScratchSpace.isScratch(level.dimension())
                    ? null
                    : level.dimension().identifier().toString();
            epoch++;
            entries = List.of();
            receiver.reset();
        }
    }

    void leave() {
        enter(null);
        hidden.clear();
        supported = false;
    }

    boolean supported() {
        return supported;
    }

    long subscribe(JsonObject request, ClientLevel level) {
        if (level == world && dimension != null) {
            request.addProperty(SelectionOutlineMessage.SYNC, epoch);
            return epoch;
        }
        return 0;
    }

    void confirm(long requested, JsonObject answer) {
        var value = answer.get(SelectionOutlineMessage.SYNC);
        if (requested != 0 && requested == epoch && value != null && value.isJsonPrimitive()
                && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean()) {
            supported = true;
        }
    }

    void withdraw() {
        entries = List.of();
        receiver.clear();
    }

    void receive(JsonObject event) {
        if (canDisplay() && receiver.receive(event, epoch, dimension, Minecraft.getInstance().player.getUUID(),
                world::isInWorldBounds)) {
            entries = receiver.entries();
        }
    }

    private boolean canDisplay() {
        var client = Minecraft.getInstance();
        return dimension != null && world == client.level && client.player != null && client.getConnection() != null
                && world == AtelierClient.workLevel() && AtelierClient.session().canViewOutlines();
    }
}
