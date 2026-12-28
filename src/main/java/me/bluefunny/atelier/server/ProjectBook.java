package me.bluefunny.atelier.server;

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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.edit.ActionReport;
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
    private static final Set<String> FINISHED_PHASES = Set.of("complete", "stopped", "conflict");
    static final Codec<ProjectBook> CODEC = ProjectRecords.CODEC
            .xmap(ProjectBook::new, book -> Map.copyOf(book.records)).fieldOf("records").codec();
    private final Map<String, String> records;
    private final Map<String, List<UUID>> actions = new HashMap<>();
    private final Map<String, List<UnresolvedReceipt>> unresolved = new HashMap<>();
    private final Set<String> entries = new TreeSet<>();
    private String selected;
    private final ProjectUndo undo;
    private Delivery delivery;

    private record Delivery(UUID ticket, String version, Set<String> keys) {
    }

    ProjectUndo undo() {
        return undo;
    }

    List<UUID> actionOrder() {
        return actions.getOrDefault(selected, List.of());
    }

    private ProjectBook(Map<String, String> records) {
        this.records = new LinkedHashMap<>(records);
        undo = new ProjectUndo(this.records);
        selected = records.getOrDefault("current", "default");
        var ordered = new ArrayList<JsonObject>();
        for (var key : records.keySet()) {
            if (key.startsWith("receipt/")) {
                ordered.add(read(key));
            } else if (key.startsWith("entry/")) {
                entries.add(key);
            }
        }

        ordered.sort(Comparator.comparingLong(item -> item.get("sequence").getAsLong()));
        for (var item : ordered) {
            String project = item.get("project").getAsString();
            var id = Values.id(item, "action");
            actions.computeIfAbsent(project, key -> new ArrayList<>()).add(id);
            String phase = item.get("phase").getAsString();
            if (!FINISHED_PHASES.contains(phase)) {
                unresolved.computeIfAbsent(project, key -> new ArrayList<>()).add(new UnresolvedReceipt(id, phase));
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
        if (saved.toString().length() > 16000) {
            throw new IllegalStateException("Selection stash is full");
        }

        delivery = null;
        records.put("selectionStash", saved.toString());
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

    String selected() {
        return selected;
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

    record Overview(String project, String kind, BlockBox area, int offset, boolean resume) {
        static Overview parse(JsonObject args, boolean selecting) {
            String project = selecting ? name(args, "project") : null;
            String kind = Values.text(args, "kind", "");
            if (!kind.isEmpty() && !ToolCatalog.PROJECT_KINDS.contains(kind)) {
                throw new IllegalArgumentException("Unknown project record kind: " + kind);
            }

            BlockBox area = null;
            if (args.has("area")) {
                if (!(args.get("area") instanceof JsonObject range)) {
                    throw new IllegalArgumentException("Expected an area with from and optional to");
                }

                area = Values.box(range);
            }
            boolean resume = !selecting && Values.text(args, "op", "resume").equals("resume");
            return new Overview(project, kind, area, Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE), resume);
        }
    }

    void select(Overview query) {
        selected = query.project();
        records.put("current", selected);
        records.put("project/" + selected, "");
        setDirty();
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
        if (group == null) {
            return selected;
        }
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
        if (records.containsKey("entry/" + target + suffix)) {
            throw new IllegalArgumentException("Choose a different record name");
        }

        return target;
    }

    JsonObject protectionDecision(String storage, JsonObject args, String op) {
        if (!"protect".equals(Values.text(args, "kind", "")) || !Set.of("put", "remove").contains(op)) {
            return null;
        }
        var key = "entry/" + storage + "/protect/" + name(args, "name");
        var old = records.get(key);
        if (old == null) {
            if (args.has("protectionVersion")) {
                throw new IllegalArgumentException("Protection changed. Inspect it again.");
            }

            return null;
        }
        var previous = Values.box(read(key).getAsJsonObject("area"));
        var next = op.equals("put") ? Values.box(args.getAsJsonObject("area")) : null;
        String version = storage + "/" + Values.text(read(key), "revision",
                "legacy-" + previous.min().asLong() + "-" + previous.max().asLong());
        if (args.has("protectionVersion")) {
            if (!version.equals(Values.required(args, "protectionVersion"))) {
                throw new IllegalStateException("Protection changed. Inspect it again.");
            }

            return null;
        }
        if (next != null && next.contains(previous.min()) && next.contains(previous.max())) {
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

    JsonObject command(JsonObject args, String op) {
        return command(args, op, selected);
    }

    JsonObject command(JsonObject args, String op, String storage) {
        if (op.equals("projects")) {
            var result = new JsonObject();
            result.addProperty("current", selected);
            var projects = new TreeSet<String>();
            projects.add("default");
            for (var key : records.keySet()) {
                if (key.startsWith("project/")) {
                    projects.add(key.substring(8));
                }
            }

            var names = new JsonArray();
            projects.forEach(names::add);
            result.add("projects", names);
            return result;
        }

        String kind = Values.text(args, "kind", "");
        if (!ToolCatalog.PROJECT_KINDS.contains(kind)) {
            throw new IllegalArgumentException("Provide kind (" + String.join(", ", ToolCatalog.PROJECT_KINDS)
                    + ") and name; put can also include note (protect needs area)");
        }

        String name = name(args, "name");
        String key = "entry/" + storage + "/" + kind + "/" + name;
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
        if (records.containsKey(key)) {
            var entry = read(key);
            if (entry.has("area")) {
                access.checkRead(Values.box(entry.getAsJsonObject("area")));
            }
        }
    }

    JsonObject overview(Overview query, BuildHistory history) {
        return overview(query, history, new SelectionAccess(List.of(), List.of()));
    }

    JsonObject overview(Overview query, BuildHistory history, SelectionAccess access) {
        return overview(query, history, access, null, false);
    }

    private List<UUID> visibleReceipts(ProjectRegions.Group group, SelectionAccess access) {
        if (group == null && access.hidden().isEmpty()) {
            return actions.getOrDefault(selected, List.of());
        }
        var matches = new ArrayList<JsonObject>();
        for (var page : actions.entrySet()) {
            if (group == null && !page.getKey().equals(selected)) {
                continue;
            }

            for (var id : page.getValue()) {
                var receipt = read("receipt/" + id);
                if (ActionFootprint.readable(records, id, receipt, access)
                        && (group == null || receipt.has("bounds") && ActionFootprint.matches(records, id, group,
                                Values.box(receipt.getAsJsonObject("bounds"))))) {
                    matches.add(receipt);
                }
            }
        }

        matches.sort(Comparator.comparingLong(item -> item.get("sequence").getAsLong()));
        return matches.stream().map(item -> Values.id(item, "action")).toList();
    }

    private JsonObject summary(UUID id, BuildHistory history) {
        var item = history != null && history.contains(id)
                ? ActionReport.summary(history.get(id))
                : archived(read("receipt/" + id));
        item.remove("agent");
        item.remove("project");
        return item;
    }

    JsonObject overview(Overview query, BuildHistory history, SelectionAccess access, ProjectRegions.Group group,
            boolean log) {
        var result = new JsonObject();
        if (group == null) {
            result.addProperty("project", selected);
        } else {
            result.add("project", group.metadata());
        }

        String filter = query.kind();
        var area = query.area() == null ? null : query.area().aabb();
        int offset = query.offset();
        boolean firstPage = offset == 0;
        boolean hasProtection = false;
        int count = 0;
        var entries = new JsonArray();
        String prefix = "entry/" + selected + "/";
        var receipts = visibleReceipts(group, access);
        if (log) {
            var page = new JsonArray();

            for (int i = receipts.size() - 1 - offset; i >= 0 && page.size() < PAGE_SIZE; i--) {
                page.add(summary(receipts.get(i), history));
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
            if (group == null && !key.startsWith(prefix)) {
                continue;
            }

            var entry = read(key);
            if (group != null) {
                if (!belongs(group, key, entry)) {
                    continue;
                }

                entry.addProperty("source", namespace(key));
                entry.remove("revision");
            }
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
        var recentIds = receipts.subList(Math.max(0, receipts.size() - RECENT_LIMIT), receipts.size());
        if (firstPage) {
            var recent = new JsonArray();

            for (var id : recentIds) {
                recent.add(summary(id, history));
            }
            result.add("recent", recent);
            result.addProperty("actionCount", receipts.size());
        }

        boolean moreUnresolved = appendUnresolved(result, recentIds, offset, new HashSet<>(receipts));
        if (moreUnresolved || count - offset > entries.size()) {
            result.addProperty("nextOffset", offset + PAGE_SIZE);
        }
        return result;
    }

    private boolean appendUnresolved(JsonObject result, List<UUID> recent, int offset, Set<UUID> visible) {
        var receipts = unresolved.values().stream().flatMap(List::stream)
                .filter(receipt -> visible.contains(receipt.id())).toList();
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
        var receipt = ActionReport.summary(action);
        receipt.addProperty("sequence", order);
        receipt.addProperty("project", selected);
        receipt.addProperty("agent", action.agent());
        actions.computeIfAbsent(selected, key -> new ArrayList<>()).add(action.id());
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
        var value = ActionReport.summary(action);
        value.addProperty("agent", action.agent());
        value.add("sequence", old.get("sequence"));
        value.add("project", old.get("project"));
        records.put(key, value.toString());
        if (action.finished() && !FINISHED_PHASES.contains(old.get("phase").getAsString())) {
            ActionFootprint.save(records, action);
        }
        if (action.finished() && !action.skipped().isEmpty()) {
            saveExceptions(action.id(), "conflicts", action.skipped());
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
        if (!records.containsKey("receipt/" + id)) {
            return false;
        }
        if (!selected.equals(read("receipt/" + id).get("project").getAsString())) {
            throw new IllegalArgumentException("This action belongs to a different project");
        }

        return true;
    }

    void checkRead(UUID id, SelectionAccess access) {
        if (!access.hidden().isEmpty() && (!contains(id)
                || !ActionFootprint.readable(records, id, read("receipt/" + id), access))) {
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
            if (page.size() == 128) {
                records.put(field + "/" + id + "/" + first, page.toString());
                first += page.size();
                page = new JsonArray();
            }
        }

        if (!page.isEmpty()) {
            records.put(field + "/" + id + "/" + first, page.toString());
        }
    }

    JsonObject archivedDetails(UUID id, int offset, int limit) {
        var value = previous(id);
        int skipped = value.get("skipped").getAsInt();
        value.addProperty("conflictsAvailable", skipped == 0 || records.containsKey("conflicts/" + id + "/0"));
        if (skipped > 0) {
            value.addProperty("conflictsTotal", skipped);
        }

        for (String field : List.of("excluded", "conflicts")) {
            String prefix = field + "/" + id + "/";
            int page = offset / 128 * 128;
            var items = new JsonArray();
            String compact = field + "Pages/" + id + "/";
            int base = offset / HistoryExceptions.PAGE * HistoryExceptions.PAGE;
            while (records.containsKey(compact + base) && items.size() < limit) {
                HistoryExceptions.appendDetails(items, records.get(compact + base), Math.max(0, offset - base), limit);
                base += HistoryExceptions.PAGE;
            }
            while (records.containsKey(prefix + page) && items.size() < limit) {
                var data = JsonParser.parseString(records.get(prefix + page)).getAsJsonArray();
                for (int i = Math.max(0, offset - page); i < data.size() && items.size() < limit; i++) {
                    items.add(data.get(i));
                }

                page += 128;
            }
            if (!items.isEmpty()) {
                value.add(field, items);
                int total = field.equals("excluded") ? value.get("excludedTotal").getAsInt() : skipped;
                if (offset + items.size() < total) {
                    value.addProperty(field + "NextOffset", offset + items.size());
                }
            }
        }

        value.addProperty("changesAvailable", false);
        return value;
    }

    JsonObject previous(UUID id) {
        if (!contains(id)) {
            throw new IllegalArgumentException("Unknown action");
        }
        return archived(read("receipt/" + id));
    }

    private JsonObject archived(JsonObject receipt) {
        receipt.addProperty("undoAvailable", undo.available(Values.id(receipt, "action")));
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
    public CompoundTag save(CompoundTag tag,
            HolderLookup.Provider registries) {
        return WorldData.save(CODEC, this, tag, registries);
    }
}
