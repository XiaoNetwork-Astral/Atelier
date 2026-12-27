package me.bluefunny.atelier.network;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Match the horizontal chunk radius, including tall builds in the same column. */
public final class ProjectionRange {
    // Largest radius exposed by Voxy (64 top-level cells of 512 blocks each).
    public static final int MAX_OVERVIEW = 32768;

    private ProjectionRange() {
    }

    public static int blocks(int chunks) {
        return 16 * Math.clamp(chunks, 2, 32);
    }

    public static double horizontalSquared(AABB box, Vec3 camera) {
        double x = Math.max(0, Math.max(box.minX - camera.x, camera.x - box.maxX));
        double z = Math.max(0, Math.max(box.minZ - camera.z, camera.z - box.maxZ));
        return x * x + z * z;
    }
}
