package me.bluefunny.atelier.server;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

/** Isolated, live-world entity transaction acceptance cases. */
public final class EntityTransactionChecks {
    private static final Consumer<Entity> ALLOW = entity -> {
    };

    private EntityTransactionChecks() {
    }

    public static void run(ServerLevel level, BlockPos base) {
        var origin = Vec3.atBottomCenterOf(base).add(0, 2, 0);
        copyMoveAndConflicts(level, origin);
        orderedGroup(level, origin);
    }

    private static void copyMoveAndConflicts(ServerLevel level, Vec3 origin) {
        var pig = (net.minecraft.world.entity.Mob) EntityImage.minecraftType("pig").create(level,
                EntitySpawnReason.COMMAND);
        require(pig != null, "Pig fixture could not be constructed");
        pig.setPos(origin.x, origin.y, origin.z);
        pig.setCustomName(Component.literal("Atelier entity fixture"));
        pig.setNoAi(true);
        pig.setNoGravity(true);
        pig.addTag("atelier_fixture");
        var id = pig.getUUID();
        var copiedId = UUID.randomUUID();
        var rejectedId = UUID.randomUUID();
        var copyPosition = origin.add(3, 0, 0);
        var movedPosition = origin.add(0, 1, 2);
        try {
            spawn(level, pig);
            setCooldown(level, pig, 12);
            var source = EntityImage.capture(pig);
            source.data().remove("Pos");
            require(source.position().equals(origin), "A caller mutated a frozen source snapshot");
            var copy = at(level, source.identify(copiedId), copyPosition);
            var move = at(level, source, movedPosition);
            var before = new LinkedHashMap<UUID, EntityImage>();
            before.put(id, source);
            var copyPlan = new EntityChanges(before, ordered(source, copy));
            before.clear();
            var combined = new EntityChanges(ordered(source), ordered(move, copy));
            denied(() -> combined.apply(level, ALLOW, entity -> {
                if (entity.getUUID().equals(copiedId)) {
                    throw new IllegalStateException("Fixture destination denied");
                }
            }));
            require(level.getEntity(id) == pig && pig.position().equals(origin) && level.getEntity(copiedId) == null,
                    "Destination denial committed part of the transaction");
            copyPlan.validate(level, ALLOW, entity -> {
                require(entity.getUUID().equals(copiedId), "A read-only source required write permission");
            });
            require(level.getEntity(copiedId) == null, "Validation spawned a detached copy");
            denied(() -> copyPlan.apply(level, entity -> {
                throw new IllegalStateException("Fixture source denied");
            }, ALLOW));
            require(level.getEntity(copiedId) == null, "Read denial spawned a copy");

            var rejected = at(level, source.identify(rejectedId), origin.add(4, 0, 0));
            var failInsertion = new EntityChanges(ordered(source), ordered(move, copy, rejected));
            denied(() -> failInsertion.apply(level, ALLOW, candidate -> {
                if (candidate.getUUID().equals(rejectedId)) {
                    // A removed candidate is refused by the native insertion path, after the first insertion.
                    candidate.discard();
                }
            }));
            require(level.getEntity(copiedId) == null && level.getEntity(rejectedId) == null
                    && level.getEntity(id) == pig && pig.position().equals(origin),
                    "A failed insertion left the first insertion or a moved source behind");

            var undoCopy = copyPlan.apply(level, ALLOW, ALLOW);
            Entity copied = level.getEntity(copiedId);
            require(copied != null && copied != pig && copied.getType() == EntityImage.minecraftType("pig"),
                    "Copy did not create a new pig with the approved UUID");
            require(copied.getUUID().equals(copiedId) && copied.position().equals(copyPosition)
                    && copied.getName().getString().equals("Atelier entity fixture")
                    && hasTag(copied, "atelier_fixture") && pig.position().equals(origin),
                    "Copy lost identity or persistent data, or moved the source");
            undoCopy.apply(level, ALLOW, ALLOW);
            require(level.getEntity(copiedId) == null && level.getEntity(id) == pig,
                    "Copy inverse did not delete just the copy");

            var movePlan = new EntityChanges(ordered(source), ordered(move));
            pig.addTag("atelier_other_edit");
            denied(() -> movePlan.apply(level, ALLOW, ALLOW));
            require(pig.position().equals(origin) && hasTag(pig, "atelier_other_edit"),
                    "A conflicting edit was overwritten");
            pig.removeTag("atelier_other_edit");
            setCooldown(level, pig, 9);
            var undoMove = movePlan.apply(level, ALLOW, ALLOW);
            require(level.getEntity(id) == pig && pig.position().equals(movedPosition)
                    && pig.getName().getString().equals("Atelier entity fixture")
                    && EntityImage.capture(pig).data().getIntOr("PortalCooldown", -1) == 9,
                    "Move replaced the entity, changed its data, or rewound an elapsed portal timer");
            undoMove.apply(level, ALLOW, ALLOW);
            require(level.getEntity(id) == pig && pig.position().equals(origin)
                    && hasTag(pig, "atelier_fixture")
                    && EntityImage.capture(pig).data().getIntOr("PortalCooldown", -1) == 9,
                    "Move inverse did not preserve identity, source data and the current timer");
        } finally {
            discard(level, rejectedId, copiedId, id);
        }
    }

