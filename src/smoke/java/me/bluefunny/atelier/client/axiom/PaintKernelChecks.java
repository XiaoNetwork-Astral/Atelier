package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.HashMap;
import java.util.Map;

import com.moulberry.axiom.block_maps.FamilyMap;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import me.bluefunny.atelier.axiom.AxiomTool;

final class PaintKernelChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GRANITE = Blocks.GRANITE.defaultBlockState();
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState DIAMOND = Blocks.DIAMOND_BLOCK.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();

    private PaintKernelChecks() {
    }

    static void run() {
        CanvasExamples.verify(
                PaintKernelChecks::diagonal,
                PaintKernelChecks::freehandAir,
                PaintKernelChecks::coatings,
                PaintKernelChecks::surfaceReads,
                PaintKernelChecks::materials,
                PaintKernelChecks::selectedPaint,
                PaintKernelChecks::registeredFamilies,
                PaintKernelChecks::clipboard,
                PaintKernelChecks::noise,
                PaintKernelChecks::gradients,
                PaintKernelChecks::cracks);
    }

    private static BlockPos p(int x, int z) {
        return new BlockPos(x, 64, z);
    }

    private static Canvas exposed(BlockPos min, BlockPos max, Map<BlockPos, BlockState> blocks) {
        return canvas(min.offset(-1, -1, -1), max.offset(1, 1, 1), blocks);
    }

    private static void surfaceReads() {
        var a = p(0, 0);
        var b = a.east();
        var stroke = config("{points:[[0,64,0]],radius:0,block:'gold_block'}");
        var edge = canvas(a, a, Map.of(a, STONE));
        String unknown = "Unknown surface neighbor";
        reject(() -> Paint.apply(edge, AxiomTool.PAINTER, stroke), unknown);
        reject(() -> Paint.apply(edge, AxiomTool.NOISE_PAINTER,
                config("{points:[[0,64,0]],radius:0,block:'gold_block',noiseMode:'white',thresholds:[1]}")), unknown);
        reject(() -> CellCondition.compile(edge, config("{surface:false}")).test(a), unknown);
        changes(edge, Map.of());

        var clipped = canvas(a, b, Map.of(a, STONE, b, STONE));
        reject(() -> Paint.apply(clipped, AxiomTool.GRADIENT_PAINTER, config("{points:[[0,64,0]],radius:0,"
                + "start:[0,64,0],end:[1,64,0],palette:['gold_block','diamond_block']}")), unknown);
        changes(clipped, Map.of());

        var partial = new Canvas(BlockBox.of(a, b));
        CanvasExamples.appendCell(partial, a, STONE);
        reject(() -> Paint.apply(partial, AxiomTool.PAINTER, stroke), unknown);
        changes(partial, Map.of());
        CanvasExamples.appendCell(partial, b, Canvas.AIR);
        if (!CellCondition.compile(partial, config("{surface:true}")).test(a)) {
            throw new AssertionError("An observed open face must decide surface even at a page boundary");
        }
        Paint.apply(partial, AxiomTool.PAINTER, stroke);
        changes(partial, Map.of(a, GOLD));

        var blocked = canvas(a.offset(-1, -1, -1), a.offset(1, 1, 1), Map.of(a, STONE, a.north(), STONE,
                a.south(), STONE, a.west(), STONE, a.above(), STONE, a.below(), STONE,
                b, Blocks.VOID_AIR.defaultBlockState()));
        reject(() -> Paint.apply(blocked, AxiomTool.PAINTER, stroke), unknown);
        changes(blocked, Map.of());

        // Only b has a known open face. The excluded cell must not require any extra reads.
        var selected = canvas(a, b.east(), Map.of(a, STONE, b, STONE));
        selected.filter(b::equals);
        Paint.apply(selected, AxiomTool.PAINTER,
                config("{points:[[0,64,0],[1,64,0]],radius:0,block:'gold_block'}"));
        changes(selected, Map.of(b, GOLD));
        stroke.addProperty("surface", false);
        Paint.apply(edge, AxiomTool.PAINTER, stroke);
        changes(edge, Map.of(a, GOLD));
    }

    private static void diagonal() {
        var a = p(0, 0);
        var b = p(1, 1);
        var forwardMiddle = p(1, 0);
        var reverseMiddle = p(0, 1);
        var input = Map.of(a, DIRT, b, DIRT, forwardMiddle, DIRT, reverseMiddle, DIRT);
        var forward = exposed(a, b, input);
        var reverse = exposed(a, b, input);
        Paint.apply(forward, AxiomTool.PAINTER,
                config("{'points':[[0,64,0],[1,64,1]],'radius':0,'palette':['gold_block','diamond_block']}"));
        Paint.apply(reverse, AxiomTool.PAINTER,
                config("{'points':[[1,64,1],[0,64,0]],'radius':0,'block':'gold_block'}"));
        changes(forward, Map.of(a, GOLD, forwardMiddle, GOLD, b, GOLD));
        changes(reverse, Map.of(a, GOLD, reverseMiddle, GOLD, b, GOLD));

        var endpoint = exposed(a, b, input);
        Paint.apply(endpoint, AxiomTool.GRADIENT_PAINTER, config("{'points':[[1,64,1],[0,64,0]],'radius':0,"
                + "'start':[0,64,0],'end':[1,64,1],'palette':['stone','granite']}"));
        changes(endpoint, Map.of(a, STONE, reverseMiddle, GRANITE, b, GRANITE));

        var nativeGradient = exposed(p(-2, -2), b, input);
        Paint.apply(nativeGradient, AxiomTool.GRADIENT_PAINTER, config("{'points':[[1,64,1],[0,64,0]],'radius':0,"
                + "'start':[-2,64,-2],'end':[-1,64,-1],'palette':['stone','granite'],'gradientInterpolation':1}"));
        changes(nativeGradient, Map.of(a, GRANITE, reverseMiddle, GRANITE, b, GRANITE));
    }

    private static void freehandAir() {
        var start = p(0, 0);
        var end = p(4, 0);
        var input = Map.of(p(1, 0), Blocks.CAVE_AIR.defaultBlockState(), p(2, 0),
                Blocks.VOID_AIR.defaultBlockState(), p(3, 0), WATER, end, DIRT);
        var erase = canvas(start, end, input);
        Paint.apply(erase, AxiomTool.FREEHAND_DRAW,
                config("{points:[[0,64,0],[4,64,0]],radius:0,block:'air'}"));
        changes(erase, Map.of(p(3, 0), Canvas.AIR, end, Canvas.AIR));

        var draw = canvas(start, end, input);
        Paint.apply(draw, AxiomTool.FREEHAND_DRAW,
                config("{points:[[0,64,0],[4,64,0]],radius:0,block:'gold_block'}"));
        changes(draw, Map.of(start, GOLD, p(1, 0), GOLD, p(3, 0), GOLD, end, GOLD));
    }

    private static void coatings() {
        var center = p(0, 0);
        var min = new BlockPos(-1, 63, -1);
        var max = new BlockPos(2, 65, 1);
        var under = center.below();
        var north = center.north();
        var input = Map.of(center, STONE, under, STONE, center.above(), STONE, north, STONE,
                center.south(), STONE, center.west(), STONE, center.east(), STONE, p(2, 0), WATER);
        var coated = canvas(min, max, input);
        Paint.apply(coated, AxiomTool.PAINTER,
                config("{'points':[[0,64,0],[2,64,0]],'radius':0,'block':'gold_block'}"));
        changes(coated, Map.of(center.east(), GOLD));

        var unsheltered = new HashMap<>(input);
        unsheltered.put(north, WATER);
        var exposed = canvas(min, max, unsheltered);
        Paint.apply(exposed, AxiomTool.PAINTER,
                config("{'points':[[0,64,0]],'radius':0,'block':'gold_block','sourceMatch':'stone'}"));
        changes(exposed, Map.of(center, GOLD));

        var interior = canvas(min, max, input);
        Paint.apply(interior, AxiomTool.PAINTER,
                config("{'points':[[0,64,0],[2,64,0]],'radius':0,'block':'gold_block','surface':false}"));
        changes(interior, Map.of(center, GOLD, center.east(), GOLD));
    }

    private static void materials() {
        var a = p(0, 0);
        var b = p(1, 0);
        var c = p(2, 0);
        var drawn = exposed(a, c, Map.of(a, STONE, b, STONE, c, STONE));
        Paint.apply(drawn, AxiomTool.PAINTER, config("{'points':[[0,64,0],[2,64,0]],'radius':0,'mode':'random',"
                + "'palette':['gold_block','diamond_block'],'probabilities':[1,3],'seed':0}"));
        // Java's seed-zero first three draws are approximately .731, .241 and .637; the split is .25.
        changes(drawn, Map.of(a, DIAMOND, b, GOLD, c, DIAMOND));

        var left = p(-2, 0);
        var radial = exposed(left, c, Map.of(left, DIRT, a, DIRT, c, DIRT));
        Paint.apply(radial, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':2,'mode':'gradient',"
                + "'palette':['gold_block','diamond_block']}"));
        changes(radial, Map.of(left, DIAMOND, a, GOLD, c, DIAMOND));

        var log = Canvas.state("oak_log[axis=x]");
        var other = Canvas.state("spruce_log[axis=x]");
        var copied = exposed(a, a, Map.of(a, log));
        Paint.apply(copied, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'block':'spruce_log[axis=z]','copyProperties':true}"));
        changes(copied, Map.of(a, other));
        var family = exposed(a, a, Map.of(a, log));
        Paint.apply(family, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'block':'spruce_planks','typeReplace':true,'copyProperties':true}"));
        // The registered family differs by game version; a missing log variant must never flatten to planks.
        var spruce = FamilyMap.getFamilyForBase(Blocks.SPRUCE_PLANKS);
        if (spruce != null && FamilyMap.typeReplace(log, spruce, a, exposed(a, a, Map.of(a, log))) != null) {
            changes(family, Map.of(a, other));
        } else {
            unmapped(family);
        }
        var stairs = exposed(a, a, Map.of(a, Canvas.state("oak_stairs[facing=east,half=top]")));
        Paint.apply(stairs, AxiomTool.PAINTER,
                config("{points:[[0,64,0]],radius:0,block:'spruce_planks',typeReplace:true}"));
        changes(stairs, Map.of(a, Canvas.state("spruce_stairs[facing=east,half=top]")));
        var carpet = exposed(a, a, Map.of(a, ToolBehaviorChecks.material("red_carpet")));
        Paint.apply(carpet, AxiomTool.PAINTER,
                config("{points:[[0,64,0]],radius:0,block:'white_wool',typeReplace:true}"));
        changes(carpet, Map.of(a, ToolBehaviorChecks.material("white_carpet")));
        var unavailable = exposed(a, a, Map.of(a, log));
        Paint.apply(unavailable, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'block':'gold_block','typeReplace':true,'copyProperties':true}"));
        unmapped(unavailable);

        reject(() -> Paint.apply(drawn, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'mode':'gradient','block':'gold_block'}")), "at least two materials");
        reject(() -> Paint.apply(drawn, AxiomTool.PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'mode':'random','palette':['gold_block','diamond_block'],'probabilities':[0,0]}")), "positive");
    }

    private static void selectedPaint() {
        var a = p(0, 0);
        var b = p(1, 0);
        var input = Map.of(a, ToolBehaviorChecks.material("red_carpet"), b, ToolBehaviorChecks.material("red_carpet"));
        String stroke = "points:[[0,64,0],[1,64,0]],radius:0,typeReplace:true";
        var painter = exposed(a, b, input);
        painter.filter(a::equals);
        Paint.apply(painter, AxiomTool.PAINTER, config("{" + stroke + ",block:'gold_block'}"));
        unmapped(painter);

        var noise = exposed(a, b, input);
        noise.filter(a::equals);
        Paint.apply(noise, AxiomTool.NOISE_PAINTER,
                config("{" + stroke + ",block:'gold_block',noiseMode:'white',thresholds:[1]}"));
        unmapped(noise);

        String gradient = "{" + stroke + ",start:[0,64,0],end:[1,64,0],palette:['gold_block','diamond_block']";
        var nearest = exposed(a, b, input);
        nearest.filter(a::equals);
        Paint.apply(nearest, AxiomTool.GRADIENT_PAINTER, config(gradient + "}"));
        unmapped(nearest);
        var interpolated = exposed(a, b, input);
        interpolated.filter(a::equals);
        Paint.apply(interpolated, AxiomTool.GRADIENT_PAINTER, config(gradient + ",gradientInterpolation:1}"));
        unmapped(interpolated);
    }

    private static void registeredFamilies() {
        var wool = p(0, 0);
        var carpet = p(1, 0);
        var stone = p(2, 0);
        var input = Map.of(wool, ToolBehaviorChecks.material("red_wool"), carpet,
                ToolBehaviorChecks.material("red_carpet"),
                stone, STONE);
        var mapped = canvas(wool, stone, input);
        RegionOperation.apply(mapped, AxiomTool.TYPE_REPLACE, config("{match:'red_wool',block:'white_wool'}"));
        changes(mapped, Map.of(wool, ToolBehaviorChecks.material("white_wool"),
                carpet, ToolBehaviorChecks.material("white_carpet")));

        var sourceVariant = canvas(wool, stone, input);
        RegionOperation.apply(sourceVariant, AxiomTool.TYPE_REPLACE, config("{match:'red_carpet',block:'white_wool'}"));
        unmapped(sourceVariant);
        var targetVariant = canvas(wool, stone, input);
        RegionOperation.apply(targetVariant, AxiomTool.TYPE_REPLACE, config("{match:'red_wool',block:'white_carpet'}"));
        unmapped(targetVariant, 2);
        var air = canvas(wool, stone, input);
        RegionOperation.apply(air, AxiomTool.TYPE_REPLACE, config("{match:'red_wool',block:'air'}"));
        unmapped(air, 2);
        var metal = canvas(wool, stone, input);
        RegionOperation.apply(metal, AxiomTool.TYPE_REPLACE, config("{match:'stone',block:'gold_block'}"));
        unmapped(metal);
    }

    private static void unmapped(Canvas c) {
        unmapped(c, 1);
    }

    private static void unmapped(Canvas c, int expected) {
        changes(c, Map.of());
        if (c.report() == null || !c.report().has("unmappedVariants")
                || c.report().get("unmappedVariants").getAsInt() != expected) {
            throw new AssertionError("Expected " + expected + " unmapped family cells: " + c.report());
        }
    }

    private static void clipboard() {
        var a = p(-1, 0);
        var b = p(0, 0);
        var c = p(1, 0);
        var first = p(6, 3);
        var second = p(7, 3);
        var input = Map.of(a, DIRT, b, DIRT, c, DIRT, first, STONE, second, GRANITE);
        String template = "'radius':0,'mode':'clipboard','source':{'from':[6,64,3],'to':[7,64,3]}";
        var forward = exposed(a, second, input);
        Paint.apply(forward, AxiomTool.PAINTER, config("{'points':[[-1,64,0],[1,64,0]]," + template + "}"));
        changes(forward, Map.of(a, GRANITE, b, STONE, c, GRANITE));
        var reverse = exposed(a, second, input);
        Paint.apply(reverse, AxiomTool.PAINTER, config("{'points':[[1,64,0],[-1,64,0]]," + template + "}"));
        changes(reverse, Map.of(a, GRANITE, b, STONE, c, GRANITE));
        var sparse = exposed(a, second, Map.of(a, DIRT, b, DIRT, c, DIRT, first, STONE));
        Paint.apply(sparse, AxiomTool.PAINTER, config("{'points':[[-1,64,0],[1,64,0]]," + template + "}"));
        changes(sparse, Map.of(b, STONE));
        var filtered = exposed(a, second, input);
        filtered.filter(q -> !q.equals(c));
        Paint.apply(filtered, AxiomTool.PAINTER,
                config("{'points':[[-1,64,0],[1,64,0]],'sourceMatch':'granite'," + template + "}"));
        changes(filtered, Map.of(a, GRANITE));
    }

    private static void noise() {
        var a = p(0, 0);
        var b = p(0, 1);
        var c = p(0, 2);
        var upper = a.above();
        var input = Map.of(a, DIRT, b, DIRT, c, DIRT, upper, DIRT);
        var threshold = exposed(a, c.above(), input);
        Paint.noisePaint(threshold, config("{'points':[[0,65,0],[0,64,0],[0,64,2]],'radius':0,"
                + "'palette':['stone','granite'],'noiseMode':'threshold','probabilities':[0.25,0.25],"
                + "'threeDimensional':false}"), (x, y, z) -> {
                    if (x != .5f || y != 0 || z != .5f && z != 1.5f && z != 2.5f) {
                        throw new AssertionError("Expected projected block-center sampling");
                    }
                    return z == .5f ? .25f : z == 1.5f ? .5f : .51f;
                });
        changes(threshold, Map.of(a, STONE, upper, STONE, b, GRANITE));

        var estimated = exposed(a, c, Map.of(a, DIRT, b, DIRT, c, DIRT));
        Paint.noisePaint(estimated, config("{'points':[[0,64,0],[0,64,2]],'radius':0,'block':'stone'}"),
                (x, y, z) -> x == .5f && y == 64.5f && z == 2.5f ? .4f : .125f);
        changes(estimated, Map.of(a, STONE, b, STONE));

        var nativeField = exposed(a, c.above(), input);
        Paint.apply(nativeField, AxiomTool.NOISE_PAINTER, config("{'points':[[0,65,0],[0,64,0],[0,64,2]],"
                + "'radius':0,'block':'stone','thresholds':[1],'threeDimensional':false,'scale':[8,3,17]}"));
        changes(nativeField, Map.of(a, STONE, b, STONE, c, STONE, upper, STONE));

        var all = new HashMap<BlockPos, BlockState>();
        for (int z = -32; z <= 32; z++) {
            all.put(p(0, z), DIRT);
            all.put(p(0, z).above(2), DIRT);
        }
        var projected = exposed(p(0, -32), p(0, 32).above(2), all);
        Paint.apply(projected, AxiomTool.NOISE_PAINTER, config("{'points':[[0,64,-32],[0,64,32],[0,66,32],"
                + "[0,66,-32]],'radius':0,'palette':['stone','granite'],'thresholds':[0.5,1],"
                + "'threeDimensional':false,'scale':[8,3,17]}"));
        var map = projected.changed(projected.area);
        if (!map.keySet().equals(all.keySet()) || !map.containsValue(STONE) || !map.containsValue(GRANITE)) {
            throw new AssertionError("Planar Simplex must sample varying Z and leave the air between rows unchanged");
        }
        for (int z = -32; z <= 32; z++) {
            if (map.get(p(0, z)) != map.get(p(0, z).above(2))) {
                throw new AssertionError("Planar Simplex changed across Y at Z=" + z);
            }
        }

        reject(() -> Paint.apply(nativeField, AxiomTool.NOISE_PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'palette':['stone','granite'],'noiseMode':'threshold','probabilities':[0.5,0.6]}")), "at most one");
        reject(() -> Paint.apply(nativeField, AxiomTool.NOISE_PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'palette':['stone','granite'],'thresholds':[0.5,0.25]}")), "ascending thresholds");
    }

    private static void gradients() {
        var min = p(-1, 0);
        var max = p(5, 3);
        var input = Map.of(p(-1, 0), DIRT, p(0, 0), DIRT, p(2, 0), DIRT, p(4, 0), DIRT, p(5, 0), DIRT,
                p(0, 3), DIRT, p(2, 3), DIRT, p(3, 3), DIRT, p(4, 3), DIRT);
        String args = "'start':[0,64,0],'end':[4,64,0],'radius':0,'palette':['stone','granite'],"
                + "'points':[[-1,64,0],[5,64,0],[5,64,3],[0,64,3]]";
        var plane = exposed(min, max, input);
        Paint.apply(plane, AxiomTool.GRADIENT_PAINTER, config("{" + args + "}"));
        changes(plane, Map.of(p(-1, 0), STONE, p(0, 0), STONE, p(2, 0), GRANITE, p(4, 0), GRANITE,
                p(5, 0), GRANITE, p(0, 3), STONE, p(2, 3), GRANITE, p(3, 3), GRANITE, p(4, 3), GRANITE));
        var truncated = exposed(min, max, input);
        Paint.apply(truncated, AxiomTool.GRADIENT_PAINTER,
                config("{" + args + ",'clampToEdge':true,'gradientWeights':[3,1]}"));
        changes(truncated, Map.of(p(0, 0), STONE, p(2, 0), STONE, p(4, 0), GRANITE,
                p(0, 3), STONE, p(2, 3), STONE, p(3, 3), GRANITE, p(4, 3), GRANITE));

        var a = p(4, 0);
        var b = p(4, 2);
        String segment = "'points':[[4,64,0],[4,64,2]],'start':[0,64,0],'end':[4,64,0],'radius':0,'block':'stone'";
        var radial = exposed(p(0, 0), b, Map.of(a, DIRT, b, DIRT));
        Paint.apply(radial, AxiomTool.GRADIENT_PAINTER, config("{" + segment + ",'gradientShape':'radial'}"));
        changes(radial, Map.of(a, GRANITE, b, GRANITE));
        var cylinder = exposed(p(0, 0), b, Map.of(a, DIRT, b, DIRT));
        Paint.apply(cylinder, AxiomTool.GRADIENT_PAINTER, config("{" + segment + ",'gradientShape':'cylinder'}"));
        changes(cylinder, Map.of(a, STONE, b, GRANITE));

        var air = exposed(p(0, 0), a, Map.of(p(0, 0), DIRT, a, DIRT));
        Paint.apply(air, AxiomTool.GRADIENT_PAINTER, config("{'points':[[0,64,0],[4,64,0]],'radius':0,"
                + "'start':[0,64,0],'end':[4,64,0],'block':'air'}"));
        changes(air, Map.of(p(0, 0), Canvas.AIR, a, GRANITE));
        reject(() -> Paint.apply(air, AxiomTool.GRADIENT_PAINTER, config("{'points':[[0,64,0]],'radius':0,"
                + "'start':[0,64,0],'end':[0,64,0],'block':'air'}")), "different gradient endpoints");

        var middle = p(12, 0);
        var linear = exposed(p(0, 0), p(20, 0), Map.of(middle, DIRT));
        var smooth = exposed(p(0, 0), p(20, 0), Map.of(middle, DIRT));
        String dither = "'points':[[12,64,0]],'radius':0,'start':[0,64,0],'end':[20,64,0],"
                + "'palette':['stone','granite'],'gradientWeights':[1,1],'seed':0,'gradientInterpolation':";
        // Between .25 and .75, t=.6 gives p=.7 or .784; the first seed-zero draw is about .731.
        Paint.apply(linear, AxiomTool.GRADIENT_PAINTER, config("{" + dither + "1}"));
        Paint.apply(smooth, AxiomTool.GRADIENT_PAINTER, config("{" + dither + "2}"));
        changes(linear, Map.of(middle, STONE));
        changes(smooth, Map.of(middle, GRANITE));
    }

    private static void cracks() {
        var min = p(0, -96);
        var max = p(4, 96);
        var input = new HashMap<BlockPos, BlockState>();
        for (int z = -96; z <= 96; z++) {
            input.put(p(0, z), STONE);
            input.put(p(4, z), STONE);
        }
        String stroke = "'points':[[0,64,-96],[0,64,96],[4,64,96],[4,64,-96]],'radius':0";
        var spatial = canvas(min, max, input);
        Paint.apply(spatial, AxiomTool.SHATTER, config("{" + stroke + "}"));
        var spatialCracks = spatial.changed(spatial.area);
        if (spatialCracks.isEmpty() || spatialCracks.size() >= input.size()
                || !input.keySet().containsAll(spatialCracks.keySet())
                || spatialCracks.values().stream().anyMatch(state -> state != Canvas.AIR)) {
            throw new AssertionError("Default 3D shatter must clean only a proper subset of the solid cells");
        }

        String line = stroke + ",'axis':'x'";
        var erased = canvas(min, max, input);
        Paint.apply(erased, AxiomTool.SHATTER, config("{" + line + "}"));
        var cleared = erased.changed(erased.area);
        if (cleared.isEmpty() || cleared.size() == input.size()) {
            throw new AssertionError("Default shatter must crack, not skip or erase the whole fixture");
        }
        var explicit = canvas(min, max, input);
        Paint.apply(explicit, AxiomTool.SHATTER, config("{" + line + ",'scale':8,'width':1}"));
        var colored = canvas(min, max, input);
        Paint.apply(colored, AxiomTool.SHATTER, config("{" + line + ",'block':'gold_block'}"));
        var painted = colored.changed(colored.area);
        if (!cleared.equals(explicit.changed(explicit.area)) || !cleared.keySet().equals(painted.keySet())) {
            throw new AssertionError("Explicit defaults and material replacement must preserve the crack footprint");
        }
        for (var entry : cleared.entrySet()) {
            var q = entry.getKey();
            if (!input.containsKey(q) || entry.getValue() != Canvas.AIR || painted.get(q) != GOLD) {
                throw new AssertionError("Shatter changed an air cell or used the wrong output state: " + q);
            }
            var other = p(q.getX() == 0 ? 4 : 0, q.getZ());
            if (!cleared.containsKey(other)) {
                throw new AssertionError("X-projected shatter disagrees at the same Y/Z: " + q);
            }
        }

        var wide = canvas(p(0, 0), p(3, 0), Map.of(p(0, 0), DIRT, p(1, 0), WATER, p(3, 0), STONE));
        Paint.apply(wide, AxiomTool.SHATTER, config("{'points':[[0,64,0],[3,64,0]],'radius':0,"
                + "'scale':1,'width':100,'axis':'y','block':'gold_block'}"));
        changes(wide, Map.of(p(0, 0), GOLD, p(1, 0), GOLD, p(3, 0), GOLD));
        var masked = canvas(p(0, 0), p(3, 0), Map.of(p(0, 0), DIRT, p(1, 0), WATER, p(3, 0), STONE));
        Paint.apply(masked, AxiomTool.SHATTER, config("{'points':[[0,64,0],[3,64,0]],'radius':0,"
                + "'scale':1,'width':100,'axis':'z','sourceMatch':'stone'}"));
        changes(masked, Map.of(p(3, 0), Canvas.AIR));
        reject(() -> Paint.apply(masked, AxiomTool.SHATTER,
                config("{'points':[[0,64,0]],'radius':0,'scale':0}")), "scale");
    }
}
