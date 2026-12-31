package me.bluefunny.atelier.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import me.bluefunny.atelier.edit.BlockRevisions;

@Mixin(BlockEntity.class)
public abstract class BlockEntityRevisionMixin {
    @Inject(method = "setChanged()V", at = @At("TAIL"))
    private void atelier$recordRevision(CallbackInfo callback) {
        BlockEntity blockEntity = (BlockEntity) (Object) this;
        if (!(blockEntity.getLevel() instanceof ServerLevel level) || blockEntity.isRemoved()) {
            return;
        }

        var pos = blockEntity.getBlockPos();
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        // A detached entity can still reference the level; do not materialize pending entities here.
        if (chunk != null && chunk.getBlockEntities().get(pos) == blockEntity) {
            BlockRevisions.contentsChanged(level, pos);
        }
    }
}
