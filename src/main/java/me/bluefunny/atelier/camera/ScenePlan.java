package me.bluefunny.atelier.camera;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction.Axis;

/** Exact tiles in world coordinates. Unobserved space stays outside the tile list. */
public final class ScenePlan {
    public static final int MAX_REGIONS = 8;
    public static final int MAX_VOLUME = 131072;
    public static final int MAX_CHUNKS = 64;
    private static final int MAX_TILES = 12;
    private static final int TILE_VOLUME = 16384;
    private static final int TILE_CHUNKS = 8;
    private static final int MAX_STITCHED_CHUNKS = 96;

    private ScenePlan() {
    }

    public static boolean fits(BlockBox box) {
        return volume(box) <= MAX_VOLUME && chunks(box) <= MAX_CHUNKS;
    }

    public static List<BlockBox> tiles(List<BlockBox> regions, BlockBox focus, List<BlockPos> anchors,
            boolean singlePacket) {
        var bounds = enclosing(regions);
        if (singlePacket && regions.size() == 1 && fits(bounds)) {
            return List.of(bounds);
        }

        var whole = new ArrayList<BlockBox>();
        for (var region : regions) {
            whole.addAll(uncovered(region, whole));
            if (whole.size() > MAX_TILES) {
                break;
            }
        }

        while (whole.size() <= MAX_TILES) {
            int oversized = -1;
            for (int i = 0; i < whole.size(); i++) {
                var tile = whole.get(i);
                if (volume(tile) > TILE_VOLUME || chunks(tile) > TILE_CHUNKS) {
                    oversized = i;
                    break;
                }
            }

            if (oversized < 0) {
                if (whole.stream().mapToLong(ScenePlan::volume).sum() <= MAX_VOLUME
                        && whole.stream().mapToLong(ScenePlan::chunks).sum() <= MAX_STITCHED_CHUNKS) {
                    return List.copyOf(whole);
                }

                break;
            }
            var halves = split(whole.remove(oversized));
            whole.addAll(oversized, halves);
        }

        var samples = new ArrayList<BlockBox>();
        // Give requested regions one tile each before spending the remaining budget on context.
        for (var region : regions) {
            var interest = intersection(region, focus);
            addSample(samples, region, interest == null ? center(region) : center(interest));
        }
        for (var anchor : anchors) {
            if (samples.size() >= Math.min(MAX_TILES - 2, regions.size() + 4)) {
                break;
            }

            for (var region : regions) {
                if (region.contains(anchor)) {
                    addSample(samples, region, anchor);
                    break;
                }
            }
        }

        var strata = new ArrayList<>(regions);
        while (strata.size() < MAX_TILES) {
            var largest = strata.stream().filter(box -> volume(box) > TILE_VOLUME || chunks(box) > TILE_CHUNKS)
                    .max(Comparator.comparingLong(ScenePlan::volume)).orElse(null);
            if (largest == null) {
                break;
            }

            int index = strata.indexOf(largest);
            strata.remove(index);
            strata.addAll(index, split(largest));
        }
        // Pick uncovered strata in spatial order so both ends of an elongated subject are represented.
        for (int i = 0; i < strata.size(); i++) {
            var stratum = strata.get(i % 2 == 0 ? i / 2 : strata.size() - 1 - i / 2);
            addSample(samples, stratum, center(stratum));
        }
        return List.copyOf(samples);
    }

    public static List<BlockBox> uncovered(BlockBox bounds, List<BlockBox> tiles) {
        var areas = List.of(bounds);
        for (var tile : tiles) {
            var remaining = new ArrayList<BlockBox>();
            for (var area : areas) {
                subtract(area, tile, remaining);
            }

            areas = remaining;
        }
        return areas;
    }

    public static BlockBox enclosing(List<BlockBox> regions) {
        var bounds = regions.getFirst();
        for (var region : regions) {
            bounds = BlockBox.of(new BlockPos(Math.min(bounds.min().getX(), region.min().getX()),
                    Math.min(bounds.min().getY(), region.min().getY()),
                    Math.min(bounds.min().getZ(), region.min().getZ())),
                    new BlockPos(Math.max(bounds.max().getX(), region.max().getX()),
                            Math.max(bounds.max().getY(), region.max().getY()),
                            Math.max(bounds.max().getZ(), region.max().getZ())));
        }

        return bounds;
    }

    public static long volume(BlockBox box) {
        return Math.multiplyExact(Math.multiplyExact(length(box, Axis.X), length(box, Axis.Y)), length(box, Axis.Z));
    }

