package me.bluefunny.atelier.mixin;

import java.util.Map;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moulberry.axiom.packets.AxiomServerboundSetBlock;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.edit.PlayerEdit;

@Mixin(value = AxiomServerboundSetBlock.class, remap = false)
abstract class AxiomPlayerEditMixin {
    @Shadow(remap = false)
    @Final
    private Map<BlockPos, BlockState> blocks;

    @WrapMethod(method = "handle", remap = false)
    private void recordEdit(MinecraftServer server, ServerPlayer player, Operation<Void> original) {
        PlayerEdit.by(player.getUUID(), blocks.keySet(), () -> original.call(server, player));
    }
}
