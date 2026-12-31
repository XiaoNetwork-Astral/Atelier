package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.verify;

import java.util.LinkedHashMap;
import java.util.Map;

import com.moulberry.axiom.tools.shape.ShapeCalculation;

import org.joml.Quaternionf;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.client.AtelierClient;

final class GeometryChecks {
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();
    private static final BlockState BEDROCK = Blocks.BEDROCK.defaultBlockState();
    private static final BlockState Z_LOG = Blocks.OAK_LOG.defaultBlockState()
            .setValue(BlockStateProperties.AXIS, Direction.Axis.Z);
    private static final String SPHERE = "'type':'sphere','center':[-3,10,-4],'size':[5,5,5],'block':'gold_block'";
    private static final String TEXT = "'at':[100,20,-4],'text':'HLg','block':'bedrock','size':24";

    private GeometryChecks() {
    }

    static void run() {
        verify(GeometryChecks::textFrame, GeometryChecks::textDirections, GeometryChecks::textFancyStairs,
                GeometryChecks::textFancySlabs, GeometryChecks::textRejection, GeometryChecks::evenCuboid,
                GeometryChecks::shapePose, GeometryChecks::sphereLayers, GeometryChecks::foundation,
                GeometryChecks::shapeRejection, GeometryChecks::fusionRejection, GeometryChecks::fusionChamfer,
                GeometryChecks::fusionPredicate, GeometryChecks::fusionSymmetry, GeometryChecks::fusionCutoff,
                GeometryChecks::fusionPlacement,
                GeometryChecks::planarProfiles, GeometryChecks::planarRotation,
                GeometryChecks::planarSpiral, GeometryChecks::planarFoundation, GeometryChecks::planarRejection,
                GeometryChecks::pathLines, GeometryChecks::pixelMaterials,
                GeometryChecks::pathTaper, GeometryChecks::pathPointControls, GeometryChecks::pathRejection,
                GeometryChecks::modellingGrid, GeometryChecks::modellingTriangle, GeometryChecks::stripAndFan,
                GeometryChecks::bezierGrid,
                GeometryChecks::modellingRejection);
    }

    private static void textFrame() {
        var origin = p(100, 20, -4);
        var first = p(2, -2, 3);
        var last = p(11, 4, 3);
        var x = Geometry.TextFrame.between(origin, first, last, Direction.EAST, Direction.WEST);
        var z = Geometry.TextFrame.between(origin, first, last, Direction.EAST, Direction.NORTH);
        if (!x.project(first).equals(p(100, 18, -4)) || !x.project(last).equals(p(91, 24, -4))
                || !z.project(first).equals(p(100, 18, -4)) || !z.project(last).equals(p(100, 24, -13))) {
            throw new AssertionError(
                    "A ten-cell text frame must advance from the anchor without shifting its baseline");
        }
    }

    private static void textDirections() {
        var west = empty(54, 0, -50, 146, 45, 42);
        apply(west, AxiomTool.TEXT, TEXT + ",'direction':'west','useFullBlocks':false");
        var actual = west.changed(west.area);
        if (actual.isEmpty() || actual.keySet().stream().map(BlockPos::getX).max(Integer::compare).orElseThrow() != 100
                || actual.keySet().stream().map(BlockPos::getX).distinct().count() < 2
                || actual.keySet().stream().map(BlockPos::getY).distinct().count() < 2
                || actual.keySet().stream().anyMatch(q -> q.getZ() != -4)
                || actual.values().stream().anyMatch(state -> !state.equals(BEDROCK))) {
            throw new AssertionError("Expected the built-in glyph in the X/Y plane, ending at X=100: " + actual);
        }
        var full = empty(54, 0, -50, 146, 45, 42);
        apply(full, AxiomTool.TEXT, TEXT + ",'direction':'west','useFullBlocks':true");
        changes(full, actual);
        if (west.report() == null || !west.report().has("fullBlockFallback")
                || west.report().get("fullBlockFallback").getAsInt() != 1 || full.report() != null) {
            throw new AssertionError("Unmapped bedrock must report fallback; explicitly full blocks must not");
        }

        var north = empty(54, 0, -50, 146, 45, 42);
        apply(north, AxiomTool.TEXT, TEXT + ",'direction':'north'");
        var rotated = new LinkedHashMap<BlockPos, BlockState>();
        actual.forEach((q, s) -> rotated.put(p(100, q.getY(), q.getX() - 104), BEDROCK));
        changes(north, rotated);
        if (north.report() == null || !north.report().has("fullBlockFallback")
                || north.report().get("fullBlockFallback").getAsInt() != 1) {
            throw new AssertionError("Default letter mode must also report the bedrock fallback");
        }

        var east = empty(54, 0, -50, 146, 45, 42);
        apply(east, AxiomTool.TEXT, TEXT + ",'direction':'east'");
        rotated.clear();
        actual.forEach((q, s) -> rotated.put(p(200 - q.getX(), q.getY(), -4), BEDROCK));
        changes(east, rotated);
    }

