package me.bluefunny.atelier.edit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.geometry.ShapeSteps;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Resolves overlapping parts in one draft before a single block is written. */
public final class BuildPlan {
    public static final int MAX_BLOCKS = 32_768;

    public static final int MAX_TARGETS = 4 * MAX_BLOCKS;
    private static final int PROTECTION_SAMPLE = 4;

    private NbtBatch nbt;
    private boolean inheritsNbt;
    private final SectionCells inheritedTargets = new SectionCells();

    public SectionCells inheritedTargets() {
        return inheritedTargets;
    }

    public boolean requiresNbt() {
        return nbt != null || inheritsNbt;
    }

    public NbtBatch nbt() {
        return nbt;
    }

    private NbtPatch patch(JsonObject part) {
        if (!part.has("nbt")) {
            return null;
        }
        if (!part.get("nbt").isJsonObject()) {
            throw new IllegalArgumentException("Expected nbt object");
        }
        if (nbt == null) {
            nbt = new NbtBatch();
        }

        return new NbtPatch(part.getAsJsonObject("nbt"));
    }

    public static BuildPlan patchExisting(JsonObject args) {
        var plan = new BuildPlan();
        plan.constraints(args);
        var patch = plan.patch(args);
        if (patch == null) {
            throw new IllegalArgumentException("Missing nbt patch");
        }

        var pos = Values.point(args, "at");
        if (plan.tile != null && !plan.tile.contains(pos)) {
            throw new IllegalArgumentException("Outside requested tile");
        }
        plan.put(pos, new Part((at, state) -> BlockImage.of(state), (at, state) -> true, patch));
        plan.checkTargets();
        return plan;
    }

    private record Part(BiFunction<BlockPos, BlockState, BlockImage> material, BiPredicate<BlockPos, BlockState> mask,
            NbtPatch patch) {
        private Part(BiFunction<BlockPos, BlockState, BlockImage> material, BiPredicate<BlockPos, BlockState> mask) {
            this(material, mask, null);
        }

        private Part(BlockImage image) {
            this((pos, before) -> image, (pos, before) -> true);
        }
    }

    public record Draft(List<NativeBatch.Edit> edits, Map<BlockPos, ObservedBlock> dependencies,
            Map<BlockPos, String> excluded, BiPredicate<BlockPos, BlockState> protectedTarget) {
    }

    private final Map<BlockPos, Set<String>> pins = new HashMap<>();
    private final Map<BlockPos, Part> targets = new LinkedHashMap<>();
    private final Map<BlockPos, NativeBatch.Support> supports = new HashMap<>();
    private final Map<BlockPos, NativeBatch.Support> stampAnchors = new HashMap<>();
    private final List<BlockPos> references = new ArrayList<>();
    private final BuildSelection protectedAreas = new BuildSelection();
    private final List<String> protectedMaterials = new ArrayList<>();
    private List<Predicate<BlockState>> materialGuards;
    private final Map<BlockPos, String> initialExcluded = new LinkedHashMap<>();
    private final JsonObject feedback = new JsonObject();
    private BuildSelection selected;
    private Predicate<BlockState> batchMask = state -> true;
    private BlockBox tile;
    private BlockBox bounds;
    private BlockBox inside;
    private int emitted;
    private ShapePages<Part> raster;
    private Terrain.Pages terrain;
    private boolean validationPage;
    private boolean workspace;
    private Rasterizer selectors;
    private int proposed;
    private final Set<String> protectedRecords = new LinkedHashSet<>();
    private boolean checkStampTargets;
    private Stamp.Footprint stampFootprint;
    private Stamp.Tiles stampTiles;
    private final SectionCells stampWrites = new SectionCells();
    private final Set<BlockPos> groundSupports = new HashSet<>();

    /** A requested cadence is an upper bound. Without one the server schedules by load. */
    public static int pace(JsonObject args) {
        return args.has("pace") || args.has("interval") ? Values.integer(args, "pace", 32, 1, 2048) : 4096;
    }

    public static BuildPlan parse(ServerLevel level, JsonObject args) {
        var plan = new BuildPlan();
        plan.parts(level, args, null);
        plan.checkTargets();
        return plan;
    }

    public static BuildPlan request(ServerLevel level, JsonObject args) {
        var task = rasterize(level, args);
        while (task.advance()) {
            // Synchronous entry for callers that already own their work budget.
        }
        return task.finish();
    }

    public static Rasterizer rasterize(ServerLevel level, JsonObject args) {
        var task = new Rasterizer();
        task.plan.raster = new ShapePages<>();
        task.plan.parts(level, args, task);
        return task;
    }

