package me.bluefunny.atelier.server;

import java.util.Base64;
import java.util.BitSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockBox;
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
        var id = action.id();
        var writes = new SectionCells();
        action.addWrites(writes);
        save(records, "writes/" + id + "/", writes);
        clearPages(records, "footprint/" + id + "/", 0);
        if (action.sourceArea() != null) {
            records.put("inputBounds/" + id, Values.box(action.sourceArea()).toString());
        }

        var references = action.referenceCells();
        var edits = action.edits();
        var pages = action.pages();
        if (action.plannedWrites() != edits.size()) {
            if (pages != null) {
                for (var guard : pages.guards()) {
                    references.add(guard.pos());
                }
            }
            for (int i = pages == null ? 0 : pages.size(); i < edits.size(); i++) {
                var edit = edits.get(i);
                if (edit.guard()) {
                    references.add(edit.pos());
                }
            }
        }
        // Cross-action companions can be observed by this receipt without occupying one of its edit slots.
        if (pages == null || pages.size() != edits.size() || action.linkedEdits().iterator().hasNext()) {
            for (var change : action.changes()) {
                if (change.companion() != null) {
                    references.add(change.companionPos());
                }
            }
        }
        save(records, "references/" + id + "/", references);
        records.put("referenceCount/" + id, Integer.toString(references.size()));
    }

    private static void save(Map<String, String> records, String prefix, SectionCells positions) {
        class Pages {
            final StringBuilder page = new StringBuilder();
            int index;

            void append(long section, BitSet cells) {
                page.append(section).append(':')
                        .append(Base64.getEncoder().encodeToString(cells.toByteArray())).append('\n');
                if (page.length() >= 48000) {
                    flush();
                }
            }

            void flush() {
                records.put(prefix + index++, page.toString());
                page.setLength(0);
            }
        }

        var pages = new Pages();
        positions.sections(pages::append);
        if (!pages.page.isEmpty() || pages.index == 0) {
            pages.flush();
        }
        clearPages(records, prefix, pages.index);
    }

    private static void clearPages(Map<String, String> records, String prefix, int first) {
        for (int index = first; records.remove(prefix + index) != null; index++) {
        }
    }

    static boolean readable(Map<String, String> records, UUID id, JsonObject receipt, SelectionAccess access) {
        if (access.hidden().isEmpty()) {
            return true;
        }
        try {
            String writes = "writes/" + id + "/";
            boolean separate = records.containsKey(writes + "0");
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
            } else if (access.privateArea(Values.box(receipt.getAsJsonObject("bounds")))) {
                // Legacy mixed pages still need the original completeness check before bypassing a hidden bound.
                if (!clear(records, separate ? writes : "footprint/" + id + "/", access, planned)) {
                    return false;
                }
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
            if (separate || parameters == null || parameters.has("ground")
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
                if (!visited.add(section) || cells.length() > 4096) {
                    return false;
                }
                int size = cells.cardinality();
                if (size > count
                        || access.hidden().stream().anyMatch(box -> SectionCells.overlaps(section, cells, box))) {
                    return false;
                }
                count -= size;
            }
        }
        return count == 0;
    }

    static boolean matches(Map<String, String> records, UUID id, ProjectRegions.Group group, JsonObject receipt) {
        if (!group.touches(Values.box(receipt.getAsJsonObject("bounds")))) {
            return false;
        }

        String prefix = "writes/" + id + "/";
        boolean legacy = !records.containsKey(prefix + "0");
        if (legacy) {
            prefix = "footprint/" + id + "/";
            // The oldest receipts have only a bounding box.
            if (!records.containsKey(prefix + "0")) {
                return true;
            }
        }
        long total = 0;
        long inside = 0;
        for (int page = 0; records.containsKey(prefix + page); page++) {
            for (var record : records.get(prefix + page).split("\n")) {
                if (record.isEmpty()) {
                    continue;
                }

                int split = record.indexOf(':');
                var section = SectionPos.of(Long.parseLong(record.substring(0, split)));
                var origin = section.origin();
                boolean touches = group.touches(BlockBox.of(origin, origin.offset(15, 15, 15)));
                if (!touches && !legacy) {
                    continue;
                }

                BitSet cells = BitSet.valueOf(Base64.getDecoder().decode(record.substring(split + 1)));
                if (legacy) {
                    total += cells.cardinality();
                }
                if (touches) {
                    for (int cell = cells.nextSetBit(0); cell >= 0; cell = cells.nextSetBit(cell + 1)) {
                        if (group.contains(section.relativeToBlockPos((short) cell))) {
                            if (!legacy) {
                                return true;
                            }
                            inside++;
                        }
                    }
                }
            }
        }

        if (!legacy) {
            return false;
        }
        // A legacy group must contain a write even if every ambiguous cell inside it was read-only.
        int planned = Values.integer(receipt, "planned", -1, -1, Integer.MAX_VALUE);
        return total >= planned && total - inside < planned;
    }
}
