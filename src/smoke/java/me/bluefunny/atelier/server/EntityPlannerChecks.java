package me.bluefunny.atelier.server;

import java.util.Collections;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

final class EntityPlannerChecks {
    private EntityPlannerChecks() {
    }

    static void run(ServerLevel level, BlockPos base) {
        var area = BlockBox.of(base, base.offset(6, 6, 6));
        ordinary(level, base, area);
        hanging(level, base, area);
        displays(level, base, area);
        itemDisplay(level, base, area);
    }

    private static void ordinary(ServerLevel level, BlockPos base, BlockBox area) {
        var source = (net.minecraft.world.entity.LivingEntity) EntityImage.minecraftType("armor_stand").create(level,
                EntitySpawnReason.COMMAND);
        require(source != null, "Could not create armor stand fixture");
        var original = point(base, 2.25, 1.25, 1.75);
        source.setPos(original);
        source.setYRot(30);
        source.setXRot(20);
        source.setDeltaMovement(.125, .25, -.5);
        try {
            require(level.addFreshEntity(source), "Could not add armor stand fixture");
            var args = json("{op:'copy',mirror:'x',rotate:90,offset:[null,2,null],yawOffset:15,pitch:-35}");
            var target = point(base, 5.5, 0, 4.5);
            var destination = new JsonArray();
            destination.add(target.x);
            destination.add(JsonNull.INSTANCE);
            destination.add(target.z);
            args.add("destination", destination);
            var copy = EntityPlanner.plan(level, args, area, List.of(source));
            var id = source.getUUID();
            require(copy.before().size() == 1 && copy.after().size() == 2
                    && copy.before().get(id).equals(copy.after().get(id)), "Copy did not retain its read dependency");
            var added = copy.after().values().stream().filter(image -> !image.id().equals(id))
                    .findFirst().orElseThrow();
            require(level.getEntity(added.id()) == null, "Planning a copy inserted a live entity");
            var detached = added.detached(level);
            // From the bottom-center pivot: (1.75, 1.25, 1.25) -> (-1.25, 1.25, -1.75).
            at(detached.position(), point(base, 4.25, 3.25, 2.75), "Mixed axis copy position");
            at(detached.getDeltaMovement(), new Vec3(.5, .25, -.125), "Mirrored and rotated motion");
            require(detached.getYRot() == 75 && detached.getXRot() == -35, "Incorrect copy yaw/pitch order");
            require(detached.getUUID().equals(added.id()) && added.vehicle() == null, "Incorrect copy identity");

            var move = EntityPlanner.plan(level,
                    json("{op:'move',offset:[1,0.5,-1],yaw:-120,pitchOffset:5}"), area, List.of(source));
            require(move.before().size() == 1 && move.after().size() == 1, "Move must retain a single identity");
            var moved = move.after().get(id).detached(level);
            at(moved.position(), point(base, 3.25, 1.75, .75), "Relative move position");
            require(moved.getYRot() == -120 && moved.getXRot() == 25, "Incorrect absolute yaw or relative pitch");
            at(source.position(), original, "Live armor stand position after planning");
            require(source.getYRot() == 30 && source.getXRot() == 20, "Planning changed the source heading");
            var observed = EntityPlanner.describe(source);
            require(observed.get("id").getAsString().equals(id.toString())
                    && observed.get("type").getAsString().equals("minecraft:armor_stand")
                    && !observed.has("data") && !observed.has("nbt"), "Unsafe or incorrect ordinary description");

            var conflicting = args.deepCopy();
            conflicting.add("offset", json("{v:[0,2,null]}").get("v"));
            denied("on each axis", () -> EntityPlanner.plan(level, conflicting, area, List.of(source)));
            denied("relative angle", () -> EntityPlanner.plan(level, json("{op:'move',pitch:1,pitchOffset:0}"),
                    area, List.of(source)));
            denied("Resulting pitch", () -> EntityPlanner.plan(level, json("{op:'move',pitchOffset:80}"),
                    area, List.of(source)));
            denied("Unsupported entity argument", () -> EntityPlanner.plan(level, json("{op:'move',nbt:{}}"),
                    area, List.of(source)));
            denied("only accepts display",
                    () -> EntityPlanner.plan(level, json("{op:'delete'}"), area, List.of(source)));
            denied("Duplicate", () -> EntityPlanner.plan(level, json("{op:'move'}"), area, List.of(source, source)));
            denied("1 to 128", () -> EntityPlanner.plan(level, json("{op:'move'}"), area, List.of()));
            denied("1 to 128", () -> EntityPlanner.plan(level, json("{op:'move'}"), area,
                    Collections.nCopies(129, source)));
            source.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
            require(!EntityPlanner.eligible(source), "Equipped armor stand was selectable");
            denied("unsupported", () -> EntityPlanner.plan(level, json("{op:'copy'}"), area, List.of(source)));
        } finally {
            source.discard();
        }
    }

