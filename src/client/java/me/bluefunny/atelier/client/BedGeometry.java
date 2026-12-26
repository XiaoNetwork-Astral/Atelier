package me.bluefunny.atelier.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BedBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public final class BedGeometry {
    private BedGeometry() {
    }

    public static void draw(BlockState state, BlockPos pos, PoseStack pose, VertexConsumer sink) {
        var client = Minecraft.getInstance();
        var bed = new BedBlockEntity(pos, state);
        bed.setLevel(client.level);
        var renderer = client.getBlockEntityRenderDispatcher().getRenderer(bed);
        if (renderer != null) {
            renderer.render(bed, 0, pose, type -> sink, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY, Vec3.ZERO);
        }
    }
}
