package dev.axiomatelier.client.preview;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;

final class PreviewGeometry {
    private static final Direction.Axis[] AXES = Direction.Axis.values();
    private static final float MILK_RED = 0.94f;
    private static final float MILK_GREEN = 0.97f;
    private static final float MILK_BLUE = 1f;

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

    private static void lineVertex(PoseStack poses, VertexConsumer buffer, int axis, float t, float u, float v,
            float red, float green, float blue, float alpha) {
        float x = axis == 0 ? t : axis == 1 ? v : u;
        float y = axis == 0 ? u : axis == 1 ? t : v;
        float z = axis == 0 ? v : axis == 1 ? u : t;
        buffer.addVertex(poses.last(), x, y, z).setColor(red, green, blue, alpha)
                .setNormal(poses.last(), axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0);
    }

    static void band(PoseStack poses, VertexConsumer buffer, AABB shape, Direction direction, double from, double to,
            double front) {
        int axis = direction.getAxis().ordinal();
        Direction.Axis u = AXES[(axis + 1) % 3];
        Direction.Axis v = AXES[(axis + 2) % 3];
        double center = forward(direction) ? front : 1 - front;
        double min = Math.max(shape.min(direction.getAxis()), forward(direction) ? from : 1 - to);
        double max = Math.min(shape.max(direction.getAxis()), forward(direction) ? to : 1 - from);
        float low = (float) Math.max(min, center - Preview.BAND_RADIUS);
        float high = (float) Math.min(max, center + Preview.BAND_RADIUS);
        if (high <= low) {
            return;
        }
        float u0 = (float) shape.min(u) - 0.002f;
        float u1 = (float) shape.max(u) + 0.002f;
        float v0 = (float) shape.min(v) - 0.002f;
        float v1 = (float) shape.max(v) + 0.002f;
        float middle = (float) Math.clamp(center, low, high);
        float alphaLow = intensity(low, center);
        float alphaHigh = intensity(high, center);
        float alphaMiddle = intensity(middle, center);
        if (middle > low) {
            bandSides(poses, buffer, axis, low, middle, u0, u1, v0, v1, alphaLow, alphaMiddle);
        }
        if (high > middle) {
            bandSides(poses, buffer, axis, middle, high, u0, u1, v0, v1, alphaMiddle, alphaHigh);
        }
        // Only the voxel shape's ends receive a cap. The traveling band's edges are on its surface.
        double actualMin = shape.min(direction.getAxis());
        double actualMax = shape.max(direction.getAxis());
        if (actualMin >= low - 0.00001 && actualMin < high) {
            bandCap(poses, buffer, axis, (float) actualMin - 0.002f, u0, u1, v0, v1, intensity(actualMin, center));
        }
        if (actualMax <= high + 0.00001 && actualMax > low) {
            bandCap(poses, buffer, axis, (float) actualMax + 0.002f, u0, u1, v0, v1, intensity(actualMax, center));
        }
    }

    private static boolean forward(Direction direction) {
        return direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
    }

    private static float intensity(double coordinate, double center) {
        return (float) (0.58 * Math.max(0, 1 - Math.abs(coordinate - center) / Preview.BAND_RADIUS));
    }

    private static void bandSides(PoseStack p, VertexConsumer b, int axis, float start, float end, float u0, float u1,
            float v0, float v1, float startAlpha, float endAlpha) {
        bandFace(p, b, axis, start, end, u0, v0, u0, v1, startAlpha, endAlpha);
        bandFace(p, b, axis, start, end, u1, v0, u1, v1, startAlpha, endAlpha);
        bandFace(p, b, axis, start, end, u0, v0, u1, v0, startAlpha, endAlpha);
        bandFace(p, b, axis, start, end, u0, v1, u1, v1, startAlpha, endAlpha);
    }

    private static void bandFace(PoseStack p, VertexConsumer b, int axis, float start, float end, float u0, float v0,
            float u1, float v1, float startAlpha, float endAlpha) {
        bandVertex(p, b, axis, start, u0, v0, startAlpha);
        bandVertex(p, b, axis, end, u0, v0, endAlpha);
        bandVertex(p, b, axis, end, u1, v1, endAlpha);
        bandVertex(p, b, axis, start, u1, v1, startAlpha);
    }

    private static void bandCap(PoseStack p, VertexConsumer b, int axis, float t, float u0, float u1, float v0,
            float v1, float alpha) {
        bandVertex(p, b, axis, t, u0, v0, alpha);
        bandVertex(p, b, axis, t, u1, v0, alpha);
        bandVertex(p, b, axis, t, u1, v1, alpha);
        bandVertex(p, b, axis, t, u0, v1, alpha);
    }

    private static void bandVertex(PoseStack p, VertexConsumer b, int axis, float t, float u, float v, float alpha) {
        float x = axis == 0 ? t : axis == 1 ? v : u;
        float y = axis == 0 ? u : axis == 1 ? t : v;
        float z = axis == 0 ? v : axis == 1 ? u : t;
        b.addVertex(p.last(), x, y, z).setColor(MILK_RED, MILK_GREEN, MILK_BLUE, alpha);
    }

    static void boxFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha) {
        float x = (float) a.minX, y = (float) a.minY, z = (float) a.minZ;
        float endX = (float) a.maxX, endY = (float) a.maxY, endZ = (float) a.maxZ;
        face(p, b, x, y, z, endX, y, z, endX, endY, z, x, endY, z, r, g, blue, alpha);
        face(p, b, x, y, endZ, endX, y, endZ, endX, endY, endZ, x, endY, endZ, r, g, blue, alpha);
        face(p, b, x, y, z, x, y, endZ, x, endY, endZ, x, endY, z, r, g, blue, alpha);
        face(p, b, endX, y, z, endX, y, endZ, endX, endY, endZ, endX, endY, z, r, g, blue, alpha);
        face(p, b, x, y, z, endX, y, z, endX, y, endZ, x, y, endZ, r, g, blue, alpha);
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
