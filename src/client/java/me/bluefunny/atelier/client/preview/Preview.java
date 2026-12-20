package me.bluefunny.atelier.client.preview;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class Preview {
    me.bluefunny.atelier.client.Design design;
    boolean projectionVisible() {
        return !projection || design == null || design.projectionVisible();
    }
    private static final long BREAK_NANOS = 340_000_000L;
    static final long END_NANOS = 1_850_000_000L;
    private static final int MAX_CELLS = 2048;
    private static final int MAX_TRAIL = 192;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Direction.Axis[] AXES = Direction.Axis.values();

    final List<AABB> retained = new ArrayList<>();
    final List<Region> regions = new ArrayList<>();
    final List<Cell> drawn = new ArrayList<>();
    final List<Section> nearby = new ArrayList<>();
    private final ArrayDeque<Placement> trail = new ArrayDeque<>();
    List<Cell> cells = List.of();
    private List<Section> sections = List.of();
    String label = "Atelier";
    String phase = "preview";
    boolean projection;
    String streamRoot;
    long revision;
    JsonArray heights;
    boolean personal;
    AABB bounds;
    boolean removal;
    boolean placement;
    int changed;
    int planned;
    int parts;
    long ended;
    private int processed;
    private int offset;
    private long revealStart;
    private double sweepDistance;
    private long frame;
    private AssemblyWave wave;

    private record Placement(Cell cell, long started, long duration) {
    }

    void apply(JsonObject event, long now) {
        label = event.has("label") ? event.get("label").getAsString() : label;
        phase = event.get("phase").getAsString();
        projection = phase.equals("preview") && event.has("design");
        personal = event.has("personal") || projection;
        planned = integer(event, "planned", planned);
        if (event.has("bounds")) {
            JsonObject area = event.getAsJsonObject("bounds");
            bounds = BlockBox.of(position(area.getAsJsonArray("from")), position(area.getAsJsonArray("to"))).aabb();
        }
        int progress = integer(event, "processed", processed);
        int confirmed = integer(event, "changed", progress);
        if (event.has("missed")) {
            for (var index : event.getAsJsonArray("missed")) {
                Cell cell = at(index.getAsInt());
                if (cell != null) {
                    cell.skipped = true;
                }
            }
        }
        advanceTrail(now);
        if (confirmed > changed) {
            int first = Math.max(processed, offset);
            int last = Math.min(progress, offset + cells.size());
            int count = last - first;
            // Sample very large updates across the entire confirmed batch, never across unbuilt cells.
            int shown = Math.min(count, MAX_TRAIL);
            if (shown > 0 && wave == null)
                wave = new AssemblyWave(cells, bounds, now);
            for (int n = 0; n < shown; n++) {
                Cell cell = at(first + n * count / shown);
                if (cell.skipped)
                    continue;
                if (trail.size() == MAX_TRAIL)
                    trail.removeFirst();
                if (cell.removal()) {
                    trail.addLast(new Placement(cell, now, BREAK_NANOS));
                } else {
                    cell.wave = wave;
                    trail.addLast(new Placement(cell, wave.start(cell.pos, now), wave.duration));
                }
            }
        }
        changed = confirmed;
        processed = progress;

        if (event.has("heights")) {
            heights = event.getAsJsonArray("heights");
            revision = event.get("stream").getAsLong();
            streamRoot = event.get("action").getAsString();
            cells = List.of();
            sections = List.of();
        }
        if (event.has("cells") || event.has("runs")) {
            readWindow(event, now);
        }
        if (terminal(phase)) {
            ended = now;
        }
    }

    private void readWindow(JsonObject event, long now) {
        int start = integer(event, "offset", 0);
        Cell preceding = at(start - 1);
        List<Cell> window = new ArrayList<>();
        Map<BlockPos, Cell> positions = new HashMap<>();
        if (event.has("runs")) {
            var section = SectionPos.of(event.get("section").getAsLong());
            me.bluefunny.atelier.network.ProjectionWire.decode(event.get("runs").getAsString(),
                    (local, target, prior) -> {
                        Cell cell = new Cell(section.relativeToBlockPos(local), Block.stateById(target), window.size());
                        cell.before = Block.stateById(prior);
                        window.add(cell);
                        positions.put(cell.pos, cell);
                    });
            planned = window.size();
        } else {
            JsonArray data = event.getAsJsonArray("cells");
            for (int i = 0; i < Math.min(data.size(),
                    projection ? me.bluefunny.atelier.edit.EditPages.THRESHOLD : MAX_CELLS); i++) {
                JsonArray entry = data.get(i).getAsJsonArray();
                Cell cell = new Cell(position(entry), Block.stateById(entry.get(3).getAsInt()), start + i);
                if (entry.size() > 4)
                    cell.before = Block.stateById(entry.get(4).getAsInt());
                window.add(cell);
                positions.put(cell.pos, cell);
            }
        }
        if (event.has("adjusted")) {
            for (var index : event.getAsJsonArray("adjusted")) {
                int i = index.getAsInt() - start;
                if (i >= 0 && i < window.size())
                    window.get(i).replacing = true;
            }
        }
        if (cells.isEmpty() && start == 0) {
            revealStart = now;
        }
        cells = window;
        offset = start;
        sweepDistance = 0;
        var buckets = new HashMap<Long, Section>();
        for (int i = 0; i < window.size(); i++) {
            Cell cell = window.get(i);
            Cell before = i == 0 ? preceding : window.get(i - 1);
            Cell after = i + 1 == window.size() ? null : window.get(i + 1);
            Direction incoming = before == null ? null : step(before.pos, cell.pos);
            Direction outgoing = after == null ? null : step(cell.pos, after.pos);
            cell.enter = incoming != null ? incoming : outgoing != null ? outgoing : Direction.UP;
            cell.exit = outgoing != null ? outgoing : cell.enter;
            if (i > 0) {
                sweepDistance += Math.clamp(Math.sqrt(before.pos.distSqr(cell.pos)) - 1, 0, 12);
            }
            cell.distance = sweepDistance++;
            cell.edges = edgeMask(cell, positions);
            if (projection)
                for (var direction : DIRECTIONS) {
                    var neighbor = positions.get(cell.pos.relative(direction));
                    if (neighbor != null && neighbor.state.canOcclude() && cell.state.canOcclude()
                            && neighbor.state.isCollisionShapeFullBlock(
                                    net.minecraft.world.level.EmptyBlockGetter.INSTANCE, neighbor.pos)
                            && cell.state.isCollisionShapeFullBlock(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                                    cell.pos))
                        cell.hiddenFaces |= 1 << direction.ordinal();
                }
            buckets.computeIfAbsent(SectionPos.asLong(cell.pos), ignored -> new Section()).add(cell);
        }
        sections = List.copyOf(buckets.values());
        parts = approximate() || event.has("runs") ? 0 : assignParts(positions, window);

        removal = event.has("removal") ? event.get("removal").getAsBoolean() : window.stream().anyMatch(Cell::removal);
        placement = event.has("placement")
                ? event.get("placement").getAsBoolean()
                : window.stream().anyMatch(cell -> !cell.removal());
        retained.clear();
        if (event.has("retained")) {
            for (var item : event.getAsJsonArray("retained")) {
                retained.add(new AABB(position(item.getAsJsonArray())).inflate(0.012));
            }
        }
        regions.clear();
        if (event.has("regions")) {
            for (var item : event.getAsJsonArray("regions")) {
                JsonArray box = item.getAsJsonArray();
                regions.add(new Region(new AABB(box.get(0).getAsInt(), box.get(1).getAsInt(), box.get(2).getAsInt(),
                        box.get(3).getAsInt() + 1, box.get(4).getAsInt() + 1, box.get(5).getAsInt() + 1),
                        box.get(6).getAsBoolean()));
            }
        }
    }

    void advanceTrail(long now) {
        frame = now;
        trail.removeIf(p -> now - p.started >= p.duration);
    }

    void visitPlacements(PlacementVisitor visitor) {
        for (var p : trail) {
            if (frame >= p.started)
                visitor.draw(p.cell, (frame - p.started) / (double) p.duration);
        }
    }

    boolean animating() {
        return !trail.isEmpty();
    }

    double reveal(long now) {
        if (offset != 0 || revealStart == 0 || processed != 0) {
            return sweepDistance;
        }
        double duration = Math.clamp(160 + sweepDistance * 7, 230, 460) * 1_000_000;
        return sweepDistance * Math.clamp((now - revealStart) / duration, 0, 1);
    }

    boolean approximate() {
        return heights == null && (offset != 0 || cells.size() < planned);
    }

    boolean pending(Cell cell) {
        return cell.index >= processed && !cell.skipped;
    }

    boolean showsSelection() {
        return heights == null && ended == 0 && !phase.equals("stopping") && (projection || !personal);
    }

    boolean expired(long now) {
        return ended != 0 && (now - ended >= END_NANOS || trail.isEmpty() && now - ended >= 450_000_000L);
    }

    void collectNearby(Vec3 camera, double maxDistanceSquared) {
        nearby.clear();
        drawn.clear();
        if (showsSelection() && projectionVisible()) {
            for (Section section : sections) {
                section.distance = section.bounds.distanceToSqr(camera);
                if (section.distance <= maxDistanceSquared) {
                    nearby.add(section);
                }
            }
            nearby.sort(Comparator.comparingDouble(section -> section.distance));
        }
    }

    private Cell at(int index) {
        int relative = index - offset;
        return relative >= 0 && relative < cells.size() ? cells.get(relative) : null;
    }

    private static int assignParts(Map<BlockPos, Cell> positions, List<Cell> window) {
        int number = 0;
        ArrayDeque<Cell> queue = new ArrayDeque<>();
        for (Cell start : window) {
            if (start.part != 0) {
                continue;
            }
            start.part = ++number;
            queue.add(start);
            while (!queue.isEmpty()) {
                Cell cell = queue.removeFirst();
                for (Direction direction : DIRECTIONS) {
                    Cell neighbor = positions.get(cell.pos.relative(direction));
                    if (neighbor != null && neighbor.part == 0 && neighbor.removal() == cell.removal()) {
                        neighbor.part = number;
                        queue.addLast(neighbor);
                    }
                }
            }
        }
        return number;
    }

    static int edgeMask(Cell cell, Map<BlockPos, Cell> positions) {
        int mask = 0;
        for (int axis = 0; axis < 3; axis++) {
            Direction.Axis a = AXES[(axis + 1) % 3];
            Direction.Axis b = AXES[(axis + 2) % 3];
            for (int sideA = 0; sideA < 2; sideA++) {
                for (int sideB = 0; sideB < 2; sideB++) {
                    Cell neighborA = positions.get(cell.pos.relative(a, sideA == 0 ? -1 : 1));
                    Cell neighborB = positions.get(cell.pos.relative(b, sideB == 0 ? -1 : 1));
                    if ((neighborA == null || neighborA.removal() != cell.removal())
                            && (neighborB == null || neighborB.removal() != cell.removal())) {
                        mask |= 1 << (axis * 4 + sideA * 2 + sideB);
                    }
                }
            }
        }
        return mask;
    }

    private static Direction step(BlockPos from, BlockPos to) {
        int x = to.getX() - from.getX();
        int y = to.getY() - from.getY();
        int z = to.getZ() - from.getZ();
        if (Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z))) != 1) {
            return null;
        }
        if (y != 0) {
            return y > 0 ? Direction.UP : Direction.DOWN;
        }
        if (x != 0) {
            return x > 0 ? Direction.EAST : Direction.WEST;
        }
        return z > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    static boolean terminal(String phase) {
        return phase.equals("complete") || phase.equals("stopped") || phase.equals("conflict");
    }

    private static BlockPos position(JsonArray array) {
        return new BlockPos(array.get(0).getAsInt(), array.get(1).getAsInt(), array.get(2).getAsInt());
    }

    private static int integer(JsonObject object, String key, int fallback) {
        return object.has(key) ? object.get(key).getAsInt() : fallback;
    }

    static final class Cell {
        final BlockPos pos;
        final AABB box;
        final BlockState state;
        BlockState before;
        AssemblyWave wave;
        boolean replacing;
        int hiddenFaces;
        ProjectionLayers.Layer layer;
        final int index;
        Direction enter;
        Direction exit;
        int part;
        double distance;
        boolean skipped;
        int edges;

        Cell(BlockPos pos, BlockState state, int index) {
            this.pos = pos;
            this.box = new AABB(pos).inflate(0.003);
            this.state = state;
            this.index = index;
        }

        boolean removal() {
            return state.isAir();
        }

        boolean adjustment() {
            return !removal() && (replacing || (before != null && !before.isAir()));
        }
    }

    static final class Section {
        final List<Cell> cells = new ArrayList<>();
        AABB bounds;
        double distance;

        void add(Cell cell) {
            cells.add(cell);
            bounds = bounds == null ? cell.box : bounds.minmax(cell.box);
        }
    }

    record Region(AABB box, boolean removal) {
    }

    @FunctionalInterface
    interface PlacementVisitor {
        void draw(Cell cell, double progress);
    }
}