    private static long chunks(BlockBox box) {
        return ((long) (box.max().getX() >> 4) - (box.min().getX() >> 4) + 1)
                * ((long) (box.max().getZ() >> 4) - (box.min().getZ() >> 4) + 1);
    }

    private static void addSample(List<BlockBox> samples, BlockBox area, BlockPos center) {
        if (samples.stream().anyMatch(tile -> tile.contains(center))) {
            return;
        }
        for (var blank : uncovered(area, samples)) {
            if (!blank.contains(center)) {
                continue;
            }

            var tile = blank;
            while (volume(tile) > TILE_VOLUME || chunks(tile) > TILE_CHUNKS) {
                var axis = longest(tile);
                if (chunks(tile) > TILE_CHUNKS) {
                    axis = length(tile, Axis.X) >= length(tile, Axis.Z) ? Axis.X : Axis.Z;
                }

                int size = (int) (length(tile, axis) / 2);
                int lower = Math.clamp(coordinate(center, axis) - size / 2, coordinate(tile.min(), axis),
                        coordinate(tile.max(), axis) - size + 1);
                tile = slice(tile, axis, lower, lower + size - 1);
            }

            if (samples.size() < MAX_TILES
                    && samples.stream().mapToLong(ScenePlan::volume).sum() + volume(tile) <= MAX_VOLUME
                    && samples.stream().mapToLong(ScenePlan::chunks).sum() + chunks(tile) <= MAX_STITCHED_CHUNKS) {
                samples.add(tile);
            }

            return;
        }
    }

    private static List<BlockBox> split(BlockBox box) {
        var axis = longest(box);
        if (chunks(box) > TILE_CHUNKS) {
            axis = length(box, Axis.X) >= length(box, Axis.Z) ? Axis.X : Axis.Z;
        }

        int low = coordinate(box.min(), axis);
        int high = coordinate(box.max(), axis);
        int middle = low + (high - low) / 2;
        return List.of(slice(box, axis, low, middle), slice(box, axis, middle + 1, high));
    }

    private static Axis longest(BlockBox box) {
        long x = length(box, Axis.X);
        long y = length(box, Axis.Y);
        long z = length(box, Axis.Z);
        return x >= y && x >= z ? Axis.X : y >= z ? Axis.Y : Axis.Z;
    }

    private static long length(BlockBox box, Axis axis) {
        return (long) coordinate(box.max(), axis) - coordinate(box.min(), axis) + 1;
    }

    private static BlockPos center(BlockBox box) {
        return BlockPos.containing(box.aabb().getCenter());
    }

    private static void subtract(BlockBox area, BlockBox tile, List<BlockBox> remaining) {
        var overlap = intersection(area, tile);
        if (overlap == null) {
            remaining.add(area);
            return;
        }

        var middle = area;
        for (var axis : Axis.values()) {
            int low = coordinate(middle.min(), axis);
            int high = coordinate(middle.max(), axis);
            int from = coordinate(overlap.min(), axis);
            int to = coordinate(overlap.max(), axis);
            if (low < from) {
                remaining.add(slice(middle, axis, low, from - 1));
            }

            if (to < high) {
                remaining.add(slice(middle, axis, to + 1, high));
            }
            middle = slice(middle, axis, from, to);
        }
    }

    private static BlockBox intersection(BlockBox first, BlockBox second) {
        int x1 = Math.max(first.min().getX(), second.min().getX());
        int y1 = Math.max(first.min().getY(), second.min().getY());
        int z1 = Math.max(first.min().getZ(), second.min().getZ());
        int x2 = Math.min(first.max().getX(), second.max().getX());
        int y2 = Math.min(first.max().getY(), second.max().getY());
        int z2 = Math.min(first.max().getZ(), second.max().getZ());
        return x1 > x2 || y1 > y2 || z1 > z2 ? null : BlockBox.of(new BlockPos(x1, y1, z1), new BlockPos(x2, y2, z2));
    }

    private static BlockBox slice(BlockBox box, Axis axis, int low, int high) {
        return BlockBox.of(with(box.min(), axis, low), with(box.max(), axis, high));
    }

    private static BlockPos with(BlockPos pos, Axis axis, int value) {
        return switch (axis) {
            case X -> new BlockPos(value, pos.getY(), pos.getZ());
            case Y -> new BlockPos(pos.getX(), value, pos.getZ());
            case Z -> new BlockPos(pos.getX(), pos.getY(), value);
        };
    }

    private static int coordinate(BlockPos pos, Axis axis) {
        return axis.choose(pos.getX(), pos.getY(), pos.getZ());
    }
}
