package me.bluefunny.atelier.network;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;

import io.netty.buffer.ByteBufUtil;

import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import me.bluefunny.atelier.protocol.PonderData;
import me.bluefunny.atelier.protocol.SharedAnnotation;
import me.bluefunny.atelier.server.WorkOrigin;

public final class AtelierPackets {
    public static final long REPLY_TIMEOUT_NANOS = 60_000_000_000L;
    private static final int MAX_TOOL_LENGTH = 64;
    private static final int MAX_ARGUMENT_DEPTH = 64;
    public static final int MAX_ARGUMENTS_LENGTH = 10_000;
    public static final int MAX_REPAIR_SELECTION_PAGE = 128;
    public static final int MAX_PLACEMENT_RULES_LENGTH = 65_536;
    public static final int MAX_STRUCTURE_BYTES = 120_000;
    public static final int MAX_REPLY_JSON_LENGTH = 1_048_576;
    static final int MAX_TAG_REQUEST_BYTES = 384 * 1024;
    private static final int MAX_STRUCTURE_DATA_LENGTH = MAX_STRUCTURE_BYTES / 3 * 4;
    private static final int MAX_INTERNAL_LENGTH = 32 * 1024;
    private static final int MAX_MANAGEMENT_QUERY_LENGTH = 65_536;
    private static final int MAX_PROJECT_LENGTH = 131_072;
    // Base64 and deflate overhead for a full 131072-bit native mask.
    private static final int MAX_NATIVE_MASK_LENGTH = 22 * 1024;
    private static final int MAX_MODELLING_REQUEST_BYTES = 50 * 1024;
    private static final int MAX_REPLY_LENGTH = 200_000;
    private static final int MAX_DISPLAY_LENGTH = 200_000;
    private static final String REPLY_PART_PREFIX = "{\"atelierReplyPart\":";
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final List<String> SNBT_OPERATIONS = List.of("set", "insert");
    private static final JsonPrimitive EMPTY_PAYLOAD = new JsonPrimitive("");
    private static final Map<ServerGamePacketListenerImpl, RequestParts> REQUEST_PARTS = new HashMap<>();

    public static final Type<HistoryPreference> HISTORY_TYPE = new Type<>(id("history_preference"));
    public static final Type<Request> REQUEST_TYPE = new Type<>(id("request"));
    public static final Type<RequestPart> REQUEST_PART_TYPE = new Type<>(id("request_part"));
    public static final Type<Reply> REPLY_TYPE = new Type<>(id("reply"));
    public static final Type<Display> DISPLAY_TYPE = new Type<>(id("display"));

    // The client can request retention of its own server receipts, never supply edits or permissions.
    public record HistoryPreference(boolean persistent) implements CustomPacketPayload {
        @Override
        public Type<HistoryPreference> type() {
            return HISTORY_TYPE;
        }
    }

    public static final StreamCodec<RegistryFriendlyByteBuf, HistoryPreference> HISTORY_CODEC = StreamCodec.of(
            (buffer, packet) -> buffer.writeBoolean(packet.persistent()),
            buffer -> new HistoryPreference(buffer.readBoolean()));

    public static final StreamCodec<RegistryFriendlyByteBuf, Request> REQUEST_CODEC = StreamCodec.of(
            (buffer, packet) -> {
                buffer.writeVarLong(packet.id());
                buffer.writeIdentifier(packet.dimension());
                buffer.writeUtf(packet.tool(), MAX_TOOL_LENGTH);
                buffer.writeUtf(packet.arguments(), argumentLimit(packet.tool()));
            },
            buffer -> {
                long id = buffer.readVarLong();
                var dimension = buffer.readIdentifier();
                String tool = buffer.readUtf(MAX_TOOL_LENGTH);
                return new Request(id, dimension, tool, buffer.readUtf(argumentLimit(tool)));
            });

    static final StreamCodec<RegistryFriendlyByteBuf, RequestPart> REQUEST_PART_CODEC = StreamCodec.of(
            (buffer, packet) -> {
                buffer.writeVarLong(packet.id());
                buffer.writeIdentifier(packet.dimension());
                buffer.writeUtf(packet.tool(), MAX_TOOL_LENGTH);
                buffer.writeVarInt(packet.total());
                buffer.writeVarInt(packet.offset());
                buffer.writeByteArray(packet.bytes());
            },
            buffer -> new RequestPart(buffer.readVarLong(), buffer.readIdentifier(),
                    buffer.readUtf(MAX_TOOL_LENGTH), buffer.readVarInt(), buffer.readVarInt(),
                    buffer.readByteArray(RequestParts.MAX_PACKET_BYTES)));

