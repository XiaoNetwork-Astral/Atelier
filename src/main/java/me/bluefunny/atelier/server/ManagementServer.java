package me.bluefunny.atelier.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.config.Toml;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;

/** Authorize the operator before forwarding online commands or accessing offline selections. */
final class ManagementServer {
    private static final Set<String> OPERATIONS = Set.of("list", "inspect", "visit", "rename", "permission", "remove");

    private enum Slot {
        LIST,
        DETAIL,
        COMMAND
    }

    private record Pending(ServerPlayer actor, ServerLevel level, ServerPlayer owner, ServerLevel ownerLevel,
            Slot slot, JsonObject destination, long deadline,
            CompletableFuture<JsonObject> result) {
    }

    record Location(String dimension, UUID key) {
    }

    record OfflineEntry(Location location, PersistentSelections.Entry selection) {
        JsonObject row(int id, UUID view) {
            var row = selection.encode();
            row.addProperty("id", id);
            row.addProperty("dimension", location.dimension);
            row.addProperty("parent", 0);
            row.addProperty("activity", "idle");
            row.addProperty("locked", false);
            row.addProperty("revision", 0);
            row.addProperty("persistent", true);
            row.addProperty("dragging", false);
            row.addProperty("offline", true);
            row.addProperty("key", location.key.toString());
            row.addProperty("offlineView", view.toString());
            return row;
        }

        boolean matches(String search, JsonObject labels) {
            String region = Values.text(labels, "region", "Region {number}");
            String title = selection.name().isEmpty()
                    ? region.replace("{number}", Integer.toString(selection.number()))
                    : selection.name();
            String world = switch (location.dimension) {
                case "minecraft:overworld" -> "Overworld";
                case "minecraft:the_nether" -> "The Nether";
                case "minecraft:the_end" -> "The End";
                default -> "";
            };
            String dimension = Values.text(labels, location.dimension, world);
            String text = title + " " + dimension + " " + selection.from().toShortString() + " "
                    + selection.to().toShortString();
            return text.toLowerCase(Locale.ROOT).contains(search)
                    || location.dimension.toLowerCase(Locale.ROOT).contains(search)
                    || world.toLowerCase(Locale.ROOT).contains(search);
        }
    }

    static final class OfflineView {
        private final UUID token = UUID.randomUUID();
        private final Map<Location, Integer> ids = new HashMap<>();
        private int lastId;

        JsonObject row(OfflineEntry entry) {
            return entry.row(ids.computeIfAbsent(entry.location, ignored -> ++lastId), token);
        }

        JsonObject checkedRow(OfflineEntry entry, JsonObject expected) {
            var id = ids.get(entry.location);
            if (id == null) {
                return null;
            }
            var current = entry.row(id, token);
            return current.equals(expected) ? current : null;
        }
    }

    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, OfflineView> offlineViews = new HashMap<>();
    private final Path file;
    private int limit;
    private int revision;
    private long nextSave;

    ManagementServer() {
        var configDir = FabricLoader.getInstance().getConfigDir();
        file = configDir.resolve("atelier").resolve("selection-limits.toml");
        limit = loadLimit(file, configDir.resolve("atelier-selections.txt"));
    }

