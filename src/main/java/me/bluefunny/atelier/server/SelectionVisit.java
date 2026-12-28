package me.bluefunny.atelier.server;

import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.protocol.Values;

/** A player-only request, separate from the model tool catalog. */
final class SelectionVisit {
    private SelectionVisit() {
    }

    static JsonObject teleport(ServerPlayer player, JsonObject args) {
        if (!AtelierPermission.SELECTION_TELEPORT.allowed(player)
                || !WorkOrigin.canUseAxiom(player, AxiomPermission.PLAYER_TELEPORT) || !player.isAlive()
                || player.isPassenger() || player.isSleeping()) {
            throw new IllegalStateException("permission");
        }

        var key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(Values.required(args, "dimension")));
        var level = player.level().getServer().getLevel(key);
        if (ScratchSpace.isScratch(key) || level == null || !player.canTeleport(player.level(), level)) {
            throw new IllegalStateException("dimension");
        }

        var box = Values.box(args);
        if (!level.isInWorldBounds(box.min()) || !level.isInWorldBounds(box.max())) {
            throw new IllegalStateException("bounds");
        }
        WorkOrigin.beforeTeleport(player);
        var center = box.aabb().getCenter();
        int x = (int) Math.floor(center.x);
        int z = (int) Math.floor(center.z);
        var abilities = player.getAbilities();
        boolean hovering = player.isCreative() && abilities.mayfly && abilities.flying;
        int y = hovering ? (int) Math.floor(center.y) : box.min().getY();
        var sides = List.of(new BlockPos(x, y, box.min().getZ() - 3),
                new BlockPos(x, y, box.max().getZ() + 3),
                new BlockPos(box.min().getX() - 3, y, z),
                new BlockPos(box.max().getX() + 3, y, z),
                new BlockPos(x, box.max().getY() + 1, z));

        for (var side : sides) {
            if (!level.getWorldBorder().isWithinBounds(side)) {
                continue;
            }
            for (var pos : BlockPos.withinBoxByManhattanDistance(side, 2, 12, 2)) {
                if (!safe(level, pos, hovering)) {
                    continue;
                }

                double dx = center.x - pos.getX() - .5;
                double dz = center.z - pos.getZ() - .5;
                float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                float pitch = (float) Math.toDegrees(Math.atan2(pos.getY() + 1.62 - center.y, Math.hypot(dx, dz)));
                if (!player.teleportTo(level, pos.getX() + .5, pos.getY(), pos.getZ() + .5, Set.of(), yaw, pitch,
                        true)) {
                    throw new IllegalStateException("dimension");
                }

                player.resetFallDistance();
                player.setDeltaMovement(0, 0, 0);
                if (hovering && !abilities.flying && abilities.mayfly) {
                    abilities.flying = true;
                    player.onUpdateAbilities();
                }

                var reply = new JsonObject();
                reply.addProperty("visited", true);
                return reply;
            }
        }

        throw new IllegalStateException("unsafe");
    }

    private static boolean safe(ServerLevel level, BlockPos feet, boolean hovering) {
        var below = feet.below();
        var above = feet.above();
        if (!level.isInWorldBounds(below) || !level.isInWorldBounds(above)
                || !level.getWorldBorder().isWithinBounds(feet)) {
            return false;
        }

        var floor = level.getBlockState(below);
        if ((!hovering && !floor.isFaceSturdy(level, below, Direction.UP)) || !floor.getFluidState().isEmpty()
                || floor.is(Blocks.MAGMA_BLOCK) || floor.is(Blocks.CACTUS) || floor.is(Blocks.CAMPFIRE)
                || floor.is(Blocks.SOUL_CAMPFIRE)
                || floor.is(Blocks.POWDER_SNOW) || floor.is(Blocks.POINTED_DRIPSTONE)) {
            return false;
        }

        return level.isEmptyBlock(feet) && level.isEmptyBlock(above)
                && level.noCollision(new AABB(feet).expandTowards(0, 1, 0));
    }
}