    private static boolean hasTag(Entity entity, String tag) {
        return EntityImage.capture(entity).data().getListOrEmpty("Tags")
                .contains(net.minecraft.nbt.StringTag.valueOf(tag));
    }

    private static void orderedGroup(ServerLevel level, Vec3 at) {
        var root = DisplayEdits.create(level, display("block", "minecraft:stone", 0, 0, 0), at);
        var text = DisplayEdits.create(level, display("text", "Balcony", 1.25, 0, 0), at);
        var item = DisplayEdits.create(level, display("item", "minecraft:stick", 0, 0, 2.5), at);
        var seed = root.getUUID();
        var rootId = fixtureId(seed, 0);
        var textId = fixtureId(seed, 3);
        var itemId = fixtureId(seed, 2);
        var copyRootId = fixtureId(seed, 1);
        var copyTextId = fixtureId(seed, 5);
        var copyItemId = fixtureId(seed, 4);
        EntityImage.capture(root).identify(rootId).load(root);
        EntityImage.capture(text).identify(textId).load(text);
        EntityImage.capture(item).identify(itemId).load(item);
        try {
            spawn(level, root);
            spawn(level, text);
            spawn(level, item);
            var r = EntityImage.capture(root);
            var t = EntityImage.capture(text);
            var i = EntityImage.capture(item);
            var all = ordered(r, t, i);
            var cycle = new EntityChanges(all, ordered(r.riding(textId), t.riding(rootId), i));
            denied(() -> cycle.apply(level, ALLOW, ALLOW));
            require(root.getPassengers().isEmpty() && text.getVehicle() == null, "A cycle changed a group");

            var badAnchor = at(level, t, at.add(1, 0, 0)).riding(rootId);
            var unstable = new EntityChanges(all, ordered(r, badAnchor, i));
            denied(() -> unstable.apply(level, ALLOW, ALLOW));
            require(root.getPassengers().isEmpty() && text.position().equals(at), "An unstable anchor was applied");

            var grouped = new EntityChanges(all, ordered(r, t.riding(rootId), i.riding(rootId)));
            grouped.apply(level, ALLOW, ALLOW);
            require(root.getPassengers().equals(List.of(text, item)), "Grouping lost ordered sibling relations");
            var partial = new EntityChanges(ordered(r, t.riding(rootId)), Map.of());
            denied(() -> partial.apply(level, ALLOW, ALLOW));
            require(root.getPassengers().equals(List.of(text, item)) && level.getEntity(itemId) == item,
                    "An unselected passenger allowed a partial delete");

            var frozenGroup = ordered(EntityImage.capture(root), EntityImage.capture(text), EntityImage.capture(item));
            var copyAnchor = at.add(3, 0, 1);
            var copyRoot = at(level, frozenGroup.get(rootId).identify(copyRootId), copyAnchor);
            var copyText = at(level, frozenGroup.get(textId).identify(copyTextId), copyAnchor).riding(copyRootId);
            var copyItem = at(level, frozenGroup.get(itemId).identify(copyItemId), copyAnchor).riding(copyRootId);
            var plusCopy = new LinkedHashMap<>(frozenGroup);
            plusCopy.putAll(ordered(copyRoot, copyText, copyItem));
            var undoCopy = persistedInverse(new EntityChanges(frozenGroup, plusCopy).apply(level, ALLOW, ALLOW));
            var copiedRoot = level.getEntity(copyRootId);
            var copiedText = level.getEntity(copyTextId);
            var copiedItem = level.getEntity(copyItemId);
            require(copiedRoot != null && copiedText != null && copiedItem != null
                    && copiedRoot.getPassengers().equals(List.of(copiedText, copiedItem))
                    && copiedRoot.position().equals(copyAnchor) && copiedText.position().equals(copyAnchor)
                    && copiedItem.position().equals(copyAnchor) && root.getPassengers().equals(List.of(text, item)),
                    "Copy did not preserve the separate source and destination passenger graphs");

            var swappedCopy = new LinkedHashMap<>(frozenGroup);
            swappedCopy.putAll(ordered(copyRoot, copyItem, copyText));
            var restoreOrder = new EntityChanges(plusCopy, swappedCopy).apply(level, ALLOW, ALLOW);
            denied(() -> undoCopy.apply(level, ALLOW, ALLOW));
            require(level.getEntity(copyRootId) == copiedRoot && level.getEntity(copyTextId) == copiedText
                    && level.getEntity(copyItemId) == copiedItem
                    && copiedRoot.getPassengers().equals(List.of(copiedItem, copiedText))
                    && root.getPassengers().equals(List.of(text, item)),
                    "Reloaded inverse failed to reject changed sibling order without modifying either group");
            restoreOrder.apply(level, ALLOW, ALLOW);
            undoCopy.apply(level, ALLOW, ALLOW);
            require(level.getEntity(copyRootId) == null && level.getEntity(copyTextId) == null
                    && level.getEntity(copyItemId) == null && root.getPassengers().equals(List.of(text, item)),
                    "Reloaded group copy inverse touched the source or left copied members behind");

            var delete = new EntityChanges(frozenGroup, Map.of());
            var inverse = persistedInverse(delete.apply(level, ALLOW, ALLOW));
            require(level.getEntity(rootId) == null && level.getEntity(textId) == null
                    && level.getEntity(itemId) == null,
                    "Deleting a closed group left entities registered");
            inverse.apply(level, ALLOW, ALLOW);
            var restored = level.getEntity(rootId);
            var restoredText = level.getEntity(textId);
            var restoredItem = level.getEntity(itemId);
            require(restored != null && restoredText != null && restoredItem != null
                    && restored.getPassengers().equals(List.of(restoredText, restoredItem)),
                    "Reloaded delete inverse did not restore exact UUIDs and sibling order");
            require(config(restored).get("block").getAsString().equals("minecraft:stone")
                    && config(restoredText).get("text").getAsString().equals("Balcony")
                    && config(restoredItem).get("item").getAsString().equals("minecraft:stick")
                    && translation(restoredText, 0) == 1.25 && translation(restoredItem, 2) == 2.5,
                    "Group restoration lost payloads or transforms");
        } finally {
            discard(level, copyTextId, copyItemId, copyRootId, textId, itemId, rootId);
        }
    }

