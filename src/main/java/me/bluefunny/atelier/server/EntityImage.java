package me.bluefunny.atelier.server;

import java.util.Objects;
import java.util.UUID;

import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

/** A frozen save of one entity; graph edges are represented separately by UUID. */
record EntityImage(UUID id, String type, CompoundTag data, UUID vehicle) {
    EntityImage {
        Objects.requireNonNull(id);
        Objects.requireNonNull(type);
        data = data.copy();
        if (!data.read("UUID", UUIDUtil.CODEC).filter(id::equals).isPresent() || data.contains("Passengers")) {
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

    static EntityType<?> minecraftType(String path) {
        return BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.withDefaultNamespace(path)).orElseThrow();
    }

    Entity detached(ServerLevel level) {
        var entityType = BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.parse(type))
                .orElseThrow(() -> new IllegalArgumentException("Unknown entity type"));
        if (entityType == EntityImage.minecraftType("player")) {
            throw new IllegalArgumentException("Cannot materialize a player");
        }
        var entity = entityType.create(level, EntitySpawnReason.COMMAND);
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
        tag.store("UUID", UUIDUtil.CODEC, replacement);
        return new EntityImage(replacement, type, tag, vehicle);
    }

    Vec3 position() {
        return position(data);
    }

    boolean matches(EntityImage observed) {
        if (!id.equals(observed.id) || !type.equals(observed.type) || !Objects.equals(vehicle, observed.vehicle)
                || !data.keySet().equals(observed.data.keySet())) {
            return false;
        }
        for (var key : data.keySet()) {
            if (!Objects.equals(data.get(key), observed.data.get(key)) && !countedDown(key, observed)) {
                return false;
            }
        }
        return true;
    }

    EntityImage keepElapsedTimers(EntityImage expected, EntityImage observed) {
        CompoundTag updated = null;
        for (var key : expected.data.keySet()) {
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
        boolean onlyPosition = data.keySet().equals(previous.data.keySet());
        if (onlyPosition) {
            for (var key : data.keySet()) {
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
        var problems = new ProblemReporter.Collector();
        entity.load(TagValueInput.create(problems, entity.level().registryAccess(), data.copy()));
        if (!problems.isEmpty() || !id.equals(entity.getUUID())) {
            throw new IllegalArgumentException("Entity decoder rejected saved data: " + type);
        }
    }

    private boolean countedDown(String key, EntityImage observed) {
        // Do not mask resets, juvenile growth into adulthood, or changed display and gameplay data.
        return switch (key) {
            case "Age", "EggLayTime", "HurtTime", "InLove", "MoreCarrotTicks", "PortalCooldown" -> {
                int oldValue = data.getIntOr(key, Integer.MIN_VALUE);
                int newValue = observed.data.getIntOr(key, Integer.MIN_VALUE);
                yield oldValue != Integer.MIN_VALUE && newValue != Integer.MIN_VALUE
                        && (key.equals("Age") && oldValue < 0
                                ? newValue < 0 && newValue >= oldValue
                                : newValue >= 0 && newValue <= oldValue);
            }
            default -> false;
        };
    }

    private static CompoundTag save(Entity entity) {
        var problems = new ProblemReporter.Collector();
        var output = TagValueOutput.createWithContext(problems, entity.level().registryAccess());
        entity.saveWithoutId(output);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("Entity could not be serialized");
        }
        var result = output.buildResult();
        result.remove("Passengers");
        return result;
    }

    private static Vec3 position(CompoundTag data) {
        return data.read("Pos", Vec3.CODEC).orElseThrow(() -> new IllegalArgumentException("Missing entity position"));
    }
}
