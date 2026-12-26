package me.bluefunny.atelier.edit;

import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.HoneycombItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import me.bluefunny.atelier.protocol.Values;

public final class PlacementRules {
    private PlacementRules() {
    }

    public static String id(Block block) {
        return BuiltInRegistries.BLOCK.getKey(block).toString();
    }

    public static JsonObject defaults(Block block) {
        var preset = new JsonObject();
        if (block instanceof LeavesBlock) {
            preset.addProperty("persistent", "true");
        }

        if (HoneycombItem.WAXABLES.get().containsKey(block)) {
            preset.addProperty("$wax", "true");
        }
        return preset;
    }

    public static boolean waxable(Block block) {
        return HoneycombItem.WAXABLES.get().containsKey(block)
                || HoneycombItem.WAX_OFF_BY_BLOCK.get().containsKey(block);
    }

    public static boolean connected(Block block) {
        return block instanceof FenceBlock || block instanceof IronBarsBlock || block instanceof WallBlock
                || block instanceof FenceGateBlock;
    }

    private static <T extends Comparable<T>> BlockState set(BlockState state, Property<T> key, String value) {
        return key.getValue(value).map(v -> state.setValue(key, v)).orElse(state);
    }

    static BuildMaterials.Material resolve(ServerLevel level, String spec, JsonObject rules, JsonObject part) {
        var parsed = Values.parseState(level, spec);
        var state = parsed.blockState();
        var block = state.getBlock();
        String key = id(block);
        var rule = rules != null && rules.has(key) && rules.get(key).isJsonObject()
                ? rules.getAsJsonObject(key)
                : defaults(block);
        var pinned = new HashSet<String>();
        parsed.properties().keySet().forEach(p -> pinned.add(p.getName()));

        for (var property : state.getProperties()) {
            String name = property.getName();
            if (!pinned.contains(name) && rule.has(name) && rule.get(name).isJsonPrimitive()) {
                String value = rule.get(name).getAsString();
                if (property.getValue(value).isPresent()) {
                    state = set(state, property, value);
                    pinned.add(name);
                }
            }
        }

        if (waxable(block)) {
            boolean wax = part.has("waxed")
                    ? Values.flag(part, "waxed", false)
                    : rule.has("$wax")
                            ? rule.get("$wax").getAsBoolean()
                            : HoneycombItem.WAX_OFF_BY_BLOCK.get().containsKey(block);
            if (wax) {
                state = HoneycombItem.getWaxed(state).orElse(state);
            } else if (HoneycombItem.WAX_OFF_BY_BLOCK.get().containsKey(block)) {
                state = HoneycombItem.WAX_OFF_BY_BLOCK.get().get(block).withPropertiesOf(state);
            }
        }

        return new BuildMaterials.Material(BlockImage.of(state),
                block instanceof LeavesBlock ? parsed.properties().keySet() : null,
                connected(block) ? Set.copyOf(pinned) : null);
    }
}