    private static void textFancyStairs() {
        String slash = "'at':[100,20,-4],'text':'/','block':'oak_planks'";
        var west = empty(0, -64, -4, 100, 85, -4);
        apply(west, AxiomTool.TEXT, slash + ",'direction':'west'");
        var drawn = west.changed(west.area);
        int firstY = drawn.keySet().stream().filter(q -> q.getX() == 100)
                .mapToInt(BlockPos::getY).min().orElseThrow();
        int endX = drawn.keySet().stream().mapToInt(BlockPos::getX).min().orElseThrow();
        int lastY = drawn.keySet().stream().filter(q -> q.getX() == endX)
                .mapToInt(BlockPos::getY).max().orElseThrow();
        if (endX >= 100 || lastY <= firstY + 8 || west.report() != null) {
            throw new AssertionError("The mapped slash must climb west from the negative-axis anchor");
        }
        int climbing = 0, descending = 0;
        var rotated = new LinkedHashMap<BlockPos, BlockState>();
        for (var entry : drawn.entrySet()) {
            var q = entry.getKey();
            var state = entry.getValue();
            if (state.is(Blocks.OAK_STAIRS)) {
                var facing = state.getValue(StairBlock.FACING);
                if (state.getValue(StairBlock.SHAPE) != StairsShape.STRAIGHT
                        || facing != Direction.EAST && facing != Direction.WEST) {
                    throw new AssertionError("A slash step must run along the writing axis: " + entry);
                }
                // The extra quarter of a bottom stair is on the high side; for a top stair it is on the low side.
                if (q.getY() > firstY + 2 && q.getY() < lastY - 2) {
                    if (facing == (state.getValue(StairBlock.HALF) == Half.BOTTOM ? Direction.WEST : Direction.EAST)) {
                        climbing++;
                    } else {
                        descending++;
                    }
                }
                state = state.setValue(StairBlock.FACING, facing == Direction.WEST ? Direction.NORTH : Direction.SOUTH);
            } else if (!state.is(Blocks.OAK_PLANKS) && !state.is(Blocks.OAK_SLAB)) {
                throw new AssertionError("The oak letter used a different material: " + entry);
            }
            rotated.put(p(100, q.getY(), q.getX() - 104), state);
        }
        if (climbing <= descending) {
            throw new AssertionError("Expected the slash's interior steps to rise, not descend: "
                    + climbing + " vs " + descending);
        }

        var north = empty(100, -64, -104, 100, 85, -4);
        apply(north, AxiomTool.TEXT, slash + ",'direction':'north','size':64,'useFullBlocks':false");
        changes(north, rotated);

        var full = empty(0, -64, -4, 100, 85, -4);
        apply(full, AxiomTool.TEXT, slash + ",'direction':'west','useFullBlocks':true");
        var fullCells = full.changed(full.area);
        if (fullCells.isEmpty() || fullCells.values().stream().anyMatch(s -> !s.is(Blocks.OAK_PLANKS))
                || full.report() != null) {
            throw new AssertionError("Explicit full blocks must override the oak subdivision mapping");
        }
    }

    private static void textFancySlabs() {
        for (int size : new int[]{63, 64, 65}) {
            var c = empty(0, -64, -4, 100, 85, -4);
            apply(c, AxiomTool.TEXT,
                    "'at':[100,20,-4],'text':'=','block':'oak_planks','direction':'west','size':" + size);
            var bars = c.changed(c.area);
            int edges = 0;
            for (var entry : bars.entrySet()) {
                var q = entry.getKey();
                var state = entry.getValue();
                if (!state.is(Blocks.OAK_SLAB) || state != bars.get(q.west()) || state != bars.get(q.east())) {
                    continue;
                }
                boolean below = bars.get(q.below()) == Blocks.OAK_PLANKS.defaultBlockState();
                boolean above = bars.get(q.above()) == Blocks.OAK_PLANKS.defaultBlockState();
                if (below == above) {
                    continue;
                }
                // The flat bar must have no half-cell gap between a slab and the adjacent solid voxel.
                if (state.getValue(SlabBlock.TYPE) != (below ? SlabType.BOTTOM : SlabType.TOP)) {
                    throw new AssertionError(
                            "An equals-sign slab facing the wrong vertical half leaves a gap: " + entry);
                }
                edges++;
            }
            if (edges > 0) {
                return;
            }
        }
        throw new AssertionError("Expected at least one slab edge on the equals-sign bars");
    }

    private static void textRejection() {
        var c = empty(100, 0, -4, 100, 45, -4);
        reject(() -> apply(c, AxiomTool.TEXT, TEXT + ",'direction':'west'"), "Include");
        changes(c, Map.of());
        if (c.report() != null) {
            throw new AssertionError("Rejected text must not report a completed fallback");
        }
    }

