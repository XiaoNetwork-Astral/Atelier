package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;

final class TerrainBrushChecks {
    private static final BlockPos P = new BlockPos(0, 64, 0);
    private static final BlockState BASALT = Blocks.BASALT.defaultBlockState();
    private static final BlockState LOG = Blocks.OAK_LOG.defaultBlockState()
            .setValue(RotatedPillarBlock.AXIS, Direction.Axis.Z);
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState RED = ToolBehaviorChecks.material("red_wool");
    private static final BlockState BLUE = ToolBehaviorChecks.material("blue_wool");
    private static final BlockState WHITE = ToolBehaviorChecks.material("white_wool");

    private TerrainBrushChecks() {
    }

    static void run() {
        verify(TerrainBrushChecks::sculptNormal, TerrainBrushChecks::sculptMaskY,
                TerrainBrushChecks::sculptSourceAndDestination, TerrainBrushChecks::sculptInvert,
                TerrainBrushChecks::sculptWeights, TerrainBrushChecks::sculptDenoise,
                TerrainBrushChecks::sculptFootprint,
                TerrainBrushChecks::sculptBounds, TerrainBrushChecks::rockCutoff,
                TerrainBrushChecks::rockShape, TerrainBrushChecks::rockExtension,
                TerrainBrushChecks::rockExtensionLimit, TerrainBrushChecks::rockReject,
                TerrainBrushChecks::roughFaces, TerrainBrushChecks::roughIteration,
                TerrainBrushChecks::roughReject, TerrainBrushChecks::spreadWall,
                TerrainBrushChecks::spreadPair, TerrainBrushChecks::warpMask, TerrainBrushChecks::spreadReject);
    }

    private static Canvas local(Map<BlockPos, BlockState> initial) {
        return canvas(P.offset(-4, -4, -4), P.offset(4, 4, 4), initial);
    }

    private static void sculptNormal() {
        var initial = Map.of(P.west(), LOG);
        var cfg = sculpt(1.31, false);
        var stretched = local(initial);
        Landscape.apply(stretched, AxiomTool.SCULPT_DRAW, cfg);
        changes(stretched, Map.of(P, LOG));

        // The end voxel's coverage straddles 0.95 without changing the rounded endpoint.
        cfg.addProperty("strength", 1.28);
        var weak = local(initial);
        Landscape.apply(weak, AxiomTool.SCULPT_DRAW, cfg);
        changes(weak, Map.of());

        // Integer offsets cancel even when the three blocks are at different distances.
        var balanced = local(Map.of(P.west(2), LOG, P.east().above(), LOG, P.east().below(), LOG));
        cfg.addProperty("radius", 2);
        cfg.addProperty("strength", 2);
        Landscape.apply(balanced, AxiomTool.SCULPT_DRAW, cfg);
        changes(balanced, Map.of());

        var far = new BlockPos(20_000_000, 64, 0);
        var translated = canvas(far.offset(-2, -2, -2), far.offset(2, 2, 2), Map.of(far.west(), LOG));
        var translatedCfg = sculpt(1.31, false);
        translatedCfg.add("points", config("{\"points\":[[20000000,64,0]]}").getAsJsonArray("points"));
        Landscape.apply(translated, AxiomTool.SCULPT_DRAW, translatedCfg);
        changes(translated, Map.of(far, LOG));

        var corner = local(Map.of(P.offset(-1, -1, -1), LOG));
        Landscape.apply(corner, AxiomTool.SCULPT_DRAW, sculpt(3, false));
        changes(corner, Map.of());
    }

    private static void sculptMaskY() {
        var cfg = sculpt(1.5, false);
        cfg.addProperty("maskY", true);
        var horizontal = local(Map.of(P.west(), LOG));
        Landscape.apply(horizontal, AxiomTool.SCULPT_DRAW, cfg);
        changes(horizontal, Map.of());

        var vertical = local(Map.of(P.below(), LOG));
        Landscape.apply(vertical, AxiomTool.SCULPT_DRAW, cfg);
        changes(vertical, Map.of(P, LOG));

        // Normalizing before masking keeps only 1.5 * sqrt(1.25) / sqrt(2) of vertical reach.
        var projected = local(Map.of(P.west(), LOG, P.below(), LOG));
        projected.filter(P::equals);
        Landscape.apply(projected, AxiomTool.SCULPT_DRAW, cfg);
        changes(projected, Map.of());
    }

