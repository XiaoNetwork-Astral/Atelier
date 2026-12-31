package me.bluefunny.atelier.client.axiom;

import static me.bluefunny.atelier.client.axiom.CanvasExamples.canvas;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.changes;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.config;
import static me.bluefunny.atelier.client.axiom.CanvasExamples.reject;

import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.axiom.AxiomTool;

final class CompositionChecks {
    private CompositionChecks() {
    }

    static void run() {
        CanvasExamples.verify(CompositionChecks::mask, CompositionChecks::luaMask, CompositionChecks::luaRefusals,
                CompositionChecks::biomes, CompositionChecks::analysis);
    }

    private static void mask() {
        var origin = BlockPos.ZERO;
        var c = canvas(origin.offset(-2, -2, -2), origin.offset(2, 2, 2),
                Map.of(origin, Blocks.STONE.defaultBlockState(), origin.above(),
                        Blocks.DIAMOND_BLOCK.defaultBlockState(),
                        origin.east(), Blocks.WATER.defaultBlockState(), origin.south(2),
                        Blocks.VOID_AIR.defaultBlockState()));
        var eligible = CellCondition.compile(c, config("""
                {all:[{collision:true},{surface:true},{not:{air:true}},{neighbor:'diamond_block'},
                   {not:{adjacent:'diamond_block'}},{adjacent:'water'},
                   {offset:{by:[0,1,0],match:{any:['diamond_block','emerald_block']}}}]}
                """));
        require(eligible.test(origin) && !eligible.test(origin.above()) && !eligible.test(origin.east()));
        var replaceable = CellCondition.compile(c, config("{all:[{replaceable:true},{air:false},{collision:false}]}"));
        require(replaceable.test(origin.east()) && !replaceable.test(origin.west()) && !replaceable.test(origin));
        require(!CellCondition.compile(c, config("{air:true}")).test(origin.south(2)));
        reject(() -> CellCondition.compile(c, config("{offset:{by:[0,0,2],match:{not:'stone'}}}")).test(origin),
                "Unknown condition neighbor");
        reject(() -> CellCondition.compile(c, config("{offset:{by:[3,0,0],match:'air'}}")).test(origin), "Include");
        reject(() -> CellCondition.compile(c, config("{any:[]}")), "nonempty");
        reject(() -> CellCondition.compile(c, config("{all:['stone'],not:'air'}")), "one condition");
        reject(() -> CellCondition.compile(c, config("{not:".repeat(9) + "'air'" + "}".repeat(9))), "8 nested");
        changes(c, Map.of());
    }

    private static void luaMask() {
        var origin = BlockPos.ZERO;
        var stone = Blocks.STONE.defaultBlockState();
        var c = canvas(origin, origin.east(3), Map.of(origin, stone, origin.east(2), stone, origin.east(3), stone));
        var args = config("""
                {op:'mask',selector:{op:'box_select',config:{box:{from:[0,0,0],to:[2,0,0]}}},
                 config:{match:{all:[{air:false},{lua:{variables:{min:1,state:'stone'},
                   script:'return x>=variables.min and getBlockState(x,y,z)==variables.state'}}]}}}
                """);
        AxiomTool.check(args, false);
        var input = ToolSelection.combine(c, args.getAsJsonObject("selector"));
        c.filter(input::contains);
        var response = ToolSelection.query(c, AxiomTool.MASK, args.getAsJsonObject("config"), input, args);
        var selector = response.getAsJsonObject("selector");
        var actual = ToolSelection.combine(c, selector);
        require(response.get("count").getAsInt() == 1 && actual.equals(Set.of(origin.east(2))));
        changes(c, Map.of());

        var parameters = config("""
                {lua:{parameters:{area:{start:{type:'integer',default:3}}},variables:{area:{start:2}},
                 script:"return x >= variables['area.start'] and getBlock(x,y,z) == blocks.stone"}}
                """);
        var test = CellCondition.compile(c, parameters);
        require(!test.test(origin) && test.test(origin.east(2)));
        parameters.getAsJsonObject("lua").addProperty("script", "variables['area.start']=0; return true");
        reject(() -> CellCondition.compile(c, parameters), "without tables");
        changes(c, Map.of());

        c.filter(actual::contains);
        var brush = config("""
                {mode:'command',at:[0,0,0],sourceMatch:{lua:{script:'return getBlock(x,y,z)==blocks.stone'}},
                 script:'setBlock(x+1,y,z,blocks.gold_block); setBlock(x+2,y,z,blocks.gold_block)'}
                """);
        ScriptPaint.run(c, brush);
        changes(c, Map.of(origin.east(2), Blocks.GOLD_BLOCK.defaultBlockState()));
        require(c.at(origin.east(2)) == stone && ToolSelection.combine(c, selector).equals(actual));
        var changed = canvas(origin, origin.east(3),
                Map.of(origin, stone, origin.east(), stone, origin.east(3), stone));
        require(ToolSelection.combine(changed, selector).equals(Set.of(origin.east())));
    }