    /** Keep a single material order and selection across all pages. Publish only a complete raster. */
    public static final class Rasterizer {
        private final BuildPlan plan = new BuildPlan();
        private final ArrayDeque<Supplier<BooleanSupplier>> pending = new ArrayDeque<>();
        private BooleanSupplier current;

        public boolean advance() {
            long end = System.nanoTime() + 500_000L;
            for (int i = 0; i < 4096; i++) {
                if (current == null) {
                    if (pending.isEmpty()) {
                        return false;
                    }
                    current = pending.remove().get();
                }

                if (!current.getAsBoolean()) {
                    current = null;
                }
                if (System.nanoTime() >= end) {
                    break;
                }
            }
            return true;
        }

        public BuildPlan finish() {
            if (current != null || !pending.isEmpty()) {
                throw new IllegalStateException("Shape computation is incomplete");
            }
            if (!plan.raster.large()) {
                while (plan.raster.hasNext()) {
                    plan.raster.next(plan::put);
                }
                plan.raster = null;
                plan.checkTargets();
            }
            return plan;
        }
    }

    private void parts(ServerLevel level, JsonObject args, Rasterizer task) {
        constraints(args, task == null ? null : task.pending::add);
        var parts = args.getAsJsonArray("parts");
        if (parts == null || parts.isEmpty() || parts.size() > 128) {
            throw new IllegalArgumentException("Provide between 1 and 128 parts");
        }

        int pace = pace(args);
        boolean fastBoxBatches = pace > 32 && Values.integer(args, "interval", 0, 0, 200) == 0;
        batchMask = BuildMaterials.only(level, args.get("only"));
        int index = 0;
        for (var item : parts) {
            var part = item.getAsJsonObject();
            var materials = BuildMaterials.read(level, part, args.getAsJsonObject("placementRules"), pins);
            var mask = part.has("only") ? batchMask.and(BuildMaterials.only(level, part.get("only"))) : batchMask;
            var target = new Part(materials, (pos, state) -> mask.test(state), patch(part));
            int number = index++;
            if (task == null) {
                emit(part, number, fastBoxBatches, pos -> put(pos, target));
                continue;
            }

            String shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
            if (shape.equals("box")) {
                var from = Values.point(part, "from");
                var to = part.has("to") ? Values.point(part, "to") : from;
                int shell = Values.integer(part, "shell", 0, 0, Integer.MAX_VALUE);
                Values.integer(part, "height", 1, 1, Integer.MAX_VALUE);
                Values.integer(part, "width", 1, 1, Integer.MAX_VALUE);
                for (var box : Shapes.boxRegions(from, to, shell, tile)) {
                    task.pending.add(() -> raster.box(target, box));
                }
            } else {
                task.pending.add(() -> ShapeSteps.plan(part, pos -> {
                    if (tile == null || tile.contains(pos)) {
                        raster.overlay(target, pos);
                    }
                }, report -> profile(number, report)));
            }
        }
    }

    // A draft stays on the server. Its cells share the same section index, preview and approval as normal builds.
    private BiConsumer<BlockPos, BlockImage> checkSource;
    private Runnable scratchAccess;

    public static BuildPlan scratch(JsonObject args, Runnable access,
            BiConsumer<BlockPos, BlockImage> checkSource) {
        var plan = new BuildPlan();
        plan.constraints(args);
        plan.raster = new ShapePages<>();
        plan.scratchAccess = access;
        plan.checkSource = checkSource;
        return plan;
    }

    public void checkScratchAccess() {
        if (scratchAccess != null) {
            scratchAccess.run();
        }
    }

    public boolean workspace() {
        return workspace;
    }

    public boolean fromScratch() {
        return scratchAccess != null;
    }

    public BiConsumer<BlockPos, BlockImage> scratchWriter() {
        var palette = new HashMap<BlockImage, Part>();
        return (pos, image) -> {
            if (image.data() != null && nbt == null) {
                nbt = new NbtBatch();
            }

            raster.add(palette.computeIfAbsent(image, Part::new), pos);
        };
    }

    public boolean paged() {
        return raster != null || terrain != null || stampTiles != null;
    }

    public boolean hasPage() {
        return validationPage || !targets.isEmpty() || !initialExcluded.isEmpty();
    }

    boolean selecting() {
        if (selectors == null) {
            return false;
        }
        if (selectors.advance()) {
            return true;
        }

        selectors = null;
        return false;
    }