    private static void evenCuboid() {
        var c = empty(-4, -1, -5, 1, 1, -3);
        apply(c, AxiomTool.SHAPE,
                "'type':'cuboid','center':[-2,0,-4],'size':[4,1,1],'yaw':0,'block':'oak_log[axis=z]'");
        changes(c, Map.of(p(-3, 0, -4), Z_LOG, p(-2, 0, -4), Z_LOG,
                p(-1, 0, -4), Z_LOG, p(0, 0, -4), Z_LOG));
    }

    private static void shapePose() {
        var rolled = empty(-6, 6, -6, 2, 15, 2);
        apply(rolled, AxiomTool.SHAPE,
                "'type':'cuboid','center':[-2,10,-2],'size':[3,1,1],'roll':90,'block':'stone'");
        changes(rolled, Map.of(p(-2, 9, -2), STONE, p(-2, 10, -2), STONE, p(-2, 11, -2), STONE));
        var fromBase = empty(-6, 6, -6, 2, 15, 2);
        apply(fromBase, AxiomTool.SHAPE,
                "'type':'cuboid','center':[-2,10,-2],'size':[1,3,1],'pivotFromBase':true,'block':'stone'");
        changes(fromBase, Map.of(p(-2, 10, -2), STONE, p(-2, 11, -2), STONE, p(-2, 12, -2), STONE));
    }

    private static void sphereLayers() {
        String[][] layers = {
                {".....", ".###.", ".###.", ".###.", "....."},
                {".###.", "#####", "#####", "#####", ".###."},
                {".###.", "#...#", "#...#", "#...#", ".###."}
        };
        for (boolean shell : new boolean[]{false, true}) {
            for (boolean cut : new boolean[]{false, true}) {
                var c = empty(-7, 6, -8, 1, 14, 0);
                apply(c, AxiomTool.SHAPE, SPHERE + ",'hollow':" + shell + ",'cutoff':" + (cut ? .5 : 0));
                var expected = new LinkedHashMap<BlockPos, BlockState>();
                for (int dy = -2; dy <= (cut ? 0 : 2); dy++) {
                    var pattern = layers[Math.abs(dy) == 2 ? 0 : shell ? 2 : 1];
                    for (int z = 0; z < 5; z++) {
                        for (int x = 0; x < 5; x++) {
                            if (pattern[z].charAt(x) == '#') {
                                expected.put(p(x - 5, 10 + dy, z - 6), GOLD);
                            }
                        }
                    }
                }
                changes(c, expected);
            }
        }
    }

    private static void foundation() {
        var c = canvas(p(-2, 7, 0), p(2, 12, 1), Map.of(
                p(-1, 8, 0), STONE, p(0, 7, 0), STONE, p(0, 8, 0), Blocks.SHORT_GRASS.defaultBlockState()));
        apply(c, AxiomTool.SHAPE,
                "'type':'cuboid','center':[-1,10,0],'size':[2,1,1],'extendToGround':true,'block':'stone'");
        changes(c, Map.of(p(-1, 10, 0), STONE, p(-1, 9, 0), STONE, p(0, 10, 0), STONE,
                p(0, 9, 0), STONE, p(0, 8, 0), STONE));
    }

    private static void shapeRejection() {
        var c = empty(-4, 6, -8, 1, 14, 0);
        reject(() -> apply(c, AxiomTool.SHAPE, SPHERE + ",'hollow':true"), "Include");
        changes(c, Map.of());
        var ground = empty(-2, 8, 0, 2, 12, 1);
        reject(() -> apply(ground, AxiomTool.SHAPE,
                "'type':'cuboid','center':[-1,10,0],'size':[2,1,1],'extendToGround':true,'block':'stone'"), "Include");
        changes(ground, Map.of());
    }

    private static void fusionChamfer() {
        fusionAgainstLiveTerrain("cuboid", 1, false);
    }

    private static void fusionPredicate() {
        fusionAgainstLiveTerrain("pyramid", 9, true);
    }

