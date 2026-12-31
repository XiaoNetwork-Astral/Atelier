package me.bluefunny.atelier.server;

import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.phys.Vec3;

final class DisplayEditsChecks {
    private static final String BLOCK = "minecraft:oak_stairs[facing=west,half=top,shape=inner_left,waterlogged=true]";
    private static final String LITERAL = "{\"text\":\"This is literal\",\"clickEvent\":{}}\n座席 12 ";

    private DisplayEditsChecks() {
    }

    static void run(ServerLevel level, BlockPos base) {
        Vec3 start = Vec3.atLowerCornerOf(base).add(0.25, 0.5, 0.75);
        Entity block = block(level, start);
        Entity item = item(level, start.add(1, 0, 0));
        Entity text = text(level, start.add(2, 0, 0));
        var staged = List.of(block, item, text);
        try {
            for (Entity display : staged) {
                var before = save(display);
                require(level.getEntity(display.getUUID()) == null && level.addFreshEntity(display),
                        "Creation inserted a display or could not be installed");
                require(level.getEntity(display.getUUID()) == display && before.equals(save(display)),
                        "Installed display is not the entity with the staged saved state");
                rejected(() -> DisplayEdits.edit(level, display, json("{\"width\":4}")), "detached");
                require(before.equals(save(display)), "Edit changed an already installed display");
            }
        } finally {
            for (Entity display : staged) {
                display.discard();
            }
        }
    }

    private static Entity block(ServerLevel level, Vec3 start) {
        var spec = json("""
                {"kind":"block", "translation":[0.25,-0.5,1.5], "rotation":[90,0,90], "scale":[-2,0,1.25],
                 "rightRotationQuaternion":[0,1,0,0], "billboard":"vertical", "brightness":{"block":0,"sky":15},
                 "width":2.25, "height":3.5, "viewRange":1.75, "shadowRadius":0.5, "shadowStrength":0.75,
                 "interpolationDuration":13, "teleportDuration":59}
                """);
        spec.addProperty("block", BLOCK);
        Entity display = DisplayEdits.create(level, spec, start);
        require(display instanceof Display.BlockDisplay && display.position().equals(start)
                && DisplayEdits.isDisplay(display), "Block display type or fractional position changed");
        display.setCustomName(Component.literal("fixture-only"));
        display.addTag("display-fixture");
        var saved = save(display);
        var expected = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.WEST)
                .setValue(StairBlock.HALF, Half.TOP).setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        var state = BlockState.CODEC.parse(NbtOps.INSTANCE, saved.get("block_state")).getOrThrow();
        require(state == expected, "Expected " + expected + " in the saved display, found " + state);
        var transform = saved.getCompound("transformation");
        vector(transform, "translation", .25, -.5, 1.5);
        vector(transform, "scale", -2, 0, 1.25);
        // Rz(90) * Rx(90) maps X to Y and Y to Z; its unit quaternion has four positive halves.
        vector(transform, "left_rotation", .5, .5, .5, .5);
        vector(transform, "right_rotation", 0, 1, 0, 0);
        require(saved.getString("billboard").equals("vertical"), "Wrong billboard mode");
        var light = saved.getCompound("brightness");
        require(intOr(light, "block", -1) == 0 && intOr(light, "sky", -1) == 15, "Brightness channels changed");
        require(saved.getFloat("width") == 2.25f && saved.getFloat("height") == 3.5f
                && saved.getFloat("view_range") == 1.75f && saved.getFloat("shadow_radius") == .5f
                && saved.getFloat("shadow_strength") == .75f, "Dimensions, view range, or shadow changed");
        require(intOr(saved, "interpolation_duration", -1) == 13
                && intOr(saved, "teleport_duration", -1) == 59, "Interpolation durations changed");
        var cfg = DisplayEdits.describe(display).getAsJsonObject("config");
        require(cfg.get("block").getAsString().equals(BLOCK)
                && cfg.getAsJsonArray("rotationQuaternion").size() == 4
                && !cfg.has("rotation"), "Block description is not a precise reusable configuration");
        replay(level, start, cfg, saved, "UUID", "CustomName", "Tags");

