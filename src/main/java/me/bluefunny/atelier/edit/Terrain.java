package me.bluefunny.atelier.edit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.noise.SimplexNoise;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import me.bluefunny.atelier.protocol.Values;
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
        if (args == null || !args.has("from") || !args.has("to")) {
            throw new IllegalArgumentException("Terrain bounds require from and to");
        }

        BlockBox bounds = Values.box(args);
        WorldSurvey.validateVolume(bounds, BuildPlan.MAX_BLOCKS);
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
        var level = player.serverLevel();
        return WorldSurvey.read(player, bounds, false).thenApply(view -> {
            view.withProjection(projection);
            if (player.serverLevel() != level || !WorldSurvey.canRead(player)) {
                throw new IllegalStateException("Player, world or chunk permission changed");
            }

            int width = bounds.max().getX() - bounds.min().getX() + 1;
            int depth = bounds.max().getZ() - bounds.min().getZ() + 1;
            int[] heights = new int[width * depth];
            Map<BlockPos, String> excluded = new LinkedHashMap<>();
            for (int z = 0; z < depth; z++) {
                for (int x = 0; x < width; x++) {
                    var obstacle = columnObstacle(view, bounds, x, z);
                    if (obstacle != null) {
                        excluded.put(obstacle,
                                "terrain column contains fluid, decoration, linked block or block entity");
                        heights[z * width + x] = Integer.MIN_VALUE;
                    } else {
                        heights[z * width + x] = surfaceHeight(view, bounds, x, z);
                    }
                }
            }

            Map<BlockPos, BuildMaterials.Material> edits = new LinkedHashMap<>();
            Map<BlockPos, NativeBatch.Support> supports = new LinkedHashMap<>();
            for (int z = 0; z < depth; z++) {
                for (int x = 0; x < width; x++) {
                    int worldX = bounds.min().getX() + x;
                    int worldZ = bounds.min().getZ() + z;
                    int oldHeight = heights[z * width + x];
                    if (oldHeight == Integer.MIN_VALUE) {
                        continue;
                    }

                    int target = switch (op) {
                        case "level" -> baseY;
                        case "smooth" ->
                            smoothHeight(heights, width, depth, x, z, bounds.min().getY(), bounds.max().getY());
                        case "slope" -> slopeHeight(start, end, worldX, worldZ);
                        case "noise" -> Math.clamp((int) Math.round(baseY
                                + (noise.evaluate(worldX * frequency, worldZ * frequency) - 0.5) * 2 * amplitude),
                                bounds.min().getY(), bounds.max().getY());
                        default -> throw new IllegalStateException(op);
                    };

                    NativeBatch.Support support = null;
                    if (target > oldHeight && oldHeight >= bounds.min().getY()) {
                        var pos = new BlockPos(worldX, oldHeight, worldZ);
                        var chunk = view.chunk(pos);
                        if (chunk == null) {
                            throw new IllegalStateException("No current data at " + pos.toShortString());
                        }

                        support = new NativeBatch.Support(pos, ObservedBlock.read(chunk, pos));
                    }
                    if (target > oldHeight) {
                        for (int y = Math.max(bounds.min().getY(), oldHeight + 1); y <= target; y++) {
                            var pos = new BlockPos(worldX, y, worldZ);
                            if (addTarget(view, edits, pos, y == target ? surface : fill) && support != null) {
                                supports.put(pos, support);
                            }
                        }
                    } else {
                        for (int y = target + 1; y <= oldHeight; y++) {
                            addTarget(view, edits, new BlockPos(worldX, y, worldZ), air);
                        }

                        addTarget(view, edits, new BlockPos(worldX, target, worldZ), surface);
                    }
                }
            }
            return BuildPlan.terrain(edits, supports, bounds, args, excluded);
        });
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
        var material = BuildMaterials.direct(player.serverLevel(), specification);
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
