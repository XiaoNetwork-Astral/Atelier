package me.bluefunny.atelier.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

/** Prepared on the server thread; equal entries still carry read and conflict dependencies. */
record EntityChanges(Map<UUID, EntityImage> before, Map<UUID, EntityImage> after) {
    EntityChanges {
        before = freeze(before);
        after = freeze(after);
    }

    Set<UUID> changedVehicles() {
        return Graph.of(before).changedVehicles(Graph.of(after));
    }

    void validate(ServerLevel level, Consumer<Entity> readable, Consumer<Entity> writable) {
        prepare(level, readable, writable);
    }

    EntityChanges apply(ServerLevel level, Consumer<Entity> readable, Consumer<Entity> writable) {
        return prepare(level, readable, writable).commit(level);
    }

    private Prepared prepare(ServerLevel level, Consumer<Entity> readable, Consumer<Entity> writable) {
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("Entity transactions must run on the server thread");
        }
        var oldGraph = Graph.of(before);
        var newGraph = Graph.of(after);
        var changedVehicles = oldGraph.changedVehicles(newGraph);
        var writes = new LinkedHashSet<UUID>();
        for (var id : changedVehicles) {
            writes.add(id);
            writes.addAll(oldGraph.children(id));
            writes.addAll(newGraph.children(id));
        }
        var live = new LinkedHashMap<UUID, Entity>();
        for (var entry : before.entrySet()) {
            var id = entry.getKey();
            var entity = level.getEntity(id);
            if (entity == null || entity.isRemoved()) {
                throw conflict(id);
            }
            readable.accept(entity);
            requireEligible(entity);
            live.put(id, entity);
            if (!entry.getValue().equals(after.get(id))) {
                writes.add(id);
            }
        }
        for (var entry : after.entrySet()) {
            var id = entry.getKey();
            var source = before.get(id);
            if (source == null) {
                if (level.getEntity(id) != null) {
                    throw conflict(id);
                }
                writes.add(id);
            } else if (!source.type().equals(entry.getValue().type())) {
                throw new IllegalArgumentException("An existing entity cannot change type");
            }
        }

        oldGraph.verify(before, live);
        var observed = new LinkedHashMap<UUID, EntityImage>();
        for (var entry : before.entrySet()) {
            var id = entry.getKey();
            var entity = live.get(id);
            var image = EntityImage.capture(entity);
            if (!entry.getValue().matches(image)) {
                throw conflict(id);
            }
            observed.put(id, image);
            if (writes.contains(id)) {
                writable.accept(entity);
            }
        }
        oldGraph.checkAnchors(live);

        var desired = new LinkedHashMap<UUID, EntityImage>();
        var staged = new LinkedHashMap<UUID, Entity>();
        var prospective = new LinkedHashMap<UUID, Entity>();
        for (var entry : after.entrySet()) {
            var id = entry.getKey();
            var original = observed.get(id);
            if (!writes.contains(id)) {
                desired.put(id, original);
                prospective.put(id, live.get(id));
                continue;
            }
            var image = original == null
                    ? entry.getValue()
                    : entry.getValue().keepElapsedTimers(before.get(id), original);
            var candidate = image.detached(level);
            requireEligible(candidate);
            writable.accept(candidate);
            desired.put(id, image);
            prospective.put(id, candidate);
            if (original == null) {
                staged.put(id, candidate);
            }
        }
        newGraph.checkAnchors(prospective);

