package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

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

/** Selection restrictions only narrow a player's existing permissions. Never take them from tool arguments. */
public record SelectionAccess(List<BlockBox> hidden, List<BlockBox> readOnly) {
    private static final SelectionAccess EMPTY = new SelectionAccess(List.of(), List.of());
    private static final Map<ServerLevel, Masks> LEVELS = new WeakHashMap<>();

    public static SelectionAccess current(ServerPlayer player) {
        return current(WorkOrigin.level(player), player.getUUID());
    }

    static SelectionAccess current(ServerLevel level) {
        var masks = LEVELS.get(level);
        return masks == null ? EMPTY : masks.global;
    }

    static SelectionAccess current(ServerLevel level, UUID owner) {
        var masks = LEVELS.get(level);
        return masks == null ? EMPTY : masks.current(owner);
    }

    static void install(ServerLevel level, UUID owner, JsonObject args) {
        if (LEVELS.computeIfAbsent(level, ignored -> new Masks()).install(owner, args)) {
            broadcast(level);
        }
    }

    static boolean apply(ServerLevel level, ServerPlayer player, JsonObject args) {
        var owner = player.getUUID();
        var masks = LEVELS.computeIfAbsent(level, ignored -> new Masks());
        // Validate both transient snapshots before committing anything. Publish each pair of layers together.
        var temporary = Layers.parse(args);
        boolean hasOutlines = args.has("outlines");
        var live = hasOutlines ? SelectionOutlineStream.temporary(player, level, args) : null;
        PersistentSelections saved = null;
        boolean changed = false;
        if (args.has("persistent") || args.has("expected")) {
            if (!(args.get("persistent") instanceof JsonObject next)
                    || !(args.get("expected") instanceof JsonObject expected)) {
                throw new IllegalArgumentException("Expected complete persistent selection snapshots");
            }
            var ledger = PersistentSelections.get(level);
            if (ledger.replace(owner, player.getGameProfile().getName(), expected, next)) {
                ProjectBook.get(level, owner).reconcileProtections(level, owner);
                changed = masks.updatePersistent(ledger);
                saved = ledger;
            }
        }
        if (hasOutlines || saved != null) {
            masks.outlines.apply(owner, live, hasOutlines, saved);
        }
        if (!masks.updateTemporary(owner, temporary) && !changed) {
            return false;
        }
        var globalBefore = masks.global;
        var personalBefore = masks.personal;
        if (masks.rebuild()) {
            broadcast(level);
        }
        return globalBefore != masks.global || !personalBefore.equals(masks.personal);
    }

