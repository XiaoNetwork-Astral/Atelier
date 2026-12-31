package me.bluefunny.atelier.test.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.server.NbtLoadProbe;

@Mixin(targets = "me.bluefunny.atelier.server.NbtTrial", remap = false)
abstract class TestNbtLoadTrialMixin {
    @Inject(method = "tickEntity", at = @At("HEAD"))
    private void atelier$trialTick(BlockEntityType<?> type, BlockEntity entity, BlockPos pos, BlockState state,
            CallbackInfo ci) {
        NbtLoadProbe.trialTick(entity, pos, state);
    }
}
