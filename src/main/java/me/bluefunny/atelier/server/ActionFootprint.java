package me.bluefunny.atelier.server;

import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.SectionCells;
import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;

/** A compact spatial index. The bounding box of a sparse build can include unrelated selections. */
final class ActionFootprint {
    private ActionFootprint() {
    }

    static void save(Map<String, String> records, BuildAction action) {
        save(records, "footprint/" + action.id() + "/", action.targetsFrom(0));
        if (action.sourceArea() != null) {
            records.put("inputBounds/" + action.id(), Values.box(action.sourceArea()).toString());
        }
        var references = action.referenceCells();
        save(records, "references/" + action.id() + "/", references);
        records.put("referenceCount/" + action.id(), Integer.toString(references.size()));
    }

    private static void save(Map<String, String> records, String prefix, SectionCells positions) {
        var sections = new HashMap<Long, BitSet>();
        positions.sections(sections::put);
        var page = new StringBuilder();
        int index = 0;
        for (var entry : sections.entrySet()) {
            page.append(entry.getKey()).append(':')
                    .append(Base64.getEncoder().encodeToString(entry.getValue().toByteArray())).append('\n');
            if (page.length() >= 48000) {
                records.put(prefix + index++, page.toString());
                page.setLength(0);
            }
        }

        if (!page.isEmpty() || index == 0) {
            records.put(prefix + index++, page.toString());
        }
        while (records.remove(prefix + index++) != null) {
        }
    }

    static boolean readable(Map<String, String> records, UUID id, JsonObject receipt, SelectionAccess access) {
        if (access.hidden().isEmpty()) {
            return true;
        }
        try {
            for (String point : Set.of("referencePoint", "lastChanged", "cursor")) {
                if (receipt.has(point) && access.hiddenCell(Values.point(receipt, point))) {
                    return false;
                }
            }
            int planned = Values.integer(receipt, "planned", -1, -1, Integer.MAX_VALUE);
            if (!receipt.has("bounds")) {
                if (planned != 0 || Values.integer(receipt, "excludedTotal", 0, 0, Integer.MAX_VALUE) == 0) {
                    return false;
                }
            } else if (access.privateArea(Values.box(receipt.getAsJsonObject("bounds")))
                    && (planned < 0 || !clear(records, "footprint/" + id + "/", access, planned))) {
                return false;
            }

            String raw = records.get("parameters/" + id);
            var parameters = raw == null ? null : JsonParser.parseString(raw).getAsJsonObject();
            var bounds = records.get("inputBounds/" + id);
            if (bounds != null) {
                var source = JsonParser.parseString(bounds).getAsJsonObject();
                if (!source.has("to") || access.privateArea(Values.box(source))) {
                    return false;
                }
            } else if (parameters != null && parameters.has("source") && parameters.get("source").isJsonObject()) {
                var source = parameters.getAsJsonObject("source");
                if (!source.has("to") || access.privateArea(Values.box(source))) {
                    return false;
                }
            }
            String count = records.get("referenceCount/" + id);
            if (count != null) {
                return clear(records, "references/" + id + "/", access, Integer.parseInt(count));
            }

            // Older stamps with ground snapping lack their actual support coordinates.
            if (parameters == null || parameters.has("ground")
                    || !HistoryAreas.readable(parameters, access::privateArea)) {
                return false;
            }
            // Inspect every excluded point, not only the first page.
            int excluded = Values.integer(receipt, "excludedTotal", 0, 0, Integer.MAX_VALUE);
            for (int offset = 0; offset < excluded;) {
                var items = JsonParser.parseString(records.get("excluded/" + id + "/" + offset)).getAsJsonArray();
                if (items.isEmpty() || items.size() > excluded - offset) {
                    return false;
                }
                for (var item : items) {
                    if (access.hiddenCell(Values.point(item.getAsJsonObject(), "at"))) {
                        return false;
                    }
                }
                offset += items.size();
            }
            return true;
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    private static boolean clear(Map<String, String> records, String prefix, SelectionAccess access, int count) {
        if (count < 0 || !records.containsKey(prefix + "0")) {
            return false;
        }
        var visited = new java.util.HashSet<Long>();
        for (int page = 0; records.containsKey(prefix + page); page++) {
            for (var record : records.get(prefix + page).split("\n")) {
                if (record.isEmpty()) {
                    continue;
                }
                int split = record.indexOf(':');
                long section = Long.parseLong(record.substring(0, split));
                var cells = BitSet.valueOf(Base64.getDecoder().decode(record.substring(split + 1)));
                if (!visited.add(section) || cells.length() > 4096 || cells.cardinality() > count
                        || access.hidden().stream().anyMatch(box -> SectionCells.overlaps(section, cells, box))) {
                    return false;
                }
                count -= cells.cardinality();
            }
        }
        return count == 0;
    }

    static boolean matches(Map<String, String> records, UUID id, ProjectRegions.Group group, BlockBox bounds) {
        if (!group.touches(bounds)) {
            return false;
        }
        var prefix = "footprint/" + id + "/";
        // Older receipts have just a bounding box.
        if (!records.containsKey(prefix + "0")) {
            return true;
        }
        for (int page = 0; records.containsKey(prefix + page); page++) {
            for (var record : records.get(prefix + page).split("\n")) {
                if (record.isEmpty()) {
                    continue;
                }

                int split = record.indexOf(':');
                var origin = SectionPos.of(Long.parseLong(record.substring(0, split))).origin();
                if (!group.touches(BlockBox.of(origin, origin.offset(15, 15, 15)))) {
                    continue;
                }

                BitSet cells = BitSet.valueOf(Base64.getDecoder().decode(record.substring(split + 1)));
                for (int cell = cells.nextSetBit(0); cell >= 0; cell = cells.nextSetBit(cell + 1)) {
                    BlockPos pos = origin.offset(SectionPos.sectionRelativeX((short) cell),
                            SectionPos.sectionRelativeY((short) cell), SectionPos.sectionRelativeZ((short) cell));
                    if (group.contains(pos)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }
}