    public boolean scanningGround() {
        return stampFootprint != null && stampFootprint.scanning();
    }

    public CompletableFuture<Boolean> scanGround(ServerPlayer player, Map<BlockPos, BlockState> overlay,
            BooleanSupplier cancelled, Runnable guard) {
        return stampFootprint.resume(player, overlay, cancelled, guard, feedback);
    }

    /** Only the current section owns expanded geometry and per-position material rules. */
    public boolean nextPage() {
        targets.clear();
        pins.clear();
        emitted = 0;
        bounds = null;
        references.forEach(this::include);
        initialExcluded.clear();
        supports.clear();
        stampAnchors.clear();
        if (selecting()) {
            return true;
        }
        if (scanningGround()) {
            stampFootprint.advance(feedback);
            return true;
        }

        boolean hasData;
        if (stampTiles != null) {
            hasData = stampTiles.next(this);
            stampAnchors.values().forEach(support -> include(support.pos()));
        } else if (terrain != null) {
            hasData = terrain.next(this);
        } else {
            hasData = raster.hasNext();
        }
        if (!hasData) {
            if (terrain != null && !terrain.proposed() && !validationPage) {
                // Even an unchanged surface must validate materials and all explicit dependencies.
                validationPage = true;
                include(terrain.bounds().min());
                include(terrain.bounds().max());
                return true;
            }
            if (proposed == 0 && (terrain == null || terrain.proposed())) {
                checkTargets();
            }

            if (tile != null) {
                feedback.addProperty("targets", proposed);
            }
            return false;
        }

        if (raster != null) {
            raster.next(this::put);
        }
        if (!targets.isEmpty()) {
            checkTargets();
            proposed = Math.addExact(proposed, targets.size());
        }

        return true;
    }

    /** The caller supplies verified, disjoint windows from a single Axiom operation. */
    public static final class Workspace {
        private final BuildPlan plan;
        private final Map<BlockImage, Part> palette = new HashMap<>();
        private final ResourceKey<Biome> biome;

        public Workspace(JsonObject args) {
            plan = stamping(args, false, null);
            plan.raster = new ShapePages<>();
            plan.workspace = true;
            biome = switch (Values.required(args, "op")) {
                case "biome_painter", "set_biome" -> BiomePatch.key(args);
                default -> null;
            };
            if (biome != null) {
                plan.feedback.addProperty("biome", biome.location().toString());
            }
        }

        public void append(BlockBox page, String data) {
            var changes = biome == null ? AxiomCanvas.decode(page, data) : BiomePatch.decode(page, data, biome);
            changes.forEach((pos, image) -> plan.raster.add(palette.computeIfAbsent(image, Part::new), pos));
        }

        public BuildPlan finish() {
            if (!plan.raster.hasNext()) {
                throw new IllegalArgumentException("No changes in the Axiom workspace");
            }
            return plan;
        }
    }

    private Structures.ImportAccess importAccess = Structures.ImportAccess.NONE;

    public Structures.ImportAccess importAccess() {
        return importAccess;
    }

    static BuildPlan imported(Map<BlockPos, BlockImage> blocks, JsonObject args) {
        var plan = stamp(blocks, args);
        plan.importAccess = Structures.ImportAccess.of(args);
        return plan;
    }

    private static BuildPlan stamp(Map<BlockPos, BlockImage> blocks, JsonObject args) {
        var plan = stamping(args, false, null);
        if (!plan.selectors.pending.isEmpty()) {
            // Apply masks before expanding even a one-cell clipboard. The selector itself can span many pages.
            var input = new Import();
            input.append(blocks);
            plan.raster = input.raster;
        } else {
            blocks.forEach((pos, image) -> plan.put(pos, new Part(image)));
            plan.checkTargets();
        }
        return plan;
    }

    /** Accumulate a streamed clipboard without retaining an object per voxel. */
    static final class Import {
        private final ShapePages<Part> raster = new ShapePages<>();
        private final Map<BlockImage, Part> palette = new HashMap<>();
        private final SectionCells seen = new SectionCells();
        private long dataBytes;

        void append(Map<BlockPos, BlockImage> blockPage) {
            blockPage.forEach((at, image) -> {
                if (!seen.add(at)) {
                    throw new IllegalArgumentException("Duplicate position in imported structure");
                }
                if (image.data() != null && (dataBytes += image.data().sizeInBytes()) > 16 * 1024 * 1024) {
                    throw new IllegalArgumentException("Imported block entity data exceeds available memory");
                }

                raster.add(palette.computeIfAbsent(image, Part::new), at);
            });
        }

