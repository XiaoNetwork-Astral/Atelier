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
        WorldSurvey.checkRegion(player, bounds);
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
        var plan = BuildPlan.stamping(options, placed, footprintSurvey);
        var layout = new Layout(bounds, origins, rotations, mirror, air, placed, orient.equals("path"),
                ground != null, groundMin, groundMax);
        return new Planner(player, projection, observer, plan, layout, footprintSurvey);
    }

    private record Layout(BlockBox source, List<BlockPos> origins, List<Integer> rotations, Mirror mirror,
            boolean air, boolean placed, boolean alongPath, boolean ground, int minY, int maxY) {
    }

    private record Placement(BlockPos base, NativeBatch.Support support, boolean safe) {
    }

    private record Destination(int order, BlockImage image, NativeBatch.Support support) {
        static Destination winning(Destination left, Destination right) {
            return left.order > right.order ? left : right;
        }
    }

    /** Retain the original source order for overlap samples and the last placement for each destination. */
    static final class Tiles {
        private final Map<BlockPos, Destination> small = new LinkedHashMap<>();
        private final Set<Long> sections = new HashSet<>();
        private final ShapePages<Destination> pages;
        private final SectionCells touched = new SectionCells();
        private final JsonArray overlaps = new JsonArray();
        private final int limit;
        private long overlapCount;
        private boolean paged;
        private boolean lastInColumn;

        Tiles(Footprint footprint) {
            pages = new ShapePages<>(footprint != null);
            limit = footprint == null
                    ? EditPages.THRESHOLD
                    : Math.min(EditPages.THRESHOLD, 4096 / (footprint.maxY - footprint.minY + 1));
        }

        void add(BlockPos pos, Destination destination) {
            if (!touched.add(pos)) {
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
            touched.clear();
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

            lastInColumn = pages.next((pos, item) -> small.merge(pos.immutable(), item, Destination::winning));
            write(plan);
            return true;
        }

        private void write(BuildPlan plan) {
            small.forEach((pos, item) -> plan.putStamp(pos, item.image, item.support));
            small.clear();
        }

        boolean lastInColumn() {
            return lastInColumn;
        }
    }

    public static final class Planner {
        private final ServerPlayer player;
        private final Map<BlockPos, BlockState> projection;
        private final BiConsumer<LevelChunk, BlockPos> observer;
        private final BuildPlan plan;
        private final Layout layout;
        private final BlockWindows source;
        private final Tiles tiles;
        private final Placement[] placements;
        private final boolean[] selected;
        private final List<Map<BlockState, Destination>> palettes = new ArrayList<>();

        private Planner(ServerPlayer player, Map<BlockPos, BlockState> projection,
                BiConsumer<LevelChunk, BlockPos> observer, BuildPlan plan, Layout layout, Footprint footprint) {
            this.player = player;
            this.projection = projection;
            this.observer = observer;
            this.plan = plan;
            this.layout = layout;
            tiles = new Tiles(footprint);
            int count = layout.origins.size();
            placements = new Placement[count];
            selected = new boolean[count];
            for (int i = 0; i < count; i++) {
                palettes.add(new HashMap<>());
                if (!layout.ground) {
                    placements[i] = new Placement(layout.origins.get(i), null, true);
                    selected[i] = true;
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
            return WorldSurvey.readPage(player, window, cancelled).thenApply(view -> {
                if (cancelled.getAsBoolean() || !WorldSurvey.canRead(player)) {
                    throw new IllegalStateException("Player, world, source or chunk permission changed");
                }
                view.withProjection(projection).inspect(observer);
                for (int y = window.min().getY(); y <= window.max().getY(); y++) {
                    for (int z = window.min().getZ(); z <= window.max().getZ(); z++) {
                        for (int x = window.min().getX(); x <= window.max().getX(); x++) {
                            read(view, new BlockPos(x, y, z));
                        }
                    }
                }
                return source.hasNext();
            });
        }

        private void read(WorldSurvey view, BlockPos pos) {
            var state = view.state(pos);
            if (state == null) {
                throw new IllegalStateException("Source contains unavailable chunks");
            }
            // Check the entire source, including cells outside the destination crop.
            if (state.hasBlockEntity()) {
                throw new IllegalArgumentException("Sources containing block entities cannot be copied");
            }
            if (!layout.air && state.isAir()) {
                return;
            }

            var offset = pos.subtract(layout.source.min());
            for (int i = 0; i < placements.length; i++) {
                place(i, offset, state);
            }
        }

        private void place(int index, BlockPos sourceOffset, BlockState state) {
            var origin = layout.origins.get(index);
            int angle = layout.rotations.get(index);
            var offset = transform(sourceOffset, angle, layout.mirror, layout.source.sizeX(), layout.source.sizeZ());
            long x = (long) origin.getX() + offset.getX();
            long z = (long) origin.getZ() + offset.getZ();
            if (placements[index] == null) {
                // A cropped-out placement must not even inspect its ground column.
                if (!plan.intersectsStamp(x, layout.minY + 1L + offset.getY(),
                        layout.maxY + 1L + offset.getY(), z)) {
                    return;
                }
                placements[index] = ground(origin);
            }

            var placement = placements[index];
            long y = (long) placement.base.getY() + offset.getY();
            if (!plan.intersectsStamp(x, y, y, z)) {
                return;
            }
            if (!placement.safe) {
                throw new IllegalArgumentException("Unsafe ground or decoration at "
                        + placement.base.below().toShortString());
            }
            if ((int) x != x || (int) y != y || (int) z != z) {
                throw new IllegalArgumentException("Destination coordinates exceed integer limits");
            }

            var dest = new BlockPos((int) x, (int) y, (int) z);
            var level = WorkOrigin.level(player);
            if (!level.isInWorldBounds(dest) || !level.getWorldBorder().isWithinBounds(dest)) {
                throw new IllegalArgumentException("Destination exceeds world border or build height");
            }
            selected[index] = true;
            var item = palettes.get(index).computeIfAbsent(state, block -> new Destination(index,
                    BlockImage.of(block.mirror(layout.mirror).rotate(rotation(angle))), placement.support));
            tiles.add(dest, item);
        }

        private Placement ground(BlockPos origin) {
            var bottom = new BlockPos(origin.getX(), layout.minY, origin.getZ());
            var top = new BlockPos(origin.getX(), layout.maxY, origin.getZ());
            var view = WorldSurvey.read(player, BlockBox.of(bottom, top), false).join()
                    .withProjection(projection).inspect(observer);
            for (int y = layout.maxY; y >= layout.minY; y--) {
                var pos = new BlockPos(origin.getX(), y, origin.getZ());
                var state = view.state(pos);
                if (state == null) {
                    throw new IllegalStateException("No current ground data at " + pos.toShortString());
                }
                if (!state.isAir()) {
                    boolean safe = safeTarget(pos, state);
                    var support = safe ? new NativeBatch.Support(pos, ObservedBlock.read(view.chunk(pos), pos)) : null;
                    return new Placement(pos.above(), support, safe);
                }
            }
            throw new IllegalArgumentException("No ground in requested range at " + origin.toShortString());
        }

        public BuildPlan finish() {
            if (source.hasNext()) {
                throw new IllegalStateException("Stamp source is incomplete");
            }
            tiles.finish(plan);
            if (layout.placed) {
                var feedback = new JsonArray();
                for (int i = 0; i < placements.length; i++) {
                    if (!selected[i]) {
                        continue;
                    }
                    var origin = layout.origins.get(i);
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

    static boolean safeTarget(BlockPos pos, BlockState state) {
        return state.getFluidState().isEmpty() && !state.hasBlockEntity()
                && BlockLinks.partner(pos, state) == null
                && (state.isAir() || Terrain.motionBlockingMaterial(state));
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
                    if (state.isAir()) {
                        continue;
                    }

                    observedAt = pos;
                    if (!safeTarget(pos, state)) {
                        issue = "sensitive";
                    } else {
                        gap = base.getY() - y - 1;
                        if (gap > 0) {
                            issue = "gap";
                        } else if (gap < 0) {
                            issue = "embedded";
                        }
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
