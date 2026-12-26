package me.bluefunny.atelier.client.preview;

import java.util.Arrays;
import java.util.BitSet;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import it.unimi.dsi.fastutil.ints.IntArrayList;

/** Visible skin of a distant 16-block section. Every emitted rectangle covers real edited cells. */
final class ProjectionSurface {
    // SectionPos packs XZY. In each view the other two axes are the rows and columns.
    private static final int[] SHIFTS = {8, 0, 4};
    private final int[][] sides = new int[6][];

    void draw(PoseStack poses, VertexConsumer out, AABB section, Vec3 camera, BitSet cells, boolean removal) {
        float x = (float) section.minX;
        float y = (float) section.minY;
        float z = (float) section.minZ;
        for (int axis = 0; axis < 3; axis++) {
            double pos = switch (axis) {
                case 0 -> camera.x - section.minX;
                case 1 -> camera.y - section.minY;
                default -> camera.z - section.minZ;
            };

            if (pos > 0 && pos < 16) {
                continue;
            }
            boolean high = pos >= 16;
            int side = axis * 2 + (high ? 1 : 0);
            if (sides[side] == null) {
                sides[side] = merge(cells, axis, high);
            }

            float light = axis == 1 ? 1 : axis == 0 ? .84f : .93f;
            float r = (removal ? 1 : .46f) * light;
            float g = (removal ? .36f : .76f) * light;
            float b = (removal ? .31f : .96f) * light;
            for (int rect : sides[side]) {
                int u = rect & 15;
                int v = rect >> 4 & 15;
                int w = (rect >> 8 & 15) + 1;
                int h = (rect >> 12 & 15) + 1;
                int plane = rect >>> 16;

                switch (axis) {
                    case 0 -> PreviewGeometry.face(poses, out, x + plane, y + u, z + v,
                            x + plane, y + u, z + v + h, x + plane, y + u + w, z + v + h,
                            x + plane, y + u + w, z + v, r, g, b, .23f);
                    case 1 -> PreviewGeometry.face(poses, out, x + v, y + plane, z + u,
                            x + v + h, y + plane, z + u, x + v + h, y + plane, z + u + w,
                            x + v, y + plane, z + u + w, r, g, b, .23f);
                    default -> PreviewGeometry.face(poses, out, x + u, y + v, z + plane,
                            x + u + w, y + v, z + plane, x + u + w, y + v + h, z + plane,
                            x + u, y + v + h, z + plane, r, g, b, .23f);
                }
            }
        }
    }

    // Cache only the first occupied face per column. Merge equal-depth runs without bridging holes.
    static int[] merge(BitSet cells, int axis, boolean high) {
        int u = SHIFTS[(axis + 1) % 3];
        int v = SHIFTS[(axis + 2) % 3];
        int stride = 1 << SHIFTS[axis];
        byte[] planes = new byte[256];
        for (int i = 0; i < planes.length; i++) {
            int base = (i & 15) << u | (i >>> 4) << v;

            for (int step = 0; step < 16; step++) {
                int depth = high ? 15 - step : step;
                if (cells.get(base + stride * depth)) {
                    planes[i] = (byte) (depth + (high ? 2 : 1));
                    break;
                }
            }
        }

        var result = new IntArrayList();
        for (int i = 0; i < planes.length; i++) {
            int plane = planes[i];
            if (plane == 0) {
                continue;
            }

            int width = 1;
            while ((i & 15) + width < 16 && planes[i + width] == plane) {
                width++;
            }
            int height = 1;
            rows : while (i + height * 16 < 256) {
                for (int k = 0; k < width; k++) {
                    if (planes[i + height * 16 + k] != plane) {
                        break rows;
                    }
                }

                height++;
            }
            for (int j = i; j < i + height * 16; j += 16) {
                Arrays.fill(planes, j, j + width, (byte) 0);
            }

            result.add(i | (width - 1) << 8 | (height - 1) << 12 | (plane - 1) << 16);
        }
        return result.toIntArray();
    }
}
