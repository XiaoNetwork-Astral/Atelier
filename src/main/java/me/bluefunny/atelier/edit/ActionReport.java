package me.bluefunny.atelier.edit;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

import me.bluefunny.atelier.network.CellDelta;
import me.bluefunny.atelier.protocol.Values;

public final class ActionReport {
    private static final int WINDOW = 2048;

    private ActionReport() {
    }

    public static JsonObject summary(BuildAction action) {
        var result = new JsonObject();
        result.addProperty("action", action.id().toString());
        result.addProperty("label", action.label());
        result.addProperty("phase", action.phase().name().toLowerCase(Locale.ROOT));
        result.addProperty("planned", action.edits().size());
        result.addProperty("processed", action.processed());
        result.addProperty("changed", action.changes().size());
        result.addProperty("unconfirmed", action.unconfirmed());
        result.addProperty("skipped", action.skipped().size());
        if (!action.excluded().isEmpty()) {
            result.addProperty("excludedTotal", action.excluded().size());
        }

        if (!action.revisions().isEmpty()) {
            result.addProperty("revisions", action.revisions().size());
        }
        if (!action.reason().isEmpty()) {
            result.addProperty("reason", action.reason());
            var issue = action.referenceIssue();
            if (issue != null) {
                result.add("referencePoint", Values.point(issue.position()));
                result.addProperty("referenceUnloaded", issue.unloaded());
            }
        } else if (action.edits().isEmpty() && !action.excluded().isEmpty()) {
            String reason = action.excluded().values().iterator().next();
            if (action.feedback().has("projectProtection") && !reason.equals("project protection")) {
                reason += "、project protection";
            }

            result.addProperty("reason", "0 格可写，排除原因包括 " + reason + "。");
        }
        if (!action.edits().isEmpty()) {
            result.add("bounds", Values.box(action.bounds()));
            int cursor = Math.min(action.processed(), action.edits().size() - 1);
            result.add("cursor", Values.point(action.edits().get(cursor).pos()));
        }

        if (!action.changes().isEmpty()) {
            result.add("lastChanged", Values.point(action.changes().getLast().pos()));
        }
        return result;
    }

    public static JsonObject details(BuildAction action, int offset, int limit) {
        var result = summary(action);
        result.addProperty("player", action.owner().toString());
        result.addProperty("agent", action.agent());
        var entries = new JsonArray();
        boolean preview = action.phase() == BuildAction.Phase.PREVIEW;
        int size = preview ? action.edits().size() : action.changes().size();
        int end = offset + Math.min(limit, Math.max(0, size - offset));

        for (int i = offset; i < end; i++) {
            var entry = new JsonObject();
            if (preview) {
                var edit = action.edits().get(i);
                entry.add("at", Values.point(edit.pos()));
                entry.addProperty("from", BlockStateParser.serialize(edit.before().image().state()));
                entry.addProperty("to", BlockStateParser.serialize(edit.target().state()));
                if (edit.changesBiome()) {
                    entry.addProperty("biome", edit.target().biome().identifier().toString());
                }
            } else {
                var change = action.changes().get(i);
                entry.add("at", Values.point(change.pos()));
                entry.addProperty("from", BlockStateParser.serialize(change.before().image().state()));
                entry.addProperty("to", BlockStateParser.serialize(change.after().image().state()));
                if (change.before().image().biome() != change.after().image().biome()
                        && change.after().image().biome() != null) {
                    entry.addProperty("biome", change.after().image().biome().identifier().toString());
                }
            }

            entries.add(entry);
        }
        result.add(preview ? "proposed" : "changes", entries);
        if (end < size) {
            result.addProperty("nextOffset", end);
        }

        addExceptions(result, action.skipped(), "conflicts", offset, limit);
        addExceptions(result, action.excluded(), "excluded", offset, limit);
        return result;
    }

    public static void addExceptions(JsonObject result, Map<BlockPos, String> exceptions, String key) {
        addExceptions(result, exceptions, key, 0, 32);
    }

    public static void addExceptions(JsonObject result, Map<BlockPos, String> exceptions, String key, int offset,
            int limit) {
        if (exceptions.isEmpty()) {
            return;
        }

        var entries = new JsonArray();
        var items = exceptions instanceof HistoryExceptions packed
                ? packed.from(offset)
                : exceptions.entrySet().stream().skip(Math.max(0, offset)).iterator();
        while (items.hasNext()) {
            var item = items.next();
            var entry = new JsonObject();
            entry.add("at", Values.point(item.getKey()));
            entry.addProperty("reason", item.getValue());
            entries.add(entry);
            if (entries.size() == limit) {
                break;
            }
        }

        result.add(key, entries);
        result.addProperty(key + "Total", exceptions.size());
        if (offset + entries.size() < exceptions.size()) {
            result.addProperty(key + "NextOffset", offset + entries.size());
        }
    }

    // Only the owner gets these deltas. A changed cell with a failed readback is still unresolved.
    public static void outcomes(JsonObject event, BuildAction action, int processed, int changes, boolean repairs) {
        var rejected = action.skipped();
        if (!rejected.isEmpty()) {
            var missed = new SectionCells();
            for (int i = processed; i < action.processed(); i++) {
                var pos = action.edits().get(i).pos();
                if (rejected.containsKey(pos)) {
                    missed.add(pos);
                }
            }

            CellDelta.add(event, "missedAt", missed);
        }
        if (repairs) {
            var confirmed = new SectionCells();
            var written = action.changes();
            for (int i = changes; i < written.size(); i++) {
                var pos = written.get(i).pos();
                if (!rejected.containsKey(pos)) {
                    confirmed.add(pos);
                }
            }

            CellDelta.add(event, "verifiedAt", confirmed);
        }
    }