    private static void fusionAgainstLiveTerrain(String type, int nativeType, boolean pyramid) {
        // Only the disposable client test world is used for the conflicting live fixture.
        var client = Minecraft.getInstance();
        if (client.getSingleplayerServer() == null || client.level == null || client.player == null) {
            throw new AssertionError("Fusion fixtures require the local client test world");
        }
        var level = client.level;
        var origin = client.player.blockPosition().atY(level.getMaxBuildHeight() - 1 - 6);
        var min = origin.offset(-5, -5, -5);
        var max = origin.offset(5, 5, 5);
        var terrain = origin.offset(3, pyramid ? -1 : 0, 0);
        var previous = level.getBlockState(terrain);
        if (!previous.isAir()) {
            throw new AssertionError("The sky terrain fixture is occupied at " + terrain);
        }
        var fields = fusionFields(type, origin, 2);
        var base = new LinkedHashMap<BlockPos, BlockState>();
        for (int y = -1; y <= 1; y++) {
            int r = pyramid && y != -1 ? 0 : 1;
            for (int z = -r; z <= r; z++) {
                for (int x = -r; x <= r; x++) {
                    base.put(origin.offset(x, y, z), GOLD);
                }
            }
        }
        var joined = new LinkedHashMap<>(base);
        for (int z = -1; z <= 1; z++) {
            joined.put(origin.offset(2, pyramid ? -1 : 0, z), GOLD);
        }
        if (!pyramid) {
            joined.put(origin.offset(2, -1, 0), GOLD);
            joined.put(origin.offset(2, 1, 0), GOLD);
        }

        var withTerrain = canvas(min, max, Map.of(terrain, STONE));
        apply(withTerrain, AxiomTool.SHAPE, fields);
        changes(withTerrain, joined);

        var interior = pyramid ? origin.below() : origin;
        var occupied = canvas(min, max, Map.of(terrain, STONE, interior, BEDROCK));
        apply(occupied, AxiomTool.SHAPE, fields);
        var preserved = new LinkedHashMap<>(joined);
        preserved.remove(interior);
        if (pyramid) {
            // The occupied base center also seeds the terrain field. Its two adjacent layers
            // gain a cross; the upper center is already part of the pyramid.
            for (var side : Direction.Plane.HORIZONTAL) {
                preserved.put(origin.relative(side), GOLD);
                preserved.put(interior.below().relative(side), GOLD);
            }
            preserved.put(interior.below(), GOLD);
        }
        changes(occupied, preserved);

        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        try {
            if (!level.setBlock(terrain, STONE, flags) || !level.getBlockState(terrain).equals(STONE)) {
                throw new AssertionError("Could not seed the conflicting client terrain fixture at " + terrain);
            }
            var air = canvas(min, max, Map.of());
            apply(air, AxiomTool.SHAPE, fields);
            changes(air, base);

            // The same native entry outside Atelier still sees the test world's terrain.
            var nativeShape = new ShapeCalculation();
            nativeShape.shapeType = nativeType;
            nativeShape.targetPosition = origin;
            nativeShape.blockState = GOLD;
            nativeShape.centerEvenDiameters = true;
            nativeShape.metaballRange = 2;
            nativeShape.rotationQuaternion = new Quaternionf();
            nativeShape.sizeX = nativeShape.sizeY = nativeShape.sizeZ = 3;
            var actual = new LinkedHashMap<BlockPos, BlockState>();
            nativeShape.calculate().forEachEntry((x, y, z, state) -> actual.put(p(x, y, z), state));
            if (!actual.equals(joined)) {
                throw new AssertionError(type + " editor fusion did not see the test world's terrain: " + actual);
            }
            var inside = level.getBlockState(interior);
            if (!inside.isAir()) {
                throw new AssertionError("The interior sky fixture is occupied at " + interior);
            }
            try {
                if (!level.setBlock(interior, BEDROCK, flags)) {
                    throw new AssertionError("Could not seed the interior terrain at " + interior);
                }
                actual.clear();
                nativeShape.calculate().forEachEntry((x, y, z, state) -> actual.put(p(x, y, z), state));
                actual.remove(interior); // Atelier preserves the material even inside the native shape.
                if (!actual.equals(preserved)) {
                    throw new AssertionError(type + " editor fusion differs outside the occupied cell: " + actual);
                }
            } finally {
                level.setBlock(interior, inside, flags);
            }
        } finally {
            level.setBlock(terrain, previous, flags);
        }
    }

    private static void fusionSymmetry() {
        var origin = p(0, 64, 0);
        var terrain = origin.east(3);
        var min = origin.offset(-5, -5, -5);
        var max = origin.offset(5, 5, 5);
        var task = new TaskSymmetry();
        task.configure(config("""
                {mode:'set',area:{from:[-5,59,-5],to:[5,69,5]},center:[2,64.5,0.5],axes:'x'}
                """));
        for (var only : new String[]{"", ",'only':'all'"}) {
            var c = canvas(min, max, Map.of(terrain, STONE));
            var destination = Geometry.apply(c, AxiomTool.SHAPE,
                    config("{" + fusionFields("cuboid", origin, 2) + only + "}"));
            var original = c.changed(c.area);
            if (original.size() != 32 || original.get(origin) != GOLD || original.containsKey(terrain)) {
                throw new AssertionError("Unexpected original fusion: " + original);
            }
            reject(() -> task.expand(c, destination), "blocked by the destination filter at 3, 64, 0");
            changes(c, original);
        }

        var ordinary = canvas(min, max, Map.of(terrain, STONE));
        var open = Geometry.apply(ordinary, AxiomTool.SHAPE, config("{" + fusionFields("cuboid", origin, 0) + "}"));
        task.expand(ordinary, open);
        if (ordinary.changed(ordinary.area).get(terrain) != GOLD) {
            throw new AssertionError("Terrain protection leaked into ordinary mirrored shapes");
        }
    }

