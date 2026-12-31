package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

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

    public static CompletableFuture<BuildPlan> plan(ServerPlayer player, JsonObject args,
            Map<BlockPos, BlockState> projection, BiConsumer<LevelChunk, BlockPos> observer) {
        if (args == null || !args.has("from") || !args.has("to")) {
            throw new IllegalArgumentException("Terrain bounds require from and to");
        }

        BlockBox bounds = Values.box(args);
        WorldSurvey.requireRead(player);
        var level = WorkOrigin.level(player);
        if (!WorldSurvey.inBounds(level, bounds.min()) || !WorldSurvey.inBounds(level, bounds.max())) {
            throw new IllegalArgumentException("Terrain exceeds world border or build height");
        }
        String op = Values.text(args, "op", "level");
        if (!op.equals("level") && !op.equals("smooth") && !op.equals("noise") && !op.equals("slope")) {
            throw new IllegalArgumentException("Unknown terrain operation: " + op);
        }

        int baseY = Values.integer(args, "y", bounds.min().getY(), bounds.min().getY(), bounds.max().getY());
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
        return CompletableFuture.completedFuture(BuildPlan.terrain(args,
                new Pages(player, projection, observer, bounds, settings, level.getMaxY())));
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
        private final int maxBuildY;
        private final int[] heights;
        private final int[] targets;
        private final NativeBatch.Support[] supports;
        private final BitSet selected = new BitSet();
        private final BitSet blocked = new BitSet();
        private final List<BlockPos> readStarts = new ArrayList<>();
        private final Map<BlockPos, String> excluded = new LinkedHashMap<>();
        private int next;
        private int reviewed;

        Columns(BuildPlan plan, BlockBox area, BlockBox window, Settings settings, int border, int maxBuildY) {
            this.area = area;
            this.window = window;
            this.settings = settings;
            this.maxBuildY = maxBuildY;
            this.heights = new int[window.sizeX() * window.sizeZ()];
            this.targets = new int[area.sizeX() * area.sizeZ()];
            this.supports = new NativeBatch.Support[targets.length];

            int low = area.min().getY();
            int high = area.max().getY();
            var surveyed = new BitSet();
            for (int z = area.min().getZ(); z <= area.max().getZ(); z++) {
                for (int x = area.min().getX(); x <= area.max().getX(); x++) {
                    if (!plan.intersectsStamp(x, low, high, z)) {
                        continue;
                    }
                    selected.set(index(area, x, z));
                    for (int nz = Math.max(z - border, window.min().getZ()); nz <= Math.min(z + border,
                            window.max().getZ()); nz++) {
                        for (int nx = Math.max(x - border, window.min().getX()); nx <= Math.min(x + border,
                                window.max().getX()); nx++) {
                            int column = index(window, nx, nz);
                            if (!surveyed.get(column)) {
                                surveyed.set(column);
                                readStarts.add(new BlockPos(nx, high, nz));
                            }
                        }
                    }
                }
            }
        }

        private static int index(BlockBox box, int x, int z) {
            return (z - box.min().getZ()) * box.sizeX() + x - box.min().getX();
        }

        boolean read(WorldSurvey view, int limit) {
            for (int stop = Math.min(next + limit, readStarts.size()); next < stop; next++) {
                var top = readStarts.get(next);
                heights[index(window, top.getX(), top.getZ())] = readHeight(view, top);
            }
            return next < readStarts.size();
        }

        private int readHeight(WorldSurvey view, BlockPos top) {
            for (int y = top.getY(); y >= window.min().getY(); y--) {
                if (motionBlockingMaterial(current(view, top.atY(y)))) {
                    return y;
                }
            }
            return window.min().getY() - 1;
        }

        boolean review(BuildPlan plan, WorldSurvey view, int limit) {
            int width = area.sizeX();
            for (int cell = selected.nextSetBit(reviewed); cell >= 0; cell = selected.nextSetBit(reviewed)) {
                if (limit-- == 0) {
                    return true;
                }
                int worldX = area.min().getX() + cell % width;
                int worldZ = area.min().getZ() + cell / width;
                int oldHeight = heights[index(window, worldX, worldZ)];
                int target = settings.target(window, heights, worldX - window.min().getX(),
                        worldZ - window.min().getZ());
                targets[cell] = target;
                reviewBand(plan, view, cell, worldX, worldZ, oldHeight, target);
                reviewed = cell + 1;
            }
            return false;
        }

        private void reviewBand(BuildPlan plan, WorldSurvey view, int cell, int x, int z, int oldHeight, int target) {
            boolean placed = false;
            int first = target > oldHeight ? oldHeight + 1 : target;
            for (int y = first; y <= Math.max(oldHeight, target); y++) {
                if (!plan.intersectsStamp(x, y, y, z)) {
                    continue;
                }
                var pos = new BlockPos(x, y, z);
                if (plan.protectedCell(pos)) {
                    continue;
                }
                var before = current(view, pos);
                var material = y == target ? settings.surface : y < target ? settings.fill : settings.air;
                var after = material.on(before).state();
                if (before == after) {
                    continue;
                }
                if (excludeSensitive(view, cell, pos, before)) {
                    return;
                }
                if (BlockImage.createEntity(pos, after) != null) {
                    throw new IllegalArgumentException("Terrain materials cannot carry block entities at "
                            + pos.toShortString());
                }
                if (motionBlockingMaterial(before) && after.isAir() && y < maxBuildY) {
                    var above = pos.above();
                    if (excludeSensitive(view, cell, above, current(view, above))) {
                        return;
                    }
                }
                placed = true;
            }
            if (placed && target > oldHeight && oldHeight >= area.min().getY()) {
                var anchor = new BlockPos(x, oldHeight, z);
                var state = current(view, anchor);
                var chunk = view.chunk(anchor);
                var actual = chunk.getBlockState(anchor);
                if (!excludeSensitive(chunk, cell, anchor, state, actual)) {
                    supports[cell] = Stamp.support(chunk, anchor, state, actual);
                }
            }
        }

        private boolean excludeSensitive(WorldSurvey view, int cell, BlockPos pos, BlockState state) {
            var chunk = view.chunk(pos);
            return excludeSensitive(chunk, cell, pos, state, chunk.getBlockState(pos));
        }

        private boolean excludeSensitive(LevelChunk chunk, int cell, BlockPos pos, BlockState state,
                BlockState actual) {
            String reason = null;
            if (Stamp.hasEntity(chunk, pos, state, actual)) {
                reason = "terrain would change or build on a block entity";
            } else if (!Stamp.safeShape(state) || !Stamp.safeShape(actual)) {
                reason = "terrain would change or build on a sensitive block";
            }
            if (reason == null) {
                return false;
            }
            blocked.set(cell);
            excluded.put(pos, reason);
            return true;
        }

        Changes edits(BuildPlan plan, WorldSurvey view, int low, int high) {
            var changes = new Changes();
            for (int worldZ = area.min().getZ(); worldZ <= area.max().getZ(); worldZ++) {
                for (int worldX = area.min().getX(); worldX <= area.max().getX(); worldX++) {
                    int cell = index(area, worldX, worldZ);
                    if (!selected.get(cell) || blocked.get(cell)) {
                        continue;
                    }

                    int oldHeight = heights[index(window, worldX, worldZ)];
                    int target = targets[cell];
                    if (target > oldHeight) {
                        int first = Math.max(low, oldHeight + 1);
                        if (first > Math.min(high, target)) {
                            continue;
                        }
                        var support = supports[cell];
                        for (int y = first; y <= Math.min(high, target); y++) {
                            var pos = new BlockPos(worldX, y, worldZ);
                            var material = y == target ? settings.surface : settings.fill;
                            if (addTarget(plan, view, changes.blocks, pos, material) && support != null) {
                                changes.supports.put(pos, support);
                            }
                        }
                    } else {
                        for (int y = Math.max(low, target + 1); y <= Math.min(high, oldHeight); y++) {
                            addTarget(plan, view, changes.blocks, new BlockPos(worldX, y, worldZ), settings.air);
                        }
                        if (low <= target && target <= high) {
                            addTarget(plan, view, changes.blocks, new BlockPos(worldX, target, worldZ),
                                    settings.surface);
                        }
                    }
                }
            }
            return changes;
        }
    }

    /**
     * Find surfaces before emitting vertical sections. Smoothing uses a one-column border from the original projection
     * so each section sees the same neighborhood as an unpaged edit.
     */
    static final class Pages {
        private final ServerPlayer player;
        private final Map<BlockPos, BlockState> projection;
        private final BiConsumer<LevelChunk, BlockPos> observer;
        private final BlockBox bounds;
        private final Settings settings;
        private final int maxBuildY;
        private Columns columns;
        private WorldSurvey current;
        private int x;
        private int z;
        private int y;
        private boolean proposed;

        Pages(ServerPlayer player, Map<BlockPos, BlockState> projection, BiConsumer<LevelChunk, BlockPos> observer,
                BlockBox bounds, Settings settings, int maxBuildY) {
            this.player = player;
            this.projection = projection;
            this.observer = observer;
            this.bounds = bounds;
            this.settings = settings;
            this.maxBuildY = maxBuildY;
            x = bounds.min().getX();
            z = bounds.min().getZ();
        }

        BlockBox bounds() {
            return bounds;
        }

        boolean proposed() {
            return proposed;
        }

        CompletableFuture<Boolean> next(BuildPlan plan, BooleanSupplier cancelled) {
            if (cancelled.getAsBoolean()) {
                throw new IllegalStateException("Terrain preparation cancelled");
            }
            if (z > bounds.max().getZ()) {
                return CompletableFuture.completedFuture(false);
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
                columns = new Columns(plan, area, BlockBox.of(from, to), settings, border, maxBuildY);
            }
            if (columns.readStarts.isEmpty()) {
                advanceColumn();
                return CompletableFuture.completedFuture(true);
            }
            if (current != null && current.currentChunks()) {
                WorldSurvey.requireRead(player);
                return CompletableFuture.completedFuture(advance(plan, current));
            }
            return WorldSurvey.readForBuild(player, columns.window, cancelled, columns.readStarts).thenApply(view -> {
                if (cancelled.getAsBoolean() || !WorldSurvey.canRead(player) || !view.currentChunks()) {
                    throw new IllegalStateException(
                            "No current terrain data; preparation, permission or chunks changed");
                }
                current = view.withProjection(projection).inspect(observer);
                return advance(plan, current);
            });
        }

        private boolean advance(BuildPlan plan, WorldSurvey view) {
            int limit = Math.max(1, 4096 / bounds.sizeY());
            if (columns.read(view, limit) || columns.review(plan, view, limit)) {
                return true;
            }
            int high = Math.min(bounds.max().getY(), y | 15);
            var changes = columns.edits(plan, view, y, high);
            proposed |= !changes.blocks.isEmpty();
            plan.terrainPage(changes, columns.excluded);
            columns.excluded.clear();

            y = high + 1;
            if (y > bounds.max().getY()) {
                advanceColumn();
            }
            return true;
        }

        private void advanceColumn() {
            x = columns.area.max().getX() + 1;
            if (x > bounds.max().getX()) {
                x = bounds.min().getX();
                z = columns.area.max().getZ() + 1;
            }
            columns = null;
            current = null;
        }
    }

    private static int slopeHeight(BlockPos start, BlockPos end, int x, int z) {
        double dx = (double) end.getX() - start.getX();
        double dz = (double) end.getZ() - start.getZ();
        double t = Math.clamp(((x - (double) start.getX()) * dx + (z - (double) start.getZ()) * dz)
                / (dx * dx + dz * dz), 0.0, 1.0);
        return (int) Math.round(start.getY() + t * (end.getY() - start.getY()));
    }

    private static BuildMaterials.Material material(ServerPlayer player, String specification) {
        var material = BuildMaterials.direct(WorkOrigin.level(player), specification);
        var state = material.image().state();
        if (state.isAir() || !state.getFluidState().isEmpty() || BlockLinks.linked(state)) {
            throw new IllegalArgumentException("Terrain materials must be unlinked solid blocks without fluid");
        }

        return material;
    }

    private static boolean addTarget(BuildPlan plan, WorldSurvey view, Map<BlockPos, BuildMaterials.Material> targets,
            BlockPos pos, BuildMaterials.Material target) {
        if (!plan.intersectsStamp(pos.getX(), pos.getY(), pos.getY(), pos.getZ())) {
            return false;
        }
        if (plan.protectedCell(pos)) {
            targets.put(pos, target);
            return false;
        }
        var before = current(view, pos);
        if (before == target.on(before).state()) {
            return false;
        }

        targets.put(pos, target);
        return true;
    }

    private static BlockState current(WorldSurvey view, BlockPos pos) {
        var state = view.state(pos);
        if (state == null) {
            throw new IllegalStateException("No current data at " + pos.toShortString());
        }
        return state;
    }

    private static int smoothHeight(int[] heights, int width, int depth, int x, int z, int minY, int maxY) {
        long sum = 0;
        int count = 0;
        for (int nz = Math.max(0, z - 1); nz <= Math.min(depth - 1, z + 1); nz++) {
            for (int nx = Math.max(0, x - 1); nx <= Math.min(width - 1, x + 1); nx++) {
                sum += heights[nz * width + nx];
                count++;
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
