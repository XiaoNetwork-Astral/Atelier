package me.bluefunny.atelier.edit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.noise.SimplexNoise;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** Plans bounded terrain edits from a current, authorized server-side view. */
public final class Terrain {
    private Terrain() {
    }

    // The ocean-floor heightmap uses the vanilla material-motion predicate, not a full-support test.
    static boolean motionBlockingMaterial(BlockState state) {
        return Heightmap.Types.OCEAN_FLOOR.isOpaque().test(state);
    }

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args) {
        return plan(player, args, Map.of());
    }

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> projection) {
        return plan(player, args, projection, null);
    }

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> projection, BiConsumer<LevelChunk, BlockPos> observer) {
        if (args == null || !args.has("from") || !args.has("to")) {
            throw new IllegalArgumentException("Terrain bounds require from and to");
        }

        BlockBox bounds = Values.box(args);
        WorldSurvey.checkRegion(player, bounds);
        String op = Values.text(args, "op", "level");
        if (!op.equals("level") && !op.equals("smooth") && !op.equals("noise") && !op.equals("slope")) {
            throw new IllegalArgumentException("Unknown terrain operation: " + op);
        }

        int baseY = op.equals("smooth") && !args.has("y")
                ? bounds.min().getY()
                : Values.integer(args, "y", bounds.min().getY(), bounds.min().getY(), bounds.max().getY());
        if ((op.equals("level") || op.equals("noise")) && !args.has("y")) {
            throw new IllegalArgumentException("Missing y");
        }

        BlockPos start = op.equals("slope") ? Values.point(args, "start") : null;
        BlockPos end = op.equals("slope") ? Values.point(args, "end") : null;
        if (start != null && (!bounds.contains(start) || !bounds.contains(end)
                || (start.getX() == end.getX() && start.getZ() == end.getZ()))) {
            throw new IllegalArgumentException("Slope endpoints must be inside the bounds and differ horizontally");
        }

        var fill = material(player, Values.required(args, "block"));
        var surface = args.has("surface") ? material(player, Values.required(args, "surface")) : fill;
        var air = new BuildMaterials.Material(BlockImage.of(Blocks.AIR.defaultBlockState()), null);
        int amplitude = Values.integer(args, "amplitude", 4, 0, 64);
        double frequency = decimal(args, "frequency", 0.08, 0.0001, 4.0);
        long seed = longInteger(args, "seed", 0L);
        SimplexNoise noise = op.equals("noise") ? new SimplexNoise(seed) : null;
        var settings = new Settings(op, baseY, start, end, fill, surface, air, amplitude, frequency, noise);
        if (observer != null || !WorldSurvey.fitsWindow(bounds, BuildPlan.MAX_BLOCKS)) {
            return CompletableFuture.completedFuture(BuildPlan.terrain(args,
                    new Pages(player, projection, observer, bounds, settings)));
        }

        var level = WorkOrigin.level(player);
        return WorldSurvey.read(player, bounds, false).thenApply(view -> {
            view.withProjection(projection);
            if (WorkOrigin.level(player) != level || !WorldSurvey.canRead(player)) {
                throw new IllegalStateException("Player, world or chunk permission changed");
            }

            var columns = new Columns(bounds, bounds, settings);
            columns.read(view, Integer.MAX_VALUE);
            var result = columns.edits(view, bounds.min().getY(), bounds.max().getY());
            return BuildPlan.terrain(result.blocks, result.supports, bounds, args, columns.excluded);
        });
    }

    private record Settings(String op, int baseY, BlockPos start, BlockPos end, BuildMaterials.Material fill,
            BuildMaterials.Material surface, BuildMaterials.Material air, int amplitude, double frequency,
            SimplexNoise noise) {
        int target(BlockBox window, int[] heights, int x, int z) {
            int worldX = window.min().getX() + x;
            int worldZ = window.min().getZ() + z;
            int bottom = window.min().getY();
            int top = window.max().getY();
            return switch (op) {
                case "level" -> baseY;
                case "smooth" -> smoothHeight(heights, window.sizeX(), window.sizeZ(), x, z, bottom, top);
                case "slope" -> slopeHeight(start, end, worldX, worldZ);
                case "noise" -> Math.clamp((int) Math.round(baseY
                        + (noise.evaluate(worldX * frequency, worldZ * frequency) - 0.5) * 2 * amplitude), bottom, top);
                default -> throw new IllegalStateException(op);
            };
        }
    }

    static final class Changes {
        final Map<BlockPos, BuildMaterials.Material> blocks = new LinkedHashMap<>();
        final Map<BlockPos, NativeBatch.Support> supports = new LinkedHashMap<>();
    }

    private static final class Columns {
        private final BlockBox area;
        private final BlockBox window;
        private final Settings settings;
        private final int[] heights;
        private final Map<BlockPos, String> excluded = new LinkedHashMap<>();
        private int next;

        Columns(BlockBox area, BlockBox window, Settings settings) {
            this.area = area;
            this.window = window;
            this.settings = settings;
            this.heights = new int[window.sizeX() * window.sizeZ()];
        }

        boolean read(WorldSurvey view, int limit) {
            while (next < heights.length && limit-- > 0) {
                int x = next % window.sizeX();
                int z = next / window.sizeX();
                var obstacle = columnObstacle(view, window, x, z);
                if (obstacle == null) {
                    heights[next] = surfaceHeight(view, window, x, z);
                } else {
                    if (area.contains(obstacle)) {
                        excluded.put(obstacle,
                                "terrain column contains fluid, decoration, linked block or block entity");
                    }
                    heights[next] = Integer.MIN_VALUE;
                }
                next++;
            }
            return next < heights.length;
        }

        Changes edits(WorldSurvey view, int low, int high) {
            var changes = new Changes();
            for (int worldZ = area.min().getZ(); worldZ <= area.max().getZ(); worldZ++) {
                for (int worldX = area.min().getX(); worldX <= area.max().getX(); worldX++) {
                    int x = worldX - window.min().getX();
                    int z = worldZ - window.min().getZ();
                    int oldHeight = heights[z * window.sizeX() + x];
                    if (oldHeight == Integer.MIN_VALUE) {
                        continue;
                    }

                    int target = settings.target(window, heights, x, z);
                    if (target > oldHeight) {
                        int first = Math.max(low, oldHeight + 1);
                        if (first > Math.min(high, target)) {
                            continue;
                        }
                        NativeBatch.Support support = null;
                        if (oldHeight >= area.min().getY()) {
                            var pos = new BlockPos(worldX, oldHeight, worldZ);
                            var chunk = view.chunk(pos);
                            if (chunk == null) {
                                throw new IllegalStateException("No current data at " + pos.toShortString());
                            }
                            support = new NativeBatch.Support(pos, ObservedBlock.read(chunk, pos));
                        }
                        for (int y = first; y <= Math.min(high, target); y++) {
                            var pos = new BlockPos(worldX, y, worldZ);
                            var material = y == target ? settings.surface : settings.fill;
                            if (addTarget(view, changes.blocks, pos, material) && support != null) {
                                changes.supports.put(pos, support);
                            }
                        }
                    } else {
                        for (int y = Math.max(low, target + 1); y <= Math.min(high, oldHeight); y++) {
                            addTarget(view, changes.blocks, new BlockPos(worldX, y, worldZ), settings.air);
                        }
                        if (low <= target && target <= high) {
                            addTarget(view, changes.blocks, new BlockPos(worldX, target, worldZ), settings.surface);
                        }
                    }
                }
            }
            return changes;
        }
    }

    /**
     * Survey complete columns before cutting them vertically. Smooth reads a one-column border from the original
     * projection, so section edges never use a truncated neighborhood or an earlier page's edits.
     */
    static final class Pages {
        private final ServerPlayer player;
        private final Map<BlockPos, BlockState> projection;
        private final BiConsumer<LevelChunk, BlockPos> observer;
        private final BlockBox bounds;
        private final Settings settings;
        private Columns columns;
        private int x;
        private int z;
        private int y;
        private boolean proposed;

        Pages(ServerPlayer player, Map<BlockPos, BlockState> projection, BiConsumer<LevelChunk, BlockPos> observer,
                BlockBox bounds, Settings settings) {
            this.player = player;
            this.projection = projection;
            this.observer = observer;
            this.bounds = bounds;
            this.settings = settings;
            x = bounds.min().getX();
            z = bounds.min().getZ();
        }

        BlockBox bounds() {
            return bounds;
        }

        boolean proposed() {
            return proposed;
        }

        boolean next(BuildPlan plan) {
            if (z > bounds.max().getZ()) {
                return false;
            }
            if (columns == null) {
                int right = Math.min(bounds.max().getX(), x | 15);
                int back = Math.min(bounds.max().getZ(), z | 15);
                int border = settings.op.equals("smooth") ? 1 : 0;
                y = bounds.min().getY();
                var area = BlockBox.of(new BlockPos(x, y, z), new BlockPos(right, bounds.max().getY(), back));
                var from = new BlockPos(Math.max(x - border, bounds.min().getX()), y,
                        Math.max(z - border, bounds.min().getZ()));
                var to = new BlockPos(Math.min(right + border, bounds.max().getX()), bounds.max().getY(),
                        Math.min(back + border, bounds.max().getZ()));
                columns = new Columns(area, BlockBox.of(from, to), settings);
            }

            // Terrain has always required loaded columns. This read cannot wait for a chunk ticket.
            var view = WorldSurvey.read(player, columns.window, false).join().withProjection(projection)
                    .inspect(observer);
            if (columns.read(view, Math.max(1, 4096 / bounds.sizeY()))) {
                return true;
            }
            int high = Math.min(bounds.max().getY(), y | 15);
            var changes = columns.edits(view, y, high);
            proposed |= !changes.blocks.isEmpty();
            plan.terrainPage(changes, columns.excluded);
            columns.excluded.clear();

            y = high + 1;
            if (y > bounds.max().getY()) {
                x = columns.area.max().getX() + 1;
                if (x > bounds.max().getX()) {
                    x = bounds.min().getX();
                    z = columns.area.max().getZ() + 1;
                }
                columns = null;
            }
            return true;
        }
    }

    private static BlockPos columnObstacle(WorldSurvey view, BlockBox bounds, int x, int z) {
        for (int y = bounds.max().getY(); y >= bounds.min().getY(); y--) {
            var pos = new BlockPos(bounds.min().getX() + x, y, bounds.min().getZ() + z);
            var state = view.state(pos);
            if (state == null) {
                throw new IllegalStateException("No current data at " + pos.toShortString());
            }
            if (state.hasBlockEntity() || !state.getFluidState().isEmpty() || BlockLinks.partner(pos, state) != null
                    || (!state.isAir() && !motionBlockingMaterial(state))) {
                return pos;
            }
        }

        return null;
    }

    private static int slopeHeight(BlockPos start, BlockPos end, int x, int z) {
        double dx = (double) end.getX() - start.getX();
        double dz = (double) end.getZ() - start.getZ();
        double t = Math.clamp(((x - (double) start.getX()) * dx + (z - (double) start.getZ()) * dz)
                / (dx * dx + dz * dz), 0.0, 1.0);
        return (int) Math.round(start.getY() + t * (end.getY() - start.getY()));
    }

    private static int surfaceHeight(WorldSurvey view, BlockBox bounds, int x, int z) {
        for (int y = bounds.max().getY(); y >= bounds.min().getY(); y--) {
            var pos = new BlockPos(bounds.min().getX() + x, y, bounds.min().getZ() + z);
            var state = view.state(pos);
            if (state == null) {
                throw new IllegalStateException("No current data at " + pos.toShortString());
            }
            if (!state.isAir() && !state.hasBlockEntity() && state.getFluidState().isEmpty()
                    && BlockLinks.partner(pos, state) == null) {
                return y;
            }
        }

        return bounds.min().getY() - 1;
    }

    private static BuildMaterials.Material material(ServerPlayer player, String specification) {
        var material = BuildMaterials.direct(WorkOrigin.level(player), specification);
        var state = material.image().state();
        if (state.isAir() || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                || BlockLinks.partner(BlockPos.ZERO, state) != null) {
            throw new IllegalArgumentException(
                    "Terrain materials must be unlinked solid blocks without block entities");
        }

        return material;
    }

    private static boolean addTarget(WorldSurvey view, Map<BlockPos, BuildMaterials.Material> targets, BlockPos pos,
            BuildMaterials.Material target) {
        BlockState before = view.state(pos);
        if (before == null) {
            throw new IllegalStateException("No current data at " + pos.toShortString());
        }
        if (before.hasBlockEntity() || !before.getFluidState().isEmpty() || BlockLinks.partner(pos, before) != null) {
            throw new IllegalArgumentException("Terrain cannot change a sensitive block at " + pos.toShortString());
        }
        if (before == target.on(before).state()) {
            return false;
        }

        targets.put(pos, target);
        return true;
    }

    private static int smoothHeight(int[] heights, int width, int depth, int x, int z, int minY, int maxY) {
        long sum = 0;
        int count = 0;
        for (int nz = Math.max(0, z - 1); nz <= Math.min(depth - 1, z + 1); nz++) {
            for (int nx = Math.max(0, x - 1); nx <= Math.min(width - 1, x + 1); nx++) {
                int height = heights[nz * width + nx];
                if (height != Integer.MIN_VALUE) {
                    sum += height;
                    count++;
                }
            }
        }

        return Math.clamp((int) Math.floor((double) sum / count + 0.5), minY, maxY);
    }

    private static double decimal(JsonObject args, String key, double fallback, double low, double high) {
        if (!args.has(key)) {
            return fallback;
        }
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected a number for " + key);
        }

        double number = value.getAsDouble();
        if (!Double.isFinite(number) || number < low || number > high) {
            throw new IllegalArgumentException(key + " must be between " + low + " and " + high);
        }
        return number;
    }

    private static long longInteger(JsonObject args, String key, long fallback) {
        if (!args.has(key)) {
            return fallback;
        }
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected an integer for " + key);
        }

        try {
            return value.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("Expected an integer in range for " + key);
        }
    }
}
