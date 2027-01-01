package me.bluefunny.atelier.protocol;

import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

/** Bounded, block-state-only wire format. The model never supplies a lesson. */
public final class PonderData {
    public static final int MAX_STEPS = 96;
    public static final int MAX_CELLS = 32768;
    public static final int MAX_PALETTE = 1024;
    public static final int MAX_AXIS = 128;

    private PonderData() {
    }

    public static boolean query(JsonObject args) {
        return args.get("action") instanceof JsonPrimitive name && name.isString()
                && (name.getAsString().equals("list") || name.getAsString().equals("inspect"));
    }

    public static ResourceLocation item(JsonObject args) {
        String item = Values.text(args, "item", "");
        var id = item.length() <= 256 ? ResourceLocation.tryParse(item) : null;
        if (id == null || id.getPath().isEmpty() || !id.toString().equals(item)) {
            throw new IllegalArgumentException("Expected a namespaced item or block id for Ponder");
        }
        return id;
    }

    // X, Y, Z each take seven bits. Position order also makes duplicate cells unambiguous.
    public static int pack(BlockPos p, int index) {
        return pack(p.getX(), p.getY(), p.getZ(), index);
    }

    public static int pack(int x, int y, int z, int index) {
        if ((x | y | z) < 0 || (x | y | z) >= MAX_AXIS || index < 0 || index >= MAX_PALETTE) {
            throw new IllegalArgumentException("Ponder scene exceeds the supported dimensions or palette");
        }
        return x << 24 | y << 17 | z << 10 | index;
    }

    public static BlockPos position(int cell) {
        return new BlockPos(cell >>> 24, cell >>> 17 & 127, cell >>> 10 & 127);
    }

    public static int index(int cell) {
        return cell & (MAX_PALETTE - 1);
    }

    public static void validateState(String state) {
        if (state.isBlank() || state.length() > 512) {
            throw new IllegalArgumentException("Invalid Ponder block state");
        }
    }

    public static void validate(JsonElement value) {
        if (!(value instanceof JsonObject lesson) || !lesson.keySet().equals(Set.of("palette", "frames"))
                || !(lesson.get("palette") instanceof JsonArray palette) || palette.isEmpty()
                || palette.size() > MAX_PALETTE || !(lesson.get("frames") instanceof JsonArray frames)
                || frames.isEmpty() || frames.size() > MAX_STEPS) {
            throw new IllegalArgumentException("Expected a bounded Ponder lesson");
        }
        for (var entry : palette) {
            if (!(entry instanceof JsonPrimitive text) || !text.isString()) {
                throw new IllegalArgumentException("Invalid Ponder block state");
            }
            validateState(text.getAsString());
        }
        int total = 0;
        for (var frame : frames) {
            if (!(frame instanceof JsonArray cells) || (total += cells.size()) > MAX_CELLS) {
                throw new IllegalArgumentException("Oversized Ponder sequence");
            }
            int last = -1;
            for (var cell : cells) {
                String encoded = cell instanceof JsonPrimitive number && number.isNumber()
                        ? number.getAsString()
                        : null;
                if (encoded == null || encoded.length() > 10) {
                    throw new IllegalArgumentException("Expected a packed Ponder cell");
                }
                int packed = Integer.parseInt(encoded);
                int position = packed >>> 10;
                if (packed < 0 || position <= last || index(packed) >= palette.size()) {
                    throw new IllegalArgumentException("Duplicate, unordered or invalid Ponder cell");
                }
                last = position;
            }
        }
        if (total == 0) {
            throw new IllegalArgumentException("This Ponder scene contains no visible blocks");
        }
    }
}