    private static void hanging(ServerLevel level, BlockPos base, BlockBox area) {
        var source = new ItemFrame(level, base.offset(2, 2, 2), Direction.NORTH);
        try {
            require(level.addFreshEntity(source), "Could not add frame fixture");
            var move = EntityPlanner.plan(level, json("{op:'move',offset:[2,0,2],mirror:'z',rotate:90}"),
                    area, List.of(source));
            var frame = (ItemFrame) move.after().get(source.getUUID()).detached(level);
            // Anchor center (2.5,2.5,2.5) ends at (4.5,2.5,4.5); north -> south -> west.
            require(frame.getPos().equals(base.offset(4, 2, 4)) && frame.getDirection() == Direction.WEST,
                    "Hanging attachment block or facing not transformed");
            require(source.getPos().equals(base.offset(2, 2, 2)) && source.getDirection() == Direction.NORTH,
                    "Planning moved or turned the live hanging fixture");
            var ceiling = EntityPlanner.plan(level, json("{op:'move',yaw:0,pitch:90}"), area, List.of(source));
            var downward = (ItemFrame) ceiling.after().get(source.getUUID()).detached(level);
            require(downward.getPos().equals(base.offset(2, 2, 2)) && downward.getDirection() == Direction.DOWN,
                    "Did not preserve the attachment when turning a frame to its downward face");
            denied("attachment block grid", () -> EntityPlanner.plan(level, json("{op:'move',offset:[0.5,0,0]}"),
                    area, List.of(source)));
            denied("cardinal", () -> EntityPlanner.plan(level, json("{op:'move',yaw:45}"), area, List.of(source)));
            source.setItem(new ItemStack(Items.DIAMOND));
            require(!EntityPlanner.eligible(source), "An item frame carrying an item was selectable");
            denied("unsupported", () -> EntityPlanner.plan(level, json("{op:'copy'}"), area, List.of(source)));
        } finally {
            source.discard();
        }
    }

    private static void displays(ServerLevel level, BlockPos base, BlockBox area) {
        var rootAt = point(base, 1, 1, 1);
        var childAt = point(base, 3, 2, 2);
        var create = json("{op:'create',config:{kind:'block',block:'minecraft:stone'}}");
        create.add("at", vector(rootAt));
        var created = EntityPlanner.plan(level, create, null, List.of());
        require(created.before().isEmpty() && created.after().size() == 1, "Create must have one after image only");
        var proposed = created.after().values().iterator().next();
        require(level.getEntity(proposed.id()) == null, "Planning a display creation spawned it");
        at(proposed.position(), rootAt, "Created display anchor");
        require(proposed.type().equals("minecraft:block_display"), "Wrong created display type");

        var root = DisplayEdits.create(level, json("{kind:'block',block:'minecraft:stone'}"), rootAt);
        var child = DisplayEdits.create(level, json("{kind:'text',text:'Cinema',translation:[0.25,0.5,0.75]}"),
                childAt);
        child.setYRot(90);
        try {
            require(level.addFreshEntity(root) && level.addFreshEntity(child), "Could not add display fixtures");
            displayPlans(level, base, area, root, child, rootAt, childAt);
        } finally {
            child.discard();
            root.discard();
        }
    }

