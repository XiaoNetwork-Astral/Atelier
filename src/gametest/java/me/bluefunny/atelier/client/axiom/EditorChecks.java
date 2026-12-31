package me.bluefunny.atelier.client.axiom;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.axiom.AxiomCanvas;
import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.protocol.Values;

public final class EditorChecks {
    private EditorChecks() {
    }

    private static final String LO = "'from':[-10,112,-10],'to':[11,133,11]";
    private static final String PATH = "'points':[[0,120,0],[2,120,0]]";
    private static final String BRUSH = PATH + ",'radius':3";
    private static final String BLOCK = "'block':'gold_block'";
    private static final String COLORS = "'palette':['gold_block','diamond_block']";
    private static final String SOURCE = "'source':{'from':[-1,119,0],'to':[0,120,1]}";
    private static final String SEED = "'at':[0,120,0]";

    private static String args(AxiomTool tool) {
        return switch (tool) {
            case ANALYZE, DRAIN, FILL_NEAREST, SMOOTH_SNOW, WATERLOG, UPDATE_BLOCKS, HOLLOW -> "";
            case SIMULATE_GRAVITY -> "'sourceSelector':{'op':'box_select','config':{'box':{'from':[-1,124,0]}}}";
            case SMOOTH_SELECTION -> SOURCE + ",'sigma':0.3";
            case MOVE_SELECTION -> SOURCE + ",'offset':[1,0,0]";
            case MATERIAL_GRADIENT -> "'start':'stone','end':'gold_block','steps':4";
            case TASK_SYMMETRY -> "'mode':'get'";
            case REBUILD, MAGIC_SELECT -> SEED;
            case MASK -> "'match':'stone'";
            case EXPAND -> SOURCE;
            case BOX_SELECT -> "'box':{'from':[0,119,0],'to':[0,120,1]}";
            case FREEHAND_SELECT, DISTORT, ROUGHEN, BLEND -> BRUSH;
            case SCULPT_DRAW -> BRUSH + ",'strength':2";
            case WELD -> BRUSH + "," + BLOCK;
            case SMOOTH -> BRUSH + ",'blockRatio':0.5";
            case LASSO_SELECT -> "'points':[[0,120,0],[5,120,0],[0,120,6]]";
            case RULER, ANNOTATION -> PATH;
            case PAINTER, FREEHAND_DRAW, ROCK -> BRUSH + "," + BLOCK;
            case NOISE_PAINTER -> BRUSH + "," + COLORS;
            case GRADIENT_PAINTER -> BRUSH + "," + COLORS + ",'start':[0,120,0],'end':[3,120,0]";
            case SCRIPT_BRUSH -> BRUSH + "," + BLOCK
                    + ",'script':'if player_x and player_y and player_z and player_yaw and player_pitch then return activeBlockState end'";
            case MELT -> BRUSH;
            case SHATTER -> BRUSH + ",'width':2,'scale':8";
            case ELEVATION, SLOPE -> BRUSH + ",'height':2";
            case STAMP -> SOURCE + ",'points':[[1,123,0]]";
            case TEXT -> "'at':[-3,120,-2],'text':'A','size':10,'useFullBlocks':true," + BLOCK;
            case SHAPE -> "'type':'sphere','center':[0,120,0],'size':[5,5,5]," + BLOCK;
            case PATH -> PATH + "," + BLOCK;
            case MODELLING -> "'sections':[[[0,120,0],[4,120,0]],[[0,121,4],[4,120,4]]]," + BLOCK;
            case FLOODFILL, FLOOD_CHECK -> SEED + ",'compare':'block'," + BLOCK;
            case FLUID_BALL -> BRUSH + ",'block':'water','flowLength':1";
            case EXTRUDE -> SEED + ",'count':2";
            case MODIFY -> SOURCE + ",'rotate':90,'at':[3,123,2]";
            case BUILDER_MOVE, BUILDER_CLONE, BUILDER_STACK, BUILDER_SMEAR -> SOURCE + ",'offset':[0,4,0]";
            case BUILDER_ERASE -> SOURCE;
            case BUILDER_EXTRUDE -> SEED;
            case BUILDER_MIRROR -> SOURCE + ",'axis':'y','center':[0,121,0]";
            case FILL -> BLOCK;
            case REPLACE, REPLACE_COPY_PROPERTIES -> "'match':'stone'," + BLOCK;
            case TYPE_REPLACE -> "'match':'red_wool','block':'white_wool'";
            case GENERATE_COLOUR_FIELD, AUTOSHADE -> COLORS;
            case DISTORT_SELECTION -> SOURCE + ",'distance':1,'seed':19";
            case BIOME_PAINTER, SET_BIOME -> throw new IllegalArgumentException("Use an aligned biome fixture");
        };
    }

