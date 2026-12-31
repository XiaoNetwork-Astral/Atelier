package me.bluefunny.atelier.server;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** The versioned Atelier payload of a standalone vanilla Marker. */
public record MarkerArea(BlockBox box, String name) {
    private static final String TYPE = "minecraft:marker";
    private static final String OWNER = "atelier:area";
    private static final int VERSION = 1;
    private static final int MAX_BLOCKS = 1_048_576;
    private static final int WORLD_LIMIT = 30_000_000;
    private static final Set<String> OWNED_DATA = Set.of(OWNER);
    private static final Set<String> PAYLOAD_FIELDS = Set.of("version", "from", "to", "name");
    private static final Set<String> CREATE_FIELDS = Set.of("op", "type", "from", "to", "config");
    private static final Set<String> QUERY_FIELDS = Set.of("op", "type", "from", "to", "ids", "selection");
    private static final Set<String> EDIT_FIELDS = Set.of("op", "type", "from", "to", "ids", "selection", "config");
    private static final Set<String> TRANSFORM_FIELDS = Set.of("op", "type", "from", "to", "ids", "selection",
            "offset", "destination");

    public static boolean requested(JsonObject args) {
        return TYPE.equals(text(args.get("type")));
    }

    public static void validateRequest(JsonObject args) {
        request(args);
    }

