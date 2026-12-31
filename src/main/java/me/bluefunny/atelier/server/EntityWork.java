package me.bluefunny.atelier.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** The server keeps the immutable plan. Only its one-use ticket goes to the player's decision queue. */
final class EntityWork {
    private static final int LIMIT = 64;
    private static final int VALID_TICKS = 3600;

    private record Preview(UUID ticket, ServerPlayer player, String operation, UUID undo, long expires,
            SelectionAccess access, EntityChanges changes, Map<BlockPos, ObservedBlock.Version> blocks,
            JsonObject selection, Set<UUID> sources) {
    }

    private final Map<UUID, Preview> pending = new LinkedHashMap<>();
    private EntityLedger temporary;
    private boolean persistent;

    void retainHistory(boolean enabled) {
        if (persistent != enabled) {
            pending.clear();
            persistent = enabled;
        }
    }

    private EntityLedger ledger(ServerPlayer player) {
        if (persistent) {
            return EntityLedger.get(WorkOrigin.level(player), player.getUUID());
        }
        if (temporary == null) {
            temporary = EntityLedger.transientHistory();
        }
        return temporary;
    }

    void cancel(String conversation) {
        if (conversation.isEmpty()) {
            pending.clear();
        } else {
            pending.keySet().removeIf(id -> conversation.equals(id.toString()));
        }
    }

    void expire(long now) {
        if (!pending.isEmpty()) {
            pending.values().removeIf(p -> p.player().isRemoved() || now >= p.expires());
        }
    }

    static void require(ServerPlayer player, boolean read) {
        if (!read) {
            AtelierServer.require(AtelierPermission.ENTITY_EDIT.decision(player), "Requires atelier.entity.edit.");
            AtelierServer.require(NativeBatch.buildDecision(player), "Entity changes require construction permission.");
        }
        AtelierServer.require(WorldSurvey.chunkRequestDecision(player), "Entity selection requires access to chunks.");
        requireNative(player, AxiomPermission.ENTITY);
        requireNative(player, AxiomPermission.ENTITY_REQUESTDATA);
    }

    private static void requireNative(ServerPlayer player, AxiomPermission permission) {
        AtelierServer.require(WorkOrigin.axiomDecision(player, permission),
                "Requires Axiom " + permission.getPermissionNode());
    }

    private static void requireEffect(ServerPlayer player, EntityChanges changes) {
        // A copied source is a read dependency, not a mutation. Check the same rule for inverse plans.
        var before = changes.before();
        var after = changes.after();
        if (!before.keySet().containsAll(after.keySet())) {
            requireNative(player, AxiomPermission.ENTITY_SPAWN);
        }
        if (!after.keySet().containsAll(before.keySet())) {
            requireNative(player, AxiomPermission.ENTITY_DELETE);
        }
        for (var entry : after.entrySet()) {
            var original = before.get(entry.getKey());
            if (original != null && !original.equals(entry.getValue())) {
                requireNative(player, AxiomPermission.ENTITY_MANIPULATE);
                break;
            }
        }
    }

    private static void requireTool(ServerPlayer player, String operation) {
        switch (operation) {
            case "copy" -> AxiomTool.BUILDER_CLONE.require(player);
            case "move" -> AxiomTool.BUILDER_MOVE.require(player);
        }
    }

