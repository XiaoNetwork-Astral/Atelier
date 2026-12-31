package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.BlockWindows;
import me.bluefunny.atelier.survey.WorldSurvey;

public final class Stamp {
    private Stamp() {
    }

    private static Rotation rotation(int degrees) {
        return switch (degrees) {
            case 0 -> Rotation.NONE;
            case 90 -> Rotation.CLOCKWISE_90;
            case 180 -> Rotation.CLOCKWISE_180;
            case 270 -> Rotation.COUNTERCLOCKWISE_90;
            default -> throw new IllegalArgumentException("rotate must be 0, 90, 180 or 270");
        };
    }

    private static int pathAngle(BlockPos from, BlockPos to) {
        long dx = (long) to.getX() - from.getX();
        long dz = (long) to.getZ() - from.getZ();
        if (dx == 0 && dz == 0) {
            throw new IllegalArgumentException(
                    "Path orientation needs distinct horizontal points at " + from.toShortString());
        }

        return Math.abs(dx) >= Math.abs(dz) ? (dx > 0 ? 270 : 90) : (dz > 0 ? 0 : 180);
    }

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args) {
        return plan(player, args, Map.of());
    }

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> projection) {
        var planner = begin(player, args, projection, null);
        return complete(planner);
    }

    private static CompletableFuture<BuildPlan> complete(Planner planner) {
        while (true) {
            var next = planner.advance(() -> false);
            if (!next.isDone()) {
                return next.thenCompose(more -> more
                        ? complete(planner)
                        : CompletableFuture.completedFuture(planner.finish()));
            }
            if (!next.join()) {
                return CompletableFuture.completedFuture(planner.finish());
            }
        }
    }

    public static Planner begin(ServerPlayer player, JsonObject args, Map<BlockPos, BlockState> projection,
            BiConsumer<LevelChunk, BlockPos> observer) {
        if (args == null || !args.has("source") || !args.get("source").isJsonObject()) {
            throw new IllegalArgumentException("A source region is required");
        }

        JsonObject options = args.deepCopy();
        JsonObject source = options.getAsJsonObject("source");
        if (!source.has("from") || !source.has("to")) {
            throw new IllegalArgumentException("Source requires from and to");
        }

        BlockBox bounds = Values.box(source);
        WorldSurvey.requireRead(player);
        var level = WorkOrigin.level(player);
        if (!WorldSurvey.inBounds(level, bounds.min()) || !WorldSurvey.inBounds(level, bounds.max())) {
            throw new IllegalArgumentException("Source exceeds world border or build height");
        }
        List<BlockPos> origins = new ArrayList<>();
        if (options.has("path")) {
            if (options.has("at") || options.has("count") || options.has("step")) {
                throw new IllegalArgumentException("path cannot be combined with at, count or step");
            }
            if (!options.get("path").isJsonArray()) {
                throw new IllegalArgumentException("path must be an array");
            }

            for (var point : options.getAsJsonArray("path")) {
                origins.add(Values.point(point, "path"));
            }
            if (origins.isEmpty() || origins.size() > 64) {
                throw new IllegalArgumentException("path needs 1 to 64 placement points");
            }
        } else {
            BlockPos at = Values.point(options, "at");
            int count = Values.integer(options, "count", 1, 1, 64);
            BlockPos step = options.has("step") ? Values.point(options, "step") : BlockPos.ZERO;
            if (count > 1 && !options.has("step")) {
                throw new IllegalArgumentException("An array needs a step");
            }

            for (int i = 0; i < count; i++) {
                long x = (long) at.getX() + (long) i * step.getX();
                long y = (long) at.getY() + (long) i * step.getY();
                long z = (long) at.getZ() + (long) i * step.getZ();
                if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || y < Integer.MIN_VALUE || y > Integer.MAX_VALUE
                        || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("Destination coordinates exceed integer limits");
                }

                origins.add(new BlockPos((int) x, (int) y, (int) z));
            }
        }
        JsonObject ground = options.has("ground") ? options.getAsJsonObject("ground") : null;
        int groundMin = ground == null ? 0 : Values.integer(ground, "minY", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
        int groundMax = ground == null ? 0 : Values.integer(ground, "maxY", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (ground != null && (!ground.has("minY") || !ground.has("maxY") || groundMin > groundMax
                || (long) groundMax - groundMin > 255)) {
            throw new IllegalArgumentException("ground requires minY and maxY within a 256-block vertical range");
        }

        int degrees = Values.integer(options, "rotate", 0, 0, 270);
        rotation(degrees);
        String orient = Values.text(options, "orient", "fixed");
        if (!orient.equals("fixed") && !orient.equals("path")) {
            throw new IllegalArgumentException("orient must be fixed or path");
        }
        if (orient.equals("path") && (!options.has("path") || origins.size() < 2 || options.has("rotations"))) {
            throw new IllegalArgumentException(
                    "Path orientation needs at least two path points and no rotations array");
        }

        List<Integer> rotations = new ArrayList<>();
        if (options.has("rotations")) {
            if (!options.has("path") || !options.get("rotations").isJsonArray()
                    || options.getAsJsonArray("rotations").size() != origins.size() || options.has("rotate")) {
                throw new IllegalArgumentException(
                        "rotations needs one absolute angle per path point and cannot be combined with rotate");
            }

            for (var angle : options.getAsJsonArray("rotations")) {
                var wrapper = new JsonObject();
                wrapper.add("angle", angle);
                int value = Values.integer(wrapper, "angle", 0, 0, 270);
                rotation(value);
                rotations.add(value);
            }
        } else {
            for (int i = 0; i < origins.size(); i++) {
                int angle = degrees;
                if (orient.equals("path")) {
                    BlockPos from = origins.get(i == origins.size() - 1 ? i - 1 : i);
                    BlockPos to = origins.get(i == origins.size() - 1 ? i : i + 1);
                    angle = (pathAngle(from, to) + degrees) % 360;
                }

                rotations.add(angle);
            }
        }
        boolean footprint = ground != null && Values.flag(ground, "footprint", false);
        Mirror mirror = switch (Values.text(options, "mirror", "none")) {
            case "none" -> Mirror.NONE;
            case "x" -> Mirror.FRONT_BACK;
            case "z" -> Mirror.LEFT_RIGHT;
            default -> throw new IllegalArgumentException("mirror must be none, x or z");
        };
        boolean air = Values.flag(options, "air", false);
        var footprintSurvey = footprint ? new Footprint(groundMin, groundMax, bounds.sizeY(), observer) : null;
        boolean placed = options.has("path") || ground != null;
        var plan = BuildPlan.stamping(options, placed, footprintSurvey, ground != null);
        var layout = new Layout(bounds, origins, rotations, mirror, air, placed, orient.equals("path"),
                ground != null, groundMin, groundMax);
        return new Planner(player, level, projection, observer, plan, layout, footprintSurvey);
    }

    private record Layout(BlockBox source, List<BlockPos> origins, List<Integer> rotations, Mirror mirror,
            boolean air, boolean placed, boolean alongPath, boolean ground, int minY, int maxY) {
    }

    private record Placement(BlockPos base, NativeBatch.Support support, String issue) {
    }

    private record Pending(int index, BlockPos offset, BlockState state) {
    }

    record Source(BlockPos pos, BlockState state, boolean projected) {
    }

    private record Destination(int order, BlockImage image, NativeBatch.Support support, BlockState entitySource) {
        static Destination winning(Destination left, Destination right) {
            return left.order > right.order ? left : right;
        }
    }

    /** Retain the original source order for overlap samples and the last placement for each destination. */
    static final class Tiles {
        private final Map<BlockPos, Destination> small = new LinkedHashMap<>();
        private final Set<Long> sections = new HashSet<>();
        private final ShapePages<Destination> pages;
        private final SectionCells touched;
        private final JsonArray overlaps;
        private final Layout layout;
        private final Placement[] placements;
        private final Map<BlockPos, BlockState> projection;
        private final int limit;
        private long overlapCount;
        private boolean paged;
        private boolean lastInColumn;

        Tiles(Layout layout, Placement[] placements, Map<BlockPos, BlockState> projection, Footprint footprint) {
            this.layout = layout;
            this.placements = placements;
            this.projection = projection;
            touched = layout.placed ? new SectionCells() : null;
            overlaps = layout.placed ? new JsonArray() : null;
            pages = new ShapePages<>(footprint != null);
            limit = footprint == null
                    ? EditPages.THRESHOLD
                    : Math.min(EditPages.THRESHOLD, 4096 / (footprint.maxY - footprint.minY + 1));
        }

        void add(BlockPos pos, Destination destination) {
            if (touched != null && !touched.add(pos)) {
                overlapCount = Math.incrementExact(overlapCount);
                if (overlaps.size() < 32) {
                    overlaps.add(Values.point(pos));
                }
            }
            if (!paged) {
                sections.add(SectionPos.asLong(pos));
                small.merge(pos, destination, Destination::winning);
                if (small.size() <= limit && sections.size() <= 32) {
                    return;
                }
                paged = true;
                small.forEach((at, item) -> pages.merge(item, at, Destination::winning));
                small.clear();
                return;
            }
            pages.merge(destination, pos, Destination::winning);
        }

        void finish(BuildPlan plan) {
            if (touched != null) {
                touched.clear();
            }
            if (paged) {
                plan.stampPages(this);
            } else {
                write(plan);
                plan.finishStamp();
            }
        }

        boolean next(BuildPlan plan) {
            if (!pages.hasNext()) {
                return false;
            }

            lastInColumn = pages.next((pos, item) -> write(plan, pos, item));
            return true;
        }

        private void write(BuildPlan plan) {
            small.forEach((pos, item) -> write(plan, pos, item));
            small.clear();
        }

        private void write(BuildPlan plan, BlockPos pos, Destination item) {
            Source source = null;
            if (item.entitySource != null) {
                // Recover the winning source without allocating a raster mask per source cell.
                var base = placements[item.order].base;
                int angle = layout.rotations.get(item.order);
                int x = pos.getX() - base.getX();
                int z = pos.getZ() - base.getZ();
                int sx = layout.source.sizeX();
                int sz = layout.source.sizeZ();
                int sourceX = switch (angle) {
                    case 90 -> z;
                    case 180 -> sx - 1 - x;
                    case 270 -> sx - 1 - z;
                    default -> x;
                };
                int sourceZ = switch (angle) {
                    case 90 -> sz - 1 - x;
                    case 180 -> sz - 1 - z;
                    case 270 -> x;
                    default -> z;
                };
                var at = layout.source.min().offset(layout.mirror == Mirror.FRONT_BACK ? sx - 1 - sourceX : sourceX,
                        pos.getY() - base.getY(), layout.mirror == Mirror.LEFT_RIGHT ? sz - 1 - sourceZ : sourceZ);
                source = new Source(at, item.entitySource, projection.containsKey(at));
            }
            plan.putStamp(pos, item.image, item.support, source);
        }

        boolean lastInColumn() {
            return lastInColumn;
        }
    }

    public static final class Planner {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final Map<BlockPos, BlockState> projection;
        private final BiConsumer<LevelChunk, BlockPos> observer;
        private final BuildPlan plan;
        private final Layout layout;
        private final BlockWindows source;
        private final Tiles tiles;
        private final Placement[] placements;
        private final boolean[] selected;
        private final List<Map<BlockState, Destination>> palettes = new ArrayList<>();

        private Planner(ServerPlayer player, ServerLevel level, Map<BlockPos, BlockState> projection,
                BiConsumer<LevelChunk, BlockPos> observer, BuildPlan plan, Layout layout, Footprint footprint) {
            this.player = player;
            this.level = level;
            this.projection = projection;
            this.observer = observer;
            this.plan = plan;
            this.layout = layout;
            int count = layout.origins.size();
            placements = new Placement[count];
            tiles = new Tiles(layout, placements, projection, footprint);
            selected = new boolean[count];
            for (int i = 0; i < count; i++) {
                palettes.add(new HashMap<>());
                if (!layout.ground) {
                    placements[i] = new Placement(layout.origins.get(i), null, null);
                }
            }
            source = new BlockWindows(layout.source, 4096 / count);
        }

        public CompletableFuture<Boolean> advance(BooleanSupplier cancelled) {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Stamp cancelled or its source changed");
            }
            if (plan.selecting()) {
                return CompletableFuture.completedFuture(true);
            }
            if (!source.hasNext()) {
                return CompletableFuture.completedFuture(false);
            }

            var window = source.next();
            var cells = new ArrayList<BlockPos>();
            var cursor = new BlockPos.MutableBlockPos();
            for (int y = window.min().getY(); y <= window.max().getY(); y++) {
                for (int z = window.min().getZ(); z <= window.max().getZ(); z++) {
                    for (int x = window.min().getX(); x <= window.max().getX(); x++) {
                        var offset = cursor.set(x, y, z).subtract(layout.source.min());
                        for (int i = 0; i < placements.length; i++) {
                            if (intersects(i, offset(i, offset))) {
                                cells.add(cursor.immutable());
                                break;
                            }
                        }
                    }
                }
            }
            if (cells.isEmpty()) {
                return CompletableFuture.completedFuture(source.hasNext());
            }
            return WorldSurvey.readForBuild(player, window, cancelled, cells).thenCompose(view -> {
                checkCurrent(view, cancelled);
                view.withProjection(projection).inspect(observer);
                var pending = new ArrayList<Pending>();
                var origins = new LinkedHashMap<Integer, BlockPos>();
                for (var pos : cells) {
                    read(view, pos, pending, origins);
                }
                if (origins.isEmpty()) {
                    return CompletableFuture.completedFuture(source.hasNext());
                }

                if (layout.minY < level.getMinY() || layout.maxY > level.getMaxY()) {
                    throw new IllegalArgumentException("Ground range exceeds build height");
                }
                BlockBox groundBounds = null;
                for (var top : origins.values()) {
                    groundBounds = groundBounds == null ? BlockBox.of(top) : groundBounds.include(top);
                }
                return WorldSurvey.readForBuild(player, groundBounds, cancelled, origins.values()).thenApply(ground -> {
                    checkCurrent(ground, cancelled);
                    ground.withProjection(projection).inspect(observer);
                    origins.forEach((index, top) -> placements[index] = ground(ground, top));
                    for (var cell : pending) {
                        if (intersects(cell.index, cell.offset)) {
                            place(cell.index, cell.offset, cell.state);
                        }
                    }
                    return source.hasNext();
                });
            });
        }

        private void checkCurrent(WorldSurvey view, BooleanSupplier cancelled) {
            if (cancelled.getAsBoolean() || WorkOrigin.level(player) != level
                    || !WorldSurvey.canRead(player) || !view.currentChunks()) {
                throw new IllegalStateException("No current stamp data; player, world, permission or chunks changed");
            }
        }

        private void read(WorldSurvey view, BlockPos pos, List<Pending> pending, Map<Integer, BlockPos> origins) {
            var state = view.state(pos);
            if (state == null) {
                throw new IllegalStateException("Source contains unavailable chunks");
            }
            if (!layout.air && state.isAir()) {
                return;
            }
            var sourceOffset = pos.subtract(layout.source.min());
            for (int i = 0; i < placements.length; i++) {
                var offset = offset(i, sourceOffset);
                if (!intersects(i, offset)) {
                    continue;
                }
                if (placements[i] == null) {
                    origins.computeIfAbsent(i, index -> layout.origins.get(index).atY(layout.maxY));
                }
                if (origins.isEmpty()) {
                    place(i, offset, state);
                } else {
                    pending.add(new Pending(i, offset, state));
                }
            }
        }

        private BlockPos offset(int index, BlockPos source) {
            return transform(source, layout.rotations.get(index), layout.mirror, layout.source.sizeX(),
                    layout.source.sizeZ());
        }

        private boolean intersects(int index, BlockPos offset) {
            var origin = layout.origins.get(index);
            var placement = placements[index];
            long x = (long) origin.getX() + offset.getX();
            long z = (long) origin.getZ() + offset.getZ();
            if (placement == null) {
                return plan.intersectsStamp(x, layout.minY + 1L + offset.getY(),
                        layout.maxY + 1L + offset.getY(), z);
            }
            if (placement.issue != null) {
                return false;
            }
            long y = (long) placement.base.getY() + offset.getY();
            return plan.intersectsStamp(x, y, y, z);
        }

        private void place(int index, BlockPos offset, BlockState state) {
            var placement = placements[index];
            int angle = layout.rotations.get(index);
            long x = (long) placement.base.getX() + offset.getX();
            long y = (long) placement.base.getY() + offset.getY();
            long z = (long) placement.base.getZ() + offset.getZ();
            if ((int) x != x || (int) y != y || (int) z != z) {
                throw new IllegalArgumentException("Destination coordinates exceed integer limits");
            }

            var dest = new BlockPos((int) x, (int) y, (int) z);
            if (!WorldSurvey.inBounds(level, dest)) {
                throw new IllegalArgumentException("Destination exceeds world border or build height");
            }
            selected[index] = true;
            var item = palettes.get(index).computeIfAbsent(state, block -> new Destination(index,
                    BlockImage.of(block.mirror(layout.mirror).rotate(rotation(angle))), placement.support,
                    block.hasBlockEntity() ? block : null));
            tiles.add(dest, item);
        }

        private Placement ground(WorldSurvey view, BlockPos top) {
            for (int y = layout.maxY; y >= layout.minY; y--) {
                var pos = top.atY(y);
                var state = view.state(pos);
                if (state == null) {
                    throw new IllegalStateException("No current ground data at " + pos.toShortString());
                }
                var chunk = view.chunk(pos);
                var actual = chunk.getBlockState(pos);
                boolean solid = Terrain.motionBlockingMaterial(state);
                if (hazard(state) || state != actual && (hazard(actual)
                        || !solid && Terrain.motionBlockingMaterial(actual)) || hasEntity(chunk, pos, state, actual)) {
                    return new Placement(pos.above(), null, "unsafe ground or decoration");
                }
                if (solid) {
                    return new Placement(pos.above(), support(chunk, pos, state, actual), null);
                }
            }
            return new Placement(null, null, "no ground in requested range");
        }

        public BuildPlan finish() {
            if (source.hasNext()) {
                throw new IllegalStateException("Stamp source is incomplete");
            }
            if (!tiles.paged && tiles.small.isEmpty()) {
                for (int i = 0; i < placements.length; i++) {
                    var placement = placements[i];
                    if (placement != null && placement.issue != null) {
                        throw new IllegalArgumentException(
                                "No usable stamp placements: " + placement.issue + " at "
                                        + (placement.base == null ? layout.origins.get(i) : placement.base.below())
                                                .toShortString());
                    }
                }
            }
            tiles.finish(plan);
            if (layout.placed) {
                var feedback = new JsonArray();
                var skipped = new JsonArray();
                for (int i = 0; i < placements.length; i++) {
                    var origin = layout.origins.get(i);
                    var placement = placements[i];
                    if (placement != null && placement.issue != null) {
                        var item = new JsonObject();
                        item.add("requested", Values.point(origin));
                        item.addProperty("reason", placement.issue);
                        if (placement.base != null) {
                            item.add("observedAt", Values.point(placement.base.below()));
                        }
                        skipped.add(item);
                        continue;
                    }
                    if (!selected[i]) {
                        continue;
                    }
                    var item = new JsonObject();
                    item.add("requested", Values.point(origin));
                    item.add("actual", Values.point(placements[i].base));
                    item.addProperty("rotate", layout.rotations.get(i));
                    if (layout.alongPath && i > 0 && i < placements.length - 1) {
                        item.addProperty("corner", pathAngle(layout.origins.get(i - 1), origin) != pathAngle(origin,
                                layout.origins.get(i + 1)));
                    }
                    if (placements[i].support != null) {
                        item.add("anchorSupport", Values.point(placements[i].support.pos()));
                    }
                    feedback.add(item);
                }
                plan.feedback().add("placements", feedback);
                if (!skipped.isEmpty()) {
                    plan.feedback().add("skippedPlacements", skipped);
                }
                plan.feedback().addProperty("overlapCount", tiles.overlapCount);
                plan.feedback().add("overlaps", tiles.overlaps);
                plan.feedback().addProperty("placementLimit", layout.alongPath
                        ? "Angles use the outgoing segment, the last point uses the incoming segment;" +
                                " diagonal ties choose X. Corners and seams are not fitted."
                        : "Angles are fixed or explicit; corners and seams are not fitted.");
            }
            return plan;
        }
    }

    private static BlockPos transform(BlockPos offset, int angle, Mirror mirror, int sizeX, int sizeZ) {
        int x = mirror == Mirror.FRONT_BACK ? sizeX - 1 - offset.getX() : offset.getX();
        int z = mirror == Mirror.LEFT_RIGHT ? sizeZ - 1 - offset.getZ() : offset.getZ();
        int y = offset.getY();
        return switch (angle) {
            case 90 -> new BlockPos(sizeZ - 1 - z, y, x);
            case 180 -> new BlockPos(sizeX - 1 - x, y, sizeZ - 1 - z);
            case 270 -> new BlockPos(z, y, sizeX - 1 - x);
            default -> new BlockPos(x, y, z);
        };
    }

    static void checkSource(WorldSurvey view, Source source) {
        var pos = source.pos;
        var chunk = view.chunk(pos);
        if (chunk == null) {
            throw new IllegalStateException("No current stamp source data at " + pos.toShortString());
        }
        var actual = chunk.getBlockState(pos);
        if (actual != source.state && !source.projected) {
            throw new IllegalStateException("Stamp source changed at " + pos.toShortString());
        }
        if ((actual == source.state
                ? BlockImage.liveEntity(chunk, pos, actual)
                : BlockImage.createEntity(pos, source.state)) != null) {
            throw new IllegalArgumentException("Stamp copies states only; block entity at " + pos.toShortString()
                    + ". Use atelier_structure export/import with options.contents=true for supported containers.");
        }
    }

    static boolean safeTarget(BlockImage image) {
        return safeShape(image.state()) && safeEntityTarget(image);
    }

    static boolean safeEntityTarget(BlockImage image) {
        return image.data() == null && image.entityIssue() == null;
    }

    static boolean safeShape(BlockState state) {
        return !hazard(state) && (state.isAir() || Terrain.motionBlockingMaterial(state));
    }

    private static boolean hazard(BlockState state) {
        return !state.getFluidState().isEmpty() || BlockLinks.linked(state);
    }

    static NativeBatch.Support support(LevelChunk chunk, BlockPos pos, BlockState state, BlockState actual) {
        return new NativeBatch.Support(pos, ObservedBlock.read(chunk, pos), state == actual ? null : state);
    }

    static boolean hasEntity(WorldSurvey view, BlockPos pos, BlockState state) {
        var chunk = view.chunk(pos);
        if (chunk == null) {
            throw new IllegalStateException("No current data at " + pos.toShortString());
        }
        return hasEntity(chunk, pos, state, chunk.getBlockState(pos));
    }

    static boolean hasEntity(LevelChunk chunk, BlockPos pos, BlockState state, BlockState actual) {
        try {
            return BlockImage.liveEntity(chunk, pos, actual) != null
                    || state != actual && BlockImage.createEntity(pos, state) != null;
        } catch (BlockImage.EntityUnavailable unavailable) {
            return true;
        }
    }

    static final class Footprint {
        private final int minY;
        private final int maxY;
        private final int sourceHeight;
        private final BiConsumer<LevelChunk, BlockPos> observer;
        private final Map<BlockPos, Integer> bottom = new LinkedHashMap<>();
        private final JsonArray samples = new JsonArray();
        private int columns;
        private int gaps;
        private int embedded;
        private int sensitive;
        private int unknown;
        private int minBaseY = Integer.MAX_VALUE;
        private int maxBaseY = Integer.MIN_VALUE;
        private WorldSurvey view;
        private Iterator<Map.Entry<BlockPos, Integer>> scanning;

        Footprint(int minY, int maxY, int sourceHeight, BiConsumer<LevelChunk, BlockPos> observer) {
            this.minY = minY;
            this.maxY = maxY;
            this.sourceHeight = sourceHeight;
            this.observer = observer;
        }

        void include(WorldSurvey page, Map<BlockPos, Integer> positions, boolean last) {
            positions.forEach((pos, y) -> bottom.merge(pos, y, Math::min));
            if (!positions.isEmpty()) {
                view = page.inspect(observer);
            }
            if (last) {
                scanning = bottom.entrySet().iterator();
            }
        }

        boolean scanning() {
            return scanning != null;
        }

        CompletableFuture<Boolean> resume(ServerPlayer player, Map<BlockPos, BlockState> overlay,
                BooleanSupplier cancelled, Runnable guard, JsonObject feedback) {
            if (view == null || view.currentChunks()) {
                advance(feedback);
                return CompletableFuture.completedFuture(true);
            }

            // All vertical pages of this footprint belong to the same horizontal chunk. Reload
            // via a previously included position so a protected, unrelated column stays unread.
            var first = bottom.entrySet().iterator().next();
            var at = first.getKey().atY(first.getValue());
            return WorldSurvey.readForBuild(player, BlockBox.of(at), cancelled, List.of(at)).thenApply(current -> {
                guard.run();
                view = current.withProjection(overlay).inspect(observer);
                advance(feedback);
                return true;
            });
        }

        void advance(JsonObject feedback) {
            if (view != null && !view.currentChunks()) {
                throw new IllegalStateException("Ground data unloaded before footprint measurement");
            }
            int remaining = 4096 / (maxY - minY + 1);
            while (scanning.hasNext()) {
                if (remaining-- == 0) {
                    return;
                }
                var column = scanning.next();
                columns++;
                minBaseY = Math.min(minBaseY, column.getValue());
                maxBaseY = Math.max(maxBaseY, column.getValue());
                BlockPos base = new BlockPos(column.getKey().getX(), column.getValue(),
                        column.getKey().getZ());
                String issue = null;
                Integer gap = null;
                BlockPos observedAt = null;

                for (int y = maxY; y >= minY; y--) {
                    var pos = new BlockPos(base.getX(), y, base.getZ());
                    var state = view.state(pos);
                    if (state == null) {
                        issue = "unknown";
                        break;
                    }
                    if (hazard(state) || hasEntity(view, pos, state)) {
                        observedAt = pos;
                        issue = "sensitive";
                    } else if (Terrain.motionBlockingMaterial(state)) {
                        observedAt = pos;
                        gap = base.getY() - y - 1;
                        if (gap > 0) {
                            issue = "gap";
                        } else if (gap < 0) {
                            issue = "embedded";
                        }
                    } else {
                        continue;
                    }
                    break;
                }
                if (issue == null && gap == null) {
                    issue = "unknown";
                }

                if (issue != null) {
                    switch (issue) {
                        case "gap" -> gaps++;
                        case "embedded" -> embedded++;
                        case "sensitive" -> sensitive++;
                        default -> unknown++;
                    }

                    if (samples.size() < 32) {
                        var sample = new JsonObject();
                        sample.add("base", Values.point(base));
                        sample.addProperty("issue", issue);
                        if (observedAt != null) {
                            sample.add("observedAt", Values.point(observedAt));
                        }

                        if (gap != null) {
                            sample.addProperty("gap", gap);
                        }
                        samples.add(sample);
                    }
                }
            }

            var report = new JsonObject();
            report.addProperty("columns", columns);
            report.addProperty("gapColumns", gaps);
            report.addProperty("embeddedColumns", embedded);
            report.addProperty("sensitiveColumns", sensitive);
            report.addProperty("unknownColumns", unknown);
            report.addProperty("sourceHeight", sourceHeight);
            report.addProperty("minBaseY", columns == 0 ? 0 : minBaseY);
            report.addProperty("maxBaseY", columns == 0 ? 0 : maxBaseY);
            report.add("samples", samples);
            report.addProperty("limit",
                    "Observed only within ground minY..maxY; no grading, seam repair or footprint" +
                            " stability guarantee");
            feedback.add("footprint", report);
            bottom.clear();
            view = null;
            scanning = null;
        }
    }
}