    private static UUID fixtureId(UUID seed, int hash) {
        // Keep the fixture unique, with sibling hash buckets opposite to their mount order.
        return new UUID(seed.getMostSignificantBits(),
                seed.getLeastSignificantBits() ^ Integer.toUnsignedLong(seed.hashCode() ^ hash));
    }

    private static EntityChanges persistedInverse(EntityChanges inverse) {
        var history = EntityLedger.transientHistory();
        var action = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        history.record(action, inverse, conversation);
        return EntityLedgerChecks.reload(UUID.randomUUID(), history).lookup(action, conversation);
    }

    /** The harness invokes the returned check on the server thread after a real entity tick. */
    public static Runnable beginTickCheck(ServerLevel level, BlockPos base) {
        var anchor = Vec3.atBottomCenterOf(base).add(0, 2, 0);
        var originalLabel = anchor.add(2, 0, 0);
        var root = DisplayEdits.create(level, display("block", "minecraft:stone", 0, 0, 0), anchor);
        var label = DisplayEdits.create(level, display("text", "Screen", .25, 0, 0), originalLabel);
        // At yaw 180, local +X points west: the two-block shift east subtracts 2 from local X.
        label.setYRot(180);
        var rootId = root.getUUID();
        var labelId = label.getUUID();
        try {
            spawn(level, root);
            spawn(level, label);
            var args = new JsonObject();
            args.addProperty("op", "group");
            args.addProperty("root", rootId.toString());
            var inverse = EntityPlanner.plan(level, args, null, List.of(root, label)).apply(level, ALLOW, ALLOW);
            int startingTicks = label.tickCount;
            return () -> {
                try {
                    require(label.tickCount > startingTicks, "The display did not receive a real world tick");
                    require(label.getVehicle() == root && label.position().equals(anchor)
                            && translation(label, 0) == -1.75
                            && config(label).get("text").getAsString().equals("Screen"),
                            "The vanilla riding tick shifted the grouped display or lost its visible offset");
                    inverse.apply(level, ALLOW, ALLOW);
                    require(level.getEntity(labelId) == label && label.getVehicle() == null
                            && root.getPassengers().isEmpty() && label.position().equals(originalLabel)
                            && translation(label, 0) == .25,
                            "Post-tick inverse did not recover the separate anchor and visual translation");
                } finally {
                    discard(level, labelId, rootId);
                }
            };
        } catch (RuntimeException | Error failure) {
            discard(level, labelId, rootId);
            throw failure;
        }
    }

