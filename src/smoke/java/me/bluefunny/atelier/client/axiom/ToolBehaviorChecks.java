package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.protocol.Values;

/** Explicit coordinates and states, independent of the live approval suite's projection calculator. */
public final class ToolBehaviorChecks {
    private static final BlockPos O = BlockPos.ZERO;
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();

    private ToolBehaviorChecks() {
    }

    public static void run() {
        CanvasExamples.verify(
                ToolBehaviorChecks::selections,
                ToolBehaviorChecks::brushFootprints,
                ToolBehaviorChecks::boxFit,
                ToolBehaviorChecks::maskScope,
                ToolBehaviorChecks::distortion,
                ToolBehaviorChecks::lineOfSight,
                ToolBehaviorChecks::surfaceNeighborhood,
                ToolBehaviorChecks::metrics,
                CompassChecks::run,
                ToolBehaviorChecks::materials,
                ToolBehaviorChecks::fill,
                ToolBehaviorChecks::floodLeak,
                FaceExtrusionChecks::run,
                FluidBrushChecks::run,
                ContourChecks::run,
                PaintKernelChecks::run,
                TransformKernelChecks::run,
                GeometryChecks::run,
                TerrainBrushChecks::run,
                ReliefChecks::run,
                RegionChecks::run,
                ColourChecks::run,
                BuilderPlacementChecks::run,
                OverlayScriptChecks::run,
                MaterialGradientChecks::run,
                SelectionGeometryChecks::run,
                NeighborShapeChecks::run,
                TaskSymmetryChecks::run,
                StampAnchorChecks::run,
                PathSectionChecks::run,
                CompositionChecks::run,
                CinemaCombinationChecks::run);
        System.out.println(
                "Atelier exact tool behavior: selections, materials, faces, fluids, contours, paints, transforms passed");
    }

    private static void require(boolean value, Object detail) {
        if (!value) {
            throw new AssertionError(detail);
        }
    }

    private static JsonObject query(Canvas c, AxiomTool op, String config, JsonObject selector) {
        var args = Values.box(c.area);
        args.addProperty("op", op.id());
        args.add("config", config(config));
        if (selector != null) {
            args.add("selector", selector);
        }
        AxiomTool.check(args, false);
        var input = selector == null ? null : ToolSelection.combine(c, selector);
        return ToolSelection.query(c, op, args.getAsJsonObject("config"), input, args);
    }

    private static Set<BlockPos> members(Canvas c, JsonObject reply) {
        require(!reply.get("truncated").getAsBoolean() && reply.has("selector"), reply);
        var set = ToolSelection.combine(c, reply.getAsJsonObject("selector"));
        require(set.size() == reply.get("count").getAsInt(), reply);
        return set;
    }

    private static void brushFootprints() {
        var c = canvas(O.offset(-2, -2, -2), O.offset(2, 2, 2), Map.of());
        for (var brush : List.of("sphere", "cube", "octahedron")) {
            // At radius one, the octahedron adds faces, the sphere includes edges and the cube adds corners.
            int axes = switch (brush) {
                case "octahedron" -> 1;
                case "sphere" -> 2;
                default -> 3;
            };
            var expected = new HashSet<BlockPos>();
            for (var p : BlockPos.betweenClosed(O.offset(-1, -1, -1), O.offset(1, 1, 1))) {
                if (O.distManhattan(p) <= axes) {
                    expected.add(p.immutable());
                }
            }
            var reply = query(c, AxiomTool.FREEHAND_SELECT,
                    "{'points':[[0,0,0],[0,0,0]],'radius':1,'brush':'" + brush + "'}", null);
            require(members(c, reply).equals(expected), brush + ": " + reply);
        }
        changes(c, Map.of());
    }

