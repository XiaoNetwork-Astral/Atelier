package me.bluefunny.atelier.server;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.joml.Quaterniond;
import org.joml.Vector3d;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

final class EntityPlanner {
    private static final int LIMIT = 128;
    private static final double WORLD_LIMIT = 30_000_000;
    private static final double OFFSET_LIMIT = 65_536;
    private static final Set<String> SCOPE_FIELDS = Set.of("op", "from", "to", "ids", "selection", "type");
    private static final Set<EntityType<?>> ORDINARY = Set.of(EntityImage.minecraftType("armor_stand"),
            EntityImage.minecraftType("bat"),
            EntityImage.minecraftType("chicken"), EntityImage.minecraftType("cow"), EntityImage.minecraftType("pig"),
            EntityImage.minecraftType("rabbit"), EntityImage.minecraftType("sheep"),
            EntityImage.minecraftType("painting"), EntityImage.minecraftType("item_frame"),
            EntityImage.minecraftType("glow_item_frame"));
    private static final EquipmentSlot[] EQUIPMENT = EquipmentSlot.values();

    private EntityPlanner() {
    }

    static boolean eligible(Entity entity) {
        if (entity.isRemoved()) {
            return false;
        }
        var type = entity.getType();
        if (type == EntityImage.minecraftType("block_display") || type == EntityImage.minecraftType("item_display")
                || type == EntityImage.minecraftType("text_display")) {
            return true;
        }
        if (!ORDINARY.contains(type) || entity instanceof Leashable leashable && leashable.getLeashData() != null) {
            return false;
        }
        if (entity instanceof ItemFrame frame) {
            return frame.getItem().isEmpty();
        }
        if (entity instanceof LivingEntity living) {
            for (var slot : EQUIPMENT) {
                if (!living.getItemBySlot(slot).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    static JsonObject describe(Entity entity) {
        var marker = MarkerArea.read(entity);
        if (marker == null && !eligible(entity)) {
            throw new IllegalArgumentException("Entity type or contents are not supported");
        }
        var result = DisplayEdits.isDisplay(entity) ? DisplayEdits.describe(entity) : new JsonObject();
        result.addProperty("id", entity.getUUID().toString());
        result.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        var pos = entity.position();
        result.add("position", xyz(pos.x, pos.y, pos.z));
        if (marker != null) {
            result.add("marker", marker.json());
            return result;
        }
        result.addProperty("yaw", entity.getYRot());
        result.addProperty("pitch", entity.getXRot());
        if (entity instanceof HangingEntity hanging) {
            var attachment = hanging.getPos();
            result.add("attachment", xyz(attachment.getX(), attachment.getY(), attachment.getZ()));
            result.addProperty("facing", hanging.getDirection().getSerializedName());
        }
        return result;
    }

    static EntityChanges plan(ServerLevel level, JsonObject args, BlockBox area, List<Entity> selected) {
        if (MarkerArea.requested(args)) {
            return MarkerArea.plan(level, args, area, selected);
        }
        var operation = text(args, "op");
        switch (operation) {
            case "copy", "move" -> fields(args, "offset", "destination", "mirror", "rotate", "yaw", "pitch",
                    "yawOffset", "pitchOffset");
            case "create" -> fields(args, "at", "config");
            case "edit" -> fields(args, "config");
            case "delete" -> fields(args);
            case "group", "ungroup" -> fields(args, "root");
            default -> throw new IllegalArgumentException(
                    "Expected copy, move, create, edit, delete, group or ungroup");
        }
        if (operation.equals("create")) {
            if (!selected.isEmpty()) {
                throw new IllegalArgumentException("create does not use a selection of entities");
            }
            var at = point(args, "at");
            requireWorld(level, at);
            var image = EntityImage.capture(DisplayEdits.create(level, config(args), at));
            return new EntityChanges(Map.of(), Map.of(image.id(), image));
        }

        var ordered = selection(level, area, selected);
        var before = new LinkedHashMap<UUID, EntityImage>();
        for (var entity : ordered.values()) {
            var image = EntityImage.capture(entity);
            before.put(image.id(), image);
        }
        return switch (operation) {
            case "copy", "move" -> transform(level, args, area, ordered, before, operation.equals("copy"));
            case "edit" -> edit(level, config(args), ordered, before);
            case "delete" -> {
                displays(ordered);
                yield new EntityChanges(before, Map.of());
            }
            case "group", "ungroup" -> group(level, args, ordered, before, operation.equals("ungroup"));
            default -> throw new IllegalStateException("Not an entity selection operation");
        };
    }

    private static Map<UUID, Entity> selection(ServerLevel level, BlockBox area, List<Entity> selected) {
        if (selected.isEmpty() || selected.size() > LIMIT) {
            throw new IllegalArgumentException("Select 1 to " + LIMIT + " entities");
        }
        var members = new LinkedHashMap<UUID, Entity>();
        for (var entity : selected) {
            if (!eligible(entity) || entity.level() != level || level.getEntity(entity.getUUID()) != entity
                    || area != null && !area.contains(entity.blockPosition())) {
                throw new IllegalArgumentException("Selected entity is unsupported or outside the loaded source");
            }
            if (members.putIfAbsent(entity.getUUID(), entity) != null) {
                throw new IllegalArgumentException("Duplicate selected entity");
            }
        }
        var ordered = new LinkedHashMap<UUID, Entity>();
        for (var entity : selected) {
            var vehicle = entity.getVehicle();
            if (vehicle == null) {
                visit(entity, members, ordered);
            } else if (members.get(vehicle.getUUID()) != vehicle || !vehicle.getPassengers().contains(entity)
                    || !DisplayEdits.isDisplay(vehicle) || !DisplayEdits.isDisplay(entity)
                    || !vehicle.getPassengerRidingPosition(entity).equals(entity.position())) {
                throw new IllegalArgumentException("Select the complete, stable display passenger graph");
            }
        }
        if (ordered.size() != members.size()) {
            throw new IllegalArgumentException("Selected passenger graph has no valid root");
        }
        return ordered;
    }

    private static void visit(Entity entity, Map<UUID, Entity> members, Map<UUID, Entity> ordered) {
        // Preserve native sibling order for the frozen graph and its inverse.
        if (members.get(entity.getUUID()) != entity || ordered.putIfAbsent(entity.getUUID(), entity) != null) {
            throw new IllegalArgumentException("Passenger graph is partial or cyclic");
        }
        for (var rider : entity.getPassengers()) {
            if (rider.getVehicle() != entity) {
                throw new IllegalArgumentException("Inconsistent passenger relationship");
            }
            visit(rider, members, ordered);
        }
    }

    private static EntityChanges edit(ServerLevel level, JsonObject config, Map<UUID, Entity> ordered,
            Map<UUID, EntityImage> before) {
        displays(ordered);
        var after = new LinkedHashMap<UUID, EntityImage>();
        for (var image : before.values()) {
            var detached = image.detached(level);
            DisplayEdits.edit(level, detached, config);
            after.put(image.id(), EntityImage.capture(detached).riding(image.vehicle()));
        }
        return new EntityChanges(before, after);
    }

    private static EntityChanges group(ServerLevel level, JsonObject args, Map<UUID, Entity> ordered,
            Map<UUID, EntityImage> before, boolean ungroup) {
        displays(ordered);
        var root = ordered.get(UUID.fromString(text(args, "root")));
        if (root == null || root.getVehicle() != null || ordered.size() < 2) {
            throw new IllegalArgumentException(
                    "root must be a selected top-level display with other selected displays");
        }
        var after = new LinkedHashMap<UUID, EntityImage>();
        if (ungroup) {
            for (var entity : ordered.values()) {
                if (entity.getRootVehicle() != root) {
                    throw new IllegalArgumentException("ungroup requires one complete graph rooted at root");
                }
                var image = before.get(entity.getUUID());
                after.put(image.id(), entity.getVehicle() == root ? image.riding(null) : image);
            }
        } else {
            for (var entity : ordered.values()) {
                if (entity.getRootVehicle() == root) {
                    after.put(entity.getUUID(), before.get(entity.getUUID()));
                }
            }
            var carriers = new LinkedHashMap<UUID, Entity>();
            carriers.put(root.getUUID(), before.get(root.getUUID()).detached(level));
            for (var entity : ordered.values()) {
                if (entity.getRootVehicle() == root) {
                    continue;
                }
                var image = before.get(entity.getUUID());
                var detached = image.detached(level);
                UUID parent = image.vehicle() == null ? root.getUUID() : image.vehicle();
                var at = carriers.get(parent).getPassengerRidingPosition(detached);
                preserveVisualAnchor(level, detached, at);
                after.put(image.id(), EntityImage.capture(detached).riding(parent));
                carriers.put(image.id(), detached);
            }
        }
        return new EntityChanges(before, after);
    }

    private static void preserveVisualAnchor(ServerLevel level, Entity detached, Vec3 anchor) {
        var shift = detached.position().subtract(anchor);
        if (shift.lengthSqr() > 0) {
            var config = displayConfig(detached);
            requireFixed(config);
            // Fixed rendering applies Y(-yaw) and then local X(pitch).
            var orientation = new Quaterniond().rotationYXZ(Math.toRadians(-detached.getYRot()),
                    Math.toRadians(detached.getXRot()), 0);
            var local = orientation.conjugate().transform(new Vector3d(shift.x, shift.y, shift.z));
            var previous = displayVector(config, "translation");
            var patch = new JsonObject();
            patch.add("translation", xyz(stableTranslation(previous, 0, local.x),
                    stableTranslation(previous, 1, local.y), stableTranslation(previous, 2, local.z)));
            DisplayEdits.edit(level, detached, patch);
        }
        detached.setPos(anchor);
    }

    private static float stableTranslation(JsonArray previous, int axis, double shift) {
        double desired = previous.get(axis).getAsDouble() + shift;
        float stored = (float) desired;
        if (!Float.isFinite(stored) || Math.abs(stored - desired) > 1e-4) {
            throw new IllegalArgumentException("Group offset cannot preserve the display's visual position");
        }
        return stored;
    }

    private static EntityChanges transform(ServerLevel level, JsonObject args, BlockBox area,
            Map<UUID, Entity> ordered, Map<UUID, EntityImage> before, boolean copy) {
        var transform = Pose.parse(args, area);
        var after = copy ? new LinkedHashMap<>(before) : new LinkedHashMap<UUID, EntityImage>();
        Map<UUID, UUID> ids = copy ? new LinkedHashMap<>() : Map.of();
        if (copy) {
            var used = new HashSet<>(before.keySet());
            for (var entity : ordered.values()) {
                requireCopyable(entity, before.get(entity.getUUID()));
                UUID id;
                do {
                    id = UUID.randomUUID();
                } while (level.getEntity(id) != null || !used.add(id));
                ids.put(entity.getUUID(), id);
            }
        }
        for (var entity : ordered.values()) {
            var image = before.get(entity.getUUID());
            var result = transformed(level, transform, entity, image);
            if (copy) {
                result = result.identify(ids.get(image.id())).riding(ids.get(image.vehicle()));
            }
            after.put(result.id(), result);
        }
        return new EntityChanges(before, after);
    }

    private static void requireCopyable(Entity entity, EntityImage image) {
        if (entity.getType() == EntityImage.minecraftType("item_display")) {
            var item = image.data().getCompoundOrEmpty("item");
            if (item.getIntOr("count", 1) > 1 || !item.getCompoundOrEmpty("components").isEmpty()) {
                throw new IllegalArgumentException("Cannot copy item displays with non-plain stack contents");
            }
        } else if (!DisplayEdits.isDisplay(entity)) {
            var tag = image.data();
            if (tag.contains("DeathLootTable") || tag.contains("death_loot_table") || tag.contains("LootTable")
                    || tag.contains("loot_table") || tag.contains("Items") || tag.contains("Inventory")) {
                throw new IllegalArgumentException("Cannot copy an entity with inventory or custom loot");
            }
        }
    }

    private static EntityImage transformed(ServerLevel level, Pose pose, Entity entity, EntityImage image) {
        var motion = entity.getDeltaMovement();
        var moved = pose.linear(motion);
        if (entity instanceof HangingEntity hanging) {
            return hanging(level, pose, hanging, image, moved, motion);
        }
        var origin = image.position();
        var at = pose.position(origin);
        var translated = !origin.equals(at);
        float yaw = pose.yaw(entity.getYRot());
        float pitch = pose.turnPitch(entity.getXRot());
        requireWorld(level, at);
        if (DisplayEdits.isDisplay(entity) && pose.mirror != 'n') {
            image = reflectDisplay(level, image);
        }
        if (!translated && yaw == entity.getYRot() && pitch == entity.getXRot() && motion.equals(moved)) {
            return image;
        }
        var data = image.data();
        if (translated) {
            data.store("Pos", Vec3.CODEC, at);
        }
        if (yaw != entity.getYRot() || pitch != entity.getXRot()) {
            data.store("Rotation", Vec2.CODEC, new Vec2(yaw, pitch));
        }
        if (!motion.equals(moved)) {
            data.store("Motion", Vec3.CODEC, moved);
        }
        return new EntityImage(image.id(), image.type(), data, image.vehicle());
    }

    private static EntityImage reflectDisplay(ServerLevel level, EntityImage image) {
        var detached = image.detached(level);
        var config = displayConfig(detached);
        requireFixed(config);
        // With reflected yaw, the residual reflection in the renderer's local frame is X.
        // F L S R = (F L F) (F S) R, so preserve the original right rotation and negate scale X.
        var translation = displayVector(config, "translation");
        var scale = displayVector(config, "scale");
        var left = displayVector(config, "rotationQuaternion");
        var patch = new JsonObject();
        patch.add("translation", xyz(-translation.get(0).getAsDouble(), translation.get(1).getAsDouble(),
                translation.get(2).getAsDouble()));
        patch.add("scale", xyz(-scale.get(0).getAsDouble(), scale.get(1).getAsDouble(), scale.get(2).getAsDouble()));
        var rotation = xyz(left.get(0).getAsDouble(), -left.get(1).getAsDouble(), -left.get(2).getAsDouble());
        rotation.add(left.get(3).getAsDouble());
        patch.add("rotationQuaternion", rotation);
        DisplayEdits.edit(level, detached, patch);
        return EntityImage.capture(detached).riding(image.vehicle());
    }

    private static EntityImage hanging(ServerLevel level, Pose pose, HangingEntity source, EntityImage image,
            Vec3 moved, Vec3 motion) {
        var center = pose.position(Vec3.atCenterOf(source.getPos()));
        requireWorld(level, center);
        var attachment = BlockPos.containing(center);
        if (!samePosition(center, Vec3.atCenterOf(attachment))) {
            throw new IllegalArgumentException("Hanging targets must preserve the attachment block grid");
        }
        var direction = source.getDirection();
        var outward = pose.linear(new Vec3(direction.getStepX(), direction.getStepY(), direction.getStepZ()));
        var transformed = direction(outward);
        if (!(source instanceof ItemFrame) && pose.mirror != 'n') {
            // A painting with an even width is centered half a block to one side of its attachment.
            // Reflection flips the tangent displacement, whereas vanilla's mounting convention does not.
            var relative = pose.linear(source.position().subtract(Vec3.atCenterOf(source.getPos())));
            attachment = transformed.getAxis() == Direction.Axis.X
                    ? attachment.offset(0, 0, (int) Math.round(2 * relative.z))
                    : attachment.offset((int) Math.round(2 * relative.x), 0, 0);
            center = Vec3.atCenterOf(attachment);
            requireWorld(level, center);
        }
        float yaw = pose.turnYaw(transformed.getAxis() != Direction.Axis.Y ? transformed.get2DDataValue() * 90 : 0);
        float pitch = pose.turnPitch(transformed == Direction.UP ? -90 : transformed == Direction.DOWN ? 90 : 0);
        var facing = hangingDirection(yaw, pitch);
        if (facing == direction && attachment.equals(source.getPos()) && moved.equals(motion)) {
            return image;
        }
        if (facing.getAxis() == Direction.Axis.Y && !(source instanceof ItemFrame)) {
            throw new IllegalArgumentException("Paintings require a horizontal facing");
        }
        var detached = (HangingEntity) image.detached(level);
        if (facing != direction) {
            if (source instanceof ItemFrame) {
                // Let a fresh vanilla frame encode the six-way direction; never synthesize its other fields.
                var reference = EntityImage.capture(new ItemFrame(level, source.getPos(), facing)).data();
                var data = image.data();
                for (String key : List.of("facing", "Facing", "direction")) {
                    if (reference.contains(key) && data.contains(key)) {
                        data.put(key, reference.get(key));
                    }
                }
                new EntityImage(image.id(), image.type(), data, image.vehicle()).load(detached);
            } else {
                var turn = switch (Math.floorMod(facing.get2DDataValue() - direction.get2DDataValue(), 4)) {
                    case 1 -> Rotation.CLOCKWISE_90;
                    case 2 -> Rotation.CLOCKWISE_180;
                    case 3 -> Rotation.COUNTERCLOCKWISE_90;
                    default -> Rotation.NONE;
                };
                detached.rotate(turn);
                detached.setYRot(facing.get2DDataValue() * 90f);
                detached.setXRot(0);
            }
        }
        detached.setPos(center.x, center.y, center.z);
        if (!moved.equals(motion)) {
            detached.setDeltaMovement(moved);
        }
        var result = EntityImage.capture(detached);
        var roundTrip = (HangingEntity) result.detached(level);
        if (roundTrip.getDirection() != facing || !roundTrip.getPos().equals(attachment)) {
            throw new IllegalArgumentException("Could not preserve hanging attachment and facing");
        }
        if (facing == transformed && !samePosition(result.position(), pose.position(source.position()))) {
            throw new IllegalArgumentException("Could not preserve the hanging center through this transform");
        }
        requireWorld(level, result.position());
        return result;
    }

    private static Direction direction(Vec3 vector) {
        if (vector.y != 0) {
            return vector.y > 0 ? Direction.UP : Direction.DOWN;
        }
        if (vector.x != 0) {
            return vector.x > 0 ? Direction.EAST : Direction.WEST;
        }
        return vector.z > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static Direction hangingDirection(float yaw, float pitch) {
        if (pitch == 0 && yaw % 90 == 0) {
            return switch (Math.floorMod(Math.round(yaw / 90), 4)) {
                case 0 -> Direction.SOUTH;
                case 1 -> Direction.WEST;
                case 2 -> Direction.NORTH;
                default -> Direction.EAST;
            };
        }
        if (yaw == 0 && (pitch == -90 || pitch == 90)) {
            return pitch == -90 ? Direction.UP : Direction.DOWN;
        }
        throw new IllegalArgumentException("Hanging entities require cardinal facing and cannot store roll");
    }

    private static JsonObject displayConfig(Entity entity) {
        return DisplayEdits.describe(entity).getAsJsonObject("config");
    }

    private static JsonArray displayVector(JsonObject config, String key) {
        if (!config.has(key)) {
            throw new IllegalArgumentException("Cannot preserve the display's " + key);
        }
        return config.getAsJsonArray(key);
    }

    private static void requireFixed(JsonObject config) {
        if (!config.get("billboard").getAsString().equals("fixed")) {
            throw new IllegalArgumentException("Cannot preserve this world transform on a camera-facing display");
        }
    }

    private static void displays(Map<UUID, Entity> entities) {
        for (var entity : entities.values()) {
            if (!DisplayEdits.isDisplay(entity)) {
                throw new IllegalArgumentException("This operation only accepts display entities");
            }
        }
    }

    private static void requireWorld(ServerLevel level, Vec3 pos) {
        if (!Double.isFinite(pos.x) || !Double.isFinite(pos.y) || !Double.isFinite(pos.z)
                || Math.abs(pos.x) > WORLD_LIMIT || Math.abs(pos.z) > WORLD_LIMIT
                || pos.y < level.getMinY() || pos.y >= level.getMaxY() + 1d
                || !level.isInWorldBounds(BlockPos.containing(pos))) {
            throw new IllegalArgumentException("Entity target is outside the world bounds");
        }
    }

    private static boolean samePosition(Vec3 a, Vec3 b) {
        return a.distanceToSqr(b) <= 1e-14;
    }

    private static void fields(JsonObject args, String... specific) {
        var allowed = Set.of(specific);
        for (var key : args.keySet()) {
            if (!SCOPE_FIELDS.contains(key) && !allowed.contains(key)) {
                throw new IllegalArgumentException("Unsupported entity argument: " + key);
            }
        }
    }

    private static JsonObject config(JsonObject args) {
        var value = args.get("config");
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException("Expected a display config object");
        }
        return value.getAsJsonObject();
    }

    private static String text(JsonObject args, String key) {
        var value = args.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected text for " + key);
        }
        return value.getAsString();
    }

    private static double number(JsonElement value, String key, double min, double max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected a number for " + key);
        }
        double result = value.getAsDouble();
        if (!Double.isFinite(result) || result < min || result > max) {
            throw new IllegalArgumentException("Number outside allowed bounds for " + key);
        }
        return result;
    }

    private static JsonArray vector(JsonObject args, String key) {
        var value = args.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() != 3) {
            throw new IllegalArgumentException("Expected an [x,y,z] array for " + key);
        }
        return value.getAsJsonArray();
    }

    private static Vec3 point(JsonObject args, String key) {
        var value = vector(args, key);
        return new Vec3(number(value.get(0), key, -WORLD_LIMIT, WORLD_LIMIT),
                number(value.get(1), key, -WORLD_LIMIT, WORLD_LIMIT),
                number(value.get(2), key, -WORLD_LIMIT, WORLD_LIMIT));
    }

    private static JsonArray xyz(double x, double y, double z) {
        var result = new JsonArray(3);
        result.add(x);
        result.add(y);
        result.add(z);
        return result;
    }

    private record Pose(Vec3 pivot, Vec3 target, char mirror, int turns, Float yaw, Float pitch,
            float yawOffset, float pitchOffset) {
        static Pose parse(JsonObject args, BlockBox area) {
            if (area == null) {
                throw new IllegalArgumentException("copy and move require a source box");
            }
            var min = area.min();
            var pivot = Vec3.atBottomCenterOf(min);
            var offset = args.has("offset") ? vector(args, "offset") : null;
            var destination = args.has("destination") ? vector(args, "destination") : null;
            var target = new Vec3(targetAxis(offset, destination, pivot.x, 0),
                    targetAxis(offset, destination, pivot.y, 1), targetAxis(offset, destination, pivot.z, 2));
            var mirror = switch (args.has("mirror") ? text(args, "mirror") : "none") {
                case "none" -> 'n';
                case "x" -> 'x';
                case "z" -> 'z';
                default -> throw new IllegalArgumentException("mirror must be none, x or z");
            };
            double rotate = args.has("rotate") ? number(args.get("rotate"), "rotate", -360, 360) : 0;
            if (rotate % 90 != 0) {
                throw new IllegalArgumentException("rotate must use quarter turns in degrees");
            }
            if (args.has("yaw") && args.has("yawOffset") || args.has("pitch") && args.has("pitchOffset")) {
                throw new IllegalArgumentException("Use either an absolute or relative angle on each axis");
            }
            return new Pose(pivot, target, mirror, Math.floorMod((int) rotate / 90, 4),
                    args.has("yaw") ? angle(args, "yaw", 360) : null,
                    args.has("pitch") ? angle(args, "pitch", 90) : null,
                    angle(args, "yawOffset", 360), angle(args, "pitchOffset", 180));
        }

        private static double targetAxis(JsonArray offsets, JsonArray destinations, double origin, int axis) {
            var offset = offsets == null ? null : offsets.get(axis);
            var destination = destinations == null ? null : destinations.get(axis);
            if (offset != null && offset.isJsonNull()) {
                offset = null;
            }
            if (destination != null && destination.isJsonNull()) {
                destination = null;
            }
            if (offset != null && destination != null) {
                throw new IllegalArgumentException("Use either offset or destination on each axis");
            }
            if (destination != null) {
                return number(destination, "destination", -WORLD_LIMIT, WORLD_LIMIT);
            }
            return offset == null ? origin : origin + number(offset, "offset", -OFFSET_LIMIT, OFFSET_LIMIT);
        }

        private static float angle(JsonObject args, String key, int max) {
            return args.has(key) ? (float) number(args.get(key), key, -max, max) : 0;
        }

        Vec3 position(Vec3 point) {
            if (turns == 0 && mirror == 'n') {
                return target.equals(pivot) ? point : point.add(target.subtract(pivot));
            }
            return target.add(linear(point.subtract(pivot)));
        }

        Vec3 linear(Vec3 vector) {
            if (turns == 0 && mirror == 'n') {
                return vector;
            }
            double x = mirror == 'x' ? -vector.x : vector.x;
            double z = mirror == 'z' ? -vector.z : vector.z;
            return switch (turns) {
                case 1 -> new Vec3(-z, vector.y, x);
                case 2 -> new Vec3(-x, vector.y, -z);
                case 3 -> new Vec3(z, vector.y, -x);
                default -> new Vec3(x, vector.y, z);
            };
        }

        float yaw(float source) {
            if (mirror == 'n' && turns == 0 && yaw == null && yawOffset == 0) {
                return source;
            }
            float reflected = mirror == 'x' ? -source : mirror == 'z' ? 180 - source : source;
            return turnYaw(reflected + turns * 90);
        }

        float turnYaw(float oriented) {
            float result = (yaw == null ? oriented + yawOffset : yaw) % 360;
            return result >= 180 ? result - 360 : result < -180 ? result + 360 : result;
        }

        float turnPitch(float oriented) {
            float result = pitch == null ? oriented + pitchOffset : pitch;
            if (!Float.isFinite(result) || result < -90 || result > 90) {
                throw new IllegalArgumentException("Resulting pitch must be within -90 to 90");
            }
            return result;
        }
    }
}