    JsonObject handle(ServerPlayer player, String tool, JsonObject args, BiConsumer<String, SectionCells> scopeCheck) {
        require(player, AtelierPackets.readOnly(tool, args));
        var level = WorkOrigin.level(player);
        var scope = Values.id(args, "conversation");
        expire(level.getGameTime());
        if (tool.equals("entity_commit")) {
            return commit(player, scope, Values.id(args, "entityTicket"), scopeCheck);
        }
        args = args.deepCopy();
        args.remove("conversation");
        ToolCatalog.expandOptions("atelier_entity", args);
        String op = Values.required(args, "op");
        var reply = new JsonObject();
        if (op.equals("history")) {
            var actions = new JsonArray();
            ledger(player).recent(scope).forEach(id -> actions.add(id.toString()));
            reply.add("history", actions);
            reply.addProperty("persistent", persistent);
            return reply;
        }
        requireTool(player, op);
        boolean marker = MarkerArea.requested(args);
        UUID undo = null;
        EntityChanges changes;
        Set<UUID> sources = new HashSet<>();
        if (op.equals("undo")) {
            undo = Values.id(args, "action");
            changes = ledger(player).lookup(undo, scope);
        } else if (op.equals("create")) {
            BlockBox area;
            if (marker) {
                area = Values.box(args);
            } else {
                var pos = BlockPos.containing(vector(args.getAsJsonArray("at")));
                area = BlockBox.of(pos, pos);
            }
            changes = EntityPlanner.plan(level, args, area, List.of());
        } else {
            var area = Values.box(args);
            var selected = select(player, area, args);
            if (op.equals("list")) {
                var rows = new JsonArray();
                for (var e : selected) {
                    sources.add(e.getUUID());
                }
                for (var e : selected) {
                    var row = EntityPlanner.describe(e);
                    var parent = e.getVehicle();
                    if (parent != null && sources.contains(parent.getUUID())) {
                        row.addProperty("vehicle", parent.getUUID().toString());
                    }
                    var passengers = new JsonArray();
                    for (var child : e.getPassengers()) {
                        if (sources.contains(child.getUUID())) {
                            passengers.add(child.getUUID().toString());
                        }
                    }
                    if (!passengers.isEmpty()) {
                        row.add("passengers", passengers);
                    }
                    if (parent != null && !sources.contains(parent.getUUID())
                            || passengers.size() != e.getPassengers().size()) {
                        row.addProperty("incompleteGroup", true);
                    }
                    rows.add(row);
                }
                reply.add("entities", rows);
                reply.addProperty("count", rows.size());
                return reply;
            }
            if (selected.isEmpty()) {
                throw new IllegalArgumentException("No matching entities in this selection.");
            }
            selected.forEach(e -> sources.add(e.getUUID()));
            changes = EntityPlanner.plan(level, args, area, selected);
        }
        requireEffect(player, changes);
        var check = new EntityFootprint(player, scope.toString(), scopeCheck, null);
        changes.validate(level, check::read, check::write);
        check.validate(changes);
        if (summarize(reply, changes, level) == 0) {
            reply.addProperty("unchanged", true);
            return reply;
        }
        UUID ticket = UUID.randomUUID();
        if (undo == null) {
            ledger(player).preflight(ticket, changes);
        }
        if (pending.size() >= 16 && !pending.containsKey(scope)) {
            throw new IllegalStateException("Too many pending entity reviews. Resolve them first.");
        }
        reply.addProperty("op", op);
        // A player approves one validated patch shared by every selected display. The bounded
        // entity samples are not a substitute for the content the player is authorizing.
        if (!marker && (op.equals("create") || op.equals("edit"))) {
            reply.add("display", args.get("config"));
        } else if (op.equals("group") || op.equals("ungroup")) {
            reply.add("root", args.get("root"));
        }
        reply.addProperty("entityTicket", ticket.toString());
        reply.add("bounds", Values.box(check.bounds()));
        pending.put(scope, new Preview(ticket, player, op, undo, level.getGameTime() + VALID_TICKS,
                SelectionAccess.current(player), changes, check.blocks(), sources.isEmpty() ? null : args, sources));
        return reply;
    }

