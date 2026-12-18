package me.bluefunny.atelier.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;

final class PreviewGeometry {
    private static final Direction.Axis[] AXES = Direction.Axis.values();
    private PreviewGeometry() {
    }

    static AABB slice(AABB box, Direction direction, double from, double to) {
        Direction.Axis axis = direction.getAxis();
        double start = forward(direction) ? from : 1 - to;
        double end = forward(direction) ? to : 1 - from;
        double min = box.min(axis) + start * (box.max(axis) - box.min(axis));
        double max = box.min(axis) + end * (box.max(axis) - box.min(axis));
        return switch (axis) {
            case X -> new AABB(min, box.minY, box.minZ, max, box.maxY, box.maxZ);
            case Y -> new AABB(box.minX, min, box.minZ, box.maxX, max, box.maxZ);
            case Z -> new AABB(box.minX, box.minY, min, box.maxX, box.maxY, max);
        };
    }

    static void dashedBox(PoseStack poses, VertexConsumer buffer, AABB box, float red, float green, float blue,
            float alpha) {
        for (int axis = 0; axis < 3; axis++) {
            Direction.Axis t = AXES[axis];
            Direction.Axis u = AXES[(axis + 1) % 3];
            Direction.Axis v = AXES[(axis + 2) % 3];
            double length = box.max(t) - box.min(t);
            int count = Math.clamp((int) Math.ceil(length / 3), 1, 8);
            double dash = length / (count + (count - 1) * 0.6);
            for (int corner = 0; corner < 4; corner++) {
                float first = (float) ((corner & 1) == 0 ? box.min(u) : box.max(u));
                float second = (float) ((corner & 2) == 0 ? box.min(v) : box.max(v));
                for (int i = 0; i < count; i++) {
                    float start = (float) (box.min(t) + i * dash * 1.6);
                    float end = (float) (box.min(t) + i * dash * 1.6 + dash);
                    lineVertex(poses, buffer, axis, start, first, second, red, green, blue, alpha);
                    lineVertex(poses, buffer, axis, end, first, second, red, green, blue, alpha);
                }
            }
        }
    }

    // Clip to a fixed distance even for huge regions. Both faces can be ahead of an inside camera.
    static void grid(PoseStack poses, VertexConsumer out, AABB box, float r, float g, float b, float opacity) {
        for (int axis = 0; axis < 3; axis++) {
            var t = AXES[axis];
            float start = (float) Math.max(-14, box.min(t));
            float end = (float) Math.min(14, box.max(t));
            if (end <= start)
                continue;
            for (int side = 1; side <= 2; side++) {
                var normal = AXES[(axis + side) % 3];
                var across = AXES[(axis + 3 - side) % 3];
                for (int face = 0; face < 2; face++) {
                    boolean lower = face == 0;
                    if (!box.contains(0, 0, 0) && lower != (Math.abs(box.min(normal)) <= Math.abs(box.max(normal))))
                        continue;
                    float plane = (float) (lower ? box.min(normal) : box.max(normal));
                    float alpha = opacity * (1 - Math.abs(plane) / 14);
                    if (alpha <= 0)
                        continue;
                    double first = box.min(across) + .014;
                    int from = Math.max(1, (int) Math.ceil(-14 - first));
                    int to = (int) Math.floor(Math.min(14, box.max(across) - .5) - first);
                    for (int i = from; i <= to; i++) {
                        float tick = (float) (first + i);
                        float u = side == 1 ? plane : tick, v = side == 1 ? tick : plane;
                        lineVertex(poses, out, axis, start, u, v, r, g, b, alpha);
                        lineVertex(poses, out, axis, end, u, v, r, g, b, alpha);
                    }
                }
            }
        }
    }

    private static void lineVertex(PoseStack poses, VertexConsumer buffer, int axis, float t, float u, float v,
            float red, float green, float blue, float alpha) {
        float x = axis == 0 ? t : axis == 1 ? v : u;
        float y = axis == 0 ? u : axis == 1 ? t : v;
        float z = axis == 0 ? v : axis == 1 ? u : t;
        buffer.addVertex(poses.last(), x, y, z).setColor(red, green, blue, alpha)
                .setNormal(poses.last(), axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0);
    }