    private static void displayPlans(ServerLevel level, BlockPos base, BlockBox area, Entity root, Entity child,
            Vec3 rootAt, Vec3 childAt) {
        var groupArgs = json("{op:'group'}");
        var rootId = root.getUUID();
        var childId = child.getUUID();
        groupArgs.addProperty("root", rootId.toString());
        var group = EntityPlanner.plan(level, groupArgs, area, List.of(child, root));
        require(group.before().size() == 2 && group.after().size() == 2
                && group.before().get(rootId).equals(group.after().get(rootId)), "Group did not retain its root");
        var grouped = group.after().get(childId);
        require(rootId.equals(grouped.vehicle()) && group.before().get(childId).vehicle() == null,
                "Incorrect planned group edge");
        at(grouped.position(), rootAt, "Grouped child entity anchor");
        // Fixed yaw 90 points local +Z west, so world shift (2,1,1) is local (1,1,-2).
        at(translation(grouped.detached(level)), new Vec3(1.25, 1.5, -1.25), "Grouped child visual anchor");
        at(child.position(), childAt, "Live child after group plan");
        require(child.getVehicle() == null, "Planning a group mounted the live child");

        configureFixture(level, child, "{billboard:'center'}");
        denied("camera-facing", () -> EntityPlanner.plan(level, groupArgs, area, List.of(child, root)));
        configureFixture(level, child, "{billboard:'fixed',rotationQuaternion:[0,0.70710678,0,0.70710678]}");
        var reflected = EntityPlanner.plan(level, json("{op:'move',mirror:'x',rotate:90,offset:[3,0,3]}"),
                area, List.of(child)).after().get(childId).detached(level);
        at(reflected.position(), point(base, 2, 2, 1), "Reflected display anchor");
        at(translation(reflected), new Vec3(-.25, .5, .75), "Reflected local translation");
        var reflection = EntityPlanner.describe(reflected).getAsJsonObject("config");
        at(xyz(reflection.getAsJsonArray("scale")), new Vec3(-1, 1, 1), "Reflected local scale");
        require(Math.abs(reflection.getAsJsonArray("rotationQuaternion").get(1).getAsDouble() + Math.sqrt(.5)) < 1e-5,
                "Reflected left rotation lost the original axis convention");

        var edit = EntityPlanner.plan(level, json("{op:'edit',config:{text:'Exit'}}"), area, List.of(child));
        require(text(edit.after().get(childId).detached(level)).equals("Exit") && text(child).equals("Cinema"),
                "Text edit was not frozen or dropped the display payload");
        configureFixture(level, child, "{translation:[1.25,1.5,-1.25]}");
        child.setPos(rootAt);
        require(child.startRiding(root, true, false), "Could not establish the existing display edge fixture");
        denied("graph", () -> EntityPlanner.plan(level, json("{op:'delete'}"), area, List.of(root)));
        var wrongRoot = groupArgs.deepCopy();
        wrongRoot.addProperty("root", childId.toString());
        denied("top-level", () -> EntityPlanner.plan(level, wrongRoot, area, List.of(root, child)));

        var copy = EntityPlanner.plan(level, json("{op:'copy',rotate:90,offset:[2,0,2]}"), area, List.of(child, root));
        require(copy.before().size() == 2 && copy.after().size() == 4
                && copy.before().get(rootId).equals(copy.after().get(rootId))
                && copy.before().get(childId).equals(copy.after().get(childId)),
                "Grouped copy mutated its source graph");
        var copiedChild = copy.after().values().stream().filter(image -> !copy.before().containsKey(image.id())
                && image.type().equals("minecraft:text_display")).findFirst().orElseThrow();
        var copiedRoot = copy.after().get(copiedChild.vehicle());
        require(copiedRoot != null && !copy.before().containsKey(copiedRoot.id()) && copiedRoot.vehicle() == null,
                "Copied child is not mounted to its copied root");
        at(copiedRoot.position(), point(base, 2, 1, 3), "Copied group anchor");
        at(copiedChild.position(), copiedRoot.position(), "Copied child entity anchor");
        at(translation(copiedChild.detached(level)), new Vec3(1.25, 1.5, -1.25), "Copied local visual offset");
        require(level.getEntity(copiedChild.id()) == null && child.getVehicle() == root,
                "Planning a group copy wrote to the world");

        var ungroupArgs = groupArgs.deepCopy();
        ungroupArgs.addProperty("op", "ungroup");
        var ungroup = EntityPlanner.plan(level, ungroupArgs, area, List.of(child, root));
        require(ungroup.after().get(childId).vehicle() == null && child.getVehicle() == root,
                "Ungroup did not freeze only the new passenger edge");
        at(ungroup.after().get(childId).position(), rootAt, "Ungrouped child entity anchor");
        at(translation(ungroup.after().get(childId).detached(level)), new Vec3(1.25, 1.5, -1.25),
                "Ungrouped child visual anchor");
        var delete = EntityPlanner.plan(level, json("{op:'delete'}"), area, List.of(child, root));
        require(delete.before().size() == 2 && delete.after().isEmpty() && !root.isRemoved() && !child.isRemoved(),
                "Display deletion was incomplete or already executed");
    }

