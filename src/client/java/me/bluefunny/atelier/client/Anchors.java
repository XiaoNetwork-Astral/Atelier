package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.survey.Survey;

public final class Anchors {
    public static final int IDLE_COLOR = 0xff5794ff;
    public static final int AI_COLOR = 0xffc5a0ff;
    private static final int SURVEY_MARGIN = 3;
    private static final int SURVEY_DEPTH = 8;
    private static final long PLAYER_EDIT = 0;
    static final int MAX_NAME_LENGTH = 36;
    private static final Pattern NUMBERED_NAME = Pattern.compile("(?i)(?:选区|region|selection)\\s*[0-9]+");

    private final List<Anchor> anchors = new ArrayList<>();

    public enum Permission {
        READ("atelier.read_only"),
        WRITE("atelier.approved"),
        DENY("atelier.forbidden");

        public final String key;

        Permission(String key) {
            this.key = key;
        }

        public boolean downgradesTo(Permission next) {
            return this != next && (next == DENY || this == WRITE && next == READ);
        }
    }

    record Task(long session, long id) {
    }

    private final Map<Integer, Map<Task, String>> locks = new HashMap<>();
    private final Map<Integer, Integer> parents = new HashMap<>();
    private final Map<Integer, Long> revisions = new HashMap<>();

    public int parent(Anchor a) {
        return parents.getOrDefault(a.id(), 0);
    }

    long revision(Anchor a) {
        return revisions.getOrDefault(a.id(), 0L);
    }

    public Anchor find(int id) {
        for (var a : anchors) {
            if (id == a.id()) {
                return a;
            }
        }

        return null;
    }

    boolean heldBy(int id, long session) {
        var tasks = locks.get(id);
        return tasks != null && tasks.keySet().stream().anyMatch(t -> t.session() == session);
    }

    boolean foreign(Anchor a, long session) {
        var tasks = locks.get(a.id());
        return tasks != null && tasks.keySet().stream().anyMatch(t -> t.session() != session);
    }

    Anchor child(Anchor parent, BlockBox bounds, String name, boolean read) {
        if (!locked(parent) || blocked(parent) || hidden(bounds) || !parent.bounds().contains(bounds.min())
                || !parent.bounds().contains(bounds.max()) || !availableName(name)) {
            throw new IllegalArgumentException("Invalid child selection name or bounds");
        }

        var child = new Anchor(nextId++, bounds.min(), bounds.max(), true, name, 0, true, dimension);
        anchors.add(child);
        parents.put(child.id(), parent.id());
        if (read || readOnly(parent)) {
            permissions.put(child.id(), Permission.READ);
        }

        return child;
    }

    void retireChildren() {
        for (var a : List.copyOf(anchors).reversed()) {
            if (parent(a) != 0 && !locked(a) && anchors.contains(a)) {
                removeAnchor(a);
            }
        }
    }

    public boolean locked(Anchor a) {
        return locks.containsKey(a.id());
    }

    void lock(Task owner, int id, String phase) {
        if (dragCandidate != null && dragCandidate.id() == id) {
            boolean drawing = editStart == null;
            cancelDrag();
            if (drawing) {
                return;
            }
        }
        locks.computeIfAbsent(id, key -> new HashMap<>()).put(owner, phase);
    }

    void release(Task owner) {
        locks.values().removeIf(owners -> {
            owners.remove(owner);
            return owners.isEmpty();
        });
    }

    public String activity(Anchor anchor) {
        var owners = locks.get(anchor.id());
        if (owners != null) {
            if (owners.containsValue("building")) {
                return "building";
            }

            return owners.containsValue("planning") ? "planning" : "inspect";
        }
        if (pending(anchor.id())) {
            return "inspect";
        }
        var result = displayedResult(anchor.id());
        return result == null ? "idle" : result.getValue().state();
    }

    private boolean pending(int id) {
        var session = AtelierClient.session();
        return session.anchors() == this && session.conversations().requesting(id) != null;
    }

    private String dimension = "minecraft:overworld";
    private final Map<Integer, Permission> permissions = new HashMap<>();
    private List<BlockBox> external = List.of();

    record Outcome(String state, boolean unresolved) {
    }

    private final Map<Integer, LinkedHashMap<AtelierSession, Outcome>> results = new HashMap<>();

    Outcome outcome(Anchor a, AtelierSession source) {
        var outcomes = results.get(a.id());
        return outcomes == null ? null : outcomes.get(source);
    }

    void result(Anchor a, AtelierSession source, String state, boolean unresolved) {
        if (state == null) {
            var outcomes = results.get(a.id());
            if (outcomes != null && outcomes.remove(source) != null && outcomes.isEmpty()) {
                results.remove(a.id());
            }
        } else if (find(a.id()) != null) {
            results.computeIfAbsent(a.id(), id -> new LinkedHashMap<>())
                    .putLast(source, new Outcome(state, unresolved));
        }
    }

    private Map.Entry<AtelierSession, Outcome> displayedResult(int id) {
        var outcomes = results.get(id);
        if (outcomes == null) {
            return null;
        }
        Map.Entry<AtelierSession, Outcome> latest = null;
        for (var entry : outcomes.reversed().entrySet()) {
            if (entry.getValue().unresolved()) {
                return entry;
            }
            if (latest == null) {
                latest = entry;
            }
        }
        return latest;
    }

    public AtelierSession resultSource(int id) {
        var entry = displayedResult(id);
        return entry == null ? null : entry.getKey();
    }

    public Permission permission(Anchor a) {
        return permissions.getOrDefault(a.id(), Permission.WRITE);
    }

    public boolean canSetPermission(Anchor a, Permission value) {
        return value != null && currentRoot(a) && !dragging(a) && !downgrading.contains(a.id())
                && (!locked(a) || permission(a).downgradesTo(value));
    }

    public void permission(Anchor a, Permission value) {
        if (!canSetPermission(a, value)) {
            return;
        }
        var before = permission(a);
        if (before == value) {
            return;
        }

        int id = a.id();
        boolean downgrade = before.downgradesTo(value);
        if (downgrade) {
            downgrading.add(id);
        }
        try {
            if (downgrade) {
                downgraded.accept(id, value);
                if (find(id) != a) {
                    return;
                }
            }
            revisions.merge(id, 1L, Long::sum);
            putPermission(id, value);
            if (downgrade) {
                retireFamily(a).forEach(removed::accept);
            }
            changed.run();
        } finally {
            if (downgrade) {
                downgrading.remove(id);
            }
        }
    }