    private static void sculptSourceAndDestination() {
        var cfg = sculpt(1.5, false);
        cfg.addProperty("sourceMatch", "minecraft:oak_log");
        var allAirRejected = local(Map.of(P.west(), LOG));
        Landscape.apply(allAirRejected, AxiomTool.SCULPT_DRAW, cfg);
        changes(allAirRejected, Map.of());

        var preexisting = Map.of(P.west(), LOG, P, STONE);
        cfg.add("sourceMatch", config("{\"not\":\"minecraft:stone\"}"));
        var replaced = local(preexisting);
        replaced.filter(P::equals);
        Landscape.apply(replaced, AxiomTool.SCULPT_DRAW, cfg);
        changes(replaced, Map.of(P, LOG));

        var masked = local(preexisting);
        masked.filter(p -> !p.equals(P));
        Landscape.apply(masked, AxiomTool.SCULPT_DRAW, cfg);
        changes(masked, Map.of());

        // A rejected non-colliding block affects the normal but supplies no material.
        var water = Blocks.WATER.defaultBlockState();
        var filtered = local(Map.of(P.west(), LOG, P.east(), water));
        cfg.add("sourceMatch", config("{\"not\":\"minecraft:water\"}"));
        Landscape.apply(filtered, AxiomTool.SCULPT_DRAW, cfg);
        changes(filtered, Map.of());
    }

    private static void sculptInvert() {
        var cfg = sculpt(1.5, false);
        cfg.addProperty("invert", true);
        var fluid = local(Map.of(P.west(), LOG, P, Blocks.WATER.defaultBlockState()));
        Landscape.apply(fluid, AxiomTool.SCULPT_DRAW, cfg);
        changes(fluid, Map.of(P.west(), Canvas.AIR, P, Canvas.AIR));

        var initial = Map.of(P.west(), LOG, P.east(), STONE);
        var balanced = local(initial);
        Landscape.apply(balanced, AxiomTool.SCULPT_DRAW, cfg);
        changes(balanced, Map.of());

        // Rejected stone is a removal seed; the qualified log it reaches is not a seed.
        cfg.add("sourceMatch", config("{\"not\":\"minecraft:stone\"}"));
        var carved = local(initial);
        Landscape.apply(carved, AxiomTool.SCULPT_DRAW, cfg);
        changes(carved, Map.of(P.west(), Canvas.AIR));
    }

    private static void sculptWeights() {
        var c = local(Map.of(P, STONE, P.east(), LOG));
        c.filter(P.west()::equals);
        // Both lines fully cover the destination, but the nearer stone has a stronger vote.
        Landscape.apply(c, AxiomTool.SCULPT_DRAW, sculpt(2.4, false));
        changes(c, Map.of(P.west(), STONE));

        var wall = Map.of(P.west().north(), LOG, P.west(), LOG, P.west().south(), LOG,
                P.west().south().south(), LOG);
        var cfg = sculpt(1.28, false);
        var first = local(wall);
        Landscape.apply(first, AxiomTool.SCULPT_DRAW, cfg);
        changes(first, Map.of());
        var second = local(wall);
        cfg.add("points", config("{\"points\":[[0,64,1]]}").getAsJsonArray("points"));
        Landscape.apply(second, AxiomTool.SCULPT_DRAW, cfg);
        changes(second, Map.of());
        cfg.add("points", config("{\"points\":[[0,64,0],[0,64,1]]}").getAsJsonArray("points"));
        var combined = local(wall);
        Landscape.apply(combined, AxiomTool.SCULPT_DRAW, cfg);
        changes(combined, Map.of(P, LOG, P.south(), LOG));
    }

    private static void sculptDenoise() {
        var cfg = sculpt(2.5, true);
        var isolated = local(Map.of(P.west(), LOG));
        Landscape.apply(isolated, AxiomTool.SCULPT_DRAW, cfg);
        changes(isolated, Map.of());

        var cross = Map.of(P.west(), LOG, P.west().below(), LOG, P.west().above(), LOG,
                P.west().north(), LOG, P.west().south(), LOG);
        var smoothed = local(cross);
        Landscape.apply(smoothed, AxiomTool.SCULPT_DRAW, cfg);
        changes(smoothed, Map.of(P, LOG));

        cfg.addProperty("denoise", false);
        var raw = local(cross);
        Landscape.apply(raw, AxiomTool.SCULPT_DRAW, cfg);
        changes(raw, Map.of(P, LOG, P.east(), LOG));
    }

