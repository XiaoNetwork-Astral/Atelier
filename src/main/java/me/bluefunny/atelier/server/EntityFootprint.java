package me.bluefunny.atelier.server;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.edit.ObservedBlock;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Anchor, collision footprint and visible display position are distinct authorization targets. */
final class EntityFootprint {
    private final ServerPlayer player;
    private final ServerLevel level;
    private final String scope;
    private final BiConsumer<String, SectionCells> scopeCheck;
    private final SectionCells writes = new SectionCells();
    private final Map<BlockPos, ObservedBlock.Version> original;
    private final Map<BlockPos, ObservedBlock.Version> seen = new HashMap<>();
    private BlockBox extent;
    private Set<BlockBox> marked;

    EntityFootprint(ServerPlayer player, String scope, BiConsumer<String, SectionCells> scopeCheck,
            Map<BlockPos, ObservedBlock.Version> original) {
        this.player = player;
        this.level = WorkOrigin.level(player);
        this.scope = scope;
        this.scopeCheck = scopeCheck;
        this.original = original;
    }

    static void requireLoaded(ServerLevel level, BlockBox area) {
        for (int x = area.min().getX() >> 4; x <= area.max().getX() >> 4; x++) {
            for (int z = area.min().getZ() >> 4; z <= area.max().getZ() >> 4; z++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) {
                    throw new IllegalStateException(
                            "Entity operation requires all source and destination chunks loaded.");
                }
            }
        }
    }

    private static BlockBox extent(Entity entity) {
        if (MarkerArea.isMarker(entity)) {
            var area = MarkerArea.read(entity);
            if (area == null) {
                throw new IllegalArgumentException("Not an Atelier marker region");
            }
            return area.box();
        }
        var box = entity.getBoundingBox();
        var origin = entity.blockPosition();
        return BlockBox.of(BlockPos.containing(box.minX, box.minY, box.minZ),
                BlockPos.containing(box.maxX > box.minX ? Math.nextDown(box.maxX) : box.maxX,
                        box.maxY > box.minY ? Math.nextDown(box.maxY) : box.maxY,
                        box.maxZ > box.minZ ? Math.nextDown(box.maxZ) : box.maxZ))
                .include(origin);
    }

    private static BlockPos visual(Entity entity) {
        if (DisplayEdits.isDisplay(entity)) {
            var config = DisplayEdits.describe(entity).getAsJsonObject("config");
            if (config.has("translation")) {
                Vec3 translation = EntityWork.vector(config.getAsJsonArray("translation"));
                var rotation = translation.xRot((float) Math.toRadians(-entity.getXRot()))
                        .yRot((float) Math.toRadians(-entity.getYRot()));
                return BlockPos.containing(entity.position().add(rotation));
            }
        }
        return entity.blockPosition();
    }

    static BlockBox readable(ServerPlayer player, Entity entity) {
        var area = extent(entity);
        WorldSurvey.checkRegion(player, area);
        requireLoaded(WorkOrigin.level(player), area);
        var at = visual(entity);
        if (!area.contains(at)) {
            var point = BlockBox.of(at, at);
            WorldSurvey.checkRegion(player, point);
            requireLoaded(WorkOrigin.level(player), point);
        }
        return area;
    }

    void read(Entity entity) {
        visit(entity, false);
    }

    void write(Entity entity) {
        visit(entity, true);
    }

    private void visit(Entity entity, boolean writable) {
        var area = readable(player, entity);
        if (MarkerArea.isMarker(entity)) {
            if (writable) {
                marker(area);
            }
            return;
        }
        if (!WorldSurvey.fitsWindow(area, 4096)) {
            throw new IllegalArgumentException("The entity footprint is too large to edit.");
        }
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            watch(pos.immutable(), writable);
        }
        var visual = visual(entity);
        if (!area.contains(visual)) {
            watch(visual, writable);
        }
        if (entity instanceof HangingEntity hanging) {
            var support = hanging.getDirection().getOpposite();
            var backing = BlockBox.of(area.min().relative(support), area.max().relative(support));
            WorldSurvey.checkRegion(player, backing);
            requireLoaded(level, backing);
            for (var pos : BlockPos.betweenClosed(backing.min(), backing.max())) {
                watch(pos.immutable(), false);
            }
        }
    }

    private void marker(BlockBox area) {
        // The geometry is protected in full. A marker has no supporting blocks or collision footprint.
        if (marked == null) {
            marked = new HashSet<>();
        }
        if (!marked.add(area)) {
            return;
        }
        for (var pos : BlockPos.betweenClosed(area.min(), area.max())) {
            if (writes.add(pos) && !NativeBatch.mayEdit(player, pos)) {
                throw new IllegalStateException("Cannot edit marker region at " + pos.toShortString());
            }
        }
        extent = extent == null ? area : extent.include(area.min()).include(area.max());
    }

    private void watch(BlockPos pos, boolean writable) {
        if (writable && writes.add(pos)) {
            if (!NativeBatch.mayEdit(player, pos)) {
                throw new IllegalStateException("Cannot edit entity at " + pos.toShortString());
            }
            extent = extent == null ? BlockBox.of(pos) : extent.include(pos);
        }
        if (seen.containsKey(pos)) {
            return;
        }
        if (seen.size() >= 16384) {
            throw new IllegalArgumentException("Entity footprint exceeds 16384 cells.");
        }
        if (original != null) {
            var version = original.get(pos);
            if (version == null || !version.current(pos)) {
                throw new IllegalStateException("Entity support or destination changed. Request a new preview.");
            }
            seen.put(pos, version);
        } else {
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            seen.put(pos, ObservedBlock.version(chunk, pos));
        }
    }

    void validate(EntityChanges changes) {
        if (original != null && seen.size() != original.size()) {
            throw new IllegalStateException("Entity footprint changed during approval.");
        }
        scopeCheck.accept(scope, writes);
        for (var image : changes.after().values()) {
            var old = changes.before().get(image.id());
            if (image.equals(old)) {
                continue;
            }
            var target = image.detached(level);
            if (DisplayEdits.isDisplay(target) || MarkerArea.isMarker(target)) {
                continue;
            }
            if (target instanceof HangingEntity hanging) {
                if (!hanging.survives()) {
                    throw new IllegalStateException("Hanging entity lacks support or overlaps another hanging entity.");
                }
            } else if (old == null || !old.position().equals(image.position())) {
                var box = target.getBoundingBox();
                var halo = BlockBox.of(BlockPos.containing(box.minX - 1, box.minY - 1, box.minZ - 1),
                        BlockPos.containing(box.maxX + 1, box.maxY + 1, box.maxZ + 1));
                WorldSurvey.checkRegion(player, halo);
                requireLoaded(level, halo);
                if (level.getBlockCollisions(target, box).iterator().hasNext()
                        || !level.getEntities(target, box, e -> e.isAlive() && !e.isSpectator()
                                && !DisplayEdits.isDisplay(e) && !MarkerArea.isMarker(e)
                                && (!changes.before().containsKey(e.getUUID())
                                        || changes.before().get(e.getUUID()).equals(changes.after().get(e.getUUID()))))
                                .isEmpty()) {
                    throw new IllegalStateException("Entity destination is obstructed.");
                }
            }
        }
    }

    BlockBox bounds() {
        return extent;
    }

    Map<BlockPos, ObservedBlock.Version> blocks() {
        return seen;
    }
}
