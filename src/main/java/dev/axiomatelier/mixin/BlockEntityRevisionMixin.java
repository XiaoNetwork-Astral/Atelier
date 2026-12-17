package dev.axiomatelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import dev.axiomatelier.edit.BlockRevisions;

@Mixin(BlockEntity.class)
public abstract class BlockEntityRevisionMixin {
    @Inject(method = "setChanged()V", at = @At("TAIL"))
    private void atelier$recordRevision(CallbackInfo callback) {
        BlockEntity blockEntity = (BlockEntity) (Object) this;
        if (blockEntity.getLevel() instanceof ServerLevel level) {
            BlockRevisions.contentsChanged(level, blockEntity.getBlockPos());
        }
    }
}
