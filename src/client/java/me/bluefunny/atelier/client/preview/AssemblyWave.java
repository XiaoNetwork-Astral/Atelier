package me.bluefunny.atelier.client.preview;

import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** One oblique wave in block space. Only acknowledged edits enter the renderer. */
final class AssemblyWave {
    private final Vec3 axis;
    private final double origin;
    private final long epoch;
    private final double nanosPerBlock;
    final long duration;

    AssemblyWave(List<Preview.Cell> cells, AABB bounds, long now) {
        var first = cells.getFirst().pos;
        var last = cells.getLast().pos;
        if (bounds == null)
            bounds = new AABB(first).minmax(new AABB(last));
        Vec3 delta = Vec3.atLowerCornerOf(last.subtract(first));
        if (delta.lengthSqr() < .01)
            delta = new Vec3(0, 1, 0);
        axis = delta.normalize().add(.14, .22, .09).normalize();
        double length = Math.abs(axis.x) * bounds.getXsize() + Math.abs(axis.y) * bounds.getYsize()
                + Math.abs(axis.z) * bounds.getZsize();
        origin = axis.dot(bounds.getCenter()) - .5 * length;
        epoch = now;
        nanosPerBlock = Math.clamp(1_600_000_000d / (length + 2.6), 12_000_000d, 240_000_000d);
        duration = (long) (nanosPerBlock * 2.6);
    }

    long start(BlockPos pos, long now) {
        long at = epoch + (long) ((axis.dot(Vec3.atCenterOf(pos)) - origin) * nanosPerBlock);
        // Keep late acknowledgements visible without restarting the wave at a packet boundary.
        return Math.clamp(at, now, now + 1_650_000_000L);
    }

    void emit(PoseStack poses, VertexConsumer out, BlockPos pos, BakedQuad quad, double progress, float strength) {
        var data = quad.vertices();
        var normal = quad.direction();
        for (int i = 0; i < data.length; i += 8) {
            float x = Float.intBitsToFloat(data[i]), y = Float.intBitsToFloat(data[i + 1]),
                    z = Float.intBitsToFloat(data[i + 2]);
            double along = (x - .5) * axis.x + (y - .5) * axis.y + (z - .5) * axis.z;
            // Store a signed distance and two periodic, world-anchored noise coordinates.
            float edge = (float) (.5 + (along + 1.3 - progress * 2.6) / 4.5);
            float u = ((Math.floorMod(pos.getX() + pos.getZ(), 8) + x + z + 1) / 12f);
            float v = ((Math.floorMod(pos.getY() - pos.getZ(), 8) + y - z + 2) / 12f);
            out.addVertex(poses.last(), x + normal.getStepX() * .002f, y + normal.getStepY() * .002f,
                    z + normal.getStepZ() * .002f)
                    .setUv(Float.intBitsToFloat(data[i + 4]), Float.intBitsToFloat(data[i + 5]))
                    .setColor(edge, u, v, strength);
        }
    }
}