    static MarkerArea read(Entity entity) {
        if (!standalone(entity) || !(entity.level() instanceof ServerLevel level)) {
            return null;
        }
        try {
            var marker = read(EntityImage.capture(entity));
            return marker != null && inWorld(level, marker.box) ? marker : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static MarkerArea read(EntityImage image) {
        if (image == null || !TYPE.equals(image.type()) || image.vehicle() != null) {
            return null;
        }
        var data = image.data().getCompoundOrEmpty("data");
        // Mixed-ownership data must not be moved or deleted as an Atelier area.
        if (!data.keySet().equals(OWNED_DATA)) {
            return null;
        }
        var payload = data.getCompoundOrEmpty(OWNER);
        if (!payload.keySet().equals(PAYLOAD_FIELDS) || !(payload.get("version") instanceof IntTag)
                || payload.getIntOr("version", 0) != VERSION || !(payload.get("name") instanceof StringTag)) {
            return null;
        }
        var name = payload.getStringOr("name", "");
        var from = storedPoint(payload, "from");
        var to = storedPoint(payload, "to");
        if (from == null || to == null || !validName(name) || !center(from).equals(image.position())) {
            return null;
        }
        var box = BlockBox.of(from, to);
        return from.equals(box.min()) && to.equals(box.max()) && fits(box) ? new MarkerArea(box, name) : null;
    }

    static EntityChanges plan(ServerLevel level, JsonObject args, BlockBox area, List<Entity> selected) {
        var request = request(args);
        requireWorld(level, request.query);
        if (request.operation.equals("list")) {
            throw new IllegalArgumentException("Marker list does not create an entity plan");
        }
        if (request.operation.equals("create")) {
            if (!selected.isEmpty()) {
                throw new IllegalArgumentException("Marker create does not select an entity");
            }
            var image = new MarkerArea(request.query, request.name).create(level);
            return new EntityChanges(Map.of(), Map.of(image.id(), image));
        }
        if (selected.size() != 1) {
            throw unavailable();
        }
        var entity = selected.getFirst();
        var anchor = entity.blockPosition();
        if (!request.id.equals(entity.getUUID()) || !standalone(entity) || entity.level() != level
                || level.getEntity(request.id) != entity || area == null || !area.contains(anchor)
                || !request.query.contains(anchor) || !request.cells.isEmpty() && !request.cells.contains(anchor)) {
            throw unavailable();
        }
        var source = EntityImage.capture(entity);
        var marker = read(source);
        if (marker == null || !inWorld(level, marker.box)) {
            throw unavailable();
        }
        var before = Map.of(source.id(), source);
        if (request.operation.equals("delete")) {
            return new EntityChanges(before, Map.of());
        }
        var target = request.operation.equals("edit")
                ? new MarkerArea(request.replacement == null ? marker.box : request.replacement,
                        request.name == null ? marker.name : request.name)
                : new MarkerArea(translate(marker.box, request.offset, request.destination), marker.name);
        requireWorld(level, target.box);
        if (request.operation.equals("copy")) {
            var copy = target.create(level);
            return new EntityChanges(before, Map.of(source.id(), source, copy.id(), copy));
        }
        var result = target.equals(marker) ? source : target.write(level, source);
        return new EntityChanges(before, Map.of(result.id(), result));
    }

    JsonObject json() {
        var result = Values.box(box);
        result.addProperty("name", name);
        return result;
    }

    private EntityImage create(ServerLevel level) {
        var marker = EntityType.MARKER.create(level, EntitySpawnReason.COMMAND);
        if (marker == null) {
            throw new IllegalArgumentException("Cannot create a vanilla Marker");
        }
        return write(level, EntityImage.capture(marker));
    }

    private EntityImage write(ServerLevel level, EntityImage image) {
        var tag = image.data();
        var data = tag.getCompoundOrEmpty("data");
        if (tag.contains("data") && !(tag.get("data") instanceof CompoundTag)
                || !data.isEmpty() && !data.keySet().equals(OWNED_DATA)) {
            throw unavailable();
        }
        var payload = new CompoundTag();
        payload.putInt("version", VERSION);
        payload.putString("name", name);
        payload.putIntArray("from", coordinates(box.min()));
        payload.putIntArray("to", coordinates(box.max()));
        data.put(OWNER, payload);
        tag.put("data", data);
        var anchor = center(box.min());
        if (!anchor.equals(image.position())) {
            tag.store("Pos", Vec3.CODEC, anchor);
        }
        var result = new EntityImage(image.id(), TYPE, tag, null);
        result.detached(level);
        return result;
    }

    private record Request(String operation, BlockBox query, UUID id, Set<BlockPos> cells, String name,
            BlockBox replacement, BlockPos offset, BlockPos destination) {
    }

    private static Request request(JsonObject args) {
        var operation = text(args.get("op"));
        if (!requested(args) || operation == null) {
            throw new IllegalArgumentException("Expected a minecraft:marker operation");
        }
        fields(args, switch (operation) {
            case "create" -> CREATE_FIELDS;
            case "list", "delete" -> QUERY_FIELDS;
            case "edit" -> EDIT_FIELDS;
            case "move", "copy" -> TRANSFORM_FIELDS;
            default -> throw new IllegalArgumentException("Expected marker list, create, edit, move, copy or delete");
        });
        var query = box(args);
        var ids = args.get("ids");
        var id = operation.equals("create") || operation.equals("list") ? null : oneId(ids);
        if (operation.equals("list") && ids != null) {
            checkIds(ids);
        }
        var cells = selection(args.get("selection"), query);
        String name = operation.equals("create") ? "" : null;
        BlockBox replacement = null;
        if (args.has("config") || operation.equals("edit")) {
            var config = object(args.get("config"), "config");
            boolean create = operation.equals("create");
            fields(config, create ? Set.of("name") : Set.of("name", "area"));
            if (config.isEmpty()) {
                throw new IllegalArgumentException("Marker config must specify a name or an edit area");
            }
            if (config.has("name")) {
                name = text(config.get("name"));
                if (name == null || !validName(name)) {
                    throw new IllegalArgumentException("Expected a single-line marker name of at most 64 characters");
                }
            }
            if (config.has("area")) {
                var edited = object(config.get("area"), "area");
                fields(edited, Set.of("from", "to"));
                replacement = box(edited);
            }
        }
        BlockPos offset = null;
        BlockPos destination = null;
        if (operation.equals("move") || operation.equals("copy")) {
            if (args.has("offset") == args.has("destination")) {
                throw new IllegalArgumentException("Use exactly one of offset or destination for a marker transform");
            }
            if (args.has("offset")) {
                offset = Values.point(args, "offset");
            } else {
                destination = Values.point(args, "destination");
                if (!validPosition(destination)) {
                    throw outside();
                }
            }
        }
        return new Request(operation, query, id, cells, name, replacement, offset, destination);
    }

    private static UUID oneId(JsonElement value) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 1) {
            throw new IllegalArgumentException("Marker changes require exactly one explicit UUID in ids");
        }
        return uuid(value.getAsJsonArray().get(0));
    }

    private static void checkIds(JsonElement value) {
        if (!value.isJsonArray() || value.getAsJsonArray().isEmpty() || value.getAsJsonArray().size() > 64) {
            throw new IllegalArgumentException("Marker ids must contain 1–64 distinct UUIDs");
        }
        var seen = new HashSet<UUID>();
        for (var entry : value.getAsJsonArray()) {
            if (!seen.add(uuid(entry))) {
                throw new IllegalArgumentException("Repeated marker UUID");
            }
        }
    }

    private static UUID uuid(JsonElement value) {
        var text = text(value);
        if (text != null && text.length() == 36) {
            var id = UUID.fromString(text);
            if (id.toString().equalsIgnoreCase(text)) {
                return id;
            }
        }
        throw new IllegalArgumentException("Expected a marker UUID in ids");
    }