    private static void setCooldown(ServerLevel level, Entity entity, int cooldown) {
        var tag = EntityImage.capture(entity).data();
        tag.putInt("PortalCooldown", cooldown);
        var problems = new ProblemReporter.Collector();
        entity.load(TagValueInput.create(problems, level.registryAccess(), tag));
        require(problems.isEmpty(), "Fixture could not set portal cooldown");
    }

    private static EntityImage at(ServerLevel level, EntityImage source, Vec3 position) {
        var detached = source.detached(level);
        detached.setPos(position.x, position.y, position.z);
        return EntityImage.capture(detached);
    }

    private static Map<UUID, EntityImage> ordered(EntityImage... images) {
        var result = new LinkedHashMap<UUID, EntityImage>();
        for (var image : images) {
            result.put(image.id(), image);
        }
        return result;
    }

    private static JsonObject display(String kind, String payload, double x, double y, double z) {
        var config = new JsonObject();
        config.addProperty("kind", kind);
        config.addProperty(kind, payload);
        config.add("translation", vector(x, y, z));
        return config;
    }

    private static JsonArray vector(double x, double y, double z) {
        var result = new JsonArray();
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private static JsonObject config(Entity entity) {
        return DisplayEdits.describe(entity).getAsJsonObject("config");
    }

    private static double translation(Entity entity, int axis) {
        return config(entity).getAsJsonArray("translation").get(axis).getAsDouble();
    }

    private static void spawn(ServerLevel level, Entity entity) {
        require(level.addFreshEntity(entity) && level.getEntity(entity.getUUID()) == entity,
                "Fixture entity was not registered in the world");
    }

    private static void discard(ServerLevel level, UUID... ids) {
        for (var id : ids) {
            var entity = level.getEntity(id);
            if (entity != null) {
                entity.discard();
            }
        }
    }

    private static void denied(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            require(expected.getSuppressed().length == 0, "Transaction rollback failed");
            return;
        }
        throw new AssertionError("Expected entity transaction to be rejected");
    }

    private static void require(boolean condition, String failure) {
        if (!condition) {
            throw new AssertionError(failure);
        }
    }
}
