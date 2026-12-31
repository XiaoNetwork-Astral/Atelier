package me.bluefunny.atelier.server;

import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.math.Transformation;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DynamicOps;

import org.joml.Quaternionf;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.Values;

final class DisplayEdits {
    private static final int MAX_TEXT = 4096;
    private static final Set<String> BILLBOARDS = Set.of("fixed", "vertical", "horizontal", "center");
    private static final Set<String> ALIGNMENTS = Set.of("left", "center", "right");
    private static final Set<String> ITEM_DISPLAYS = Set.of("none", "thirdperson_lefthand", "thirdperson_righthand",
            "firstperson_lefthand", "firstperson_righthand", "head", "gui", "ground", "fixed");
    private static final Set<String> COMMON = Set.of("kind", "translation", "rotation", "rotationQuaternion",
            "rightRotationQuaternion", "scale", "billboard", "brightness", "viewRange", "width", "height",
            "shadowRadius", "shadowStrength", "interpolationDuration", "teleportDuration");
    private static final Set<String> TEXT = Set.of("text", "lineWidth", "background", "textOpacity", "shadow",
            "seeThrough", "defaultBackground", "alignment");

    private record Decimal(String key, String field, float initial, float max) {
    }

    private static final Decimal[] DECIMALS = {
            new Decimal("viewRange", "view_range", 1, Float.MAX_VALUE),
            new Decimal("width", "width", 0, Float.MAX_VALUE),
            new Decimal("height", "height", 0, Float.MAX_VALUE),
            new Decimal("shadowRadius", "shadow_radius", 0, Float.MAX_VALUE),
            new Decimal("shadowStrength", "shadow_strength", 1, 1)
    };

    private DisplayEdits() {
    }

    static boolean isDisplay(Entity e) {
        return e instanceof Display.BlockDisplay || e instanceof Display.ItemDisplay
                || e instanceof Display.TextDisplay;
    }

    static Entity create(ServerLevel level, JsonObject cfg, Vec3 position) {
        String kind = Values.required(cfg, "kind");
        EntityType<?> type = switch (kind) {
            case "block" -> EntityType.BLOCK_DISPLAY;
            case "item" -> EntityType.ITEM_DISPLAY;
            case "text" -> EntityType.TEXT_DISPLAY;
            default -> throw new IllegalArgumentException("kind must be block, item or text");
        };
        if (!cfg.has(kind)) {
            throw new IllegalArgumentException("Missing " + kind);
        }
        Entity display = type.create(level);
        if (display == null) {
            throw new IllegalArgumentException("Display type is not available in this world: " + kind);
        }
        display.setPos(position.x, position.y, position.z);
        edit(level, display, cfg);
        return display;
    }

    static void edit(ServerLevel level, Entity detached, JsonObject cfg) {
        String kind = kind(detached);
        if (detached.level() != level || detached.isRemoved() || level.getEntity(detached.getUUID()) == detached) {
            throw new IllegalArgumentException("Display edits require a detached entity from this world");
        }
        if (cfg.has("kind") && !kind.equals(Values.required(cfg, "kind"))) {
            throw new IllegalArgumentException("Cannot change a display's kind");
        }
        for (String key : cfg.keySet()) {
            boolean allowed = switch (kind) {
                case "block" -> key.equals("block");
                case "item" -> key.equals("item") || key.equals("itemDisplay");
                default -> TEXT.contains(key);
            };
            if (!allowed && !COMMON.contains(key)) {
                throw new IllegalArgumentException("Unsupported " + kind + " display property: " + key);
            }
        }
        if (cfg.size() == (cfg.has("kind") ? 1 : 0)) {
            return;
        }
        if (cfg.has("rotation") && cfg.has("rotationQuaternion")) {
            throw new IllegalArgumentException("Choose rotation or rotationQuaternion, not both");
        }

        CompoundTag data = EntityImage.save(detached);
        editTransform(data, cfg);
        if (cfg.has("billboard")) {
            data.putString("billboard", choice(cfg, "billboard", BILLBOARDS));
        }
        if (cfg.has("brightness")) {
            editBrightness(data, cfg.get("brightness"));
        }
        for (Decimal field : DECIMALS) {
            if (cfg.has(field.key)) {
                data.putFloat(field.field, decimal(cfg.get(field.key), field.key, 0, field.max));
            }
        }
        integer(data, cfg, "interpolationDuration", "interpolation_duration", 0, Integer.MAX_VALUE);
        integer(data, cfg, "teleportDuration", "teleport_duration", 0, 59);

        if (cfg.has("block")) {
            put(data, "block_state", BlockState.CODEC, NbtOps.INSTANCE, block(level, Values.required(cfg, "block")));
        }
        if (cfg.has("item")) {
            var id = ResourceLocation.tryParse(Values.required(cfg, "item"));
            var item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
            var stack = item == null ? ItemStack.EMPTY : new ItemStack(item);
            if (stack.isEmpty()) {
                throw new IllegalArgumentException("Expected a known, non-air item id");
            }
            put(data, "item", ItemStack.CODEC, ops(level), stack);
        }
        if (cfg.has("itemDisplay")) {
            data.putString("item_display", choice(cfg, "itemDisplay", ITEM_DISPLAYS));
        }
        if (kind.equals("text")) {
            editText(level, data, cfg);
        }

        detached.load(data.copy());
        var saved = EntityImage.save(detached);
        if (!data.equals(saved)) {
            var fields = new java.util.TreeSet<>(data.getAllKeys());
            fields.addAll(saved.getAllKeys());
            fields.removeIf(field -> java.util.Objects.equals(data.get(field), saved.get(field)));
            throw new IllegalArgumentException("Display data could not be loaded without loss: " + fields);
        }
    }

