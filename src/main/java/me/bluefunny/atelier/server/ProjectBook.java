package me.bluefunny.atelier.server;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiPredicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.ActionReport;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.BuildAction;
import me.bluefunny.atelier.edit.BuildHistory;
import me.bluefunny.atelier.edit.HistoryExceptions;
import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;

/** Per-player project notes and receipts. A saved receipt alone never grants the right to undo. */
public final class ProjectBook extends SavedData {
    private static final int RECENT_LIMIT = 8;
    private static final int PAGE_SIZE = 16;
    private static final int EXCEPTION_PAGE = 128;
    private static final Set<String> FINISHED_PHASES = Set.of("complete", "stopped", "conflict");
    static final Codec<ProjectBook> CODEC = ProjectRecords.CODEC
            .xmap(ProjectBook::new, book -> Map.copyOf(book.records)).fieldOf("records").codec();
    private final Map<String, String> records;
    private final Map<String, List<UUID>> actions = new HashMap<>();
    private final List<UnresolvedReceipt> unresolved = new ArrayList<>();
    private final Set<String> entries = new TreeSet<>();
    private final Set<String> savedUndo = new HashSet<>();
    // Live actions and undo points stay in the saved namespace, independent of selection groups.
    private final String actionNamespace;
    private final ProjectUndo undo;
    private Delivery delivery;

    private record Delivery(UUID ticket, String version, Set<String> keys) {
    }

    ProjectUndo undo() {
        return undo;
    }

    List<UUID> actionOrder() {
        return actions.getOrDefault(actionNamespace, List.of());
    }

    private ProjectBook(Map<String, String> records) {
        this.records = new LinkedHashMap<>(records);
        undo = new ProjectUndo(this.records);
        actionNamespace = records.getOrDefault("current", "default");
        var ordered = new ArrayList<JsonObject>();
        for (var key : records.keySet()) {
            if (key.startsWith("receipt/")) {
                ordered.add(read(key));
            } else if (key.startsWith("entry/")) {
                entries.add(key);
            } else if (key.startsWith("undo/") && key.indexOf('/', "undo/".length()) < 0) {
                savedUndo.add(key);
            }
        }

        ordered.sort(Comparator.comparingLong(item -> item.get("sequence").getAsLong()));
        for (var item : ordered) {
            String project = item.get("project").getAsString();
            var id = Values.id(item, "action");
            actions.computeIfAbsent(project, key -> new ArrayList<>()).add(id);
            String phase = item.get("phase").getAsString();
            if (!FINISHED_PHASES.contains(phase)) {
                unresolved.add(new UnresolvedReceipt(id, phase));
            }
        }
    }

    public static WorldData.Type<ProjectBook> type(UUID owner) {
        return new WorldData.Type<>("atelier_" + owner, () -> new ProjectBook(Map.of()), CODEC,
                DataFixTypes.SAVED_DATA_COMMAND_STORAGE);
    }

    public static ProjectBook get(ServerLevel level, UUID owner) {
        return new WorldData<>(type(owner)).get(level.getDataStorage());
    }

    // Scoped by the existing per-player, per-dimension saved data, independent of project changes.
    JsonObject stashedSelections() {
        return records.containsKey("selectionStash") ? read("selectionStash") : new JsonObject();
    }

    JsonObject stash(ServerLevel level, JsonObject args) {
        var id = Values.id(args, "key").toString();
        var selection = new JsonObject();
        for (var corner : List.of("from", "to")) {
            var pos = Values.point(args, corner);
            if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                throw new IllegalArgumentException("Selection outside this world");
            }

            selection.add(corner, Values.point(pos));
        }
        var name = Values.text(args, "name", "");
        if (name.length() > 36 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid selection name");
        }
        if (args.has("created")) {
            selection.addProperty("created", Long.toString(args.get("created").getAsLong()));
        }

        selection.addProperty("name", name);
        selection.addProperty("number", Values.integer(args, "number", 0, 0, 1_000_000));
        for (String flag : List.of("box", "ai", "readOnly")) {
            selection.addProperty(flag, Values.flag(args, flag, false));
        }

        var saved = stashedSelections();
        var entries = saved.has("entries") ? saved.getAsJsonObject("entries") : new JsonObject();
        for (var entry : entries.entrySet()) {
            if (!name.isEmpty() && !id.equals(entry.getKey())
                    && name.equalsIgnoreCase(Values.text(entry.getValue().getAsJsonObject(), "name", ""))) {
                throw new IllegalArgumentException("Another saved selection already uses this name");
            }
        }

        entries.add(id, selection);
        saved.add("entries", entries);
        saved.addProperty("version", UUID.randomUUID().toString());
        String encoded = saved.toString();
        if (encoded.length() > 16000) {
            throw new IllegalStateException("Selection stash is full");
        }