    private static JsonObject input(AxiomTool tool, String cfg) {
        var request = JsonParser.parseString("{" + LO + ",'op':'" + tool.id() + "','config':{" + cfg + "}}")
                .getAsJsonObject();
        switch (tool) {
            case MATERIAL_GRADIENT, TASK_SYMMETRY -> {
                request.remove("from");
                request.remove("to");
            }
            case AUTOSHADE, HOLLOW, SMOOTH_SNOW, FILL_NEAREST, UPDATE_BLOCKS -> request.add("selector",
                    JsonParser.parseString("{op:'box_select',config:{box:{from:[-6,116,-6],to:[6,125,6]}}}"));
        }
        return request;
    }

    public static JsonObject example(AxiomTool tool) {
        if (tool == AxiomTool.SHAPE) {
            return input(tool, "'type':'cuboid','center':[0,120,0],'size':[4,4,4],'centerEvenDiameters':false,"
                    + BLOCK + ",'only':['stone','oak_stairs[facing=east]','minecraft:air']");
        }
        if (tool == AxiomTool.FLUID_BALL) {
            return input(tool, "'block':'water','points':[[0,120,-1]],'radius':1,'flowLength':0,'fillEdges':false");
        }
        return input(tool, args(tool));
    }

    public static Map<BlockPos, BlockImage> expected(
            JsonObject scene, AxiomTool tool, JsonObject input) {
        AxiomTool.check(input, true);
        var output = AxiomRunner.calculate(scene, tool, input);
        return AxiomCanvas.decode(Values.box(input), output.get("data").getAsString());
    }

    public static void check(JsonObject scene) {
        var errors = new LinkedHashMap<String, Throwable>();
        try {
            ToolBehaviorChecks.run();
        } catch (RuntimeException | AssertionError e) {
            errors.put("independent fixtures", e);
            e.printStackTrace();
        }
        for (var tool : AxiomTool.values()) {
            if (tool == AxiomTool.SET_BIOME || tool == AxiomTool.BIOME_PAINTER) {
                continue;
            }

            try {
                var args = input(tool, args(tool));
                AxiomTool.check(args, tool.edit());
                var result = AxiomRunner.calculate(scene, tool, args);
                if (tool.edit()) {
                    var changes = AxiomCanvas.decode(Values.box(args), result.get("data").getAsString());
                    if (changes.isEmpty()) {
                        throw new AssertionError("Empty delta");
                    }
                    if (tool == AxiomTool.SCRIPT_BRUSH
                            && changes.values().stream().anyMatch(i -> !i.state().is(Blocks.GOLD_BLOCK))) {
                        throw new AssertionError("Unexpected Lua material");
                    }

                    System.out.println("Editor " + tool + " writes " + changes.size());
                } else {
                    String query = result.toString();
                    System.out
                            .println("Editor " + tool + " query " + query.substring(0, Math.min(100, query.length())));
                }
            } catch (Throwable failure) {
                errors.put(tool.id(), failure);
                System.out.println("Tool failure " + tool + " " + failure);
                failure.printStackTrace();
            }
        }

        if (!errors.isEmpty()) {
            throw new AssertionError(errors);
        }
        for (var tweak : List.of("'mode':'translate','offset':[1,0,0],'relative':true,'copies':2",
                "'mode':'rotate','angle':30,'center':[0,120,0],'copies':4,'translation':[0,1.5,0]",
                "'mode':'twist','angle':45,'axis':'x'",
                "'mode':'revolve','angle':180,'axis':'z','translation':[0,0,3]")) {
            var args = input(AxiomTool.MODIFY, SOURCE + ",'at':[0,124,0]," + tweak);
            AxiomTool.check(args, true);
            var output = AxiomRunner.calculate(scene, AxiomTool.MODIFY, args);
            if (AxiomCanvas.decode(Values.box(args), output.get("data").getAsString()).isEmpty()) {
                throw new AssertionError(tweak);
            }
        }

        var airInput = input(AxiomTool.FLOODFILL, "'at':[1,130,1],'compare':'block'," + BLOCK);
        var airResult = expected(scene, AxiomTool.FLOODFILL, airInput);
        var original = new Canvas(scene);
        var origin = new BlockPos(1, 130, 1);
        if (!original.at(origin).isAir() || !airResult.containsKey(origin)) {
            throw new AssertionError("Missing air seed " + original.at(origin) + " in " + airResult.size() + " cells");
        }
        for (var pos : airResult.keySet()) {
            if (!original.at(pos).isAir()) {
                throw new AssertionError("Air fill reached " + original.at(pos) + " at " + pos);
            }
        }

        for (String script : List.of("while true do end", "return debug.getregistry()", "return io.open(1)",
                "setBlock(x,y+500,z,blocks.gold_block)")) {
            try {
                var input = input(AxiomTool.SCRIPT_BRUSH, BRUSH + ",'script':'" + script + "'");
                AxiomRunner.calculate(scene, AxiomTool.SCRIPT_BRUSH, input);
                throw new AssertionError("Unbounded script");
            } catch (IllegalArgumentException expected) {
                System.out.println("Rejected brush " + expected.getMessage());
            }
        }
    }
}