        BuildPlan finish(JsonObject args) {
            var plan = stamping(args, false, null);
            plan.importAccess = Structures.ImportAccess.of(args);
            if (raster.large() || !plan.selectors.pending.isEmpty()) {
                plan.raster = raster;
            } else {
                while (raster.hasNext()) {
                    raster.next(plan::put);
                }

                plan.checkTargets();
            }
            return plan;
        }
    }

    static BuildPlan stamping(JsonObject args, boolean placed, Stamp.Footprint footprint) {
        var task = new Rasterizer();
        var plan = task.plan;
        plan.constraints(args, task.pending::add);
        plan.selectors = task;
        plan.checkStampTargets = placed;
        plan.stampFootprint = footprint;
        return plan;
    }

    void stampPages(Stamp.Tiles tiles) {
        stampTiles = tiles;
    }

    void putStamp(BlockPos pos, BlockImage image, NativeBatch.Support anchor) {
        putTarget(pos, new Part(image));
        if (anchor != null && !protectedAreas.contains(pos)) {
            stampAnchors.put(pos, anchor);
        }
    }

    void finishStamp() {
        stampAnchors.values().forEach(support -> include(support.pos()));
        checkTargets();
    }

    static BuildPlan terrain(JsonObject args, Terrain.Pages pages) {
        var task = new Rasterizer();
        var plan = task.plan;
        plan.constraints(args, task.pending::add);
        plan.selectors = task;
        plan.terrain = pages;
        return plan;
    }

    void terrainPage(Terrain.Changes changes, Map<BlockPos, String> excluded) {
        initialExcluded.putAll(excluded);
        excluded.keySet().forEach(this::include);
        changes.blocks.forEach((pos, material) -> {
            put(pos, new Part((cell, before) -> material.on(before), (cell, before) -> true));
            var support = changes.supports.get(pos);
            if (support != null && targets.containsKey(pos)) {
                supports.put(pos, support);
            }
        });
    }

    static BuildPlan terrain(Map<BlockPos, BuildMaterials.Material> blocks, Map<BlockPos, NativeBatch.Support> supports,
            BlockBox area, JsonObject args) {
        return terrain(blocks, supports, area, args, Map.of());
    }

    static BuildPlan terrain(Map<BlockPos, BuildMaterials.Material> blocks, Map<BlockPos, NativeBatch.Support> supports,
            BlockBox area, JsonObject args, Map<BlockPos, String> omitted) {
        var plan = new BuildPlan();
        plan.initialExcluded.putAll(omitted);
        plan.constraints(args);
        blocks.forEach((pos, material) -> plan.put(pos,
                new Part((cell, before) -> material.on(before), (cell, before) -> true)));
        supports.forEach((pos, support) -> {
            if (pos.getX() != support.pos().getX() || pos.getZ() != support.pos().getZ()) {
                throw new IllegalArgumentException("Terrain support must be in the same column");
            }

            plan.supports.put(pos, support);
        });
        if (blocks.isEmpty()) {
            plan.include(area.min());
            plan.include(area.max());
        } else {
            plan.checkTargets();
        }

        return plan;
    }

    public JsonObject feedback() {
        return feedback;
    }

    private void constraints(JsonObject args) {
        constraints(args, null);
    }

    private void constraints(JsonObject args, Consumer<Supplier<BooleanSupplier>> schedule) {
        if (args.has("tile")) {
            tile = Values.box(args.getAsJsonObject("tile"));
        }
        if (args.has("inside")) {
            inside = Values.box(args.getAsJsonObject("inside"));
        }

        if (args.has("select")) {
            selected = new BuildSelection();
            for (var selector : selectors(args, "select")) {
                if (!selector.isJsonObject()) {
                    throw new IllegalArgumentException("select requires spatial selection objects");
                }

                selected.add(selector.getAsJsonObject(), schedule);
            }
        }
        if (args.has("protect")) {
            for (var area : selectors(args, "protect")) {
                if (area.isJsonPrimitive() && area.getAsJsonPrimitive().isString()) {
                    protectedMaterials.add(area.getAsString());
                } else if (area.isJsonObject()) {
                    protectedAreas.add(area.getAsJsonObject(), schedule);
                } else {
                    throw new IllegalArgumentException("protect requires material names or spatial selection objects");
                }
            }
        }

        if (args.has("depends")) {
            for (var value : args.getAsJsonArray("depends")) {
                var pos = Values.point(value, "depends");
                references.add(pos);
                include(pos);
            }

            if (references.size() > 64) {
                throw new IllegalArgumentException("Use at most 64 connection points");
            }
        }
    }