    private static BlockState block(ServerLevel level, String specification) {
        var reader = new StringReader(specification);
        try {
            var state = BlockStateParser.parseForBlock(level.registryAccess().lookupOrThrow(Registries.BLOCK),
                    reader, false).blockState();
            if (!reader.canRead()) {
                return state;
            }
        } catch (CommandSyntaxException failure) {
            throw new IllegalArgumentException("Expected a legal block state without NBT", failure);
        }
        throw new IllegalArgumentException("Trailing content is not allowed after a block state");
    }

    private static void editTransform(CompoundTag data, JsonObject cfg) {
        if (!cfg.has("translation") && !cfg.has("scale") && !cfg.has("rotation")
                && !cfg.has("rotationQuaternion") && !cfg.has("rightRotationQuaternion")) {
            return;
        }
        var transform = data.getCompound("transformation");
        if (cfg.has("translation")) {
            transform.put("translation", tagVector(vector(cfg, "translation", 3, Float.MAX_VALUE)));
        }
        if (cfg.has("scale")) {
            transform.put("scale", tagVector(vector(cfg, "scale", 3, Float.MAX_VALUE)));
        }
        if (cfg.has("rotation")) {
            var angles = vector(cfg, "rotation", 3, Float.MAX_VALUE);
            // Degrees about fixed axes, applied X then Y then Z (Rz * Ry * Rx).
            var q = new Quaternionf().rotationZYX(radians(angles[2]), radians(angles[1]), radians(angles[0]));
            transform.put("left_rotation", tagVector(new float[]{q.x(), q.y(), q.z(), q.w()}));
        }
        if (cfg.has("rotationQuaternion")) {
            transform.put("left_rotation", tagVector(quaternion(cfg, "rotationQuaternion")));
        }
        if (cfg.has("rightRotationQuaternion")) {
            transform.put("right_rotation", tagVector(quaternion(cfg, "rightRotationQuaternion")));
        }
        // The 1.21.1 display reader normalizes quaternion components before saving them again.
        put(data, "transformation", Transformation.CODEC, NbtOps.INSTANCE,
                Transformation.CODEC.parse(NbtOps.INSTANCE, transform).getOrThrow());
    }

    private static float radians(float degrees) {
        return (float) Math.toRadians(degrees % 360);
    }

    private static void editBrightness(CompoundTag data, JsonElement value) {
        if (value.isJsonNull()) {
            data.remove("brightness");
            return;
        }
        if (!value.isJsonObject()) {
            throw new IllegalArgumentException("brightness must be null or {block,sky}");
        }
        var fields = value.getAsJsonObject();
        if (fields.size() != 2 || !fields.has("block") || !fields.has("sky")) {
            throw new IllegalArgumentException("brightness requires block and sky (integers from 0 to 15)");
        }
        var light = new CompoundTag();
        light.putInt("block", Values.integer(fields, "block", 0, 0, 15));
        light.putInt("sky", Values.integer(fields, "sky", 0, 0, 15));
        data.put("brightness", light);
    }

    private static void editText(ServerLevel level, CompoundTag data, JsonObject cfg) {
        if (cfg.has("text")) {
            String text = Values.text(cfg, "text", "");
            if (text.length() > MAX_TEXT) {
                throw new IllegalArgumentException("text must be at most " + MAX_TEXT + " UTF-16 code units");
            }
            data.putString("text", Component.Serializer.toJson(Component.literal(text), level.registryAccess()));
        }
        integer(data, cfg, "lineWidth", "line_width", 1, MAX_TEXT);
        if (cfg.has("textOpacity")) {
            data.putByte("text_opacity", (byte) Values.integer(cfg, "textOpacity", 255, 0, 255));
        }
        if (cfg.has("background")) {
            long color = Values.whole(cfg, "background", 0);
            if (color > 0xffffffffL) {
                throw new IllegalArgumentException("background must be an unsigned 32-bit ARGB integer");
            }
            data.putInt("background", (int) color);
        }
        flag(data, cfg, "shadow", "shadow");
        flag(data, cfg, "seeThrough", "see_through");
        flag(data, cfg, "defaultBackground", "default_background");
        if (cfg.has("alignment")) {
            data.putString("alignment", choice(cfg, "alignment", ALIGNMENTS));
        }
    }

