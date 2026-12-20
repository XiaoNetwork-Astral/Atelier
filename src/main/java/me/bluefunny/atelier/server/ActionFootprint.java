package me.bluefunny.atelier.server;

import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.protocol.ProjectRegions;

/** A compact spatial index. The bounding box of a sparse build can include unrelated selections. */
final class ActionFootprint {
    private ActionFootprint() {
    }

    static void save(Map<String, String> records, BuildAction action) {
        var sections = new HashMap<Long, BitSet>();
        if (action.pages() != null) {
            for (var page : action.pages().pages())
                sections.put(page.section(), page.cells());
        } else
            for (var edit : action.edits()) {
                var pos = edit.pos();
                sections.computeIfAbsent(SectionPos.asLong(pos), k -> new BitSet())
                        .set(SectionPos.sectionRelativePos(pos));
            }
        var prefix = "footprint/" + action.id() + "/";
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
        if (!page.isEmpty() || index == 0)
            records.put(prefix + index++, page.toString());
        while (records.remove(prefix + index++) != null) {
        }
    }

    static boolean matches(Map<String, String> records, UUID id, ProjectRegions.Group group, BlockBox bounds) {
        if (!group.touches(bounds))
            return false;
        var prefix = "footprint/" + id + "/";
        // Older receipts have just a bounding box.
        if (!records.containsKey(prefix + "0"))
            return true;
        for (int page = 0; records.containsKey(prefix + page); page++) {
            for (var record : records.get(prefix + page).split("\n")) {
                if (record.isEmpty())
                    continue;
                int split = record.indexOf(':');
                var origin = SectionPos.of(Long.parseLong(record.substring(0, split))).origin();
                if (!group.touches(BlockBox.of(origin, origin.offset(15, 15, 15))))
                    continue;
                BitSet cells = BitSet.valueOf(Base64.getDecoder().decode(record.substring(split + 1)));
                for (int cell = cells.nextSetBit(0); cell >= 0; cell = cells.nextSetBit(cell + 1)) {
                    BlockPos pos = origin.offset(SectionPos.sectionRelativeX((short) cell),
                            SectionPos.sectionRelativeY((short) cell), SectionPos.sectionRelativeZ((short) cell));
                    if (group.contains(pos))
                        return true;
                }
            }
        }
        return false;
    }
}
