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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.geometry.ShapeSteps;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.NbtTools;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Resolves overlapping parts in one draft before a single block is written. */
public final class BuildPlan {
    public static final int MAX_BLOCKS = 32_768;

    public static final int MAX_TARGETS = 4 * MAX_BLOCKS;
    private static final int PROTECTION_SAMPLE = 4;
    private static final int REFERENCE_WINDOW_CHUNKS = 64;
    private static final int REFERENCE_WINDOW_POINTS = 1024;

    private NbtBatch nbt;
    private Function<BlockState, CompoundTag> nbtDefaults;
    private NbtBatch.Result netNbt;
    private boolean readLiveNbt;
    private SectionCells liveNbtTargets = new SectionCells();
    private final SectionCells inheritedTargets = new SectionCells();
    private SectionCells inheritedDataTargets = new SectionCells();
    private Set<BlockImage> verifiedImports;

    public SectionCells inheritedTargets() {
        return inheritedTargets;
    }

    public SectionCells inheritedDataTargets() {
        return inheritedDataTargets;
    }

    public boolean requiresNbt() {
        return netNbt != null && !netNbt.targets().isEmpty();
    }

    public SectionCells netNbtTargets() {
        return netNbt.targets();
    }

    public SectionCells netNbtReadTargets() {
        return liveNbtTargets;
    }

    public List<NbtBatch.Sample> samples() {
        return netNbt == null ? List.of() : netNbt.samples();
    }

    public void finishNbt(List<NativeBatch.Edit> edits) {
        netNbt = nbt == null ? new NbtBatch.Result(new SectionCells(), List.of()) : nbt.resolve(edits);
        nbt = null;
        // Verified imports bypass trials, but their surviving writes can still depend on a live read.
        liveNbtTargets = effectiveDataTargets(edits, liveNbtTargets);
        inheritedDataTargets = effectiveDataTargets(edits, inheritedDataTargets);
        readLiveNbt = !liveNbtTargets.isEmpty();
    }

    private static SectionCells effectiveDataTargets(List<NativeBatch.Edit> edits, SectionCells candidates) {
        if (candidates.isEmpty()) {
            return candidates;
        }

        var effective = new SectionCells();
        if (edits instanceof EditPages pages) {
            for (var pos : candidates) {
                var edit = pages.find(pos);
                if (edit != null && writesData(edit)) {
                    effective.add(pos);
                }
            }
        } else {
            for (var edit : edits) {
                if (candidates.contains(edit.pos()) && writesData(edit)) {
                    effective.add(edit.pos());
                }
            }
        }
        return effective;
    }

    private static boolean writesData(NativeBatch.Edit edit) {
        return edit.target().data() != null && !edit.onlyBiome() && !edit.target().matches(edit.before().image());
    }

    public void bindNbtDefaults(Function<BlockState, CompoundTag> defaults) {
        nbtDefaults = defaults;
    }

    public Decision nbtReadDecision(ServerPlayer player) {
        return readLiveNbt ? NbtTools.readDecision(player) : Decision.ALLOWED;
    }

    void recordNbtRead(BlockPos pos) {
        liveNbtTargets.add(pos);
    }

    NbtBatch nbtBatch() {
        if (nbt == null) {
            nbt = new NbtBatch();
            nbt.bind(nbtDefaults);
        }
        return nbt;
    }