    private static boolean forward(Direction direction) {
        return direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
    }

    // Encode the three local surface coordinates and the placement time in POSITION_COLOR.
    static void dissolve(PoseStack poses, VertexConsumer out, AABB shape, Direction direction, double progress) {
        for (int axis = 0; axis < 3; axis++) {
            Direction.Axis normal = AXES[axis], u = AXES[(axis + 1) % 3], v = AXES[(axis + 2) % 3];
            for (int side = 0; side < 2; side++) {
                float t = (float) (side == 0 ? shape.min(normal) - .003 : shape.max(normal) + .003);
                for (int corner = 0; corner < 4; corner++) {
                    float a = (float) (corner == 0 || corner == 3 ? shape.min(u) : shape.max(u));
                    float b = (float) (corner < 2 ? shape.min(v) : shape.max(v));
                    float x = axis == 0 ? t : axis == 1 ? b : a;
                    float y = axis == 0 ? a : axis == 1 ? t : b;
                    float z = axis == 0 ? b : axis == 1 ? a : t;
                    float along = switch (direction.getAxis()) {
                        case X -> x;
                        case Y -> y;
                        case Z -> z;
                    };
                    out.addVertex(poses.last(), x, y, z).setColor(
                            Math.clamp(forward(direction) ? along : 1 - along, 0f, 1f),
                            Math.clamp(a, 0f, 1f), Math.clamp(b, 0f, 1f), (float) progress);
                }
            }
        }
    }

    static void boxFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha) {
        boxFaces(p, b, a, r, g, blue, alpha, false);
    }

    static void regionFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha) {
        // Camera-relative box. Draw only the entry faces so each ray receives the tint once.
        boxFaces(p, b, a, r, g, blue, alpha, !a.contains(net.minecraft.world.phys.Vec3.ZERO));
    }

    private static void boxFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha,
            boolean frontOnly) {
        float x = (float) a.minX, y = (float) a.minY, z = (float) a.minZ;
        float endX = (float) a.maxX, endY = (float) a.maxY, endZ = (float) a.maxZ;
        if (!frontOnly || z > 0)
            face(p, b, x, y, z, endX, y, z, endX, endY, z, x, endY, z, r, g, blue, alpha);
        if (!frontOnly || endZ < 0)
            face(p, b, x, y, endZ, endX, y, endZ, endX, endY, endZ, x, endY, endZ, r, g, blue, alpha);
        if (!frontOnly || x > 0)
            face(p, b, x, y, z, x, y, endZ, x, endY, endZ, x, endY, z, r, g, blue, alpha);
        if (!frontOnly || endX < 0)
            face(p, b, endX, y, z, endX, y, endZ, endX, endY, endZ, endX, endY, z, r, g, blue, alpha);
        if (!frontOnly || y > 0)
            face(p, b, x, y, z, endX, y, z, endX, y, endZ, x, y, endZ, r, g, blue, alpha);
        if (!frontOnly || endY < 0)
            face(p, b, x, endY, z, endX, endY, z, endX, endY, endZ, x, endY, endZ, r, g, blue, alpha);
    }

    static void face(PoseStack p, VertexConsumer b, float x1, float y1, float z1, float x2, float y2, float z2,
            float x3, float y3, float z3, float x4, float y4, float z4, float r, float g, float blue, float alpha) {
        b.addVertex(p.last(), x1, y1, z1).setColor(r, g, blue, alpha);
        b.addVertex(p.last(), x2, y2, z2).setColor(r, g, blue, alpha);
        b.addVertex(p.last(), x3, y3, z3).setColor(r, g, blue, alpha);
        b.addVertex(p.last(), x4, y4, z4).setColor(r, g, blue, alpha);
    }
}