    private static void luaRefusals() {
        var origin = BlockPos.ZERO;
        var c = canvas(origin, origin.east(), Map.of(origin.east(), Blocks.VOID_AIR.defaultBlockState()));
        var rule = config("{lua:{script:'return true'}}");
        var lua = rule.getAsJsonObject("lua");
        require(!CellCondition.compile(c, rule).test(origin.east()));
        for (String script : java.util.List.of("return 1", "return nil", "return false,true", "return blocks.stone")) {
            lua.addProperty("script", script);
            reject(() -> CellCondition.compile(c, rule).test(origin), "one boolean");
        }
        lua.addProperty("script", "return setBlock==nil and math.random==nil and isSelected==nil and player_x==nil");
        require(CellCondition.compile(c, rule).test(origin));
        lua.addProperty("script", "setBlock(x,y,z,blocks.stone); return true");
        reject(() -> CellCondition.compile(c, rule).test(origin), "Lua condition runtime");
        lua.addProperty("script", "return getBlock(x+1,y,z) == blocks.stone");
        reject(() -> CellCondition.compile(c, rule).test(origin), "cannot read");
        lua.addProperty("script", "return getBlock(x-1,y,z) == blocks.air");
        reject(() -> CellCondition.compile(c, rule).test(origin), "Include");
        lua.addProperty("script", "return (");
        reject(() -> CellCondition.compile(c, rule), "Lua condition syntax");
        lua.addProperty("script", "while true do end");
        reject(() -> CellCondition.compile(c, rule).test(origin), "budget exceeded");
        changes(c, Map.of());
    }

    private static void analysis() {
        var origin = BlockPos.ZERO;
        var stone = Blocks.STONE.defaultBlockState();
        var world = canvas(origin, origin.east(), Map.of(origin, stone), Map.of(), "plains");
        var args = config("{op:'analyze',source:'world'}");
        var cfg = config("{}");
        var data = ToolSelection.query(world, AxiomTool.ANALYZE, cfg, null, args);
        args.addProperty("blockOffset", 1);
        var detached = ToolSelection.query(world, AxiomTool.ANALYZE, cfg, null, args);
        require(detached.get("independentPage").getAsBoolean()
                && detached.get("pageNotice").getAsString().contains("Do not merge"));
        args.add("analysisVersion", data.get("analysisVersion"));
        var next = ToolSelection.query(world, AxiomTool.ANALYZE, cfg, null, args);
        require(next.getAsJsonObject("blocks").size() == 1
                && next.getAsJsonObject("blocks").get("minecraft:stone").getAsInt() == 1);
        var swapped = canvas(origin, origin.east(), Map.of(origin.east(), stone), Map.of(), "plains");
        var rebiomed = canvas(origin, origin.east(), Map.of(origin, stone), Map.of(), "desert");
        for (var changed : java.util.List.of(swapped, rebiomed)) {
            reject(() -> ToolSelection.query(changed, AxiomTool.ANALYZE, cfg, null, args), "Analysis changed");
        }
        args.addProperty("source", "design");
        reject(() -> ToolSelection.query(world, AxiomTool.ANALYZE, cfg, null, args), "Analysis changed");
    }

    private static void biomes() {
        var low = new BlockPos(-4, -4, -4);
        var high = new BlockPos(3, 3, -1);
        var c = canvas(low, high, Map.of(), Map.of(), "plains", "forest", "desert", "forest");
        var input = config("""
                {biome:'desert',fillVertically:true,
                 sourceSelector:{op:'box_select',config:{box:{from:[-4,0,-4],to:[-1,0,-1]}}}}
                """);
        var cells = AxiomRunner.biomes(c, AxiomTool.SET_BIOME, input, false);
        require(cells.equals(Set.of(low)) && c.report().get("touchedBiomeCells").getAsInt() == 2
                && c.report().get("changedBiomeCells").getAsInt() == 1
                && c.report().get("biomeVolume").getAsInt() == 64);
        var paint = config("{biome:'minecraft:plains',points:[[-1,-1,-1],[1,-1,-1]],radius:0}");
        var horizontal = AxiomRunner.biomes(c, AxiomTool.BIOME_PAINTER, paint, false);
        require(horizontal.equals(Set.of(new BlockPos(0, -4, -4))));
        c.filter(p -> !p.equals(low.above(4)));
        reject(() -> AxiomRunner.biomes(c, AxiomTool.SET_BIOME, input, true), "selector cuts");
        changes(c, Map.of());
        var clipped = canvas(low, high.west(), Map.of(), Map.of(), "plains", "forest", "forest", "plains");
        reject(() -> AxiomRunner.biomes(clipped, AxiomTool.SET_BIOME, config("{biome:'forest'}"), false),
                "from/to cuts");
        var missing = canvas(low, low.offset(3, 3, 3), Map.of());
        reject(() -> AxiomRunner.biomes(missing, AxiomTool.SET_BIOME, config("{biome:'forest'}"), false),
                "Missing original biome");
    }

    private static void require(boolean ok) {
        if (!ok) {
            throw new AssertionError("Unexpected mask, analysis page or biome footprint");
        }
    }
}