    private static void sculptFootprint() {
        var cfg = sculpt(3.5, false);
        cfg.addProperty("brush", "cuboid");
        cfg.addProperty("brushHeight", 0);
        var custom = local(Map.of(P.west(), LOG));
        Landscape.apply(custom, AxiomTool.SCULPT_DRAW, cfg);
        changes(custom, Map.of(P, LOG, P.east(), LOG));

        // The slab-shaped destination still samples its normal from the native sphere.
        cfg.addProperty("strength", 1.5);
        var slab = local(Map.of(P.below(), LOG));
        Landscape.apply(slab, AxiomTool.SCULPT_DRAW, cfg);
        changes(slab, Map.of(P, LOG));
    }

    private static void sculptBounds() {
        var clippedSample = canvas(P, P, Map.of());
        reject(() -> Landscape.apply(clippedSample, AxiomTool.SCULPT_DRAW, sculpt(1.5, false)), "in from/to");
        changes(clippedSample, Map.of());

        var cfg = sculpt(3.5, false);
        var clippedTarget = canvas(P.offset(-1, -1, -1), P.offset(1, 1, 1), Map.of(P.west(), LOG));
        Landscape.apply(clippedTarget, AxiomTool.SCULPT_DRAW, cfg);
        changes(clippedTarget, Map.of(P, LOG, P.east(), LOG));

        var unread = new Canvas(clippedTarget.area);
        CanvasExamples.appendCell(unread, P.west(), LOG);
        reject(() -> Landscape.apply(unread, AxiomTool.SCULPT_DRAW, cfg), "Unknown sculpt sample");
        changes(unread, Map.of());

        var target = P.east(2);
        var unknownTarget = new Canvas(clippedTarget.area.include(target));
        for (var p : BlockPos.betweenClosed(P.offset(-1, -1, -1), P.offset(1, 1, 1))) {
            CanvasExamples.appendCell(unknownTarget, p, p.equals(P.west()) ? LOG : Canvas.AIR);
        }
        unknownTarget.filter(p -> p.equals(P) || p.equals(target));
        reject(() -> Landscape.apply(unknownTarget, AxiomTool.SCULPT_DRAW, cfg), "Unknown sculpt target");
        changes(unknownTarget, Map.of());

        var voidTarget = local(Map.of(P.west(), LOG, target, Blocks.VOID_AIR.defaultBlockState()));
        Landscape.apply(voidTarget, AxiomTool.SCULPT_DRAW, cfg);
        changes(voidTarget, Map.of(P, LOG, P.east(), LOG));
        var voidSample = local(Map.of(P.west(), LOG, P.above(), Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> Landscape.apply(voidSample, AxiomTool.SCULPT_DRAW, cfg), "Unknown sculpt sample");
        changes(voidSample, Map.of());

        var chest = Blocks.CHEST.defaultBlockState();
        var protectedTarget = local(Map.of(P.west(), LOG, target, chest));
        reject(() -> Landscape.apply(protectedTarget, AxiomTool.SCULPT_DRAW, cfg), "block entity data");
        changes(protectedTarget, Map.of());
        var protectedSource = local(Map.of(P.west(), chest));
        reject(() -> Landscape.apply(protectedSource, AxiomTool.SCULPT_DRAW, sculpt(1.5, false)), "block entity data");
        changes(protectedSource, Map.of());
    }

    private static JsonObject sculpt(double strength, boolean denoise) {
        var cfg = config("{\"points\":[[0,64,0]],\"radius\":1}");
        cfg.addProperty("strength", strength);
        cfg.addProperty("denoise", denoise);
        return cfg;
    }

    private static void rockCutoff() {
        var inside = P.offset(7, 7, 1); // sqrt(99) / 10 is between .99 and 1.
        var edge = P.offset(10, 0, 0);
        var outside = P.offset(10, 0, 1);
        var c = canvas(P.offset(-11, -11, -11), P.offset(11, 11, 11), Map.of());
        c.filter(q -> q.equals(inside) || q.equals(edge) || q.equals(outside));
        Landscape.apply(c, AxiomTool.ROCK, config("""
                {"points":[[0,64,0]],"radius":10,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0}
                """));
        changes(c, Map.of(inside, BASALT));
    }

    private static void rockShape() {
        var line = local(Map.of());
        Landscape.apply(line, AxiomTool.ROCK, config("""
                {"points":[[-2,64,0],[2,64,0]],"radius":1,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0}
                """));
        changes(line, Map.of(P.west(2), BASALT, P.west(), BASALT, P, BASALT, P.east(), BASALT, P.east(2), BASALT));

        var diagonal = local(Map.of());
        Landscape.apply(diagonal, AxiomTool.ROCK, config("""
                {"points":[[0,64,0],[1,64,1]],"radius":1,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0}
                """));
        changes(diagonal, Map.of(P, BASALT, P.east(), BASALT, P.east().south(), BASALT));

        var eligible = P.east().above();
        var initial = Map.of(eligible.east(), STONE);
        var cfg = config("""
                {"points":[[0,64,0]],"radius":1,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":3}
                """);
        var strong = local(initial);
        strong.filter(q -> q.equals(eligible) || initial.containsKey(q));
        Landscape.apply(strong, AxiomTool.ROCK, cfg);
        changes(strong, Map.of(eligible, BASALT));

        cfg.addProperty("solidBlockInfluence", 1);
        var weak = local(initial);
        weak.filter(eligible::equals);
        Landscape.apply(weak, AxiomTool.ROCK, cfg);
        changes(weak, Map.of());

        var smooth = local(Map.of());
        Landscape.apply(smooth, AxiomTool.ROCK, config("""
                {"points":[[0,64,0]],"radius":0,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":1,"solidBlockInfluence":0}
                """));
        changes(smooth, Map.of());
    }

    private static void rockExtension() {
        var initial = Map.of(P.below(1), Blocks.WATER.defaultBlockState(), P.below(3), STONE);
        var cfg = config("""
                {"points":[[0,64,0]],"radius":0,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0,"extendToGround":true}
                """);
        var c = local(initial);
        Landscape.apply(c, AxiomTool.ROCK, cfg);
        changes(c, Map.of(P, BASALT, P.below(1), BASALT, P.below(2), BASALT));

        var masked = local(initial);
        masked.filter(q -> !q.equals(P.below(1)));
        Landscape.apply(masked, AxiomTool.ROCK, cfg);
        changes(masked, Map.of(P, BASALT));
    }

    private static void rockExtensionLimit() {
        var top = P.atY(319);
        var c = canvas(P.atY(62), top, Map.of());
        Landscape.apply(c, AxiomTool.ROCK, config("""
                {"points":[[0,319,0]],"radius":0,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0,"extendToGround":true}
                """));
        var expected = new LinkedHashMap<BlockPos, BlockState>();
        for (int y = 64; y <= 319; y++) {
            expected.put(P.atY(y), BASALT);
        }
        changes(c, expected);
    }

    private static void rockReject() {
        var c = canvas(P.below(), P, Map.of());
        var cfg = config("""
                {"points":[[0,64,0]],"radius":0,"block":"minecraft:basalt","noisiness":0,
                 "smoothingStddev":0,"solidBlockInfluence":0,"extendToGround":true}
                """);
        reject(() -> Landscape.apply(c, AxiomTool.ROCK, cfg), "in from/to");
        changes(c, Map.of());
        cfg.addProperty("solidBlockInfluence", 3.1);
        reject(() -> Landscape.apply(c, AxiomTool.ROCK, cfg), "solidBlockInfluence");
        changes(c, Map.of());
    }

    private static void roughFaces() {
        var initial = Map.of(P, LOG);
        var cfg = config("""
                {"points":[[0,64,0]],"radius":0,"ratio":1,"minFaces":1,"addBlocks":true,"removeBlocks":false}
                """);
        var c = local(initial);
        Landscape.apply(c, AxiomTool.ROUGHEN, cfg);
        changes(c,
                Map.of(P.above(), LOG, P.below(), LOG, P.north(), LOG, P.south(), LOG, P.west(), LOG, P.east(), LOG));

        var masked = local(initial);
        masked.filter(q -> !q.equals(P.west()));
        Landscape.apply(masked, AxiomTool.ROUGHEN, cfg);
        changes(masked, Map.of(P.above(), LOG, P.below(), LOG, P.north(), LOG, P.south(), LOG, P.east(), LOG));

        cfg.addProperty("ratio", 0);
        var zero = local(initial);
        Landscape.apply(zero, AxiomTool.ROUGHEN, cfg);
        changes(zero, Map.of());

        cfg.addProperty("ratio", 1);
        cfg.addProperty("minFaces", 6);
        cfg.addProperty("addBlocks", false);
        cfg.addProperty("removeBlocks", true);
        var eroded = local(initial);
        Landscape.apply(eroded, AxiomTool.ROUGHEN, cfg);
        changes(eroded, Map.of(P, Canvas.AIR));
    }

    private static void roughIteration() {
        var c = local(Map.of(P.below(), STONE, P.north(), STONE, P.east().below(), STONE));
        c.filter(q -> q.equals(P) || q.equals(P.east()));
        // P starts with two solid faces, its east neighbor with one. Only after P grows may the east grow.
        Landscape.apply(c, AxiomTool.ROUGHEN, config("""
                {"points":[[0,63,0],[1,63,0],[0,64,-1]],"radius":0,"ratio":1,"minFaces":2,
                 "sourceMatch":"minecraft:stone","addBlocks":true,"removeBlocks":false}
                """));
        changes(c, Map.of(P, STONE, P.east(), STONE));
    }

    private static void roughReject() {
        var c = canvas(P.offset(-3, -3, -3), P.offset(3, 3, 3), Map.of(P, Blocks.CHEST.defaultBlockState()),
                Map.of(P, Canvas.ENTITY_PRESENT));
        var cfg = config("""
                {"points":[[0,64,0]],"radius":0,"ratio":1,"addBlocks":true,"removeBlocks":false}
                """);
        reject(() -> Landscape.apply(c, AxiomTool.ROUGHEN, cfg), "block entity data");
        changes(c, Map.of());
    }

    private static void spreadWall() {
        var initial = Map.of(P, RED, P.east(), BLUE, P.east(2), RED, P.east(3), BLUE, P.east(4), BLUE,
                P.east(5), RED, P.east(6), BLUE, P.east(7), BLUE, P.east(8), WHITE);
        var c = canvas(P.offset(-2, -2, -2), P.offset(10, 2, 2), initial);
        var cfg = config("""
                {"points":[[0,64,0],[7,64,0]],"radius":0,"mode":"spread","seed":17,"distance":4,"falloff":true}
                """);
        Landscape.apply(c, AxiomTool.BLEND, cfg);
        var wall = c.changed(c.area);
        for (var entry : wall.entrySet()) {
            if (!initial.containsKey(entry.getKey()) || entry.getKey().equals(P.east(8))
                    || entry.getValue() != RED && entry.getValue() != BLUE) {
                throw new AssertionError("Spread copied an outside material or edited off the wall: " + entry);
            }
        }
        int red = 0;
        int blue = 0;
        for (int x = 0; x < 8; x++) {
            var state = c.result(P.east(x));
            red += state == RED ? 1 : 0;
            blue += state == BLUE ? 1 : 0;
        }
        if (red != 3 || blue != 5 || c.result(P.east(8)) != WHITE) {
            throw new AssertionError("Spread did not conserve the three red and five blue wall states");
        }
        var replay = canvas(P.offset(-2, -2, -2), P.offset(10, 2, 2), initial);
        Landscape.apply(replay, AxiomTool.BLEND, cfg);
        changes(replay, wall);
    }

    private static void spreadPair() {
        var first = P.south();
        var second = first.east();
        var yLog = Blocks.OAK_LOG.defaultBlockState();
        var initial = Map.of(first, yLog, second, LOG, second.east(), WHITE);
        var cfg = config("""
                {"points":[[0,64,0]],"radius":1,"mode":"spread","seed":0,"distance":1,"falloff":true}
                """);
        // Both ends are at the edge. For seed 0 the first distance draw requests the only one-block partner.
        var c = local(initial);
        Landscape.apply(c, AxiomTool.BLEND, cfg);
        changes(c, Map.of(first, LOG, second, yLog));

        var masked = local(initial);
        masked.filter(first::equals);
        Landscape.apply(masked, AxiomTool.BLEND, cfg);
        changes(masked, Map.of());

        var sourceMasked = local(initial);
        cfg.addProperty("sourceMatch", "minecraft:oak_log[axis=z]");
        Landscape.apply(sourceMasked, AxiomTool.BLEND, cfg);
        changes(sourceMasked, Map.of());
        cfg.remove("sourceMatch");
        cfg.addProperty("spreadPower", .009);
        var weak = local(initial);
        Landscape.apply(weak, AxiomTool.BLEND, cfg);
        changes(weak, Map.of());
    }

    private static void warpMask() {
        var c = local(Map.of(P, RED, P.east(), BLUE, P.east(2), WHITE));
        c.filter(P::equals);
        Landscape.apply(c, AxiomTool.BLEND, config("""
                {"points":[[0,64,0],[1,64,0]],"radius":0,"mode":"warp","distance":2,"seed":37,
                 "sourceMatch":"minecraft:blue_wool"}
                """));
        changes(c, Map.of(P, BLUE));
    }

    private static void spreadReject() {
        var c = canvas(P.offset(-2, -2, -2), P.offset(3, 2, 2),
                Map.of(P, RED, P.east(), Blocks.CHEST.defaultBlockState()), Map.of(P.east(), Canvas.ENTITY_PRESENT));
        var cfg = config("""
                {"points":[[0,64,0],[1,64,0]],"radius":0,"mode":"spread","seed":0,"distance":1}
                """);
        reject(() -> Landscape.apply(c, AxiomTool.BLEND, cfg), "block entity data");
        changes(c, Map.of());
    }
}
