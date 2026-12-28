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
    private static final int MAX_VOLUME = 131072;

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

        WorldSurvey.validateVolume(bounds, MAX_VOLUME);
        var min = bounds.min();
        int width = bounds.max().getX() - min.getX() + 1;
        int depth = bounds.max().getZ() - min.getZ() + 1;
        var bits = new BitSet();
        for (var pos : cells) {
            int row = (pos.getY() - min.getY()) * depth + pos.getZ() - min.getZ();
            bits.set(row * width + pos.getX() - min.getX());
        }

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
        WorldSurvey.validateVolume(bounds, MAX_VOLUME);
        var min = bounds.min();
        int width = bounds.max().getX() - min.getX() + 1;
        int depth = bounds.max().getZ() - min.getZ() + 1;
        int volume = width * depth * (bounds.max().getY() - min.getY() + 1);
        var bytes = Base64.getDecoder().decode(Values.required(mask, "data"));
        try (var input = new InflaterInputStream(new ByteArrayInputStream(bytes))) {
            var bits = BitSet.valueOf(input.readNBytes((volume + 7) / 8));
            if (input.read() != -1 || bits.length() > volume) {
                throw new IllegalArgumentException("Shape exceeds its bounds");
            }

            var indices = bits.stream().iterator();
            return () -> {
                if (!indices.hasNext()) {
                    return false;
                }
                int bit = indices.nextInt();
                int row = bit / width;
                sink.accept(min.offset(bit % width, row / depth, row % depth));
                return true;
            };
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid compressed shape");
        }
    }
}