    private void putPermission(int id, Permission value) {
        if (value == Permission.WRITE) {
            permissions.remove(id);
        } else {
            permissions.put(id, value);
        }
    }

    private boolean currentRoot(Anchor a) {
        return a != null && find(a.id()) == a && parent(a) == 0;
    }

    public boolean canSetPersistent(Anchor a) {
        return currentRoot(a) && !dragging(a) && !downgrading.contains(a.id());
    }

    public boolean persistent(Anchor a) {
        return persistent.contains(a.id());
    }

    public boolean setPersistent(Anchor a, boolean enabled) {
        if (!canSetPersistent(a)) {
            return false;
        }

        int id = a.id();
        if (enabled ? persistent.add(id) : persistent.remove(id)) {
            if (enabled) {
                stashKey(a);
            }
            revisions.merge(id, 1L, Long::sum);
            changed.run();
        }
        return true;
    }

    public boolean adopted(Anchor a) {
        return adopted.contains(a.id());
    }

    boolean promote(Anchor a) {
        if (!canSetPersistent(a) || locked(a) || !a.ai() || !here(a) || hidden(a.bounds()) || !adopted.add(a.id())) {
            return false;
        }
        revisions.merge(a.id(), 1L, Long::sum);
        changed.run();
        return true;
    }

    boolean external(List<BlockBox> boxes) {
        if (external.equals(boxes)) {
            return false;
        }
        external = boxes;
        return true;
    }

    private Runnable changed = () -> {
    };
    private Runnable outlineChanged = () -> {
    };
    private IntConsumer removed = id -> {
    };
    private BiConsumer<Integer, Permission> downgraded = (id, permission) -> {
    };
    private final Set<Integer> downgrading = new HashSet<>();

    void onOutlineChange(Runnable listener) {
        outlineChanged = listener;
    }

    private Runnable geometryListener(Anchor a) {
        return persistent(a) || permission(a) != Permission.WRITE ? changed : outlineChanged;
    }

    void onRemove(IntConsumer listener) {
        removed = listener;
    }

    void onDowngrade(BiConsumer<Integer, Permission> listener) {
        downgraded = listener;
    }

    private int nextId = 1;

    void enter(String key, Runnable listener) {
        cancelDrag();
        dimension = key;
        external = List.of();
        changed = listener;
        locks.clear();
    }

    private final Map<Integer, UUID> stashKeys = new HashMap<>();
    private final Set<Integer> persistent = new HashSet<>();
    private final Set<Integer> adopted = new HashSet<>();
    private final Set<Integer> concealed = new HashSet<>();

    public boolean shown(Anchor a) {
        return !concealed.contains(a.id());
    }

    public void shown(Anchor a, boolean visible) {
        if (a == null || find(a.id()) != a) {
            return;
        }
        if (visible) {
            concealed.remove(a.id());
        } else {
            concealed.add(a.id());
        }
    }

    UUID stashKey(Anchor a) {
        return stashKeys.computeIfAbsent(a.id(), ignored -> UUID.randomUUID());
    }

    private final long openedAt = System.currentTimeMillis();
    private final Map<Integer, Long> restoredOrder = new HashMap<>();

    private long creation(Anchor anchor) {
        return restoredOrder.getOrDefault(anchor.id(), (openedAt << 20) + anchor.id());
    }

    private List<ProjectRegions.Root> projectRoots() {
        return publishedEntries().filter(a -> parent(a) == 0 && !hidden(a.bounds()))
                .sorted(Comparator.comparingLong(this::creation))
                .map(a -> new ProjectRegions.Root(a.id(), stashKey(a), a.bounds()))
                .toList();
    }

    JsonArray projectData() {
        var data = new JsonArray();
        projectRoots().forEach(root -> data.add(root.encode()));
        return data;
    }

    JsonObject stash(Anchor a) {
        if (!canStash(a)) {
            throw new IllegalArgumentException("Choose a visible, stable parent selection in this dimension");
        }
        var saved = savedEntry(a);
        saved.addProperty("key", stashKey(a).toString());
        saved.addProperty("readOnly", readOnly(a));
        return saved;
    }

    private JsonObject savedEntry(Anchor a) {
        var saved = new JsonObject();
        saved.addProperty("created", Long.toString(creation(a)));
        saved.addProperty("name", a.name());
        saved.addProperty("number", a.number());
        saved.addProperty("ai", a.ai());
        saved.addProperty("box", a.box());
        saved.add("from", Values.point(a.from()));
        saved.add("to", Values.point(a.to()));
        return saved;
    }

    private JsonObject persistentEntry(Anchor a) {
        var saved = savedEntry(a);
        saved.addProperty("adopted", adopted(a));
        saved.addProperty("permission", permission(a).name());
        return saved;
    }

    boolean canStash(Anchor a) {
        return a != null && find(a.id()) == a && here(a) && parent(a) == 0
                && !dragging(a) && !blocked(a) && !hidden(a.bounds());
    }

    void restore(JsonObject entries, ClientLevel level) {
        var restored = new ArrayList<Anchor>();
        var readOnly = new HashSet<Integer>();
        var numbers = new HashSet<Integer>();
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var a : anchors) {
            if (here(a)) {
                numbers.add(a.number());
            }
        }

        var keys = new HashMap<Integer, UUID>();
        var order = new HashMap<Integer, Long>();
        var persistedKeys = new HashSet<UUID>();
        persistent.forEach(id -> persistedKeys.add(stashKeys.get(id)));
        for (var item : entries.entrySet()) {
            UUID key = UUID.fromString(item.getKey());
            if (persistedKeys.contains(key)) {
                continue;
            }
            var saved = item.getValue().getAsJsonObject();
            var from = Values.point(saved, "from");
            var to = Values.point(saved, "to");
            var name = Values.text(saved, "name", "").strip();
            int number = Values.integer(saved, "number", 0, 0, 1_000_000);
            boolean box = Values.flag(saved, "box", false);
            if (!level.isInWorldBounds(from) || !level.isInWorldBounds(to) || !box && !from.equals(to)
                    || hidden(BlockBox.of(from, to))
                    || !name.isEmpty() && (!availableName(name) || !names.add(name))) {
                throw new IllegalArgumentException("Invalid or duplicate saved selection");
            }
            if (name.isEmpty() && (number == 0 || !numbers.add(number))) {
                number = 1;

                while (!numbers.add(number)) {
                    number++;
                }
            }
            int id = nextId + restored.size();
            keys.put(id, key);
            order.put(id, saved.has("created") ? saved.get("created").getAsLong() : (long) id);
            restored.add(new Anchor(id, from, to, box, name, number, Values.flag(saved, "ai", false), dimension));
            if (Values.flag(saved, "readOnly", true)) {
                readOnly.add(id);
            }
        }