    static JsonObject describe(Entity e) {
        String kind = kind(e);
        if (!(e.level() instanceof ServerLevel level)) {
            throw new IllegalArgumentException("Expected a server display");
        }
        CompoundTag data = EntityImage.save(e);
        var result = new JsonObject();
        var cfg = new JsonObject();
        var uneditable = new JsonObject();
        cfg.addProperty("kind", kind);
        result.add("config", cfg);
        var transform = data.getCompound("transformation");
        describeVector(transform, cfg, uneditable, "translation", "translation", 0, 0, 0);
        describeVector(transform, cfg, uneditable, "scale", "scale", 1, 1, 1);
        describeVector(transform, cfg, uneditable, "rotationQuaternion", "left_rotation", 0, 0, 0, 1);
        describeVector(transform, cfg, uneditable, "rightRotationQuaternion", "right_rotation", 0, 0, 0, 1);
        cfg.addProperty("billboard", stringOr(data, "billboard", "fixed"));
        if (data.contains("brightness")) {
            var light = data.getCompound("brightness");
            var brightness = new JsonObject();
            brightness.addProperty("block", intOr(light, "block", 0));
            brightness.addProperty("sky", intOr(light, "sky", 0));
            cfg.add("brightness", brightness);
        } else {
            cfg.add("brightness", JsonNull.INSTANCE);
        }
        for (Decimal field : DECIMALS) {
            float value = floatOr(data, field.field, field.initial);
            if (!Float.isFinite(value)) {
                uneditable.addProperty(field.key, Float.toString(value));
            } else {
                (value >= 0 && value <= field.max ? cfg : uneditable).addProperty(field.key, value);
            }
        }
        describeInteger(cfg, uneditable, "interpolationDuration", intOr(data, "interpolation_duration", 0),
                0, Integer.MAX_VALUE);
        describeInteger(cfg, uneditable, "teleportDuration", intOr(data, "teleport_duration", 0), 0, 59);

        switch (kind) {
            case "block" -> cfg.addProperty("block", BlockStateParser.serialize(
                    read(data, "block_state", BlockState.CODEC, NbtOps.INSTANCE)));
            case "item" -> describeItem(data, cfg, result);
            default -> describeText(level, data, cfg, uneditable, result);
        }
        if (!uneditable.isEmpty()) {
            result.add("uneditable", uneditable);
        }
        return result;
    }

    private static void describeItem(CompoundTag data, JsonObject cfg, JsonObject result) {
        var item = data.getCompound("item");
        String id = stringOr(item, "id", "minecraft:air");
        int count = intOr(item, "count", item.contains("id") ? 1 : 0);
        boolean custom = !item.getCompound("components").isEmpty();
        cfg.addProperty("itemDisplay", stringOr(data, "item_display", "none"));
        result.addProperty("item", id);
        result.addProperty("itemCount", count);
        result.addProperty("itemHasComponents", custom);
        if (count == 1 && !custom && !id.equals("minecraft:air")) {
            cfg.addProperty("item", id);
        }
    }

    private static void describeText(ServerLevel level, CompoundTag data, JsonObject cfg, JsonObject uneditable,
            JsonObject result) {
        if (!(data.get("text") instanceof StringTag text)) {
            throw new IllegalArgumentException("Missing saved display text");
        }
        Component component = Component.Serializer.fromJson(text.getAsString(), level.registryAccess());
        if (component == null) {
            throw new IllegalArgumentException("Invalid saved display text");
        }
        String preview = component.getString(MAX_TEXT + 1);
        if (preview.length() <= MAX_TEXT && component.equals(Component.literal(preview))) {
            cfg.addProperty("text", preview);
        } else {
            result.addProperty("textPreview", preview.substring(0, Math.min(preview.length(), MAX_TEXT)));
            result.addProperty("textNotReplayable", true);
        }
        describeInteger(cfg, uneditable, "lineWidth", intOr(data, "line_width", 200), 1, MAX_TEXT);
        cfg.addProperty("background", Integer.toUnsignedLong(intOr(data, "background", 0x40000000)));
        cfg.addProperty("textOpacity", intOr(data, "text_opacity", -1) & 0xff);
        cfg.addProperty("shadow", data.getBoolean("shadow"));
        cfg.addProperty("seeThrough", data.getBoolean("see_through"));
        cfg.addProperty("defaultBackground", data.getBoolean("default_background"));
        cfg.addProperty("alignment", stringOr(data, "alignment", "center"));
    }

