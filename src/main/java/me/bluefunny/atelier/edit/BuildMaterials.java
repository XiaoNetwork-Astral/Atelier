package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.protocol.Values;

public final class BuildMaterials {
    private static final int MAX_ENTRIES = 16;

    private record Entry(Material material, int cumulativeWeight) {
    }

    private BuildMaterials() {
    }

    record Material(BlockImage image, Set<Property<?>> leafProperties, Set<String> pinned) {
        Material(BlockImage image, Set<Property<?>> leafProperties) {
            this(image, leafProperties, null);
        }

        private BlockImage place(BlockPos pos, BlockState before, Map<BlockPos, Set<String>> pins) {
            if (pinned != null) {
                pins.put(pos, pinned);
            }
            return on(before);
        }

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
        return PlacementRules.resolve(level, specification, null, new JsonObject(), false);
    }

    public static BiFunction<BlockPos, BlockState, BlockState> scratch(ServerLevel level, JsonObject part) {
        if (!part.has("palette") && !part.has("seed") && !part.has("waxed")) {
            var state = Values.state(level, Values.required(part, "block"));
            return (pos, before) -> state;
        }

        var material = read(level, part, null, null);
        return (pos, before) -> material.apply(pos, before).state();
    }

    static BiFunction<BlockPos, BlockState, BlockImage> read(ServerLevel level, JsonObject part, JsonObject rules,
            Map<BlockPos, Set<String>> pins) {
        boolean collectPins = pins != null;
        if (!part.has("palette")) {
            if (part.has("seed")) {
                throw new IllegalArgumentException("seed applies only to a palette");
            }

            var fixed = PlacementRules.resolve(level, Values.required(part, "block"), rules, part, collectPins);
            return (pos, before) -> fixed.place(pos, before, pins);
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
            var material = PlacementRules.resolve(level, Values.required(entry, "block"), rules, entry, collectPins);
            weight += Values.integer(entry, "weight", 1, 1, 1_000_000);
            entries.add(new Entry(material, weight));
        }

        long seed = readSeed(part);
        return (pos, before) -> pick(entries, pos, seed).place(pos, before, pins);
    }

    public static Predicate<BlockState> shapeDestination(Level level, JsonObject cfg, boolean fusion) {
        var only = cfg.has("only") ? only(level, cfg.get("only")) : null;
        if (!fusion) {
            return only;
        }
        // Match the terrain sampler's state-only collision test, even on a dedicated server.
        Predicate<BlockState> open = state -> state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                .isEmpty();
        return only == null ? open : open.and(only);
    }

    public static Predicate<BlockState> only(Level level, JsonElement value) {
        if (value == null) {
            return state -> true;
        }
        if (!value.isJsonArray()) {
            return match(level, Values.onlyMatch(value, "only"));
        }

        var list = value.getAsJsonArray();
        if (list.isEmpty() || list.size() > Values.MAX_ONLY_MATCHES) {
            throw new IllegalArgumentException("only needs between 1 and " + Values.MAX_ONLY_MATCHES + " matches");
        }
        Predicate<BlockState> any = state -> false;
        for (var member : list) {
            any = any.or(match(level, Values.onlyMatch(member, "only")));
        }

        return any;
    }

    static boolean protects(List<Predicate<BlockState>> guards, BlockState live, BlockState projected) {
        for (var guard : guards) {
            if (guard.test(live) || live != projected && guard.test(projected)) {
                return true;
            }
        }
        return false;
    }

    static Predicate<BlockState> match(Level level, String only) {
        return switch (only) {
            case "all" -> state -> true;
            case "air" -> BlockState::isAir;
            case "solid" -> state -> !state.isAir() && state.getFluidState().isEmpty();
            default -> blockMatch(level, only);
        };
    }

    public static Predicate<BlockState> blockMatch(Level level, String specification) {
        var parsed = Values.parseState(level, specification);
        var block = parsed.blockState().getBlock();
        var properties = parsed.properties();
        if (properties.isEmpty()) {
            return state -> state.is(block);
        }

        return state -> {
            if (!state.is(block)) {
                return false;
            }

            var values = state.getValues();
            for (var property : properties.entrySet()) {
                if (!property.getValue().equals(values.get(property.getKey()))) {
                    return false;
                }
            }
            return true;
        };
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
