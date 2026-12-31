package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;

/** Compact geometry for pages beyond the model budget. Never fill gaps between disjoint edits. */
final class ProjectionCoverage {
    private final SectionPos section;
    private final BitSet cells;
    private final BitSet removed;
    private final BitSet biomeOnly;
    private List<Anchors.Anchor> owners;
    final AABB bounds;
    final List<Part> parts = new ArrayList<>();

    final class Part {
        final BitSet mask;
        final boolean removal;
        final boolean biomeOnly;
        final Anchors.Anchor owner;
        final int minY;
        final int maxY;
        ProjectionLayers.Layer layer;
        private ProjectionSurface surface;
        private List<AABB> detail;

        Part(BitSet mask, boolean removal, boolean biomeOnly, Anchors.Anchor owner) {
            this.mask = mask;
            this.owner = owner;
            this.removal = removal;
            this.biomeOnly = biomeOnly;
            int min = 15;
            int max = 0;
            for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1)) {
                min = Math.min(min, i & 15);
                max = Math.max(max, i & 15);
                if (min == 0 && max == 15) {
                    break;
                }
            }

            minY = (int) bounds.minY + min;
            maxY = (int) bounds.minY + max;
        }

        List<AABB> boxes() {
            if (detail == null) {
                detail = merge((BitSet) mask.clone());
            }
            return detail;
        }

        void draw(PoseStack poses, VertexConsumer out, Vec3 camera, boolean distant) {
            double ceiling = layer.ceiling;
            if (ceiling <= minY) {
                return;
            }
            float r = biomeOnly ? .32f : removal ? 1 : .46f;
            float g = biomeOnly ? .93f : removal ? .36f : .76f;
            float b = biomeOnly ? .68f : removal ? .31f : .96f;
            if (distant && ceiling >= maxY + 1 && mask.cardinality() >= 64) {
                if (surface == null) {
                    surface = new ProjectionSurface();
                }

                surface.draw(poses, out, bounds, camera, mask, r, g, b);
                return;
            }
            for (var box : boxes()) {
                if (ceiling <= box.minY) {
                    continue;
                }
                if (ceiling < box.maxY) {
                    box = box.setMaxY(ceiling);
                }

                PreviewGeometry.boxFaces(poses, out, box, r, g, b, .25f);
            }
        }
    }

    ProjectionCoverage(JsonObject event) {
        section = SectionPos.of(event.get("section").getAsLong());
        bounds = new AABB(section.origin()).expandTowards(15, 15, 15);
        cells = mask(event, "coverage");
        removed = mask(event, "removed");
        biomeOnly = event.has("biomeOnly") ? mask(event, "biomeOnly") : null;
    }

    void draw(PoseStack poses, VertexConsumer out, Vec3 camera) {
        boolean distant = bounds.distanceToSqr(camera) >= 16 * 16;
        for (var part : parts) {
            part.draw(poses, out, camera, distant);
        }
    }

    // Assign each cell to its smallest containing selection before merging it into a box.
    void partition(List<Anchors.Anchor> regions) {
        if (regions.equals(owners)) {
            return;
        }
        owners = regions;
        parts.clear();
        var remaining = (BitSet) cells.clone();

        for (var region : regions) {
            var area = region.bounds().aabb();
            if (!area.intersects(bounds)) {
                continue;
            }

            var overlap = area.intersect(bounds);
            if (overlap.equals(bounds)) {
                emit(remaining, region);
                return;
            }

            var local = overlap.move(-bounds.minX, -bounds.minY, -bounds.minZ);
            var part = new BitSet();
            for (int x = (int) local.minX; x < local.maxX; x++) {
                for (int z = (int) local.minZ; z < local.maxZ; z++) {
                    int base = x << 8 | z << 4;
                    part.set(base + (int) local.minY, base + (int) local.maxY);
                }
            }

            part.and(remaining);
            remaining.andNot(part);
            emit(part, region);
            if (remaining.isEmpty()) {
                return;
            }
        }

        emit(remaining, null);
    }

    private void emit(BitSet part, Anchors.Anchor owner) {
        if (biomeOnly != null && part.intersects(biomeOnly)) {
            emitKind(part, biomeOnly, owner, false, true);
        }
        if (part.intersects(removed)) {
            emitKind(part, removed, owner, true, false);
        }
        if (!part.isEmpty()) {
            parts.add(new Part(part, false, false, owner));
        }
    }

    private void emitKind(BitSet part, BitSet kind, Anchors.Anchor owner, boolean removal, boolean biomeOnly) {
        var selected = (BitSet) part.clone();
        selected.and(kind);
        part.andNot(selected);
        parts.add(new Part(selected, removal, biomeOnly, owner));
    }

    private static BitSet mask(JsonObject event, String field) {
        String data = event.get(field).getAsString();
        if (data.length() > 684) {
            throw new IllegalArgumentException("Oversized projection mask");
        }

        var bits = BitSet.valueOf(Base64.getDecoder().decode(data));
        if (bits.length() > 4096) {
            throw new IllegalArgumentException("Invalid projection mask");
        }
        return bits;
    }

    // Section-local positions are packed XZY. Merge contiguous Y spans, then rows, then planes.
    private List<AABB> merge(BitSet cells) {
        var boxes = new ArrayList<AABB>();
        for (int at = cells.nextSetBit(0); at >= 0; at = cells.nextSetBit(at + 1)) {
            int height = Math.min(cells.nextClearBit(at) - at, 16 - (at & 15));
            int depth = 1;
            while ((at >> 4 & 15) + depth < 16 && full(cells, at + 16 * depth, height, 1)) {
                depth++;
            }

            int width = 1;
            while ((at >> 8) + width < 16 && full(cells, at + 256 * width, height, depth)) {
                width++;
            }
            for (int x = 0; x < width; x++) {
                for (int z = 0; z < depth; z++) {
                    int base = at + x * 256 + z * 16;
                    cells.clear(base, base + height);
                }
            }

            var min = section.relativeToBlockPos((short) at);
            boxes.add(new AABB(min).expandTowards(width - 1, height - 1, depth - 1));
        }
        return boxes;
    }

    private static boolean full(BitSet cells, int start, int height, int depth) {
        for (int z = 0; z < depth; z++, start += 16) {
            if (cells.nextClearBit(start) < start + height) {
                return false;
            }
        }

        return true;
    }
}