    private static Set<BlockPos> selection(JsonElement value, BlockBox query) {
        if (value == null) {
            return Set.of();
        }
        if (!value.isJsonArray() || value.getAsJsonArray().isEmpty() || value.getAsJsonArray().size() > 512) {
            throw new IllegalArgumentException("Marker selection must contain 1–512 cells");
        }
        var cells = new HashSet<BlockPos>();
        for (var entry : value.getAsJsonArray()) {
            var cell = Values.point(entry, "selection");
            if (!query.contains(cell)) {
                throw new IllegalArgumentException("Selection cell outside the marker query box");
            }
            cells.add(cell);
        }
        return cells;
    }

    private static JsonObject object(JsonElement value, String field) {
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException("Expected a marker object for " + field);
        }
        return value.getAsJsonObject();
    }

    private static String text(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }

    private static void fields(JsonObject value, Set<String> allowed) {
        if (!allowed.containsAll(value.keySet())) {
            throw new IllegalArgumentException("Unsupported field for this marker operation");
        }
    }

    private static BlockBox box(JsonObject value) {
        var result = BlockBox.of(Values.point(value, "from"), Values.point(value, "to"));
        if (!fits(result)) {
            throw outside();
        }
        return result;
    }

    private static BlockBox translate(BlockBox source, BlockPos offset, BlockPos destination) {
        var min = source.min();
        var max = source.max();
        try {
            var target = offset == null
                    ? destination
                    : new BlockPos(
                            Math.addExact(min.getX(), offset.getX()), Math.addExact(min.getY(), offset.getY()),
                            Math.addExact(min.getZ(), offset.getZ()));
            var end = new BlockPos(Math.addExact(target.getX(), max.getX() - min.getX()),
                    Math.addExact(target.getY(), max.getY() - min.getY()),
                    Math.addExact(target.getZ(), max.getZ() - min.getZ()));
            return BlockBox.of(target, end);
        } catch (ArithmeticException overflow) {
            throw outside();
        }
    }

    private static BlockPos storedPoint(CompoundTag tag, String field) {
        var values = tag.getIntArray(field).orElse(null);
        return values != null && values.length == 3 ? new BlockPos(values[0], values[1], values[2]) : null;
    }

    private static int[] coordinates(BlockPos pos) {
        return new int[]{pos.getX(), pos.getY(), pos.getZ()};
    }

    private static Vec3 center(BlockPos pos) {
        return new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    static boolean isMarker(Entity entity) {
        return entity.getType() == EntityType.MARKER;
    }

    private static boolean standalone(Entity entity) {
        return isMarker(entity) && !entity.isRemoved()
                && entity.getVehicle() == null && entity.getPassengers().isEmpty();
    }

    private static boolean validPosition(BlockPos pos) {
        return pos.getX() >= -WORLD_LIMIT && pos.getX() < WORLD_LIMIT
                && pos.getZ() >= -WORLD_LIMIT && pos.getZ() < WORLD_LIMIT && pos.equals(BlockPos.of(pos.asLong()));
    }

    private static boolean fits(BlockBox box) {
        return validPosition(box.min()) && validPosition(box.max()) && WorldSurvey.fitsWindow(box, MAX_BLOCKS);
    }

    private static boolean inWorld(ServerLevel level, BlockBox box) {
        return WorldSurvey.inBounds(level, box.min()) && WorldSurvey.inBounds(level, box.max());
    }

    private static void requireWorld(ServerLevel level, BlockBox box) {
        if (!fits(box) || !inWorld(level, box)) {
            throw outside();
        }
    }

    private static IllegalArgumentException outside() {
        return new IllegalArgumentException("Marker box is outside the world or exceeds the region limit");
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("Requested Atelier Marker is not available in the query");
    }

    private static boolean validName(String name) {
        if (name.length() > 128 || name.codePointCount(0, name.length()) > 64) {
            return false;
        }
        for (int i = 0; i < name.length();) {
            int point = name.codePointAt(i);
            switch (Character.getType(point)) {
                case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                        Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> {
                    return false;
                }
            }
            // Formatting codes and invisible characters not classified as Format.
            if (point == 0x00A7 || point == 0x034F || point == 0x115F || point == 0x1160
                    || point == 0x17B4 || point == 0x17B5 || point >= 0x180B && point <= 0x180F
                    || point == 0x3164 || point == 0xFFA0 || point >= 0xFE00 && point <= 0xFE0F
                    || point == 0xFFFC || point == 0xFFFD || point >= 0xE0100 && point <= 0xE01EF) {
                return false;
            }
            i += Character.charCount(point);
        }
        return true;
    }
}
