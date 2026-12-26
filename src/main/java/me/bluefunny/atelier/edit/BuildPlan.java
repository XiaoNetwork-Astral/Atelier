package me.bluefunny.atelier.edit;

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

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.geometry.NativeBrush;
import me.bluefunny.atelier.geometry.ShapeMask;
import me.bluefunny.atelier.geometry.Shapes;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Resolves overlapping parts in one draft before a single block is written. */
public final class BuildPlan {
    public static final int MAX_BLOCKS = 32_768;

    public static final int MAX_TARGETS = 4 * MAX_BLOCKS;
    private static final int PROTECTION_SAMPLE = 4;

    private NbtBatch nbt;
    private boolean inheritsNbt;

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
    private final List<BlockPos> workspaceChunks = new ArrayList<>();
    private BlockBox workspace;
    private String workspaceRevision;
    private final List<BlockPos> references = new ArrayList<>();
    private final BuildSelection protectedAreas = new BuildSelection();
    private final List<String> protectedMaterials = new ArrayList<>();
    private final Map<BlockPos, String> initialExcluded = new LinkedHashMap<>();
    private final JsonObject feedback = new JsonObject();
    private BuildSelection selected;
    private BlockBox tile;
    private BlockBox bounds;
    private BlockBox inside;
    private int emitted;
    private ShapePages<Part> raster;
    private int proposed;
    private final Set<String> protectedRecords = new LinkedHashSet<>();
    private boolean checkStampTargets;
    private Stamp.Footprint stampFootprint;

    /** A requested cadence is an upper bound. Without one the server schedules by load. */
    public static int pace(JsonObject args) {
        return args.has("pace") || args.has("interval") ? Values.integer(args, "pace", 32, 1, 2048) : 4096;
    }

    public static BuildPlan parse(ServerLevel level, JsonObject args) {
        return parse(level, args, false);
    }

    public static BuildPlan request(ServerLevel level, JsonObject args) {
        return parse(level, args, true);
    }

    private static BuildPlan parse(ServerLevel level, JsonObject args, boolean stream) {
        var plan = new BuildPlan();
        if (stream) {
            plan.raster = new ShapePages<>();
        }

        plan.constraints(args);
        var parts = args.getAsJsonArray("parts");
        if (parts == null || parts.isEmpty() || parts.size() > 128) {
            throw new IllegalArgumentException("Provide between 1 and 128 parts");
        }

        int pace = pace(args);
        boolean fastBoxBatches = pace > 32 && Values.integer(args, "interval", 0, 0, 200) == 0;
        var batchMask = BuildMaterials.only(level, args.get("only"));
        int index = 0;
        for (var item : parts) {
            var part = item.getAsJsonObject();
            var materials = BuildMaterials.read(level, part, args.getAsJsonObject("placementRules"), plan.pins);
            var mask = part.has("only") ? batchMask.and(BuildMaterials.only(level, part.get("only"))) : batchMask;
            var target = new Part(materials, (pos, state) -> mask.test(state), plan.patch(part));
            if (stream && Values.text(part, "shape", part.has("width") ? "line" : "box").equals("box")) {
                var from = Values.point(part, "from");
                var to = part.has("to") ? Values.point(part, "to") : from;
                int shell = Values.integer(part, "shell", 0, 0, 128);
                Values.integer(part, "height", 1, 1, 512);
                Values.integer(part, "width", 1, 1, 256);

                for (var box : Shapes.boxRegions(from, to, shell, plan.tile)) {
                    plan.raster.add(target, box);
                }
            } else {
                plan.emit(part, index, fastBoxBatches, pos -> {
                    if (!stream) {
                        plan.put(pos, target);
                    } else if (plan.tile == null || plan.tile.contains(pos)) {
                        plan.raster.add(target, pos);
                    }
                });
            }

            index++;
        }
        if (stream) {
            if (plan.raster.large()) {
                return plan;
            }

            while (plan.raster.hasNext()) {
                plan.raster.next(plan::put);
            }
            plan.raster = null;
        }

        plan.checkTargets();
        return plan;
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
        return raster != null;
    }

    /** Only the current section owns expanded geometry and per-position material rules. */
    public boolean nextPage() {
        targets.clear();
        pins.clear();
        emitted = 0;
        bounds = null;
        references.forEach(this::include);
        if (!raster.hasNext()) {
            if (proposed == 0) {
                checkTargets();
            }

            if (tile != null) {
                feedback.addProperty("targets", proposed);
            }
            return false;
        }

        raster.next(this::put);
        if (!targets.isEmpty()) {
            checkTargets();
            proposed = Math.addExact(proposed, targets.size());
        }

        return true;
    }

