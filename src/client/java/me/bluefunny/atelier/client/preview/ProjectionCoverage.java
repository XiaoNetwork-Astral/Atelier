package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;

import me.bluefunny.atelier.client.Anchors;

/** Compact geometry for pages beyond the model budget. Never fill gaps between disjoint edits. */
final class ProjectionCoverage {
    private final SectionPos section;
    private final BitSet cells;
    private final BitSet removed;
    private List<Anchors.Anchor> owners;
    final AABB bounds;
    final List<Span> spans = new ArrayList<>();

    static final class Span {
        final AABB box;
        final boolean removal;
        final Anchors.Anchor owner;
        ProjectionLayers.Layer layer;

        Span(AABB box, boolean removal, Anchors.Anchor owner) {
            this.box = box;
            this.removal = removal;
            this.owner = owner;
        }
    }

    ProjectionCoverage(JsonObject event) {
        section = SectionPos.of(event.get("section").getAsLong());
        bounds = new AABB(section.origin()).expandTowards(15, 15, 15);
        cells = mask(event, "coverage");
        removed = mask(event, "removed");
    }

    // Assign each cell to its smallest containing selection before merging it into a box.
    void partition(List<Anchors.Anchor> regions) {
        if (regions.equals(owners)) {
            return;
        }
        owners = regions;
        spans.clear();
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
        if (part.intersects(removed)) {
            var air = (BitSet) part.clone();
            air.and(removed);
            part.andNot(air);
            merge(air, true, owner);
        }

        merge(part, false, owner);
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
    private void merge(BitSet cells, boolean removal, Anchors.Anchor owner) {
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
            spans.add(new Span(new AABB(min).expandTowards(width - 1, height - 1, depth - 1), removal, owner));
        }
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
