package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.server.CinemaEntityAccess;

/** Dedicated peer oracle: reads spawned entities, not the builder's preview, receipt or planner. */
final class CinemaEntityWorld {
    private static final Vec3 A = Vec3.atLowerCornerOf(CinemaSite.at(22, 4, 20)).add(.5, 0, .5);
    private static final Vec3 B = A.add(4, 0, 0);
    private static final Vec3 C = B.add(0, 0, 3);
    private static final Vec3 D = Vec3.atLowerCornerOf(CinemaSite.at(24, 8, 22)).add(.5, 0, .5);
    private static final AABB SITE = CinemaSite.BOUNDS.aabb();
    private static final EquipmentSlot[] EQUIPMENT = EquipmentSlot.values();
    private static final Step[] STEPS = Step.values();

    private static final EntityType<?> ARMOR_STAND = BuiltInRegistries.ENTITY_TYPE
            .getValue(Identifier.withDefaultNamespace("armor_stand"));
    private static final EntityType<?> TEXT_DISPLAY = BuiltInRegistries.ENTITY_TYPE
            .getValue(Identifier.withDefaultNamespace("text_display"));

    private enum State {
        ORIGINAL(null, null, false),
        COPIED(B, null, false),
        MOVED(C, null, false),
        CREATED(C, "Cinema 01", false),
        EDITED(C, "Screen 01", true);

        final Vec3 copyAt;
        final String text;
        final boolean shadow;

        State(Vec3 copyAt, String text, boolean shadow) {
            this.copyAt = copyAt;
            this.text = text;
            this.shadow = shadow;
        }
    }

    private enum Step {
        DENY(State.ORIGINAL),
        COPY(State.COPIED),
        MOVE(State.MOVED),
        CREATE(State.CREATED),
        EDIT(State.EDITED),
        UNEDIT(State.CREATED),
        UNCREATE(State.MOVED),
        UNMOVE(State.COPIED),
        UNCOPY(State.ORIGINAL);

        final State after;
        final String pending;
        final String answer;
        final String done;
        final String verified;

        Step(State after) {
            this.after = after;
            String marker = "entity-" + name().toLowerCase(Locale.ROOT);
            pending = marker + "-pending";
            answer = marker + "-answer";
            done = marker + "-done";
            verified = marker + "-verified";
        }
    }

    private record Images(CompoundTag original, CompoundTag copy, CompoundTag display) {
    }

    private final Entity original;
    private UUID copyId;
    private UUID displayId;
    private Images previous;
    private int index;
    private boolean waitingForDone;

    static boolean ready(ServerLevel level) {
        // After a teleport the blocks can load before the server starts tracking entities here.
        return level.isPositionEntityTicking(BlockPos.containing(A));
    }

    CinemaEntityWorld(ServerLevel level) {
        require(fixtures(level).isEmpty(), "Atelier cinema entity site was not empty before seeding");
        original = ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
        require(original != null, "Atelier cinema could not create the original armor stand");
        original.setPos(A);
        original.setYRot(0);
        original.setXRot(0);
        original.setNoGravity(true);
        require(level.addFreshEntity(original), "Atelier cinema could not insert the original armor stand");
        verify(level, State.ORIGINAL, "entity-initial");
    }

    boolean tick(ServerLevel level, ServerPlayer observer) {
        if (previous == null) {
            // Record the full live baseline only after spawn-time state has settled, before the
            // builder can send any request. Never ignore fields when comparing pending data.
            if (original.tickCount >= 2) {
                previous = verify(level, State.ORIGINAL, "entity-ready");
                CinemaSite.signal(BUILDER, "site");
            }
            return false;
        }
        var step = STEPS[index];
        if (!waitingForDone) {
            if (!CinemaSite.reached(BUILDER, step.pending)) {
                return false;
            }
            require(!CinemaSite.reached(BUILDER, step.done), "Atelier cinema answered before " + step.answer);
            var expected = index == 0 ? State.ORIGINAL : STEPS[index - 1].after;
            unchanged(verify(level, expected, step.pending), step.pending);
            CinemaSite.signal(BUILDER, step.answer);
            waitingForDone = true;
            return false;
        }
        if (!CinemaSite.reached(BUILDER, step.done)) {
            return false;
        }
        var after = verify(level, step.after, step.done);
        if (step == Step.DENY) {
            unchanged(after, step.done);
        }
        previous = after;
        if (step == Step.COPY) {
            CinemaEntityAccess.denied(observer, BlockPos.containing(B), BlockPos.containing(C), copyId);
            require(verify(level, State.COPIED, "entity-observer-denied").equals(previous),
                    "Atelier cinema observer changed the fixture data or pose");
        } else if (step == Step.UNCOPY) {
            original.discard();
            require(level.getEntity(original.getUUID()) == null && fixtures(level).isEmpty(),
                    "Atelier cinema entity site was not empty after removing the original");
        }
        CinemaSite.signal(BUILDER, step.verified);
        waitingForDone = false;
        return ++index == STEPS.length;
    }