        var identity = display.getUUID();
        DisplayEdits.edit(level, display, json("{\"rotation\":[0,180,0],\"brightness\":null}"));
        var adjusted = save(display);
        require(!adjusted.contains("brightness"), "Null did not clear brightness override");
        require(DisplayEdits.describe(display).getAsJsonObject("config").get("brightness").isJsonNull(),
                "Description cannot be used to clear brightness");
        var adjustedTransform = adjusted.getCompound("transformation");
        vector(adjustedTransform, "left_rotation", 0, 1, 0, 0);
        onlyChanged(transform, adjustedTransform, "left_rotation");
        onlyChanged(saved, adjusted, "brightness", "transformation");
        require(display.getUUID().equals(identity) && display.position().equals(start)
                && display.getTags().contains("display-fixture")
                && display.getCustomName() != null
                && display.getCustomName().getString().equals("fixture-only"), "Partial edit changed entity metadata");

        DisplayEdits.edit(level, display, json("{\"block\":\"minecraft:stone\"}"));
        var replaced = save(display);
        require(BlockState.CODEC.parse(NbtOps.INSTANCE, replaced.get("block_state")).getOrThrow() == Blocks.STONE
                .defaultBlockState(), "Block replacement did not persist: " + replaced.get("block_state"));
        onlyChanged(adjusted, replaced, "block_state");

        // A non-axis rotation must survive the legacy component codec and a width-only edit.
        DisplayEdits.edit(level, display, json("{\"rotation\":[17,29,43]}"));
        var tilted = save(display);
        vector(tilted.getCompound("transformation"), "left_rotation", .04238737, .28284593, .31649645, .90445093);
        replay(level, start, DisplayEdits.describe(display).getAsJsonObject("config"), tilted, "UUID", "CustomName",
                "Tags");
        DisplayEdits.edit(level, display, json("{\"width\":7}"));
        var resized = save(display);
        require(resized.getFloat("width") == 7, "Display width was not applied");
        onlyChanged(tilted, resized, "width");

