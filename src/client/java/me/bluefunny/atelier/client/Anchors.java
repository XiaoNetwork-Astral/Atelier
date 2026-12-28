package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.protocol.HistoryAreas;
import me.bluefunny.atelier.protocol.ProjectRegions;
import me.bluefunny.atelier.protocol.Values;

public final class Anchors {
    public static final int IDLE_COLOR = 0xff5794ff;
    public static final int AI_COLOR = 0xffc5a0ff;
    public static final int HOVER_DISTANCE = 24;
    private static final int SURVEY_MARGIN = 3;
    private static final int SURVEY_DEPTH = 8;
    private static final int MAX_SUGGESTED_SURVEY_BLOCKS = 8_192;
    private static final int MAX_SUGGESTED_SURVEY_CHUNKS = 64;

    private final List<Anchor> anchors = new ArrayList<>();
    private final List<Edit> edits = new ArrayList<>();

    public enum Permission {
        READ("atelier.read_only"),
        WRITE("atelier.approved"),
        DENY("atelier.forbidden");

        public final String key;

        Permission(String key) {
            this.key = key;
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

    public int depth(Anchor a) {
        int depth = 0;
        for (int id = parent(a); id != 0; id = parents.getOrDefault(id, 0)) {
            depth++;
        }

        return depth;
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
                || !parent.bounds().contains(bounds.max()) || name.isBlank() || !validName(name, null)) {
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
        if (dragging == id) {
            finishDrag();
        }
        var prior = results.get(id);
        if (prior != null && prior.state.equals("complete")) {
            results.remove(id);
        }

        locks.computeIfAbsent(id, key -> new HashMap<>()).put(owner, phase);
    }

    void discardChild(Task owner, int id) {
        var tasks = locks.get(id);
        if (tasks != null && tasks.remove(owner) != null && tasks.isEmpty()) {
            locks.remove(id);
            var a = find(id);
            if (a != null && parent(a) != 0) {
                removeAnchor(a);
            }
        }
    }

    void release(Task owner) {
        locks.values().removeIf(owners -> {
            owners.remove(owner);
            return owners.isEmpty();
        });
    }

    public String activity(Anchor anchor, long now) {
        var owners = locks.get(anchor.id());
        if (owners != null) {
            if (owners.containsValue("building")) {
                return "building";
            }

            return owners.containsValue("planning") ? "planning" : "inspect";
        }
        // Awaiting a decision is active work, without reserving the selection or granting access.
        var session = AtelierClient.session();
        if (session.anchors() == this && session.conversations().requesting(anchor.id()) != null) {
            return "inspect";
        }
        var result = results.get(anchor.id());
        return result == null ? "idle" : result.state;
    }

    private String dimension = "minecraft:overworld";
    private final Map<Integer, Permission> permissions = new HashMap<>();
    private List<BlockBox> external = List.of();

    record Outcome(String state) {
    }

    private final Map<Integer, Outcome> results = new HashMap<>();

    Outcome outcome(Anchor a) {
        return results.get(a.id());
    }

    public void result(Anchor a, String state) {
        if (state == null) {
            results.remove(a.id());
        } else {
            results.put(a.id(), new Outcome(state));
        }
    }

    public Permission permission(Anchor a) {
        return permissions.getOrDefault(a.id(), Permission.WRITE);
    }

    public void permission(Anchor a, Permission value) {
        if (!anchors.contains(a) || locked(a) || parent(a) != 0 || permission(a) == value) {
            return;
        }
        revisions.merge(a.id(), 1L, Long::sum);
        if (value == Permission.WRITE) {
            permissions.remove(a.id());
        } else {
            permissions.put(a.id(), value);
        }

        finishDrag();
        edits.clear();
        changed.run();
    }

    private void initialize(Anchor a) {
        Permission value = AtelierClient.session().workspace().defaultPermission(a.ai());
        if (value != Permission.WRITE) {
            permissions.put(a.id(), value);
            changed.run();
        }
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
    private IntConsumer removed = id -> {
    };

    void onRemove(IntConsumer listener) {
        removed = listener;
    }

    private int nextId = 1;

    void enter(String key, Runnable listener) {
        dimension = key;
        external = List.of();
        changed = listener;
        edits.clear();
        locks.clear();
        finishDrag();
    }

    private final Map<Integer, UUID> stashKeys = new HashMap<>();

    private final long openedAt = System.currentTimeMillis();
    private final Map<Integer, Long> restoredOrder = new HashMap<>();

    private long creation(Anchor anchor) {
        return restoredOrder.getOrDefault(anchor.id(), (openedAt << 20) + anchor.id());
    }

    private List<ProjectRegions.Root> projectRoots() {
        return entries().stream().filter(a -> parent(a) == 0 && !hidden(a.bounds()))
                .sorted(Comparator.comparingLong(this::creation))
                .map(a -> new ProjectRegions.Root(a.id(),
                        stashKeys.computeIfAbsent(a.id(), ignored -> UUID.randomUUID()), a.bounds()))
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
        var saved = new JsonObject();
        saved.addProperty("key", stashKeys.computeIfAbsent(a.id(), ignored -> UUID.randomUUID()).toString());
        saved.addProperty("created", Long.toString(creation(a)));
        saved.addProperty("name", a.name());
        saved.addProperty("number", a.number());
        saved.addProperty("ai", a.ai());
        saved.addProperty("box", a.box());
        saved.addProperty("readOnly", readOnly(a));
        saved.add("from", Values.point(a.from()));
        saved.add("to", Values.point(a.to()));
        return saved;
    }

    boolean canStash(Anchor a) {
        return a != null && here(a) && parent(a) == 0 && !dragging(a) && !blocked(a) && !hidden(a.bounds());
    }

    void restore(JsonObject entries, ClientLevel level) {
        var restored = new ArrayList<Anchor>();
        var readOnly = new HashSet<Integer>();
        var numbers = new HashSet<Integer>();
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var a : anchors) {
            numbers.add(a.number());
        }

        var keys = new HashMap<Integer, UUID>();
        var order = new HashMap<Integer, Long>();
        for (var item : entries.entrySet()) {
            var saved = item.getValue().getAsJsonObject();
            var from = Values.point(saved, "from");
            var to = Values.point(saved, "to");
            var name = Values.text(saved, "name", "");
            int number = Values.integer(saved, "number", 0, 0, 1_000_000);
            boolean box = Values.flag(saved, "box", false);
            if (!level.isInWorldBounds(from) || !level.isInWorldBounds(to) || !box && !from.equals(to)
                    || hidden(BlockBox.of(from, to))
                    || (!name.isEmpty()
                            && (!validName(name, null) || !names.add(name)))) {
                throw new IllegalArgumentException("Invalid or duplicate saved selection");
            }
            if (name.isEmpty() && (number == 0 || !numbers.add(number))) {
                number = 1;

                while (!numbers.add(number)) {
                    number++;
                }
            }
            int id = nextId + restored.size();
            keys.put(id, UUID.fromString(item.getKey()));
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
        return !external.isEmpty() || !permissions.isEmpty() && anchors.stream().anyMatch(a -> here(a) && blocked(a));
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
        return external.stream().anyMatch(b -> b.aabb().intersects(box.aabb())) || (!permissions.isEmpty()
                && anchors.stream().anyMatch(a -> here(a) && blocked(a) && box.aabb().intersects(a.bounds().aabb())));
    }

    JsonObject restrictions() {
        return restrictions(dimension);
    }

    JsonObject restrictions(String key) {
        var deny = new JsonArray();
        var read = new JsonArray();
        for (var a : anchors) {
            if (key.equals(a.dimension()) && parent(a) == 0) {
                if (blocked(a)) {
                    deny.add(Values.box(a.bounds()));
                } else if (readOnly(a)) {
                    read.add(Values.box(a.bounds()));
                }
            }
        }

        var args = new JsonObject();
        args.addProperty("dimension", key);
        args.add("private", deny);
        args.add("read_only", read);
        return args;
    }

    public List<Anchor> managed() {
        return parents.isEmpty() ? List.copyOf(anchors) : subtree(0);
    }

    List<Anchor> family(int id) {
        if (!parents.containsKey(id) && !parents.containsValue(id)) {
            return List.of();
        }
        while (parents.containsKey(id)) {
            id = parents.get(id);
        }

        return subtree(id);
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

    public Anchor pointed(Vec3 eye, Vec3 end) {
        var hits = pointedRegions(eye, end);
        return hits.isEmpty() ? null : hits.getFirst();
    }

    public Vec3 visibleEnd(Vec3 eye, Vec3 end) {
        var client = Minecraft.getInstance();
        if (client.player != null && !AtelierClient.session().workspace().throughBlocks()) {
            var hit = client.player.pick(eye.distanceTo(end), 1f, false);
            if (hit.getType() == HitResult.Type.BLOCK) {
                return hit.getLocation().add(end.subtract(eye).normalize().scale(.001));
            }
        }

        return end;
    }

    public List<Anchor> pointedRegions(Vec3 eye, Vec3 end) {
        if (anchors.isEmpty() || Minecraft.getInstance().player == null) {
            return List.of();
        }
        return regionsAlong(eye, visibleEnd(eye, end));
    }

    public List<Anchor> regionsAlong(Vec3 eye, Vec3 end) {
        double length = eye.distanceToSqr(end);
        var distances = new HashMap<Integer, Double>();
        var hits = new ArrayList<Anchor>();
        for (var anchor : anchors) {
            if (!here(anchor)) {
                continue;
            }

            var box = anchor.bounds().aabb().inflate(.014);
            if (box.distanceToSqr(eye) > length) {
                continue;
            }
            var hit = box.contains(eye) ? eye : box.clip(eye, end).orElse(null);
            if (hit != null) {
                distances.put(anchor.id(), eye.distanceToSqr(hit));
                hits.add(anchor);
            }
        }

        hits.sort(Comparator.comparingDouble(a -> distances.get(a.id())));
        return hits;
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
        int index = lastPlayer();
        if (index < 0) {
            return null;
        }

        var point = anchors.get(index);
        return point.isPoint() && !locked(point) ? point : null;
    }

    public boolean dragging(Anchor anchor) {
        return dragging == anchor.id();
    }

    private Anchor editStart;
    private BlockPos grip;
    private boolean shiftBox;
    private boolean recorded;
    private boolean airDrag;

    public boolean airDrag() {
        return dragging() && airDrag;
    }

    public void holdAir() {
        airDrag = dragging();
    }

    public void cancelDrag() {
        rejected = null;
        var current = find(dragging);
        if (current == null || locked(current)) {
            finishDrag();
            return;
        }

        int index = anchors.indexOf(current);
        if (editStart == null) {
            anchors.remove(index);
            permissions.remove(current.id());
            revisions.remove(current.id());
            results.remove(current.id());
            removed.accept(current.id());
            edits.removeIf(e -> e.index() == index);
            edits.replaceAll(e -> e.index() > index ? new Edit(e.index() - 1, e.previous()) : e);
        } else if (recorded) {
            anchors.set(index, editStart);
            revisions.merge(current.id(), 1L, Long::sum);
            int previous = edits.lastIndexOf(new Edit(index, editStart));
            if (previous >= 0) {
                edits.remove(previous);
            }
        }

        finishDrag();
        changed.run();
    }

    private int dragging;

    public boolean editing() {
        return editStart != null;
    }

    public boolean editable(Anchor a) {
        return a != null && !a.ai() && !a.isPoint() && here(a) && parent(a) == 0 && !locked(a)
                && "idle".equals(activity(a, System.nanoTime())) && anchors.contains(a);
    }

    public boolean beginEdit(Anchor a, BlockPos point, boolean move) {
        if (dragging() || !editable(a) || !a.bounds().contains(point)
                || !move && !point.equals(a.from()) && !point.equals(a.to())) {
            return false;
        }

        editStart = a;
        dragging = a.id();
        grip = point;
        shiftBox = move;
        recorded = false;
        dragStart = System.nanoTime();
        return true;
    }

    private boolean fitsEdit(Anchor current, BlockBox box) {
        var world = AtelierClient.workLevel();
        if (world == null || !editable(current)) {
            return false;
        }

        for (var p : List.of(box.min(), box.max())) {
            if (!world.isInWorldBounds(p) || !world.getWorldBorder().isWithinBounds(p)) {
                return false;
            }
        }

        for (var other : entries()) {
            if (other.id() != current.id() && (locked(other)
                    || AtelierClient.session().conversations().linked(other.id()) != null)
                    && box.aabb().intersects(other.bounds().aabb())) {
                return false;
            }
        }

        return true;
    }

    private boolean replaceGeometry(Anchor current, Anchor next, boolean remember) {
        if (current.equals(next) || !fitsEdit(current, next.bounds())) {
            return false;
        }
        int i = anchors.indexOf(current);
        if (remember) {
            edits.add(new Edit(i, current));
        }

        anchors.set(i, next);
        revisions.merge(current.id(), 1L, Long::sum);
        if (permission(current) != Permission.WRITE) {
            changed.run();
        }

        return true;
    }

    private BlockPos offset = BlockPos.ZERO;
    // Invalid geometry is exclusively a cursor. It must never enter the selection list or snapshots.
    private Anchor rejected;

    public Anchor rejectedDrag() {
        return rejected;
    }

    public static boolean selectable(BlockPos point) {
        var world = AtelierClient.workLevel();
        return point != null && world != null && world.isInWorldBounds(point)
                && world.getWorldBorder().isWithinBounds(point);
    }

    public boolean movingCorner(Anchor a, boolean first) {
        return dragging(a) && sizing() && (editStart != null && grip.equals(editStart.from())) == first;
    }

    public boolean sizing() {
        return dragging() && (editStart == null || !shiftBox);
    }

    public void scroll(Direction direction, int steps) {
        if (!sizing() || steps == 0) {
            return;
        }
        var a = rejected != null ? rejected : find(dragging);
        if (a == null) {
            return;
        }

        var end = movingCorner(a, true) ? a.from() : a.to();
        var base = end.subtract(offset);
        var oldOffset = offset;
        offset = offset.relative(direction, steps);
        drag(base);
        if (rejected == null && find(a.id()) == a) {
            offset = oldOffset;
        }
    }

    private long dragStart;

    private int freeNumber() {
        var used = new BitSet();
        for (var entry : anchors) {
            used.set(entry.number());
        }

        return used.nextClearBit(1);
    }

    public boolean add(BlockPos point) {
        if (!selectable(point)) {
            return false;
        }
        BlockPos fixed = copy(point);
        anchors.add(new Anchor(nextId++, fixed, fixed, false, "", freeNumber(), false, dimension));
        edits.add(new Edit(anchors.size() - 1, null));
        initialize(anchors.getLast());
        finishDrag();
        return true;
    }

    public void begin(BlockPos point) {
        if (!add(point)) {
            return;
        }
        dragging = lastId();
        dragStart = System.nanoTime();
    }

    public boolean dragging() {
        return dragging != 0;
    }

    public boolean dragHints() {
        return dragging() && (dragStart == 0 || System.nanoTime() - dragStart >= 150_000_000L);
    }

    public void finishDrag() {
        if (rejected != null) {
            cancelDrag();
            return;
        }

        airDrag = false;
        offset = BlockPos.ZERO;
        editStart = null;
        grip = null;
        dragging = 0;
    }

    public void drag(BlockPos end) {
        if (!dragging() || end == null) {
            return;
        }
        end = end.offset(offset);
        rejected = null;
        if (editStart != null) {
            var current = find(dragging);
            if (!editable(current)) {
                finishDrag();
                return;
            }

            var delta = end.subtract(grip);
            var a = editStart;
            var next = new Anchor(a.id(), shiftBox ? a.from().offset(delta) : grip.equals(a.from()) ? end : a.from(),
                    shiftBox ? a.to().offset(delta) : grip.equals(a.from()) ? a.to() : end, true, a.name(), a.number(),
                    false, a.dimension());
            if (!selectable(next.from()) || !selectable(next.to())) {
                rejected = next;
                return;
            }
            if (replaceGeometry(current, next, !recorded)) {
                recorded = true;
            }

            return;
        }
        int index = lastPlayer();
        if (index < 0) {
            return;
        }

        var start = anchors.get(index);
        if (start.id() != dragging || start.to().equals(end)) {
            return;
        }
        if (!selectable(end)) {
            rejected = start.withEnd(copy(end), true);
            return;
        }

        dragStart = 0;
        // A drag is one edit, even if it crosses many blocks.
        anchors.set(index, start.withEnd(copy(end), true));
        if (permission(start) != Permission.WRITE) {
            changed.run();
        }
    }

    private int lastPlayer() {
        int index = anchors.size() - 1;
        while (index >= 0 && (anchors.get(index).ai() || !here(anchors.get(index)))) {
            index--;
        }

        return index;
    }

    public String lastTitle() {
        return anchors.get(lastPlayer()).title();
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

        int index = lastPlayer();
        edits.add(new Edit(index, last));
        anchors.set(index, last.withEnd(copy(second), true));
        if (permission(last) != Permission.WRITE) {
            changed.run();
        }

        finishDrag();
        return true;
    }

    public boolean undo() {
        if (edits.isEmpty() || locked(anchors.get(edits.getLast().index()))) {
            return false;
        }
        var last = edits.getLast();
        var anchor = anchors.get(last.index());
        if (last.previous() != null && !last.previous().isPoint() && !anchor.bounds().equals(last.previous().bounds())
                && !fitsEdit(anchor, last.previous().bounds())) {
            return false;
        }

        var edit = edits.removeLast();
        var current = anchors.get(edit.index());
        if (edit.previous() == null) {
            int id = anchors.remove(edit.index()).id();
            results.remove(id);
            removed.accept(id);
        } else {
            anchors.set(edit.index(), edit.previous());
            revisions.merge(current.id(), 1L, Long::sum);
        }

        if (permission(current) != Permission.WRITE) {
            if (edit.previous() == null) {
                permissions.remove(current.id());
            }
            changed.run();
        }

        finishDrag();
        return true;
    }

    public boolean hasSelection() {
        return anchors.stream().anyMatch(this::here);
    }

    public List<Anchor> entries() {
        return anchors.stream().filter(this::here).toList();
    }

    boolean availableName(String name) {
        return !name.isBlank() && validName(name, null);
    }

    private boolean validName(String name, Anchor except) {
        return name.length() <= 36
                && name.codePoints().noneMatch(
                        c -> Character.isISOControl(c) || c == 167 || Character.getType(c) == Character.FORMAT)
                && !name.matches("(?i)(?:选区|region|selection)\\s*[0-9]+")
                && anchors.stream().noneMatch(a -> a != except && a.title().equalsIgnoreCase(name));
    }

    private int selectionLimit = 32;

    void selectionLimit(int value) {
        selectionLimit = Math.clamp(value, 0, 256);
    }

    JsonObject mark(Minecraft client, JsonObject args) {
        if (!Set.of("from", "to", "name").containsAll(args.keySet())) {
            throw new IllegalArgumentException("Only from, to and name are supported");
        }
        var name = Values.required(args, "name");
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

        for (var a : anchors) {
            if (here(a) && a.ai() && a.name().equals(name) && a.bounds().equals(box)) {
                return describe(a);
            }
        }

        if (!validName(name, null) || edits.stream()
                .anyMatch(edit -> edit.previous() != null && edit.previous().name().equalsIgnoreCase(name))) {
            throw new IllegalArgumentException("Use a unique short selection name, excluding numbered defaults");
        }
        if (anchors.stream().filter(a -> a.ai() && parent(a) == 0).count() >= selectionLimit) {
            throw new IllegalArgumentException(
                    "The server allows " + selectionLimit + " AI parent selections. Reuse existing selections.");
        }

        var marker = new Anchor(nextId++, box.min(), box.max(), true, name, 0, true, dimension);
        anchors.add(marker);
        initialize(marker);
        return describe(marker);
    }

    boolean canResize(Anchor a, BlockBox next, long session) {
        var old = a.bounds();
        if (!here(a) || parent(a) != 0 || !heldBy(a.id(), session) || foreign(a, session)
                || old.equals(next) || hidden(old) || hidden(next)
                || dragging(a)) {
            return false;
        }

        var level = AtelierClient.workLevel();
        if (level == null) {
            return false;
        }
        for (var point : List.of(next.min(), next.max())) {
            if (!level.isInWorldBounds(point) || !level.getWorldBorder().isWithinBounds(point)) {
                return false;
            }
        }

        for (var other : anchors) {
            if (!here(other) || other.id() == a.id()) {
                continue;
            }
            var box = other.bounds();
            if (parent(other) == a.id() && (!next.contains(box.min()) || !next.contains(box.max()))) {
                return false;
            }
            if (foreign(other, session) && next.aabb().intersects(box.aabb())) {
                return false;
            }
        }

        return true;
    }

    JsonObject resize(Anchor a, BlockBox next) {
        int index = anchors.indexOf(a);
        var replacement = a.resized(next);
        anchors.set(index, replacement);
        // Undoing an older rename must not restore the old geometry.
        edits.replaceAll(edit -> edit.index() == index && edit.previous() != null
                ? new Edit(index, edit.previous().resized(next))
                : edit);
        revisions.merge(a.id(), 1L, Long::sum);
        if (readOnly(a)) {
            changed.run();
        }

        return describe(replacement);
    }

    public boolean rename(int index, String value) {
        var old = managed().get(index);
        index = anchors.indexOf(old);
        String name = value.strip();
        if (old.name().equals(name) || old.title().equals(name)) {
            return true;
        }
        if (!name.isEmpty() && !validName(name, old)) {
            return false;
        }

        edits.add(new Edit(index, old));
        anchors.set(index, new Anchor(old.id(), old.from(), old.to(), old.box(), name,
                name.isEmpty() ? freeNumber() : 0, old.ai(), old.dimension()));
        return true;
    }

    public void remove(int index) {
        var target = managed().get(index);
        removeAnchor(target);
    }

    private void removeAnchor(Anchor target) {
        if (locked(target) || !anchors.contains(target)) {
            return;
        }
        for (var a : List.copyOf(anchors)) {
            if (parent(a) == target.id()) {
                removeAnchor(a);
            }
        }

        if (parents.containsValue(target.id())) {
            return;
        }
        int index = anchors.indexOf(target);
        var removed = anchors.remove(index);
        boolean child = parents.remove(removed.id()) != null;
        stashKeys.remove(removed.id());
        restoredOrder.remove(removed.id());
        revisions.remove(removed.id());
        results.remove(removed.id());
        this.removed.accept(removed.id());
        if (permissions.remove(removed.id()) != null && !child) {
            changed.run();
        }

        if (child) {
            edits.removeIf(edit -> edit.index() == index);
            edits.replaceAll(edit -> edit.index() > index ? new Edit(edit.index() - 1, edit.previous()) : edit);
        } else {
            edits.clear();
            finishDrag();
        }
    }

    public void clear() {
        if (!locks.isEmpty()) {
            return;
        }
        boolean notify = !permissions.isEmpty();
        permissions.clear();
        stashKeys.clear();
        restoredOrder.clear();
        parents.clear();
        revisions.clear();
        results.clear();
        anchors.forEach(a -> removed.accept(a.id()));
        anchors.clear();
        if (notify) {
            changed.run();
        }

        locks.clear();
        edits.clear();
        finishDrag();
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
            if (!hidden(BlockBox.of(client.player.blockPosition()))) {
                snapshot.add("position", positionJson(client.player.blockPosition()));
            }
            snapshot.addProperty("yaw", client.player.getYRot());
            snapshot.addProperty("pitch", client.player.getXRot());
        } else if (origin != null) {
            var position = Values.point(origin, "position");
            if (!hidden(BlockBox.of(position))) {
                snapshot.add("position", positionJson(position));
            }
            snapshot.add("yaw", origin.get("yaw"));
            snapshot.add("pitch", origin.get("pitch"));
        }
        JsonArray points = new JsonArray();
        var visible = entries().stream().filter(a -> !hidden(a.bounds())).toList();
        var leaders = new HashMap<Integer, Integer>();
        for (var group : ProjectRegions.groups(projectRoots())) {
            for (var root : group.members()) {
                leaders.put(root.id(), group.leader().id());
            }
        }

        for (var anchor : visible) {
            var point = describe(anchor);
            int root = anchor.id();
            while (parents.containsKey(root)) {
                root = parents.get(root);
            }

            Integer region = leaders.get(root);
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
            var level = AtelierClient.workLevel();
            var span = pointSpan(playerAnchors.getFirst().from(), playerAnchors.getLast().from(),
                    pos -> level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos));
            if (!hidden(Values.box(span))) {
                if (span.has("survey") && hidden(Values.box(span.getAsJsonObject("survey")))) {
                    span.remove("survey");
                }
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
        point.add("from", positionJson(anchor.from()));
        point.add("to", positionJson(anchor.to()));
        return point;
    }

    public static JsonObject pointSpan(BlockPos first, BlockPos second) {
        return pointSpan(first, second, pos -> true);
    }

    private static JsonObject pointSpan(BlockPos first, BlockPos second, Predicate<BlockPos> insideWorld) {
        long dx = (long) second.getX() - first.getX();
        long dy = (long) second.getY() - first.getY();
        long dz = (long) second.getZ() - first.getZ();
        var delta = new JsonArray();
        delta.add(dx);
        delta.add(dy);
        delta.add(dz);

        String northSouth = dz < 0 ? "north" : dz > 0 ? "south" : "";
        String eastWest = dx < 0 ? "west" : dx > 0 ? "east" : "";
        var span = new JsonObject();
        span.add("from", positionJson(first));
        span.add("to", positionJson(second));
        span.add("delta", delta);
        span.addProperty("horizontalDirection", dx == 0 && dz == 0 ? "none" : northSouth + eastWest);
        span.addProperty("horizontalDistance", Math.hypot(dx, dz));
        span.addProperty("verticalDelta", dy);
        span.addProperty("distance", Math.hypot(Math.hypot(dx, dz), dy));
        span.addProperty("manhattan", Math.abs(dx) + Math.abs(dy) + Math.abs(dz));
        if ((dx == 0) != (dz == 0)) {
            span.addProperty("lengthAxis", dx == 0 ? "z" : "x");
            span.addProperty("widthAxis", dx == 0 ? "x" : "z");
        }

        long width = Math.abs(dx) + 2 * SURVEY_MARGIN + 1;
        long height = Math.abs(dy) + SURVEY_DEPTH + SURVEY_MARGIN + 1;
        long length = Math.abs(dz) + 2 * SURVEY_MARGIN + 1;
        if (width <= MAX_SUGGESTED_SURVEY_BLOCKS / height / length) {
            var bounds = BlockBox.of(first, second);
            var from = bounds.min().offset(-SURVEY_MARGIN, -SURVEY_DEPTH, -SURVEY_MARGIN);
            var to = bounds.max().offset(SURVEY_MARGIN, SURVEY_MARGIN, SURVEY_MARGIN);
            var firstChunk = ChunkPos.containing(from);
            var lastChunk = ChunkPos.containing(to);
            long chunks = ((long) lastChunk.x() - firstChunk.x() + 1) * ((long) lastChunk.z() - firstChunk.z() + 1);
            if (from.getX() <= to.getX() && from.getY() <= to.getY() && from.getZ() <= to.getZ()
                    && chunks <= MAX_SUGGESTED_SURVEY_CHUNKS && insideWorld.test(from) && insideWorld.test(to)) {
                var survey = new JsonObject();
                survey.add("from", positionJson(from));
                survey.add("to", positionJson(to));
                span.add("survey", survey);
            }
        }

        return span;
    }

    private static JsonArray positionJson(BlockPos position) {
        JsonArray result = new JsonArray();
        result.add(position.getX());
        result.add(position.getY());
        result.add(position.getZ());
        return result;
    }

    private static BlockPos copy(BlockPos position) {
        if (position == null) {
            throw new IllegalArgumentException("Anchor position is required.");
        }
        return new BlockPos(position.getX(), position.getY(), position.getZ());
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

        Anchor withEnd(BlockPos end, boolean range) {
            return new Anchor(id, from, end, range, name, number, ai, dimension);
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

    private record Edit(int index, Anchor previous) {
    }
}