        nextId += restored.size();
        anchors.addAll(restored);
        stashKeys.putAll(keys);
        restoredOrder.putAll(order);
        readOnly.forEach(id -> permissions.put(id, Permission.READ));
    }

    private record SavedAnchor(BlockPos from, BlockPos to, boolean box, String name, int number,
            long created, boolean ai, boolean adopted, Permission permission) {
        static SavedAnchor decode(JsonObject saved, Predicate<BlockPos> inBounds) {
            var from = Values.point(saved, "from");
            var to = Values.point(saved, "to");
            var name = Values.text(saved, "name", "").strip();
            int number = Values.integer(saved, "number", -1, 0, 1_000_000);
            boolean box = Values.flag(saved, "box", false);
            boolean ai = Values.flag(saved, "ai", false);
            boolean adopted = Values.flag(saved, "adopted", false);
            if (!saved.has("name") || !saved.has("box") || !saved.has("ai") || !saved.has("adopted")
                    || !inBounds.test(from) || !inBounds.test(to) || !box && !from.equals(to)
                    || !name.isEmpty() && !validName(name) || adopted && !ai) {
                throw new IllegalArgumentException("Invalid persistent selection");
            }
            long created = Long.parseLong(Values.required(saved, "created"));
            var permission = Permission.valueOf(Values.required(saved, "permission"));
            return new SavedAnchor(from, to, box, name, number, created, ai, adopted, permission);
        }

        Anchor anchor(int id, String dimension, Set<String> names, BitSet numbers) {
            String label = name;
            int index = number;
            if (!label.isEmpty() && !names.add(label)) {
                label = "";
                index = 0;
            }
            if (label.isEmpty()) {
                if (index == 0 || numbers.get(index)
                        || names.contains(I18n.get("atelier.region", index))) {
                    index = numbers.nextClearBit(1);
                    while (names.contains(I18n.get("atelier.region", index))) {
                        index = numbers.nextClearBit(index + 1);
                    }
                }
                names.add(I18n.get("atelier.region", index));
            }
            numbers.set(index);
            return new Anchor(id, from, to, box, label, index, ai, dimension);
        }
    }

    private Map<UUID, Anchor> keyedAnchors() {
        var keyed = new HashMap<UUID, Anchor>();
        for (var a : anchors) {
            var key = stashKeys.get(a.id());
            if (key != null) {
                keyed.put(key, a);
            }
        }
        return keyed;
    }

    private void applySaved(Anchor a, UUID key, SavedAnchor saved) {
        int id = a.id();
        stashKeys.put(id, key);
        restoredOrder.put(id, saved.created());
        persistent.add(id);
        if (saved.adopted()) {
            adopted.add(id);
        } else {
            adopted.remove(id);
        }
        putPermission(id, saved.permission());
    }

    void restorePersistent(JsonObject entries, ClientLevel level) {
        restorePersistent(entries, level.dimension().identifier().toString(), level::isInWorldBounds);
    }

    void restorePersistent(JsonObject entries, String dimension, Predicate<BlockPos> inBounds) {
        if (entries.isEmpty()) {
            return;
        }

        var restored = new LinkedHashMap<UUID, SavedAnchor>();
        var used = keyedAnchors();
        for (var item : entries.entrySet()) {
            var key = persistentKey(item.getKey());
            if (used.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate persistent selection key");
            }
            restored.put(key, SavedAnchor.decode(item.getValue().getAsJsonObject(), inBounds));
        }
        installPersistent(Map.of(), restored, dimension);
    }

    private static UUID persistentKey(String text) {
        var key = UUID.fromString(text);
        if (!key.toString().equals(text)) {
            throw new IllegalArgumentException("Invalid persistent selection key");
        }
        return key;
    }

    void reconcilePersistent(JsonObject before, JsonObject after, ClientLevel level) {
        var key = level.dimension().identifier().toString();
        var updates = new LinkedHashMap<UUID, SavedAnchor>();
        for (var item : after.entrySet()) {
            if (!item.getValue().equals(before.get(item.getKey()))) {
                updates.put(persistentKey(item.getKey()),
                        SavedAnchor.decode(item.getValue().getAsJsonObject(), level::isInWorldBounds));
            }
        }
        for (var item : before.entrySet()) {
            if (!after.has(item.getKey())) {
                updates.put(persistentKey(item.getKey()), null);
            }
        }
        if (updates.isEmpty()) {
            return;
        }

        var existing = persistentTargets(before, key, updates.keySet());
        for (var item : existing.entrySet()) {
            var saved = updates.get(item.getKey());
            if (saved != null && saved.ai() != item.getValue().ai()) {
                throw new IllegalArgumentException("Persistent selection creator cannot change");
            }
        }
        boolean notified = false;
        for (var item : existing.entrySet()) {
            var a = item.getValue();
            int id = a.id();
            if (find(id) != a) {
                throw new IllegalStateException("Persistent selection changed during task release");
            }
            if (!lockedFamily(a)) {
                continue;
            }
            downgrading.add(id);
            try {
                var saved = updates.get(item.getKey());
                Permission next = saved == null ? null : saved.permission();
                downgraded.accept(id, next != null && permission(a).downgradesTo(next) ? next : null);
            } finally {
                downgrading.remove(id);
            }
            notified = true;
        }
        if (notified) {
            var current = persistentTargets(before, key, updates.keySet());
            for (var item : existing.entrySet()) {
                if (current.get(item.getKey()) != item.getValue()) {
                    throw new IllegalStateException("Persistent selection changed during task release");
                }
            }
        }
        installPersistent(existing, updates, key);
    }

    private Map<UUID, Anchor> persistentTargets(JsonObject before, String dimension, Set<UUID> keys) {
        var targets = new LinkedHashMap<UUID, Anchor>();
        var keyed = keyedAnchors();
        for (var key : keys) {
            var old = keyed.get(key);
            var expected = before.get(key.toString());
            if (expected == null
                    ? old != null
                    : old == null || !persistent(old)
                            || !dimension.equals(old.dimension()) || dragging(old) || downgrading.contains(old.id())
                            || !expected.equals(persistentEntry(old))) {
                throw new IllegalStateException("Persistent selection changed before refresh");
            }
            if (old != null) {
                targets.put(key, old);
            }
        }
        return targets;
    }

    boolean lockedFamily(Anchor a) {
        for (int id : locks.keySet()) {
            if (rootId(id) == a.id()) {
                return true;
            }
        }
        return false;
    }

    private void installPersistent(Map<UUID, Anchor> existing, Map<UUID, SavedAnchor> updates, String dimension) {
        // The managed list distinguishes worlds; only labels in the target dimension can conflict.
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        var numbers = new BitSet();
        for (var a : anchors) {
            if (!dimension.equals(a.dimension())) {
                continue;
            }
            var key = stashKeys.get(a.id());
            if (key == null || !existing.containsKey(key)) {
                names.add(a.title());
                numbers.set(a.number());
            }
        }
        var retired = new ArrayList<Integer>();
        for (var entry : updates.entrySet()) {
            var key = entry.getKey();
            var old = existing.get(key);
            var saved = entry.getValue();
            if (old != null) {
                retired.addAll(retireFamily(old));
                if (saved == null) {
                    forget(old);
                    retired.add(old.id());
                    continue;
                }
            }

            var a = saved.anchor(old == null ? nextId++ : old.id(), dimension, names, numbers);
            if (old == null) {
                anchors.add(a);
            } else {
                anchors.set(anchors.indexOf(old), a);
                revisions.merge(a.id(), 1L, Long::sum);
            }
            applySaved(a, key, saved);
        }
        retired.forEach(removed::accept);
    }

    void leave() {
        changed = () -> {
        };
        locks.clear();
        clear();
        nextId = 1;
    }

    public boolean here(Anchor a) {
        return dimension.equals(a.dimension());
    }

    public boolean blocked(Anchor a) {
        return permission(a) == Permission.DENY;
    }

    public boolean readOnly(Anchor a) {
        return permission(a) == Permission.READ;
    }

    public boolean hasHidden() {
        return !external.isEmpty() || !permissions.isEmpty()
                && anchors.stream().anyMatch(a -> here(a) && blocked(a) && published(a) != null);
    }

    boolean readableSnapshot(JsonObject snapshot) {
        return !hasHidden() || HistoryAreas.snapshot(snapshot, dimension, this::hidden);
    }

    void redact(JsonObject snapshot) {
        if (!snapshot.has("points")) {
            return;
        }
        snapshot.getAsJsonArray("points").asList().removeIf(item -> hidden(Values.box(item.getAsJsonObject())));
        snapshot.remove("pointSpan");
        if (snapshot.has("position") && hidden(BlockBox.of(Values.point(snapshot, "position")))) {
            snapshot.remove("position");
        }
    }

    public boolean hidden(BlockBox box) {
        for (var area : external) {
            if (addsOverlap(null, box, area)) {
                return true;
            }
        }
        if (!permissions.isEmpty()) {
            for (var candidate : anchors) {
                if (here(candidate) && blocked(candidate)) {
                    var a = published(candidate);
                    if (a != null && addsOverlap(null, box, a.bounds())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    List<BlockBox> privateAreas() {
        return publishedEntries().filter(a -> parent(a) == 0 && blocked(a)).map(Anchor::bounds).toList();
    }

    JsonObject temporaryOutlines(String key) {
        var outlines = new JsonObject();
        for (var candidate : anchors) {
            var a = published(candidate);
            if (a != null && key.equals(a.dimension()) && parent(a) == 0 && !persistent(a)) {
                outlines.add(stashKey(a).toString(), Values.box(a.bounds()));
            }
        }
        var args = new JsonObject();
        args.addProperty("dimension", key);
        args.add("outlines", outlines);
        return args;
    }

    JsonObject restrictions(String key) {
        var deny = new JsonArray();
        var read = new JsonArray();
        var aiDeny = new JsonArray();
        var aiRead = new JsonArray();
        var outlines = new JsonObject();
        var saved = new JsonObject();
        for (var candidate : anchors) {
            var a = published(candidate);
            if (a == null || !key.equals(a.dimension()) || parent(a) != 0) {
                continue;
            }
            if (persistent(a)) {
                saved.add(stashKeys.get(a.id()).toString(), persistentEntry(a));
                continue;
            }

            var bounds = Values.box(a.bounds());
            outlines.add(stashKey(a).toString(), bounds);
            boolean personal = a.ai() && !adopted(a);
            if (blocked(a)) {
                (personal ? aiDeny : deny).add(bounds);
            } else if (readOnly(a)) {
                (personal ? aiRead : read).add(bounds);
            }
        }

        var args = new JsonObject();
        args.addProperty("dimension", key);
        args.add("private", deny);
        args.add("read_only", read);
        args.add("ai_private", aiDeny);
        args.add("ai_read_only", aiRead);
        args.add("outlines", outlines);
        args.add("persistent", saved);
        return args;
    }

    public List<Anchor> managed() {
        return parents.isEmpty() ? List.copyOf(anchors) : subtree(0);
    }

    List<Anchor> family(int id) {
        return !parents.containsKey(id) && !hasChildren(id) ? List.of() : subtree(rootId(id));
    }

    boolean hasChildren(int id) {
        return parents.containsValue(id);
    }

    int descendants(Anchor root) {
        if (parent(root) != 0) {
            return 0;
        }
        int count = 0;
        for (int parent : parents.values()) {
            if (rootId(parent) == root.id()) {
                count++;
            }
        }

        return count;
    }

    private int rootId(int id) {
        Integer parent;
        while ((parent = parents.get(id)) != null) {
            id = parent;
        }

        return id;
    }

    // Iterative preorder keeps transient agent families together even for wide projects.
    private List<Anchor> subtree(int root) {
        var children = new HashMap<Integer, List<Anchor>>();
        for (var a : anchors) {
            int parent = parent(a);
            if (parent != 0 || root == 0) {
                children.computeIfAbsent(parent, k -> new ArrayList<>()).add(a);
            }
        }

        var stack = new ArrayDeque<Anchor>();
        if (root == 0) {
            stack.addAll(children.getOrDefault(0, List.of()));
        } else {
            stack.push(find(root));
        }

        var ordered = new ArrayList<Anchor>();
        while (!stack.isEmpty()) {
            var a = stack.pop();
            ordered.add(a);
            var direct = children.get(a.id());
            if (direct != null) {
                for (var child : direct.reversed()) {
                    stack.push(child);
                }
            }
        }

        return List.copyOf(ordered);
    }

    public int color(Anchor a, String activity) {
        if (blocked(a)) {
            return 0xffff6574;
        }
        return tint(activity, a.ai());
    }

    public static int tint(String activity, boolean ai) {
        return switch (activity) {
            case "building" -> 0xffffad28;
            case "inspect" -> 0xff66ccff;
            case "planning" -> 0xffff8ad8;
            case "complete" -> 0xff57efa5;
            case "blocked", "failed", "conflict" -> 0xffffed58;
            default -> ai ? AI_COLOR : IDLE_COLOR;
        };
    }

    public static String state(String activity) {
        return I18n.get("atelier.region." + activity);
    }

    public Anchor extendablePoint() {
        if (dragging()) {
            return null;
        }
        for (var a : anchors.reversed()) {
            if (!a.ai() && here(a)) {
                return a.isPoint() && !downgrading.contains(a.id()) && idle(a) ? a : null;
            }
        }
        return null;
    }

    private Anchor editStart;
    private Anchor dragCandidate;
    private BlockPos grip;
    private boolean shiftBox;
    private boolean airDrag;
    private long dragStart;
    private BlockPos offset = BlockPos.ZERO;
    private Anchor rejected;
    private boolean outOfBounds;

    public boolean dragging(Anchor a) {
        return a != null && dragCandidate != null && dragCandidate.id() == a.id();
    }

    public boolean airDrag() {
        return airDrag;
    }

    public void holdAir() {
        if (dragging() && !airDrag) {
            airDrag = true;
            offset = BlockPos.ZERO;
        }
    }

    public void cancelDrag() {
        if (dragging() && find(dragCandidate.id()) == dragCandidate) {
            if (editStart == null) {
                removeAnchor(dragCandidate);
            } else if (dragCandidate != editStart) {
                anchors.set(anchors.indexOf(dragCandidate), editStart);
            }
        }
        resetDrag();
    }

    public boolean editing() {
        return editStart != null;
    }

    private boolean idle(Anchor a) {
        if (locked(a) || pending(a.id())) {
            return false;
        }
        var result = displayedResult(a.id());
        return result == null || !result.getValue().unresolved();
    }

    public boolean editable(Anchor a) {
        return currentRoot(a) && (!a.ai() || adopted(a)) && !a.isPoint() && here(a)
                && !downgrading.contains(a.id()) && idle(a);
    }

    public boolean beginEdit(Anchor a, BlockPos point, boolean move) {
        if (dragging() || !editable(a) || !a.bounds().contains(point)
                || !move && !point.equals(a.from()) && !point.equals(a.to())) {
            return false;
        }

        editStart = a;
        dragCandidate = a;
        grip = point.immutable();
        shiftBox = move;
        dragStart = System.nanoTime();
        return true;
    }

    // Only the part of the intersection outside the original inclusive block bounds is new occupation.
    private static boolean addsOverlap(BlockBox original, BlockBox next, BlockBox other) {
        var a = next.min();
        var b = next.max();
        var c = other.min();
        var d = other.max();
        int minX = Math.max(a.getX(), c.getX());
        int minY = Math.max(a.getY(), c.getY());
        int minZ = Math.max(a.getZ(), c.getZ());
        int maxX = Math.min(b.getX(), d.getX());
        int maxY = Math.min(b.getY(), d.getY());
        int maxZ = Math.min(b.getZ(), d.getZ());
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            return false;
        }
        if (original == null) {
            return true;
        }

        var min = original.min();
        var max = original.max();
        return minX < min.getX() || minY < min.getY() || minZ < min.getZ()
                || maxX > max.getX() || maxY > max.getY() || maxZ > max.getZ();
    }

    private boolean fitsFootprint(int id, Permission permission, BlockBox original, BlockBox next, long session) {
        for (var area : external) {
            if (addsOverlap(original, next, area)) {
                return false;
            }
        }

        for (var candidate : anchors) {
            if (candidate.id() == id || !here(candidate)) {
                continue;
            }
            var other = published(candidate);
            if (other == null) {
                continue;
            }
            int parent = parent(other);
            boolean child = id != 0 && parent == id;
            var access = permission(other);
            boolean restricted = access == Permission.DENY
                    || parent == 0 && permission == Permission.WRITE && access == Permission.READ;
            boolean occupied = session == PLAYER_EDIT
                    ? locked(other)
                    : access == Permission.WRITE && foreign(other, session);
            if (child || restricted || occupied) {
                var bounds = other.bounds();
                if (child && (!next.contains(bounds.min()) || !next.contains(bounds.max()))
                        || (restricted || occupied) && addsOverlap(original, next, bounds)) {
                    return false;
                }
            }
        }
        return true;
    }

    public Anchor rejectedDrag() {
        return rejected;
    }

    public boolean dragOutOfBounds() {
        return rejected != null && outOfBounds;
    }

    public static boolean selectable(BlockPos point) {
        var world = AtelierClient.workLevel();
        return point != null && world != null && world.isInWorldBounds(point)
                && world.getWorldBorder().isWithinBounds(point);
    }

    private static boolean withinWorld(BlockBox bounds) {
        return selectable(bounds.min()) && selectable(bounds.max());
    }

    public boolean movingCorner(Anchor a, boolean first) {
        return dragging(a) && sizing() && (editStart != null && grip.equals(editStart.from())) == first;
    }

    public boolean sizing() {
        return dragging() && !shiftBox;
    }

    public BlockPos dragTarget(BlockPos base) {
        return base == null ? null : base.offset(offset);
    }

    public boolean scroll(Direction direction, int steps, Predicate<BlockPos> reachable) {
        if (!sizing() || steps == 0) {
            return false;
        }
        var a = rejected != null ? rejected : dragCandidate;
        var end = movingCorner(a, true) ? a.from() : a.to();
        var candidate = end.relative(direction, steps);
        if (!reachable.test(candidate) || candidate.equals(end)) {
            return false;
        }

        offset = offset.relative(direction, steps);
        updateDrag(candidate);
        return true;
    }

    private int freeNumber(String dimension) {
        var used = new BitSet();
        for (var entry : anchors) {
            if (dimension.equals(entry.dimension())) {
                used.set(entry.number());
            }
        }

        return used.nextClearBit(1);
    }

    public boolean add(BlockPos point) {
        return addPoint(point, false);
    }

    public boolean begin(BlockPos point) {
        return addPoint(point, true);
    }

    private boolean addPoint(BlockPos point, boolean draw) {
        if (!selectable(point)) {
            return false;
        }
        finishDrag();
        var access = AtelierClient.session().workspace().defaultPermission(false);
        var fixed = point.immutable();
        if (!fitsFootprint(0, access, null, BlockBox.of(fixed), PLAYER_EDIT)) {
            return false;
        }

        var a = new Anchor(nextId++, fixed, fixed, false, "", freeNumber(dimension), false, dimension);
        anchors.add(a);
        if (access != Permission.WRITE) {
            permissions.put(a.id(), access);
        }
        if (draw) {
            dragCandidate = a;
            dragStart = System.nanoTime();
        } else {
            geometryListener(a).run();
        }
        return true;
    }

    public boolean dragging() {
        return dragCandidate != null;
    }

    public boolean dragHints() {
        return dragging() && (dragStart == 0 || System.nanoTime() - dragStart >= 150_000_000L);
    }

    public void finishDrag() {
        if (!dragging()) {
            return;
        }
        var current = dragCandidate;
        var bounds = current.bounds();
        if (rejected != null || !currentDrag() || !withinWorld(bounds) || !fitsDrag(bounds)) {
            cancelDrag();
            return;
        }

        boolean edited = !current.equals(editStart);
        if (!edited) {
            anchors.set(anchors.indexOf(current), editStart);
        } else if (editStart != null) {
            revisions.merge(current.id(), 1L, Long::sum);
        }
        resetDrag();
        if (edited) {
            geometryListener(current).run();
        }
    }

    private void resetDrag() {
        dragCandidate = null;
        rejected = null;
        editStart = null;
        grip = null;
        offset = BlockPos.ZERO;
        airDrag = false;
        shiftBox = false;
    }

    private boolean currentDrag() {
        return find(dragCandidate.id()) == dragCandidate && here(dragCandidate) && idle(dragCandidate);
    }

    private boolean fitsDrag(BlockBox next) {
        var original = editStart == null ? null : editStart.bounds();
        return fitsFootprint(dragCandidate.id(), permission(dragCandidate), original, next, PLAYER_EDIT);
    }

    public void drag(BlockPos end) {
        if (dragging() && end != null) {
            updateDrag(dragTarget(end).immutable());
        }
    }

    private void updateDrag(BlockPos end) {
        if (!currentDrag()) {
            cancelDrag();
            return;
        }
        var current = dragCandidate;
        Anchor next;
        if (editStart == null) {
            next = current.to().equals(end) ? current : current.withEnd(end);
        } else {
            var a = editStart;
            if (shiftBox) {
                var delta = end.subtract(grip);
                next = new Anchor(a.id(), a.from().offset(delta), a.to().offset(delta), true, a.name(), a.number(),
                        a.ai(), a.dimension());
            } else if (grip.equals(a.from())) {
                next = new Anchor(a.id(), end, a.to(), true, a.name(), a.number(), a.ai(), a.dimension());
            } else {
                next = a.withEnd(end);
            }
        }

        var bounds = next.bounds();
        outOfBounds = !withinWorld(bounds);
        if (outOfBounds || !fitsDrag(bounds)) {
            rejected = next;
            return;
        }
        rejected = null;
        if (!current.equals(next)) {
            anchors.set(anchors.indexOf(current), next);
            dragCandidate = next;
            dragStart = 0;
        }
    }

    // The live gesture is rendered locally; only committed geometry reaches access rules or AI context.
    private Anchor published(Anchor a) {
        return a == dragCandidate ? editStart : a;
    }

    private Stream<Anchor> publishedEntries() {
        return anchors.stream().map(this::published).filter(a -> a != null && here(a));
    }

    public int size() {
        return anchors.size();
    }

    public int lastId() {
        return anchors.isEmpty() ? 0 : anchors.getLast().id();
    }

    public boolean extend(BlockPos second) {
        Anchor last = extendablePoint();
        if (last == null || !selectable(second)) {
            return false;
        }

        var next = last.withEnd(second.immutable());
        if (!fitsFootprint(last.id(), permission(last), last.bounds(), next.bounds(), PLAYER_EDIT)) {
            return false;
        }
        anchors.set(anchors.indexOf(last), next);
        revisions.merge(last.id(), 1L, Long::sum);
        geometryListener(next).run();
        return true;
    }

    public boolean hasSelection() {
        return anchors.stream().anyMatch(this::here);
    }

    public List<Anchor> entries() {
        return anchors.stream().filter(this::here).toList();
    }

    boolean availableName(String name) {
        return validName(name) && named(dimension, name, 0) == null;
    }

    private static boolean validName(String name) {
        return !name.isBlank() && name.length() <= MAX_NAME_LENGTH && !NUMBERED_NAME.matcher(name).matches()
                && name.codePoints().noneMatch(c -> {
                    int type = Character.getType(c);
                    return Character.isISOControl(c) || c == 167 || type == Character.FORMAT
                            || type == Character.SURROGATE;
                });
    }

    private Anchor named(String dimension, String name, int exceptId) {
        for (var a : anchors) {
            if (a.id() != exceptId && dimension.equals(a.dimension()) && a.title().equalsIgnoreCase(name)) {
                return a;
            }
        }

        return null;
    }

    private int selectionLimit = 32;

    void selectionLimit(int value) {
        selectionLimit = Math.clamp(value, 0, 256);
    }

    JsonObject mark(JsonObject args) {
        if (!Set.of("from", "to", "name").containsAll(args.keySet())) {
            throw new IllegalArgumentException("Only from, to and name are supported");
        }
        var name = Values.required(args, "name");
        if (!validName(name)) {
            throw new IllegalArgumentException("Use a short selection name, excluding numbered defaults");
        }
        var box = Values.box(args);
        if (hidden(box)) {
            throw new IllegalArgumentException("This area is private");
        }

        for (var point : List.of(box.min(), box.max())) {
            if (!AtelierClient.workLevel().isInWorldBounds(point)
                    || !AtelierClient.workLevel().getWorldBorder().isWithinBounds(point)) {
                throw new IllegalArgumentException("Selection outside the world");
            }
        }

        var existing = named(dimension, name, 0);
        if (existing != null) {
            if (existing.ai() && parent(existing) == 0 && existing.name().equals(name)
                    && existing.bounds().equals(box)) {
                return describe(existing);
            }

            throw new IllegalArgumentException("Use a unique selection name");
        }
        if (anchors.stream().filter(a -> a.ai() && !adopted(a) && parent(a) == 0).count() >= selectionLimit) {
            throw new IllegalArgumentException(
                    "The server allows " + selectionLimit + " AI parent selections. Reuse existing selections.");
        }

        var marker = new Anchor(nextId++, box.min(), box.max(), true, name, 0, true, dimension);
        anchors.add(marker);
        putPermission(marker.id(), AtelierClient.session().workspace().defaultPermission(true));
        geometryListener(marker).run();
        return describe(marker);
    }

    boolean canResize(Anchor a, BlockBox next, long session) {
        if (!currentRoot(a) || !here(a) || !heldBy(a.id(), session) || foreign(a, session) || dragging(a)
                || downgrading.contains(a.id())) {
            return false;
        }
        var old = a.bounds();
        return !old.equals(next) && withinWorld(next) && !hidden(old) && !hidden(next)
                && fitsFootprint(a.id(), permission(a), old, next, session);
    }

    JsonObject resize(Anchor a, BlockBox next) {
        if (a == null || find(a.id()) != a || dragging(a) || downgrading.contains(a.id())) {
            throw new IllegalStateException("The selection changed before approval");
        }
        int index = anchors.indexOf(a);
        var replacement = a.resized(next);
        anchors.set(index, replacement);
        revisions.merge(a.id(), 1L, Long::sum);
        geometryListener(replacement).run();
        return describe(replacement);
    }

    public boolean rename(int index, String value) {
        return rename(managed().get(index), value);
    }

    boolean rename(Anchor old, String value) {
        if (find(old.id()) != old || locked(old) || dragging(old) || downgrading.contains(old.id())) {
            return false;
        }

        String name = value.strip();
        if (old.name().equals(name) || old.title().equals(name)) {
            return true;
        }
        if (!name.isEmpty() && (!validName(name) || named(old.dimension(), name, old.id()) != null)) {
            return false;
        }

        anchors.set(anchors.indexOf(old), new Anchor(old.id(), old.from(), old.to(), old.box(), name,
                name.isEmpty() ? freeNumber(old.dimension()) : 0, old.ai(), old.dimension()));
        revisions.merge(old.id(), 1L, Long::sum);
        if (parent(old) == 0 && persistent(old)) {
            changed.run();
        }
        return true;
    }

    public void remove(int index) {
        var target = managed().get(index);
        removeAnchor(target);
    }

    void removeAnchor(Anchor target) {
        if (locked(target) || find(target.id()) != target) {
            return;
        }
        for (var a : List.copyOf(anchors)) {
            if (parent(a) == target.id()) {
                removeAnchor(a);
            }
        }

        if (find(target.id()) != target || locked(target) || hasChildren(target.id())) {
            return;
        }
        var notify = parent(target) == 0 && published(target) != null ? geometryListener(target) : null;
        if (dragging(target)) {
            resetDrag();
        }
        forget(target);
        removed.accept(target.id());
        if (notify != null) {
            notify.run();
        }
    }

    private List<Integer> retireFamily(Anchor root) {
        locks.remove(root.id());
        if (!hasChildren(root.id())) {
            return List.of();
        }
        var family = subtree(root.id());
        var retired = new ArrayList<Integer>(family.size() - 1);
        for (var a : family.reversed()) {
            if (a != root) {
                forget(a);
                retired.add(a.id());
            }
        }
        return retired;
    }

    private void forget(Anchor a) {
        anchors.remove(a);
        int id = a.id();
        locks.remove(id);
        parents.remove(id);
        permissions.remove(id);
        stashKeys.remove(id);
        persistent.remove(id);
        concealed.remove(id);
        adopted.remove(id);
        restoredOrder.remove(id);
        revisions.remove(id);
        results.remove(id);
    }

    public void clear() {
        if (!locks.isEmpty() || anchors.isEmpty()) {
            return;
        }
        Runnable notify = null;
        for (var a : anchors) {
            if (parent(a) == 0 && published(a) != null) {
                notify = geometryListener(a);
                if (notify == changed) {
                    break;
                }
            }
        }
        resetDrag();
        var old = List.copyOf(anchors);
        anchors.clear();
        permissions.clear();
        stashKeys.clear();
        persistent.clear();
        concealed.clear();
        adopted.clear();
        restoredOrder.clear();
        parents.clear();
        revisions.clear();
        results.clear();
        old.forEach(a -> removed.accept(a.id()));
        if (notify != null) {
            notify.run();
        }
    }

    public boolean hasLocks() {
        return !locks.isEmpty();
    }

    public List<BlockBox> all() {
        List<BlockBox> result = new ArrayList<>(anchors.size());
        for (Anchor anchor : entries()) {
            result.add(BlockBox.of(anchor.from(), anchor.to()));
        }

        return List.copyOf(result);
    }

    public JsonObject snapshot(Minecraft client) {
        if (client == null || client.level == null || client.player == null) {
            JsonObject error = new JsonObject();
            error.addProperty("ok", false);
            error.addProperty("error", "A player and world are required to capture anchor context.");
            return error;
        }

        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("ok", true);
        snapshot.addProperty("dimension", AtelierClient.workLevel().dimension().identifier().toString());
        var origin = AtelierClient.visitOrigin();
        if (AtelierClient.workLevel() == client.level) {
            var position = client.player.blockPosition();
            if (!hidden(BlockBox.of(position))) {
                snapshot.add("position", Values.point(position));
            }
            snapshot.addProperty("yaw", client.player.getYRot());
            snapshot.addProperty("pitch", client.player.getXRot());
        } else if (origin != null) {
            var position = Values.point(origin, "position");
            if (!hidden(BlockBox.of(position))) {
                snapshot.add("position", Values.point(position));
            }
            snapshot.add("yaw", origin.get("yaw"));
            snapshot.add("pitch", origin.get("pitch"));
        }
        JsonArray points = new JsonArray();
        var visible = publishedEntries().filter(a -> !hidden(a.bounds())).toList();
        var leaders = new HashMap<Integer, Integer>();
        for (var group : ProjectRegions.groups(projectRoots())) {
            for (var root : group.members()) {
                leaders.put(root.id(), group.leader().id());
            }
        }

        for (var anchor : visible) {
            var point = describe(anchor);
            Integer region = leaders.get(rootId(anchor.id()));
            if (region != null) {
                point.addProperty("projectRegion", region);
            }
            points.add(point);
        }

        snapshot.addProperty("aiParentLimit", selectionLimit);
        snapshot.add("points", points);
        var playerAnchors = visible.stream().filter(a -> !a.ai()).toList();
        if (playerAnchors.size() == 2 && playerAnchors.getFirst().isPoint()
                && playerAnchors.getLast().isPoint()) {
            var first = playerAnchors.getFirst().from();
            var second = playerAnchors.getLast().from();
            if (!hidden(BlockBox.of(first, second))) {
                var level = AtelierClient.workLevel();
                var span = pointSpan(first, second, area -> level.isInWorldBounds(area.min())
                        && level.isInWorldBounds(area.max()) && level.getWorldBorder().isWithinBounds(area.min())
                        && level.getWorldBorder().isWithinBounds(area.max()) && !hidden(area));
                snapshot.add("pointSpan", span);
            }
        }

        return snapshot;
    }

    JsonObject describe(Anchor anchor) {
        JsonObject point = new JsonObject();
        point.addProperty("id", anchor.id());
        if (parent(anchor) != 0) {
            point.addProperty("parent", parent(anchor));
        }

        point.addProperty("label", anchor.title());
        if (anchor.ai()) {
            point.addProperty("creator", "AI");
        }
        if (anchor.ai() || readOnly(anchor)) {
            point.addProperty("readOnly", readOnly(anchor));
        }

        if (!anchor.name().isEmpty()) {
            point.addProperty("name", anchor.name());
        }
        point.add("from", Values.point(anchor.from()));
        point.add("to", Values.point(anchor.to()));
        return point;
    }

    public static JsonObject pointSpan(BlockPos first, BlockPos second) {
        return pointSpan(first, second, area -> true);
    }

    private static JsonObject pointSpan(BlockPos first, BlockPos second, Predicate<BlockBox> surveyable) {
        long dx = (long) second.getX() - first.getX();
        long dy = (long) second.getY() - first.getY();
        long dz = (long) second.getZ() - first.getZ();
        var delta = new JsonArray();
        delta.add(dx);
        delta.add(dy);
        delta.add(dz);

        String northSouth = dz < 0 ? "north" : dz > 0 ? "south" : "";
        String eastWest = dx < 0 ? "west" : dx > 0 ? "east" : "";
        double horizontal = Math.hypot(dx, dz);
        var span = new JsonObject();
        span.add("from", Values.point(first));
        span.add("to", Values.point(second));
        span.add("delta", delta);
        span.addProperty("horizontalDirection", dx == 0 && dz == 0 ? "none" : northSouth + eastWest);
        span.addProperty("horizontalDistance", horizontal);
        span.addProperty("verticalDelta", dy);
        span.addProperty("distance", Math.hypot(horizontal, dy));
        span.addProperty("manhattan", Math.abs(dx) + Math.abs(dy) + Math.abs(dz));
        if ((dx == 0) != (dz == 0)) {
            span.addProperty("lengthAxis", dx == 0 ? "z" : "x");
            span.addProperty("widthAxis", dx == 0 ? "x" : "z");
        }

        var bounds = BlockBox.of(first, second);
        var padded = BlockBox.of(bounds.min().offset(-SURVEY_MARGIN, -SURVEY_DEPTH, -SURVEY_MARGIN),
                bounds.max().offset(SURVEY_MARGIN, SURVEY_MARGIN, SURVEY_MARGIN));
        if (padded.contains(bounds.min()) && padded.contains(bounds.max()) && surveyable.test(padded)) {
            var area = Survey.summaryWindow(padded);
            span.add("survey", Values.box(area));
            if (!area.equals(padded)) {
                span.add("surveyRequestedBounds", Values.box(padded));
            }
        }

        return span;
    }

    public record Anchor(int id, BlockPos from, BlockPos to, boolean box, String name, int number, boolean ai,
            String dimension) {
        private Anchor resized(BlockBox next) {
            var min = next.min();
            var max = next.max();
            var first = new BlockPos(from.getX() <= to.getX() ? min.getX() : max.getX(),
                    from.getY() <= to.getY() ? min.getY() : max.getY(),
                    from.getZ() <= to.getZ() ? min.getZ() : max.getZ());
            var second = new BlockPos(from.getX() <= to.getX() ? max.getX() : min.getX(),
                    from.getY() <= to.getY() ? max.getY() : min.getY(),
                    from.getZ() <= to.getZ() ? max.getZ() : min.getZ());
            return new Anchor(id, first, second, true, name, number, ai, dimension);
        }

        Anchor withEnd(BlockPos end) {
            return new Anchor(id, from, end, true, name, number, ai, dimension);
        }

        public boolean isPoint() {
            return !box;
        }

        public BlockBox bounds() {
            return BlockBox.of(from, to);
        }

        public String worldName() {
            return switch (dimension) {
                case "minecraft:overworld" -> I18n.get("atelier.overworld");
                case "minecraft:the_nether" -> I18n.get("atelier.nether");
                case "minecraft:the_end" -> I18n.get("atelier.end");
                default -> dimension;
            };
        }

        public String title() {
            return name.isEmpty() ? I18n.get("atelier.region", number) : name;
        }
    }
}