    private static void selections() {
        var c = canvas(new BlockPos(-10, -4, -4), new BlockPos(10, 4, 4), Map.of());
        var pair = config("""
                {"op":"box_select","config":{"box":{"from":[-4,0,0]}},
                  "steps":[{"combine":"add","op":"box_select","config":{"box":{"from":[4,0,0]}}}]}
                """);
        var moved = query(c, AxiomTool.MOVE_SELECTION, "{'offset':[0,1,0]}", pair);
        var lifted = Set.of(new BlockPos(-4, 1, 0), new BlockPos(4, 1, 0));
        require(members(c, moved).equals(lifted), moved);
        var smoothed = query(c, AxiomTool.SMOOTH_SELECTION, "{'sigma':0.3}", moved.getAsJsonObject("selector"));
        require(members(c, smoothed).equals(lifted), smoothed);
        var expanded = query(c, AxiomTool.EXPAND, "{'amount':1}", pair);
        var expected = new HashSet<BlockPos>();
        var faces = Direction.values();
        for (int x : new int[]{-4, 4}) {
            var center = new BlockPos(x, 0, 0);
            expected.add(center);
            for (int i = 0; i < faces.length; i++) {
                var face = faces[i];
                var neighbor = center.relative(face);
                expected.add(neighbor);
                for (int j = i + 1; j < faces.length; j++) {
                    var edge = faces[j];
                    if (face.getAxis() != edge.getAxis()) {
                        expected.add(neighbor.relative(edge));
                    }
                }
            }
        }
        require(expected.size() == 38 && members(c, expanded).equals(expected), expanded);
        var result = query(c, AxiomTool.EXPAND, "{'amount':0}", expanded.getAsJsonObject("selector"));
        require(members(c, result).equals(expected), result);
        var empty = query(c, AxiomTool.EXPAND, "{'amount':-1}", pair);
        require(members(c, empty).isEmpty(), empty);
        var again = query(c, AxiomTool.EXPAND, "{'amount':5}", empty.getAsJsonObject("selector"));
        require(members(c, again).isEmpty(), again);
        var shrink = query(c, AxiomTool.EXPAND, "{'amount':-1001}", pair);
        require(shrink.get("clamped").getAsBoolean() && shrink.get("appliedAmount").getAsInt() == -1000
                && members(c, shrink).isEmpty(), shrink);
        var block = config("{'op':'box_select','config':{'box':{'from':[1,1,1],'to':[-1,-1,-1]}}}");
        require(members(c, query(c, AxiomTool.EXPAND, "{'amount':-1}", block)).equals(Set.of(O)), block);
        var voided = config("""
                {"op":"box_select","config":{"box":{"from":[-1,-1,-1],"to":[1,1,1]}},
                 "steps":[{"combine":"subtract","op":"box_select","config":{"box":{"from":[0,0,0]}}}]}
                """);
        require(members(c, query(c, AxiomTool.EXPAND, "{'amount':-1}", voided)).isEmpty(), voided);
        reject(() -> query(c, AxiomTool.EXPAND, "{'amount':1001}", pair), "Include");
        changes(c, Map.of());
    }

