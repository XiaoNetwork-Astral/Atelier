package me.bluefunny.atelier.server;

import java.util.Objects;
import java.util.UUID;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/** A frozen save of one entity; graph edges are represented separately by UUID. */
record EntityImage(UUID id, String type, CompoundTag data, UUID vehicle) {
    EntityImage {
        Objects.requireNonNull(id);
        Objects.requireNonNull(type);
        data = data.copy();
        if (!data.hasUUID("UUID") || !id.equals(data.getUUID("UUID")) || data.contains("Passengers")) {
            throw new IllegalArgumentException("Invalid entity snapshot identity or nested passengers");
        }
        var position = position(data);
        if (!Double.isFinite(position.x) || !Double.isFinite(position.y) || !Double.isFinite(position.z)) {
            throw new IllegalArgumentException("Invalid entity snapshot position");
        }
    }

    @Override
    public CompoundTag data() {
        return data.copy();
    }

    static EntityImage capture(Entity entity) {
        if (entity instanceof Player || entity.isRemoved()) {
            throw new IllegalArgumentException("Cannot snapshot a player or removed entity");
        }
        var vehicle = entity.getVehicle();
        return new EntityImage(entity.getUUID(), BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
                save(entity), vehicle == null ? null : vehicle.getUUID());
    }

    Entity detached(ServerLevel level) {
        var entityType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse(type))
                .orElseThrow(() -> new IllegalArgumentException("Unknown entity type"));
        if (entityType == EntityType.PLAYER) {
            throw new IllegalArgumentException("Cannot materialize a player");
        }
        var entity = entityType.create(level);
        if (entity == null) {
            throw new IllegalArgumentException("Entity type cannot be materialized");
        }
        load(entity);
        if (!data.equals(save(entity))) {
            throw new IllegalArgumentException("Entity save does not round-trip: " + type);
        }
        return entity;
    }

    EntityImage riding(UUID vehicle) {
        return Objects.equals(this.vehicle, vehicle) ? this : new EntityImage(id, type, data, vehicle);
    }

    EntityImage identify(UUID replacement) {
        if (id.equals(replacement)) {
            return this;
        }
        var tag = data.copy();
        tag.putUUID("UUID", replacement);
        return new EntityImage(replacement, type, tag, vehicle);
    }

    Vec3 position() {
        return position(data);
    }

    boolean matches(EntityImage observed) {
        if (!id.equals(observed.id) || !type.equals(observed.type) || !Objects.equals(vehicle, observed.vehicle)
                || !data.getAllKeys().equals(observed.data.getAllKeys())) {
            return false;
        }
        for (var key : data.getAllKeys()) {
            if (!Objects.equals(data.get(key), observed.data.get(key)) && !countedDown(key, observed)) {
                return false;
            }
        }
        return true;
    }

    EntityImage keepElapsedTimers(EntityImage expected, EntityImage observed) {
        CompoundTag updated = null;
        for (var key : expected.data.getAllKeys()) {
            if (Objects.equals(data.get(key), expected.data.get(key))
                    && !Objects.equals(expected.data.get(key), observed.data.get(key))
                    && expected.countedDown(key, observed)) {
                if (updated == null) {
                    updated = data.copy();
                }
                updated.put(key, observed.data.get(key));
            }
        }
        return updated == null ? this : new EntityImage(id, type, updated, vehicle);
    }

    void restore(Entity entity, EntityImage previous) {
        if (data.equals(previous.data)) {
            return;
        }
        boolean onlyPosition = data.getAllKeys().equals(previous.data.getAllKeys());
        if (onlyPosition) {
            for (var key : data.getAllKeys()) {
                if (!key.equals("Pos") && !Objects.equals(data.get(key), previous.data.get(key))) {
                    onlyPosition = false;
                    break;
                }
            }
        }
        if (onlyPosition) {
            var position = position();
            entity.setPos(position.x, position.y, position.z);
        } else {
            load(entity);
        }
    }

    void load(Entity entity) {
        entity.load(data.copy());
        if (!id.equals(entity.getUUID())) {
            throw new IllegalArgumentException("Entity decoder rejected saved data: " + type);
        }
    }

    private boolean countedDown(String key, EntityImage observed) {
        // Do not mask resets, juvenile growth into adulthood, or changed display and gameplay data.
        return switch (key) {
            case "Age", "EggLayTime", "HurtTime", "InLove", "MoreCarrotTicks", "PortalCooldown" -> {
                var before = data.get(key);
                var after = observed.data.get(key);
                if (!(before instanceof NumericTag start) || !(after instanceof NumericTag end)
                        || before.getId() != after.getId()) {
                    yield false;
                }
                int oldValue = start.getAsInt();
                int newValue = end.getAsInt();
                yield oldValue != Integer.MIN_VALUE && newValue != Integer.MIN_VALUE
                        && (key.equals("Age") && oldValue < 0
                                ? newValue < 0 && newValue >= oldValue
                                : newValue >= 0 && newValue <= oldValue);
            }
            default -> false;
        };
    }

    static CompoundTag save(Entity entity) {
        var result = entity.saveWithoutId(new CompoundTag());
        result.remove("Passengers");
        return result;
    }

    private static Vec3 position(CompoundTag data) {
        var point = data.get("Pos");
        if (point == null) {
            throw new IllegalArgumentException("Missing entity position");
        }
        return Vec3.CODEC.parse(NbtOps.INSTANCE, point).result()
                .orElseThrow(() -> new IllegalArgumentException("Invalid entity position"));
    }
}