        denyEdit(level, display, "{\"kind\":\"item\"}", "kind");
        denyEdit(level, display, "{\"text\":\"switch types\"}", "property");
        denyEdit(level, display, "{\"translation\":[0,1]}", "translation");
        denyEdit(level, display, "{\"translation\":[0,1,1e400]}", "translation");
        denyEdit(level, display, "{\"rotation\":[0,0,0],\"rotationQuaternion\":[0,0,0,1]}", "Choose");
        denyEdit(level, display, "{\"rightRotationQuaternion\":[0,0,0,0]}", "quaternion");
        denyEdit(level, display, "{\"brightness\":{\"block\":3}}", "brightness");
        denyEdit(level, display, "{\"brightness\":{\"block\":16,\"sky\":0}}", "block");
        denyEdit(level, display, "{\"teleportDuration\":60}", "teleportDuration");
        denyEdit(level, display, "{\"billboard\":\"front\"}", "billboard");
        denyEdit(level, display, "{\"width\":8,\"block\":\"minecraft:stone{items:[]}\"}", "block state");
        denyEdit(level, display, "{\"block\":\"minecraft:oak_stairs[facing=up]\"}", "block state");
        return display;
    }

    private static Entity item(ServerLevel level, Vec3 start) {
        Entity display = DisplayEdits.create(level, json("{\"kind\":\"item\",\"item\":\"minecraft:diamond\"}"), start);
        require(display instanceof Display.ItemDisplay && display.position().equals(start), "Wrong item entity");
        var saved = save(display);
        var stack = saved.getCompound("item");
        require(stack.getString("id").equals("minecraft:diamond") && intOr(stack, "count", 1) == 1
                && stack.getCompound("components").isEmpty(),
                "Item creation did not create a plain single item");
        require(saved.getString("item_display").equals("none")
                && saved.getString("billboard").equals("fixed") && !saved.contains("brightness"),
                "Item display defaults changed");
        vector(saved.getCompound("transformation"), "scale", 1, 1, 1);
        vector(saved.getCompound("transformation"), "translation", 0, 0, 0);
        var cfg = DisplayEdits.describe(display).getAsJsonObject("config");
        require(cfg.get("item").getAsString().equals("minecraft:diamond"), "Item description omitted its usable id");
        replay(level, start, cfg, saved, "UUID");
        DisplayEdits.edit(level, display, json("{\"itemDisplay\":\"gui\"}"));
        var adjusted = save(display);
        require(adjusted.getString("item_display").equals("gui"), "Item display context was not applied");
        onlyChanged(saved, adjusted, "item_display");

        DisplayEdits.edit(level, display, json("{\"item\":\"minecraft:gold_ingot\"}"));
        var replaced = save(display);
        require(replaced.getCompound("item").getString("id").equals("minecraft:gold_ingot"),
                "Item replacement did not persist");
        onlyChanged(adjusted, replaced, "item");

        var custom = new ItemStack(Items.DIAMOND, 2);
        custom.set(DataComponents.CUSTOM_NAME, Component.literal("Existing display item"));
        adjusted.put("item", ItemStack.CODEC.encodeStart(RegistryOps.create(NbtOps.INSTANCE, level.registryAccess()),
                custom).getOrThrow());
        load(display, adjusted);
        DisplayEdits.edit(level, display, json("{\"itemDisplay\":\"fixed\"}"));
        var edited = save(display);
        require(edited.getString("item_display").equals("fixed"), "Custom item context was not changed");
        onlyChanged(adjusted, edited, "item_display");
        var description = DisplayEdits.describe(display);
        require(!description.getAsJsonObject("config").has("item") && description.get("itemCount").getAsInt() == 2
                && description.get("itemHasComponents").getAsBoolean(), "Existing item data was exposed or lost");

        denyEdit(level, display, "{\"item\":\"minecraft:air\"}", "item id");
        denyEdit(level, display, "{\"item\":\"minecraft:diamond[minecraft:damage=1]\"}", "item id");
        denyEdit(level, display, "{\"count\":2}", "property");
        return display;
    }

    private static Entity text(ServerLevel level, Vec3 start) {
        rejected(() -> DisplayEdits.create(level, json("{\"kind\":\"text\"}"), start), "Missing text");
        var spec = json("""
                {"kind":"text", "lineWidth":37, "background":2164195328, "textOpacity":0, "shadow":true,
                 "seeThrough":true, "defaultBackground":false, "alignment":"right", "billboard":"center"}
                """);
        spec.addProperty("text", LITERAL);
        Entity display = DisplayEdits.create(level, spec, start);
        require(display instanceof Display.TextDisplay && display.position().equals(start), "Wrong text entity");
        var saved = save(display);
        var lookup = level.registryAccess();
        var literal = Component.Serializer.fromJson(saved.getString("text"), lookup);
        require(Component.literal(LITERAL).equals(literal), "Text was parsed, trimmed, or changed instead of literal");
        require(intOr(saved, "line_width", -1) == 37 && intOr(saved, "background", 0) == 0x80ff0000
                && intOr(saved, "text_opacity", -1) == 0 && saved.getBoolean("shadow")
                && saved.getBoolean("see_through") && intOr(saved, "default_background", 1) == 0
                && saved.getString("alignment").equals("right"), "Text style properties changed");
        var cfg = DisplayEdits.describe(display).getAsJsonObject("config");
        require(cfg.get("text").getAsString().equals(LITERAL) && cfg.get("background").getAsLong() == 2164195328L,
                "Literal or unsigned color cannot be replayed from the description");
        replay(level, start, cfg, saved, "UUID");
        denyEdit(level, display, "{\"text\":{\"text\":\"structured\"}}", "text");
        denyEdit(level, display, "{\"lineWidth\":0}", "lineWidth");
        denyEdit(level, display, "{\"textOpacity\":256}", "textOpacity");
        denyEdit(level, display, "{\"background\":4294967296}", "background");
        denyEdit(level, display, "{\"alignment\":\"justify\"}", "alignment");

        DisplayEdits.edit(level, display, json("{\"text\":\"  New title  \"}"));
        var replaced = save(display);
        var replacement = Component.Serializer.fromJson(replaced.getString("text"), lookup);
        require(Component.literal("  New title  ").equals(replacement), "Text replacement changed literal whitespace");
        onlyChanged(saved, replaced, "text");

        var rich = Component.literal("Existing ")
                .append(Component.literal("styled title").withStyle(ChatFormatting.GOLD));
        saved.putString("text", Component.Serializer.toJson(rich, lookup));
        load(display, saved);
        var richData = save(display);
        DisplayEdits.edit(level, display, json("{\"textOpacity\":255,\"defaultBackground\":true}"));
        var adjusted = save(display);
        require(intOr(adjusted, "text_opacity", 0) == -1 && adjusted.getBoolean("default_background"),
                "Opaque text or default background was not applied");
        onlyChanged(richData, adjusted, "text_opacity", "default_background");
        var description = DisplayEdits.describe(display);
        require(!description.getAsJsonObject("config").has("text")
                && description.get("textPreview").getAsString().equals("Existing styled title")
                && description.get("textNotReplayable").getAsBoolean(),
                "Rich text description silently flattened text");
        unchanged(level, display, () -> DisplayEdits.edit(level, display, description.getAsJsonObject("config")));

        Entity empty = DisplayEdits.create(level, json("{\"kind\":\"text\",\"text\":\"\"}"), start);
        try {
            var defaults = save(empty);
            require(intOr(defaults, "line_width", -1) == 200 && intOr(defaults, "background", -1) == 0x40000000
                    && intOr(defaults, "text_opacity", 0) == -1
                    && defaults.getString("alignment").equals("center"), "New text display defaults changed");
        } finally {
            empty.discard();
        }
        Entity other = EntityType.ARMOR_STAND.create(level);
        require(other != null, "Could not create a non-display fixture");
        try {
            require(!DisplayEdits.isDisplay(other), "Non-display entity classified as a display");
            rejected(() -> DisplayEdits.edit(level, other, new JsonObject()), "display");
            rejected(() -> DisplayEdits.describe(other), "display");
        } finally {
            other.discard();
        }
        return display;
    }

    private static void replay(ServerLevel level, Vec3 start, JsonObject cfg, CompoundTag saved, String... ignored) {
        Entity recreated = DisplayEdits.create(level, cfg, start);
        try {
            onlyChanged(saved, save(recreated), ignored);
        } finally {
            recreated.discard();
        }
    }

    private static CompoundTag save(Entity display) {
        return display.saveWithoutId(new CompoundTag());
    }

    private static void load(Entity display, CompoundTag saved) {
        display.load(saved);
        require(saved.equals(save(display)), "Fixture failed to load");
    }

    private static int intOr(CompoundTag tag, String key, int fallback) {
        return tag.contains(key, Tag.TAG_ANY_NUMERIC) ? tag.getInt(key) : fallback;
    }

    private static void vector(CompoundTag tag, String key, double... expected) {
        var found = tag.getList(key, Tag.TAG_FLOAT);
        require(found.size() == expected.length, "Invalid vector arity for " + key);
        for (int i = 0; i < expected.length; i++) {
            float value = found.getFloat(i);
            require(Math.abs(value - expected[i]) < 1e-6, "Wrong " + key + "[" + i + "]: " + value);
        }
    }

    private static void onlyChanged(CompoundTag before, CompoundTag after, String... fields) {
        var expected = before.copy();
        var actual = after.copy();
        for (String field : fields) {
            expected.remove(field);
            actual.remove(field);
        }
        require(actual.equals(expected), "A partial edit changed an unrelated saved property");
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private static void denyEdit(ServerLevel level, Entity display, String input, String reason) {
        unchanged(level, display, () -> rejected(() -> DisplayEdits.edit(level, display, json(input)), reason));
    }

    private static void unchanged(ServerLevel level, Entity display, Runnable operation) {
        var previous = save(display);
        operation.run();
        require(previous.equals(save(display)), "Rejected or identical edit changed the existing display");
    }

    private static void rejected(Runnable operation, String reason) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains(reason), "Wrong rejection: " + expected.getMessage());
            return;
        }
        throw new AssertionError("Expected rejection: " + reason);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