        delivery = null;
        records.put("selectionStash", encoded);
        setDirty();
        var result = new JsonObject();
        result.addProperty("saved", true);
        result.addProperty("scope", "Selection only, restored once on rejoin. No draft, projection, work or lock.");
        return result;
    }

    // Keep the original stash until this connection confirms the entries it actually received.
    JsonObject restoreSelections(SelectionAccess access) {
        delivery = null;
        var saved = stashedSelections();
        var result = new JsonObject();
        if (!saved.has("entries") || !saved.has("version")) {
            return result;
        }

        var visible = new JsonObject();
        for (var item : saved.getAsJsonObject("entries").entrySet()) {
            if (canRestore(item.getKey(), item.getValue(), access)) {
                visible.add(item.getKey(), item.getValue());
            }
        }
        if (!visible.isEmpty()) {
            delivery = new Delivery(UUID.randomUUID(), Values.required(saved, "version"), Set.copyOf(visible.keySet()));
            result.addProperty("version", delivery.ticket().toString());
            result.add("entries", visible);
        }
        return result;
    }

    private static boolean canRestore(String key, JsonElement entry, SelectionAccess access) {
        try {
            UUID.fromString(key);
            var selection = entry.getAsJsonObject();
            var from = Values.point(selection, "from");
            var to = Values.point(selection, "to");
            return (from.equals(to) || Values.flag(selection, "box", false))
                    && !access.privateArea(BlockBox.of(from, to));
        } catch (RuntimeException invalid) {
            // A damaged or unknown record stays in storage without disclosing its coordinates.
            return false;
        }
    }

    JsonObject acknowledgeSelections(JsonObject args, SelectionAccess access) {
        var sent = delivery;
        if (sent == null || !sent.ticket().equals(Values.id(args, "version"))) {
            return new JsonObject();
        }
        delivery = null;
        var saved = stashedSelections();
        if (!sent.version().equals(Values.text(saved, "version", ""))) {
            return new JsonObject();
        }

        var entries = saved.getAsJsonObject("entries");
        boolean removed = entries.entrySet().removeIf(item -> sent.keys().contains(item.getKey())
                && canRestore(item.getKey(), item.getValue(), access));
        if (removed) {
            if (entries.isEmpty()) {
                records.remove("selectionStash");
            } else {
                saved.addProperty("version", UUID.randomUUID().toString());
                records.put("selectionStash", saved.toString());
            }
            setDirty();
        }
        return new JsonObject();
    }

    String actionNamespace() {
        return actionNamespace;
    }

    static boolean openTask(String state) {
        return !Set.of("done", "complete", "completed", "cancelled").contains(state);
    }

    private static String name(JsonObject args, String key) {
        String value = Values.required(args, key);
        if (value.length() > 80 || value.contains("/") || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Use a short name without / or control characters");
        }

        return value;
    }

    static BlockBox projectArea(JsonObject args) {
        if (!args.has("area")) {
            return null;
        }
        if (!(args.get("area") instanceof JsonObject range)) {
            throw new IllegalArgumentException("Expected an area with from and optional to");
        }

        return Values.box(range);
    }

    record Overview(String kind, BlockBox area, int offset, boolean resume) {
        static Overview parse(JsonObject args) {
            String kind = Values.text(args, "kind", "");
            if (!kind.isEmpty() && !ToolCatalog.PROJECT_KINDS.contains(kind)) {
                throw new IllegalArgumentException("Unknown project record kind: " + kind);
            }

            boolean resume = Values.text(args, "op", "resume").equals("resume");
            return new Overview(kind, projectArea(args), Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE),
                    resume);
        }
    }

    private static String namespace(String key) {
        return key.substring("entry/".length(), key.indexOf('/', "entry/".length()));
    }

    private static boolean belongs(ProjectRegions.Group group, String key, JsonObject entry) {
        return entry.has("area")
                ? group.touches(Values.box(entry.getAsJsonObject("area")))
                : group.owns(namespace(key));
    }

    // Keep records in their original namespace. Merging/splitting changes only their visibility.
    String resolve(JsonObject args, ProjectRegions.Group group, SelectionAccess access) {
        String suffix = "/" + name(args, "kind") + "/" + name(args, "name");
        String source = Values.text(args, "source", "");
        String found = null;

        for (var key : entries) {
            if (!key.endsWith(suffix)) {
                continue;
            }
            var entry = read(key);
            if (!belongs(group, key, entry)
                    || entry.has("area") && access.privateArea(Values.box(entry.getAsJsonObject("area")))) {
                continue;
            }
            if (!source.isEmpty() && !namespace(key).equals(source)) {
                continue;
            }
            if (found != null) {
                throw new IllegalArgumentException("Several matching records. Use atelier_project list then pass source"
                        + ("camera".equals(Values.text(args, "kind", ""))
                                ? " (cameraSource for atelier_capture)."
                                : "."));
            }

            found = namespace(key);
        }
        if (found != null) {
            return found;
        }

        if (!source.isEmpty()) {
            throw new IllegalArgumentException("Unknown record source");
        }
        int region = Values.integer(args, "region", group.leader().id(), 1, Integer.MAX_VALUE);
        var target = group.members().stream().filter(root -> root.id() == region).findFirst().orElseThrow().key()
                .toString();
        if (entries.contains("entry/" + target + suffix)) {
            throw new IllegalArgumentException("Choose a different record name");
        }

        return target;
    }

    private static final String PROTECTION_LINK = "selection/entry/";
    private SelectionOwner selectionOwner;

    // The project supplies the note, history and name, not a second set of permissions.
    private record SelectionOwner(PersistentSelections ledger, UUID id, String name) {
    }

    void migrateProtections(ServerLevel level, ServerPlayer player) {
        var owner = player.getUUID();
        if (selectionOwner != null) {
            return;
        }
        boolean imported = bindProtections(PersistentSelections.get(level), owner, player.getScoreboardName());
        reconcileProtections(level, owner);
        if (imported) {
            SelectionAccess.refresh(level);
        }
    }

    boolean bindProtections(PersistentSelections data, UUID owner, String name) {
        var binding = new SelectionOwner(data, owner, name);
        boolean imported = false;
        for (String key : entries) {
            if (!key.startsWith("entry/" + namespace(key) + "/protect/") || records.containsKey("selection/" + key)) {
                continue;
            }
            var record = read(key);
            // Retry an interrupted upgrade with the same key instead of duplicating a protection.
            var id = UUID.nameUUIDFromBytes(("atelier:protect/" + key).getBytes(StandardCharsets.UTF_8));
            if (!data.rows(owner).containsKey(id)) {
                data.putProtection(owner, name, id, Values.required(record, "name"),
                        Values.box(record.getAsJsonObject("area")));
            }
            records.put("selection/" + key, id.toString());
            setDirty();
            imported = true;
        }
        selectionOwner = binding;
        return imported;
    }

    void reconcileProtections(ServerLevel level, UUID owner) {
        if (reconcileProtections(PersistentSelections.get(level).rows(owner))) {
            SiteMarks.get(level).restoreProtections(owner, protectionAreas(owner));
        }
    }

    boolean reconcileProtections(Map<UUID, PersistentSelections.Entry> saved) {
        boolean changed = false;
        for (var link : records.entrySet()) {
            if (!link.getKey().startsWith(PROTECTION_LINK)) {
                continue;
            }
            var key = link.getKey().substring("selection/".length());
            var row = saved.get(UUID.fromString(link.getValue()));
            // An inactive link preserves project notes, but cannot recreate a removed selection,
            // constrain writes or let a model edit a selection the player has adopted.
            boolean active = row != null && row.ai() && !row.adopted()
                    && row.permission() == PersistentSelections.Permission.READ;
            var record = read(key);
            var area = active ? row.bounds() : null;
            boolean moved = active && !area.equals(Values.box(record.getAsJsonObject("area")));
            if (active == entries.contains(key) && !moved) {
                continue;
            }
            if (active) {
                entries.add(key);
                record.add("area", Values.box(area));
            } else {
                entries.remove(key);
            }
            record.addProperty("revision", UUID.randomUUID().toString());
            records.put(key, record.toString());
            setDirty();
            changed = true;
        }
        return changed;
    }

    private void publishProtection(String key, String name, BlockBox area) {
        if (selectionOwner == null) {
            return;
        }
        var link = "selection/" + key;
        if (area == null) {
            var id = UUID.fromString(records.get(link));
            if (!selectionOwner.ledger.remove(selectionOwner.id, selectionOwner.name, id)) {
                throw new IllegalStateException("Protection changed. Inspect it again.");
            }
            records.remove(link);
        } else {
            var id = entries.contains(key) ? UUID.fromString(records.get(link)) : UUID.randomUUID();
            selectionOwner.ledger.putProtection(selectionOwner.id, selectionOwner.name, id, name, area);
            records.put(link, id.toString());
        }
    }

    JsonObject protectionDecision(String storage, JsonObject args, String op) {
        if (!"protect".equals(Values.text(args, "kind", "")) || !Set.of("put", "remove").contains(op)) {
            return null;
        }
        var key = "entry/" + storage + "/protect/" + name(args, "name");
        var old = entries.contains(key) ? records.get(key) : null;
        if (old == null) {
            if (!op.equals("put")) {
                throw new IllegalArgumentException("No such protection in this project");
            }
            var area = projectArea(args);
            if (area == null) {
                throw new IllegalArgumentException("A protection needs an area");
            }
            String version = storage + "/new/" + name(args, "name");
            if (args.has("protectionVersion")) {
                if (!version.equals(Values.required(args, "protectionVersion"))) {
                    throw new IllegalArgumentException("Protection changed. Inspect it again.");
                }
                return null;
            }
            var request = new JsonObject();
            request.addProperty("protectionVersion", version);
            request.add("proposed", Values.box(area));
            return request;
        }
        var record = JsonParser.parseString(old).getAsJsonObject();
        var previous = Values.box(record.getAsJsonObject("area"));
        var next = op.equals("put") ? Values.box(args.getAsJsonObject("area")) : null;
        String version = storage + "/" + Values.text(record, "revision",
                "legacy-" + previous.min().asLong() + "-" + previous.max().asLong());
        if (args.has("protectionVersion")) {
            if (!version.equals(Values.required(args, "protectionVersion"))) {
                throw new IllegalStateException("Protection changed. Inspect it again.");
            }

            return null;
        }
        if (previous.equals(next)) {
            return null;
        }

        var request = new JsonObject();
        request.addProperty("protectionVersion", version);
        request.add("previous", Values.box(previous));
        if (next != null) {
            request.add("proposed", Values.box(next));
        }

        return request;
    }

    JsonObject command(JsonObject args, String op, String storage) {
        String kind = Values.text(args, "kind", "");
        if (!ToolCatalog.PROJECT_KINDS.contains(kind)) {
            throw new IllegalArgumentException("Provide kind (" + String.join(", ", ToolCatalog.PROJECT_KINDS)
                    + ") and name; put can also include note (protect needs area)");
        }

        String name = name(args, "name");
        String key = "entry/" + storage + "/" + kind + "/" + name;
        if (!op.equals("put") && !entries.contains(key)) {
            throw new IllegalArgumentException("No such record in this project");
        }
        return switch (op) {
            case "get" -> read(key);
            case "ack" -> {
                var entry = read(key);
                if (entry.remove("review") != null) {
                    records.put(key, entry.toString());
                    setDirty();
                }

                var receipt = new JsonObject();
                receipt.addProperty("kind", kind);
                receipt.addProperty("name", name);
                receipt.addProperty("acknowledged", true);
                yield receipt;
            }

            case "remove" -> {
                var previous = read(key);
                if (kind.equals("protect")) {
                    publishProtection(key, name, null);
                }
                records.remove(key);
                entries.remove(key);
                setDirty();
                previous.addProperty("removed", true);
                yield previous;
            }

            case "put" -> {
                var entry = new JsonObject();
                entry.addProperty("kind", kind);
                entry.addProperty("name", name);
                if (kind.equals("protect")) {
                    entry.addProperty("revision", UUID.randomUUID().toString());
                }

                if (args.has("area")) {
                    entry.add("area", Values.box(Values.box(args.getAsJsonObject("area"))));
                } else if (kind.equals("protect")) {
                    throw new IllegalArgumentException("A protection needs an area");
                }

                for (var field : List.of("note", "state")) {
                    if (args.has(field)) {
                        entry.addProperty(field, Values.text(args, field, ""));
                    }
                }

                if (args.has("data")) {
                    entry.add("data", args.getAsJsonObject("data"));
                }
                if (kind.equals("protect")) {
                    publishProtection(key, name, Values.box(entry.getAsJsonObject("area")));
                }
                records.put(key, entry.toString());
                entries.add(key);
                setDirty();
                yield entry;
            }

            default -> throw new IllegalArgumentException("Unknown project operation");
        };
    }

    Map<String, BlockBox> protections() {
        var areas = new LinkedHashMap<String, BlockBox>();
        for (var key : entries) {
            String prefix = "entry/" + namespace(key) + "/protect/";
            if (key.startsWith(prefix)) {
                String name = key.substring(prefix.length());
                String distinct = name;

                for (int i = 2; areas.containsKey(distinct); i++) {
                    distinct = name + " (" + i + ")";
                }
                areas.put(distinct, Values.box(read(key).getAsJsonObject("area")));
            }
        }

        return areas;
    }

    Map<SiteMarks.OwnershipKey, BlockBox> protectionAreas(UUID owner) {
        var areas = new HashMap<SiteMarks.OwnershipKey, BlockBox>();
        for (var key : entries) {
            int projectStart = "entry/".length();
            int separator = key.indexOf('/', projectStart);
            String record = key.substring(separator + 1);
            if (record.startsWith("protect/")) {
                var scope = new SiteMarks.Scope(owner, key.substring(projectStart, separator));
                var id = SiteMarks.OwnershipKey.protection(scope, record.substring("protect/".length()));
                areas.put(id, Values.box(read(key).getAsJsonObject("area")));
            }
        }

        return areas;
    }

    void checkAccess(JsonObject args, SelectionAccess access, String storage) {
        String key = "entry/" + storage + "/" + name(args, "kind") + "/" + name(args, "name");
        if (entries.contains(key)) {
            var entry = read(key);
            if (entry.has("area")) {
                access.checkRead(Values.box(entry.getAsJsonObject("area")));
            }
        }
    }

    private List<JsonObject> visibleReceipts(ProjectRegions.Group group, BuildHistory history, SelectionAccess access) {
        var matches = new ArrayList<JsonObject>();
        for (var ids : actions.values()) {
            for (var id : ids) {
                var receipt = read("receipt/" + id);
                if (receipt.has("bounds") && readable(id, receipt, liveAction(history, id), access)
                        && ActionFootprint.matches(records, id, group, receipt)) {
                    matches.add(receipt);
                }
            }
        }

        matches.sort(Comparator.comparingLong(item -> item.get("sequence").getAsLong()));
        return matches;
    }

    private static BuildAction liveAction(BuildHistory history, UUID id) {
        return history != null && history.contains(id) ? history.get(id) : null;
    }

    private static BuildAction restoredAction(BuildHistory history, UUID id, ProjectUndo.EntryState state) {
        return history != null && state == ProjectUndo.EntryState.AVAILABLE && history.recoverable(id)
                ? history.original(id)
                : null;
    }

    private boolean readable(UUID id, JsonObject receipt, BuildAction live, SelectionAccess access) {
        return receipt != null && ActionFootprint.readable(records, id, receipt, access)
                && (live == null || !access.privateAction(live));
    }

    boolean historyReadable(UUID id, BuildHistory history, SelectionAccess access) {
        return readable(id, receipt(id), liveAction(history, id), access);
    }

    JsonObject historySummary(UUID id, BuildHistory history, SelectionAccess access, String conversation) {
        var receipt = receipt(id);
        var live = liveAction(history, id);
        if (!readable(id, receipt, live, access)) {
            return null;
        }

        return historySummary(id, receipt, history, live, conversation);
    }

    private JsonObject historySummary(JsonObject receipt, BuildHistory history, String conversation) {
        var id = Values.id(receipt, "action");
        return historySummary(id, receipt, history, liveAction(history, id), conversation);
    }

    private JsonObject historySummary(UUID id, JsonObject receipt, BuildHistory history, BuildAction live,
            String conversation) {
        var state = undo.entryState(id);
        var restored = live == null ? restoredAction(history, id, state) : null;
        return historySummary(id, receipt, live, restored, state,
                undoAvailable(id, receipt, history, live == null ? restored : live, conversation));
    }

    private boolean undoAvailable(UUID id, JsonObject receipt, BuildHistory history, BuildAction action,
            String conversation) {
        return action != null && actionNamespace.equals(Values.required(receipt, "project"))
                && (conversation.isEmpty() || action.agent().endsWith("@" + conversation))
                && !records.containsKey("undoOf/" + id) && history.undoAvailable(id);
    }

    private JsonObject historySummary(UUID id, JsonObject receipt, BuildAction live, BuildAction restored,
            ProjectUndo.EntryState state, boolean undoAvailable) {
        String source = Values.required(receipt, "project");
        var result = live == null ? archived(receipt) : ActionReport.historySummary(live);
        result.remove("agent");
        result.remove("project");
        result.remove("sequence");
        result.addProperty("source", source);
        result.addProperty("archived", live == null);

        var available = live == null ? restored : live;
        boolean retained = state == ProjectUndo.EntryState.AVAILABLE;
        result.addProperty("changesAvailable", available != null || retained);
        result.addProperty("changesState", available != null ? "verified" : switch (state) {
            case AVAILABLE -> "onDemand";
            case DAMAGED -> "damaged";
            case DISABLED, MISSING -> "receiptOnly";
        });
        result.addProperty("undoAvailable", undoAvailable);
        boolean persisted = retained && savedUndo.contains("undo/" + id);
        result.addProperty("persistentUndo", persisted);
        if (retained && !persisted) {
            // A complete journal in SavedData is not an acknowledgment of the asynchronous save.
            result.addProperty("persistenceUnconfirmed", true);
        }

        return result;
    }

    JsonObject historyDetails(UUID id, BuildHistory history, BuildAction snapshot, SelectionAccess access, int offset,
            int limit, BiPredicate<BlockImage, BlockImage> canReadContents, String conversation) {
        var receipt = receipt(id);
        var live = liveAction(history, id);
        if (!readable(id, receipt, live, access)) {
            return null;
        }

        var state = undo.entryState(id);
        var restored = live == null ? restoredAction(history, id, state) : null;
        var archived = restored == null && state == ProjectUndo.EntryState.AVAILABLE ? snapshot : restored;
        String agent = live == null ? Values.text(receipt, "agent", "") : live.agent();
        var result = historySummary(id, receipt, live, archived, state,
                undoAvailable(id, receipt, history, live == null ? restored : live, conversation));
        if (!agent.isEmpty()) {
            int separator = agent.lastIndexOf('@');
            result.addProperty("agent", separator < 0 ? agent : agent.substring(0, separator));
        }
        if (live != null) {
            ActionReport.addChanges(result, live, offset, limit, canReadContents);
            ActionReport.addExceptions(result, live.writeConflicts(), "conflicts", offset, limit);
            ActionReport.addExceptions(result, live.excluded(), "excluded", offset, limit);
        } else {
            if (archived != null) {
                ActionReport.addChanges(result, archived, offset, limit, canReadContents);
            }

            archivedDetails(id, result, offset, limit);
        }

        return result;
    }

    JsonObject overview(Overview query, BuildHistory history, SelectionAccess access, ProjectRegions.Group group,
            boolean log, String conversation) {
        var result = new JsonObject();
        result.add("project", group.metadata());

        String filter = query.kind();
        var area = query.area() == null ? null : query.area().aabb();
        int offset = query.offset();
        boolean firstPage = offset == 0;
        boolean hasProtection = false;
        int count = 0;
        var entries = new JsonArray();
        var receipts = visibleReceipts(group, history, access);
        if (log) {
            var page = new JsonArray();

            for (int i = receipts.size() - 1 - offset; i >= 0 && page.size() < PAGE_SIZE; i--) {
                page.add(historySummary(receipts.get(i), history, conversation));
            }
            result.add("history", page);
            result.addProperty("actionCount", receipts.size());
            if (receipts.size() - offset > page.size()) {
                result.addProperty("nextOffset", offset + page.size());
            }

            return result;
        }
        var tasks = new JsonArray();
        var reviews = new JsonArray();
        for (var key : this.entries) {
            var entry = read(key);
            if (!belongs(group, key, entry)) {
                continue;
            }

            entry.addProperty("source", namespace(key));
            entry.remove("revision");
            String kind = entry.get("kind").getAsString();
            if (!filter.isEmpty() && !filter.equals(kind)) {
                continue;
            }
            if (entry.has("area") && access.privateArea(Values.box(entry.getAsJsonObject("area")))) {
                continue;
            }
            if (area != null && entry.has("area")
                    && !area.intersects(Values.box(entry.getAsJsonObject("area")).aabb())) {
                continue;
            }

            hasProtection |= kind.equals("protect");
            if (firstPage && kind.equals("task") && tasks.size() < 6 && openTask(Values.text(entry, "state", ""))) {
                tasks.add(entry.get("name"));
            }
            if (firstPage && entry.has("review") && reviews.size() < 6) {
                var ref = new JsonObject();
                ref.addProperty("kind", kind);
                ref.add("name", entry.get("name"));
                reviews.add(ref);
            }

            if (count++ >= offset && entries.size() < PAGE_SIZE) {
                entry.remove("data");
                entries.add(entry);
            }
        }

        if (firstPage && query.resume() && hasProtection) {
            result.addProperty("hint", "开工前核对相交的长期保护，记录不全时用 project list（kind=protect、area=施工范围）。"
                    + "仅按玩家明确要求调整保护。临时留地用本次施工的 protect，待建地用 task 带 area 跟踪手改。");
        }
        if (!tasks.isEmpty()) {
            result.add("openTasks", tasks);
        }

        if (!reviews.isEmpty()) {
            result.add("review", reviews);
        }
        result.add("entries", entries);
        var recentReceipts = receipts.subList(Math.max(0, receipts.size() - RECENT_LIMIT), receipts.size());
        if (firstPage) {
            var recent = new JsonArray();

            for (var receipt : recentReceipts) {
                recent.add(historySummary(receipt, history, conversation));
            }
            result.add("recent", recent);
            result.addProperty("actionCount", receipts.size());
        }

        var visible = new HashSet<UUID>();
        receipts.forEach(receipt -> visible.add(Values.id(receipt, "action")));
        var recentIds = recentReceipts.stream().map(receipt -> Values.id(receipt, "action")).toList();
        boolean moreUnresolved = appendUnresolved(result, recentIds, offset, visible);
        if (moreUnresolved || count - offset > entries.size()) {
            result.addProperty("nextOffset", offset + PAGE_SIZE);
        }
        return result;
    }

    private boolean appendUnresolved(JsonObject result, List<UUID> recent, int offset, Set<UUID> visible) {
        var receipts = unresolved.stream().filter(receipt -> visible.contains(receipt.id())).toList();
        int end = receipts.size();
        while (end > 0 && recent.contains(receipts.get(end - 1).id())) {
            end--;
        }

        if (offset >= end) {
            return false;
        }
        int next = offset + Math.min(PAGE_SIZE, end - offset);
        var page = new JsonArray();
        for (int i = offset; i < next; i++) {
            var receipt = receipts.get(i);
            var item = new JsonObject();
            item.addProperty("action", receipt.id().toString());
            item.addProperty("phase", "unresolved");
            item.addProperty("lastKnownPhase", receipt.phase());
            page.add(item);
        }

        result.add("unresolved", page);
        boolean more = next < end;
        if (more) {
            result.addProperty("unresolvedNextOffset", next);
        }

        return more;
    }

    private record UnresolvedReceipt(UUID id, String phase) {
    }

    void accept(BuildAction action, JsonObject parameters) {
        long order = Long.parseLong(records.getOrDefault("sequence", "0")) + 1;
        records.put("sequence", Long.toString(order));
        var receipt = ActionReport.historySummary(action);
        receipt.addProperty("sequence", order);
        receipt.addProperty("project", actionNamespace);
        receipt.addProperty("agent", action.agent());
        actions.computeIfAbsent(actionNamespace, key -> new ArrayList<>()).add(action.id());
        records.put("receipt/" + action.id(), receipt.toString());
        ActionFootprint.save(records, action);
        saveExceptions(action.id(), "excluded", action.excluded());
        records.put("parameters/" + action.id(), parameters.toString());
        undo.accept(action.id());
        setDirty();
    }

    void progress(ServerLevel level, BuildAction action) {
        var key = "receipt/" + action.id();
        var old = read(key);
        var value = ActionReport.historySummary(action);
        value.addProperty("agent", action.agent());
        value.add("sequence", old.get("sequence"));
        value.add("project", old.get("project"));
        records.put(key, value.toString());
        if (action.finished() && !FINISHED_PHASES.contains(old.get("phase").getAsString())) {
            ActionFootprint.save(records, action);
        }
        if (action.finished()) {
            saveExceptions(action.id(), "conflicts", action.writeConflicts());
        }

        if (action.finished() && !FINISHED_PHASES.contains(old.get("phase").getAsString())
                && !action.changes().isEmpty()) {
            markAffected(level, action);
        }
        setDirty();
    }

    private void markAffected(ServerLevel level, BuildAction action) {
        for (var key : entries) {
            var entry = read(key);
            if (entry.has("review")) {
                continue;
            }

            var area = ReviewArea.of(entry);
            boolean camera = "camera".equals(Values.required(entry, "kind"));
            if (area != null && SiteMarks.validReview(level, area.bounds())
                    && area.bounds().aabb().intersects(action.bounds().aabb())
                    && action.changes().stream().anyMatch(change -> area.contains(change.pos())
                            && (!camera || change.before().image().state() != change.after().image().state()))) {
                entry.addProperty("review", action.id().toString());
                records.put(key, entry.toString());
            }
        }
    }

    void reviewChange(String project, String name) {
        String key = "entry/" + project + "/" + name;
        if (entries.contains(key)) {
            var entry = read(key);
            if (!entry.has("review")) {
                entry.addProperty("review", "site changed");
                records.put(key, entry.toString());
                setDirty();
            }
        }
    }

    Map<SiteMarks.ReviewKey, ReviewArea> reviewAreas(UUID owner) {
        var areas = new HashMap<SiteMarks.ReviewKey, ReviewArea>();
        for (var key : entries) {
            int separator = key.indexOf('/', "entry/".length());
            var project = key.substring("entry/".length(), separator);
            var name = key.substring(separator + 1);
            var area = ReviewArea.of(read(key));
            if (area != null) {
                areas.put(new SiteMarks.ReviewKey(new SiteMarks.Scope(owner, project), name), area);
            }
        }

        return areas;
    }

    record ReviewArea(BlockBox bounds, Sightline sightline) {
        private static final Codec<BlockBox> BOX_CODEC = RecordCodecBuilder.create(instance -> instance.group(
                BlockPos.CODEC.fieldOf("min").forGetter(BlockBox::min),
                BlockPos.CODEC.fieldOf("max").forGetter(BlockBox::max))
                .apply(instance, BlockBox::of));
        static final Codec<ReviewArea> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                BOX_CODEC.fieldOf("bounds").forGetter(ReviewArea::bounds),
                Sightline.CODEC.optionalFieldOf("sightline").forGetter(area -> Optional.ofNullable(area.sightline())))
                .apply(instance, (bounds, sightline) -> new ReviewArea(bounds, sightline.orElse(null))));

        static ReviewArea of(JsonObject entry) {
            var kind = Values.required(entry, "kind");
            if (!entry.has("area") || kind.equals("protect")
                    || (kind.equals("task") && !openTask(Values.text(entry, "state", "")))) {
                return null;
            }

            var bounds = Values.box(entry.getAsJsonObject("area"));
            var sightline = kind.equals("camera") && entry.get("data") instanceof JsonObject data
                    ? Sightline.from(data)
                    : null;
            return new ReviewArea(bounds, sightline);
        }

        boolean contains(BlockPos pos) {
            return bounds.contains(pos) && (sightline == null || sightline.intersects(pos));
        }
    }

    private record Sightline(Vec3 eye, BlockBox focus) {
        static final Codec<Sightline> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Vec3.CODEC.fieldOf("eye").forGetter(Sightline::eye),
                ReviewArea.BOX_CODEC.fieldOf("focus").forGetter(Sightline::focus))
                .apply(instance, Sightline::new));

        static Sightline from(JsonObject data) {
            if (data.has("orthoWidth") || !(data.get("eye") instanceof JsonArray point) || point.size() != 3
                    || !(data.get("focus") instanceof JsonObject target)) {
                return null;
            }

            for (var coordinate : point) {
                if (!coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber()) {
                    return null;
                }
                double value = coordinate.getAsDouble();
                if (!Double.isFinite(value) || Math.abs(value) > 30_000_000) {
                    return null;
                }
            }

            try {
                var eye = new Vec3(point.get(0).getAsDouble(), point.get(1).getAsDouble(), point.get(2).getAsDouble());
                return new Sightline(eye, Values.box(target));
            } catch (IllegalArgumentException ignored) {
                // Project notes can predate the camera geometry fields.
                return null;
            }
        }

        boolean intersects(BlockPos pos) {
            // At t, the sightlines occupy the focus box scaled by t about the eye.
            // Find a common t where all three intervals cross the interior of this block.
            double[] range = {0, 1};
            return crosses(eye.x, focus.min().getX(), focus.max().getX() + 1.0, pos.getX(), range)
                    && crosses(eye.y, focus.min().getY(), focus.max().getY() + 1.0, pos.getY(), range)
                    && crosses(eye.z, focus.min().getZ(), focus.max().getZ() + 1.0, pos.getZ(), range);
        }

        private static boolean crosses(double eye, double min, double max, int block, double[] range) {
            double inset = 1e-6;
            return limit(min - eye, block + 1.0 - inset - eye, range)
                    && limit(eye - max, eye - block - inset, range);
        }

        // Restrict t to where slope * t <= bound.
        private static boolean limit(double slope, double bound, double[] range) {
            if (slope == 0) {
                return bound >= 0;
            }
            double end = bound / slope;
            if (slope > 0) {
                range[1] = Math.min(range[1], end);
            } else {
                range[0] = Math.max(range[0], end);
            }

            return range[0] <= range[1];
        }
    }

    boolean contains(UUID id) {
        return findReceipt(id) != null;
    }

    private JsonObject receipt(UUID id) {
        String raw = records.get("receipt/" + id);
        return raw == null ? null : JsonParser.parseString(raw).getAsJsonObject();
    }

    private JsonObject findReceipt(UUID id) {
        var receipt = receipt(id);
        if (receipt != null && !actionNamespace.equals(Values.required(receipt, "project"))) {
            throw new IllegalArgumentException("This action belongs to a different project");
        }

        return receipt;
    }

    void checkRead(UUID id, SelectionAccess access) {
        if (!access.hidden().isEmpty()) {
            checkRead(id, findReceipt(id), access);
        }
    }

    private void checkRead(UUID id, JsonObject receipt, SelectionAccess access) {
        if (receipt == null || !ActionFootprint.readable(records, id, receipt, access)) {
            throw new IllegalArgumentException("Archived data unavailable");
        }
    }

    JsonObject parameters(UUID id, SelectionAccess access) {
        checkRead(id, access);
        var result = parameters(id);
        if (!access.hidden().isEmpty() && !HistoryAreas.readable(result, access::privateArea)) {
            throw new IllegalArgumentException("Archived parameters unavailable");
        }
        return result;
    }

    JsonObject parameters(UUID id) {
        if (!contains(id)) {
            throw new IllegalArgumentException("Unknown action");
        }
        var parameters = read("parameters/" + id);
        String prefix = "revision/" + id + "/";
        var revisions = new JsonArray();

        while (records.containsKey(prefix + revisions.size()) && revisions.size() < 64) {
            revisions.add(read(prefix + revisions.size()));
        }
        if (!revisions.isEmpty()) {
            parameters.add("amendments", revisions);
            parameters.addProperty("originalInput", true);
            parameters.addProperty("moreAmendments", records.containsKey(prefix + revisions.size()));
        }

        return parameters;
    }

    void amend(ServerLevel level, BuildAction action) {
        ActionFootprint.save(records, action);
        int last = action.revisions().size() - 1;
        records.put("revision/" + action.id() + "/" + last, action.revisions().get(last).toString());
        progress(level, action);
    }

    // Separate pages keep large exclusion lists out of the receipt and below the NBT string limit.
    private void saveExceptions(UUID id, String field, Map<BlockPos, String> exceptions) {
        if (exceptions.isEmpty()) {
            return;
        }
        int first = 0;
        if (exceptions instanceof HistoryExceptions packed && !packed.encodedPages().isEmpty()) {
            for (var encoded : packed.encodedPages()) {
                records.put(field + "Pages/" + id + "/" + first, encoded);
                first += HistoryExceptions.PAGE;
            }
            return;
        }

        var page = new JsonArray();
        for (var entry : exceptions.entrySet()) {
            var item = new JsonObject();
            item.add("at", Values.point(entry.getKey()));
            item.addProperty("reason", entry.getValue());
            page.add(item);
            if (page.size() == EXCEPTION_PAGE) {
                records.put(field + "/" + id + "/" + first, page.toString());
                first += page.size();
                page = new JsonArray();
            }
        }

        if (!page.isEmpty()) {
            records.put(field + "/" + id + "/" + first, page.toString());
        }
    }

    private void archivedDetails(UUID id, JsonObject value, int offset, int limit) {
        int excluded = Values.integer(value, "excludedTotal", 0, 0, Integer.MAX_VALUE);
        appendExceptions(id, value, "excluded", excluded, offset, limit);

        int skipped = Values.integer(value, "skipped", 0, 0, Integer.MAX_VALUE);
        if (skipped == 0) {
            value.addProperty("conflictsAvailable", true);
            return;
        }

        value.addProperty("conflictsTotal", skipped);
        var items = archivedConflicts(id, skipped, offset, limit);
        value.addProperty("conflictsAvailable", items != null);
        if (items != null && !items.isEmpty()) {
            value.add("conflicts", items);
            if (offset + items.size() < skipped) {
                value.addProperty("conflictsNextOffset", offset + items.size());
            }
        }
    }

    private JsonArray archivedConflicts(UUID id, int total, int offset, int limit) {
        String compactPrefix = "conflictsPages/" + id + "/";
        boolean compact = records.containsKey(compactPrefix + "0");
        String prefix = compact ? compactPrefix : "conflicts/" + id + "/";
        int stride = compact ? HistoryExceptions.PAGE : EXCEPTION_PAGE;
        int last = (total - 1) / stride * stride;

        // Legacy pages could count both write targets and guards. Never guess which cells to discard.
        if (records.containsKey(prefix + (last + (long) stride))) {
            return null;
        }
        for (int base = 0; base < last; base += stride) {
            if (!records.containsKey(prefix + base)) {
                return null;
            }
        }

        var tail = conflictPage(prefix, last, total - last, compact);
        if (tail == null) {
            return null;
        }

        var items = new JsonArray();
        if (offset >= total) {
            return items;
        }
        int end = offset + Math.min(limit, total - offset);
        for (int index = offset; index < end;) {
            int base = index / stride * stride;
            var page = base == last ? tail : conflictPage(prefix, base, stride, compact);
            if (page == null) {
                return null;
            }
            int pageEnd = index + Math.min(end - index, page.size() - (index - base));
            while (index < pageEnd) {
                items.add(page.get(index++ - base));
            }
        }
        if (end < last && end % stride == 0 && conflictPage(prefix, end, stride, compact) == null) {
            return null;
        }

        return items;
    }

    private JsonArray conflictPage(String prefix, int offset, int expected, boolean compact) {
        var raw = records.get(prefix + offset);
        if (raw == null) {
            return null;
        }

        try {
            JsonArray page;
            if (compact) {
                page = new JsonArray();
                HistoryExceptions.appendDetails(page, raw, 0, expected + 1);
            } else {
                page = JsonParser.parseString(raw).getAsJsonArray();
            }
            if (page.size() != expected) {
                return null;
            }
            for (var element : page) {
                if (!(element instanceof JsonObject row) || row.size() != 2
                        || !(row.get("at") instanceof JsonArray point) || point.size() != 3
                        || !(row.get("reason") instanceof JsonPrimitive reason) || !reason.isString()) {
                    return null;
                }
                for (var coordinate : point) {
                    if (!(coordinate instanceof JsonPrimitive number) || !number.isNumber()) {
                        return null;
                    }
                }
            }
            return page;
        } catch (RuntimeException invalid) {
            // A damaged conflict page is not evidence about the missing or unverified cells.
        }

        return null;
    }

    private void appendExceptions(UUID id, JsonObject value, String field, int total, int offset, int limit) {
        if (offset >= total) {
            return;
        }

        var items = new JsonArray();
        String compact = field + "Pages/" + id + "/";
        if (records.containsKey(compact + "0")) {
            for (int base = offset / HistoryExceptions.PAGE * HistoryExceptions.PAGE; items
                    .size() < limit; base += HistoryExceptions.PAGE) {
                var encoded = records.get(compact + base);
                if (encoded == null) {
                    break;
                }

                HistoryExceptions.appendDetails(items, encoded, Math.max(0, offset - base), limit);
            }
        } else {
            String prefix = field + "/" + id + "/";
            for (int base = offset / EXCEPTION_PAGE * EXCEPTION_PAGE; items.size() < limit; base += EXCEPTION_PAGE) {
                var encoded = records.get(prefix + base);
                if (encoded == null) {
                    break;
                }

                var data = JsonParser.parseString(encoded).getAsJsonArray();
                for (int i = Math.max(0, offset - base); i < data.size() && items.size() < limit; i++) {
                    items.add(data.get(i));
                }
            }
        }
        if (!items.isEmpty()) {
            value.add(field, items);
            if (offset + items.size() < total) {
                value.addProperty(field + "NextOffset", offset + items.size());
            }
        }
    }

    JsonObject previous(UUID id) {
        var receipt = findReceipt(id);
        if (receipt == null) {
            throw new IllegalArgumentException("Unknown action");
        }
        return archived(receipt);
    }

    private JsonObject archived(JsonObject receipt) {
        receipt.addProperty("archived", true);
        String phase = receipt.get("phase").getAsString();
        if (!FINISHED_PHASES.contains(phase)) {
            receipt.addProperty("lastKnownPhase", phase);
            receipt.addProperty("phase", "unresolved");
        }

        receipt.addProperty("checkWorld", true);
        return receipt;
    }

    private JsonObject read(String key) {
        var value = records.get(key);
        if (value == null) {
            throw new IllegalArgumentException("No such record in this project");
        }

        return JsonParser.parseString(value).getAsJsonObject();
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
