package me.bluefunny.atelier.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.clipboard.Clipboard;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.axiom.CanvasPages;
import me.bluefunny.atelier.client.axiom.EditorChecks;
import me.bluefunny.atelier.protocol.Values;

/** Exercise each editor operation through the model and the real player-approval and undo paths. */
public final class EditorWriteTest {
    private static final BlockPos CENTER = new BlockPos(0, 120, 0);
    private static final BlockBox WORKSPACE = BlockBox.of(CENTER.offset(-10, -8, -10), CENTER.offset(11, 13, 11));
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState GOLD = Blocks.GOLD_BLOCK.defaultBlockState();

    private EditorWriteTest() {
    }

    public static void run(ClientGameTestContext ctx, TestServerContext server, Set<AxiomTool> selected) {
        var session = AtelierClient.session();
        var model = new StageTest.Model();
        var original = ctx.computeOnClient(c -> {
            session.connectApi(model);
            setWorkspace(session, WORKSPACE);
            return Clipboard.INSTANCE.getClipboard();
        });
        try {
            for (var tool : selected) {
                System.out.println("Live editor starting " + tool);
                check(ctx, server, session, model, tool);
                require(ctx.computeOnClient(c -> Clipboard.INSTANCE.getClipboard() == original),
                        "Clipboard changed " + tool);
            }

            if (selected.contains(AxiomTool.FLOODFILL)) {
                checkLeaks(ctx, server, session, model);
            }
            for (var tool : List.of(AxiomTool.SIMULATE_GRAVITY, AxiomTool.BUILDER_MOVE, AxiomTool.BUILDER_STACK,
                    AxiomTool.ELEVATION, AxiomTool.BLEND, AxiomTool.FLUID_BALL, AxiomTool.SMOOTH_SNOW,
                    AxiomTool.GENERATE_COLOUR_FIELD, AxiomTool.UPDATE_BLOCKS)) {
                if (selected.contains(tool)) {
                    checkContract(ctx, server, session, model, tool);
                }
            }
            if (selected.contains(AxiomTool.SHAPE)) {
                checkSymmetryOnly(ctx, server, session, model);
                checkFusionMirror(ctx, server, session, model);
            }
            System.out.println("Live editor approval, application and rewind passed for " + selected.size() + " tools");
        } finally {
            ctx.runOnClient(c -> session.disconnect());
        }
    }

    private static void check(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, AxiomTool tool) {
        var args = EditorChecks.example(tool);
        var area = Values.box(args);
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var p : area) {
                var block = p.getX() > 1 ? Blocks.GRANITE : Blocks.STONE;
                var inside = Math.abs(p.getX()) <= 5 && Math.abs(p.getZ()) <= 5 && p.getY() >= 117 && p.getY() <= 120;
                level.setBlock(p, (inside ? block : Blocks.AIR).defaultBlockState(), 18);
            }