        var deletedBackups = new LinkedHashMap<UUID, Entity>();
        for (var entry : observed.entrySet()) {
            if (!desired.containsKey(entry.getKey())) {
                deletedBackups.put(entry.getKey(), entry.getValue().detached(level));
            }
        }
        return new Prepared(observed, desired, live, staged, deletedBackups, oldGraph, newGraph, changedVehicles);
    }

    private static Map<UUID, EntityImage> freeze(Map<UUID, EntityImage> source) {
        var result = new LinkedHashMap<UUID, EntityImage>();
        source.forEach((id, image) -> {
            if (!image.id().equals(id)) {
                throw new IllegalArgumentException("Entity plan key does not match its snapshot UUID");
            }
            result.put(id, image);
        });
        // Traversal order carries sibling order, including when the plan becomes an inverse.
        return Collections.unmodifiableMap(result);
    }

    private static void requireEligible(Entity entity) {
        if (!EntityPlanner.eligible(entity) && MarkerArea.read(entity) == null) {
            throw new IllegalArgumentException("Unsupported entity in transaction");
        }
    }

    private static IllegalStateException conflict(UUID id) {
        return new IllegalStateException("Entity is missing or changed: " + id);
    }

    private record Graph(Map<UUID, List<UUID>> children) {
        static Graph of(Map<UUID, EntityImage> images) {
            var children = new LinkedHashMap<UUID, List<UUID>>();
            var pending = new ArrayDeque<UUID>();
            for (var image : images.values()) {
                if (image.vehicle() == null) {
                    pending.add(image.id());
                } else {
                    if (!images.containsKey(image.vehicle())) {
                        throw new IllegalArgumentException("Entity group is missing a vehicle");
                    }
                    children.computeIfAbsent(image.vehicle(), unused -> new ArrayList<>()).add(image.id());
                }
            }
            int visited = 0;
            while (!pending.isEmpty()) {
                var descendants = children.get(pending.removeFirst());
                if (descendants != null) {
                    pending.addAll(descendants);
                }
                visited++;
            }
            if (visited != images.size()) {
                throw new IllegalArgumentException("Entity group contains a vehicle cycle");
            }
            return new Graph(children);
        }

        List<UUID> children(UUID id) {
            return children.getOrDefault(id, List.of());
        }

        Set<UUID> changedVehicles(Graph other) {
            var result = new LinkedHashSet<>(children.keySet());
            result.addAll(other.children.keySet());
            result.removeIf(id -> children(id).equals(other.children(id)));
            return result;
        }

        void verify(Map<UUID, EntityImage> images, Map<UUID, Entity> entities) {
            for (var image : images.values()) {
                var id = image.id();
                var entity = entities.get(id);
                var vehicle = image.vehicle();
                if (entity.getVehicle() != (vehicle == null ? null : entities.get(vehicle))) {
                    throw conflict(id);
                }
                var expected = children(id);
                var actual = entity.getPassengers();
                if (actual.size() != expected.size()) {
                    throw conflict(id);
                }
                for (int i = 0; i < expected.size(); i++) {
                    if (actual.get(i) != entities.get(expected.get(i))) {
                        throw conflict(id);
                    }
                }
            }
        }

        void checkAnchors(Map<UUID, Entity> entities) {
            for (var entry : children.entrySet()) {
                var vehicle = entities.get(entry.getKey());
                if (!DisplayEdits.isDisplay(vehicle)) {
                    throw new IllegalArgumentException("Only displays can participate in a group");
                }
                for (var id : entry.getValue()) {
                    var passenger = entities.get(id);
                    if (!DisplayEdits.isDisplay(passenger)) {
                        throw new IllegalArgumentException("Only displays can participate in a group");
                    }
                    if (!vehicle.getPassengerRidingPosition(passenger).equals(passenger.position())) {
                        throw new IllegalArgumentException("Display anchor would move on the next riding tick: " + id);
                    }
                    var motion = passenger.getDeltaMovement();
                    if (motion.x != 0 || motion.y != 0 || motion.z != 0) {
                        throw new IllegalArgumentException("Display riding would reset passenger motion: " + id);
                    }
                }
            }
        }

        void mount(UUID id, Map<UUID, Entity> entities) {
            var vehicle = entities.get(id);
            for (var child : children(id)) {
                var passenger = entities.get(child);
                if (!passenger.startRiding(vehicle, true, false)) {
                    throw new IllegalStateException("Could not attach display passenger: " + child);
                }
            }
        }
    }

    private record Prepared(Map<UUID, EntityImage> original, Map<UUID, EntityImage> desired,
            Map<UUID, Entity> live, Map<UUID, Entity> staged, Map<UUID, Entity> deletedBackups,
            Graph oldGraph, Graph newGraph, Set<UUID> changedVehicles) {
        EntityChanges commit(ServerLevel level) {
            verify(level, original, live, oldGraph);
            var active = new LinkedHashMap<>(live);
            var adding = new LinkedHashSet<UUID>();
            var loaded = new LinkedHashSet<UUID>();
            var removing = new LinkedHashSet<UUID>();
            boolean rewiring = false;
            try {
                // An insertion can fail. Attempt all insertions before touching any pre-existing entity.
                for (var entry : staged.entrySet()) {
                    var id = entry.getKey();
                    adding.add(id);
                    register(level, id, entry.getValue());
                    active.put(id, entry.getValue());
                }
                if (!staged.isEmpty()) {
                    verify(level, original, live, oldGraph);
                }
                rewiring = !changedVehicles.isEmpty();
                for (var id : changedVehicles) {
                    unmount(id, active);
                }
                for (var entry : desired.entrySet()) {
                    var id = entry.getKey();
                    var source = original.get(id);
                    if (source != null && !source.equals(entry.getValue())) {
                        loaded.add(id);
                        entry.getValue().restore(active.get(id), source);
                    }
                }
                for (var id : changedVehicles) {
                    newGraph.mount(id, active);
                }
                verify(level, desired, active, newGraph);
                var inverse = new EntityChanges(desired, original);
                for (var id : deletedBackups.keySet()) {
                    removing.add(id);
                    var entity = active.get(id);
                    entity.discard();
                    if (!entity.isRemoved() || level.getEntity(id) != null) {
                        throw new IllegalStateException("Could not remove entity: " + id);
                    }
                }
                return inverse;
            } catch (RuntimeException | Error failure) {
                recover(level, active, adding, loaded, removing, rewiring, failure);
                throw failure;
            }
        }

        private void recover(ServerLevel level, Map<UUID, Entity> active, Set<UUID> adding, Set<UUID> loaded,
                Set<UUID> removing, boolean rewiring, Throwable failure) {
            if (rewiring) {
                for (var id : changedVehicles) {
                    undoStep(failure, () -> unmount(id, active));
                }
            }
            for (var id : adding) {
                undoStep(failure, () -> {
                    var entity = staged.get(id);
                    // Visibility and registration are separate: remove even an entity hidden from lookup.
                    entity.discard();
                    if (!entity.isRemoved() || level.getEntity(id) == entity) {
                        throw new IllegalStateException("Could not remove staged entity: " + id);
                    }
                });
            }
            for (var id : removing) {
                undoStep(failure, () -> {
                    var entity = live.get(id);
                    if (entity.isRemoved() || level.getEntity(id) != entity) {
                        var backup = deletedBackups.get(id);
                        register(level, id, backup);
                        active.put(id, backup);
                    }
                });
            }
            for (var id : loaded) {
                undoStep(failure, () -> original.get(id).load(active.get(id)));
            }
            if (rewiring) {
                for (var id : changedVehicles) {
                    undoStep(failure, () -> oldGraph.mount(id, active));
                }
            }
            undoStep(failure, () -> verify(level, original, active, oldGraph));
        }

        private static void register(ServerLevel level, UUID id, Entity entity) {
            if (level.getEntity(id) != null || !level.addFreshEntity(entity) || level.getEntity(id) != entity) {
                throw new IllegalStateException("Could not insert entity: " + id);
            }
        }

        private static void unmount(UUID id, Map<UUID, Entity> entities) {
            var vehicle = entities.get(id);
            if (vehicle != null) {
                for (var passenger : vehicle.getPassengers()) {
                    if (entities.get(passenger.getUUID()) != passenger) {
                        throw conflict(id);
                    }
                    passenger.stopRiding();
                }
            }
        }

        private static void verify(ServerLevel level, Map<UUID, EntityImage> expected,
                Map<UUID, Entity> entities, Graph graph) {
            graph.verify(expected, entities);
            for (var entry : expected.entrySet()) {
                var id = entry.getKey();
                var entity = entities.get(id);
                if (entity.isRemoved() || level.getEntity(id) != entity) {
                    throw conflict(id);
                }
                var observed = EntityImage.capture(entity);
                if (!observed.equals(entry.getValue())) {
                    throw conflict(id);
                }
            }
        }

        private static void undoStep(Throwable failure, Runnable step) {
            try {
                step.run();
            } catch (RuntimeException | Error recoveryFailure) {
                if (recoveryFailure != failure) {
                    failure.addSuppressed(recoveryFailure);
                }
            }
        }
    }
}