    private NbtPatch patch(JsonObject part) {
        if (!part.has("nbt")) {
            return null;
        }
        if (!part.get("nbt").isJsonObject()) {
            throw new IllegalArgumentException("Expected nbt object");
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
        plan.put(pos, new MaterialPart((at, state) -> BlockImage.of(state), state -> true, patch));
        plan.checkTargets();
        return plan;
    }

    private interface Part {
        BlockImage resolve(BlockPos pos, BlockState before);

        default boolean allows(BlockState before) {
            return true;
        }

        default NbtPatch patch() {
            return null;
        }
    }

    private record FixedPart(BlockImage image) implements Part {
        @Override
        public BlockImage resolve(BlockPos pos, BlockState before) {
            return image;
        }
    }

    private record MaterialPart(BiFunction<BlockPos, BlockState, BlockImage> material, Predicate<BlockState> mask,
            NbtPatch patch) implements Part {
        @Override
        public BlockImage resolve(BlockPos pos, BlockState before) {
            return material.apply(pos, before);
        }

        @Override
        public boolean allows(BlockState before) {
            return mask.test(before);
        }
    }

    public record Draft(List<NativeBatch.Edit> edits, Map<BlockPos, ObservedBlock> dependencies,
            Map<BlockPos, String> excluded, BiPredicate<BlockPos, BlockImage> protectedTarget,
            Predicate<BlockPos> protectedSpace) {
        public Draft(List<NativeBatch.Edit> edits, Map<BlockPos, ObservedBlock> dependencies,
                Map<BlockPos, String> excluded, BiPredicate<BlockPos, BlockImage> protectedTarget) {
            this(edits, dependencies, excluded, protectedTarget, pos -> false);
        }
    }

    public record Companion(NativeBatch.Edit guard, LevelChunk chunk, boolean projected) {
    }

    private Map<BlockPos, Companion> companions;

    public Collection<Companion> companions() {
        return companions == null ? List.of() : companions.values();
    }

    private final Map<BlockPos, Set<String>> pins = new HashMap<>();
    private final Map<BlockPos, Part> targets = new LinkedHashMap<>();
    private final Map<BlockPos, NativeBatch.Support> supports = new HashMap<>();
    private final Map<BlockPos, NativeBatch.Support> stampAnchors = new HashMap<>();
    private final Map<BlockPos, Stamp.Source> stampSources = new HashMap<>();
    private final Set<BlockPos> references = new LinkedHashSet<>();
    private final Set<BlockPos> withdrawals = new HashSet<>();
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
    private ShapePages<Part> raster;
    private Terrain.Pages terrain;
    private boolean validationPage;
    private boolean workspace;
    private boolean stateOnlyWorkspace;
    private boolean groupedWorkspace;
    private Rasterizer selectors;
    private int proposed;
    private final Set<String> protectedRecords = new LinkedHashSet<>();
    private boolean checkStampTargets;
    private boolean groundedStamp;
    private boolean stateOnlyStamp;
    private Stamp.Footprint stampFootprint;
    private Stamp.Tiles stampTiles;
    private final Set<BlockPos> groundSupports = new HashSet<>();

    /** Explicit cadence is an upper bound; an interval of zero alone still uses load-based scheduling. */
    public static int pace(JsonObject args) {
        int interval = Values.integer(args, "interval", 0, 0, 200);
        return args.has("pace") || interval > 0 ? Values.integer(args, "pace", 32, 1, 2048) : BuildAction.AUTO_PACE;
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
        constraints(args, task.pending::add);
        var parts = args.getAsJsonArray("parts");
        if (parts == null || parts.isEmpty() || parts.size() > 128) {
            throw new IllegalArgumentException("Provide between 1 and 128 parts");
        }

        pace(args);
        batchMask = BuildMaterials.only(level, args.get("only"));
        int index = 0;
        for (var item : parts) {
            var part = item.getAsJsonObject();
            var materials = BuildMaterials.read(level, part, args.getAsJsonObject("placementRules"), pins);
            var mask = BuildMaterials.only(level, part.get("only"));
            var target = new MaterialPart(materials, mask, patch(part));
            int number = index++;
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
        return (pos, image) -> raster.add(palette.computeIfAbsent(image, FixedPart::new), pos);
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
        if (terrain != null) {
            throw new IllegalStateException("Terrain pages require cancellable preparation");
        }
        return nextPage(() -> false).join();
    }

    public CompletableFuture<Boolean> nextPage(BooleanSupplier cancelled) {
        targets.clear();
        pins.clear();
        bounds = null;
        initialExcluded.clear();
        supports.clear();
        stampAnchors.clear();
        stampSources.clear();
        if (selecting()) {
            return CompletableFuture.completedFuture(true);
        }
        if (terrain != null) {
            return terrain.next(this, cancelled).thenApply(this::finishPage);
        }

        boolean hasData = stampTiles != null ? stampTiles.next(this) : raster.hasNext();
        return CompletableFuture.completedFuture(finishPage(hasData));
    }

    private boolean finishPage(boolean hasData) {
        if (!hasData) {
            if (terrain != null && !terrain.proposed() && !validationPage) {
                // An unchanged surface still validates its material specification.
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

        public Workspace(ServerLevel level, JsonObject args) {
            plan = stamping(args, false, null, false);
            plan.raster = new ShapePages<>();
            plan.workspace = true;
            String operation = Values.required(args, "op");
            if (operation.equals("shape")) {
                var config = args.getAsJsonObject("config");
                if (config != null) {
                    var destination = BuildMaterials.shapeDestination(level, config,
                            AxiomTool.metaballRange(config) != 0);
                    if (destination != null) {
                        plan.batchMask = destination;
                    }
                }
            }
            biome = switch (operation) {
                case "biome_painter", "set_biome" -> BiomePatch.key(args);
                default -> null;
            };
            var tool = AxiomTool.find(operation);
            plan.stateOnlyWorkspace = biome == null && tool.stateOnlyTransform(args);
            // A page may hold only one side of a coupled edit. Never trim it cell by cell.
            plan.groupedWorkspace = tool.groupedEdit(args);
            if (biome != null) {
                plan.feedback.addProperty("biome", biome.location().toString());
            }
        }

        public void append(BlockBox page, String data) {
            var changes = biome == null ? AxiomCanvas.decode(page, data) : BiomePatch.decode(page, data, biome);
            changes.forEach((pos, image) -> plan.raster.add(palette.computeIfAbsent(image, FixedPart::new), pos));
        }

        public BuildPlan finish() {
            if (!plan.raster.hasNext()) {
                throw new IllegalArgumentException("No changes in the Axiom workspace");
            }
            return plan;
        }
    }

    private Structures.ImportAccess importAccess = Structures.ImportAccess.NONE;
    private boolean writesImportedData;

    public Structures.ImportAccess importAccess() {
        return importAccess == Structures.ImportAccess.CONTENTS && !writesImportedData
                ? Structures.ImportAccess.BLOCKS
                : importAccess;
    }

    static BuildPlan imported(Map<BlockPos, BlockImage> blocks, JsonObject args) {
        var plan = stamp(blocks, args);
        plan.importAccess = Structures.ImportAccess.of(args);
        return plan;
    }

    private static BuildPlan stamp(Map<BlockPos, BlockImage> blocks, JsonObject args) {
        var plan = stamping(args, false, null, false);
        if (!plan.selectors.pending.isEmpty()) {
            // Apply masks before expanding even a one-cell clipboard. The selector itself can span many pages.
            var input = new Import();
            input.append(blocks);
            plan.raster = input.raster;
        } else {
            blocks.forEach((pos, image) -> plan.put(pos, new FixedPart(image)));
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
                var part = palette.computeIfAbsent(image, key -> {
                    if (key.data() != null && (dataBytes += key.data().sizeInBytes()) > 16L * 1024 * 1024) {
                        throw new IllegalArgumentException("Imported block entity data exceeds available memory");
                    }
                    return new FixedPart(key);
                });
                raster.add(part, at);
            });
        }

        BuildPlan finish(JsonObject args) {
            var plan = stamping(args, false, null, false);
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

    static BuildPlan stamping(JsonObject args, boolean placed, Stamp.Footprint footprint, boolean grounded) {
        var task = new Rasterizer();
        var plan = task.plan;
        plan.constraints(args, task.pending::add);
        plan.selectors = task;
        plan.checkStampTargets = placed;
        plan.stampFootprint = footprint;
        plan.groundedStamp = grounded;
        return plan;
    }

    void stampPages(Stamp.Tiles tiles) {
        stampTiles = tiles;
    }

    void putStamp(BlockPos pos, BlockImage image, NativeBatch.Support anchor, Stamp.Source source) {
        stateOnlyStamp = true;
        pos = pos.immutable();
        putTarget(pos, new FixedPart(image));
        if (anchor != null && !protectedCell(pos)) {
            stampAnchors.put(pos, anchor);
        }
        if (source != null) {
            stampSources.put(pos, source);
        } else {
            stampSources.remove(pos);
        }
    }

    boolean protectedCell(BlockPos pos) {
        return protectedAreas.contains(pos);
    }

    void finishStamp() {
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
            put(pos, new MaterialPart((cell, before) -> material.on(before), state -> true, null));
            var support = changes.supports.get(pos);
            if (support != null && targets.containsKey(pos)) {
                supports.put(pos, support);
            }
        });
    }

    public JsonObject feedback() {
        return feedback;
    }

    public boolean paintsBiome() {
        return feedback.has("biome");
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
            var points = args.get("depends");
            if (!points.isJsonArray()) {
                throw new IllegalArgumentException("depends requires an array of points");
            }
            for (var value : points.getAsJsonArray()) {
                references.add(Values.point(value, "depends"));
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
        if (tile != null && !tile.contains(pos) || selected != null && !selected.contains(pos)) {
            if (groupedWorkspace) {
                throw splitProtection();
            }
            return;
        }

        putTarget(pos, part);
    }

    private void putTarget(BlockPos pos, Part part) {
        if (inside != null && !inside.contains(pos)) {
            throw new IllegalArgumentException("Geometry exceeds the explicit boundary at " + pos.toShortString());
        }
        if (targets.put(pos.immutable(), part) == null) {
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

        if (tile != null) {
            feedback.add("tile", Values.box(tile));
            feedback.addProperty("targets", targets.size());
        }
    }

    public boolean allowsNeighbor(ServerLevel level, BlockPos pos, BlockState state) {
        return allowsNeighborPosition(pos) && batchMask.test(state) && !protectsMaterial(level, state);
    }

    private boolean allowsNeighborPosition(BlockPos pos) {
        return (inside == null || inside.contains(pos)) && (tile == null || tile.contains(pos))
                && (selected == null || selected.contains(pos)) && !references.contains(pos)
                && !groundSupports.contains(pos) && !protectedAreas.contains(pos);
    }

    public boolean protectsMaterial(ServerLevel level, BlockState state) {
        return BuildMaterials.protects(materialGuards(level), state, state);
    }

    private List<Predicate<BlockState>> materialGuards(ServerLevel level) {
        if (materialGuards == null) {
            materialGuards = protectedMaterials.stream().map(name -> BuildMaterials.match(level, name)).toList();
        }
        return materialGuards;
    }

    public Set<BlockPos> proposedPositions(Draft draft) {
        var positions = new HashSet<BlockPos>(withdrawals);
        for (var edit : draft.edits()) {
            positions.add(edit.pos());
        }
        return positions;
    }

    public BlockBox bounds() {
        return bounds;
    }

    public Set<BlockPos> targets() {
        return targets.keySet();
    }

    public CompletableFuture<WorldSurvey> survey(ServerPlayer player) {
        return survey(player, () -> false, Map.of());
    }

    public CompletableFuture<WorldSurvey> survey(ServerPlayer player, BooleanSupplier cancelled,
            Map<String, BlockBox> projectProtections) {
        var mask = SelectionAccess.current(player);
        var excluded = spatialExclusions(projectProtections, null, mask);
        Collection<BlockPos> cells = excluded.isEmpty()
                ? targets.keySet()
                : targets.keySet().stream().filter(pos -> !excluded.containsKey(pos)).toList();
        var area = !excluded.isEmpty() && !cells.isEmpty() ? boundsOf(cells) : bounds;
        if (checkStampTargets || cells.isEmpty()) {
            return WorldSurvey.readForBuild(player, area, cancelled, cells);
        }

        var fringe = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos>();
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

        return WorldSurvey.readWindow(player, area, cancelled, raster == null ? null : raster::upcoming,
                cells, fringe.values());
    }

    private static void addMargin(it.unimi.dsi.fastutil.longs.Long2ObjectMap<BlockPos> fringe,
            SelectionAccess mask, ServerPlayer player, BlockPos pos) {
        long key = ChunkPos.asLong(pos);
        if (!fringe.containsKey(key) && !mask.hiddenCell(pos) && WorkOrigin.level(player).isInWorldBounds(pos)
                && WorkOrigin.level(player).getWorldBorder().isWithinBounds(pos)) {
            fringe.put(key, pos);
        }
    }

    private Map<BlockPos, String> spatialExclusions(Map<String, BlockBox> protections, Set<String> matched,
            SelectionAccess access) {
        if (protectedAreas.isEmpty() && protections.isEmpty() && !paintsBiome()) {
            return Map.of();
        }

        var excluded = new LinkedHashMap<BlockPos, String>();
        for (var pos : targets.keySet()) {
            if (protectedCell(pos)) {
                excluded.put(pos, "protected");
                continue;
            }
            for (var protection : protections.entrySet()) {
                if (protection.getValue().contains(pos)) {
                    excluded.put(pos, "project protection");
                    if (matched != null && !matched.contains(protection.getKey()) && access.hidden().stream()
                            .noneMatch(box -> box.aabb().intersects(protection.getValue().aabb()))) {
                        matched.add(protection.getKey());
                    }
                }
            }
        }
        if (paintsBiome()) {
            var coverage = new HashMap<BlockPos, Integer>();
            for (var pos : targets.keySet()) {
                if (!excluded.containsKey(pos)) {
                    coverage.merge(BiomePatch.origin(pos), 1, Integer::sum);
                }
            }
            for (var pos : targets.keySet()) {
                if (coverage.getOrDefault(BiomePatch.origin(pos), 0) != 64) {
                    excluded.putIfAbsent(pos, "incomplete biome cell");
                }
            }
        }
        return excluded;
    }

    private BlockImage targetImage(ServerPlayer player, LevelChunk chunk, BlockPos pos, BlockState state,
            boolean compareData) {
        if (!NativeBatch.mayEdit(player, pos)) {
            throw new IllegalArgumentException("Server disallows editing " + pos.toShortString());
        }
        if (compareData && state.hasBlockEntity() && BlockImage.liveEntity(chunk, pos, state) != null) {
            NbtTools.requireRead(player);
            readLiveNbt = true;
        }

        var before = BlockImage.read(chunk, pos);
        before.requireValidEntity(pos);
        if (checkSource != null) {
            checkSource.accept(pos, before);
        }
        return before;
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view) {
        return prepare(player, view, Map.of());
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view, Map<String, BlockBox> projectProtections) {
        if (!paged()) {
            protectedRecords.clear();
        }
        var draft = preparePage(player, view, projectProtections, pos -> false);
        checkDependencies(draft);
        var inputs = pageReferences(draft);
        var level = WorkOrigin.level(player);
        var checked = new LongOpenHashSet();
        for (var pos : inputs.points()) {
            observePageReference(level, loadedReference(player, view, pos), inputs, pos, checked);
        }
        if (!references.isEmpty() && hasWrites(draft)) {
            checked.clear();
            for (var pos : references) {
                draft.dependencies().put(pos, readReference(level, loadedReference(player, view, pos), pos, checked));
            }
        }
        return draft;
    }

    private static WorldSurvey loadedReference(ServerPlayer player, WorldSurvey view, BlockPos pos) {
        return view.chunk(pos) != null ? view : WorldSurvey.read(player, BlockBox.of(pos), false).join();
    }

    public Draft preparePage(ServerPlayer player, WorldSurvey view, Map<String, BlockBox> projectProtections,
            Predicate<BlockPos> authorizedCompanion) {
        WorldSurvey.requireRead(player);
        feedback.remove("alreadyMatched");
        withdrawals.clear();
        if (companions != null) {
            companions.clear();
        }
        var level = WorkOrigin.level(player);
        if (paintsBiome() && !level.registryAccess()
                .registryOrThrow(Registries.BIOME)
                .containsKey(ResourceLocation.parse(feedback.get("biome").getAsString()))) {
            throw new IllegalArgumentException("Unknown biome");
        }

        var keep = materialGuards(level);
        var checkedChunks = new LongOpenHashSet();
        var edits = new ArrayList<NativeBatch.Edit>();
        var excluded = new LinkedHashMap<BlockPos, String>();
        var access = SelectionAccess.current(player);
        initialExcluded.forEach((pos, reason) -> {
            if (!access.hiddenCell(pos)) {
                excluded.put(pos, reason);
            }
        });
        boolean stateOnly = stateOnlyStamp || stateOnlyWorkspace || terrain != null;
        var spatial = spatialExclusions(projectProtections, protectedRecords, access);
        boolean biome = paintsBiome();
        if (groupedWorkspace && !spatial.isEmpty()) {
            throw splitProtection();
        }
        if (biome && !keep.isEmpty()) {
            excludeProtectedBiomes(level, view, spatial, checkedChunks, keep);
        }
        for (var entry : targets.entrySet()) {
            var pos = entry.getKey();
            var part = entry.getValue();
            var spatialReason = spatial.get(pos);
            if (spatialReason != null) {
                if (!access.hiddenCell(pos)) {
                    excluded.put(pos, spatialReason);
                }
                continue;
            }

            var chunk = currentChunk(level, view, pos, checkedChunks);
            var state = chunk.getBlockState(pos);
            var visible = view.state(pos);
            if (!biome && BuildMaterials.protects(keep, state, visible)) {
                if (groupedWorkspace) {
                    throw splitProtection();
                }
                excluded.put(pos, "protected material");
                continue;
            }
            if (!batchMask.test(visible) || !part.allows(visible)) {
                if (groupedWorkspace) {
                    throw new IllegalArgumentException(
                            "The destination filter would split a grouped Axiom edit. No changes staged.");
                }
                excluded.put(pos, "filtered by only");
                continue;
            }

            var target = part.resolve(pos, visible);
            var patch = part.patch();
            var prior = view.planned(pos);
            var support = checkStampTargets ? stampAnchors.get(pos) : supports.get(pos);
            var properties = pins.get(pos);
            boolean paints = target.biome() != null;
            if (paints && (prior == null || !prior.changesBiome())
                    && chunk.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2)
                            .unwrapKey().orElse(null) == target.biome()) {
                continue;
            }
            if (!paints && patch == null && target.data() == null && target.state() == state
                    && !BlockLinks.linked(state) && properties == null && checkSource == null
                    && (prior == null || !prior.changesBiome() && prior.target().data() == null)) {
                if (state.hasBlockEntity() || chunk.getBlockEntities().containsKey(pos)
                        || chunk.getBlockEntityNbt(pos) != null) {
                    BlockImage.liveEntity(chunk, pos, state);
                }
                if (prior != null) {
                    withdrawals.add(pos);
                }
                continue;
            }
            if (groundedStamp && target.state() != state && unsafeGroundedTarget(view, pos, state)) {
                excluded.put(pos, "placement would replace a sensitive block");
                continue;
            }
            boolean sameBlock = prior != null && target.state().getBlock() == prior.target().state().getBlock();
            boolean stagedData = prior != null && !prior.onlyBiome() && prior.target().data() != null;
            boolean carry = !stateOnly && sameBlock && stagedData && !paints && patch == null && target.data() == null
                    && (prior.target().state() == target.state()
                            || BlockImage.createEntity(pos, target.state()) != null);
            boolean inheritedData = stagedData && (paints || carry || patch != null && sameBlock);
            boolean importedData = importAccess == Structures.ImportAccess.CONTENTS && target.data() != null;
            if (importedData) {
                importAccess.require(player);
            }

            boolean compareData = patch != null && state.getBlock() == target.state().getBlock()
                    || target.data() != null && state == target.state() || inheritedData;
            var before = targetImage(player, chunk, pos, state, compareData);
            if (paints) {
                if (before.biome() == null) {
                    throw new IllegalArgumentException("No biome at this position");
                }

                var block = prior == null
                        ? BlockImage.of(before.state())
                        : prior.onlyBiome() ? BlockImage.of(prior.target().state()) : prior.target();
                target = block.withBiome(target.biome());
            } else {
                if (prior != null && prior.changesBiome()) {
                    target = target.withBiome(prior.target().biome());
                }
                if (patch != null) {
                    var next = nbtBatch().apply(pos, target.state(), inheritedData ? prior.target() : before, patch);
                    target = target.biome() == null ? next : next.withBiome(target.biome());
                } else if (carry) {
                    target = new BlockImage(target.state(), prior.target().data(), target.biome());
                }
            }

            boolean layeredBlock = prior != null && (paints || carry || patch != null && sameBlock);
            boolean layered = layeredBlock || prior != null && prior.changesBiome();
            if (support == null && layeredBlock) {
                support = prior.support();
            }
            if (properties == null && layeredBlock && target.state() == prior.target().state()) {
                properties = prior.pinned();
            }
            boolean unchanged = target.matches(layered ? prior.before().image() : before);
            if (unchanged && !BlockLinks.linked(target.state()) && properties == null) {
                if (prior != null) {
                    withdrawals.add(pos);
                }
                continue;
            }

            // Keep the original observation when layering over a preview.
            var observed = layered ? prior.before() : new ObservedBlock(before, BlockRevisions.at(chunk, pos));
            var edit = new NativeBatch.Edit(pos, observed, target, unchanged && properties == null ? null : support,
                    properties);
            boolean writesBlock = !unchanged && !edit.onlyBiome();
            if (writesBlock && !safeStateOnlyTarget(before, checkStampTargets, stateOnly)) {
                throw new IllegalArgumentException("Placement would replace a sensitive block at "
                        + pos.toShortString());
            }
            if (writesBlock && target.data() != null) {
                if (inheritedData && (!prior.before().image().sameBlock(before)
                        || !BlockRevisions.unchanged(chunk, pos, prior.before().revision(),
                                ObservedBlock.Fields.BLOCK))) {
                    throw new IllegalStateException("Projected block entity source changed at " + pos.toShortString());
                }

                boolean trialSource = inheritedData && view.plannedNbt(pos);
                if (inheritedData && prior.target().sameBlock(target)) {
                    if (trialSource) {
                        nbtBatch().inheritTrial(pos, target);
                    } else {
                        nbtBatch().inheritVerified(pos, target);
                    }
                } else if (patch != null || fromScratch() || trialSource) {
                    nbtBatch().track(pos, target);
                } else {
                    verifyImport(player, pos, target);
                    nbtBatch().inheritVerified(pos, target);
                }
                writesImportedData |= importedData;
                if (compareData && before.data() != null) {
                    recordNbtRead(pos);
                }
                if (inheritedData) {
                    inheritedDataTargets.add(pos);
                }

                if (target.state().getBlock() instanceof ChestBlock && observed.image().state() == target.state()
                        && !Objects.equals(observed.image().data(), target.data())) {
                    observeCompanion(player, view, edit, checkedChunks, projectProtections, authorizedCompanion);
                }
            }

            if (layered && !target.matches(observed.image())) {
                inheritedTargets.add(pos);
            }
            edits.add(edit);
            if (edit.support() != null) {
                groundSupports.add(edit.support().pos());
            }
        }

        if (stampFootprint != null) {
            var columns = new LinkedHashMap<BlockPos, Integer>();
            // Include unchanged blocks that already match the structure.
            for (var entry : targets.entrySet()) {
                var pos = entry.getKey();
                if (!spatial.containsKey(pos) && !excluded.containsKey(pos)
                        && !((FixedPart) entry.getValue()).image().state().isAir()) {
                    columns.merge(new BlockPos(pos.getX(), 0, pos.getZ()), pos.getY(), Math::min);
                }
            }

            stampFootprint.include(view, columns, stampTiles == null || stampTiles.lastInColumn());
            if (stampTiles == null) {
                stampFootprint.advance(feedback);
            }
        }
        reportProjectProtections(protectedRecords, projectProtections);
        if (!targets.isEmpty() && edits.isEmpty() && excluded.isEmpty() && spatial.isEmpty()) {
            feedback.addProperty("alreadyMatched", "规划时所有目标均已是指定状态。");
        }
        // Keep only the material tests, never the plan's entire target map.
        boolean checkShape = checkStampTargets;
        return new Draft(edits, new HashMap<>(), excluded,
                (pos, image) -> !safeStateOnlyTarget(image, checkShape, stateOnly)
                        || BuildMaterials.protects(keep, image.state(), image.state()),
                spatialProtection(projectProtections));
    }

    private static IllegalArgumentException splitProtection() {
        return new IllegalArgumentException("Protection would split a grouped Axiom edit. No changes staged.");
    }

    Predicate<BlockPos> spatialProtection(Map<String, BlockBox> projectProtections) {
        // Keep the approved geometry, not its (possibly redacted) intersection with this page's targets.
        var selection = protectedAreas;
        if (selection.isEmpty() && projectProtections.isEmpty()) {
            return pos -> false;
        }
        var regions = List.copyOf(projectProtections.values());
        return pos -> {
            if (selection.contains(pos)) {
                return true;
            }
            for (var box : regions) {
                if (box.contains(pos)) {
                    return true;
                }
            }
            return false;
        };
    }

    private void excludeProtectedBiomes(ServerLevel level, WorldSurvey view, Map<BlockPos, String> excluded,
            LongSet checkedChunks, List<Predicate<BlockState>> guards) {
        var rejected = new HashSet<BlockPos>();
        for (var pos : targets.keySet()) {
            if (!excluded.containsKey(pos)) {
                var origin = BiomePatch.origin(pos);
                if (!rejected.contains(origin)) {
                    var chunk = currentChunk(level, view, pos, checkedChunks);
                    if (BuildMaterials.protects(guards, chunk.getBlockState(pos), view.state(pos))) {
                        rejected.add(origin);
                    }
                }
            }
        }
        for (var pos : targets.keySet()) {
            if (rejected.contains(BiomePatch.origin(pos))) {
                excluded.put(pos, "biome cell contains protected material");
            }
        }
    }

    private static boolean unsafeGroundedTarget(WorldSurvey view, BlockPos pos, BlockState state) {
        if (!Stamp.safeShape(state)) {
            return true;
        }

        try {
            return Stamp.hasEntity(view, pos, state);
        } catch (BlockImage.EntityUnavailable unavailable) {
            return true;
        }
    }

    public void checkDependencies(Draft draft) {
        if (draft.edits() instanceof EditPages pages) {
            for (var pos : references) {
                if (writes(pages.find(pos))) {
                    throw writtenReference(pos);
                }
            }
            for (var pos : pages.supports()) {
                if (writes(pages.find(pos))) {
                    throw supportOverlap(pos);
                }
            }
            return;
        }
        Set<BlockPos> actualSupports = null;
        for (var edit : draft.edits()) {
            if (edit.support() != null) {
                if (actualSupports == null) {
                    actualSupports = new HashSet<>();
                }
                actualSupports.add(edit.support().pos());
            }
        }
        if (references.isEmpty() && actualSupports == null) {
            return;
        }
        for (var edit : draft.edits()) {
            if (writes(edit)) {
                if (references.contains(edit.pos())) {
                    throw writtenReference(edit.pos());
                }
                if (actualSupports != null && actualSupports.contains(edit.pos())) {
                    throw supportOverlap(edit.pos());
                }
            }
        }
    }

    private static boolean writes(NativeBatch.Edit edit) {
        return edit != null && !edit.target().matches(edit.before().image());
    }

    private static boolean hasWrites(Draft draft) {
        return draft.edits().stream().anyMatch(BuildPlan::writes);
    }

    private static IllegalArgumentException writtenReference(BlockPos pos) {
        return new IllegalArgumentException("A connection point cannot also be written: " + pos.toShortString());
    }

    private static IllegalArgumentException supportOverlap(BlockPos pos) {
        return new IllegalArgumentException("Placement overlaps ground support at " + pos.toShortString());
    }

    private record PageReferences(Set<BlockPos> points, Map<BlockPos, NativeBatch.Support> supports,
            Map<BlockPos, Stamp.Source> sources) {
        private static final PageReferences EMPTY = new PageReferences(Set.of(), Map.of(), Map.of());
    }

    private PageReferences pageReferences(Draft draft) {
        if (draft.edits().isEmpty() || groundSupports.isEmpty() && stampSources.isEmpty()) {
            return PageReferences.EMPTY;
        }

        var points = new LinkedHashSet<BlockPos>();
        var expected = new HashMap<BlockPos, NativeBatch.Support>();
        var sources = new HashMap<BlockPos, Stamp.Source>();
        for (var edit : draft.edits()) {
            var support = edit.support();
            if (support != null) {
                points.add(support.pos());
                var prior = expected.putIfAbsent(support.pos(), support);
                if (prior != null && !prior.equals(support)) {
                    throw new IllegalStateException("Inconsistent support at " + support.pos().toShortString());
                }
            }
            var source = stampSources.get(edit.pos());
            if (source != null && !edit.onlyBiome() && writes(edit)) {
                points.add(source.pos());
                sources.put(source.pos(), source);
            }
        }
        return new PageReferences(points, expected, sources);
    }

    public CompletableFuture<Boolean> surveyReferences(ServerPlayer player, BooleanSupplier cancelled, Draft draft,
            BiFunction<WorldSurvey, Collection<BlockPos>, Set<BlockPos>> watch) {
        var inputs = pageReferences(draft);
        var level = WorkOrigin.level(player);
        return surveyReferences(player, cancelled, inputs.points(), watch, (view, window) -> {
            var checked = new LongOpenHashSet();
            for (var pos : window) {
                observePageReference(level, view, inputs, pos, checked);
            }
        });
    }

    public CompletableFuture<Boolean> surveyDependencies(ServerPlayer player, BooleanSupplier cancelled, Draft draft,
            BiFunction<WorldSurvey, Collection<BlockPos>, Set<BlockPos>> watch) {
        if (references.isEmpty() || !hasWrites(draft)) {
            return CompletableFuture.completedFuture(true);
        }

        var level = WorkOrigin.level(player);
        return surveyReferences(player, cancelled, references, watch, (view, window) -> {
            var checked = new LongOpenHashSet();
            for (var pos : window) {
                draft.dependencies().put(pos, readReference(level, view, pos, checked));
            }
        });
    }

    private static CompletableFuture<Boolean> surveyReferences(ServerPlayer player, BooleanSupplier cancelled,
            Set<BlockPos> points, BiFunction<WorldSurvey, Collection<BlockPos>, Set<BlockPos>> watch,
            BiConsumer<WorldSurvey, List<BlockPos>> observe) {
        if (points.isEmpty()) {
            return CompletableFuture.completedFuture(true);
        }

        var completion = CompletableFuture.completedFuture(true);
        var columns = new LongOpenHashSet();
        var window = new ArrayList<BlockPos>();
        for (var pos : points) {
            long column = ChunkPos.asLong(pos);
            if (window.size() == REFERENCE_WINDOW_POINTS
                    || columns.size() == REFERENCE_WINDOW_CHUNKS && !columns.contains(column)) {
                completion = referenceWindow(completion, player, cancelled, window, watch, observe);
                columns.clear();
                window = new ArrayList<>();
            }
            columns.add(column);
            window.add(pos);
        }
        return referenceWindow(completion, player, cancelled, window, watch, observe);
    }

    private static CompletableFuture<Boolean> referenceWindow(CompletableFuture<Boolean> prior,
            ServerPlayer player, BooleanSupplier cancelled, List<BlockPos> window,
            BiFunction<WorldSurvey, Collection<BlockPos>, Set<BlockPos>> watch,
            BiConsumer<WorldSurvey, List<BlockPos>> observe) {
        return prior.thenCompose(ok -> {
            if (!ok) {
                return CompletableFuture.completedFuture(false);
            }
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Stopped before checking references");
            }
            return WorldSurvey.readForBuild(player, boundsOf(window), cancelled, window).thenApply(view -> {
                if (!watch.apply(view, window).isEmpty()) {
                    return false;
                }
                observe.accept(view, window);
                return true;
            });
        });
    }

    private static BlockBox boundsOf(Collection<BlockPos> points) {
        var positions = points.iterator();
        var area = BlockBox.of(positions.next());
        while (positions.hasNext()) {
            area = area.include(positions.next());
        }
        return area;
    }

    private static void observePageReference(ServerLevel level, WorldSurvey view, PageReferences inputs, BlockPos pos,
            LongSet checked) {
        var expected = inputs.supports().get(pos);
        if (expected != null && !expected.observed().equals(readReference(level, view, pos, checked))) {
            throw new IllegalStateException("Support changed at " + pos.toShortString() + ". Survey it again.");
        }
        var source = inputs.sources().get(pos);
        if (source != null) {
            if (expected == null) {
                currentChunk(level, view, pos, checked);
            }
            Stamp.checkSource(view, source);
        }
    }

    private static ObservedBlock readReference(ServerLevel level, WorldSurvey view, BlockPos pos, LongSet checked) {
        var actual = ObservedBlock.read(currentChunk(level, view, pos, checked), pos);
        actual.image().requireValidEntity(pos);
        return actual;
    }

    private static boolean safeStateOnlyTarget(BlockImage image, boolean placed, boolean stateOnly) {
        return placed ? Stamp.safeTarget(image) : !stateOnly || Stamp.safeEntityTarget(image);
    }

    private void verifyImport(ServerPlayer player, BlockPos pos, BlockImage target) {
        if (verifiedImports == null) {
            verifiedImports = new HashSet<>();
        }
        var block = target.biome() == null ? target : new BlockImage(target.state(), target.data());
        if (verifiedImports.add(block)) {
            NativeBatch.verifyTargetData(player, pos, block);
        }
    }

    private void observeCompanion(ServerPlayer player, WorldSurvey view, NativeBatch.Edit edit,
            LongSet checkedChunks, Map<String, BlockBox> projectProtections, Predicate<BlockPos> authorized) {
        var state = edit.target().state();
        var pos = BlockLinks.partner(edit.pos(), state);
        if (pos == null) {
            return;
        }
        var level = WorkOrigin.level(player);
        if (!allowsNeighborPosition(pos) || !authorized.test(pos) || !NativeBatch.mayEdit(player, pos)
                || projectProtections.values().stream().anyMatch(area -> area.contains(pos))) {
            throw new IllegalStateException("The linked container needs both halves in the authorized area");
        }
        var chunk = currentChunk(level, view, pos, checkedChunks);
        var otherState = chunk.getBlockState(pos);
        var projected = view.planned(pos);
        if (!BlockLinks.paired(edit.pos(), state, pos, otherState) || !allowsNeighbor(level, pos, otherState)
                || projected != null && !BlockLinks.paired(edit.pos(), state, pos, projected.target().state())) {
            throw new IllegalStateException("The linked container changed or its other half is unavailable");
        }
        NbtTools.requireRead(player);
        readLiveNbt = true;
        var before = ObservedBlock.read(chunk, pos);
        before.image().requireValidEntity(pos);
        if (before.image().data() == null || projected != null && !before.equals(projected.before())) {
            throw new IllegalStateException("The linked container changed or its other half is unavailable");
        }
        if (companions == null) {
            companions = new HashMap<>();
        }
        companions.put(pos, new Companion(new NativeBatch.Edit(pos, before, before.image()), chunk, projected != null));
        recordNbtRead(edit.pos());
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