    /** Only confirmed states are public. Never send block entity data or future targets. */
    public static JsonArray samples(BuildAction action, int previous) {
        var samples = new JsonArray();
        var written = action.changes();
        int count = written.size() - previous;
        int size = Math.min(count, 48);
        for (int i = 0; i < size; i++) {
            var change = written.get(previous + i * count / size);
            if (action.skipped().containsKey(change.pos())
                    || change.before().image().sameBlock(change.after().image())) {
                continue;
            }

            var point = Values.point(change.pos());
            point.add(Block.getId(change.after().image().state()));
            point.add(!change.before().image().state().isAir());
            samples.add(point);
        }

        return samples;
    }

    public static JsonObject display(BuildAction action, String ownerName, boolean includeCells) {
        var result = summary(action);
        var edits = action.edits();
        result.addProperty("owner", ownerName);
        if (action.design() != null) {
            result.addProperty("design", action.design().toString());
        }

        if (includeCells && !action.skipped().isEmpty()) {
            var missed = new JsonArray();
            for (int i = Math.max(0, action.processed() - WINDOW); i < action.processed(); i++) {
                if (action.skipped().containsKey(edits.get(i).pos())) {
                    missed.add(i);
                }
            }

            result.add("missed", missed);
        }
        if (!includeCells || action.finished() || edits.isEmpty()) {
            return result;
        }

        var cells = new JsonArray();
        // Public animation needs only the kind of edit, never the previous block or its data.
        var adjusted = new JsonArray();
        int offset = action.processed();
        int end = Math.min(edits.size(), offset + WINDOW);
        var bounds = action.bounds();
        for (int i = offset; i < end; i++) {
            var edit = edits.get(i);
            var point = Values.point(edit.pos());
            point.add(Block.getId(edit.target().state()));
            if (!edit.target().state().isAir() && !edit.before().image().state().isAir()) {
                adjusted.add(i);
            }

            cells.add(point);
        }
        if (!adjusted.isEmpty()) {
            result.add("adjusted", adjusted);
        }

        result.addProperty("offset", offset);
        result.add("cells", cells);
        result.add("from", Values.point(bounds.min()));
        result.add("to", Values.point(bounds.max()));
        for (var entry : action.displayOutline().entrySet()) {
            result.add(entry.getKey(), entry.getValue().deepCopy());
        }

        return result;
    }

    public static JsonObject projection(BuildAction action, String owner, int offset) {
        var page = display(action, owner, false);
        var cells = new JsonArray();
        var edits = action.edits();
        int end = Math.min(edits.size(), offset + WINDOW);
        for (int i = offset; i < end; i++) {
            var edit = edits.get(i);
            var point = Values.point(edit.pos());
            point.add(Block.getId(edit.target().state()));
            point.add(Block.getId(edit.before().image().state()));
            if (edit.changesBiome()) {
                point.add(edit.target().biome().identifier().toString());
            }

            cells.add(point);
        }
        page.addProperty("offset", offset);
        page.add("projection", cells);
        return page;
    }

    static JsonObject outline(BuildAction action) {
        var event = new JsonObject();
        var edits = action.edits();
        event.add("first", Values.point(edits.getFirst().pos()));
        event.add("last", Values.point(edits.getLast().pos()));
        var retained = new JsonArray();
        for (var entry : action.excluded().entrySet()) {
            if (!entry.getValue().equals("filtered by only")) {
                retained.add(Values.point(entry.getKey()));
                if (retained.size() >= 128) {
                    break;
                }
            }
        }

        event.add("retained", retained);
        var regions = new JsonArray();
        // Keep an outline for the entire job, including future windows and gaps between components.
        for (boolean remove : new boolean[]{false, true}) {
            var boxes = new LinkedHashMap<BlockPos, BlockBox>();
            BlockBox extent = null;
            if (action.pages() != null && action.edits().size() > EditPages.THRESHOLD) {
                extent = action.pages().extent(remove);
                for (int i = action.pages().size(); i < edits.size(); i++) {
                    var edit = edits.get(i);
                    if (edit.target().state().isAir() == remove) {
                        extent = extent == null ? BlockBox.of(edit.pos()) : extent.include(edit.pos());
                    }
                }

                if (extent != null) {
                    boxes.put(extent.min(), extent);
                }
            } else {
                for (var edit : edits) {
                    if (edit.target().state().isAir() != remove) {
                        continue;
                    }

                    var pos = edit.pos();
                    extent = extent == null ? BlockBox.of(pos) : extent.include(pos);
                    if (boxes.size() <= 64) {
                        var group = new BlockPos(pos.getX() >> 3, pos.getY() >> 3, pos.getZ() >> 3);
                        boxes.compute(group, (key, box) -> box == null ? BlockBox.of(pos) : box.include(pos));
                    }
                }
            }

            event.addProperty(remove ? "removal" : "placement", extent != null);
            if (extent == null) {
                continue;
            }
            if (boxes.size() > 64) {
                boxes.clear();
                boxes.put(extent.min(), extent);
            }

            for (var box : boxes.values()) {
                var range = Values.point(box.min());
                range.addAll(Values.point(box.max()));
                range.add(remove);
                regions.add(range);
            }
        }

        event.add("regions", regions);
        return event;
    }

    public static boolean needsWindow(int previous, int current) {
        return previous / (WINDOW / 2) != current / (WINDOW / 2);
    }
}
