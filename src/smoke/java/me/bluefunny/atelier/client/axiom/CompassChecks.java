package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.protocol.Values;

final class CompassChecks {
    private CompassChecks() {
    }

    static void run() {
        CanvasExamples.verify(CompassChecks::planes, CompassChecks::pages, CompassChecks::limits);
    }

    private static void planes() {
        var center = new BlockPos(-2, -5, -3);
        var zero = Compass.measure(config("{'mode':'compass','direction':'down','points':[[-2,-5,-3],[-2,6,-3]]}"),
                BlockBox.of(center, new BlockPos(-2, 6, -3)));
        require(Values.point(zero, "center").equals(center) && zero.get("unit").getAsString().equals("block")
                && zero.get("radius").getAsInt() == 0 && zero.get("perimeterBlocks").getAsInt() == 1
                && Values.points(zero, "perimeter").equals(List.of(center)) && !zero.has("nextOffset"), zero);

        var horizontal = Compass.measure(config("{'mode':'compass','direction':'up','points':[[-2,-5,-3],[-1,89,-2]]}"),
                null);
        require(horizontal.get("radius").getAsInt() == 1 && horizontal.get("perimeterBlocks").getAsInt() == 4
                && Set.copyOf(Values.points(horizontal, "perimeter")).equals(
                        Set.of(center.east(), center.west(), center.north(), center.south())),
                horizontal);
        var eastWest = Compass
                .measure(config("{'mode':'compass','direction':'west','points':[[-2,-5,-3],[-90,-4,-2]]}"), null);
        require(Set.copyOf(Values.points(eastWest, "perimeter")).equals(
                Set.of(center.above(), center.below(), center.north(), center.south())), eastWest);
        var northSouth = Compass
                .measure(config("{'mode':'compass','direction':'south','points':[[-2,-5,-3],[-1,-4,90]]}"), null);
        require(Set.copyOf(Values.points(northSouth, "perimeter")).equals(
                Set.of(center.above(), center.below(), center.east(), center.west())), northSouth);

        var rounded = Compass.measure(config("{'mode':'compass','direction':'up','points':[[0,2,0],[2,2,2]]}"),
                BlockBox.of(new BlockPos(-3, 2, -3), new BlockPos(3, 2, 3)));
        require(rounded.get("radius").getAsInt() == 3 && rounded.get("perimeterBlocks").getAsInt() == 16
                && Values.points(rounded, "perimeter").contains(new BlockPos(3, 2, 0)), rounded);
    }

    private static void pages() {
        var cfg = config("{'mode':'compass','direction':'up','points':[[0,-2,0],[13,-2,0]]}");
        var first = Compass.measure(cfg, null);
        var firstCells = Values.points(first, "perimeter");
        require(first.get("perimeterBlocks").getAsInt() == 72 && firstCells.size() == 64
                && first.get("nextOffset").getAsInt() == 64, first);

        cfg.addProperty("offset", first.get("nextOffset").getAsInt());
        var last = Compass.measure(cfg, null);
        var lastCells = Values.points(last, "perimeter");
        require(last.get("perimeterBlocks").getAsInt() == 72 && lastCells.size() == 8 && !last.has("nextOffset"), last);
        var all = new HashSet<>(firstCells);
        all.addAll(lastCells);
        require(all.equals(expectedRim()), all);

        cfg.addProperty("offset", 63);
        var overlap = Values.points(Compass.measure(cfg, null), "perimeter");
        require(overlap.size() == 9 && overlap.getFirst().equals(firstCells.getLast())
                && overlap.subList(1, 9).equals(lastCells), overlap);
        cfg.addProperty("offset", 72);
        var end = Compass.measure(cfg, null);
        require(Values.points(end, "perimeter").isEmpty() && !end.has("nextOffset"), end);
        cfg.addProperty("offset", 73);
        reject(() -> Compass.measure(cfg, null), "offset exceeds");
    }

    private static Set<BlockPos> expectedRim() {
        int[] octant = {13, 13, 13, 13, 12, 12, 12, 11, 10, 9};
        var result = new HashSet<BlockPos>();
        for (int z = 0; z < octant.length; z++) {
            for (int sx = -1; sx <= 1; sx += 2) {
                for (int sz = -1; sz <= 1; sz += 2) {
                    result.add(new BlockPos(sx * octant[z], -2, sz * z));
                    result.add(new BlockPos(sx * z, -2, sz * octant[z]));
                }
            }
        }
        return result;
    }

    private static void limits() {
        String valid = "'mode':'compass','direction':'up','points':[[0,0,0],[1,0,0]]";
        reject(() -> Compass.measure(config("{" + valid + ",'limit':8}"), null), "parameter: limit");
        reject(() -> Compass.measure(config("{" + valid + ",'offset':-1}"), null), "offset");
        reject(() -> Compass.measure(config("{" + valid + ",'offset':0.5}"), null), "offset");
        reject(() -> Compass.measure(config("{'mode':'compass','points':[[0,0,0],[0,0,0]]}"), null), "direction");
        reject(() -> Compass.measure(config("{'mode':'compass','direction':'bad','points':[[0,0,0],[0,0,0]]}"), null),
                "direction");
        reject(() -> Compass.measure(config("{'mode':'compass','direction':'up','points':[[0,0,0]]}"), null),
                "two compass points");
        reject(() -> Compass.measure(config("{" + valid + "}"), BlockBox.of(BlockPos.ZERO, new BlockPos(1, 0, 1))),
                "entire compass");
        reject(() -> Compass.measure(config("{'mode':'compass','direction':'up','points':[[0,0,0],[1,1,0]]}"),
                BlockBox.of(new BlockPos(-1, 0, -1), new BlockPos(1, 0, 1))), "radiusPoint");
        reject(() -> Compass.measure(
                config("{'mode':'compass','direction':'up','points':[[2147483647,0,0],[2147483646,0,0]]}"),
                null), "coordinate range");
        reject(() -> Compass.measure(
                config("{'mode':'compass','direction':'up','points':[[-2147483648,0,0],[2147483647,0,0]]}"),
                null), "radius exceeds");
    }

    private static void require(boolean condition, Object detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }
}