    private static void boxFit() {
        var c = canvas(O.west(3), O.east(3), Map.of(O.west(), STONE, O.east(), GOLD));
        var draft = "{'box':{'from':[3,0,0],'to':[-3,0,0]},'fit':true}";
        var fitted = query(c, AxiomTool.BOX_SELECT, draft, null);
        require("expression".equals(fitted.get("selectorBasis").getAsString())
                && members(c, fitted).equals(Set.of(O.west(), O, O.east())), fitted);
        var original = fitted.getAsJsonObject("selector");
        var emptyDraft = "{'box':{'from':[3,0,0]},'fit':true}";
        var cancelled = query(c, AxiomTool.BOX_SELECT, emptyDraft, original);
        require(cancelled.get("cancelled").getAsBoolean() && original.equals(cancelled.get("selector")), cancelled);
        reject(() -> query(c, AxiomTool.BOX_SELECT, "{'fit':'true'}", null), "boolean for fit");

        var expression = """
                {op:'box_select',config:{box:{from:[-1,0,0]}},
                 steps:[{combine:'%s',op:'box_select',config:%s}]}
                """;
        for (var combine : List.of("replace", "intersect")) {
            var selector = config(expression.formatted(combine, emptyDraft));
            reject(() -> ToolSelection.combine(c, selector), "cancelled fitted box");
        }
        var inverted = config("{op:'box_select',invert:true,config:" + emptyDraft + "}");
        reject(() -> ToolSelection.combine(c, inverted), "cancelled fitted box");
        var plainAir = config(expression.formatted("replace", "{'box':{'from':[3,0,0]},'fit':false}"));
        require(ToolSelection.combine(c, plainAir).equals(Set.of(O.east(3))), plainAir);

        var full = canvas(O, O.east(2), Map.of(O, STONE, O.east(2), GOLD));
        var outer = config("{'op':'box_select','config':{}}");
        var reusable = query(full, AxiomTool.BOX_SELECT, "{'fit':true}", outer).getAsJsonObject("selector");
        var shifted = canvas(O, O.east(2), Map.of(O.east(), STONE));
        require(ToolSelection.combine(shifted, reusable).equals(Set.of(O.east())), reusable);
        var allAir = canvas(O, O.east(2), Map.of());
        reject(() -> ToolSelection.combine(allAir, reusable), "cancelled fitted box");
        changes(c, Map.of());
    }

    private static void maskScope() {
        var c = canvas(O, O.east(), Map.of(O, STONE, O.east(), STONE));
        var seed = config("{'op':'box_select','config':{'box':{'from':[0,0,0]}}}");
        var rule = "{'match':{'offset':{'by':[1,0,0],'match':'stone'}}}";
        var matched = query(c, AxiomTool.MASK, rule, seed);
        require(members(c, matched).equals(Set.of(O)), matched);
        var matchedAgain = query(c, AxiomTool.MASK, rule, matched.getAsJsonObject("selector"));
        require(members(c, matchedAgain).equals(Set.of(O)), matchedAgain);
        var empty = config("{'op':'box_select','config':{},'invert':true}");
        require(members(c, query(c, AxiomTool.MASK, rule, empty)).isEmpty(), empty);
        var last = config("{'op':'box_select','config':{'box':{'from':[1,0,0]}}}");
        reject(() -> query(c, AxiomTool.MASK, rule, last), "in from/to");
        changes(c, Map.of());

        var invalid = canvas(O, O.east(), Map.of(O, Blocks.VOID_AIR.defaultBlockState()));
        var box = query(invalid, AxiomTool.BOX_SELECT, "{'box':{'from':[0,0,0]}}", null);
        require(members(invalid, box).isEmpty(), box);
        var moved = query(invalid, AxiomTool.MOVE_SELECTION, "{'offset':[1,0,0]}", box.getAsJsonObject("selector"));
        require(members(invalid, moved).isEmpty(), moved);
        var air = query(invalid, AxiomTool.MASK, "{'match':{'air':true}}", null);
        require(members(invalid, air).equals(Set.of(O.east())), air);
        changes(invalid, Map.of());
    }

    private static void distortion() {
        require(SelectionShape.includes(.375, .25) && !SelectionShape.includes(.375, .24), "Noise threshold");
        var min = new BlockPos(-6, -6, -6);
        var max = new BlockPos(6, 6, 6);
        var c = canvas(min, max, Map.of(O, GOLD, O.east(), STONE));
        var box = config("{'op':'box_select','config':{'box':{'from':[-3,-3,-3],'to':[3,3,3]}}}");
        var selected = query(c, AxiomTool.DISTORT_SELECTION, "{'distance':1,'scale':5,'seed':42}", box);
        var points = members(c, selected);
        require(points.contains(O) && !points.contains(max) && !selected.has("data"), selected);
        var selector = selected.getAsJsonObject("selector");
        var fromOtherState = canvas(min, max, Map.of(O, STONE));
        require(ToolSelection.combine(fromOtherState, selector).equals(points), selector);
        selector.getAsJsonObject("config").getAsJsonObject("box").add("to",
                Values.point(min.east(3).above(3).south(3)));
        reject(() -> ToolSelection.combine(c, selector), "Selection changed");
        reject(() -> query(c, AxiomTool.DISTORT_SELECTION, "{'scale':0}", box), "positive");
        changes(c, Map.of());
        changes(fromOtherState, Map.of());
    }