    public static final StreamCodec<RegistryFriendlyByteBuf, Reply> REPLY_CODEC = StreamCodec.of(
            (buffer, packet) -> {
                buffer.writeVarLong(packet.id());
                buffer.writeUtf(packet.json(), MAX_REPLY_LENGTH);
            },
            buffer -> new Reply(buffer.readVarLong(), buffer.readUtf(MAX_REPLY_LENGTH)));

    public static final StreamCodec<RegistryFriendlyByteBuf, Display> DISPLAY_CODEC = StreamCodec.of(
            (buffer, packet) -> buffer.writeUtf(packet.json(), MAX_DISPLAY_LENGTH),
            buffer -> new Display(buffer.readUtf(MAX_DISPLAY_LENGTH)));

    private AtelierPackets() {
    }

    // Review the exact set, even when listing every UUID would overflow a control packet.
    public static JsonElement designActions(Set<String> ids) {
        var ordered = new JsonArray();
        ids.stream().sorted().forEach(ordered::add);
        if (ids.size() <= 200) {
            return ordered;
        }

        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(ordered.toString().getBytes(StandardCharsets.UTF_8));
            return new JsonPrimitive(HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    public static boolean matchesDesign(Set<String> ids, JsonElement supplied) {
        if (supplied == null || !supplied.isJsonArray()) {
            return designActions(ids).equals(supplied);
        }
        var remaining = new HashSet<>(ids);
        for (var id : supplied.getAsJsonArray()) {
            if (!id.isJsonPrimitive() || !remaining.remove(id.getAsString())) {
                return false;
            }
        }

        return remaining.isEmpty();
    }

    /** These controls transfer the visitor before the server can return the receipt. */
    public static boolean visit(JsonObject args) {
        var op = args.get("op");
        return op != null && op.isJsonPrimitive() && Set.of("visitDraft", "back").contains(op.getAsString());
    }

    // Unknown operations must never be retried as reads.
    public static boolean readOnly(String tool, JsonObject args) {
        String op = operation(args);
        return switch (tool) {
            case "atelier_axiom", "repair_page", "repair_manifest", "rewind_check", "receipt_lookup", "scene" -> true;
            case "management" -> switch (op) {
                case "players" -> Set.of("scratch", "selection").contains(text(args, "kind", "selection"));
                case "get", "list", "inspect" -> "selection".equals(text(args, "kind", "selection"));
                default -> false;
            };
            case "scratch_settings" -> !args.has("op")
                    || Set.of("get", "list", "conversationDrafts", "renewReview").contains(op);
            case "selection_masks" -> !args.has("restore") || falseFlag(args.get("restore"));
            case "atelier_survey" -> falseFlag(args.get("load"));
            case "blueprint_get" -> Set.of("list", "inspect", "download").contains(op);
            case "structure_export" -> Boolean.TRUE.equals(booleanValue(args.get("preview")))
                    && falseFlag(args.get("load"));
            case "atelier_scratch" -> Set.of("read", "limits").contains(op)
                    || op.equals("ponder") && PonderData.query(args);
            case "annotation_shared" -> SharedAnnotation.readOnly(args);
            case "atelier_entity" -> Set.of("list", "history").contains(op);
            case "atelier_nbt" -> Set.of("read", "diff", "inspect").contains(op);
            case "atelier_action" -> Set.of("", "list", "status", "details", "parameters", "readable", "change_page")
                    .contains(op);
            case "atelier_project" -> Set.of("", "resume", "list", "history", "projects", "get").contains(op);
            default -> false;
        };
    }

    public static boolean receiptLookup(String tool, JsonObject args) {
        String op = operation(args);
        return switch (tool) {
            case "entity_commit", "annotation_commit" -> true;
            case "atelier_nbt" -> op.equals("patch");
            case "atelier_scratch" -> op.equals("export");
            case "atelier_action" -> Set.of("stop", "start", "replace_remaining", "undo", "redo").contains(op);
            case "atelier_project" -> Set.of("put", "remove", "ack").contains(op);
            case "structure_import" -> !structurePage(args);
            case "blueprint_upload" -> args.has("partIndex") && Boolean.TRUE.equals(booleanValue(args.get("lastPart")));
            case "selection_claim" -> args.get("regions") instanceof JsonArray regions && !regions.isEmpty();
            case "atelier_build", "atelier_stamp", "atelier_terrain", "axiom_apply", "rewind_apply", "rewind_mark",
                    "projection_view", "design_cancel_approval", "design_revise", "design_present", "design_approve",
                    "design_discard", "selection_outline", "selection_update", "repair_apply", "repair_accept",
                    "repair_replan", "repair_extend", "repair_close" ->
                true;
            default -> false;
        };
    }

    private static boolean structurePage(JsonObject args) {
        return args.has("partIndex") && !Boolean.TRUE.equals(booleanValue(args.get("lastPart")));
    }

    private static Boolean booleanValue(JsonElement value) {
        return value instanceof JsonPrimitive flag && flag.isBoolean() ? flag.getAsBoolean() : null;
    }

    private static boolean falseFlag(JsonElement value) {
        return value instanceof JsonPrimitive flag && flag.isBoolean() && !flag.getAsBoolean();
    }

    public static int argumentLimit(String tool) {
        return switch (tool) {
            case "management", "selection_access", "selection_outlines" -> MAX_REPLY_JSON_LENGTH;
            case "atelier_project" -> MAX_PROJECT_LENGTH + MAX_INTERNAL_LENGTH;
            case "atelier_build" -> MAX_ARGUMENTS_LENGTH + MAX_PLACEMENT_RULES_LENGTH + MAX_INTERNAL_LENGTH;
            case "structure_import", "blueprint_upload", "axiom_apply", "axiom_buffer" ->
                MAX_ARGUMENTS_LENGTH + MAX_STRUCTURE_DATA_LENGTH + MAX_INTERNAL_LENGTH + ",\"data\":\"\"".length();
            default -> MAX_ARGUMENTS_LENGTH + MAX_INTERNAL_LENGTH;
        };
    }

    private static String operation(JsonObject args) {
        return text(args, "op", "");
    }

    private static String text(JsonObject args, String key, String missing) {
        var value = args.get(key);
        if (value == null) {
            return missing;
        }
        return value instanceof JsonPrimitive string && string.isString() ? string.getAsString() : "invalid";
    }

    private static int expandedLimit(String tool) {
        return switch (tool) {
            case "atelier_nbt", "atelier_build", "atelier_scratch" -> MAX_TAG_REQUEST_BYTES;
            case "axiom_scene" -> MAX_MODELLING_REQUEST_BYTES;
            default -> 0;
        };
    }

    static int transportLimit(String tool) {
        return Math.max(argumentLimit(tool) * 3, expandedLimit(tool));
    }

    public static List<CustomPacketPayload> requestPayloads(
            long id, Identifier dimension, String tool, JsonObject args) {
        String wire = args.toString();
        int bytes = ByteBufUtil.utf8Bytes(wire);
        boolean expanded = checkArgumentLength(tool, args, wire.length(), bytes);
        var request = new Request(id, dimension, tool, wire);
        if (!expanded && wire.length() <= argumentLimit(tool) && bytes <= RequestParts.capacity(dimension, tool)) {
            return List.of(request);
        }
        return RequestParts.split(request);
    }

    public static JsonObject ponderLoadRequest(JsonObject args, JsonObject lesson, int scene, int steps,
            long generation) {
        var request = new JsonObject();
        args.entrySet().forEach(field -> request.add(field.getKey(), field.getValue()));
        if (PonderData.query(args)) {
            // Check the complete standard load, including the longest valid starting step.
            request.addProperty("action", "load");
            request.addProperty("lease", "00000000-0000-0000-0000-000000000001");
            request.addProperty("scene", scene);
            request.addProperty("step", steps);
        }
        request.add("lesson", lesson);
        if (generation != 0 || args.has("accessGeneration")) {
            request.addProperty("accessGeneration", generation);
        }
        return request;
    }

    public static void checkPonderLoad(JsonObject request) {
        String wire = request.toString();
        checkNesting(wire);
        checkArgumentLength("atelier_scratch", request, wire.length(), ByteBufUtil.utf8Bytes(wire));
    }

    public static JsonObject parseArguments(Request request) {
        String wire = request.arguments();
        checkNesting(wire);
        var args = JSON.fromJson(wire, JsonObject.class);
        if (args == null) {
            throw new IllegalArgumentException("Expected a tool arguments object");
        }
        var generation = args.get("accessGeneration");
        if (generation != null && !integer(generation, false)) {
            throw new IllegalArgumentException("Invalid Atelier access generation");
        }
        // Neither padding nor discarded JSON may account for a separate field budget.
        if (wire.length() > MAX_ARGUMENTS_LENGTH && !wire.equals(args.toString())) {
            throw new IllegalArgumentException("Oversized tool arguments must use compact JSON");
        }
        return args;
    }

    private static boolean integer(JsonElement value, boolean intRange) {
        if (!(value instanceof JsonPrimitive number) || !number.isNumber()) {
            return false;
        }
        String token = number.getAsString();
        if (token.length() > (intRange ? 11 : 20)) {
            return false;
        }
        try {
            long parsed = Long.parseLong(token);
            return (!intRange || parsed == (int) parsed) && token.equals(Long.toString(parsed));
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static void checkNesting(String wire) {
        boolean quoted = false;
        int depth = 0;
        for (int i = 0; i < wire.length(); i++) {
            char ch = wire.charAt(i);
            if (quoted && ch == '\\') {
                i++;
            } else if (ch == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                if (ch == '}' || ch == ']') {
                    depth--;
                } else if ((ch == '{' || ch == '[') && ++depth > MAX_ARGUMENT_DEPTH) {
                    throw new IllegalArgumentException("Tool arguments are nested too deeply");
                }
            }
        }
    }

    public static void checkArguments(Request request, JsonObject args) {
        String tool = request.tool();
        String wire = request.arguments();
        int expanded = expandedLimit(tool);
        int limit = expanded == 0 ? transportLimit(tool) : expanded;
        int bytes = wire.length() <= limit / 3 ? wire.length() : ByteBufUtil.utf8Bytes(wire);
        checkArgumentLength(tool, args, wire.length(), bytes);
    }

    public static void checkToolOptions(String tool, JsonObject args) {
        if (options(tool, args, true).toString().length() > MAX_ARGUMENTS_LENGTH) {
            throw argumentsTooLarge(MAX_ARGUMENTS_LENGTH);
        }
    }

    private static boolean checkArgumentLength(String tool, JsonObject args, int length, int bytes) {
        if (tool.equals("repair_select") && (!(args.get("positions") instanceof JsonArray points)
                || points.isEmpty() || points.size() > MAX_REPAIR_SELECTION_PAGE
                || !points.asList().stream().allMatch(AtelierPackets::point))) {
            throw new IllegalArgumentException("Expected one bounded page of repair positions");
        }
        boolean selection = tool.equals("selection_access") || tool.equals("selection_outlines");
        if (tool.equals("management") || selection) {
            int limit = selection || "response".equals(operation(args))
                    ? MAX_REPLY_JSON_LENGTH
                    : MAX_MANAGEMENT_QUERY_LENGTH;
            if (length > limit || bytes > limit * 3) {
                throw new IllegalArgumentException("The complete management message exceeds " + limit + " characters");
            }
            return false;
        }
        int limit = transportLimit(tool);
        if (bytes > limit) {
            throw transferTooLarge(limit);
        }
        boolean ponderLoad = tool.equals("atelier_scratch") && operation(args).equals("ponder")
                && "load".equals(text(args, "action", ""));
        if (ponderLoad) {
            PonderData.validate(args.get("lesson"));
        }
        if (length <= MAX_ARGUMENTS_LENGTH) {
            return false;
        }

        var remaining = options(tool, args, false);
        int unroutedLength = remaining.toString().length();
        // The original wire length also includes the access generation removed by the server.
        if (length - unroutedLength > MAX_INTERNAL_LENGTH) {
            throw new IllegalArgumentException(
                    "Request routing metadata exceeds " + MAX_INTERNAL_LENGTH + " characters");
        }

        if (tool.equals("atelier_build")) {
            var rules = remaining.remove("placementRules");
            if (rules != null && rules.toString().length() > MAX_PLACEMENT_RULES_LENGTH) {
                throw new IllegalArgumentException("Placement rules exceed " + MAX_PLACEMENT_RULES_LENGTH
                        + " characters for one request.");
            }
        } else if (structureData(tool)) {
            var data = remaining.remove("data");
            if (data != null && !stringWithin(data, MAX_STRUCTURE_DATA_LENGTH)) {
                throw new IllegalArgumentException("Encoded structure data exceeds " + MAX_STRUCTURE_DATA_LENGTH
                        + " characters for one request.");
            }
        } else if (tool.equals("atelier_project")) {
            if (unroutedLength > MAX_PROJECT_LENGTH) {
                throw argumentsTooLarge(MAX_PROJECT_LENGTH);
            }
            remaining.remove("projectRoots");
        }
        if (remaining.toString().length() <= MAX_ARGUMENTS_LENGTH) {
            return false;
        }

        int expanded = expandedLimit(tool);
        if (expanded == 0) {
            throw argumentsTooLarge(MAX_ARGUMENTS_LENGTH);
        }
        if (bytes > expanded) {
            throw transferTooLarge(expanded);
        }
        checkExpandedArguments(tool, remaining, ponderLoad);
        return true;
    }

    private static JsonObject options(String tool, JsonObject args, boolean separate) {
        var options = new JsonObject();
        args.entrySet().forEach(field -> {
            String key = field.getKey();
            JsonElement value = field.getValue();
            if (!internal(tool, key, value) && !(separate && separateField(tool, key))) {
                options.add(key, value);
            }
        });
        return options;
    }

    private static boolean structureData(String tool) {
        return structureTransfer(tool) || tool.equals("axiom_apply") || tool.equals("axiom_buffer");
    }

    private static boolean structureTransfer(String tool) {
        return tool.equals("structure_import") || tool.equals("blueprint_upload");
    }

    private static boolean separateField(String tool, String key) {
        return switch (key) {
            case "placementRules" -> tool.equals("atelier_build");
            case "projectRoots" -> tool.equals("atelier_project");
            case "data" -> structureData(tool);
            default -> false;
        };
    }

    private static boolean internal(String tool, String key, JsonElement value) {
        return switch (key) {
            case "accessGeneration", "operator" -> integer(value, false);
            case "conversation", "request", "review", "draftTicket", "keepDesign", "task" -> uuid(value);
            case "agent", "conversationTitle", "operatorName" -> stringWithin(value, 256);
            case "stopSource" -> stringWithin(value, 10)
                    && Set.of("player", "connection", "model").contains(value.getAsString());
            case "assignment" -> box(value);
            case "reserved" ->
                value instanceof JsonArray areas && areas.asList().stream().allMatch(AtelierPackets::box);
            case "load" -> (tool.equals("structure_export") || tool.equals("atelier_nbt")) && falseFlag(value);
            case "partAt" -> structureTransfer(tool) && point(value);
            case "partIndex" -> structureData(tool) && integer(value, true);
            case "lastPart" -> structureTransfer(tool) && booleanValue(value) != null;
            default -> false;
        };
    }

    private static boolean stringWithin(JsonElement value, int limit) {
        return value instanceof JsonPrimitive string && string.isString() && string.getAsString().length() <= limit;
    }

    private static boolean uuid(JsonElement value) {
        if (!stringWithin(value, 36) || value.getAsString().length() != 36) {
            return false;
        }
        try {
            return UUID.fromString(value.getAsString()).toString().equalsIgnoreCase(value.getAsString());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean box(JsonElement value) {
        return value instanceof JsonObject box && box.size() == 2 && point(box.get("from")) && point(box.get("to"));
    }

    private static boolean point(JsonElement value) {
        return value instanceof JsonArray point && point.size() == 3
                && integer(point.get(0), true) && integer(point.get(1), true) && integer(point.get(2), true);
    }

    private static void checkExpandedArguments(String tool, JsonObject remaining, boolean ponderLoad) {
        boolean build = tool.equals("atelier_build");
        String op = operation(remaining);
        if (tool.equals("atelier_nbt") && (op.equals("patch") || op.equals("simulate"))) {
            var reduced = withoutSnbt(remaining.get("nbt"));
            if (reduced != null) {
                remaining.add("nbt", reduced);
            }
        } else if (ponderLoad) {
            remaining.remove("lesson");
        } else if ((build || tool.equals("atelier_scratch") && op.equals("write"))
                && remaining.get("parts") instanceof JsonArray parts) {
            var reduced = new JsonArray(parts.size());
            for (var part : parts) {
                if (part instanceof JsonObject row) {
                    var patch = withoutSnbt(row.get("nbt"));
                    var result = patch == null ? row : copyWith(row, "nbt", patch);
                    if (build && "native".equals(shape(row)) && row.get("mask") instanceof JsonObject mask
                            && mask.get("data") instanceof JsonPrimitive data && data.isString()) {
                        if (data.getAsString().length() > MAX_NATIVE_MASK_LENGTH) {
                            throw new IllegalArgumentException("Encoded native shape mask exceeds "
                                    + MAX_NATIVE_MASK_LENGTH + " characters for one mask.");
                        }
                        result = copyWith(result, "mask", copyWith(mask, "data", EMPTY_PAYLOAD));
                    }
                    reduced.add(result);
                } else {
                    reduced.add(part);
                }
            }
            remaining.add("parts", reduced);
        } else if (tool.equals("axiom_scene") && op.equals("modelling") && !remaining.has("canvas")
                && remaining.get("config") instanceof JsonObject config && modellingGrid(config.get("sections"))) {
            remaining.add("config", copyWith(config, "sections", new JsonArray()));
        }

        if (remaining.toString().length() > MAX_ARGUMENTS_LENGTH) {
            throw argumentsTooLarge(MAX_ARGUMENTS_LENGTH);
        }
    }

    private static String shape(JsonObject part) {
        var shape = part.get("shape");
        return shape instanceof JsonPrimitive name && name.isString() ? name.getAsString() : "";
    }

    private static boolean modellingGrid(JsonElement value) {
        if (!(value instanceof JsonArray sections) || sections.isEmpty() || sections.size() > 16) {
            return false;
        }

        int width = 0;
        for (var section : sections) {
            if (!(section instanceof JsonArray row) || row.size() < 2 || row.size() > 32
                    || width != 0 && width != row.size()) {
                return false;
            }
            width = row.size();
            for (var point : row) {
                if (!(point instanceof JsonArray coords) || coords.size() != 3) {
                    return false;
                }
                for (var coord : coords) {
                    if (!(coord instanceof JsonPrimitive number) || !number.isNumber()) {
                        return false;
                    }
                    String token = number.getAsString();
                    if (token.length() > 11) {
                        return false;
                    }
                    try {
                        Integer.parseInt(token);
                    } catch (NumberFormatException invalid) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static JsonObject withoutSnbt(JsonElement value) {
        if (!(value instanceof JsonObject patch)) {
            return null;
        }
        JsonObject reduced = null;
        for (String op : SNBT_OPERATIONS) {
            if (!(patch.get(op) instanceof JsonArray changes)) {
                continue;
            }
            JsonArray rows = null;
            for (int i = 0; i < changes.size(); i++) {
                var change = changes.get(i);
                if (change instanceof JsonObject fields && fields.get("path") instanceof JsonArray
                        && fields.get("value") instanceof JsonPrimitive snbt && snbt.isString()
                        && !snbt.getAsString().isBlank()) {
                    if (rows == null) {
                        rows = new JsonArray(changes.size());
                        for (int j = 0; j < i; j++) {
                            rows.add(changes.get(j));
                        }
                    }
                    rows.add(copyWith(fields, "value", EMPTY_PAYLOAD));
                } else if (rows != null) {
                    rows.add(change);
                }
            }
            if (rows != null) {
                if (reduced == null) {
                    reduced = copyWith(patch, op, rows);
                } else {
                    reduced.add(op, rows);
                }
            }
        }
        return reduced;
    }

    private static JsonObject copyWith(JsonObject source, String key, JsonElement value) {
        var copy = new JsonObject();
        source.entrySet()
                .forEach(field -> copy.add(field.getKey(), field.getKey().equals(key) ? value : field.getValue()));
        return copy;
    }

    private static IllegalArgumentException argumentsTooLarge(int limit) {
        return new IllegalArgumentException("Tool options exceed the " + limit
                + "-character limit for one request. Packet splitting does not raise that limit.");
    }

    private static IllegalArgumentException transferTooLarge(int limit) {
        return new IllegalArgumentException("Request exceeds the " + limit
                + "-byte Atelier transfer limit. Nothing submitted.");
    }

    public static void register(BiConsumer<ServerPlayer, Request> receive) {
        PayloadTypeRegistry.serverboundPlay().register(REQUEST_TYPE, REQUEST_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(REQUEST_PART_TYPE, REQUEST_PART_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(HISTORY_TYPE, HISTORY_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(REPLY_TYPE, REPLY_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(DISPLAY_TYPE, DISPLAY_CODEC);
        ServerPlayNetworking.registerGlobalReceiver(REQUEST_TYPE, (packet, context) -> {
            var player = context.player();
            if (online(player)) {
                if (packet.id() > 0) {
                    REQUEST_PARTS.computeIfAbsent(player.connection, ignored -> new RequestParts())
                            .nextRequest(packet.id());
                }
                receive.accept(player, packet);
            }
        });
        ServerPlayNetworking.registerGlobalReceiver(REQUEST_PART_TYPE, (packet, context) -> {
            var player = context.player();
            if (!online(player)) {
                return;
            }
            Request complete;
            try {
                var workWorld = WorkOrigin.level(player);
                complete = REQUEST_PARTS.computeIfAbsent(player.connection, ignored -> new RequestParts()).accept(
                        packet, player, player.level(), workWorld, workWorld.dimension().identifier(),
                        System.nanoTime());
            } catch (IllegalArgumentException invalid) {
                var error = new JsonObject();
                error.addProperty("error", invalid.getMessage());
                error.addProperty("submission", "rejected");
                ServerPlayNetworking.send(player, new Reply(packet.id(), error.toString()));
                return;
            }
            if (complete != null) {
                receive.accept(player, complete);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            long now = System.nanoTime();
            REQUEST_PARTS.forEach((connection, parts) -> {
                if (connection.player.level().getServer() == server) {
                    parts.expire(now);
                }
            });
        });
        ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL
                .register((player, origin, destination) -> discardRequestParts(player));
        ServerPlayConnectionEvents.DISCONNECT
                .register((handler, server) -> server.execute(() -> REQUEST_PARTS.remove(handler)));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> REQUEST_PARTS.keySet()
                .removeIf(connection -> connection.player.level().getServer() == server));
    }

    private static boolean online(ServerPlayer player) {
        return !player.hasDisconnected() && player.level().getServer().getPlayerList()
                .getPlayer(player.getUUID()) == player;
    }

    public static void discardRequestParts(ServerPlayer player) {
        var parts = REQUEST_PARTS.get(player.connection);
        if (parts != null) {
            parts.discard();
        }
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("atelier", path);
    }

    private static String checked(String value, int maxLength, String name) {
        Objects.requireNonNull(value, name);
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " exceeds " + maxLength + " characters");
        }

        return value;
    }

    public record Request(long id, Identifier dimension, String tool, String arguments)
            implements
                CustomPacketPayload {
        public Request {
            Objects.requireNonNull(dimension, "dimension");
            tool = checked(tool, MAX_TOOL_LENGTH, "tool");
            Objects.requireNonNull(arguments, "arguments");
            int ordinary = argumentLimit(tool);
            int expanded = expandedLimit(tool);
            if (arguments.length() > Math.max(ordinary, expanded)) {
                throw expanded == 0 ? argumentsTooLarge(ordinary) : transferTooLarge(expanded);
            }
        }

        @Override
        public Type<Request> type() {
            return REQUEST_TYPE;
        }
    }

    public record RequestPart(long id, Identifier dimension, String tool, int total, int offset, byte[] bytes)
            implements
                CustomPacketPayload {
        @Override
        public Type<RequestPart> type() {
            return REQUEST_PART_TYPE;
        }
    }

    public static List<Reply> replyPayloads(long id, String json) {
        if (json.length() <= MAX_REPLY_LENGTH) {
            return List.of(new Reply(id, json));
        }
        checked(json, MAX_REPLY_JSON_LENGTH, "complete reply");
        var replies = new ArrayList<Reply>();
        for (int offset = 0; offset < json.length();) {
            String header = REPLY_PART_PREFIX + "1,\"total\":" + json.length() + ",\"offset\":" + offset + ",\"data\":";
            int end = Math.min(json.length(), offset + (MAX_REPLY_LENGTH - header.length() - 3) / 2);
            String fragment;
            while (true) {
                if (end < json.length() && Character.isHighSurrogate(json.charAt(end - 1))) {
                    end--;
                }
                fragment = new JsonPrimitive(json.substring(offset, end)).toString();
                if (header.length() + fragment.length() + 1 <= MAX_REPLY_LENGTH) {
                    break;
                }
                end = offset + (end - offset) / 2;
            }
            replies.add(new Reply(id, header + fragment + "}"));
            offset = end;
        }
        return replies;
    }

    // One reassembly per pending request; a partial reply is never published to a caller.
    public static final class ReplyAssembly {
        private StringBuilder chunks;
        private long id;
        private int total;

        public String accept(Reply reply) {
            if (!reply.fragmented()) {
                if (chunks != null) {
                    throw invalidReplyParts();
                }
                return reply.json();
            }

            var part = JSON.fromJson(reply.json(), JsonObject.class);
            var version = part.get("atelierReplyPart");
            var sizeField = part.get("total");
            var offsetField = part.get("offset");
            if (!integer(version, true) || version.getAsInt() != 1
                    || !integer(sizeField, true) || !integer(offsetField, true)
                    || !stringWithin(part.get("data"), MAX_REPLY_LENGTH)) {
                throw invalidReplyParts();
            }

            int size = sizeField.getAsInt();
            int offset = offsetField.getAsInt();
            String fragment = part.get("data").getAsString();
            if (size <= MAX_REPLY_LENGTH || size > MAX_REPLY_JSON_LENGTH || fragment.isEmpty()
                    || offset != (chunks == null ? 0 : chunks.length()) || fragment.length() > size - offset
                    || chunks != null && (total != size || id != reply.id())) {
                throw invalidReplyParts();
            }
            if (chunks == null) {
                chunks = new StringBuilder(size);
                total = size;
                id = reply.id();
            }

            chunks.append(fragment);
            return chunks.length() == total ? chunks.toString() : null;
        }

        private static IllegalArgumentException invalidReplyParts() {
            return new IllegalArgumentException("Invalid or out-of-order Atelier reply parts");
        }
    }

    // Transport heartbeat, never forwarded to models or cached as a receipt.
    public static final String WORKING = "{\"atelierPending\":true}";

    public record Reply(long id, String json) implements CustomPacketPayload {
        public Reply {
            json = checked(json, MAX_REPLY_LENGTH, "reply");
        }

        public boolean fragmented() {
            return json.startsWith(REPLY_PART_PREFIX);
        }

        @Override
        public Type<Reply> type() {
            return REPLY_TYPE;
        }
    }

    public record Display(String json) implements CustomPacketPayload {
        public Display {
            json = checked(json, MAX_DISPLAY_LENGTH, "display");
        }

        /** A receipt can span many sparse sections. Older clients already accumulate running deltas by action. */
        public static void progress(JsonObject event, Consumer<Display> send) {
            String json = event.toString();
            if (json.length() <= MAX_DISPLAY_LENGTH) {
                send.accept(new Display(json));
                return;
            }
            var summary = new JsonObject();
            for (var field : event.entrySet()) {
                if (!field.getKey().equals("missedAt") && !field.getKey().equals("verifiedAt")) {
                    summary.add(field.getKey(), field.getValue());
                }
            }
            var last = new Display(summary.toString());
            summary.remove("effects");
            summary.remove("abandonedActions");
            if ("stopped".equals(summary.get("phase").getAsString()) && summary.has("verify")) {
                // A stopped repair has no future verification readback to supersede its missed cells.
                summary.addProperty("verify", "");
            }
            summary.addProperty("phase", "running");
            for (String key : List.of("missedAt", "verifiedAt")) {
                if (!(event.get(key) instanceof JsonArray deltas)) {
                    continue;
                }
                var page = new JsonArray();
                summary.add(key, page);
                int capacity = MAX_DISPLAY_LENGTH - summary.toString().length();
                int used = 0;
                for (var item : deltas) {
                    int size = item.toString().length();
                    if (!page.isEmpty() && used + 1 + size > capacity) {
                        send.accept(new Display(summary.toString()));
                        page = new JsonArray();
                        summary.add(key, page);
                        used = 0;
                    }
                    used += size + (page.isEmpty() ? 0 : 1);
                    page.add(item);
                }
                if (!page.isEmpty()) {
                    send.accept(new Display(summary.toString()));
                }
                summary.remove(key);
            }
            send.accept(last);
        }

        @Override
        public Type<Display> type() {
            return DISPLAY_TYPE;
        }
    }
}
