package me.bluefunny.atelier.edit;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.HoneycombItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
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
        if (block instanceof LeavesBlock)
            preset.addProperty("persistent", "true");
        if (HoneycombItem.WAXABLES.get().containsKey(block))
            preset.addProperty("$wax", "true");
        return preset;
    }
    public static boolean waxable(Block block) {
        return HoneycombItem.WAXABLES.get().containsKey(block)
                || HoneycombItem.WAX_OFF_BY_BLOCK.get().containsKey(block);
    }
    public static boolean connected(Block block) {
        return block instanceof FenceBlock || block instanceof IronBarsBlock || block instanceof WallBlock;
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
            if (wax)
                state = HoneycombItem.getWaxed(state).orElse(state);
            else if (HoneycombItem.WAX_OFF_BY_BLOCK.get().containsKey(block))
                state = HoneycombItem.WAX_OFF_BY_BLOCK.get().get(block).withPropertiesOf(state);
        }
        var image = advanced(level, state, rule);
        if (rule.has(PlacementNbt.KEY)) {
            try {
                var overlay = PlacementNbt.parse(rule.get(PlacementNbt.KEY).getAsString());
                if (!overlay.isEmpty())
                    image = new BlockImage(state,
                            PlacementNbt.apply(level.registryAccess(), state, image.data(), overlay));
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException | StackOverflowError ex) {
                throw new IllegalArgumentException("Invalid SNBT rule for " + key);
            }
        }
        return new BuildMaterials.Material(image,
                block instanceof LeavesBlock ? parsed.properties().keySet() : null,
                connected(block) ? Set.copyOf(pinned) : null);
    }
    private static BlockImage advanced(ServerLevel level, BlockState state, JsonObject rule) {
        if (!(state.getBlock() instanceof EntityBlock factory)
                || rule.keySet().stream().noneMatch(k -> k.startsWith("$text")))
            return BlockImage.of(state);
        var entity = factory.newBlockEntity(BlockPos.ZERO, state);
        if (entity instanceof SignBlockEntity) {
            var data = entity.saveWithoutMetadata(level.registryAccess());
            for (int side = 0; side < 2; side++) {
                var text = new SignText();
                for (int i = 0; i < 4; i++)
                    text = text.setMessage(i, Component.literal(text(rule, side * 4 + i)));
                data.put(side == 0 ? "front_text" : "back_text", SignText.DIRECT_CODEC.encodeStart(
                        level.registryAccess().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), text)
                        .getOrThrow());
            }
            return new BlockImage(state, data);
        } else if (entity instanceof BaseContainerBlockEntity) {
            var item = new net.minecraft.world.item.ItemStack(state.getBlock());
            if (item.isEmpty())
                return BlockImage.of(state);
            item.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal(text(rule, 0)));
            entity.applyComponentsFromItemStack(item);
        } else
            return BlockImage.of(state);
        return new BlockImage(state, entity.saveWithoutMetadata(level.registryAccess()));
    }
    private static String text(JsonObject rule, int i) {
        String value = Values.text(rule, "$text" + i, "");
        if (value.length() > 96)
            throw new IllegalArgumentException("Display text is too long");
        return value;
    }

    public static void connect(ServerLevel level, List<NativeBatch.Edit> edits, Collection<BuildAction> pending,
            UUID version,
            Set<BlockPos> replaced, java.util.function.Function<BlockPos, NativeBatch.Edit> previous,
            java.util.function.Predicate<BlockPos> readable) {
        var cells = new HashMap<BlockPos, NativeBatch.Edit>();
        if (version != null)
            for (var action : pending)
                if (action.staged() && version.equals(action.design()))
                    for (var edit : action.edits())
                        if (!replaced.contains(edit.pos()))
                            cells.put(edit.pos(), edit);
        for (var edit : edits)
            cells.put(edit.pos(), edit);
        for (var edit : edits)
            for (var direction : Direction.Plane.HORIZONTAL) {
                var neighbor = edit.pos().relative(direction);
                if (!cells.containsKey(neighbor) && !replaced.contains(neighbor) && readable.test(neighbor)) {
                    var prior = previous.apply(neighbor);
                    if (prior != null)
                        cells.put(neighbor, prior);
                }
            }
        var updated = new LinkedHashMap<BlockPos, NativeBatch.Edit>();
        for (var edit : edits)
            updated.put(edit.pos(), edit);
        for (var edit : cells.values()) {
            if (edit.pinned() == null)
                continue;
            var pos = edit.pos();
            var state = edit.target().state();
            boolean wall = state.getBlock() instanceof WallBlock;
            boolean ns = false, ew = false;
            int count = 0;
            for (var dir : Direction.Plane.HORIZONTAL) {
                var neighbor = pos.relative(dir);
                if (!readable.test(neighbor))
                    continue;
                var next = cells.get(neighbor);
                var chunk = level.getChunkSource().getChunkNow(neighbor.getX() >> 4, neighbor.getZ() >> 4);
                if (chunk == null && next == null)
                    continue;
                var other = next != null ? next.target().state() : chunk.getBlockState(neighbor);
                var face = dir.getOpposite();
                boolean solid = other.isFaceSturdy(level, neighbor, face);
                boolean joins = state.getBlock() instanceof FenceBlock fence
                        ? fence.connectsTo(other, solid, face)
                        : state.getBlock() instanceof IronBarsBlock bars
                                ? bars.attachsTo(other, solid)
                                : other.is(net.minecraft.tags.BlockTags.WALLS)
                                        || other.getBlock() instanceof IronBarsBlock ||
                                        other.getBlock() instanceof FenceGateBlock
                                                && FenceGateBlock.connectsToDirection(other, face)
                                        || solid && !Block.isExceptionForConnection(other);
                String name = dir.getName();
                var property = state.getBlock().getStateDefinition().getProperty(name);
                if (property == null)
                    continue;
                if (!edit.pinned().contains(name))
                    state = set(state, property, wall ? (joins ? "low" : "none") : Boolean.toString(joins));
                var value = state.getValue(property).toString();
                if (!value.equals("none") && !value.equals("false")) {
                    count++;
                    if (dir.getAxis() == Direction.Axis.X)
                        ew = true;
                    else
                        ns = true;
                }
            }
            if (wall && !edit.pinned().contains("up"))
                state = state.setValue(WallBlock.UP, count != 2 || ns && ew);
            if (state != edit.target().state()) {
                replaced.add(pos);
                updated.put(pos, new NativeBatch.Edit(pos, edit.before(), new BlockImage(state, edit.target().data()),
                        edit.support(), edit.pinned()));
            }
        }
        edits.clear();
        edits.addAll(updated.values());
    }
}