    private JsonObject commit(ServerPlayer player, UUID scope, UUID ticket,
            BiConsumer<String, SectionCells> scopeCheck) {
        var preview = pending.get(scope);
        if (preview == null || preview.player() != player || !preview.ticket().equals(ticket)
                || preview.access() != SelectionAccess.current(player)) {
            throw new IllegalStateException("Expired or superseded entity approval. Request a new preview.");
        }
        pending.remove(scope);
        var level = WorkOrigin.level(player);
        requireTool(player, preview.operation());
        requireEffect(player, preview.changes());
        var ledger = ledger(player);
        if (preview.undo() != null) {
            if (!preview.changes().equals(ledger.lookup(preview.undo(), scope))) {
                throw new IllegalStateException("Entity history changed. Request a new preview.");
            }
        } else {
            ledger.preflight(ticket, preview.changes());
        }
        if (preview.selection() != null) {
            var current = select(player, Values.box(preview.selection()), preview.selection());
            if (current.size() != preview.sources().size() || current.stream()
                    .anyMatch(e -> !preview.sources().contains(e.getUUID()))) {
                throw new IllegalStateException("Entity selection changed. Request a new preview.");
            }
        }
        var check = new EntityFootprint(player, scope.toString(), scopeCheck, preview.blocks());
        var changes = preview.changes();
        changes.validate(level, check::read, check::write);
        check.validate(changes);
        var reply = new JsonObject();
        summarize(reply, changes, level);
        reply.addProperty("op", preview.operation());
        reply.addProperty("persistent", persistent);
        var inverse = changes.apply(level, check::read, check::write);
        try {
            if (preview.undo() == null) {
                // The source is a precondition for copying, not for undoing the new copies.
                if (preview.operation().equals("copy")) {
                    var copies = new LinkedHashMap<>(inverse.before());
                    copies.keySet().removeAll(preview.sources());
                    ledger.record(ticket, new EntityChanges(copies, Map.of()), scope);
                } else {
                    ledger.record(ticket, inverse, scope);
                }
                reply.addProperty("action", ticket.toString());
            } else {
                ledger.forget(preview.undo());
                reply.addProperty("undone", preview.undo().toString());
            }
        } catch (RuntimeException failure) {
            inverse.apply(level, check::read, check::write);
            throw failure;
        }
        reply.addProperty("applied", true);
        return reply;
    }

    private static List<Entity> select(ServerPlayer player, BlockBox area, JsonObject args) {
        var level = WorkOrigin.level(player);
        WorldSurvey.checkRegion(player, area);
        if (!WorldSurvey.fitsWindow(area, 1_048_576)) {
            throw new IllegalArgumentException("Entity selection too large. Use a smaller loaded area.");
        }
        EntityFootprint.requireLoaded(level, area);
        Set<UUID> ids = new HashSet<>();
        if (args.has("ids")) {
            var values = args.getAsJsonArray("ids");
            if (values.isEmpty() || values.size() > LIMIT) {
                throw new IllegalArgumentException("Provide 1–64 distinct entity UUIDs.");
            }
            for (var entry : values) {
                if (!ids.add(UUID.fromString(entry.getAsString()))) {
                    throw new IllegalArgumentException("Repeated entity UUID");
                }
            }
        }
        Set<BlockPos> cells = new HashSet<>();
        if (args.has("selection")) {
            var points = args.getAsJsonArray("selection");
            if (points.isEmpty() || points.size() > 512) {
                throw new IllegalArgumentException("Use 1–512 selected cells. Empty never selects the full box.");
            }
            for (var point : points) {
                var pos = Values.point(point, "selection");
                if (!area.contains(pos)) {
                    throw new IllegalArgumentException("Selection point outside entity query");
                }
                cells.add(pos);
            }
        }
        String type = args.has("type") ? Values.required(args, "type") : null;
        var selected = new ArrayList<Entity>();
        boolean listing = Values.required(args, "op").equals("list");
        boolean markers = MarkerArea.requested(args);
        for (var entity : level.getEntitiesOfClass(Entity.class, area.aabb().inflate(1.0e-6))) {
            if (entity instanceof Player || entity.isRemoved() || !area.contains(entity.blockPosition())
                    || !cells.isEmpty() && !cells.contains(entity.blockPosition())
                    || !ids.isEmpty() && !ids.contains(entity.getUUID())
                    || type != null
                            && !type.equals(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString())) {
                continue;
            }
            if (MarkerArea.isMarker(entity) && (!markers || MarkerArea.read(entity) == null)) {
                continue;
            }
            EntityFootprint.readable(player, entity);
            if (!markers && !EntityPlanner.eligible(entity)) {
                if (listing && ids.isEmpty()) {
                    continue;
                }
                throw new IllegalArgumentException("Unsupported entity in selection. Choose specific eligible ids.");
            }
            if (selected.size() == LIMIT) {
                throw new IllegalArgumentException("More than 64 entities. Narrow the selection.");
            }
            selected.add(entity);
        }
        if (!ids.isEmpty() && ids.size() != selected.size()) {
            throw new IllegalArgumentException("Not all requested entities are available in the selection.");
        }
        selected.sort(Comparator.comparing(Entity::getUUID));
        return selected;
    }