    private static void fusionRejection() {
        var origin = p(0, 20, 0);
        var min = origin.offset(-5, -5, -5);
        var max = origin.offset(5, 5, 5);
        for (var type : new String[]{"cuboid", "pyramid"}) {
            var fields = fusionFields(type, origin, 2);
            var unknown = new Canvas(BlockBox.of(min, max));
            CanvasExamples.appendCell(unknown, min, Canvas.AIR);
            reject(() -> apply(unknown, AxiomTool.SHAPE, fields), "Unknown terrain for shape fusion");
            changes(unknown, Map.of());

            // Clipping the outer sample layer must fail even when the actual shape fits.
            var clipped = canvas(min.east(), max, Map.of());
            reject(() -> apply(clipped, AxiomTool.SHAPE, fields), "Include");
            changes(clipped, Map.of());
        }
        var limited = canvas(min, max, Map.of());
        String cuboid = fusionFields("cuboid", origin, 2);
        limited.cost(CanvasPages.OPERATIONS - 1_000);
        reject(() -> apply(limited, AxiomTool.SHAPE, cuboid), "steps left");
        changes(limited, Map.of());

        var invalid = canvas(min, max, Map.of());
        for (var value : new String[]{"-1", "1", "2.5", "17", "'2'"}) {
            reject(() -> apply(invalid, AxiomTool.SHAPE,
                    "'type':'cuboid','center':[0,20,0],'size':[3,3,3],'block':'gold_block','metaballRange':" + value),
                    "metaballRange");
        }
        reject(() -> apply(invalid, AxiomTool.SHAPE,
                "'type':'disk','center':[0,20,0],'size':[3,1,3],'metaballRange':2,'block':'gold_block'"), "planar");
        reject(() -> apply(invalid, AxiomTool.SHAPE,
                "'type':'cuboid','center':[0,20,0],'size':[33,33,33],'metaballRange':8,'block':'gold_block'"),
                "candidate cells");
        var bottom = origin.atY(AtelierClient.workLevel().getMinBuildHeight());
        var dimension = canvas(bottom.offset(-5, -5, -5), bottom.offset(5, 5, 5), Map.of());
        reject(() -> apply(dimension, AxiomTool.SHAPE, fusionFields("cuboid", bottom, 2)), "build height");
        changes(dimension, Map.of());
        changes(invalid, Map.of());
    }

    private static String fusionFields(String type, BlockPos origin, int range) {
        return "'type':'" + type + "','center':[" + origin.getX() + "," + origin.getY() + "," + origin.getZ()
                + "],'size':[3,3,3],'block':'gold_block','metaballRange':" + range;
    }

    private static void fusionCutoff() {
        var c = empty(-9, 4, -10, 3, 16, 2);
        apply(c, AxiomTool.SHAPE, SPHERE + ",'hollow':true,'cutoff':0.5,'metaballRange':2");
        var actual = c.changed(c.area);
        if (actual.size() != 54 || !GOLD.equals(actual.get(p(-3, 12, -4))) || actual.containsKey(p(-3, 10, -4))) {
            throw new AssertionError("Terrain fusion should preserve the uncut sphere shell in air: " + actual);
        }
    }

    private static void fusionPlacement() {
        var c = canvas(p(-8, 14, -8), p(8, 28, 8), Map.of(p(0, 16, 0), STONE));
        c.filter(pos -> pos.getX() == 0 && pos.getZ() == 0);
        apply(c, AxiomTool.SHAPE, fusionFields("cuboid", p(0, 20, 0), 2)
                + ",'yaw':30,'pivotFromBase':true,'hollow':true,'extendToGround':true");
        changes(c, Map.of(p(0, 17, 0), GOLD, p(0, 18, 0), GOLD, p(0, 19, 0), GOLD,
                p(0, 20, 0), GOLD, p(0, 22, 0), GOLD));
    }

    private static void planarProfiles() {
        planePattern("'type':'disk','size':[5,1,5]", ".###.", "#####", "#####", "#####", ".###.");
        planePattern("'type':'disk','size':[5,1,5],'hollow':true", ".###.", "#...#", "#...#", "#...#", ".###.");
        planePattern("'type':'polygon','size':[5,1,5],'sides':4", "..#..", ".###.", "#####", ".###.", "..#..");
        planePattern("'type':'superellipse','size':[5,1,5],'exponent':4", "#####", "#####", "#####", "#####", "#####");
        planePattern("'type':'superellipse','size':[5,1,5],'exponent':0.5", "..#..", "..#..", "#####", "..#..",
                "..#..");
    }

    private static void planePattern(String fields, String... rows) {
        var c = empty(-4, 9, -4, 4, 11, 4);
        apply(c, AxiomTool.SHAPE, fields + ",'center':[0,10,0],'block':'gold_block'");
        var expected = new LinkedHashMap<BlockPos, BlockState>();
        for (int z = 0; z < rows.length; z++) {
            for (int x = 0; x < rows[z].length(); x++) {
                if (rows[z].charAt(x) == '#') {
                    expected.put(p(x - 2, 10, z - 2), GOLD);
                }
            }
        }
        changes(c, expected);
    }

