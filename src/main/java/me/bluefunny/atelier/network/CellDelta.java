package me.bluefunny.atelier.network;

import java.util.Base64;
import java.util.BitSet;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.edit.SectionCells;

/** Sparse receipts stay short for single edits and use a mask for dense sections. */
public final class CellDelta {
    private CellDelta() {
    }

    public static void add(JsonObject event, String name, SectionCells cells) {
        if (cells.isEmpty()) {
            return;
        }
        var values = new JsonArray();
        cells.sections((section, bits) -> {
            if (bits.cardinality() < 48) {
                SectionCells.each(section, bits, pos -> values.add(pos.asLong()));
            } else {
                var mask = new JsonArray();
                mask.add(section);
                mask.add(Base64.getEncoder().encodeToString(bits.toByteArray()));
                values.add(mask);
            }
        });

        event.add(name, values);
    }

    public static int each(JsonArray values, Consumer<BlockPos> consumer) {
        int count = 0;
        for (JsonElement item : values) {
            if (item.isJsonArray()) {
                var mask = item.getAsJsonArray();
                var bits = BitSet.valueOf(Base64.getDecoder().decode(mask.get(1).getAsString()));
                if (bits.length() > 4096) {
                    throw new IllegalArgumentException("Invalid receipt section");
                }

                count += bits.cardinality();
                SectionCells.each(mask.get(0).getAsLong(), bits, consumer);
            } else {
                count++;
                consumer.accept(BlockPos.of(item.getAsLong()));
            }
        }

        return count;
    }
}