    static int loadLimit(Path file, Path legacyFile) {
        try {
            var config = Toml.read(file);
            if (config != null) {
                var value = config.get("selectionLimit");
                if (config.size() == 1 && value != null && value.isJsonPrimitive()
                        && value.getAsJsonPrimitive().isNumber()
                        && value.getAsNumber() instanceof Long number && number >= 0 && number <= 256) {
                    return number.intValue();
                }
                throw new IllegalArgumentException("Expected a selectionLimit integer from 0 through 256");
            }

            int value = 32;
            if (!Files.notExists(legacyFile, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(legacyFile, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Invalid legacy selection settings file");
                }
                value = Integer.parseInt(Files.readString(legacyFile).strip());
                if (value < 0 || value > 256) {
                    throw new IllegalArgumentException("Expected 0 through 256");
                }
            }
            storeLimit(file, value);
            return value;
        } catch (IllegalArgumentException | IOException | SecurityException e) {
            LoggerFactory.getLogger("Atelier").warn("[Atelier] Invalid AI selection limit. New AI selections disabled.",
                    e);
            return 0;
        }
    }

    static void storeLimit(Path file, int value) throws IOException {
        var config = new JsonObject();
        config.addProperty("selectionLimit", value);
        Toml.write(file, config);
    }

    void settings(JsonObject reply) {
        reply.addProperty("selectionLimit", limit);
    }

    private JsonObject save(MinecraftServer server, JsonObject args) {
        int value = Values.integer(args, "selectionLimit", -1, 0, 256);
        if (value < 0) {
            throw new IllegalArgumentException("Supply a selection limit from 0 to 256");
        }
        if (Values.integer(args, "revision", -1, 0, Integer.MAX_VALUE) != revision) {
            return error("revision_conflict", "Selection settings changed. Refresh them before saving.");
        }
        if (server.getTickCount() < nextSave) {
            return error("rate_limited", "Wait briefly before saving selection settings again.");
        }

        try {
            storeLimit(file, value);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot save selection settings", e);
        }

        revision++;
        nextSave = (long) server.getTickCount() + 3;
        limit = value;
        var event = new JsonObject();
        settings(event);
        for (var p : server.getPlayerList().getPlayers()) {
            if (!p.hasDisconnected() && ServerPlayNetworking.canSend(p, AtelierPackets.DISPLAY_TYPE)) {
                ServerPlayNetworking.send(p, new AtelierPackets.Display(event.toString()));
            }
        }
        return null;
    }

    private static JsonObject error(String code, String message) {
        var result = Values.error(message);
        result.addProperty("code", code);
        return result;
    }

    void stop() {
        var requests = new ArrayList<>(pending.values());
        pending.clear();
        offlineViews.clear();
        nextSave = 0;
        requests.forEach(p -> p.result.complete(status(p, Values.error("Management session expired"), true)));
    }

    void joined(UUID owner) {
        offlineViews.remove(owner);
    }

    private static JsonObject status(JsonObject reply, boolean online) {
        reply.addProperty("online", online);
        return reply;
    }

    private static JsonObject status(Pending request, JsonObject reply, boolean online) {
        return request.slot == Slot.COMMAND ? reply : status(reply, online);
    }

    private static boolean current(MinecraftServer server, ServerPlayer player, ServerLevel level) {
        return !player.hasDisconnected() && server.getPlayerList().getPlayer(player.getUUID()) == player
                && WorkOrigin.finishDeparture(player) && WorkOrigin.level(player) == level;
    }

    void tick(MinecraftServer server) {
        var expired = new ArrayList<Pending>();
        pending.values().removeIf(p -> {
            if (p.deadline > server.getTickCount() && current(server, p.actor, p.level)
                    && current(server, p.owner, p.ownerLevel)) {
                return false;
            }

            expired.add(p);
            return true;
        });
        expired.forEach(p -> p.result.complete(status(p, Values.error("Owner unavailable. Refresh the player list."),
                server.getPlayerList().getPlayer(p.owner.getUUID()) != null)));
    }

    private static JsonObject visitDenial(ServerPlayer actor) {
        var permission = AtelierPermission.SELECTION_TELEPORT.decision(actor)
                .and(WorkOrigin.axiomDecision(actor, AxiomPermission.PLAYER_TELEPORT));
        return switch (permission) {
            case ALLOWED -> null;
            case DENIED -> Values.error("permission");
            case UNAVAILABLE -> error("access_pending", "Selection visit permission could not be verified.");
        };
    }

    private static Decision decision(ServerPlayer actor, String kind) {
        return switch (kind) {
            case "scratch" -> AtelierPermission.SCRATCH_MANAGE.decision(actor);
            case "selection" -> AtelierPermission.SELECTION_MANAGE.decision(actor);
            default -> Decision.DENIED;
        };
    }

    private static String dimension(ServerLevel level) {
        return level.dimension().location().toString();
    }

    private static JsonObject playerRow(UUID id, String name) {
        var row = new JsonObject();
        row.addProperty("id", id.toString());
        row.addProperty("name", name);
        return row;
    }

    private static JsonArray players(MinecraftServer server, boolean selections) {
        var rows = new JsonArray();
        var players = server.getPlayerList();
        for (var player : players.getPlayers()) {
            if (!player.hasDisconnected() && ServerPlayNetworking.canSend(player, AtelierPackets.DISPLAY_TYPE)) {
                var row = playerRow(player.getUUID(), player.getGameProfile().getName());
                rows.add(selections ? status(row, true) : row);
            }
        }
        if (selections) {
            var offline = new TreeMap<UUID, String>();
            for (var level : server.getAllLevels()) {
                if (!ScratchSpace.isScratch(level.dimension())) {
                    PersistentSelections.get(level).forEachOwner((owner, name) -> {
                        if (players.getPlayer(owner) == null) {
                            offline.putIfAbsent(owner, name);
                        }
                    });
                }
            }
            offline.forEach((owner, name) -> rows.add(status(playerRow(owner, name), false)));
        }
        return rows;
    }

    private JsonObject offlineList(MinecraftServer server, UUID owner, JsonObject args) {
        int size = Values.integer(args, "size", 6, 1, 16);
        int requested = Values.integer(args, "page", 0, 0, Integer.MAX_VALUE);
        String search = Values.text(args, "search", "").strip().toLowerCase(Locale.ROOT);
        var labels = args.has("searchLabels") ? args.getAsJsonObject("searchLabels") : new JsonObject();
        var matches = new ArrayList<OfflineEntry>();
        for (var level : server.getAllLevels()) {
            if (ScratchSpace.isScratch(level.dimension())) {
                continue;
            }

            String dimension = dimension(level);
            PersistentSelections.get(level).rows(owner).forEach((key, selection) -> {
                var entry = new OfflineEntry(new Location(dimension, key), selection);
                if (search.isEmpty() || entry.matches(search, labels)) {
                    matches.add(entry);
                }
            });
        }
        matches.sort(Comparator.<OfflineEntry>comparingLong(entry -> entry.selection.created())
                .thenComparing(entry -> entry.location.dimension).thenComparing(entry -> entry.location.key));

        int pages = matches.isEmpty() ? 1 : (matches.size() - 1) / size + 1;
        int page = Math.min(requested, pages - 1);
        int first = page * size;
        var rows = new JsonArray();
        if (!matches.isEmpty()) {
            var view = offlineViews.computeIfAbsent(owner, ignored -> new OfflineView());
            for (int i = 0, count = Math.min(size, matches.size() - first); i < count; i++) {
                rows.add(view.row(matches.get(first + i)));
            }
        }

        var reply = status(new JsonObject(), false);
        reply.addProperty("page", page);
        reply.addProperty("pages", pages);
        reply.add("entries", rows);
        return reply;
    }

    private JsonObject offline(MinecraftServer server, UUID owner, String op, JsonObject args) {
        if (op.equals("list")) {
            return offlineList(server, owner, args);
        }
        if (!op.equals("inspect") && !op.equals("remove")) {
            return status(Values.error("Owner unavailable for this operation"), false);
        }

        var expected = args.getAsJsonObject("expected");
        var view = offlineViews.get(owner);
        if (expected == null || view == null || !Values.flag(expected, "offline", false)
                || !view.token.toString().equals(Values.text(expected, "offlineView", ""))) {
            return status(Values.error("changed"), false);
        }

        var location = new Location(Values.required(expected, "dimension"), Values.id(expected, "key"));
        for (var level : server.getAllLevels()) {
            if (ScratchSpace.isScratch(level.dimension()) || !location.dimension.equals(dimension(level))) {
                continue;
            }

            var stored = PersistentSelections.get(level);
            var selection = stored.rows(owner).get(location.key);
            if (selection == null) {
                return status(Values.error("removed"), false);
            }
            var checked = view.checkedRow(new OfflineEntry(location, selection), expected);
            if (checked == null) {
                return status(Values.error("changed"), false);
            }

            var reply = status(new JsonObject(), false);
            if (op.equals("inspect")) {
                reply.add("entry", checked);
                reply.add("tree", new JsonArray());
            } else {
                stored.remove(owner, stored.ownerName(owner), location.key);
                view.ids.remove(location);
                if (view.ids.isEmpty()) {
                    offlineViews.remove(owner);
                }
                ProjectBook.get(level, owner).reconcileProtections(level, owner);
                SelectionAccess.refresh(level);
                reply.addProperty("changed", true);
            }
            return reply;
        }
        return status(Values.error("changed"), false);
    }

    CompletableFuture<JsonObject> handle(ServerPlayer actor, JsonObject args) {
        String op = Values.required(args, "op");
        var reply = new JsonObject();
        var server = actor.serverLevel().getServer();
        if (op.equals("response")) {
            var ticket = Values.id(args, "ticket");
            var request = pending.get(ticket);
            if (request == null || request.owner != actor) {
                throw new IllegalStateException("No matching management request");
            }

            pending.remove(ticket);
            var data = args.get("data");
            if (!current(server, request.actor, request.level) || !current(server, actor, request.ownerLevel)
                    || data == null || !data.isJsonObject() || request.deadline <= server.getTickCount()) {
                request.result.complete(status(request, Values.error("Management session expired"),
                        server.getPlayerList().getPlayer(actor.getUUID()) != null));
                return CompletableFuture.completedFuture(reply);
            }

            var permission = decision(request.actor, "selection");
            if (permission != Decision.ALLOWED) {
                request.result.complete(status(request, permission == Decision.UNAVAILABLE
                        ? error("access_pending", "Selection management permission could not be verified.")
                        : Values.error("Selection management permission revoked"), true));
            } else if (request.destination != null && !data.getAsJsonObject().has("error")) {
                // Never accept coordinates supplied by the other player's reply.
                try {
                    if (!Values.flag(data.getAsJsonObject(), "valid", false)) {
                        throw new IllegalStateException("Selection changed");
                    }
                    var denied = visitDenial(request.actor);
                    request.result.complete(
                            denied == null ? SelectionVisit.teleport(request.actor, request.destination) : denied);
                } catch (RuntimeException invalid) {
                    request.result.completeExceptionally(invalid);
                }
            } else {
                request.result.complete(status(request, data.getAsJsonObject(), true));
            }

            return CompletableFuture.completedFuture(reply);
        }
        String kind = Values.text(args, "kind", "selection");
        var admin = decision(actor, kind);
        boolean settings = kind.equals("selection") && (op.equals("get") || op.equals("save"));
        var permission = settings ? AtelierPermission.SELECTION_CONFIGURE.decision(actor) : admin;
        reply.addProperty("admin", admin == Decision.ALLOWED);
        reply.addProperty("allowed", permission == Decision.ALLOWED);
        if (permission != Decision.ALLOWED) {
            if (permission == Decision.UNAVAILABLE) {
                reply.addProperty("code", "access_pending");
                reply.addProperty("error", "Management permission could not be verified. Try again when available.");
            }
            return CompletableFuture.completedFuture(reply);
        }

        if (op.equals("players")) {
            reply.add("players", players(server, kind.equals("selection")));
            return CompletableFuture.completedFuture(reply);
        }
        if (!kind.equals("selection")) {
            throw new IllegalArgumentException("Unsupported management request");
        }
        if (settings) {
            if (op.equals("save")) {
                var failure = save(server, args);
                if (failure != null) {
                    return CompletableFuture.completedFuture(failure);
                }
            }

            settings(reply);
            reply.addProperty("revision", revision);
            return CompletableFuture.completedFuture(reply);
        }
        if (!OPERATIONS.contains(op)) {
            throw new IllegalArgumentException("Unsupported management operation");
        }

        var ownerId = Values.id(args, "owner");
        var owner = server.getPlayerList().getPlayer(ownerId);
        boolean offline = Values.flag(args, "offline", false);
        var expected = args.get("expected");
        boolean offlineRow = expected != null && expected.isJsonObject()
                && Values.flag(expected.getAsJsonObject(), "offline", false);
        if (offline != (owner == null) || owner != null && offlineRow) {
            return CompletableFuture.completedFuture(status(Values.error("Owner availability changed"), owner != null));
        }
        if (owner == null) {
            return CompletableFuture.completedFuture(offline(server, ownerId, op, args));
        }
        if (owner.hasDisconnected() || !WorkOrigin.finishDeparture(owner)
                || !ServerPlayNetworking.canSend(owner, AtelierPackets.DISPLAY_TYPE)) {
            return CompletableFuture.completedFuture(status(Values.error("Owner unavailable"), true));
        }
        // After an edit, both the visible list and the details window refresh on the same tick.
        var slot = switch (op) {
            case "list" -> Slot.LIST;
            case "inspect" -> Slot.DETAIL;
            default -> Slot.COMMAND;
        };
        int outstanding = 0;
        for (var request : pending.values()) {
            if (request.owner != owner) {
                continue;
            }
            outstanding++;
            if (outstanding >= 8 || request.actor == actor && request.slot == slot) {
                throw new IllegalStateException("Management request in progress");
            }
        }

        var ticket = UUID.randomUUID();
        var packet = new JsonObject();
        packet.addProperty("selectionRequest", ticket.toString());
        packet.add("action", args);
        if (slot == Slot.LIST) {
            // The owner still supplies the merged, searched and paged view, including temporary selections.
            var dimensions = new JsonArray();
            for (var level : server.getAllLevels()) {
                if (!ScratchSpace.isScratch(level.dimension())
                        && !PersistentSelections.get(level).rows(ownerId).isEmpty()) {
                    dimensions.add(dimension(level));
                }
            }
            packet.add("storedDimensions", dimensions);
        }
        var result = new CompletableFuture<JsonObject>();
        JsonObject destination = null;
        if (op.equals("visit")) {
            var denied = visitDenial(actor);
            if (denied != null) {
                return CompletableFuture.completedFuture(denied);
            }
            var selection = args.getAsJsonObject("expected");
            destination = Values.box(Values.box(selection));
            destination.addProperty("dimension", Values.required(selection, "dimension"));
        }

        pending.put(ticket,
                new Pending(actor, WorkOrigin.level(actor), owner, WorkOrigin.level(owner), slot,
                        destination, (long) server.getTickCount() + 100, result));
        ServerPlayNetworking.send(owner, new AtelierPackets.Display(packet.toString()));
        return result;
    }
}