    private static int summarize(JsonObject reply, EntityChanges changes, ServerLevel level) {
        var ids = new LinkedHashSet<>(changes.before().keySet());
        ids.addAll(changes.after().keySet());
        var vehicles = changes.changedVehicles();
        var sample = new JsonArray();
        var changedIds = new JsonArray();
        var kinds = new JsonObject();
        int created = 0;
        int removed = 0;
        int changed = 0;
        for (var id : ids) {
            var before = changes.before().get(id);
            var after = changes.after().get(id);
            if (before != null && before.equals(after) && !vehicles.contains(id)) {
                continue;
            }
            if (before == null) {
                created++;
            } else if (after == null) {
                removed++;
            } else {
                changed++;
            }
            var target = after == null ? before : after;
            var type = target.type();
            kinds.addProperty(type, (kinds.has(type) ? kinds.get(type).getAsInt() : 0) + 1);
            changedIds.add(id.toString());
            if (sample.size() < 8) {
                var row = new JsonObject();
                row.addProperty("id", id.toString());
                row.addProperty("type", type);
                if (target.vehicle() != null) {
                    row.addProperty("vehicle", target.vehicle().toString());
                }
                if (vehicles.contains(id)) {
                    row.addProperty("groupChanged", true);
                }
                var area = MarkerArea.read(target);
                if (area != null) {
                    if (before != null) {
                        row.add("beforeMarker", after == null ? area.json() : MarkerArea.read(before).json());
                    }
                    if (after != null) {
                        row.add("afterMarker", area.json());
                    }
                    sample.add(row);
                    continue;
                }
                var entity = target.detached(level);
                row.addProperty("yaw", entity.getYRot());
                row.addProperty("pitch", entity.getXRot());
                if (before != null) {
                    row.add("from", point(before.position()));
                }
                if (after != null) {
                    row.add("to", point(after.position()));
                }
                if (DisplayEdits.isDisplay(entity)) {
                    var config = DisplayEdits.describe(entity).getAsJsonObject("config");
                    if (config.has("text")) {
                        String text = config.get("text").getAsString();
                        int length = text.codePointCount(0, text.length());
                        row.addProperty("text",
                                length <= 80 ? text : text.substring(0, text.offsetByCodePoints(0, 79)) + "…");
                    }
                }
                sample.add(row);
            }
        }
        reply.add("ids", changedIds);
        reply.add("sample", sample);
        reply.add("kinds", kinds);
        reply.addProperty("created", created);
        reply.addProperty("removed", removed);
        reply.addProperty("changed", changed);
        reply.addProperty("affected", changedIds.size());
        return changedIds.size();
    }

    static Vec3 vector(JsonArray point) {
        if (point == null || point.size() != 3) {
            throw new IllegalArgumentException("Expected a three-component position.");
        }
        for (var coordinate : point) {
            if (!coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber()
                    || !Double.isFinite(coordinate.getAsDouble()) || Math.abs(coordinate.getAsDouble()) > 30_000_000) {
                throw new IllegalArgumentException("Invalid entity coordinate.");
            }
        }
        return new Vec3(point.get(0).getAsDouble(), point.get(1).getAsDouble(), point.get(2).getAsDouble());
    }

    private static JsonArray point(Vec3 pos) {
        var result = new JsonArray();
        result.add(pos.x);
        result.add(pos.y);
        result.add(pos.z);
        return result;
    }
}
