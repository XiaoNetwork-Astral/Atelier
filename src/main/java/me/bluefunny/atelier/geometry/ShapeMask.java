package me.bluefunny.atelier.geometry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Compact client-computed Axiom shape. The server still authorizes each ordinary edit. */
public final class ShapeMask {
    private static final int MAX_WINDOW_CELLS = 131_072;

    private ShapeMask() {
    }

    public static JsonObject encode(List<BlockPos> cells) {
        if (cells.isEmpty()) {
            throw new IllegalArgumentException("Axiom produced an empty shape");
        }
        var bounds = BlockBox.of(cells.getFirst());
        for (var pos : cells) {
            bounds = bounds.include(pos);
        }

        windowVolume(bounds);
        var min = bounds.min();
        int width = bounds.sizeX();
        int depth = bounds.sizeZ();
        var bits = new BitSet();
        for (var pos : cells) {
            int row = (pos.getY() - min.getY()) * depth + pos.getZ() - min.getZ();
            bits.set(row * width + pos.getX() - min.getX());
        }

        return pack(bounds, bits);
    }

    /** Encode one window of X-fastest, then Z, then Y cell indices relative to its bounds. */
    public static JsonObject encode(BlockBox bounds, BitSet bits) {
        if (bits.length() > windowVolume(bounds)) {
            throw new IllegalArgumentException("Shape mask cells exceed their window bounds");
        }
        return pack(bounds, bits);
    }

    private static JsonObject pack(BlockBox bounds, BitSet bits) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DeflaterOutputStream(bytes)) {
            output.write(bits.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot encode shape", e);
        }

        var mask = Values.box(bounds);
        mask.addProperty("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        return mask;
    }

    public static void emit(JsonObject mask, Consumer<BlockPos> sink) {
        var step = steps(mask, sink);
        while (step.getAsBoolean()) {
            // Immediate callers already have a bounded mask.
        }
    }

    static BooleanSupplier steps(JsonObject mask, Consumer<BlockPos> sink) {
        var bounds = Values.box(mask);
        int volume = windowVolume(bounds);
        var min = bounds.min();
        int width = bounds.sizeX();
        int depth = bounds.sizeZ();
        var bytes = Base64.getDecoder().decode(Values.required(mask, "data"));
        try (var input = new InflaterInputStream(new ByteArrayInputStream(bytes))) {
            var bits = BitSet.valueOf(input.readNBytes((volume + 7) / 8));
            if (input.read() != -1 || bits.length() > volume) {
                throw new IllegalArgumentException("Shape exceeds its bounds");
            }

            return new BooleanSupplier() {
                private int next = bits.nextSetBit(0);

                @Override
                public boolean getAsBoolean() {
                    if (next < 0) {
                        return false;
                    }

                    int bit = next;
                    next = bits.nextSetBit(bit + 1);
                    int row = bit / width;
                    sink.accept(min.offset(bit % width, row / depth, row % depth));
                    return true;
                }
            };
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid compressed shape");
        }
    }

    private static int windowVolume(BlockBox bounds) {
        WorldSurvey.validateVolume(bounds, MAX_WINDOW_CELLS);
        return bounds.sizeX() * bounds.sizeY() * bounds.sizeZ();
    }
}
