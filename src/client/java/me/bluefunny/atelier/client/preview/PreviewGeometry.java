package me.bluefunny.atelier.client.preview;

import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

public final class PreviewGeometry {
    private static final Direction.Axis[] AXES = Direction.Axis.values();
    private static final float SCRATCH_REACH = 6f;
    private static final float SCRATCH_PATCH_RADIUS = 12f;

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
        lineBox(poses, buffer, box, red, green, blue, alpha, true);
    }

    public static void lineBox(PoseStack poses, VertexConsumer buffer, AABB box, float red, float green, float blue,
            float alpha) {
        lineBox(poses, buffer, box, red, green, blue, alpha, false);
    }

    private static void lineBox(PoseStack poses, VertexConsumer buffer, AABB box, float red, float green, float blue,
            float alpha, boolean dashed) {
        int color = ARGB.colorFromFloat(alpha, red, green, blue);
        for (int axis = 0; axis < 3; axis++) {
            Direction.Axis t = AXES[axis];
            Direction.Axis u = AXES[(axis + 1) % 3];
            Direction.Axis v = AXES[(axis + 2) % 3];
            double length = box.max(t) - box.min(t);
            int count = dashed ? Math.clamp((int) Math.ceil(length / 3), 1, 8) : 1;
            double dash = length / (count + (count - 1) * 0.6);

            for (int corner = 0; corner < 4; corner++) {
                float first = (float) ((corner & 1) == 0 ? box.min(u) : box.max(u));
                float second = (float) ((corner & 2) == 0 ? box.min(v) : box.max(v));
                for (int i = 0; i < count; i++) {
                    float start = (float) (box.min(t) + i * dash * 1.6);
                    float end = (float) (box.min(t) + i * dash * 1.6 + dash);
                    lineVertex(poses, buffer, axis, start, first, second, color);
                    lineVertex(poses, buffer, axis, end, first, second, color);
                }
            }
        }
    }

    static void adjustmentEdges(PoseStack poses, VertexConsumer out, AABB current, AABB proposed,
            double range, float red, float green, float blue, float opacity) {
        int color = ARGB.colorFromFloat(opacity, red, green, blue);
        for (int axis = 0; axis < 3; axis++) {
            var t = AXES[axis];
            var u = AXES[(axis + 1) % 3];
            var v = AXES[(axis + 2) % 3];
            double from = Math.max(-range, proposed.min(t));
            double to = Math.min(range, proposed.max(t));
            for (int corner = 0; corner < 4; corner++) {
                double first = (corner & 1) == 0 ? proposed.min(u) : proposed.max(u);
                double second = (corner & 2) == 0 ? proposed.min(v) : proposed.max(v);
                boolean common = (first == current.min(u) || first == current.max(u))
                        && (second == current.min(v) || second == current.max(v));
                if (common) {
                    dashSpan(poses, out, axis, from, Math.min(to, current.min(t)), first, second, color);
                    dashSpan(poses, out, axis, Math.max(from, current.max(t)), to, first, second, color);
                } else {
                    dashSpan(poses, out, axis, from, to, first, second, color);
                }
            }
        }
    }

    private static void dashSpan(PoseStack poses, VertexConsumer out, int axis, double from, double to,
            double u, double v, int color) {
        double span = to - from;
        if (span < .005) {
            return;
        }

        int count = Math.clamp((int) Math.ceil(span / 2), 2, 24);
        double dash = span / (count + (count - 1) * .65);
        for (int i = 0; i < count; i++) {
            double start = from + i * dash * 1.65;
            lineVertex(poses, out, axis, (float) start, (float) u, (float) v, color);
            lineVertex(poses, out, axis, (float) (start + dash), (float) u, (float) v, color);
        }
    }

    static void adjustmentFaces(PoseStack poses, VertexConsumer out, AABB current, AABB proposed,
            float red, float green, float blue, float alpha) {
        int color = ARGB.colorFromFloat(alpha, red, green, blue);
        boolean inside = proposed.contains(Vec3.ZERO);
        for (int axis = 0; axis < 3; axis++) {
            var t = AXES[axis];
            var u = AXES[(axis + 1) % 3];
            var v = AXES[(axis + 2) % 3];
            double u0 = proposed.min(u);
            double u1 = proposed.max(u);
            double v0 = proposed.min(v);
            double v1 = proposed.max(v);
            for (int side = 0; side < 2; side++) {
                double plane = side == 0 ? proposed.min(t) : proposed.max(t);
                if (!inside && (side == 0 ? plane <= 0 : plane >= 0)) {
                    continue;
                }

                double left = Math.max(u0, current.min(u));
                double right = Math.min(u1, current.max(u));
                double bottom = Math.max(v0, current.min(v));
                double top = Math.min(v1, current.max(v));
                double surface = plane + (side == 0 ? -.012 : .012);
                if ((side == 0
                        ? plane < current.min(t) || plane >= current.max(t)
                        : plane <= current.min(t) || plane > current.max(t)) || left >= right || bottom >= top) {
                    regionFace(poses, out, axis, surface, u0, u1, v0, v1, color);
                    continue;
                }

                // Cut the retained rectangle out of this exterior face, without adding internal seams.
                regionFace(poses, out, axis, surface, u0, left, v0, v1, color);
                regionFace(poses, out, axis, surface, right, u1, v0, v1, color);
                regionFace(poses, out, axis, surface, left, right, v0, bottom, color);
                regionFace(poses, out, axis, surface, left, right, top, v1, color);
            }
        }
    }

    private static void regionFace(PoseStack poses, VertexConsumer out, int axis, double plane,
            double u0, double u1, double v0, double v1, int color) {
        if (u1 <= u0 || v1 <= v0) {
            return;
        }

        faceVertex(poses, out, axis, (float) plane, (float) u0, (float) v0, color);
        faceVertex(poses, out, axis, (float) plane, (float) u1, (float) v0, color);
        faceVertex(poses, out, axis, (float) plane, (float) u1, (float) v1, color);
        faceVertex(poses, out, axis, (float) plane, (float) u0, (float) v1, color);
    }

    record Guide(Vec3 from, Vec3 to, int axis, long blocks, float opacity) {
    }

    static void adjustmentGuides(AABB current, AABB proposed, AABB original, AABB target,
            float opacity, List<Guide> out) {
        for (int axis = 0; axis < 3; axis++) {
            var t = AXES[axis];
            var u = AXES[(axis + 1) % 3];
            var v = AXES[(axis + 2) % 3];
            double du = Math.max(proposed.min(u), -proposed.max(u));
            double dv = Math.max(proposed.min(v), -proposed.max(v));
            double across = (proposed.min(u) + proposed.max(u)) * .5;
            double height = (proposed.min(v) + proposed.max(v)) * .5;
            if (du >= dv) {
                across = proposed.min(u) >= -proposed.max(u) ? proposed.min(u) - .025 : proposed.max(u) + .025;
            } else {
                height = proposed.min(v) >= -proposed.max(v) ? proposed.min(v) - .025 : proposed.max(v) + .025;
            }

            for (int side = 0; side < 2; side++) {
                double from = side == 0 ? current.min(t) : current.max(t);
                double to = side == 0 ? proposed.min(t) : proposed.max(t);
                long blocks = Math.round(side == 0 ? original.min(t) - target.min(t) : target.max(t) - original.max(t));
                if (blocks != 0 && Math.abs(to - from) >= .015) {
                    out.add(new Guide(point(axis, from, across, height), point(axis, to, across, height),
                            axis, blocks, opacity));
                }
            }
        }
    }

    static void adjustmentArrow(PoseStack poses, VertexConsumer out, Guide guide, float red, float green, float blue) {
        var from = guide.from;
        var to = guide.to;
        float x = (float) to.x;
        float y = (float) to.y;
        float z = (float) to.z;
        float dx = (float) (to.x - from.x);
        float dy = (float) (to.y - from.y);
        float dz = (float) (to.z - from.z);
        float length = Math.abs(dx + dy + dz);
        float head = Math.min(.55f, length * .35f);
        float bx = x - dx * head / length;
        float by = y - dy * head / length;
        float bz = z - dz * head / length;
        int color = ARGB.colorFromFloat(guide.opacity, red, green, blue);
        arrowLine(poses, out, (float) from.x, (float) from.y, (float) from.z, x, y, z, color);
        for (int axis = 0; axis < 3; axis++) {
            if (axis != guide.axis) {
                for (int sign = -1; sign <= 1; sign += 2) {
                    float wing = sign * head * .55f;
                    arrowLine(poses, out, bx + (axis == 0 ? wing : 0), by + (axis == 1 ? wing : 0),
                            bz + (axis == 2 ? wing : 0), x, y, z, color);
                }
            }
        }
    }

    private static void arrowLine(PoseStack poses, VertexConsumer out, float x, float y, float z,
            float endX, float endY, float endZ, int color) {
        float nx = endX - x;
        float ny = endY - y;
        float nz = endZ - z;
        float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length == 0) {
            return;
        }

        out.addVertex(poses.last(), x, y, z).setColor(color)
                .setNormal(poses.last(), nx / length, ny / length, nz / length);
        out.addVertex(poses.last(), endX, endY, endZ).setColor(color)
                .setNormal(poses.last(), nx / length, ny / length, nz / length);
    }

    private static Vec3 point(int axis, double t, double u, double v) {
        return new Vec3(axis == 0 ? t : axis == 1 ? v : u,
                axis == 0 ? u : axis == 1 ? t : v, axis == 0 ? v : axis == 1 ? u : t);
    }

    private static VertexConsumer faceVertex(PoseStack poses, VertexConsumer out, int axis,
            float t, float u, float v, int color) {
        float x = axis == 0 ? t : axis == 1 ? v : u;
        float y = axis == 0 ? u : axis == 1 ? t : v;
        float z = axis == 0 ? v : axis == 1 ? u : t;
        return out.addVertex(poses.last(), x, y, z).setColor(color);
    }

    static float gridInterior(AABB box, Vec3 camera) {
        double depth = Math.min(Math.min(camera.x - box.minX, box.maxX - camera.x),
                Math.min(Math.min(camera.y - box.minY, box.maxY - camera.y),
                        Math.min(camera.z - box.minZ, box.maxZ - camera.z)));
        return (float) Math.clamp(2 * depth, 0, 1);
    }

    // Bound work by view distance. Keep the full vertical extent of the dimension.
    static void grid(PoseStack poses, VertexConsumer out, AABB box, int range, float r, float g, float b,
            float opacity) {
        float interior = gridInterior(box, Vec3.ZERO);
        for (int axis = 0; axis < 3; axis++) {
            var t = AXES[axis];
            int extent = t == Direction.Axis.Y ? 4096 : range;
            float start = (float) Math.max(-extent, box.min(t));
            float end = (float) Math.min(extent, box.max(t));
            if (end <= start) {
                continue;
            }

            for (int side = 1; side <= 2; side++) {
                var normal = AXES[(axis + side) % 3];
                var across = AXES[(axis + 3 - side) % 3];
                double min = box.min(normal);
                double max = box.max(normal);
                double nearerMin = Math.abs(max) - Math.abs(min);
                for (int face = 0; face < 2; face++) {
                    boolean lower = face == 0;
                    // Outside, fade the former near face to zero before its opposite becomes the near face.
                    // The other faces come in only as the camera moves into the box.
                    float near = (float) Math.clamp(lower ? nearerMin : -nearerMin, 0, 1);
                    float plane = (float) (lower ? min : max);
                    float distance = Math.abs(plane);
                    float cap = normal == Direction.Axis.Y ? 1 : Math.clamp(range + 1 - distance, 0, 1);
                    float weight = cap * (interior + (1 - interior) * near);
                    if (weight <= 0) {
                        continue;
                    }
                    float alpha = weight * opacity * (1 - .65f * Math.min(1, distance / range));
                    int color = ARGB.colorFromFloat(alpha, r, g, b);
                    double first = box.min(across) + .014;
                    int span = across == Direction.Axis.Y ? 4096 : range;
                    int from = Math.max(1, (int) Math.ceil(-span - first));
                    int to = (int) Math.floor(Math.min(span, box.max(across) - .5) - first);
                    int step = 1;

                    while (step * 128 < distance || (long) step * 8192 < to - from) {
                        step *= 2;
                    }
                    // Keep the coarser lattice fixed; fade only the lines absent at the next spacing.
                    float minor = Math.clamp((step * 128 - distance) / 16, 0, 1);
                    int minorColor = minor == 0 || minor == 1 ? color : ARGB.colorFromFloat(alpha * minor, r, g, b);
                    for (int i = ((from + step - 1) / step) * step; i <= to; i += step) {
                        boolean fine = (i & step) != 0;
                        if (fine && minor == 0) {
                            continue;
                        }
                        float tick = (float) (first + i);
                        float u = side == 1 ? plane : tick;
                        float v = side == 1 ? tick : plane;
                        int tint = fine ? minorColor : color;
                        lineVertex(poses, out, axis, start, u, v, tint);
                        lineVertex(poses, out, axis, end, u, v, tint);
                    }
                }
            }
        }
    }

    private static void lineVertex(PoseStack poses, VertexConsumer buffer, int axis, float t, float u, float v,
            int color) {
        faceVertex(poses, buffer, axis, t, u, v, color)
                .setNormal(poses.last(), axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0);
    }

    private static boolean forward(Direction direction) {
        return direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
    }

    static void boxFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha) {
        boxFaces(p, b, a, r, g, blue, alpha, false);
    }

    static boolean nearScratchBoundary(AABB box, Vec3 camera) {
        double x = camera.x;
        double z = camera.z;
        boolean withinX = x > box.minX - SCRATCH_REACH && x < box.maxX + SCRATCH_REACH;
        boolean withinZ = z > box.minZ - SCRATCH_REACH && z < box.maxZ + SCRATCH_REACH;
        return (withinZ && (Math.abs(x - box.minX) < SCRATCH_REACH || Math.abs(x - box.maxX) < SCRATCH_REACH))
                || (withinX && (Math.abs(z - box.minZ) < SCRATCH_REACH || Math.abs(z - box.maxZ) < SCRATCH_REACH));
    }

    static void scratchBoundary(PoseStack p, VertexConsumer b, AABB box, Vec3 camera) {
        float minX = (float) (box.minX - camera.x);
        float maxX = (float) (box.maxX - camera.x);
        float minZ = (float) (box.minZ - camera.z);
        float maxZ = (float) (box.maxZ - camera.z);
        scratchSide(p, b, true, minX, minZ, maxZ);
        scratchSide(p, b, true, maxX, minZ, maxZ);
        scratchSide(p, b, false, minZ, minX, maxX);
        scratchSide(p, b, false, maxZ, minX, maxX);
    }

    private static void scratchSide(PoseStack p, VertexConsumer b, boolean fixedX, float plane, float min, float max) {
        float distance = Math.max(Math.abs(plane), Math.max(min, -max));
        if (distance >= SCRATCH_REACH) {
            return;
        }

        float alpha = .35f * Math.min(1f, (SCRATCH_REACH - distance) / 4f);
        float radius = SCRATCH_PATCH_RADIUS;
        float start = Math.max(-radius, min);
        float end = Math.min(radius, max);
        // Wind toward the camera, including when a third-person camera is outside the plot.
        boolean reverse = fixedX ? plane < 0 : plane > 0;
        float first = reverse ? end : start;
        float last = reverse ? start : end;
        if (fixedX) {
            face(p, b, plane, -radius, first, plane, -radius, last, plane, radius, last, plane, radius, first,
                    1f, .13f, .19f, alpha);
        } else {
            face(p, b, first, -radius, plane, last, -radius, plane, last, radius, plane, first, radius, plane,
                    1f, .13f, .19f, alpha);
        }
    }

    static void regionFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha) {
        // Camera-relative box. Draw only the entry faces so each ray receives the tint once.
        boxFaces(p, b, a, r, g, blue, alpha, !a.contains(Vec3.ZERO));
    }

    private static void boxFaces(PoseStack p, VertexConsumer b, AABB a, float r, float g, float blue, float alpha,
            boolean frontOnly) {
        float x = (float) a.minX;
        float y = (float) a.minY;
        float z = (float) a.minZ;
        float endX = (float) a.maxX;
        float endY = (float) a.maxY;
        float endZ = (float) a.maxZ;
        if (!frontOnly || z > 0) {
            face(p, b, x, y, z, endX, y, z, endX, endY, z, x, endY, z, r, g, blue, alpha);
        }

        if (!frontOnly || endZ < 0) {
            face(p, b, x, y, endZ, endX, y, endZ, endX, endY, endZ, x, endY, endZ, r, g, blue, alpha);
        }
        if (!frontOnly || x > 0) {
            face(p, b, x, y, z, x, y, endZ, x, endY, endZ, x, endY, z, r, g, blue, alpha);
        }

        if (!frontOnly || endX < 0) {
            face(p, b, endX, y, z, endX, y, endZ, endX, endY, endZ, endX, endY, z, r, g, blue, alpha);
        }
        if (!frontOnly || y > 0) {
            face(p, b, x, y, z, endX, y, z, endX, y, endZ, x, y, endZ, r, g, blue, alpha);
        }

        if (!frontOnly || endY < 0) {
            face(p, b, x, endY, z, endX, endY, z, endX, endY, endZ, x, endY, endZ, r, g, blue, alpha);
        }
    }

    static void face(PoseStack p, VertexConsumer b, float x1, float y1, float z1, float x2, float y2, float z2,
            float x3, float y3, float z3, float x4, float y4, float z4, float r, float g, float blue, float alpha) {
        int color = ARGB.colorFromFloat(alpha, r, g, blue);
        b.addVertex(p.last(), x1, y1, z1).setColor(color);
        b.addVertex(p.last(), x2, y2, z2).setColor(color);
        b.addVertex(p.last(), x3, y3, z3).setColor(color);
        b.addVertex(p.last(), x4, y4, z4).setColor(color);
    }
}
