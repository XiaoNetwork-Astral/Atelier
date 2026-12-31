package me.bluefunny.atelier.edit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.BiPredicate;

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
    private static final int NBT_FIELDS = 12;
    private static final int NBT_FIELD_LENGTH = 48;
    private static final List<String> RECEIPT_FIELDS = List.of("action", "request", "phase", "lastKnownPhase",
            "planned", "processed", "changed", "unconfirmed", "skipped", "excludedTotal", "conflictsTotal",
            "remaining", "conflict", "revisions", "replaced", "reason", "reasonCode", "code", "error", "submission",
            "version", "design", "ticket", "draftTicket", "restoredDraft", "compensatable", "presented", "started",
            "ok", "archived", "changesAvailable", "changesState", "undoAvailable", "persistentUndo",
            "persistenceUnconfirmed", "nextOffset", "excludedNextOffset", "conflictsNextOffset", "nextNbtCursor",
            "planning");

    private ActionReport() {
    }

    public static JsonObject summary(BuildAction action) {
        var result = new JsonObject();
        result.addProperty("action", action.id().toString());
        result.addProperty("label", action.label());
        result.addProperty("phase", action.phase().name().toLowerCase(Locale.ROOT));
        result.addProperty("planned", action.plannedWrites());
        result.addProperty("processed", action.processedWrites());
        result.addProperty("changed", action.changes().size());
        result.addProperty("unconfirmed", action.pendingWrites());
        result.addProperty("skipped", action.writeConflicts().size());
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
            result.addProperty("reason", "0 格可写，排除原因包括 " + HistoryExceptions.reasons(action.excluded()) + "。");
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

    public static JsonObject historySummary(BuildAction action) {
        var result = summary(action);
        if (action.rewindRemaining() >= 0) {
            var interruption = action.rewindInterruption();
            if (interruption != null) {
                result.addProperty("reasonCode", interruption.code());
            }
            if (action.rewindConflicts() > 0) {
                result.addProperty("conflict", action.rewindConflicts());
            }
            result.addProperty("remaining", action.rewindRemaining());
        }

        return result;
    }

    public static JsonObject compactReceipt(JsonObject receipt) {
        var result = new JsonObject();
        for (var field : RECEIPT_FIELDS) {
            var entry = receipt.get(field);
            if (entry != null && entry.isJsonPrimitive()
                    && (!entry.getAsJsonPrimitive().isString() || entry.getAsString().length() <= 4096)) {
                result.add(field, entry);
            }
        }
        if (receipt.has("referencePoint")) {
            boolean unloaded = Values.flag(receipt, "referenceUnloaded", false);
            result.addProperty("referenceUnloaded", unloaded);
            result.addProperty("reason", unloaded ? "A reference point is unloaded." : "A reference point changed.");
        }
        return result;
    }

    public static void addChanges(JsonObject result, BuildAction action, int offset, int limit,
            BiPredicate<BlockImage, BlockImage> canReadContents) {
        result.addProperty("player", action.owner().toString());
        var entries = new JsonArray();
        boolean preview = action.phase() == BuildAction.Phase.PREVIEW;
        var edits = preview ? action.edits() : null;
        var changes = preview ? null : action.changes();
        int size = preview ? edits.size() : changes.size();
        int end = offset + Math.min(limit, Math.max(0, size - offset));

        for (int i = offset; i < end; i++) {
            if (preview) {
                var edit = edits.get(i);
                if (!edit.guard()) {
                    entries.add(change(edit.pos(), edit.before().image(), edit.target(), canReadContents));
                }
            } else {
                var change = changes.get(i);
                entries.add(change(change.pos(), change.before().image(), change.after().image(), canReadContents));
            }
        }
        result.add(preview ? "proposed" : "changes", entries);
        if (end < size) {
            result.addProperty("nextOffset", end);
        }
    }

    private static JsonObject change(BlockPos pos, BlockImage before, BlockImage after,
            BiPredicate<BlockImage, BlockImage> canReadContents) {
        var item = new JsonObject();
        item.add("at", Values.point(pos));
        item.addProperty("from", BlockStateParser.serialize(before.state()));
        item.addProperty("to", BlockStateParser.serialize(after.state()));
        if (after.biome() != null && after.biome() != before.biome()) {
            item.addProperty("biome", after.biome().location().toString());
        }

        // A missing image is not evidence of removed fields, and nested keys can contain user data.
        if (before.state().getBlock() == after.state().getBlock() && before.data() != null && after.data() != null
                && !before.data().equals(after.data()) && canReadContents.test(before, after)) {
            var fields = new TreeSet<String>();
            int count = 0;
            for (var field : before.data().getAllKeys()) {
                if (!Objects.equals(before.data().get(field), after.data().get(field))) {
                    count++;
                    retainField(fields, field);
                }
            }
            for (var field : after.data().getAllKeys()) {
                if (!before.data().contains(field)) {
                    count++;
                    retainField(fields, field);
                }
            }

            var names = new JsonArray();
            fields.forEach(names::add);
            item.add("nbtFields", names);
            item.addProperty("nbtFieldCount", count);
        }

        return item;
    }

    private static void retainField(TreeSet<String> fields, String field) {
        if (field.length() <= NBT_FIELD_LENGTH && field.chars().noneMatch(Character::isISOControl)
                && (fields.size() < NBT_FIELDS || field.compareTo(fields.last()) < 0)) {
            fields.add(field);
            if (fields.size() > NBT_FIELDS) {
                fields.pollLast();
            }
        }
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
        var items = HistoryExceptions.from(exceptions, offset);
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
        var rejected = action.writeConflicts();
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
        var rejected = action.writeConflicts();
        int count = written.size() - previous;
        int size = Math.min(count, 48);
        for (int i = 0; i < size; i++) {
            var change = written.get(previous + i * count / size);
            if (rejected.containsKey(change.pos())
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

    public static JsonObject display(BuildAction action, boolean includeCells) {
        var result = summary(action);
        if (action.design() != null) {
            result.addProperty("design", action.design().toString());
        }

        if (!includeCells || action.finished()) {
            return result;
        }
        var edits = action.edits();
        if (edits.isEmpty()) {
            return result;
        }

        // Public animation needs only the kind of edit, never the previous block or its data.
        var cells = new JsonArray();
        int offset = action.processed();
        int end = Math.min(edits.size(), offset + WINDOW);
        for (int i = offset; i < end; i++) {
            var edit = edits.get(i);
            if (edit.guard()) {
                continue;
            }
            var point = Values.point(edit.pos());
            point.add(Block.getId(edit.target().state()));
            cells.add(point);
        }

        result.addProperty("offset", action.processedWrites());
        result.add("cells", cells);
        for (var entry : action.displayOutline().entrySet()) {
            result.add(entry.getKey(), entry.getValue().deepCopy());
        }

        return result;
    }

    public static JsonObject projection(BuildAction action, int offset) {
        var page = display(action, false);
        var cells = new JsonArray();
        var edits = action.edits();
        int end = Math.min(edits.size(), offset + WINDOW);
        for (int i = offset; i < end; i++) {
            var edit = edits.get(i);
            if (edit.guard()) {
                continue;
            }
            var point = Values.point(edit.pos());
            point.add(Block.getId(edit.target().state()));
            point.add(Block.getId(edit.before().image().state()));
            if (edit.changesBiome()) {
                point.add(edit.target().biome().location().toString());
            }

            cells.add(point);
        }
        page.addProperty("offset", offset);
        page.addProperty("nextOffset", end);
        page.addProperty("slots", edits.size());
        page.add("projection", cells);
        return page;
    }

    static JsonObject outline(BuildAction action) {
        var event = new JsonObject();
        var edits = action.edits();
        var retained = new JsonArray();
        for (var point : HistoryExceptions.retained(action.excluded())) {
            retained.add(Values.point(point));
        }

        event.add("retained", retained);
        var regions = new JsonArray();
        // Keep an outline for the entire job, including future windows and gaps between components.
        for (boolean remove : new boolean[]{false, true}) {
            var boxes = new LinkedHashMap<BlockPos, BlockBox>();
            BlockBox extent = null;
            for (var edit : edits) {
                if (edit.guard() || edit.target().state().isAir() != remove) {
                    continue;
                }

                var pos = edit.pos();
                extent = extent == null ? BlockBox.of(pos) : extent.include(pos);
                if (boxes.size() <= 64) {
                    var group = new BlockPos(pos.getX() >> 3, pos.getY() >> 3, pos.getZ() >> 3);
                    boxes.compute(group, (key, box) -> box == null ? BlockBox.of(pos) : box.include(pos));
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
