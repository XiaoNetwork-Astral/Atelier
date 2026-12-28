package me.bluefunny.atelier.network;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type;
import net.minecraft.resources.ResourceLocation;

public final class AtelierPackets {
    public static final long REPLY_TIMEOUT_NANOS = 60_000_000_000L;
    private static final int MAX_TOOL_LENGTH = 64;
    public static final int MAX_ARGUMENTS_LENGTH = 10_000;
    public static final int MAX_PLACEMENT_RULES_LENGTH = 65_536;
    public static final int MAX_STRUCTURE_BYTES = 120_000;
    private static final int MAX_REPLY_LENGTH = 200_000;
    private static final int MAX_DISPLAY_LENGTH = 200_000;

    public static final Type<HistoryPreference> HISTORY_TYPE = new Type<>(id("history_preference"));
    public static final Type<Request> REQUEST_TYPE = new Type<>(id("request"));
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
                buffer.writeResourceLocation(packet.dimension());
                buffer.writeUtf(packet.tool(), MAX_TOOL_LENGTH);
                buffer.writeUtf(packet.arguments(), argumentLimit(packet.tool()));
            },
            buffer -> {
                long id = buffer.readVarLong();
                var dimension = buffer.readResourceLocation();
                String tool = buffer.readUtf(MAX_TOOL_LENGTH);
                return new Request(id, dimension, tool, buffer.readUtf(argumentLimit(tool)));
            });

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
        return op != null && op.isJsonPrimitive() && Set.of("visit", "back").contains(op.getAsString());
    }

    // Unknown operations must never be retried as reads.
    public static boolean readOnly(String tool, JsonObject args) {
        String op = args.has("op") && args.get("op").isJsonPrimitive() ? args.get("op").getAsString() : "";
        return switch (tool) {
            case "atelier_axiom", "axiom_scene", "axiom_buffer", "repair_page", "receipt_lookup", "selection_masks",
                    "scene",
                    "atelier_survey", "structure_export" ->
                true;
            case "atelier_scratch" -> Set.of("read", "limits").contains(op);
            case "atelier_nbt" -> Set.of("read", "diff", "inspect", "simulate").contains(op);
            case "atelier_action" -> Set.of("", "list", "status", "details", "parameters", "wait", "readable")
                    .contains(op);
            case "atelier_project" -> Set.of("", "resume", "list", "history", "projects", "get").contains(op);
            default -> false;
        };
    }

    public static int argumentLimit(String tool) {
        if ("management".equals(tool)) {
            return 65536;
        }
        if ("atelier_project".equals(tool)) {
            return 131072;
        }

        if ("atelier_build".equals(tool)) {
            return MAX_ARGUMENTS_LENGTH + MAX_PLACEMENT_RULES_LENGTH;
        }
        return "structure_import".equals(tool) || "axiom_apply".equals(tool) || "axiom_buffer".equals(tool)
                ? MAX_ARGUMENTS_LENGTH + MAX_STRUCTURE_BYTES / 3 * 4 + 10
                : MAX_ARGUMENTS_LENGTH;
    }

    public static void register() {
        PayloadTypeRegistry.playC2S().register(REQUEST_TYPE, REQUEST_CODEC);
        PayloadTypeRegistry.playC2S().register(HISTORY_TYPE, HISTORY_CODEC);
        PayloadTypeRegistry.playS2C().register(REPLY_TYPE, REPLY_CODEC);
        PayloadTypeRegistry.playS2C().register(DISPLAY_TYPE, DISPLAY_CODEC);
    }

    private static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath("atelier", path);
    }

    private static String checked(String value, int maxLength, String name) {
        Objects.requireNonNull(value, name);
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " exceeds " + maxLength + " characters");
        }

        return value;
    }

    public record Request(long id, ResourceLocation dimension, String tool, String arguments)
            implements
                CustomPacketPayload {
        public Request {
            Objects.requireNonNull(dimension, "dimension");
            tool = checked(tool, MAX_TOOL_LENGTH, "tool");
            arguments = checked(arguments, argumentLimit(tool), "arguments");
        }

        @Override
        public Type<Request> type() {
            return REQUEST_TYPE;
        }
    }

    // Transport heartbeat, never forwarded to models or cached as a receipt.
    public static final String WORKING = "{\"atelierPending\":true}";

    public record Reply(long id, String json) implements CustomPacketPayload {
        public Reply {
            json = checked(json, MAX_REPLY_LENGTH, "reply");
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

        @Override
        public Type<Display> type() {
            return DISPLAY_TYPE;
        }
    }
}
