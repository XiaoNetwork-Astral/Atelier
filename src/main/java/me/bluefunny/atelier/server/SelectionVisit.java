package me.bluefunny.atelier.server;

import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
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
                || !AxiomServer.canUseAxiom(player, AxiomPermission.PLAYER_TELEPORT) || !player.isAlive()
                || player.isPassenger() || player.isSleeping()) {
            throw new IllegalStateException("permission");
        }

        var key = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(Values.required(args, "dimension")));
        var level = player.level().getServer().getLevel(key);
        if (ScratchSpace.isScratch(key) || level == null || !player.canTeleport(player.level(), level)) {
            throw new IllegalStateException("dimension");
        }

        var box = Values.box(args);
        if (!level.isInWorldBounds(box.min()) || !level.isInWorldBounds(box.max())) {
            throw new IllegalStateException("bounds");
        }
        var center = box.aabb().getCenter();
        int x = (int) Math.floor(center.x);
        int z = (int) Math.floor(center.z);
        var sides = List.of(new BlockPos(x, box.min().getY(), box.min().getZ() - 3),
                new BlockPos(x, box.min().getY(), box.max().getZ() + 3),
                new BlockPos(box.min().getX() - 3, box.min().getY(), z),
                new BlockPos(box.max().getX() + 3, box.min().getY(), z),
                new BlockPos(x, box.max().getY() + 1, z));

        for (var side : sides) {
            if (!level.getWorldBorder().isWithinBounds(side)) {
                continue;
            }
            for (var pos : BlockPos.withinManhattan(side, 2, 12, 2)) {
                if (!safe(level, pos)) {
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
                var reply = new JsonObject();
                reply.addProperty("visited", true);
                return reply;
            }
        }

        throw new IllegalStateException("unsafe");
    }

    private static boolean safe(ServerLevel level, BlockPos feet) {
        var below = feet.below();
        var above = feet.above();
        if (!level.isInWorldBounds(below) || !level.isInWorldBounds(above)
                || !level.getWorldBorder().isWithinBounds(feet)) {
            return false;
        }

        var floor = level.getBlockState(below);
        if (!floor.isFaceSturdy(level, below, Direction.UP) || !floor.getFluidState().isEmpty()
                || floor.is(Blocks.MAGMA_BLOCK) || floor.is(Blocks.CACTUS) || floor.is(Blocks.CAMPFIRE)
                || floor.is(Blocks.SOUL_CAMPFIRE)
                || floor.is(Blocks.POWDER_SNOW) || floor.is(Blocks.POINTED_DRIPSTONE)) {
            return false;
        }

        return level.isEmptyBlock(feet) && level.isEmptyBlock(above)
                && level.noCollision(new AABB(feet).expandTowards(0, 1, 0));
    }
}
