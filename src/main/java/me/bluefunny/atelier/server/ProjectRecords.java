package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.Map;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Decoder;
import com.mojang.serialization.DynamicOps;

/** The existing string map on disk, with a hash index for large histories. */
final class ProjectRecords implements Decoder<Map<String, String>> {
    private static final Codec<Map<String, String>> WIRE = Codec.unboundedMap(Codec.STRING, Codec.STRING);
    static final Codec<Map<String, String>> CODEC = Codec.of(WIRE, new ProjectRecords(), "Atelier project records");

    private ProjectRecords() {
    }

    @Override
    public <T> DataResult<Pair<Map<String, String>, T>> decode(DynamicOps<T> ops, T input) {
        // Some DFU versions check duplicates with a linear search per entry. Use the original
        // decoder only for invalid maps, preserving its errors and partial recovery behavior.
        return ops.getMapValues(input).flatMap(entries -> {
            Map<String, String> records = new LinkedHashMap<>();
            try (entries) {
                var it = entries.iterator();
                while (it.hasNext()) {
                    var entry = it.next();
                    var key = ops.getStringValue(entry.getFirst()).result().orElse(null);
                    var value = ops.getStringValue(entry.getSecond()).result().orElse(null);
                    if (key == null || value == null || records.putIfAbsent(key, value) != null) {
                        return WIRE.decode(ops, input);
                    }
                }
            }

            return DataResult.success(Pair.of(records, input));
        });
    }
}
