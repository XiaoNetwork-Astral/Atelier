package me.bluefunny.atelier.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.joml.Matrix4f;

import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.PonderData;
import me.bluefunny.atelier.protocol.Values;

/** Reads the local Ponder registry and runs selected boards only in their private Ponder level. */
final class PonderReader {
    private static final int MAX_QUEUE = 8;
    private static final int MAX_SCENES = 128;
    private static final int MAX_SCENE_TICKS = 12_000;
    private static final int MAX_SELECTION_VISITS = 2_097_152;
    private static final int MAX_CUE_SIZE = 65_536;
    private static final int CHANGE_EXAMPLES = 8;
    private static final long SLICE_NANOS = 3_000_000L;
    private static final Direction.Axis[] AXES = {Direction.Axis.X, Direction.Axis.Y, Direction.Axis.Z};
    private static final Comparator<BlockPos> POSITION = Comparator.<BlockPos>comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);
    private static final ArrayDeque<Job> QUEUE = new ArrayDeque<>();

    private PonderReader() {
    }

    static CompletableFuture<JsonObject> read(JsonObject args, BooleanSupplier current) {
        if (QUEUE.size() >= MAX_QUEUE) {
            throw new Failure("The local Ponder reader is busy");
        }
        var job = new Job(args, PonderData.item(args), Values.required(args, "action"),
                Values.integer(args, "scene", 1, 1, Integer.MAX_VALUE),
                Values.integer(args, "step", 1, 1, PonderData.MAX_STEPS), current);
        QUEUE.addLast(job);
        return job.result;
    }

    static void tick() {
        Job job = QUEUE.peekFirst();
        if (job == null) {
            return;
        }
        try {
            if (!job.isCurrent()) {
                complete(job, null, new CancellationException("Ponder request is no longer current"));
                return;
            }
            int work = 0;
            long start = System.nanoTime();
            do {
                if (job.advance()) {
                    break;
                }
                if (job.output != null) {
                    if (job.isCurrent()) {
                        complete(job, job.output, null);
                    } else {
                        complete(job, null, new CancellationException("Ponder request is no longer current"));
                    }
                    return;
                }
                work++;
            } while (work < 2048 && System.nanoTime() - start < SLICE_NANOS);
        } catch (Failure failure) {
            complete(job, null, failure);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError incompatible) {
            // Include the incompatible operation, not exception messages from external providers.
            Throwable cause = incompatible instanceof java.lang.reflect.InvocationTargetException invocation
                    ? invocation.getTargetException()
                    : incompatible;
            String stage = job.api == null ? "registry" : job.scene == null ? "storyboard" : "playback";
            complete(job, null, new Failure("Cannot read Ponder " + stage + " (" + cause.getClass().getSimpleName()
                    + ")"));
        }
    }

    private static void complete(Job job, JsonObject output, RuntimeException failure) {
        QUEUE.removeFirst();
        try {
            if (job.scene != null) {
                job.api.release(job.scene);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsuccessful) {
            if (failure == null) {
                failure = new Failure("The installed Ponder runtime could not release this scene");
            }
        } finally {
            job.scene = null;
            job.states = null;
            job.scan = null;
        }
        if (failure == null) {
            job.result.complete(output);
        } else {
            job.result.completeExceptionally(failure);
        }
    }

    private record Board(Object entry, ResourceLocation id, String title, List<PonderAccess.Order> order) {
    }

    private static final class Job {
        final JsonObject args;
        final ResourceLocation item;
        final boolean list;
        final boolean load;
        final int sceneIndex;
        final int stepIndex;
        final BooleanSupplier current;
        final Level clientLevel = Minecraft.getInstance().level;
        final CompletableFuture<JsonObject> result = new CompletableFuture<>();
        final List<Board> catalog = new ArrayList<>();
        final Map<Object, String> texts = new IdentityHashMap<>();
        final Map<Object, JsonObject> inputs = new IdentityHashMap<>();
        final Map<Object, Boolean> seen = new IdentityHashMap<>();
        final JsonArray steps = new JsonArray();
        final Bounds bounds = new Bounds();
        PonderAccess api;
        List<Object> entries;
        Board board;
        Object scene;
        Map<?, ?> states;
        int[] ends;
        int index;
        int elapsed;
        int cells;
        int visits;
        int cueSize;
        boolean finished;
        JsonArray text = new JsonArray();
        JsonArray controls = new JsonArray();
        Scan scan;
        Map<BlockPos, BlockState> previous = Map.of();
        String loadError;
        Transfer transfer;
        JsonObject output;

        Job(JsonObject args, ResourceLocation item, String action, int sceneIndex, int stepIndex,
                BooleanSupplier current) {
            this.args = args;
            this.item = item;
            this.list = action.equals("list");
            this.load = action.equals("load");
            this.sceneIndex = sceneIndex;
            this.stepIndex = stepIndex;
            this.current = current;
        }

        boolean isCurrent() {
            return !result.isCancelled() && current.getAsBoolean() && clientLevel == Minecraft.getInstance().level;
        }

        // A board compilation or a terminal result ends the slice; simulation and scans are incremental.
        boolean advance() throws ReflectiveOperationException {
            if (entries == null) {
                api = PonderAccess.open();
                if (api == null) {
                    if (!list) {
                        throw new Failure("Ponder is not installed on this client");
                    }
                    output = listing(false, List.of());
                    return false;
                }
                entries = api.entries(item);
                if (entries.size() > MAX_SCENES) {
                    throw new Failure("Too many Ponder scenes are registered for this item");
                }
                if (!list && sceneIndex > entries.size()) {
                    throw new Failure("No Ponder scene with that index is registered for this item");
                }
                if (!list && !api.hasOrder(entries)) {
                    board = new Board(entries.get(sceneIndex - 1), null, null, List.of());
                }
            }
            if (board == null) {
                if (catalog.size() < entries.size()) {
                    Object entry = entries.get(catalog.size());
                    Object metadata = api.metadata(entry);
                    try {
                        catalog.add(new Board(entry, api.id(metadata), api.title(metadata), api.ordering(entry)));
                    } finally {
                        api.release(metadata);
                    }
                    return true;
                }
                List<Board> ordered = order(catalog);
                if (list) {
                    output = listing(true, ordered);
                    return false;
                }
                board = ordered.get(sceneIndex - 1);
            }
            if (scene == null) {
                if (clientLevel == null) {
                    throw new Failure("Open a world before inspecting or loading a Ponder scene");
                }
                scene = api.compile(board.entry());
                board = new Board(board.entry(), api.id(scene), api.title(scene), board.order());
                states = api.blocks(scene);
                ends = api.intervals(scene);
                if (ends.length > PonderData.MAX_STEPS || api.duration(scene) > MAX_SCENE_TICKS) {
                    throw new Failure("The Ponder scene exceeds the local playback limit");
                }
                if (load && stepIndex > ends.length) {
                    throw new Failure("No Ponder step with that index exists");
                }
                transfer = new Transfer();
                if (!load) {
                    api.listen(scene);
                }
                return true;
            }
            if (scan != null) {
                try {
                    if (scan.advance()) {
                        return false;
                    }
                    acceptFrame();
                } catch (UnsupportedFrame unsupported) {
                    rejectFrame(unsupported);
                }
                endStep();
                return finished;
            }
            if (index == ends.length) {
                finish();
                return false;
            }
            if (++elapsed > MAX_SCENE_TICKS) {
                throw new Failure("The Ponder scene exceeds the local playback limit");
            }
            api.tick(scene);
            if (!load) {
                captureCues();
            }
            finished = api.done(scene);
            if (finished && index != ends.length - 1) {
                throw new Failure("The Ponder scene ended before its registered keyframes");
            }
            if (finished || api.time(scene) >= ends[index]) {
                try {
                    scan = new Scan(this, api.sections(scene).iterator());
                } catch (UnsupportedFrame unsupported) {
                    rejectFrame(unsupported);
                    endStep();
                }
            }
            return false;
        }

        private void captureCues() throws ReflectiveOperationException {
            for (Object element : api.overlays(scene)) {
                if (seen.put(element, Boolean.TRUE) != null) {
                    continue;
                }
                if (api.isText(element)) {
                    String value = texts.get(element);
                    if (value == null) {
                        value = api.text(scene, element);
                        texts.put(element, value);
                    }
                    countCue(value.length());
                    text.add(value);
                } else {
                    JsonObject input = inputs.get(element);
                    if (input == null) {
                        input = api.input(scene, element);
                        inputs.put(element, input);
                    }
                    countCue(input.toString().length());
                    controls.add(input);
                }
            }
        }

        private void countCue(int length) {
            cueSize += length;
            if (cueSize > MAX_CUE_SIZE) {
                throw new Failure("The Ponder scene contains too many instructions to inspect");
            }
        }

        private void acceptFrame() {
            cells += scan.blocks.size();
            bounds.include(scan.bounds);
            if (!bounds.fits()) {
                notLoadable("Ponder lesson exceeds the shared spatial bounds");
            }
            if (cells > PonderData.MAX_CELLS) {
                notLoadable("Ponder lesson exceeds the total block limit");
            }
            if (transfer != null) {
                try {
                    transfer.add(scan.blocks, bounds);
                } catch (IllegalArgumentException invalid) {
                    notLoadable(invalid.getMessage());
                }
            }
            if (!load) {
                JsonObject structure = new JsonObject();
                structure.addProperty("status", "grid");
                structure.addProperty("blocks", scan.blocks.size());
                structure.add("dimensions", scan.bounds.dimensions());
                structure.addProperty("changesAvailable", previous != null);
                if (previous != null) {
                    structure.add("changes", changes(previous, scan.blocks));
                }
                previous = scan.blocks;
                addStep(structure);
            }
        }

        private void rejectFrame(UnsupportedFrame unsupported) {
            if (load) {
                throw unsupported;
            }
            notLoadable(unsupported.getMessage());
            JsonObject structure = new JsonObject();
            structure.addProperty("status", "unsupported");
            structure.addProperty("reason", unsupported.getMessage());
            previous = null;
            addStep(structure);
        }

        private void notLoadable(String reason) {
            if (load) {
                throw new UnsupportedFrame(reason);
            }
            if (loadError == null) {
                loadError = reason;
                transfer = null;
            }
        }

        private void addStep(JsonObject structure) {
            JsonObject step = new JsonObject();
            step.addProperty("step", index + 1);
            step.add("text", text);
            step.add("inputs", controls);
            step.add("structure", structure);
            steps.add(step);
        }

        private void endStep() {
            index++;
            scan = null;
            if (!load) {
                text = new JsonArray();
                controls = new JsonArray();
                seen.clear();
            }
        }

        private JsonObject listing(boolean available, List<Board> boards) {
            JsonObject value = new JsonObject();
            value.addProperty("available", available);
            value.addProperty("item", item.toString());
            JsonArray scenes = new JsonArray();
            for (int i = 0; i < boards.size(); i++) {
                scenes.add(summary(boards.get(i), i + 1));
            }
            value.add("scenes", scenes);
            return value;
        }

        private void finish() {
            if (cells == 0) {
                notLoadable("Ponder lesson has no visible grid blocks");
            }
            JsonObject lesson = null;
            if (transfer != null) {
                try {
                    lesson = transfer.compile(bounds);
                    // Validate the final wire form once, after all steps have a common origin.
                    AtelierPackets.checkPonderLoad(AtelierPackets.ponderLoadRequest(args, lesson, sceneIndex,
                            ends.length, AtelierClient.session().accessGeneration()));
                } catch (IllegalArgumentException invalid) {
                    notLoadable(invalid.getMessage());
                }
            }
            output = load ? lesson : inspection();
        }

        private JsonObject inspection() {
            JsonObject value = summary(board, sceneIndex);
            value.addProperty("item", item.toString());
            value.addProperty("scripted", true);
            value.addProperty("blocksOnly", true);
            value.addProperty("coordinateSpace", "ponder_scene");
            value.addProperty("loadable", loadError == null);
            if (loadError != null) {
                value.addProperty("loadError", loadError);
            } else {
                value.add("origin", point(bounds.x0, bounds.y0, bounds.z0));
                value.add("dimensions", bounds.dimensions());
            }
            value.add("steps", steps);
            return value;
        }
    }

    private record PackedFrame(int x, int y, int z, int[] cells) {
        int offset(Bounds bounds) {
            return cells.length == 0 ? 0 : PonderData.pack(x - bounds.x0, y - bounds.y0, z - bounds.z0, 0);
        }
    }

    private static final class Transfer {
        final Map<BlockState, Integer> palette = new HashMap<>();
        final List<PackedFrame> frames = new ArrayList<>();
        final JsonArray states = new JsonArray();

        void add(Map<BlockPos, BlockState> blocks, Bounds bounds) {
            // Keep at most MAX_CELLS packed integers. A later step may move the common origin.
            int[] cells = new int[blocks.size()];
            int i = 0;
            for (var entry : blocks.entrySet()) {
                var state = entry.getValue();
                Integer index = palette.get(state);
                if (index == null) {
                    if (palette.size() == PonderData.MAX_PALETTE) {
                        throw new UnsupportedFrame("Ponder lesson exceeds the block-state palette limit");
                    }
                    String name = BlockStateParser.serialize(state);
                    PonderData.validateState(name);
                    index = palette.size();
                    palette.put(state, index);
                    states.add(name);
                }
                var pos = entry.getKey();
                cells[i++] = PonderData.pack(pos.getX() - bounds.x0, pos.getY() - bounds.y0,
                        pos.getZ() - bounds.z0, index);
            }
            frames.add(new PackedFrame(bounds.x0, bounds.y0, bounds.z0, cells));
        }

        JsonObject compile(Bounds bounds) {
            var packedFrames = new JsonArray(frames.size());
            for (var frame : frames) {
                var packed = new JsonArray(frame.cells().length);
                int offset = frame.offset(bounds);
                for (int cell : frame.cells()) {
                    packed.add(cell + offset);
                }
                packedFrames.add(packed);
            }
            var lesson = new JsonObject();
            lesson.add("palette", states);
            lesson.add("frames", packedFrames);
            return lesson;
        }
    }

    private static final class Scan {
        final Job job;
        final Iterator<Object> sections;
        final Map<BlockPos, BlockState> blocks = new TreeMap<>(POSITION);
        final Bounds bounds = new Bounds();
        Iterator<?> positions;
        Object section;
        Grid grid;

        Scan(Job job, Iterator<Object> sections) {
            this.job = job;
            this.sections = sections;
        }

        boolean advance() throws ReflectiveOperationException {
            if (positions == null || !positions.hasNext()) {
                if (!sections.hasNext()) {
                    return false;
                }
                section = sections.next();
                positions = job.api.positions(section).iterator();
                grid = null;
                return true;
            }
            for (int i = 0; i < 64 && positions.hasNext(); i++) {
                if (++job.visits > MAX_SELECTION_VISITS) {
                    throw new UnsupportedFrame("Ponder lesson exceeds the visible selection scan limit");
                }
                BlockPos source = (BlockPos) positions.next();
                BlockState state = (BlockState) job.states.get(source);
                if (state == null || state.isAir()) {
                    continue;
                }
                if (grid == null) {
                    grid = Grid.from(job.api.transform(section));
                }
                BlockPos target = grid.place(source);
                BlockState rotated = grid.rotate(state);
                BlockState existing = blocks.putIfAbsent(target, rotated);
                if (existing != null && existing != rotated) {
                    throw new UnsupportedFrame("Visible Ponder sections overlap with conflicting block states");
                }
                if (existing == null) {
                    bounds.include(target);
                    if (blocks.size() > PonderData.MAX_CELLS || !bounds.fits()) {
                        throw new UnsupportedFrame("Ponder step exceeds the block or spatial bounds");
                    }
                }
            }
            return true;
        }
    }

    // Use the actual composed section transform, including its pivot and stabilization anchor.
    // Presentation fades and the camera transform are not part of the block lattice.
    private record Grid(int[] axes, int[] signs, int[] offset, Rotation yaw) {
        static Grid from(Matrix4f matrix) {
            int[] axes = new int[3];
            int[] signs = new int[3];
            int[] offset = new int[3];
            int used = 0;
            for (int row = 0; row < 3; row++) {
                int axis = -1;
                for (int col = 0; col < 3; col++) {
                    float coefficient = matrix.get(col, row);
                    int rounded = Math.round(coefficient);
                    if (!Float.isFinite(coefficient) || Math.abs(coefficient - rounded) > 0.00002f
                            || Math.abs(rounded) > 1 || (rounded != 0 && axis != -1)) {
                        throw new UnsupportedFrame("A visible Ponder section is not aligned to the block grid");
                    }
                    if (rounded != 0) {
                        axis = col;
                        signs[row] = rounded;
                    }
                }
                if (axis < 0 || (used & (1 << axis)) != 0) {
                    throw new UnsupportedFrame("A visible Ponder section is not aligned to the block grid");
                }
                used |= 1 << axis;
                axes[row] = axis;
                double corner = matrix.get(3, row) + (signs[row] - 1) / 2.0;
                long rounded = Math.round(corner);
                if (!Double.isFinite(corner) || Math.abs(corner - rounded) > 0.0002
                        || rounded < Integer.MIN_VALUE || rounded > Integer.MAX_VALUE) {
                    throw new UnsupportedFrame(
                            "A visible Ponder section has a fractional or out-of-range block offset");
                }
                offset[row] = (int) rounded;
            }
            Rotation yaw = null;
            if (axes[1] == 1 && signs[1] == 1) {
                yaw = axes[0] == 0
                        ? (signs[0] == 1 ? Rotation.NONE : Rotation.CLOCKWISE_180)
                        : (signs[0] == -1 ? Rotation.CLOCKWISE_90 : Rotation.COUNTERCLOCKWISE_90);
            }
            return new Grid(axes, signs, offset, yaw);
        }

        BlockPos place(BlockPos source) {
            return new BlockPos(coordinate(source, 0), coordinate(source, 1), coordinate(source, 2));
        }

        private int coordinate(BlockPos source, int row) {
            int v = switch (axes[row]) {
                case 0 -> source.getX();
                case 1 -> source.getY();
                default -> source.getZ();
            };
            long projected = (long) signs[row] * v + offset[row];
            if (projected < Integer.MIN_VALUE || projected > Integer.MAX_VALUE) {
                throw new UnsupportedFrame("A visible Ponder section extends out of range");
            }
            return (int) projected;
        }

        BlockState rotate(BlockState state) {
            if (yaw != null) {
                return yaw == Rotation.NONE ? state : state.rotate(yaw);
            }
            var axis = BlockStateProperties.AXIS;
            if (state.hasProperty(axis) && state.getProperties().size() == 1) {
                var source = state.getValue(axis);
                for (int i = 0; i < axes.length; i++) {
                    if (AXES[axes[i]] == source) {
                        return state.setValue(axis, AXES[i]);
                    }
                }
            }
            throw new UnsupportedFrame("A visible Ponder section tilts blocks outside supported state rotations");
        }
    }

    private static final class Bounds {
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;

        void include(BlockPos pos) {
            include(pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
        }

        void include(Bounds other) {
            if (other.x0 <= other.x1) {
                include(other.x0, other.y0, other.z0, other.x1, other.y1, other.z1);
            }
        }

        private void include(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            x0 = Math.min(x0, minX);
            y0 = Math.min(y0, minY);
            z0 = Math.min(z0, minZ);
            x1 = Math.max(x1, maxX);
            y1 = Math.max(y1, maxY);
            z1 = Math.max(z1, maxZ);
        }

        boolean fits() {
            return span(x0, x1) <= PonderData.MAX_AXIS && span(y0, y1) <= PonderData.MAX_AXIS
                    && span(z0, z1) <= PonderData.MAX_AXIS;
        }

        JsonObject dimensions() {
            return point(span(x0, x1), span(y0, y1), span(z0, z1));
        }

        private static long span(int lower, int upper) {
            return Math.max(0, (long) upper - lower + 1);
        }
    }

    private static JsonObject changes(Map<BlockPos, BlockState> before, Map<BlockPos, BlockState> after) {
        int added = 0, removed = 0, changed = 0;
        JsonArray examples = new JsonArray();
        for (var entry : after.entrySet()) {
            BlockState old = before.get(entry.getKey());
            if (old == null) {
                added++;
            } else if (old != entry.getValue()) {
                changed++;
                example(examples, entry.getKey(), old, entry.getValue());
            }
        }
        for (var entry : before.entrySet()) {
            if (!after.containsKey(entry.getKey())) {
                removed++;
                example(examples, entry.getKey(), entry.getValue(), null);
            }
        }
        if (added > 0 && examples.size() < CHANGE_EXAMPLES) {
            for (var entry : after.entrySet()) {
                if (!before.containsKey(entry.getKey())) {
                    example(examples, entry.getKey(), null, entry.getValue());
                    if (examples.size() == CHANGE_EXAMPLES) {
                        break;
                    }
                }
            }
        }
        JsonObject value = new JsonObject();
        value.addProperty("added", added);
        value.addProperty("removed", removed);
        value.addProperty("changed", changed);
        value.addProperty("examplesTruncated", added + removed + changed > examples.size());
        value.add("examples", examples);
        return value;
    }

    private static void example(JsonArray examples, BlockPos pos, BlockState old, BlockState state) {
        if (examples.size() < CHANGE_EXAMPLES) {
            JsonObject value = point(pos.getX(), pos.getY(), pos.getZ());
            value.addProperty("from", old == null ? "minecraft:air" : BlockStateParser.serialize(old));
            value.addProperty("to", state == null ? "minecraft:air" : BlockStateParser.serialize(state));
            examples.add(value);
        }
    }

    private static JsonObject point(long x, long y, long z) {
        JsonObject value = new JsonObject();
        value.addProperty("x", x);
        value.addProperty("y", y);
        value.addProperty("z", z);
        return value;
    }

    private static JsonObject summary(Board board, int scene) {
        JsonObject value = new JsonObject();
        value.addProperty("scene", scene);
        value.addProperty("id", board.id().toString());
        value.addProperty("title", board.title());
        return value;
    }

    // The native UI reverses registration order for graph traversal, preserving the chain of
    // entries without constraints, and falls back to registration order on duplicate IDs or cycles.
    private static List<Board> order(List<Board> boards) {
        if (boards.stream().allMatch(board -> board.order().isEmpty())) {
            return boards;
        }
        Map<ResourceLocation, Integer> ids = new HashMap<>();
        List<List<Integer>> edges = new ArrayList<>();
        for (int i = 0; i < boards.size(); i++) {
            if (ids.put(boards.get(i).id(), i) != null) {
                return boards;
            }
            edges.add(new ArrayList<>());
        }
        int previous = -1;
        for (int i = 0; i < boards.size(); i++) {
            if (boards.get(i).order().isEmpty()) {
                if (previous != -1) {
                    edges.get(previous).add(i);
                }
                previous = i;
            }
        }
        for (int i = 0; i < boards.size(); i++) {
            for (var constraint : boards.get(i).order()) {
                Integer other = ids.get(constraint.id());
                if (other != null) {
                    edges.get(constraint.before() ? i : other).add(constraint.before() ? other : i);
                }
            }
        }
        List<Board> sorted = new ArrayList<>();
        byte[] marks = new byte[boards.size()];
        for (int i = boards.size() - 1; i >= 0; i--) {
            if (!visit(i, edges, marks, boards, sorted)) {
                return boards;
            }
        }
        return sorted.reversed();
    }

    private static boolean visit(int i, List<List<Integer>> edges, byte[] marks, List<Board> boards,
            List<Board> sorted) {
        if (marks[i] != 0) {
            return marks[i] == 2;
        }
        marks[i] = 1;
        for (int successor : edges.get(i)) {
            if (!visit(successor, edges, marks, boards, sorted)) {
                return false;
            }
        }
        marks[i] = 2;
        sorted.add(boards.get(i));
        return true;
    }

    static class Failure extends IllegalArgumentException {
        Failure(String message) {
            super(message);
        }
    }

    static final class UnsupportedFrame extends Failure {
        UnsupportedFrame(String message) {
            super(message);
        }
    }
}
