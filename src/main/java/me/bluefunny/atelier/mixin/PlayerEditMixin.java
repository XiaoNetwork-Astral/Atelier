package me.bluefunny.atelier.mixin;

import java.util.HashSet;
import java.util.Set;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;

import me.bluefunny.atelier.edit.BlockLinks;
import me.bluefunny.atelier.edit.PlayerEdit;

@Mixin(ServerPlayerGameMode.class)
abstract class PlayerEditMixin {
    @Shadow
    @Final
    protected ServerPlayer player;

    @WrapMethod(method = "destroyBlock")
    private boolean recordBreak(BlockPos pos, Operation<Boolean> original) {
        Set<BlockPos> positions = new HashSet<>();
        addExisting(positions, player.level(), pos);
        return PlayerEdit.by(player.getUUID(), positions, () -> original.call(pos));
    }

    @WrapMethod(method = "useItemOn")
    private InteractionResult recordInteraction(ServerPlayer source, Level level, ItemStack stack,
            InteractionHand hand, BlockHitResult hit, Operation<InteractionResult> original) {
        Set<BlockPos> positions = new HashSet<>();
        addExisting(positions, level, hit.getBlockPos());
        return PlayerEdit.by(source.getUUID(), positions, () -> original.call(source, level, stack, hand, hit));
    }

    @org.spongepowered.asm.mixin.Unique
    private static void addExisting(Set<BlockPos> positions, Level level, BlockPos pos) {
        positions.add(pos.immutable());
        var state = level.getBlockState(pos);
        BlockPos partner = BlockLinks.partner(pos, state);
        if (partner != null && BlockLinks.paired(pos, state, partner, level.getBlockState(partner))) {
            positions.add(partner.immutable());
        }
    }
}
