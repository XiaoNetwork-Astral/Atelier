package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** Block coordinates are inclusive, in world order [x, y, z]. */
public final class Values {
    private Values() {
    }

    public static JsonArray point(BlockPos pos) {
        var array = new JsonArray(3);
        array.add(pos.getX());
        array.add(pos.getY());
        array.add(pos.getZ());
        return array;
    }

    public static List<BlockPos> points(JsonObject part, String key) {
        var result = new ArrayList<BlockPos>();
        if (!part.has(key) || !part.get(key).isJsonArray()) {
            throw new IllegalArgumentException("Provide a list of coordinates in " + key);
        }

        part.getAsJsonArray(key).forEach(point -> result.add(point(point, key)));
        return result;
    }

    public static BlockPos point(JsonObject object, String key) {
        return point(object.get(key), key);
    }

    public static BlockPos point(JsonElement value, String key) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Expected " + key + " as [x,y,z]");
        }
        var a = value.getAsJsonArray();
        return new BlockPos(integer(a.get(0), key), integer(a.get(1), key), integer(a.get(2), key));
    }

    public static BlockBox box(JsonObject object) {
        var from = point(object, "from");
        return BlockBox.of(from, object.has("to") ? point(object, "to") : from);
    }

    public static JsonObject box(BlockBox box) {
        var result = new JsonObject();
        result.add("from", point(box.min()));
        result.add("to", point(box.max()));
        return result;
    }

    public static final int MAX_ONLY_MATCHES = 16;

    public static String onlyMatch(JsonElement value, String field) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().isBlank()) {
            throw new IllegalArgumentException(field + " expects a block filter or an array of block filter strings");
        }
        String spec = value.getAsString();
        if (spec.stripLeading().startsWith("[")) {
            throw new IllegalArgumentException(field + " 需要实际数组，别包成字符串。");
        }
        return spec;
    }

    public static String text(JsonObject object, String key, String fallback) {
        if (!object.has(key)) {
            return fallback;
        }
        var value = object.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected text for " + key);
        }

        return value.getAsString();
    }

    public static String required(JsonObject object, String key) {
        var value = text(object, key, "").strip();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Missing " + key);
        }

        return value;
    }

    public static UUID id(JsonObject object, String key) {
        return UUID.fromString(required(object, key));
    }

    public static int integer(JsonObject object, String key, int fallback, int low, int high) {
        int value = object.has(key) ? integer(object.get(key), key) : fallback;
        if (value < low || value > high) {
            throw new IllegalArgumentException(key + " must be between " + low + " and " + high);
        }

        return value;
    }

    private static int integer(JsonElement value, String key) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("Expected an integer in range for " + key);
            }
        }

        throw new IllegalArgumentException("Expected an integer for " + key);
    }

    public static long whole(JsonObject object, String key, long fallback) {
        if (!object.has(key)) {
            return fallback;
        }
        var value = object.get(key);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                long number = value.getAsBigDecimal().longValueExact();
                if (number >= 0) {
                    return number;
                }
            } catch (ArithmeticException ignored) {
                // Report the same field error for oversized and fractional values.
            }
        }
        throw new IllegalArgumentException("Expected a non-negative integer for " + key);
    }

    public static boolean flag(JsonObject object, String key, boolean fallback) {
        if (!object.has(key)) {
            return fallback;
        }
        var value = object.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected a boolean for " + key);
        }

        return value.getAsBoolean();
    }

    public static BlockState state(Level level, String specification) {
        return parseState(level, specification).blockState();
    }

    public static BlockStateParser.BlockResult parseState(Level level, String specification) {
        try {
            var blocks = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            return BlockStateParser.parseForBlock(blocks, specification, false);
        } catch (CommandSyntaxException e) {
            throw new IllegalArgumentException("Unknown block or invalid block state: " + specification);
        }
    }

    public static JsonObject error(String message) {
        var result = new JsonObject();
        result.addProperty("ok", false);
        result.addProperty("error", message);
        return result;
    }
}
