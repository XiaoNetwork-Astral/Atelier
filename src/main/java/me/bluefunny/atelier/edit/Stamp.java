package me.bluefunny.atelier.edit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.protocol.Values;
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
        if (args == null || !args.has("source") || !args.get("source").isJsonObject()) {
            throw new IllegalArgumentException("A source region is required");
        }

        JsonObject options = args.deepCopy();
        JsonObject source = options.getAsJsonObject("source");
        if (!source.has("from") || !source.has("to")) {
            throw new IllegalArgumentException("Source requires from and to");
        }

        BlockBox bounds = Values.box(source);
        WorldSurvey.validateVolume(bounds, BuildPlan.MAX_BLOCKS);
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
        var level = player.level();
        int sizeX = bounds.max().getX() - bounds.min().getX() + 1;
        int sizeZ = bounds.max().getZ() - bounds.min().getZ() + 1;
        var footprintSurvey = footprint
                ? new Footprint(groundMin, groundMax,
                        bounds.max().getY() - bounds.min().getY() + 1)
                : null;

        boolean placed = options.has("path") || ground != null;
        var plan = BuildPlan.stamping(options, placed, footprintSurvey);
        return WorldSurvey.read(player, bounds, true).thenApply(view -> {
            view.withProjection(projection);
            if (player.level() != level || !WorldSurvey.canRead(player)) {
                throw new IllegalStateException("Player, world or chunk permission changed");
            }

            List<SourceBlock> blocks = sourceBlocks(view, bounds, air);
            if ((long) blocks.size() * origins.size() > 8 * BuildPlan.MAX_BLOCKS) {
                throw new IllegalArgumentException("Too much overlapping geometry in one action");
            }

            List<Placement> placements = new ArrayList<>();
            JsonArray feedback = new JsonArray();
            for (int i = 0; i < origins.size(); i++) {
                var origin = origins.get(i);
                int angle = rotations.get(i);
                var placement = new Placement(origin, angle, null);
                if (ground != null) {
                    // Crop only when no occupied source cell could reach the slice from any requested ground height.
                    if (!reaches(plan, blocks, origin, angle, mirror, sizeX, sizeZ, groundMin + 1L, groundMax + 1L)) {
                        continue;
                    }
                    placement = align(player, plan, blocks, origin, angle, mirror, sizeX, sizeZ, groundMin, groundMax,
                            projection);
                    if (placement == null) {
                        continue;
                    }
                }

                placements.add(placement);
                if (placed) {
                    var item = new JsonObject();
                    item.add("requested", Values.point(origin));
                    item.add("actual", Values.point(placement.base()));
                    item.addProperty("rotate", angle);
                    if (orient.equals("path") && i > 0 && i < origins.size() - 1) {
                        item.addProperty("corner",
                                pathAngle(origins.get(i - 1), origin) != pathAngle(origin, origins.get(i + 1)));
                    }

                    if (placement.support() != null) {
                        item.add("anchorSupport", Values.point(placement.support().pos()));
                    }
                    feedback.add(item);
                }
            }

            Map<BlockPos, Integer> placementOrder = new HashMap<>();
            int overlapCount = 0;
            JsonArray overlaps = new JsonArray();
            for (var block : blocks) {
                for (int i = 0; i < placements.size(); i++) {
                    var placement = placements.get(i);
                    var offset = transform(block.offset(), placement.angle(), mirror, sizeX, sizeZ);
                    long x = (long) placement.base().getX() + offset.getX();
                    long y = (long) placement.base().getY() + offset.getY();
                    long z = (long) placement.base().getZ() + offset.getZ();
                    if (!plan.intersectsStamp(x, y, y, z)) {
                        continue;
                    }
                    if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || y < Integer.MIN_VALUE
                            || y > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
                        throw new IllegalArgumentException("Destination coordinates exceed integer limits");
                    }

                    var dest = new BlockPos((int) x, (int) y, (int) z);
                    if (!level.isInWorldBounds(dest) || !level.getWorldBorder().isWithinBounds(dest)) {
                        throw new IllegalArgumentException("Destination exceeds world border or build height");
                    }
                    var prior = placementOrder.get(dest);
                    if (prior != null && prior != i) {
                        overlapCount++;
                        if (overlaps.size() < 32) {
                            overlaps.add(Values.point(dest));
                        }
                    }

                    if (prior == null || i >= prior) {
                        var image = BlockImage.of(block.state().mirror(mirror).rotate(rotation(placement.angle())));
                        plan.putStamp(dest, image, placement.support());
                        placementOrder.put(dest, i);
                    }
                }
            }

            plan.finishStamp();
            if (placed) {
                plan.feedback().add("placements", feedback);
                plan.feedback().addProperty("overlapCount", overlapCount);
                plan.feedback().add("overlaps", overlaps);
                plan.feedback().addProperty("placementLimit", orient.equals("path")
                        ? "Angles use the outgoing segment, the last point uses the incoming segment;" +
                                " diagonal ties choose X. Corners and seams are not fitted."
                        : "Angles are fixed or explicit; corners and seams are not fitted.");
            }

            return plan;
        });
    }

    private record SourceBlock(BlockPos offset, BlockState state) {
    }

    private record Placement(BlockPos base, int angle, NativeBatch.Support support) {
    }

    private static List<SourceBlock> sourceBlocks(WorldSurvey view, BlockBox bounds, boolean air) {
        var blocks = new ArrayList<SourceBlock>();
        for (int y = bounds.min().getY(); y <= bounds.max().getY(); y++) {
            for (int z = bounds.min().getZ(); z <= bounds.max().getZ(); z++) {
                for (int x = bounds.min().getX(); x <= bounds.max().getX(); x++) {
                    var pos = new BlockPos(x, y, z);
                    var state = view.state(pos);
                    if (state == null) {
                        throw new IllegalStateException("Source contains unavailable chunks");
                    }
                    // Never read block-entity data without a verified native data permission.
                    if (state.hasBlockEntity()) {
                        throw new IllegalArgumentException("Sources containing block entities cannot be copied");
                    }
                    if (air || !state.isAir()) {
                        blocks.add(new SourceBlock(pos.subtract(bounds.min()), state));
                    }
                }
            }
        }

        return blocks;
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

    private static boolean reaches(BuildPlan plan, List<SourceBlock> blocks, BlockPos origin, int angle, Mirror mirror,
            int sizeX, int sizeZ, long minY, long maxY) {
        for (var block : blocks) {
            var offset = transform(block.offset(), angle, mirror, sizeX, sizeZ);
            if (plan.intersectsStamp((long) origin.getX() + offset.getX(), minY + offset.getY(), maxY + offset.getY(),
                    (long) origin.getZ() + offset.getZ())) {
                return true;
            }
        }

        return false;
    }

    private static Placement align(ServerPlayer player, BuildPlan plan, List<SourceBlock> blocks, BlockPos origin,
            int angle, Mirror mirror, int sizeX, int sizeZ, int minY, int maxY, Map<BlockPos, BlockState> projection) {
        var bottom = new BlockPos(origin.getX(), minY, origin.getZ());
        var top = new BlockPos(origin.getX(), maxY, origin.getZ());
        var view = WorldSurvey.read(player, BlockBox.of(bottom, top), false).join().withProjection(projection);
        for (int y = maxY; y >= minY; y--) {
            var pos = new BlockPos(origin.getX(), y, origin.getZ());
            var state = view.state(pos);
            if (state == null) {
                throw new IllegalStateException("No current ground data at " + pos.toShortString());
            }
            if (state.isAir()) {
                continue;
            }
            if (!reaches(plan, blocks, origin, angle, mirror, sizeX, sizeZ, y + 1L, y + 1L)) {
                return null;
            }

            if (!safeTarget(pos, state)) {
                throw new IllegalArgumentException("Unsafe ground or decoration at " + pos.toShortString());
            }
            return new Placement(pos.above(), angle, new NativeBatch.Support(pos, ObservedBlock.read(view.chunk(pos),
                    pos)));
        }

        throw new IllegalArgumentException("No ground in requested range at " + origin.toShortString());
    }

    static boolean safeTarget(BlockPos pos, BlockState state) {
        return state.getFluidState().isEmpty() && !state.hasBlockEntity()
                && BlockLinks.partner(pos, state) == null
                && (state.isAir() || Terrain.motionBlockingMaterial(state));
    }

    record Footprint(int minY, int maxY, int sourceHeight) {
        JsonObject report(WorldSurvey view, Map<BlockPos, Integer> footprintBottom) {
            if ((long) footprintBottom.size() * (maxY - (long) minY + 1) > 131072) {
                throw new IllegalArgumentException(
                        "Footprint survey exceeds 131072 sampled blocks; split the placements");
            }

            JsonArray samples = new JsonArray();
            int gaps = 0;
            int embedded = 0;
            int sensitive = 0;
            int unknown = 0;
            for (var column : footprintBottom.entrySet()) {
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
            report.addProperty("columns", footprintBottom.size());
            report.addProperty("gapColumns", gaps);
            report.addProperty("embeddedColumns", embedded);
            report.addProperty("sensitiveColumns", sensitive);
            report.addProperty("unknownColumns", unknown);
            report.addProperty("sourceHeight", sourceHeight);
            report.addProperty("minBaseY",
                    footprintBottom.values().stream().mapToInt(Integer::intValue).min().orElse(0));
            report.addProperty("maxBaseY",
                    footprintBottom.values().stream().mapToInt(Integer::intValue).max().orElse(0));
            report.add("samples", samples);
            report.addProperty("limit",
                    "Observed only within ground minY..maxY; no grading, seam repair or footprint" +
                            " stability guarantee");
            return report;
        }
    }
}