    private void unchanged(Images actual, String phase) {
        if (previous.equals(actual)) {
            return;
        }
        var changed = new java.util.TreeSet<String>();
        for (var entry : List.of(new CompoundTag[]{previous.original, actual.original},
                new CompoundTag[]{previous.copy, actual.copy}, new CompoundTag[]{previous.display, actual.display})) {
            if (entry[0] == null || entry[1] == null) {
                require(entry[0] == entry[1], "Unexpected entity presence at " + phase);
                continue;
            }
            var keys = new java.util.HashSet<>(entry[0].keySet());
            keys.addAll(entry[1].keySet());
            keys.removeIf(k -> java.util.Objects.equals(entry[0].get(k), entry[1].get(k)));
            changed.addAll(keys);
        }
        throw new AssertionError("Atelier cinema " + phase + ": changed entity fields " + changed);
    }

    private Images verify(ServerLevel level, State expected, String phase) {
        var fixtures = fixtures(level);
        int count = 1 + (expected.copyAt == null ? 0 : 1) + (expected.text == null ? 0 : 1);
        require(fixtures.size() == count,
                "Atelier cinema " + phase + ": expected " + count + " entities, found " + fixtures);
        require(at(level, original.getUUID(), A, phase) == original,
                "Atelier cinema " + phase + ": the original armor stand was replaced");
        var originalData = save(level, original, phase);
        stand(original, originalData, phase);
        CompoundTag copyData = null;
        if (expected.copyAt == null) {
            absent(level, copyId, phase);
        } else {
            if (copyId == null) {
                copyId = discover(fixtures, B, phase);
                require(!copyId.equals(original.getUUID()), "Atelier cinema copy reused the original UUID");
            }
            var copy = at(level, copyId, expected.copyAt, phase);
            copyData = save(level, copy, phase);
            stand(copy, copyData, phase);
        }
        CompoundTag displayData = null;
        if (expected.text == null) {
            absent(level, displayId, phase);
        } else {
            if (displayId == null) {
                displayId = discover(fixtures, D, phase);
                require(!displayId.equals(original.getUUID()) && !displayId.equals(copyId),
                        "Atelier cinema display reused an armor stand UUID");
            }
            var display = at(level, displayId, D, phase);
            require(display.getType() == TEXT_DISPLAY, "Atelier cinema " + phase + ": expected a text display");
            displayData = save(level, display, phase);
            text(level, displayData, expected, phase);
        }
        return new Images(originalData, copyData, displayData);
    }

    private static List<Entity> fixtures(ServerLevel level) {
        return level.getEntitiesOfClass(Entity.class, SITE,
                entity -> !(entity instanceof Player) && !entity.isRemoved());
    }

    private static UUID discover(List<Entity> fixtures, Vec3 position, String phase) {
        for (var entity : fixtures) {
            if (entity.position().equals(position)) {
                return entity.getUUID();
            }
        }
        throw new AssertionError("Atelier cinema " + phase + ": no entity at " + position);
    }

    private static Entity at(ServerLevel level, UUID id, Vec3 position, String phase) {
        var entity = level.getEntity(id);
        require(entity != null && !entity.isRemoved(), "Atelier cinema " + phase + ": missing entity " + id);
        require(entity.position().equals(position) && entity.getVehicle() == null && entity.getPassengers().isEmpty(),
                "Atelier cinema " + phase + ": expected unmounted " + id + " at " + position + ", found " + entity);
        return entity;
    }

    private static void absent(ServerLevel level, UUID id, String phase) {
        require(id == null || level.getEntity(id) == null,
                "Atelier cinema " + phase + ": unexpected live entity " + id);
    }

    private static void stand(Entity entity, CompoundTag data, String phase) {
        require(entity.getType() == ARMOR_STAND && entity.isNoGravity() && entity.getCustomName() == null
                && entity.getYRot() == 0 && entity.getXRot() == 0 && data.getListOrEmpty("Tags").isEmpty(),
                "Atelier cinema " + phase + ": armor stand state changed for " + entity.getUUID()
                        + ", yaw=" + entity.getYRot() + ", pitch=" + entity.getXRot()
                        + ", gravity=" + !entity.isNoGravity() + ", named=" + (entity.getCustomName() != null)
                        + ", tags=" + data.getListOrEmpty("Tags").size());
        var stand = (LivingEntity) entity;
        for (var slot : EQUIPMENT) {
            require(stand.getItemBySlot(slot).isEmpty(), "Atelier cinema " + phase + ": armor stand gained " + slot);
        }
    }

    private static void text(ServerLevel level, CompoundTag data, State expected, String phase) {
        require(data.contains("text"), "Atelier cinema " + phase + ": display lost its text");
        var ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
        var text = ComponentSerialization.CODEC.parse(ops, data.get("text")).getOrThrow();
        boolean shadow = data.getBooleanOr("shadow", false);
        require(text.equals(Component.literal(expected.text)) && shadow == expected.shadow,
                "Atelier cinema " + phase + ": expected literal " + expected.text + " with shadow=" + expected.shadow
                        + ", found " + text + " with shadow=" + shadow);
    }

    private static CompoundTag save(ServerLevel level, Entity entity, String phase) {
        var problems = new ProblemReporter.Collector();
        var output = TagValueOutput.createWithContext(problems, level.registryAccess());
        entity.saveWithoutId(output);
        require(problems.isEmpty(),
                "Atelier cinema " + phase + ": could not serialize live entity " + entity.getUUID());
        return output.buildResult();
    }
}