            level.setBlock(CENTER.north(), Blocks.AIR.defaultBlockState(), 18);
            level.setBlock(CENTER.above().east(), Blocks.STONE.defaultBlockState(), 18);
            level.setBlock(CENTER.above(4).west(), Blocks.STONE.defaultBlockState(), 18);
            var special = CENTER.east(4).above();
            switch (tool) {
                case DRAIN, WATERLOG -> {
                    for (var side : Direction.Plane.HORIZONTAL) {
                        level.setBlock(special.relative(side), Blocks.GLASS.defaultBlockState(), 18);
                    }

                    level.setBlock(special,
                            (tool == AxiomTool.DRAIN ? Blocks.WATER : Blocks.OAK_SLAB).defaultBlockState(), 18);
                }
                case SMOOTH_SNOW ->
                    level.setBlock(special, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 6), 18);
                case UPDATE_BLOCKS -> {
                    level.setBlock(special, Blocks.OAK_FENCE.defaultBlockState(), 18);
                    level.setBlock(special.west(), Blocks.STONE.defaultBlockState(), 18);
                }
                case SHAPE -> {
                    var stairs = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.TOP);
                    level.setBlock(CENTER, stairs.setValue(StairBlock.FACING, Direction.EAST), 18);
                    level.setBlock(CENTER.east(), stairs.setValue(StairBlock.FACING, Direction.WEST), 18);
                    level.setBlock(CENTER.above().west(), Blocks.CAVE_AIR.defaultBlockState(), 18);
                    level.setBlock(CENTER.above().north(), Blocks.VOID_AIR.defaultBlockState(), 18);
                }
                case TYPE_REPLACE -> {
                    level.setBlock(CENTER, Blocks.RED_WOOL.defaultBlockState(), 18);
                    level.setBlock(CENTER.east(), Blocks.RED_CARPET.defaultBlockState(), 18);
                }
                case FLOODFILL -> {
                    for (int x = 0; x < 3; x++) {
                        level.setBlock(new BlockPos(x, 122, 4), Blocks.GRANITE.defaultBlockState(), 18);
                    }
                }
                default -> {
                }
            }
        });
        begin(ctx, session, model, tool.id());
        var before = server.computeOnServer(game -> snapshot(game.overworld(), area));
        if (tool == AxiomTool.FLOODFILL) {
            connected(ctx, server, session, area, before);
        }
        var scene = ctx.computeOnClient(c -> session.link().call("scene", args));
        ctx.waitFor(c -> scene.isDone(), 160);
        var snapshot = scene.join();
        require(!snapshot.has("error"), snapshot);
        if (tool.stateOnlyTransform(args)) {
            NativeToolTest.addEntityPresence(ctx, session, snapshot, args);
        }
        var expected = ctx.computeOnClient(c -> EditorChecks.expected(snapshot, tool, args.deepCopy()));
        var changes = new HashMap<BlockPos, BlockState>();
        expected.forEach((pos, image) -> changes.put(pos, image.state()));
        if (tool == AxiomTool.TYPE_REPLACE) {
            require(changes.equals(Map.of(CENTER, Blocks.WHITE_WOOL.defaultBlockState(),
                    CENTER.east(), Blocks.WHITE_CARPET.defaultBlockState())), changes);
        }

        if (tool == AxiomTool.SHAPE) {
            shapeBounds(ctx, server, session, args, area, before);
            var config = args.getAsJsonObject("config");
            var targets = ctx.computeOnClient(c -> shapeTargets(config, before));
            require(targets.contains(CENTER) && targets.contains(CENTER.above()) && !targets.contains(CENTER.east())
                    && !targets.contains(CENTER.above().west()) && !targets.contains(CENTER.above().north())
                    && changes.keySet().equals(targets), changes);
            var preview = new Preview(BlockBox.of(CENTER.offset(-3, -3, -3), CENTER.offset(3, 3, 3)), "gold_block");
            apply(ctx, server, session, model, "axiom_edit", args, area, before, changes, preview);

            begin(ctx, session, model, "shape");
            var standalone = config.deepCopy();
            var options = new JsonObject();
            options.add("only", standalone.remove("only"));
            options.add("centerEvenDiameters", standalone.remove("centerEvenDiameters"));
            standalone.add("options", options);
            apply(ctx, server, session, model, "shape", standalone, area, before, changes, preview);
        } else {
            apply(ctx, server, session, model, "axiom_edit", args, area, before, changes, null);
        }
        if (tool == AxiomTool.FILL) {
            composite(ctx, server, session, model, area, before);
            paged(ctx, server, session, model);
            biomePages(ctx, server, session, model);
        }
        System.out.println("Live editor verified " + tool + " blocks=" + changes.size());
    }

    private static void checkLeaks(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model) {
        var room = BlockBox.of(CENTER.offset(-1, -1, -1), CENTER.offset(1, 1, 1));
        var walls = new HashMap<BlockPos, BlockState>();
        for (var face : Direction.values()) {
            walls.put(CENTER.relative(face), STONE);
        }
        walls.put(CENTER.east(), Blocks.VOID_AIR.defaultBlockState());
        prepare(server, room, walls);
        begin(ctx, session, model, "leak check with an unknown outlet");
        var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
        verify(walls, before, "Leak fixture");
        var marker = new HistoryProbe(ctx);
        for (var scope : List.of("unrestricted", "center", "both", "intersection")) {
            var query = edit(AxiomTool.FLOOD_CHECK, room, "{at:[0,120,0],block:'stone'}");
            query.addProperty("source", "world");
            boolean unknown = scope.equals("unrestricted") || scope.equals("both");
            if (!scope.equals("unrestricted")) {
                var box = json("{op:'box_select',config:{box:{from:[0,120,0]}}}");
                if (scope.equals("both")) {
                    box.getAsJsonObject("config").getAsJsonObject("box").add("to", Values.point(CENTER.east()));
                } else if (scope.equals("intersection")) {
                    var steps = new JsonArray();
                    steps.add(json("{combine:'intersect',op:'mask',config:{match:'minecraft:air'}}"));
                    box.add("steps", steps);
                }
                query.add("selector", box);
            }
            var reply = body(ConversationTest.tool(ctx, session, "axiom_query", query.toString()));
            require((unknown ? "indeterminate" : "contained_in_workspace").equals(Values.required(reply, "status"))
                    && reply.get("reached").getAsInt() == 1 && reply.get("unknown").getAsBoolean() == unknown
                    && !reply.get("truncated").getAsBoolean() && !reply.get("touchesBoundary").getAsBoolean()
                    && !reply.has("action") && !reply.has("design"), scope + ": " + reply);
        }
        ctx.runOnClient(c -> model.done());
        ctx.waitFor(c -> !session.busy() && !session.anchors().hasLocks() && session.link().idle(), 200);
        require(ctx.computeOnClient(c -> !session.design().hasDraft()), "Leak check staged an edit");
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), WORKSPACE), "Leak check"));
        marker.verifyEmptyRewind();
        System.out.println("Live editor verified four read-only leak scopes");
    }

    private static void checkContract(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, AxiomTool tool) {
        var east = CENTER.east();
        var above = CENTER.above();
        switch (tool) {
            case SIMULATE_GRAVITY -> {
                // Translate the reference column's Y=1..7 to Y=117..123.
                var support = CENTER.below(3);
                var landing = support.above();
                var stone = support.above(4);
                var gold = support.above(6);
                var args = edit(tool, BlockBox.of(support, gold), """
                        {"sourceSelector":{"op":"box_select","config":{"box":{"from":[0,121,0],"to":[0,123,0]}}}}
                        """);
                guarded(ctx, server, session, model, args, Map.of(support, STONE, stone, STONE, gold, GOLD),
                        Map.of(landing, STONE, landing.above(), GOLD, stone, AIR, gold, AIR), landing, null);
            }
            case BUILDER_MOVE -> {
                var target = CENTER.east(2);
                var args = edit(tool, BlockBox.of(CENTER, target), """
                        {"source":{"from":[0,120,0],"to":[1,120,0]},"offset":[1,0,0]}
                        """);
                guarded(ctx, server, session, model, args, Map.of(CENTER, STONE, east, GOLD,
                        target, Blocks.GLASS.defaultBlockState()), Map.of(CENTER, AIR, east, STONE, target, GOLD),
                        target, null);
            }
            case BUILDER_STACK -> {
                var area = BlockBox.of(CENTER.north(3), east.east(2).south(2));
                var args = edit(tool, area, """
                        {"source":{"from":[0,120,0],"to":[1,120,2]},"repeat":[1,0,-1]}
                        """);
                var seats = Map.of(CENTER, STONE, east, GOLD, CENTER.south(), GOLD, east.south(), STONE,
                        CENTER.south(2), STONE, east.south(2), GOLD);
                var rows = new HashMap<BlockPos, BlockState>();
                seats.forEach((pos, state) -> {
                    rows.put(pos.east(2), state);
                    rows.put(pos.north(3), state);
                    rows.put(pos.east(2).north(3), state);
                });
                guarded(ctx, server, session, model, args, seats, rows, CENTER.offset(3, 0, -2), null);
            }
            case ELEVATION -> {
                var stone = CENTER.below();
                var args = edit(tool, BlockBox.of(stone.below(), CENTER.above(4)), """
                        {"points":[[0,121,0]],"radius":0,"amount":2,"applyMode":"move"}
                        """);
                var dirt = Blocks.DIRT.defaultBlockState();
                var grass = Blocks.GRASS_BLOCK.defaultBlockState();
                guarded(ctx, server, session, model, args, Map.of(stone, STONE, CENTER, dirt, above, grass),
                        Map.of(stone, AIR, CENTER, AIR, above, STONE, above.above(), dirt, above.above(2), grass),
                        stone, "stone");
            }
            case BLEND -> {
                var args = edit(tool, BlockBox.of(CENTER, CENTER.east(2)), """
                        {"points":[[0,120,0],[1,120,0]],"radius":0,"mode":"spread",
                         "seed":0,"distance":1,"surface":false}
                        """);
                var red = Blocks.RED_WOOL.defaultBlockState();
                var blue = Blocks.BLUE_WOOL.defaultBlockState();
                guarded(ctx, server, session, model, args, Map.of(CENTER, red, east, blue,
                        CENTER.east(2), Blocks.WHITE_WOOL.defaultBlockState()), Map.of(CENTER, blue, east, red),
                        east, "blue_wool");
            }
            case FLUID_BALL -> {
                var water = Blocks.WATER.defaultBlockState();
                var args = edit(tool, BlockBox.of(CENTER.below(), east), """
                        {"points":[[0,120,0]],"radius":0,"amount":8,"flowLength":8,"quality":1,
                         "infiniteSources":false,"removeFluidsWithoutSource":false}
                        """);
                // Of the eight units, 3.5 move east; the protected full source would be depleted.
                guarded(ctx, server, session, model, args, Map.of(CENTER.below(), STONE, east.below(), STONE,
                        CENTER, water),
                        Map.of(CENTER, water.setValue(BlockStateProperties.LEVEL, 3),
                                east, water.setValue(BlockStateProperties.LEVEL, 4)),
                        CENTER, "water[level=0]");
            }
            case SMOOTH_SNOW -> {
                var args = edit(tool, BlockBox.of(CENTER.offset(-1, 0, -1), above.offset(1, 0, 1)), "{}");
                var grass = Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, false);
                var snow = Blocks.SNOW.defaultBlockState();
                guarded(ctx, server, session, model, args,
                        Map.of(CENTER, grass, above, snow.setValue(SnowLayerBlock.LAYERS, 5)),
                        Map.of(CENTER, grass.setValue(BlockStateProperties.SNOWY, true),
                                above, snow.setValue(SnowLayerBlock.LAYERS, 1)),
                        CENTER, "grass_block");
            }
            case GENERATE_COLOUR_FIELD -> {
                var args = edit(tool, BlockBox.of(CENTER, east), "{block:'white_concrete'}");
                guarded(ctx, server, session, model, args, Map.of(CENTER, STONE, east, Blocks.DIRT.defaultBlockState()),
                        Map.of(CENTER, AIR, east, Blocks.WHITE_CONCRETE.defaultBlockState()), east, "dirt");
            }
            case UPDATE_BLOCKS -> {
                var area = BlockBox.of(CENTER.offset(-2, -1, -1), CENTER.offset(2, 1, 1));
                var args = edit(tool, area, "{}");
                args.add("selector", json("""
                        {"op":"box_select","config":{"box":{"from":[0,120,0]}}}
                        """));
                var fence = Blocks.OAK_FENCE.defaultBlockState();
                var connected = fence.setValue(BlockStateProperties.EAST, true)
                        .setValue(BlockStateProperties.WEST, true);
                prepare(server, area, Map.of(CENTER.west(), fence, CENTER, fence, east, fence));
                begin(ctx, session, model, "single selected fence");
                var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
                apply(ctx, server, session, model, "axiom_edit", args, WORKSPACE, before, Map.of(CENTER, connected),
                        new Preview(area, "oak_fence[east=true,west=true]"));
            }
            default -> throw new AssertionError(tool);
        }
    }

    private static JsonObject edit(AxiomTool tool, BlockBox area, String config) {
        var args = Values.box(area);
        args.addProperty("op", tool.id());
        args.add("config", json(config));
        return args;
    }

    private static void prepare(TestServerContext server, BlockBox area, Map<BlockPos, BlockState> setup) {
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : area) {
                level.setBlock(pos, setup.getOrDefault(pos, AIR), 18);
            }
            // Ordinary placement schedules a water tick even with neighbor notifications off.
            // Supply a static starting layout, as in the edit preview, not a live flowing stream.
            if (setup.containsValue(Blocks.WATER.defaultBlockState())) {
                level.getFluidTicks().clearArea(BoundingBox.fromCorners(area.min(), area.max()));
            }
        });
    }

    private static void guarded(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, JsonObject args, Map<BlockPos, BlockState> setup,
            Map<BlockPos, BlockState> changes, BlockPos blocked, String material) {
        var tool = args.get("op").getAsString();
        var area = Values.box(args);
        prepare(server, area, setup);
        begin(ctx, session, model, "unprotected control " + tool);
        var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
        for (var pos : area) {
            require(before.get(pos) == setup.getOrDefault(pos, AIR),
                    "Initial " + tool + " state changed at " + pos + ": " + before.get(pos));
        }
        apply(ctx, server, session, model, "axiom_edit", args, WORKSPACE, before, changes, null);

        refusedGroup(ctx, server, session, model, args, before, blocked, material, "protect");
        if (tool.equals(AxiomTool.BLEND.id()) || tool.equals(AxiomTool.ELEVATION.id())) {
            refusedGroup(ctx, server, session, model, args, before, CENTER, null, "tile");
            refusedGroup(ctx, server, session, model, args, before, blocked, null, "select");
        }
    }

    private static void refusedGroup(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, JsonObject args, Map<BlockPos, BlockState> before, BlockPos blocked, String material,
            String filter) {
        var tool = args.get("op").getAsString();
        begin(ctx, session, model, filter + " " + tool);
        var marker = new HistoryProbe(ctx);
        var named = tool.equals(AxiomTool.BUILDER_STACK.id());
        if (named) {
            var record = aisleProtection(ctx, session, "put", blocked);
            require(Values.box(record.getAsJsonObject("area")).equals(BlockBox.of(blocked)), record);
        } else {
            var options = new JsonObject();
            if (filter.equals("tile")) {
                options.add(filter, Values.box(BlockBox.of(blocked)));
            } else {
                var entries = new JsonArray();
                if (material == null) {
                    entries.add(Values.box(BlockBox.of(blocked)));
                } else {
                    entries.add(material);
                }
                options.add(filter, entries);
            }
            args.add("options", options);
        }
        var refused = ConversationTest.tool(ctx, session, "axiom_edit", args.toString());
        require(refused.has("isError"), refused);
        var rejection = data(refused);
        require("Protection would split a grouped Axiom edit. No changes staged."
                .equals(Values.text(rejection, "error", ""))
                && !rejection.has("action") && !rejection.has("design"), rejection);
        var present = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
        require(present.has("isError"), present);
        require(ctx.computeOnClient(c -> !session.design().hasDraft() && session.design().size() == 0
                && !session.design().canApprove()), "Protected " + tool + " produced a proposal");
        if (named) {
            var removed = aisleProtection(ctx, session, "remove", null);
            require(removed.get("removed").getAsBoolean(), removed);
        }
        ctx.runOnClient(c -> model.done());
        ctx.waitFor(c -> !session.busy() && !session.anchors().hasLocks() && session.link().idle(), 200);
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), WORKSPACE), "Protected " + tool));
        marker.verifyEmptyRewind();
        System.out.println("Live editor verified atomic protection for " + tool + " " + filter);
    }

    private static void checkSymmetryOnly(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model) {
        for (boolean crossWindow : new boolean[]{false, true}) {
            var source = crossWindow ? CENTER.west() : CENTER;
            var mirror = source.east();
            var pair = BlockBox.of(source, mirror);
            var area = crossWindow ? WORKSPACE : pair;
            var windows = CanvasPages.split(area);
            require(windows.size() == (crossWindow ? 2 : 1) && windows.getFirst().contains(source)
                    && windows.getLast().contains(mirror), windows);
            prepare(server, pair, Map.of(mirror, STONE));
            var label = crossWindow ? "across two windows" : "within one window";
            begin(ctx, session, model, "task symmetry only " + label);
            var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
            require(before.get(source) == AIR && before.get(mirror) == STONE, before);
            var marker = new HistoryProbe(ctx);

            // Submit both calculated targets to the real planner without the client-side symmetry precheck.
            var receipt = submitShapeOutput(ctx, session, shapeOnlyAir(area, source), windows,
                    Map.of(source, GOLD, mirror, GOLD), true);
            require("The destination filter would split a grouped Axiom edit. No changes staged."
                    .equals(Values.text(receipt, "error", "")) && !receipt.has("action") && !receipt.has("design"),
                    receipt);
            finishSymmetryRejection(ctx, server, session, model, before, marker, label);
            System.out.println("Live editor verified task symmetry only rejection " + label);
        }

        var mirror = CENTER.east();
        var pair = BlockBox.of(CENTER, mirror);
        var args = shapeOnlyAir(pair, CENTER);
        prepare(server, pair, Map.of(mirror, STONE));
        begin(ctx, session, model, "ordinary only still filters");
        var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
        var marker = new HistoryProbe(ctx);
        var receipt = submitShapeOutput(ctx, session, args, List.of(pair), Map.of(CENTER, GOLD, mirror, GOLD), false);
        require(!receipt.has("error") && Values.integer(receipt, "excludedTotal", 0, 0, 2) == 1, receipt);
        var excluded = receipt.getAsJsonArray("excluded").get(0).getAsJsonObject();
        require(Values.point(excluded, "at").equals(mirror)
                && "filtered by only".equals(Values.text(excluded, "reason", "")), receipt);
        finishApply(ctx, server, session, model, args, WORKSPACE, before, Map.of(CENTER, GOLD),
                new Preview(pair, "gold_block"), marker, receipt);
        System.out.println("Live editor verified ungrouped only filtering");

        prepare(server, pair, Map.of(mirror, GOLD));
        begin(ctx, session, model, "already matching mirror still fails only");
        var matchingBefore = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
        var matchingMarker = new HistoryProbe(ctx);
        var setting = body(ConversationTest.tool(ctx, session, "axiom_query", """
                {op:'task_symmetry',config:{mode:'set',area:{from:[0,120,0],to:[1,120,0]},
                 center:[1,120.5,0.5],axes:'x'}}
                """));
        require(setting.get("active").getAsBoolean(), setting);
        try {
            var refused = ConversationTest.tool(ctx, session, "axiom_edit", args.toString());
            require(refused.has("isError"), refused);
            var rejection = data(refused);
            require(("Task symmetry target is blocked by the destination filter at " + mirror.toShortString()
                    + ". No changes staged.")
                    .equals(Values.text(rejection, "error", ""))
                    && !rejection.has("action") && !rejection.has("design"), rejection);
        } finally {
            var cleared = body(ConversationTest.tool(ctx, session, "axiom_query",
                    "{op:'task_symmetry',config:{mode:'clear'}}"));
            require(!cleared.get("active").getAsBoolean(), cleared);
        }
        finishSymmetryRejection(ctx, server, session, model, matchingBefore, matchingMarker, "already matching mirror");
        System.out.println("Live editor verified task symmetry only rejects an already matching mirror");
    }

    private static void checkFusionMirror(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model) {
        var area = BlockBox.of(CENTER.offset(-5, -5, -5), CENTER.offset(5, 5, 5));
        var terrain = CENTER.east(3);
        var args = edit(AxiomTool.SHAPE, area,
                "{type:'cuboid',size:[3,3,3],center:[0,120,0],block:'gold_block',metaballRange:2}");
        prepare(server, area, Map.of(terrain, STONE));
        var before = server.computeOnServer(game -> snapshot(game.overworld(), WORKSPACE));
        require(before.get(CENTER) == AIR && before.get(terrain) == STONE, before);
        begin(ctx, session, model, "mirror a fusion into terrain");
        var marker = new HistoryProbe(ctx);
        var setting = body(ConversationTest.tool(ctx, session, "axiom_query", """
                {op:'task_symmetry',config:{mode:'set',area:{from:[-5,115,-5],to:[5,125,5]},
                 center:[2,120.5,0.5],axes:'x'}}
                """));
        require(setting.get("active").getAsBoolean(), setting);
        try {
            var refused = ConversationTest.tool(ctx, session, "axiom_edit", args.toString());
            var rejection = data(refused);
            require(refused.has("isError") && !rejection.has("design") && !rejection.has("action")
                    && ("Task symmetry target is blocked by the destination filter at " + terrain.toShortString()
                            + ". No changes staged.").equals(Values.text(rejection, "error", "")),
                    rejection);
        } finally {
            var cleared = body(ConversationTest.tool(ctx, session, "axiom_query",
                    "{op:'task_symmetry',config:{mode:'clear'}}"));
            require(!cleared.get("active").getAsBoolean(), cleared);
        }
        finishSymmetryRejection(ctx, server, session, model, before, marker, "terrain fusion");

        begin(ctx, session, model, "submit both fusion cells to the planner");
        var serverMarker = new HistoryProbe(ctx);
        var receipt = submitShapeOutput(ctx, session, args, List.of(area), Map.of(CENTER, GOLD, terrain, GOLD), true);
        require("The destination filter would split a grouped Axiom edit. No changes staged."
                .equals(Values.text(receipt, "error", "")) && !receipt.has("action") && !receipt.has("design"),
                receipt);
        finishSymmetryRejection(ctx, server, session, model, before, serverMarker, "terrain fusion planner");
        System.out.println("Live editor verified terrain fusion symmetry rejection on both sides");
    }

    private static JsonObject shapeOnlyAir(BlockBox area, BlockPos source) {
        var args = edit(AxiomTool.SHAPE, area, "{type:'cuboid',size:[2,1,1],block:'gold_block',only:'air'}");
        args.getAsJsonObject("config").add("center", Values.point(source));
        return args;
    }

    private static JsonObject submitShapeOutput(ClientGameTestContext ctx, AtelierSession session, JsonObject shape,
            List<BlockBox> windows, Map<BlockPos, BlockState> changes, boolean grouped) {
        var reply = ctx.computeOnClient(c -> {
            var args = shape.deepCopy();
            args.addProperty("conversation", session.scope);
            args.addProperty("agent", "EditorShapeTest@" + session.scope);
            args.addProperty("request", UUID.randomUUID().toString());
            if (grouped) {
                args.addProperty("taskSymmetry", true);
            }
            session.team().guard(null, args);
            var link = session.link();
            return session.design().submit(args, () -> {
                var packet = new JsonObject();
                packet.add("conversation", args.get("conversation"));
                packet.add("request", args.get("request"));
                var transfer = link.call("axiom_scene", args);
                for (int i = 0; i < windows.size(); i++) {
                    int index = i;
                    if (i != 0) {
                        transfer = transfer.thenCompose(page -> {
                            packet.addProperty("partIndex", index);
                            return link.call("axiom_scene", packet);
                        });
                    }
                    transfer = transfer.thenApply(page -> {
                        require(!page.has("error") && Values.box(page).equals(windows.get(index))
                                && page.get("partIndex").getAsInt() == index
                                && page.get("lastPart").getAsBoolean() == (index + 1 == windows.size()), page);
                        packet.add("canvas", page.get("canvas"));
                        return page;
                    });
                }
                for (int i = 0; i < windows.size(); i++) {
                    int index = i;
                    var window = windows.get(index);
                    var page = new HashMap<BlockPos, BlockState>();
                    changes.forEach((pos, state) -> {
                        if (window.contains(pos)) {
                            page.put(pos, state);
                        }
                    });
                    require(!page.isEmpty(), window);
                    var data = AxiomCanvas.encode(window, page);
                    transfer = transfer.thenCompose(previous -> {
                        require(index == 0 || Values.flag(previous, "received", false), previous);
                        packet.addProperty("partIndex", index);
                        packet.addProperty("window", index);
                        packet.addProperty("data", data);
                        return link.call(index + 1 == windows.size() ? "axiom_apply" : "axiom_buffer", packet);
                    });
                }
                return transfer;
            });
        });
        ctx.waitFor(c -> reply.isDone(), 400);
        return reply.join();
    }

    private static void finishSymmetryRejection(ClientGameTestContext ctx, TestServerContext server,
            AtelierSession session, StageTest.Model model, Map<BlockPos, BlockState> before, HistoryProbe marker,
            String label) {
        var present = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
        require(present.has("isError"), present);
        require(ctx.computeOnClient(c -> !session.design().hasDraft() && session.design().size() == 0
                && !session.design().canApprove()), "Rejected task symmetry produced a proposal " + label);
        ctx.runOnClient(c -> model.done());
        ctx.waitFor(c -> !session.busy() && !session.anchors().hasLocks() && session.link().idle(), 200);
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), WORKSPACE), label));
        marker.verifyEmptyRewind();
    }

    private static JsonObject aisleProtection(ClientGameTestContext ctx, AtelierSession session, String op,
            BlockPos pos) {
        var args = json("{'kind':'protect','name':'editor-cinema-aisle'}");
        args.addProperty("op", op);
        if (pos != null) {
            args.add("area", Values.box(BlockBox.of(pos)));
            args.addProperty("note", "Keep the cinema aisle clear.");
            args.addProperty("state", "active");
        }
        var reply = ctx.computeOnClient(c -> session.invoke("atelier_project", args));
        ctx.waitFor(c -> reply.isDone() || session.team().question() != null, 160);
        ctx.runOnClient(c -> {
            var prompt = session.team().question();
            require(!reply.isDone() && prompt != null && prompt.approval() && !prompt.nativeRequest(),
                    "Aisle protection did not ask the player: " + op);
            prompt.answer(0);
        });
        ctx.waitFor(c -> reply.isDone(), 160);
        var record = body(reply.join());
        require(record.get("kind").getAsString().equals("protect")
                && record.get("name").getAsString().equals("editor-cinema-aisle"), record);
        return record;
    }

    private static void begin(ClientGameTestContext ctx, AtelierSession session, StageTest.Model model, String label) {
        ctx.waitFor(c -> !session.busy() && !session.anchors().hasLocks() && session.link().idle(), 200);
        ctx.runOnClient(c -> require(session.send(label), "Turn refused " + label));
        ctx.waitFor(c -> session.busy() && model.response != null && !model.response.isDone(), 100);
        ConversationTest.claim(ctx, session, session.anchors().lastId());
        // The fixture resets the scene externally between runs, including clearing and re-placing solid cells.
        var read = ConversationTest.tool(ctx, session, "section",
                "{'from':[-5,117,-5],'to':[5,124,5],'source':'world'}");
        require(!read.has("isError"), read);
    }

    private static void shapeBounds(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            JsonObject args, BlockBox area, Map<BlockPos, BlockState> before) {
        var stairs = body(ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'mask','from':[0,120,0],'to':[1,120,0],'source':'world',"
                        + "'config':{'match':'oak_stairs[facing=east]'}}"));
        require(stairs.get("count").getAsInt() == 1 && sample(stairs).equals(Set.of(CENTER)), stairs);
        var air = body(ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'mask','from':[-1,121,0],'to':[0,121,0],'source':'world',"
                        + "'config':{'match':'minecraft:air'}}"));
        require(air.get("count").getAsInt() == 1 && sample(air).equals(Set.of(CENTER.above())), air);

        var clipped = args.deepCopy();
        clipped.add("from", Values.point(CENTER));
        clipped.add("to", Values.point(CENTER));
        var rejected = ConversationTest.tool(ctx, session, "axiom_edit", clipped.toString());
        require(rejected.has("isError"), rejected);
        require(ctx.computeOnClient(c -> session.design().size()) == 0, "Out-of-bounds shape produced a draft");
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), area), "Out-of-bounds shape"));
    }

    private static Set<BlockPos> shapeTargets(JsonObject config, Map<BlockPos, BlockState> before) {
        var cells = NativeShape.calculate(config);
        var centered = config.deepCopy();
        centered.addProperty("centerEvenDiameters", true);
        require(!cells.equals(NativeShape.calculate(centered)), "Even centering did not change geometry");
        return cells.stream().filter(pos -> {
            var state = before.get(pos);
            return state.is(Blocks.STONE) || state.is(Blocks.AIR)
                    || state.is(Blocks.OAK_STAIRS) && state.getValue(StairBlock.FACING) == Direction.EAST;
        }).collect(Collectors.toUnmodifiableSet());
    }

    private static void connected(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            BlockBox area, Map<BlockPos, BlockState> before) {
        String seed = "'at':[0,122,4],'limit':2";
        String bounds = "'from':[0,122,4],'to':[3,122,4]";
        var exact = body(ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'magic_select','from':[0,122,4],'to':[1,122,4],'config':{" + seed + "}}"));
        require(!exact.get("truncated").getAsBoolean() && exact.has("selector") && exact.get("count").getAsInt() == 2
                && sample(exact).equals(Set.of(new BlockPos(0, 122, 4), new BlockPos(1, 122, 4))), exact);

        var truncated = body(ConversationTest.tool(ctx, session, "axiom_query",
                "{'op':'magic_select'," + bounds + ",'config':{" + seed + "}}"));
        var prefix = sample(truncated);
        require(truncated.get("truncated").getAsBoolean() && !truncated.has("selector")
                && truncated.get("count").getAsInt() == 2 && prefix.size() == 2
                && prefix.stream().allMatch(pos -> before.get(pos) == Blocks.GRANITE.defaultBlockState()), truncated);
        var flood = ConversationTest.tool(ctx, session, "axiom_edit",
                "{'op':'floodfill'," + bounds + ",'config':{" + seed + ",'compare':'block','block':'gold_block'}}");
        require(flood.has("isError") && flood.toString().contains("exceeds limit 2"), flood);
        var inverse = ConversationTest.tool(ctx, session, "axiom_edit",
                "{'op':'fill'," + bounds + ",'config':{'block':'gold_block'},"
                        + "'selector':{'op':'magic_select','config':{" + seed + "},'invert':true}}");
        require(inverse.has("isError") && inverse.toString().contains("exceeds limit 2"), inverse);
        require(ctx.computeOnClient(c -> session.design().size()) == 0, "Incomplete selection produced a draft");
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), area), "Incomplete selection"));
    }

    private static void composite(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, BlockBox area, Map<BlockPos, BlockState> before) {
        begin(ctx, session, model, "composite selection");
        String selector = """
                'selector':{
                    'op':'box_select','config':{'box':{'from':[4,121,2]}},
                    'steps':[
                        {'combine':'replace','op':'freehand_select',
                         'config':{'points':[[-4,121,2],[-1,121,2]],'brush':'cube','radius':0}},
                        {'combine':'add','op':'box_select','config':{'box':{'from':[1,121,2],'to':[3,121,2]}}},
                        {'combine':'subtract','op':'box_select','config':{'box':{'from':[-2,121,2],'to':[1,121,2]}}},
                        {'combine':'intersect','op':'box_select','config':{'box':{'from':[3,121,2]}},'invert':true}
                    ]
                }
                """;
        var workspace = BlockBox.of(new BlockPos(-4, 121, 2), new BlockPos(4, 121, 2));
        var query = Values.box(workspace);
        query.addProperty("op", "box_select");
        query.addProperty("source", "world");
        query.add("config", json("{'box':{'from':[-3,121,2],'to':[4,121,2]}}"));
        query.add("selector", json("{" + selector + "}").get("selector"));
        var answer = body(ConversationTest.tool(ctx, session, "axiom_query", query.toString()));
        var stroke = new BlockPos(-3, 121, 2);
        var added = new BlockPos(2, 121, 2);
        require(answer.get("count").getAsInt() == 2 && sample(answer).equals(Set.of(stroke, added)), answer);
        require(answer.has("selector"), answer);

        var fill = Values.box(workspace);
        fill.addProperty("op", "fill");
        fill.add("config", json("{'block':'gold_block'}"));
        fill.add("selector", answer.get("selector"));
        var gold = Blocks.GOLD_BLOCK.defaultBlockState();
        apply(ctx, server, session, model, "axiom_edit", fill, area, before,
                Map.of(stroke, gold, added, gold), new Preview(workspace, "gold_block"));
    }

    private static void paged(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model) {
        var area = WORKSPACE;
        var origin = CENTER.above(3);
        var emerald = Blocks.EMERALD_BLOCK.defaultBlockState();
        server.runOnServer(game -> {
            var level = game.overworld();
            for (var pos : BlockPos.betweenClosed(origin.offset(-2, -1, -1), origin.offset(2, 1, 1))) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 18);
            }
            for (int x = -1; x <= 1; x++) {
                level.setBlock(origin.east(x), emerald, 18);
            }
        });
        begin(ctx, session, model, "streamed replacement");
        var before = server.computeOnServer(game -> snapshot(game.overworld(), area));
        var query = Values.box(area);
        query.addProperty("op", "magic_select");
        query.add("config", json("{'at':[0,123,0],'limit':4}"));
        var result = body(ConversationTest.tool(ctx, session, "axiom_query", query.toString()));
        var expected = Set.of(origin.west(), origin, origin.east());
        require(!result.get("truncated").getAsBoolean() && result.get("count").getAsInt() == expected.size()
                && sample(result).equals(expected), result);

        var edit = Values.box(area);
        edit.addProperty("op", "replace");
        edit.add("config", json("{'match':'emerald_block','block':'gold_block'}"));
        var gold = Blocks.GOLD_BLOCK.defaultBlockState();
        apply(ctx, server, session, model, "axiom_edit", edit, area, before,
                Map.of(origin.west(), gold, origin, gold, origin.east(), gold), null);
    }

    private static void biomePages(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model) {
        var area = BlockBox.of(new BlockPos(-8, 112, -8), new BlockPos(7, 243, 7));
        ctx.runOnClient(c -> setWorkspace(session, area));
        begin(ctx, session, model, "biome cells across pages");
        var partial = ConversationTest.tool(ctx, session, "axiom_edit", """
                {"op":"set_biome","from":[0,120,0],"to":[3,123,3],
                 "config":{"biome":"nether_wastes"},
                 "selector":{"op":"box_select","config":{"box":{"from":[0,120,0],"to":[2,123,3]}}}}
                """);
        require(partial.has("isError") && partial.toString().contains("selector cuts the 4x4x4"), partial);
        var vertical = ConversationTest.tool(ctx, session, "axiom_edit", """
                {"op":"biome_painter","from":[0,123,0],"to":[3,127,3],
                 "config":{"biome":"nether_wastes","points":[[1,125,1]],"radius":0,"fillVertically":true}}
                """);
        require(vertical.has("isError") && vertical.toString().contains("from/to cuts the 4x4x4"), vertical);
        require(ctx.computeOnClient(c -> session.design().size()) == 0, "Partial biome cells produced a draft");

        var edit = Values.box(area);
        edit.addProperty("op", "set_biome");
        edit.add("config", json("{'biome':'nether_wastes'}"));
        var reply = ctx.computeOnClient(c -> session.invoke("atelier_axiom_edit", edit));
        ctx.waitFor(c -> reply.isDone(), 400);
        var staged = body(reply.join());
        require(staged.get("planned").getAsInt() == area.sizeX() * area.sizeY() * area.sizeZ(), staged);
        server.runOnServer(game -> {
            var biome = game.overworld().getNoiseBiome(area.min().getX() >> 2, area.min().getY() >> 2,
                    area.min().getZ() >> 2);
            require(!biome.is(Biomes.NETHER_WASTES), "Biome written before approval");
        });
        ctx.runOnClient(c -> {
            session.design().discard();
            model.done();
        });
        ctx.waitFor(c -> !session.design().hasDraft() && !session.anchors().hasLocks() && session.link().idle(), 200);
        ctx.runOnClient(c -> setWorkspace(session, WORKSPACE));
    }

    private static void setWorkspace(AtelierSession session, BlockBox area) {
        session.anchors().clear();
        session.anchors().add(area.min());
        session.anchors().extend(area.max());
    }

    private record Preview(BlockBox area, String match) {
    }

    private static void apply(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, String tool, JsonObject args, BlockBox area, Map<BlockPos, BlockState> before,
            Map<BlockPos, BlockState> changes, Preview preview) {
        var marker = new HistoryProbe(ctx);
        var receipt = body(ConversationTest.tool(ctx, session, tool, args.toString()));
        finishApply(ctx, server, session, model, args, area, before, changes, preview, marker, receipt);
    }

    private static void finishApply(ClientGameTestContext ctx, TestServerContext server, AtelierSession session,
            StageTest.Model model, JsonObject args, BlockBox area, Map<BlockPos, BlockState> before,
            Map<BlockPos, BlockState> changes, Preview preview, HistoryProbe marker, JsonObject receipt) {
        require(receipt.get("planned").getAsInt() == changes.size(), receipt);
        if (preview != null) {
            preview(ctx, session, preview, changes.keySet());
        }
        var proposal = ConversationTest.tool(ctx, session, "action", "{'op':'present'}");
        require(!proposal.has("isError"), proposal);
        ctx.runOnClient(c -> model.done());
        ctx.waitFor(c -> session.design().canApprove(), 200);
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), area), "Premature write " + args));
        ctx.runOnClient(c -> session.design().approve());
        ctx.waitFor(c -> !session.design().hasDraft() && !session.anchors().hasLocks(), 1200);

        var after = new HashMap<>(before);
        after.putAll(changes);
        server.runOnServer(game -> verify(after, snapshot(game.overworld(), area), "Apply " + args));
        marker.rewind(changes.size());
        server.runOnServer(game -> verify(before, snapshot(game.overworld(), area), "Rewind " + args));
    }

    private static void preview(ClientGameTestContext ctx, AtelierSession session, Preview preview,
            Set<BlockPos> expected) {
        var query = Values.box(preview.area());
        query.addProperty("op", "mask");
        query.addProperty("source", "design");
        var config = new JsonObject();
        config.addProperty("match", preview.match());
        query.add("config", config);
        var seen = new HashSet<BlockPos>();
        int offset = 0;
        while (true) {
            query.addProperty("sampleOffset", offset);
            var reply = body(ConversationTest.tool(ctx, session, "axiom_query", query.toString()));
            require(reply.get("count").getAsInt() == expected.size(), reply);
            for (var pos : sample(reply)) {
                require(seen.add(pos), "Preview repeated " + pos);
            }
            if (!reply.has("sampleNextOffset")) {
                break;
            }
            int next = reply.get("sampleNextOffset").getAsInt();
            require(next == seen.size() && next > offset && next < expected.size(), reply);
            offset = next;
        }
        require(seen.equals(expected), seen);
    }

    private static Set<BlockPos> sample(JsonObject response) {
        var sample = new HashSet<BlockPos>();
        for (var cell : response.getAsJsonArray("sample")) {
            require(sample.add(Values.point(cell, "sample")), response);
        }
        return sample;
    }

    private static JsonObject body(JsonObject reply) {
        require(!reply.has("isError"), reply);
        return data(reply);
    }

    private static JsonObject data(JsonObject reply) {
        return json(reply.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
    }

    private static JsonObject json(String input) {
        return JsonParser.parseString(input).getAsJsonObject();
    }

    private static Map<BlockPos, BlockState> snapshot(ServerLevel level, BlockBox area) {
        var result = new HashMap<BlockPos, BlockState>();
        for (var p : area) {
            result.put(p.immutable(), level.getBlockState(p));
        }

        return result;
    }

    private static void verify(Map<BlockPos, BlockState> expected, Map<BlockPos, BlockState> actual, String task) {
        expected.forEach((pos, state) -> {
            if (state != actual.get(pos)) {
                throw new AssertionError(task + " at " + pos + " expected " + state + " found " + actual.get(pos));
            }
        });
    }

    private static void require(boolean value, Object message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
