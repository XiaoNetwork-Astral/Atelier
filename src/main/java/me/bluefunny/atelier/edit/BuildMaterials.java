package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.protocol.Values;

final class BuildMaterials {
    private static final int MAX_ENTRIES = 16;

    private record Entry(Material material, int cumulativeWeight) {
    }

    private BuildMaterials() {
    }

    record Material(BlockImage image, Set<Property<?>> leafProperties) {
        BlockImage on(BlockState before) {
            if (leafProperties == null || !before.is(image.state().getBlock())) {
                return image;
            }
            // The same leaves are already here. Only change properties explicitly requested.
            var state = before;
            for (var property : leafProperties) {
                state = copy(state, property);
            }
            return BlockImage.of(state);
        }

        private <T extends Comparable<T>> BlockState copy(BlockState state, Property<T> property) {
            return state.setValue(property, image.state().getValue(property));
        }
    }

    static Material direct(ServerLevel level, String specification) {
        var parsed = Values.parseState(level, specification);
        var state = parsed.blockState();
        if (!(state.getBlock() instanceof LeavesBlock)) {
            return new Material(BlockImage.of(state), null);
        }
        var explicit = parsed.properties().keySet();
        if (!explicit.contains(LeavesBlock.PERSISTENT)) {
            state = state.setValue(LeavesBlock.PERSISTENT, true);
        }
        return new Material(BlockImage.of(state), explicit);
    }

    static BiFunction<BlockPos, BlockState, BlockImage> read(ServerLevel level, JsonObject part) {
        if (!part.has("palette")) {
            if (part.has("seed")) {
                throw new IllegalArgumentException("seed applies only to a palette");
            }
            var fixed = direct(level, Values.required(part, "block"));
            return (pos, before) -> fixed.on(before);
        }
        if (part.has("block")) {
            throw new IllegalArgumentException("Provide either block or palette for a part");
        }
        var palette = part.get("palette");
        if (!palette.isJsonArray() || palette.getAsJsonArray().isEmpty()
                || palette.getAsJsonArray().size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("palette needs between 1 and " + MAX_ENTRIES + " entries");
        }
        List<Entry> entries = new ArrayList<>();
        int weight = 0;
        for (var value : palette.getAsJsonArray()) {
            if (!value.isJsonObject()) {
                throw new IllegalArgumentException("Each palette entry needs a block and an optional weight");
            }
            var entry = value.getAsJsonObject();
            var material = direct(level, Values.required(entry, "block"));
            weight += Values.integer(entry, "weight", 1, 1, 1_000_000);
            entries.add(new Entry(material, weight));
        }
        long seed = readSeed(part);
        return (pos, before) -> pick(entries, pos, seed).on(before);
    }

    static Predicate<BlockState> only(ServerLevel level, JsonElement value) {
        if (value == null) {
            return state -> true;
        }
        if (!value.isJsonArray()) {
            return match(level, specification(value));
        }
        var list = value.getAsJsonArray();
        if (list.isEmpty() || list.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("only needs between 1 and " + MAX_ENTRIES + " matches");
        }
        Predicate<BlockState> any = state -> false;
        for (var member : list) {
            any = any.or(match(level, specification(member)));
        }
        return any;
    }

    static Predicate<BlockState> match(ServerLevel level, String only) {
        return switch (only) {
            case "all" -> state -> true;
            case "air" -> BlockState::isAir;
            case "solid" -> state -> !state.isAir() && state.getFluidState().isEmpty();
            default -> {
                var match = Values.state(level, only);
                yield only.contains("[") ? state -> state == match : state -> state.is(match.getBlock());
            }
        };
    }

    private static String specification(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("only matches must be strings");
        }
        String spec = value.getAsString();
        if (spec.stripLeading().startsWith("[")) {
            throw new IllegalArgumentException("only 需要实际数组，别包成字符串。");
        }
        return spec;
    }

    private static long readSeed(JsonObject part) {
        if (!part.has("seed")) {
            return 0;
        }
        var value = part.get("seed");
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                return value.getAsBigDecimal().longValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                throw new IllegalArgumentException("seed must be a signed 64-bit integer", e);
            }
        }
        throw new IllegalArgumentException("seed must be a signed 64-bit integer");
    }

    private static Material pick(List<Entry> entries, BlockPos pos, long seed) {
        // Hash all coordinate components before choosing a bucket so iteration and tile origins have no effect.
        long key = seed ^ (0x9E3779B97F4A7C15L * pos.getX()) ^ (0xD1B54A32D192ED03L * pos.getY())
                ^ (0x94D049BB133111EBL * pos.getZ());
        key = (key ^ (key >>> 30)) * 0xBF58476D1CE4E5B9L;
        key = (key ^ (key >>> 27)) * 0x94D049BB133111EBL;
        key ^= key >>> 31;
        int draw = (int) Long.remainderUnsigned(key, entries.getLast().cumulativeWeight);
        for (var entry : entries) {
            if (draw < entry.cumulativeWeight) {
                return entry.material;
            }
        }
        throw new IllegalStateException("Palette is missing the selected weight");
    }
}