    static SelectionOutlineStream.World outlines(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, ignored -> new Masks()).outlines;
    }

    static void refresh(ServerLevel level) {
        var masks = LEVELS.computeIfAbsent(level, ignored -> new Masks());
        var ledger = PersistentSelections.get(level);
        masks.outlines.refresh(ledger);
        if (masks.refresh(ledger)) {
            broadcast(level);
        }
    }

    static void leave(UUID owner) {
        LEVELS.forEach((level, masks) -> {
            masks.outlines.leave(owner);
            if (masks.leave(owner)) {
                broadcast(level);
            }
        });
    }

    private static void broadcast(ServerLevel level) {
        for (var viewer : level.getServer().getPlayerList().getPlayers()) {
            if (!viewer.hasDisconnected() && WorkOrigin.level(viewer) == level) {
                sendMasks(viewer);
            }
        }
    }

    private record Layers(SelectionAccess global, SelectionAccess ai) {
        static Layers parse(JsonObject args) {
            return new Layers(new SelectionAccess(boxes(args, "private"), boxes(args, "read_only")),
                    new SelectionAccess(boxes(args, "ai_private"), boxes(args, "ai_read_only")));
        }
    }

    static final class Masks {
        private final SelectionOutlineStream.World outlines = new SelectionOutlineStream.World();
        private final Map<UUID, Layers> temporary = new HashMap<>();
        private Map<UUID, Layers> persistent = Map.of();
        private Map<UUID, SelectionAccess> personal = Map.of();
        private Map<UUID, List<BlockBox>> hiddenByOwner = Map.of();
        private SelectionAccess global = EMPTY;

        SelectionAccess current(UUID owner) {
            return personal.getOrDefault(owner, global);
        }

        boolean install(UUID owner, JsonObject args) {
            return updateTemporary(owner, Layers.parse(args)) && rebuild();
        }

        private boolean updateTemporary(UUID owner, Layers declared) {
            if (EMPTY.equals(declared.global) && EMPTY.equals(declared.ai)) {
                return temporary.remove(owner) != null;
            }
            return !declared.equals(temporary.put(owner, declared));
        }

        boolean leave(UUID owner) {
            return temporary.remove(owner) != null && rebuild();
        }

        boolean refresh(PersistentSelections data) {
            return updatePersistent(data) && rebuild();
        }

        private boolean updatePersistent(PersistentSelections data) {
            var next = new HashMap<UUID, Layers>();
            data.forEachOwner((owner, name) -> {
                var hidden = new ArrayList<BlockBox>();
                var readOnly = new ArrayList<BlockBox>();
                var aiHidden = new ArrayList<BlockBox>();
                var aiReadOnly = new ArrayList<BlockBox>();
                for (var entry : data.rows(owner).values()) {
                    boolean global = !entry.ai() || entry.adopted();
                    switch (entry.permission()) {
                        case DENY -> (global ? hidden : aiHidden).add(entry.bounds());
                        case READ -> (global ? readOnly : aiReadOnly).add(entry.bounds());
                        case WRITE -> {
                        }
                    }
                }
                if (!hidden.isEmpty() || !readOnly.isEmpty() || !aiHidden.isEmpty() || !aiReadOnly.isEmpty()) {
                    next.put(owner, new Layers(new SelectionAccess(List.copyOf(hidden), List.copyOf(readOnly)),
                            new SelectionAccess(List.copyOf(aiHidden), List.copyOf(aiReadOnly))));
                }
            });
            if (persistent.equals(next)) {
                return false;
            }
            persistent = next;
            return true;
        }

        private boolean rebuild() {
            var ai = new HashMap<UUID, SelectionAccess>();
            var hidden = new LinkedHashMap<UUID, List<BlockBox>>();
            var readOnly = new ArrayList<BlockBox>();
            Stream.concat(temporary.keySet().stream(), persistent.keySet().stream()).distinct().sorted()
                    .forEach(owner -> {
                        var live = temporary.get(owner);
                        var saved = persistent.get(owner);
                        var common = live == null
                                ? saved.global
                                : saved == null ? live.global : combine(live.global, saved.global);
                        if (!common.hidden.isEmpty()) {
                            var previous = hiddenByOwner.get(owner);
                            hidden.put(owner, previous != null && sameBoxes(previous, common.hidden)
                                    ? previous
                                    : common.hidden);
                        }
                        readOnly.addAll(common.readOnly);
                        var own = live == null ? saved.ai : saved == null ? live.ai : combine(live.ai, saved.ai);
                        if (!EMPTY.equals(own)) {
                            ai.put(owner, own);
                        }
                    });

            // Preserve mask identity for in-flight requests whose permissions have not changed.
            var merged = new SelectionAccess(hidden.values().stream().flatMap(List::stream).toList(),
                    List.copyOf(readOnly));
            var previousGlobal = global;
            global = merged.sameRules(previousGlobal) ? previousGlobal : merged;
            ai.replaceAll((owner, own) -> {
                var effective = combine(global, own);
                var previous = personal.getOrDefault(owner, previousGlobal);
                if (effective.sameRules(previous)) {
                    return previous;
                }
                return previous != global && effective.sameRules(global) ? global : effective;
            });
            ai.values().removeIf(mask -> mask == global);
            personal = ai;
            boolean visibilityChanged = !hiddenByOwner.equals(hidden);
            hiddenByOwner = hidden;
            return visibilityChanged;
        }

        void forOtherHidden(UUID viewer, Consumer<BlockBox> consumer) {
            hiddenByOwner.forEach((owner, boxes) -> {
                if (!owner.equals(viewer)) {
                    boxes.forEach(consumer);
                }
            });
        }
    }

    private boolean sameRules(SelectionAccess other) {
        return sameBoxes(hidden, other.hidden) && sameBoxes(readOnly, other.readOnly);
    }

    private static boolean sameBoxes(List<BlockBox> first, List<BlockBox> second) {
        // A rule applies on any match. Reordering or repeating the same box does not change it.
        return first.equals(second) || !first.isEmpty() && !second.isEmpty()
                && new HashSet<>(first).equals(new HashSet<>(second));
    }

    private static SelectionAccess combine(SelectionAccess first, SelectionAccess second) {
        if (EMPTY.equals(first)) {
            return second;
        }
        if (EMPTY.equals(second)) {
            return first;
        }
        return new SelectionAccess(concat(first.hidden, second.hidden), concat(first.readOnly, second.readOnly));
    }

    private static List<BlockBox> concat(List<BlockBox> first, List<BlockBox> second) {
        if (first.isEmpty()) {
            return second;
        }
        if (second.isEmpty()) {
            return first;
        }
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    // Only Atelier clients need this mask to redact locally collected context and cached pictures.
    static void sendMasks(ServerPlayer viewer) {
        if (!ServerPlayNetworking.canSend(viewer,
                AtelierPackets.DISPLAY_TYPE)) {
            return;
        }

        var event = new JsonObject();
        var hidden = new JsonArray();
        var level = WorkOrigin.level(viewer);
        var masks = LEVELS.get(level);
        if (masks != null) {
            masks.forOtherHidden(viewer.getUUID(), box -> hidden.add(Values.box(box)));
        }

        event.addProperty("dimension", level.dimension().location().toString());
        event.add("hidden", hidden);
        String encoded = event.toString();
        if (encoded.length() > 190000) {
            event.add("hidden", new JsonArray());
            event.addProperty("redactAll", true);
            encoded = event.toString();
        }

        ServerPlayNetworking.send(viewer, new AtelierPackets.Display(encoded));
    }

    private static List<BlockBox> boxes(JsonObject args, String key) {
        if (!args.has(key)) {
            return List.of();
        }
        if (!args.get(key).isJsonArray()) {
            throw new IllegalArgumentException("Expected selection mask array: " + key);
        }
        return args.getAsJsonArray(key).asList().stream().map(e -> {
            if (!e.isJsonObject()) {
                throw new IllegalArgumentException("Expected selection bounds in " + key);
            }
            return Values.box(e.getAsJsonObject());
        }).toList();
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
