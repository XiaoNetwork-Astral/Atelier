package me.bluefunny.atelier.camera;

import net.minecraft.world.phys.Vec3;

/** Rotation from camera-local +X (right), +Y (up), -Z (forward) into the Minecraft world. */
public record Orientation(Vec3 right, Vec3 up, Vec3 forward) {
    public Orientation {
        if (!unit(right) || !unit(up) || !unit(forward) || right.cross(up).dot(forward) > -0.999999999) {
            throw new IllegalArgumentException("Use an orthonormal camera rotation");
        }
    }

    private static boolean unit(Vec3 axis) {
        return Math.abs(axis.lengthSqr() - 1) < 1e-8;
    }

    public static Orientation look(Vec3 direction) {
        double length = direction.length();
        if (!Double.isFinite(length) || length < 1e-12) {
            throw new IllegalArgumentException("Camera and target must be different");
        }

        var forward = direction.scale(1 / length);
        double horizontal = Math.hypot(forward.x, forward.z);
        var right = horizontal < 1e-12
                ? new Vec3(1, 0, 0)
                : new Vec3(-forward.z / horizontal, 0, forward.x / horizontal);
        return new Orientation(right, right.cross(forward), forward);
    }

    public static Orientation minecraft(double yaw, double pitch, double roll) {
        double y = Math.toRadians(yaw);
        double p = Math.toRadians(pitch);
        double r = Math.toRadians(roll);
        var forward = new Vec3(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p));
        var right = new Vec3(-Math.cos(y), 0, -Math.sin(y));
        var up = right.cross(forward);
        return new Orientation(right.scale(Math.cos(r)).add(up.scale(Math.sin(r))),
                up.scale(Math.cos(r)).subtract(right.scale(Math.sin(r))), forward);
    }
}