    private static void planarRotation() {
        var c = empty(-6, 7, -6, 2, 13, -2);
        apply(c, AxiomTool.SHAPE, "'type':'rectangle','size':[4,1,2],'center':[-2,10,-4],"
                + "'yaw':90,'pitch':90,'roll':-90,'pivotFromBase':true,'block':'oak_log[axis=z]'");
        changes(c, Map.of(p(-4, 9, -4), Z_LOG, p(-3, 9, -4), Z_LOG, p(-2, 9, -4), Z_LOG, p(-1, 9, -4), Z_LOG,
                p(-4, 10, -4), Z_LOG, p(-3, 10, -4), Z_LOG, p(-2, 10, -4), Z_LOG, p(-1, 10, -4), Z_LOG));
        var uncentered = empty(-4, 9, -2, 4, 11, 2);
        apply(uncentered, AxiomTool.SHAPE, "'type':'rectangle','size':[4,1,1],'center':[0,10,0],"
                + "'centerEvenDiameters':false,'block':'stone'");
        changes(uncentered, Map.of(p(-2, 10, 0), STONE, p(-1, 10, 0), STONE, p(0, 10, 0), STONE, p(1, 10, 0), STONE));

        var sloped = empty(-4, 7, -1, 4, 13, 1);
        apply(sloped, AxiomTool.SHAPE,
                "'type':'rectangle','size':[7,1,1],'center':[0,10,0],'roll':25,'block':'stone'");
        changes(sloped, Map.of(p(-3, 11, 0), STONE, p(-2, 11, 0), STONE, p(-1, 10, 0), STONE,
                p(0, 10, 0), STONE, p(1, 10, 0), STONE, p(2, 9, 0), STONE, p(3, 9, 0), STONE));
    }

    private static void planarSpiral() {
        String spiral = "'type':'spiral','size':[9,1,9],'center':[0,10,0],'thickness':2,'block':'gold_block'";
        var c = empty(-5, 10, -5, 5, 10, 5);
        apply(c, AxiomTool.SHAPE, spiral + ",'turns':0.25");
        var quarter = c.changed(c.area);
        if (quarter.get(p(0, 10, 0)) != GOLD || quarter.get(p(1, 10, 1)) != GOLD
                || quarter.get(p(1, 10, 3)) != GOLD || quarter.get(p(0, 10, 4)) != GOLD
                || quarter.containsKey(p(-2, 10, 0)) || quarter.containsKey(p(0, 10, -2))
                || quarter.containsKey(p(4, 10, 4)) || quarter.containsKey(p(4, 10, 0))) {
            throw new AssertionError("Expected an outward quarter-turn stroke, not a ring, disk or reflected coil: "
                    + quarter);
        }
        var full = empty(-5, 10, -5, 5, 10, 5);
        apply(full, AxiomTool.SHAPE, spiral + ",'turns':1");
        var winding = full.changed(full.area);
        if (winding.get(p(-2, 10, 0)) != GOLD || winding.get(p(4, 10, 0)) != GOLD
                || winding.containsKey(p(4, 10, 4))) {
            throw new AssertionError("A full turn must reach its left half and return to the right edge: " + winding);
        }
    }

    private static void planarFoundation() {
        var grass = Blocks.SHORT_GRASS.defaultBlockState();
        var c = canvas(p(-2, 7, -1), p(2, 12, 1), Map.of(
                p(-1, 8, 0), STONE, p(-1, 9, 0), grass, p(0, 9, 0), BEDROCK));
        c.filter(q -> q.getX() != 1);
        apply(c, AxiomTool.SHAPE, "'type':'rectangle','size':[3,1,2],'center':[0,10,0],"
                + "'pitch':90,'extendToGround':true,'block':'gold_block'");
        changes(c, Map.of(p(-1, 9, 0), GOLD, p(-1, 10, 0), GOLD, p(-1, 11, 0), GOLD,
                p(0, 10, 0), GOLD, p(0, 11, 0), GOLD));

        var filtered = canvas(p(-2, 9, -1), p(2, 11, 1), Map.of(p(0, 10, 0), BEDROCK));
        apply(filtered, AxiomTool.SHAPE,
                "'type':'rectangle','size':[3,1,1],'center':[0,10,0],'only':'air','block':'gold_block'");
        changes(filtered, Map.of(p(-1, 10, 0), GOLD, p(1, 10, 0), GOLD));
    }

