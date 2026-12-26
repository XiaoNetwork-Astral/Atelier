package me.bluefunny.atelier.mixin;

import java.util.HashSet;
import java.util.Set;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.PlayerEdit;

@Mixin(BlockItem.class)
abstract class BlockItemPlacementMixin {
    @WrapOperation(method = "place", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/BlockItem;placeBlock(Lnet/minecraft/world/item/context/BlockPlaceContext;"
            + "Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean atelier$recordPlacement(BlockItem item, BlockPlaceContext context, BlockState state,
            Operation<Boolean> original) {
        if (PlayerEdit.author() == null) {
            return original.call(item, context, state);
        }

        BlockPos pos = context.getClickedPos();
        Set<BlockPos> targets = new HashSet<>();
        targets.add(pos.immutable());
        BlockPos partner = BlockLinks.partner(pos, state);
        if (partner != null) {
            targets.add(partner);
        }

        var previous = context.getLevel().getBlockState(pos);
        BlockPos oldPartner = BlockLinks.partner(pos, previous);
        if (oldPartner != null && BlockLinks.paired(pos, previous, oldPartner,
                context.getLevel().getBlockState(oldPartner))) {
            targets.add(oldPartner);
        }
        // Keep the placement targets through setPlacedBy. The clicked block may only be a reference.
        PlayerEdit.retarget(targets);
        return original.call(item, context, state);
    }
}