    private static JsonArray selectors(JsonObject args, String key) {
        var value = args.get(key);
        if (!value.isJsonArray() || key.equals("select") && value.getAsJsonArray().isEmpty()) {
            throw new IllegalArgumentException(key + " requires an array of selection objects");
        }

        return value.getAsJsonArray();
    }

    private void emit(JsonObject part, int index, boolean fastBoxBatches, Consumer<BlockPos> sink) {
        int shell = Values.integer(part, "shell", 0, 0, 128);
        int width = Values.integer(part, "width", 1, 1, 256);
        int height = Values.integer(part, "height", 1, 1, 512);
        var shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
        switch (shape) {
            case "brush" -> NativeBrush.emit(part, sink);
            case "native" -> ShapeMask.emit(part.getAsJsonObject("mask"), sink);
            case "box" -> {
                var from = Values.point(part, "from");
                var to = part.has("to") ? Values.point(part, "to") : from;
                Shapes.boxForBuild(from, to, shell, tile, MAX_BLOCKS, fastBoxBatches, sink);
            }

            case "line" -> Shapes.line(Values.point(part, "from"), Values.point(part, "to"), width, height, sink);
            case "sweep" -> Shapes.sweep(Values.points(part, "points"), Values.points(part, "section"),
                    Values.flag(part, "bezier", false), sink);
            case "bezier" -> Shapes.bezier(Values.points(part, "points"), width, height, sink);
            case "revolve" -> {
                var center = Values.point(part, "center");
                var controls = Values.points(part, "points");
                if (part.has("axisDirection") || part.has("tolerance")) {
                    var axis = part.has("axisDirection") ? Values.point(part, "axisDirection") : new BlockPos(0, 1, 0);
                    if (part.has("tolerance") && (!part.get("tolerance").isJsonPrimitive()
                            || !part.getAsJsonPrimitive("tolerance").isNumber())) {
                        throw new IllegalArgumentException("tolerance must be a number");
                    }

                    double tolerance = part.has("tolerance")
                            ? part.get("tolerance").getAsDouble()
                            : Shapes.DEFAULT_REVOLUTION_TOLERANCE;
                    var report = Shapes.revolve(center, axis, controls, shell, tolerance, sink);
                    profile(index, report);
                } else {
                    Shapes.revolve(center, controls, shell, sink);
                }
            }

            case "dome", "ellipsoid" -> {
                var radius = Values.point(part, "radii");
                if (radius.getX() > 128 || radius.getY() > 128 || radius.getZ() > 128) {
                    throw new IllegalArgumentException("A radius cannot exceed 128 blocks in a single action");
                }

                Shapes.ellipsoid(Values.point(part, "center"), radius.getX(), radius.getY(), radius.getZ(),
                        shell, shape.equals("dome"), sink);
            }
            default -> throw new IllegalArgumentException("Unknown shape: " + shape);
        }
    }

    private void profile(int index, Shapes.RevolutionReport report) {
        var info = Values.box(BlockBox.of(report.min(), report.max()));
        info.addProperty("part", index);
        info.addProperty("blocks", report.blocks());
        info.addProperty("maxOuterDeviation", report.maxOuterDeviation());
        info.add("outerAt", Values.point(report.outerAt()));
        if (report.innerAt() != null) {
            info.addProperty("maxInnerDeviation", report.maxInnerDeviation());
            info.add("innerAt", Values.point(report.innerAt()));
        }

        if (!feedback.has("profiles")) {
            feedback.add("profiles", new JsonArray());
        }
        feedback.getAsJsonArray("profiles").add(info);
    }

    private void include(BlockPos pos) {
        bounds = bounds == null ? BlockBox.of(pos) : bounds.include(pos);
    }

    private void put(BlockPos pos, Part part) {
        if (tile != null && !tile.contains(pos)) {
            return;
        }
        if (++emitted > 8 * MAX_TARGETS) {
            throw new IllegalArgumentException("Too much overlapping geometry in one action");
        }
        if (selected != null && !selected.contains(pos)) {
            return;
        }

        putTarget(pos, part);
    }

    private void putTarget(BlockPos pos, Part part) {
        if (inside != null && !inside.contains(pos)) {
            throw new IllegalArgumentException("Geometry exceeds the explicit boundary at " + pos.toShortString());
        }
        if (targets.put(pos.immutable(), part) == null) {
            if (targets.size() > MAX_TARGETS) {
                throw new IllegalArgumentException("Use inclusive options.tile from/to bounds to partition the same "
                        + "parts into regions of at most " + MAX_TARGETS + " blocks");
            }

            include(pos);
        }
    }