    public static BuildPlan workspace(JsonObject args, String data, String revision) {
        var area = Values.box(args);
        var biome = switch (Values.required(args, "op")) {
            case "biome_painter", "set_biome" -> BiomePatch.key(args);
            default -> null;
        };
        var plan = stamp(biome == null
                ? AxiomCanvas.decode(area, data)
                : BiomePatch.decode(area, data, biome), args);
        if (biome != null) {
            plan.feedback.addProperty("biome", biome.location().toString());
        }

        plan.workspace = area;
        plan.workspaceRevision = revision;
        for (int x = area.min().getX() >> 4; x <= area.max().getX() >> 4; x++) {
            for (int z = area.min().getZ() >> 4; z <= area.max().getZ() >> 4; z++) {
                plan.workspaceChunks.add(new BlockPos(Math.max(area.min().getX(), x << 4), area.min().getY(),
                        Math.max(area.min().getZ(), z << 4)));
            }
        }

        return plan;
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
        blocks.forEach((pos, image) -> plan.put(pos, new Part(image)));
        plan.checkTargets();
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
            if (raster.large()) {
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
        var plan = new BuildPlan();
        plan.constraints(args);
        plan.checkStampTargets = placed;
        plan.stampFootprint = footprint;
        return plan;
    }

    void putStamp(BlockPos pos, BlockImage image, NativeBatch.Support anchor) {
        putTarget(pos, new Part(image));
        if (targets.size() > MAX_BLOCKS) {
            throw new IllegalArgumentException("Split this action into smaller regions");
        }
        if (anchor != null && !protectedAreas.contains(pos)) {
            stampAnchors.put(pos, anchor);
        }
    }

    void finishStamp() {
        stampAnchors.values().forEach(support -> include(support.pos()));
        checkTargets();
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

                selected.add(selector.getAsJsonObject());
            }
        }
        if (args.has("protect")) {
            for (var area : selectors(args, "protect")) {
                if (area.isJsonPrimitive() && area.getAsJsonPrimitive().isString()) {
                    protectedMaterials.add(area.getAsString());
                } else if (area.isJsonObject()) {
                    protectedAreas.add(area.getAsJsonObject());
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
        return (inside == null || inside.contains(pos)) && !protectedAreas.contains(pos) &&
                protectedMaterials.stream().noneMatch(name -> BuildMaterials.match(level, name).test(state));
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
        Collection<BlockPos> cells = checkStampTargets
                ? targets.keySet().stream().filter(pos -> !protectedAreas.contains(pos)).toList()
                : targets.keySet();
        var anchors = stampAnchors.values().stream().map(NativeBatch.Support::pos).distinct().toList();
        if (checkStampTargets || cells.isEmpty()) {
            return WorldSurvey.readForBuild(player, bounds, cancelled, cells, references, anchors);
        }

        var fringe = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos>();
        var mask = SelectionAccess.current(player);
        // A connection on a boundary can also depend on the cell behind that neighbor.
        for (var pos : cells) {
            if ((pos.getX() & 15) <= 1) {
                addMargin(fringe, mask, player, pos.west(2));
            }
            if ((pos.getX() & 15) >= 14) {
                addMargin(fringe, mask, player, pos.east(2));
            }

            if ((pos.getZ() & 15) <= 1) {
                addMargin(fringe, mask, player, pos.north(2));
            }
            if ((pos.getZ() & 15) >= 14) {
                addMargin(fringe, mask, player, pos.south(2));
            }
        }

        return WorldSurvey.readWindow(player, bounds, cancelled, raster == null ? null : raster::upcoming,
                cells, references, anchors, fringe.values(), workspaceChunks);
    }

    private static void addMargin(it.unimi.dsi.fastutil.longs.Long2ObjectMap<BlockPos> fringe,
            SelectionAccess mask, ServerPlayer player, BlockPos pos) {
        long key = ChunkPos.asLong(pos);
        if (!fringe.containsKey(key) && !mask.hiddenCell(pos) && player.serverLevel().isInWorldBounds(pos)
                && player.serverLevel().getWorldBorder().isWithinBounds(pos)) {
            fringe.put(key, pos);
        }
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view) {
        return prepare(player, view, Map.of());
    }

    public Draft prepare(ServerPlayer player, WorldSurvey view, Map<String, BlockBox> projectProtections) {
        if (workspace != null
                && !workspaceRevision.equals(AxiomCanvas.revision(workspace, view))) {
            throw new IllegalStateException("Axiom workspace changed during calculation. Re-read and retry.");
        }

        feedback.remove("alreadyMatched");
        var level = player.serverLevel();
        if (feedback.has("biome") && !level.registryAccess()
                .registryOrThrow(Registries.BIOME)
                .containsKey(ResourceLocation.parse(feedback.get("biome").getAsString()))) {
            throw new IllegalArgumentException("Unknown biome");
        }

        var keep = protectedMaterials.stream().map(name -> BuildMaterials.match(level, name)).toList();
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
                    && BlockLinks.partner(pos, target.state()) == null && !pins.containsKey(pos)) {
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

            var support = checkStampTargets ? stampAnchors.get(pos) : supports.get(pos);
            edits.add(new NativeBatch.Edit(pos, new ObservedBlock(before, BlockRevisions.at(chunk, pos)), target,
                    support, pins.get(pos)));
        }
        if (!stampAnchors.isEmpty()) {
            var writes = new LongOpenHashSet();
            edits.forEach(edit -> writes.add(edit.pos().asLong()));
            var anchors = new HashMap<BlockPos, ObservedBlock>();

            for (var edit : edits) {
                var support = edit.support();
                if (support == null) {
                    continue;
                }

                var pos = support.pos();
                if (writes.contains(pos.asLong())) {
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

            feedback.add("footprint", stampFootprint.report(view, columns));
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
