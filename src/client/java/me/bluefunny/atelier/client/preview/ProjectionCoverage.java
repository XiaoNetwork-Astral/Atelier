package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.List;

import com.google.gson.JsonObject;

import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;

/** Compact geometry for pages beyond the model budget. Never fill gaps between disjoint edits. */
final class ProjectionCoverage {
    final AABB bounds;
    final List<Span> spans = new ArrayList<>();

    static final class Span {
        final AABB box;
        final boolean removal;
        ProjectionLayers.Layer layer;

        Span(AABB box, boolean removal) {
            this.box = box;
            this.removal = removal;
        }
    }

    ProjectionCoverage(JsonObject event) {
        var section = SectionPos.of(event.get("section").getAsLong());
        bounds = new AABB(section.origin()).expandTowards(15, 15, 15);
        var cells = mask(event, "coverage");
        var removed = mask(event, "removed");
        removed.and(cells);
        cells.andNot(removed);
        merge(section, cells, false);
        merge(section, removed, true);
    }

    private static BitSet mask(JsonObject event, String field) {
        String data = event.get(field).getAsString();
        if (data.length() > 684)
            throw new IllegalArgumentException("Oversized projection mask");
        var bits = BitSet.valueOf(Base64.getDecoder().decode(data));
        if (bits.length() > 4096)
            throw new IllegalArgumentException("Invalid projection mask");
        return bits;
    }

    // Section-local positions are packed XZY. Merge contiguous Y spans, then rows, then planes.
    private void merge(SectionPos section, BitSet cells, boolean removal) {
        for (int at = cells.nextSetBit(0); at >= 0; at = cells.nextSetBit(at + 1)) {
            int height = Math.min(cells.nextClearBit(at) - at, 16 - (at & 15));
            int depth = 1;
            while ((at >> 4 & 15) + depth < 16 && full(cells, at + 16 * depth, height, 1))
                depth++;
            int width = 1;
            while ((at >> 8) + width < 16 && full(cells, at + 256 * width, height, depth))
                width++;
            for (int x = 0; x < width; x++)
                for (int z = 0; z < depth; z++) {
                    int base = at + x * 256 + z * 16;
                    cells.clear(base, base + height);
                }
            var min = section.relativeToBlockPos((short) at);
            spans.add(new Span(new AABB(min).expandTowards(width - 1, height - 1, depth - 1), removal));
        }
    }

    private static boolean full(BitSet cells, int start, int height, int depth) {
        for (int z = 0; z < depth; z++, start += 16)
            if (cells.nextClearBit(start) < start + height)
                return false;
        return true;
    }
}