    private static void lineOfSight() {
        var c = canvas(new BlockPos(-1, -1, 0), new BlockPos(1, 1, 6), Map.of(O.south(2), STONE, O.south(5), GOLD));
        var outline = "{'direction':'south','points':[[-1,-1,0],[1,-1,0],[1,1,0],[-1,1,0]]";
        var front = query(c, AxiomTool.LASSO_SELECT, outline + "}", null);
        require(members(c, front).equals(Set.of(O.south(2))), front);
        var behind = query(c, AxiomTool.LASSO_SELECT, outline + ",'depth':2}", null);
        require(members(c, behind).equals(Set.of(O.south(2), O.south(3))), behind);
        var space = query(c, AxiomTool.LASSO_SELECT, outline + ",'depth':-2}", null);
        require(members(c, space).equals(Set.of(O, O.south())), space);
        var cancelled = query(c, AxiomTool.LASSO_SELECT, outline + ",'depth':0}", front.getAsJsonObject("selector"));
        require(cancelled.get("cancelled").getAsBoolean() && cancelled.get("selector").equals(front.get("selector")),
                cancelled);
        var through = query(c, AxiomTool.LASSO_SELECT, outline + ",'mode':'through'}", null);
        require(members(c, through).size() == 63, through);
        for (int depth : new int[]{0, 1, -1}) {
            reject(() -> query(c, AxiomTool.LASSO_SELECT, outline + ",'mode':'through','depth':" + depth + "}", null),
                    "Depth requires the visible lasso");
        }
        var invalid = through.getAsJsonObject("selector").deepCopy();
        invalid.getAsJsonObject("config").addProperty("depth", 0);
        reject(() -> ToolSelection.combine(c, invalid), "Depth requires the visible lasso");
        var line = canvas(O, O.east(4), Map.of(O, STONE, O.east(2), STONE, O.east(4), STONE));
        var seed = "{'at':[0,0,0],'up':false,'down':false,'corners':false";
        require(members(line, query(line, AxiomTool.MAGIC_SELECT, seed + "}", null)).equals(Set.of(O)), seed);
        var ranged = query(line, AxiomTool.MAGIC_SELECT, seed + ",'range':2}", null);
        require(members(line, ranged).equals(Set.of(O, O.east(2), O.east(4))), ranged);
        var corner = canvas(O, O.south().east(), Map.of(O, STONE, O.south().east(), STONE));
        require(members(corner, query(corner, AxiomTool.MAGIC_SELECT, "{'at':[0,0,0]}", null))
                .equals(Set.of(O, O.south().east())), "Missed corner");
        require(members(corner, query(corner, AxiomTool.MAGIC_SELECT, seed + "}", null)).equals(Set.of(O)), seed);
        changes(c, Map.of());
    }

