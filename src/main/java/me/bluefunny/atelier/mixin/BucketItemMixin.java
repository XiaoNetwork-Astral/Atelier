package me.bluefunny.atelier.mixin;

import java.util.Set;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.BucketPickup;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import me.bluefunny.atelier.edit.PlayerEdit;

@Mixin(BucketItem.class)
abstract class BucketItemMixin {
    @WrapOperation(method = "use", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/BucketPickup;"
            + "pickupBlock(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/level/LevelAccessor;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/item/ItemStack;"))
    private ItemStack atelier$recordPickup(BucketPickup pickup, LivingEntity user, LevelAccessor level, BlockPos pos,
            BlockState state, Operation<ItemStack> original) {
        if (user instanceof ServerPlayer player) {
            return PlayerEdit.by(player.getUUID(), Set.of(pos.immutable()),
                    () -> original.call(pickup, user, level, pos, state));
        }

        return original.call(pickup, user, level, pos, state);
    }

    @WrapMethod(method = "emptyContents")
    private boolean atelier$recordPour(LivingEntity user, Level level, BlockPos pos, BlockHitResult hit,
            Operation<Boolean> original) {
        if (user instanceof ServerPlayer player) {
            // Vanilla can retry at the adjacent position, which gets its own scope on the recursive call.
            return PlayerEdit.by(player.getUUID(), Set.of(pos.immutable()), () -> original.call(user, level, pos, hit));
        }
        return original.call(user, level, pos, hit);
    }
}