    private static void planarRejection() {
        var c = empty(-1, 8, -1, 1, 12, 1);
        String disk = "'type':'disk','size':[5,1,5],'center':[0,10,0],'block':'gold_block'";
        reject(() -> apply(c, AxiomTool.SHAPE, disk), "Include");
        reject(() -> apply(c, AxiomTool.SHAPE, disk + ",'sides':6"), "does not apply");
        reject(() -> apply(c, AxiomTool.SHAPE, disk + ",'cutoff':0.5"), "cutoff");
        reject(() -> apply(c, AxiomTool.SHAPE,
                "'type':'rectangle','size':[1,2,1],'center':[0,10,0],'block':'gold_block'"), "[x,1,z]");
        reject(() -> apply(c, AxiomTool.SHAPE, "'type':'spiral','size':[1,1,1],'center':[0,10,0],"
                + "'hollow':true,'block':'gold_block'"), "hollow");
        reject(() -> apply(c, AxiomTool.SHAPE, "'type':'rectangle','size':[1,1,1],'center':[0,10,0],"
                + "'extendToGround':true,'block':'gold_block'"), "Include");
        changes(c, Map.of());
    }

    private static void pathLines() {
        var forward = empty(-3, 9, -3, 1, 11, 1);
        apply(forward, AxiomTool.PATH, "'points':[[-2,10,-2],[0,10,0]],'block':'stone'");
        changes(forward, Map.of(p(-2, 10, -2), STONE, p(-1, 10, -2), STONE,
                p(-1, 10, -1), STONE, p(0, 10, -1), STONE, p(0, 10, 0), STONE));
        var reverse = empty(-3, 9, -3, 1, 11, 1);
        apply(reverse, AxiomTool.PATH, "'points':[[0,10,0],[-2,10,-2]],'block':'stone','curveType':'bezier'");
        changes(reverse, Map.of(p(0, 10, 0), STONE, p(-1, 10, 0), STONE,
                p(-1, 10, -1), STONE, p(-2, 10, -1), STONE, p(-2, 10, -2), STONE));
        var pixels = empty(-3, 9, -3, 1, 11, 1);
        apply(pixels, AxiomTool.PATH, "'points':[[-2,10,-2],[0,10,0]],'block':'stone','rasterization':'bresenham'");
        changes(pixels, Map.of(p(-2, 10, -2), STONE, p(-1, 10, -1), STONE, p(0, 10, 0), STONE));
    }

    private static void pixelMaterials() {
        var c = canvas(p(-1, 9, -1), p(5, 11, 1), Map.of(p(2, 10, 1), GOLD));
        apply(c, AxiomTool.PATH, "'points':[[0,10,0],[4,10,0]],'block':'stone','rasterization':'bresenham',"
                + "'radius':3,'pointRadii':[3,3],'pointBlocks':['gold_block','gold_block']");
        changes(c, Map.of(p(0, 10, 0), STONE, p(1, 10, 0), STONE, p(2, 10, 0), STONE,
                p(3, 10, 0), STONE, p(4, 10, 0), STONE));
    }

    private static void pathTaper() {
        // The straight run goes from -12 to 12, with an extra control only two cells from the start.
        // At X=0 the radius is 3, not the radius at the middle control. The end caps are spherical.
        int[] disks = {0, 1, 1, 1, 2, 2, 3, 4, 4, 5, 6, 6, 8, 9, 9, 11, 12, 13, 15, 16, 17, 19, 20, 21, 23,
                25, 24, 21, 16, 9, 0};
        var expected = new LinkedHashMap<BlockPos, BlockState>();
        for (int x = -13; x <= 17; x++) {
            for (int y = -5; y <= 5; y++) {
                for (int z = -5; z <= 5; z++) {
                    if (y * y + z * z <= disks[x + 13]) {
                        expected.put(p(x, 10 + y, z), GOLD);
                    }
                }
            }
        }
        for (String points : new String[]{"[[-12,10,0],[12,10,0]]", "[[-12,10,0],[-10,10,0],[12,10,0]]"}) {
            var c = empty(-14, 4, -6, 18, 16, 6);
            apply(c, AxiomTool.PATH, "'points':" + points + ",'radius':1,'endRadius':5,'block':'gold_block'");
            changes(c, expected);
        }
    }

    private static void pathPointControls() {
        var c = empty(-1, 8, -2, 5, 12, 2);
        apply(c, AxiomTool.PATH, "'points':[[0,10,0],[4,10,0]],'pointRadii':[0,1],"
                + "'pointBlocks':[null,'oak_log[axis=z]'],'block':'stone'");
        changes(c, Map.of(p(0, 10, 0), STONE, p(1, 10, 0), STONE, p(2, 10, 0), STONE,
                p(3, 10, 0), Z_LOG, p(4, 10, 0), Z_LOG, p(5, 10, 0), Z_LOG,
                p(4, 9, 0), Z_LOG, p(4, 11, 0), Z_LOG, p(4, 10, -1), Z_LOG, p(4, 10, 1), Z_LOG));
        var single = empty(-2, 8, -2, 2, 12, 2);
        apply(single, AxiomTool.PATH, "'points':[[0,10,0]],'radius':1,'block':'stone'");
        changes(single, Map.of(p(0, 10, 0), STONE, p(-1, 10, 0), STONE, p(1, 10, 0), STONE,
                p(0, 9, 0), STONE, p(0, 11, 0), STONE, p(0, 10, -1), STONE, p(0, 10, 1), STONE));
    }

