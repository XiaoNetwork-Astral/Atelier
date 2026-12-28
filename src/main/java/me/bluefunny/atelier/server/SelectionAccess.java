package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.EditPages;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Session restrictions only narrow a player's existing permissions. Never take them from tool arguments. */
public record SelectionAccess(List<BlockBox> hidden, List<BlockBox> readOnly) {
    private static final SelectionAccess EMPTY = new SelectionAccess(List.of(), List.of());
    private static final Map<ServerLevel, Map<UUID, SelectionAccess>> ACTIVE = new WeakHashMap<>();

    private static final Map<ServerLevel, SelectionAccess> COMBINED = new WeakHashMap<>();

    public static SelectionAccess current(ServerPlayer player) {
        return current(WorkOrigin.level(player));
    }

    static SelectionAccess current(ServerLevel level) {
        return COMBINED.getOrDefault(level, EMPTY);
    }

    static void install(ServerLevel level, UUID owner, JsonObject args) {
        var rules = new SelectionAccess(boxes(args, "private"), boxes(args, "read_only"));
        var owners = ACTIVE.computeIfAbsent(level, l -> new HashMap<>());
        var previous = owners.getOrDefault(owner, EMPTY);
        if (previous.equals(rules)) {
            return;
        }
        if (rules.equals(EMPTY)) {
            owners.remove(owner);
        } else {
            owners.put(owner, rules);
        }

        changed(level, owners);
    }

    static void leave(UUID owner) {
        ACTIVE.forEach((level, owners) -> {
            if (owners.remove(owner) != null) {
                changed(level, owners);
            }
        });
    }

    private static void changed(ServerLevel level, Map<UUID, SelectionAccess> owners) {
        var merged = new SelectionAccess(owners.values().stream().flatMap(r -> r.hidden.stream()).toList(),
                owners.values().stream().flatMap(r -> r.readOnly.stream()).toList());
        var previous = COMBINED.put(level, merged);
        if (previous == null || !previous.hidden.equals(merged.hidden)) {
            for (var viewer : level.getServer().getPlayerList().getPlayers()) {
                if (!viewer.hasDisconnected() && WorkOrigin.level(viewer) == level) {
                    sendMasks(viewer);
                }
            }
        }
    }

    // Only Atelier clients need this mask to redact locally collected context and cached pictures.
    static void sendMasks(ServerPlayer viewer) {
        if (!ServerPlayNetworking.canSend(viewer,
                AtelierPackets.DISPLAY_TYPE)) {
            return;
        }

        var event = new JsonObject();
        var masks = new JsonArray();
        ACTIVE.getOrDefault(WorkOrigin.level(viewer), Map.of()).forEach((owner, rules) -> {
            if (!owner.equals(viewer.getUUID())) {
                for (var box : rules.hidden) {
                    masks.add(Values.box(box));
                }
            }
        });

        event.addProperty("dimension", WorkOrigin.level(viewer).dimension().identifier().toString());
        event.add("hidden", masks);
        if (event.toString().length() > 190000) {
            event.add("hidden", new JsonArray());
            event.addProperty("redactAll", true);
        }

        ServerPlayNetworking.send(viewer,
                new AtelierPackets.Display(event.toString()));
    }

    private static List<BlockBox> boxes(JsonObject args, String key) {
        return args.getAsJsonArray(key).asList().stream().map(e -> Values.box(e.getAsJsonObject())).toList();
    }

    boolean privateArea(BlockBox area) {
        return area != null && hidden.stream().anyMatch(box -> box.aabb().intersects(area.aabb()));
    }

    boolean privateAction(BuildAction action) {
        return !hidden.isEmpty() && action.references(hidden);
    }

    boolean readableNeighbor(ServerLevel level, BlockPos pos) {
        // Above or below build height the resolver supplies air without touching a chunk.
        return !hiddenCell(pos) && (level.isOutsideBuildHeight(pos) || WorldSurvey.inBounds(level, pos));
    }

    public boolean hiddenCell(BlockPos pos) {
        for (var box : hidden) {
            if (box.contains(pos)) {
                return true;
            }
        }

        return false;
    }

    void checkRead(BuildAction action) {
        if (privateAction(action)) {
            throw new IllegalArgumentException("Private selection. Do not inspect this area.");
        }
    }

    public void checkRead(BlockBox area) {
        if (privateArea(area)) {
            throw new IllegalArgumentException("Private selection. Do not inspect this area.");
        }
    }

    public void checkRead(BlockPos pos) {
        if (hiddenCell(pos)) {
            throw new IllegalArgumentException("Private selection. Do not inspect this area.");
        }
    }

    boolean restricted(BuildAction action) {
        if (readOnly.isEmpty()) {
            return false;
        }
        return readOnly.stream().anyMatch(action.targetsFrom(action.processed())::overlaps);
    }

    boolean restricted(List<NativeBatch.Edit> edits) {
        if (hidden.isEmpty() && readOnly.isEmpty()) {
            return false;
        }
        if (edits instanceof EditPages pages) {
            var cells = new SectionCells();
            for (var page : pages.pages()) {
                cells.add(page.section(), page.cells());
            }

            return hidden.stream().anyMatch(cells::overlaps) || readOnly.stream().anyMatch(cells::overlaps);
        }
        for (var edit : edits) {
            for (var box : hidden) {
                if (box.contains(edit.pos())) {
                    return true;
                }
            }

            for (var box : readOnly) {
                if (box.contains(edit.pos())) {
                    return true;
                }
            }
        }

        return false;
    }

    static final class MissingPermission extends IllegalArgumentException {
        MissingPermission(String reason) {
            super(reason);
        }
    }

    void checkWrite(List<NativeBatch.Edit> edits) {
        if (restricted(edits)) {
            throw new MissingPermission(
                    "Selection is read-only. Wait for the player to grant access to every overlapping selection, then retry.");
        }
    }
}