    private static void itemDisplay(ServerLevel level, BlockPos base, BlockBox area) {
        var source = DisplayEdits.create(level, json("{kind:'item',item:'minecraft:torch',itemDisplay:'fixed'}"),
                point(base, 2, 1, 2));
        try {
            require(level.addFreshEntity(source), "Could not add item display fixture");
            var args = json("{op:'copy',offset:[0,1,0]}");
            var copy = EntityPlanner.plan(level, args, area, List.of(source));
            var added = copy.after().values().stream().filter(image -> !copy.before().containsKey(image.id()))
                    .findFirst().orElseThrow();
            at(added.position(), point(base, 2, 2, 2), "Copied item display anchor");
            var description = EntityPlanner.describe(added.detached(level)).getAsJsonObject("config");
            require(description.get("item").getAsString().equals("minecraft:torch")
                    && description.get("itemDisplay").getAsString().equals("fixed"),
                    "Plain item display copy changed the item or its render context");

            var image = EntityImage.capture(source);
            var tag = image.data();
            var stack = tag.getCompoundOrEmpty("item");
            stack.putInt("count", 2);
            tag.put("item", stack);
            new EntityImage(image.id(), image.type(), tag, null).load(source);
            denied("stack contents", () -> EntityPlanner.plan(level, args, area, List.of(source)));
        } finally {
            source.discard();
        }
    }

    private static void configureFixture(ServerLevel level, Entity live, String config) {
        var detached = EntityImage.capture(live).detached(level);
        DisplayEdits.edit(level, detached, json(config));
        EntityImage.capture(detached).load(live);
    }

    private static String text(Entity display) {
        return EntityPlanner.describe(display).getAsJsonObject("config").get("text").getAsString();
    }

    private static Vec3 translation(Entity display) {
        return xyz(EntityPlanner.describe(display).getAsJsonObject("config").getAsJsonArray("translation"));
    }

    private static Vec3 xyz(JsonArray value) {
        return new Vec3(value.get(0).getAsDouble(), value.get(1).getAsDouble(), value.get(2).getAsDouble());
    }

    private static JsonArray vector(Vec3 value) {
        var result = new JsonArray();
        result.add(value.x);
        result.add(value.y);
        result.add(value.z);
        return result;
    }

    private static Vec3 point(BlockPos base, double x, double y, double z) {
        return new Vec3(base.getX() + x, base.getY() + y, base.getZ() + z);
    }

    private static JsonObject json(String data) {
        return JsonParser.parseString(data).getAsJsonObject();
    }

    private static void at(Vec3 value, Vec3 expected, String label) {
        require(value.distanceToSqr(expected) < 1e-10, label + ": expected " + expected + ", got " + value);
    }

    private static void denied(String reason, Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException failure) {
            require(failure.getMessage().contains(reason), "Expected rejection for " + reason + ": " + failure);
            return;
        }
        throw new AssertionError("Expected rejection for " + reason);
    }

    private static void require(boolean predicate, String message) {
        if (!predicate) {
            throw new AssertionError(message);
        }
    }
}