    private static void surfaceNeighborhood() {
        var surface = "{'at':[0,0,0],'surface':true,'up':false,'down':false,'corners':false}";
        var missing = Blocks.VOID_AIR.defaultBlockState();
        var min = new BlockPos(-1, -1, -1);
        var max = new BlockPos(2, 1, 1);
        var anchorOnly = config("{op:'box_select',config:{box:{from:[0,0,0]}}}");
        for (var seed : new BlockState[]{STONE, Blocks.SHORT_GRASS.defaultBlockState()}) {
            var cropped = canvas(O, O.east(), Map.of(O, seed, O.east(), seed));
            reject(() -> query(cropped, AxiomTool.MAGIC_SELECT, surface, null), "Expand from/to");
            var clipped = query(cropped, AxiomTool.MAGIC_SELECT, surface, anchorOnly);
            require(Values.points(clipped, "sample").equals(List.of(O))
                    && members(cropped, clipped).equals(Set.of(O)), clipped);

            var states = new HashMap<BlockPos, BlockState>();
            for (var face : Direction.values()) {
                states.put(O.relative(face), GOLD);
                states.put(O.east().relative(face), GOLD);
            }
            states.put(O, seed);
            states.put(O.east(), seed);
            var closed = canvas(min, max, states);
            require(members(closed, query(closed, AxiomTool.MAGIC_SELECT, surface, null)).equals(Set.of(O)),
                    "A completely enclosed seed must not expand");

            states.put(O.above(), missing);
            var sealedNeighbor = canvas(min, max, states);
            require(members(sealedNeighbor, query(sealedNeighbor, AxiomTool.MAGIC_SELECT, surface, null))
                    .equals(Set.of(O)), "Uncertain seed exposure cannot open a fully enclosed neighbor");

            states.put(O.east().above(), missing);
            var unread = canvas(min, max, states);
            reject(() -> query(unread, AxiomTool.MAGIC_SELECT, surface, null),
                    "observed neighbors of " + O.toShortString());

            states.remove(O.above());
            var uncertainHit = canvas(min, max, states);
            reject(() -> query(uncertainHit, AxiomTool.MAGIC_SELECT, surface, null),
                    "observed neighbors of " + O.east().toShortString());

            states.remove(O.east().above());
            states.put(O.north(), missing);
            var exposed = canvas(min, max, states);
            var reply = query(exposed, AxiomTool.MAGIC_SELECT, surface, null);
            require(members(exposed, reply).equals(Set.of(O, O.east())), reply);
            reject(() -> ToolSelection.combine(cropped, reply.getAsJsonObject("selector")), "Expand from/to");
        }

        var endpoints = config("""
                {op:'box_select',config:{box:{from:[0,0,0]}},
                 steps:[{combine:'add',op:'box_select',config:{box:{from:[2,0,0]}}}]}
                """);
        var corridor = Map.of(O, STONE, O.east(), STONE, O.east(2), STONE);
        var open = canvas(O, O.east(2).above(), corridor);
        var through = query(open, AxiomTool.MAGIC_SELECT, surface, endpoints);
        require(members(open, through).equals(Set.of(O, O.east(2))), through);

        var obscured = new HashMap<>(corridor);
        obscured.put(O.east().above(), missing);
        var uncertainRoute = canvas(O, O.east(2).above(), obscured);
        var diagnostic = "observed neighbors of " + O.east().toShortString();
        reject(() -> query(uncertainRoute, AxiomTool.MAGIC_SELECT, surface, endpoints), diagnostic);
        reject(() -> ToolSelection.combine(uncertainRoute, through.getAsJsonObject("selector")), diagnostic);
    }