    private static void pathRejection() {
        var c = empty(0, 10, 0, 4, 10, 0);
        reject(() -> apply(c, AxiomTool.PATH, "'points':[[0,10,0],[4,10,0]],'block':'stone','radius':1"), "Include");
        changes(c, Map.of());
        reject(() -> apply(c, AxiomTool.PATH,
                "'points':[[0,10,0],[4,10,0]],'block':'stone','looped':true"), "three distinct");
        changes(c, Map.of());
    }

    private static void modellingGrid() {
        var c = empty(-4, 8, -4, 1, 12, 1);
        apply(c, AxiomTool.MODELLING,
                "'sections':[[[-3,10,-3],[-1,10,-3]],[[-3,10,-1],[-1,10,-1]]],'block':'oak_log[axis=z]'");
        var expected = new LinkedHashMap<BlockPos, BlockState>();
        for (int x = -3; x <= -1; x++) {
            for (int z = -3; z <= -1; z++) {
                expected.put(p(x, 10, z), Z_LOG);
            }
        }
        changes(c, expected);
    }

    private static void modellingTriangle() {
        var expected = new LinkedHashMap<BlockPos, BlockState>();
        for (int dz = 0; dz <= 3; dz++) {
            for (int dx = 0; dx <= 3 - dz; dx++) {
                expected.put(p(dx - 3, 10, dz - 3), STONE);
            }
        }
        for (int thickness : new int[]{1, 4}) {
            var c = empty(-6, 5, -6, 4, 16, 4);
            apply(c, AxiomTool.MODELLING, "'sections':[[[0,14,0],[3,14,0],[0,14,3]],"
                    + "[[-3,10,-3],[0,10,-3],[-3,10,0]]],'activeRow':1,'mode':4,'thickness':" + thickness
                    + ",'gridColor':false,'block':'stone'");
            changes(c, expected);
        }
    }

    private static void stripAndFan() {
        String quad = "'sections':[[[0,10,0],[3,10,0],[0,10,3],[3,10,3]]],'block':'stone','mode':";
        var strip = empty(-1, 9, -1, 4, 11, 4);
        var fan = empty(-1, 9, -1, 4, 11, 4);
        apply(strip, AxiomTool.MODELLING, quad + "5");
        apply(fan, AxiomTool.MODELLING, quad + "6");
        var rectangle = new LinkedHashMap<BlockPos, BlockState>();
        var anchored = new LinkedHashMap<BlockPos, BlockState>();
        for (int z = 0; z <= 3; z++) {
            for (int x = 0; x <= 3; x++) {
                rectangle.put(p(x, 10, z), STONE);
                if (x + z <= 3 || x <= z) {
                    anchored.put(p(x, 10, z), STONE);
                }
            }
        }
        changes(strip, rectangle);
        changes(fan, anchored);
    }

    private static void bezierGrid() {
        var c = empty(-2, 8, -2, 6, 20, 6);
        apply(c, AxiomTool.MODELLING, "'sections':[[[0,10,0],[2,10,0],[4,10,0]],"
                + "[[0,10,2],[2,18,2],[4,10,2]],[[0,10,4],[2,10,4],[4,10,4]]],'mode':2,'block':'stone'");
        var got = c.changed(c.area);
        if (!got.keySet().containsAll(java.util.List.of(p(0, 10, 0), p(4, 10, 0), p(0, 10, 4), p(4, 10, 4)))
                || got.entrySet().stream().anyMatch(e -> !e.getValue().equals(STONE) || e.getKey().getY() > 13)
                || got.keySet().stream().noneMatch(p -> p.getY() == 12)) {
            throw new AssertionError(
                    "A Bezier grid approaches but must not pass through the raised central control: " + got);
        }
    }

    private static void modellingRejection() {
        var c = empty(0, 10, 0, 2, 10, 2);
        String grid = "'sections':[[[0,10,0],[2,10,0]],[[0,10,2],[2,10,2]]],'block':'stone'";
        reject(() -> apply(c, AxiomTool.MODELLING, grid + ",'thickness':2"), "Include");
        changes(c, Map.of());
        reject(() -> apply(c, AxiomTool.MODELLING, grid + ",'hollow':true"), "does not support hollow");
        changes(c, Map.of());
        reject(() -> apply(c, AxiomTool.MODELLING, grid + ",'mode':4"), "activeRow");
        changes(c, Map.of());
    }

    private static void apply(Canvas c, AxiomTool tool, String fields) {
        Geometry.apply(c, tool, config("{" + fields + "}"));
    }

    private static Canvas empty(int x1, int y1, int z1, int x2, int y2, int z2) {
        return canvas(p(x1, y1, z1), p(x2, y2, z2), Map.of());
    }

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }
}