    boolean intersectsStamp(long x, long minY, long maxY, long z) {
        if (tile != null) {
            if (x < tile.min().getX() || x > tile.max().getX() || z < tile.min().getZ() || z > tile.max().getZ()) {
                return false;
            }

            minY = Math.max(minY, tile.min().getY());
            maxY = Math.min(maxY, tile.max().getY());
        }
        if (minY > maxY) {
            return false;
        }
        if (selected == null) {
            return true;
        }
        if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
            return false;
        }

        return selected.intersectsColumn((int) x, minY, maxY, (int) z);
    }

    private void checkTargets() {
        if (targets.isEmpty()) {
            throw new IllegalArgumentException(tile == null && selected == null
                    ? "No blocks were specified"
                    : "The geometry does not intersect the requested tile and selection");
        }

        for (var pos : references) {
            if (targets.containsKey(pos)) {
                throw new IllegalArgumentException("A connection point cannot also be written: " + pos.toShortString());
            }
        }

        if (tile != null) {
            feedback.add("tile", Values.box(tile));
            feedback.addProperty("targets", targets.size());
        }
    }

    public boolean allowsNeighbor(ServerLevel level, BlockPos pos,
            BlockState state) {
        return (inside == null || inside.contains(pos)) && (tile == null || tile.contains(pos))
                && (selected == null || selected.contains(pos)) && !references.contains(pos)
                && !protectedAreas.contains(pos) && batchMask.test(state) && !protectsMaterial(level, state);
    }

    public boolean protectsMaterial(ServerLevel level, BlockState state) {
        for (var guard : materialGuards(level)) {
            if (guard.test(state)) {
                return true;
            }
        }
        return false;
    }

    private List<Predicate<BlockState>> materialGuards(ServerLevel level) {
        if (materialGuards == null) {
            materialGuards = protectedMaterials.stream().map(name -> BuildMaterials.match(level, name)).toList();
        }
        return materialGuards;
    }

    public Set<BlockPos> proposedPositions(Draft draft) {
        var positions = new HashSet<>(targets.keySet());
        positions.removeAll(draft.excluded().keySet());
        return positions;
    }

    public BlockBox bounds() {
        return bounds;
    }

    public Set<BlockPos> targets() {
        return targets.keySet();
    }

    public Collection<BlockPos> observedTargets() {
        return checkStampTargets
                ? targets.keySet().stream().filter(pos -> !protectedAreas.contains(pos)).toList()
                : targets.keySet();
    }

    public Set<BlockPos> observedReferences() {
        var points = new LinkedHashSet<>(references);
        supports.values().forEach(s -> points.add(s.pos()));
        stampAnchors.values().forEach(s -> points.add(s.pos()));
        return points;
    }

    public CompletableFuture<WorldSurvey> survey(ServerPlayer player) {
        return survey(player, () -> false);
    }

    public CompletableFuture<WorldSurvey> survey(ServerPlayer player, BooleanSupplier cancelled) {
        var cells = observedTargets();
        var anchors = stampAnchors.values().stream().map(NativeBatch.Support::pos).distinct().toList();
        if (checkStampTargets || cells.isEmpty()) {
            return WorldSurvey.readForBuild(player, bounds, cancelled, cells, references, anchors);
        }

        var fringe = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos>();
        var mask = SelectionAccess.current(player);
        // Load the first cell over each boundary. The cell behind a readable neighbor may be private.
        for (var pos : cells) {
            int x = pos.getX() & 15;
            int z = pos.getZ() & 15;
            if (x <= 1) {
                addMargin(fringe, mask, player, pos.west(x + 1));
            } else if (x >= 14) {
                addMargin(fringe, mask, player, pos.east(16 - x));
            }
            if (z <= 1) {
                addMargin(fringe, mask, player, pos.north(z + 1));
            } else if (z >= 14) {
                addMargin(fringe, mask, player, pos.south(16 - z));
            }
        }

        return WorldSurvey.readWindow(player, bounds, cancelled, raster == null ? null : raster::upcoming,
                cells, references, anchors, fringe.values());
    }

    private static void addMargin(it.unimi.dsi.fastutil.longs.Long2ObjectMap<BlockPos> fringe,
            SelectionAccess mask, ServerPlayer player, BlockPos pos) {
        long key = ChunkPos.asLong(pos);
        if (!fringe.containsKey(key) && !mask.hiddenCell(pos) && WorkOrigin.level(player).isInWorldBounds(pos)
                && WorkOrigin.level(player).getWorldBorder().isWithinBounds(pos)) {
            fringe.put(key, pos);
        }
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view) {
        return prepare(player, view, Map.of());
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view, Map<String, BlockBox> projectProtections) {
        feedback.remove("alreadyMatched");
        var level = WorkOrigin.level(player);
        if (feedback.has("biome") && !level.registryAccess()
                .registryOrThrow(Registries.BIOME)
                .containsKey(ResourceLocation.parse(feedback.get("biome").getAsString()))) {
            throw new IllegalArgumentException("Unknown biome");
        }

        var keep = materialGuards(level);
        var checkedChunks = new LongOpenHashSet();
        var edits = new ArrayList<NativeBatch.Edit>();
        var excluded = new LinkedHashMap<>(initialExcluded);
        var dependencies = new HashMap<BlockPos, ObservedBlock>();
        var matchedProtections = protectedRecords;
        var targetBounds = bounds.aabb();
        var nearbyProtections = projectProtections.entrySet().stream()
                .filter(protection -> protection.getValue().aabb().intersects(targetBounds)).toList();

        for (var pos : references) {
            dependencies.put(pos, ObservedBlock.read(currentChunk(level, view, pos, checkedChunks), pos));
        }
        for (var entry : targets.entrySet()) {
            var pos = entry.getKey();
            var part = entry.getValue();
            if (protectedAreas.contains(pos)) {
                excluded.put(pos, "protected");
                continue;
            }
            if (!NativeBatch.mayEdit(player, pos)) {
                throw new IllegalArgumentException("Server disallows editing " + pos.toShortString());
            }

            var chunk = currentChunk(level, view, pos, checkedChunks);
            var before = BlockImage.read(chunk, pos);
            if (checkSource != null) {
                checkSource.accept(pos, before);
            }

            var visible = view.state(pos);
            if (keep.stream().anyMatch(test -> test.test(before.state()) || test.test(visible))) {
                excluded.put(pos, "protected material");
                continue;
            }

            var target = part.material.apply(pos, visible);
            var prior = view.planned(pos);
            var inherited = target.biome() == null ? null : prior;
            boolean guarded = prior != null && prior.target().data() != null && !prior.onlyBiome()
                    && view.plannedNbt(pos);
            boolean carry = false;
            if (target.biome() != null) {
                if (before.biome() == null) {
                    throw new IllegalArgumentException("No biome at this position");
                }

                target = (prior == null ? before : prior.target()).withBiome(target.biome());
                if (prior == null && target.matches(before)) {
                    continue;
                }
                // This action takes over the prior write, including its authorization through redo.
                inheritsNbt |= guarded;
            } else if (prior != null) {
                if (prior.changesBiome()) {
                    target = target.withBiome(prior.target().biome());
                }

                carry = guarded && part.patch == null && target.data() == null
                        && target.state().getBlock() == prior.target().state().getBlock();
            }
            if (!carry && part.patch == null && target.matches(before) && part.mask.test(pos, visible)
                    && BlockLinks.partner(pos, target.state()) == null && !pins.containsKey(pos)
                    && (inherited == null || inherited.pinned() == null)) {
                continue;
            }
            if (!part.mask.test(pos, visible)) {
                excluded.put(pos, "filtered by only");
                continue;
            }

            boolean projectProtected = false;
            for (var protection : nearbyProtections) {
                if (protection.getValue().contains(pos)) {
                    projectProtected = true;
                    matchedProtections.add(protection.getKey());
                }
            }

            if (projectProtected) {
                excluded.put(pos, "project protection");
                continue;
            }
            if (checkStampTargets && !Stamp.safeTarget(pos, before.state())) {
                throw new IllegalArgumentException(
                        "Placement would replace a sensitive block at " + pos.toShortString());
            }

            if (part.patch != null) {
                var previous = prior == null ? before : prior.target();
                if (previous.state().getBlock() == before.state().getBlock() && previous.data() == null) {
                    previous = before;
                }

                var next = nbt.apply(target.state(), previous, part.patch);
                target = target.biome() == null ? next : next.withBiome(target.biome());
                if (target.matches(before) && prior == null) {
                    continue;
                }
            } else if (fromScratch() && target.data() != null) {
                target = nbt.track(target);
            } else if (carry) {
                // Resample a changed state before it can replace a staged block entity.
                if (nbt == null) {
                    nbt = new NbtBatch();
                }
                target = nbt.track(new BlockImage(target.state(), prior.target().data(), target.biome()));
            }

            boolean layered = inherited != null || carry || prior != null && prior.changesBiome();
            if (layered) {
                inheritedTargets.add(pos);
            }
            // Re-reading a changed cell acknowledges the survey, not an overwrite of the old
            // placement. Keep its original observation for approval and material protection.
            var observed = layered ? prior.before() : new ObservedBlock(before, BlockRevisions.at(chunk, pos));
            var support = inherited != null
                    ? inherited.support()
                    : checkStampTargets ? stampAnchors.get(pos) : supports.get(pos);
            edits.add(new NativeBatch.Edit(pos, observed, target, support,
                    inherited != null ? inherited.pinned() : pins.get(pos)));
        }
        if (checkStampTargets) {
            for (var edit : edits) {
                if (groundSupports.contains(edit.pos())) {
                    throw new IllegalArgumentException("Placement overlaps ground support at "
                            + edit.pos().toShortString());
                }
                stampWrites.add(edit.pos());
            }
            var anchors = new HashMap<BlockPos, ObservedBlock>();

            for (var edit : edits) {
                var support = edit.support();
                if (support == null) {
                    continue;
                }

                var pos = support.pos();
                groundSupports.add(pos);
                if (stampWrites.contains(pos)) {
                    throw new IllegalArgumentException("Placement overlaps ground support at " + pos.toShortString());
                }
                var current = anchors.computeIfAbsent(pos, point -> ObservedBlock.read(
                        currentChunk(level, view, point, checkedChunks), point));
                if (!current.equals(support.observed())) {
                    throw new IllegalStateException("Support changed at " + pos.toShortString() + ". Survey it again.");
                }
            }
        }

        if (stampFootprint != null) {
            var columns = new LinkedHashMap<BlockPos, Integer>();
            // Include unchanged blocks that already match the structure.
            for (var entry : targets.entrySet()) {
                var pos = entry.getKey();
                if (!excluded.containsKey(pos)
                        && !entry.getValue().material.apply(pos, view.state(pos)).state().isAir()) {
                    columns.merge(new BlockPos(pos.getX(), 0, pos.getZ()), pos.getY(), Math::min);
                }
            }

            stampFootprint.include(view, columns, stampTiles == null || stampTiles.lastInColumn());
            if (stampTiles == null) {
                stampFootprint.advance(feedback);
            }
        }
        reportProjectProtections(matchedProtections, projectProtections);
        if (!targets.isEmpty() && edits.isEmpty() && excluded.isEmpty()) {
            feedback.addProperty("alreadyMatched", "规划时所有目标均已是指定状态。");
        }
        // Keep only the material tests, never the plan's entire target map.
        boolean stamp = checkStampTargets;
        return new Draft(edits, dependencies, excluded, (pos, state) -> stamp && !Stamp.safeTarget(pos, state)
                || keep.stream().anyMatch(test -> test.test(state)));
    }

    private void reportProjectProtections(Set<String> matched, Map<String, BlockBox> protections) {
        feedback.remove("projectProtection");
        if (matched.isEmpty()) {
            return;
        }

        var records = new JsonArray();
        for (var name : matched) {
            var record = new JsonObject();
            record.addProperty("name", name);
            record.add("area", Values.box(protections.get(name)));
            records.add(record);
            if (records.size() == PROTECTION_SAMPLE) {
                break;
            }
        }

        var report = new JsonObject();
        report.add("entries", records);
        String hint = "先用 project get（kind=protect、name）核对相交记录。仅当玩家明确改变保护要求才用 put 修订范围。现场变动需重新读取。";
        if (matched.size() > records.size()) {
            report.addProperty("more", matched.size() - records.size());
            hint += "其余可用 project list 按 kind=protect 和施工范围筛查。";
        }

        report.addProperty("hint", hint);
        feedback.add("projectProtection", report);
    }

    private static LevelChunk currentChunk(ServerLevel level, WorldSurvey view,
            BlockPos pos, LongSet checkedChunks) {
        var chunk = view.chunk(pos);
        if (chunk == null) {
            throw new IllegalStateException("No current data at " + pos.toShortString());
        }

        var column = chunk.getPos();
        // A view retained after preparation must still refer to the live chunk.
        if (checkedChunks.add(column.toLong()) && level.getChunkSource().getChunkNow(column.x, column.z) != chunk) {
            throw new IllegalStateException(
                    "Chunk data expired at " + pos.toShortString()
                            + ". Survey it again or split the build with options.tile.");
        }

        return chunk;
    }
}