    private static void describeVector(CompoundTag transform, JsonObject cfg, JsonObject uneditable,
            String key, String field, float... fallback) {
        var list = transform.getList(field, Tag.TAG_FLOAT);
        var result = new JsonArray(fallback.length);
        boolean finite = true;
        if (transform.contains(field) && list.size() != fallback.length) {
            throw new IllegalArgumentException("Unexpected saved display vector: " + field);
        }
        for (int i = 0; i < fallback.length; i++) {
            float value = list.isEmpty() ? fallback[i] : list.getFloat(i);
            fallback[i] = value;
            if (Float.isFinite(value)) {
                result.add(value);
            } else {
                result.add(Float.toString(value));
                finite = false;
            }
        }
        (finite && (fallback.length != 4 || unit(fallback)) ? cfg : uneditable).add(key, result);
    }

    private static void describeInteger(JsonObject cfg, JsonObject uneditable, String key, int value, int min,
            int max) {
        (value >= min && value <= max ? cfg : uneditable).addProperty(key, value);
    }

    private static String kind(Entity e) {
        if (e instanceof Display.BlockDisplay) {
            return "block";
        }
        if (e instanceof Display.ItemDisplay) {
            return "item";
        }
        if (e instanceof Display.TextDisplay) {
            return "text";
        }
        throw new IllegalArgumentException("Expected a block, item or text display");
    }

    private static DynamicOps<Tag> ops(ServerLevel level) {
        return RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
    }

    private static <T> void put(CompoundTag data, String key, Codec<T> codec, DynamicOps<Tag> ops, T value) {
        data.put(key, codec.encodeStart(ops, value).getOrThrow());
    }

    private static <T> T read(CompoundTag data, String key, Codec<T> codec, DynamicOps<Tag> ops) {
        Tag saved = data.get(key);
        if (saved == null) {
            throw new IllegalArgumentException("Missing saved display field: " + key);
        }
        return codec.parse(ops, saved).getOrThrow();
    }

    private static String stringOr(CompoundTag data, String key, String fallback) {
        return data.contains(key, Tag.TAG_STRING) ? data.getString(key) : fallback;
    }

    private static int intOr(CompoundTag data, String key, int fallback) {
        return data.contains(key, Tag.TAG_ANY_NUMERIC) ? data.getInt(key) : fallback;
    }

    private static float floatOr(CompoundTag data, String key, float fallback) {
        return data.contains(key, Tag.TAG_ANY_NUMERIC) ? data.getFloat(key) : fallback;
    }

    private static String choice(JsonObject cfg, String key, Set<String> choices) {
        String value = Values.required(cfg, key);
        if (!choices.contains(value)) {
            throw new IllegalArgumentException("Invalid " + key + ": " + value);
        }
        return value;
    }

    private static void integer(CompoundTag tag, JsonObject cfg, String key, String field, int min, int max) {
        if (cfg.has(key)) {
            tag.putInt(field, Values.integer(cfg, key, min, min, max));
        }
    }

    private static void flag(CompoundTag tag, JsonObject cfg, String key, String field) {
        if (cfg.has(key)) {
            tag.putBoolean(field, Values.flag(cfg, key, false));
        }
    }

    private static float decimal(JsonElement element, String key, float min, float max) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected a number for " + key);
        }
        float number = element.getAsFloat();
        if (!Float.isFinite(number) || number < min || number > max) {
            throw new IllegalArgumentException("Expected a finite number in range for " + key);
        }
        return number;
    }

    private static float[] vector(JsonObject cfg, String key, int length, float max) {
        var value = cfg.get(key);
        if (!value.isJsonArray() || value.getAsJsonArray().size() != length) {
            throw new IllegalArgumentException(key + " requires " + length + " numbers");
        }
        var numbers = value.getAsJsonArray();
        var vector = new float[length];
        for (int i = 0; i < length; i++) {
            vector[i] = decimal(numbers.get(i), key, -max, max);
        }
        return vector;
    }

    private static boolean unit(float[] q) {
        double normSquared = 0;
        for (float component : q) {
            normSquared += (double) component * component;
        }
        return Math.abs(normSquared - 1) <= 1e-5;
    }

    private static float[] quaternion(JsonObject cfg, String key) {
        var q = vector(cfg, key, 4, Float.MAX_VALUE);
        if (!unit(q)) {
            throw new IllegalArgumentException(key + " requires a unit quaternion [x,y,z,w]");
        }
        return q;
    }

    private static ListTag tagVector(float[] values) {
        var tag = new ListTag();
        for (float value : values) {
            tag.add(FloatTag.valueOf(value));
        }
        return tag;
    }
}