    private static void metrics() {
        var ruler = ToolSelection.ruler(null, config("{'points':[[0,0,0],[3,4,0]]}"));
        require(ruler.get("length").getAsDouble() == 5 && ruler.get("manhattan").getAsLong() == 7
                && ruler.getAsJsonArray("segmentBlocks").get(0).getAsLong() == 5, ruler);
        var shortLine = ToolSelection.ruler(null, config("{'points':[[0,0,0],[3,0,0]]}"));
        require(shortLine.get("length").getAsDouble() == 3
                && shortLine.getAsJsonArray("segmentBlocks").get(0).getAsLong() == 4, shortLine);
        var negative = ToolSelection.ruler(null, config("{'points':[[-2,0,0],[-1,0,0]]}"));
        require(Set.copyOf(Values.points(negative, "centers")).equals(Set.of(O.west(2), O.west())), negative);
        var angle = ToolSelection.ruler(null, config("{'points':[[0,0,0],[1,0,0],[1,1,0]]}"));
        require(angle.getAsJsonArray("anglesDegrees").get(0).getAsDouble() == 90, angle);
        reject(() -> ToolSelection.ruler(null, config("{'points':[[0,0,0],[0,0,0],[1,0,0]]}")),
                "distinct endpoints");
        reject(() -> ToolSelection.ruler(null, config("{'closed':true,'points':[[0,0,0],[1,0,0],[0,0,0]]}")),
                "distinct endpoints");
        var log = Blocks.OAK_LOG.defaultBlockState();
        var c = canvas(O, O.east(4), Map.of(O, log, O.east(), log.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X),
                O.east(2), Blocks.CHEST.defaultBlockState(), O.east(4), Blocks.VOID_AIR.defaultBlockState()));
        var counts = query(c, AxiomTool.ANALYZE, "{}", null);
        require(counts.get("count").getAsInt() == 4 && counts.get("distinct").getAsInt() == 4
                && counts.get("distinctBlocks").getAsInt() == 3
                && counts.getAsJsonObject("blocks").get("minecraft:oak_log").getAsInt() == 2
                && counts.getAsJsonObject("blockPercent").get("minecraft:oak_log").getAsDouble() == 50, counts);
        var entities = query(c, AxiomTool.ANALYZE, "{'blockEntitiesOnly':true}", null);
        require(entities.get("count").getAsInt() == 1
                && entities.getAsJsonObject("blockPercent").get("minecraft:chest").getAsDouble() == 100, entities);
        var tag = query(c, AxiomTool.MASK, "{'match':'#minecraft:logs'}", null);
        require(members(c, tag).equals(Set.of(O, O.east())), tag);
        var state = query(c, AxiomTool.MASK, "{'match':'oak_log[axis=x]'}", null);
        require(members(c, state).equals(Set.of(O.east())), state);
        changes(c, Map.of());
    }

    public static BlockState material(String name) {
        var id = Identifier.withDefaultNamespace(name);
        var block = BuiltInRegistries.BLOCK.getValue(id);
        require(BuiltInRegistries.BLOCK.getKey(block).equals(id), name);
        return block.defaultBlockState();
    }

    private static void materials() {
        var log = Blocks.OAK_LOG.defaultBlockState();
        var x = log.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
        var spruce = Blocks.SPRUCE_LOG.defaultBlockState();
        var original = Map.of(O, x, O.east(), log);
        var replace = config("{'match':'oak_log[axis=x]','block':'spruce_log[axis=z]'}");
        var exact = canvas(O, O.east(), original);
        RegionOperation.apply(exact, AxiomTool.REPLACE, replace);
        changes(exact, Map.of(O, spruce.setValue(RotatedPillarBlock.AXIS, Direction.Axis.Z)));
        var copy = canvas(O, O.east(), original);
        RegionOperation.apply(copy, AxiomTool.REPLACE_COPY_PROPERTIES, replace);
        changes(copy, Map.of(O, spruce.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X), O.east(), spruce));
        var red = Map.of(O, material("red_wool"), O.east(), material("red_carpet"));
        var family = canvas(O, O.east(), red);
        RegionOperation.apply(family, AxiomTool.TYPE_REPLACE, config("{'match':'red_wool','block':'white_wool'}"));
        changes(family,
                Map.of(O, material("white_wool"), O.east(), material("white_carpet")));
        var glass = canvas(O, O.east(), red);
        RegionOperation.apply(glass, AxiomTool.TYPE_REPLACE, config("{'match':'red_wool','block':'glass'}"));
        changes(glass, Map.of(O, Blocks.GLASS.defaultBlockState()));
    }

    private static void floodLeak() {
        var min = new BlockPos(-1, -1, -1);
        var max = new BlockPos(2, 1, 1);
        var states = new HashMap<BlockPos, BlockState>();
        for (var p : BlockPos.betweenClosed(min, max)) {
            states.put(p.immutable(), STONE);
        }
        states.remove(O);
        states.put(O.east(), Blocks.SHORT_GRASS.defaultBlockState());
        states.put(O.east(2), Blocks.OAK_SLAB.defaultBlockState());
        var c = canvas(min, max, states);
        var stone = ToolSelection.leakCheck(c, config("{'at':[0,0,0],'block':'stone'}"));
        require(stone.get("reached").getAsInt() == 2 && !stone.get("touchesBoundary").getAsBoolean()
                && "contained_in_workspace".equals(stone.get("status").getAsString()), stone);
        var water = ToolSelection.leakCheck(c, config("{'at':[0,0,0],'block':'water'}"));
        require(water.get("reached").getAsInt() == 3 && water.get("touchesBoundary").getAsBoolean()
                && Values.points(water, "boundarySample").equals(List.of(O.east(2))), water);
        var flowing = ToolSelection.leakCheck(c, config("{'at':[0,0,0],'block':'water[level=1]'}"));
        require(flowing.get("reached").getAsInt() == 2 && !flowing.get("touchesBoundary").getAsBoolean(), flowing);
        var vertical = ToolSelection.leakCheck(c, config("{'at':[2,0,0],'block':'water','horizontal':false}"));
        require(vertical.get("reached").getAsInt() == 1 && !vertical.get("touchesBoundary").getAsBoolean(), vertical);
        var limited = ToolSelection.leakCheck(c, config("{'at':[0,0,0],'block':'water','limit':1}"));
        require(limited.get("reached").getAsInt() == 1 && limited.get("truncated").getAsBoolean()
                && !limited.get("touchesBoundary").getAsBoolean()
                && "indeterminate".equals(limited.get("status").getAsString()), limited);
        changes(c, Map.of());

        var fillStone = canvas(min, max, states);
        RegionOperation.apply(fillStone, AxiomTool.FLOODFILL, config("{'at':[0,0,0],'block':'stone'}"));
        changes(fillStone, Map.of(O, STONE, O.east(), STONE));
        var fillWater = canvas(min, max, states);
        RegionOperation.apply(fillWater, AxiomTool.FLOODFILL, config("{'at':[0,0,0],'block':'water'}"));
        var source = Blocks.WATER.defaultBlockState();
        var wetSlab = Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
        changes(fillWater, Map.of(O, source, O.east(), source, O.east(2), wetSlab));

        states.put(O.east(2), Blocks.VOID_AIR.defaultBlockState());
        var unread = canvas(min, max, states);
        var unknown = ToolSelection.leakCheck(unread, config("{'at':[0,0,0],'block':'water'}"));
        require(unknown.get("reached").getAsInt() == 2 && unknown.get("unknown").getAsBoolean()
                && !unknown.get("touchesBoundary").getAsBoolean()
                && "indeterminate".equals(unknown.get("status").getAsString()), unknown);
        var invalid = ToolSelection.leakCheck(unread, config("{'at':[2,0,0],'block':'water'}"));
        require(invalid.get("reached").getAsInt() == 0 && invalid.get("unknown").getAsBoolean()
                && "indeterminate".equals(invalid.get("status").getAsString()), invalid);
        changes(unread, Map.of());

        var center = new BlockPos(0, 64, 0);
        var walls = new HashMap<BlockPos, BlockState>();
        for (var face : Direction.values()) {
            walls.put(center.relative(face), STONE);
        }
        walls.put(center.east(), Blocks.VOID_AIR.defaultBlockState());
        var room = canvas(center.offset(-1, -1, -1), center.offset(1, 1, 1), walls);
        var seed = config("{'at':[0,64,0],'block':'stone'}");
        var unscoped = ToolSelection.leakCheck(room, seed);
        require(unscoped.get("reached").getAsInt() == 1 && unscoped.get("unknown").getAsBoolean()
                && "indeterminate".equals(unscoped.get("status").getAsString()), unscoped);

        var centerOnly = config("{op:'box_select',config:{box:{from:[0,64,0]}}}");
        var withUnread = config("{op:'box_select',config:{box:{from:[0,64,0],to:[1,64,0]}}}");
        var selected = ToolSelection.combine(room, centerOnly);
        require(selected.equals(Set.of(center)), selected);
        room.filter(selected::contains);
        var scoped = ToolSelection.leakCheck(room, seed, centerOnly);
        require(scoped.get("reached").getAsInt() == 1 && !scoped.get("unknown").getAsBoolean()
                && !scoped.get("touchesBoundary").getAsBoolean()
                && "contained_in_workspace".equals(scoped.get("status").getAsString()), scoped);

        for (var filter : java.util.List.of(
                "{op:'box_select',config:{box:{from:[0,64,0]}},steps:[{combine:'intersect',op:'mask',config:{match:'minecraft:air'}}]}",
                "{op:'mask',config:{match:'minecraft:air'},steps:[{combine:'intersect',op:'box_select',config:{box:{from:[0,64,0]}}}]}",
                "{op:'box_select',config:{box:{from:[0,64,0]}},steps:[{combine:'subtract',op:'mask',config:{match:'minecraft:stone'}}]}",
                "{op:'mask',config:{match:'minecraft:air'},steps:[{combine:'subtract',op:'box_select',config:{box:{from:[1,64,0]}}}]}")) {
            var selector = config(filter);
            var cells = ToolSelection.combine(room, selector);
            room.filter(cells::contains);
            var result = ToolSelection.leakCheck(room, seed, selector);
            require(result.equals(scoped), result);
        }

        var expanded = ToolSelection.combine(room, withUnread);
        require(expanded.equals(Set.of(center)), expanded);
        room.filter(expanded::contains);
        var uncertain = ToolSelection.leakCheck(room, seed, withUnread);
        require(uncertain.get("reached").getAsInt() == 1 && uncertain.get("unknown").getAsBoolean()
                && !uncertain.get("touchesBoundary").getAsBoolean()
                && "indeterminate".equals(uncertain.get("status").getAsString()), uncertain);
        changes(room, Map.of());
    }

    private static void fill() {
        var wet = BlockStateProperties.WATERLOGGED;
        var stairs = Blocks.OAK_STAIRS.defaultBlockState();
        var water = Blocks.WATER.defaultBlockState();
        var dry = canvas(O, O.east(3), Map.of(O.east(), stairs, O.east(2), stairs.setValue(wet, true),
                O.east(3), Blocks.SHORT_GRASS.defaultBlockState()));
        RegionOperation.apply(dry, AxiomTool.WATERLOG, new JsonObject());
        changes(dry, Map.of(O, water, O.east(), stairs.setValue(wet, true)));
        var drain = canvas(O, O.east(3), Map.of(O, stairs.setValue(wet, true), O.east(), water,
                O.east(2), Blocks.LAVA.defaultBlockState(), O.east(3), stairs));
        RegionOperation.apply(drain, AxiomTool.DRAIN, new JsonObject());
        changes(drain, Map.of(O, stairs, O.east(), Canvas.AIR, O.east(2), Canvas.AIR));
        var slab = Blocks.OAK_SLAB.defaultBlockState();
        for (var target : new BlockState[]{water, STONE}) {
            var c = canvas(O, O.east(2), Map.of(O.east(), slab, O.east(2), GOLD));
            ToolSelection.fill(c, config("{'at':[0,0,0]}"), target);
            changes(c, target == water ? Map.of(O, water, O.east(), slab.setValue(wet, true)) : Map.of(O, STONE));
        }
        for (var mode : new String[]{"all", "interior", "shell", "walls", "top", "bottom"}) {
            var c = canvas(new BlockPos(-1, -1, -1), new BlockPos(1, 1, 1), Map.of());
            RegionOperation.apply(c, AxiomTool.FILL, config("{'mode':'" + mode + "','block':'stone'}"));
            var expected = new HashMap<BlockPos, BlockState>();
            for (var p : c.area) {
                boolean yes = switch (mode) {
                    case "interior" -> p.equals(O);
                    case "shell" -> !p.equals(O);
                    case "walls" -> p.getX() != 0 || p.getZ() != 0;
                    case "top" -> p.getY() == 1;
                    case "bottom" -> p.getY() == -1;
                    default -> true;
                };
                if (yes) {
                    expected.put(p.immutable(), STONE);
                }
            }
            changes(c, expected);
        }
    }
}
