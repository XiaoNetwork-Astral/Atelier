package me.bluefunny.atelier.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.junit.jupiter.api.Test;

final class AxiomToolTest {
    private static final Set<AxiomTool> ATELIER_CANVAS_QUERIES = Set.of(AxiomTool.ANALYZE, AxiomTool.MASK,
            AxiomTool.EXPAND, AxiomTool.DISTORT_SELECTION, AxiomTool.REBUILD, AxiomTool.SMOOTH_SELECTION,
            AxiomTool.MOVE_SELECTION, AxiomTool.MATERIAL_GRADIENT);

    private static JsonObject parse(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void idsAreUniqueAndEveryOperationHasOneEntryPoint() {
        var ids = new HashSet<String>();
        for (var tool : AxiomTool.values()) {
            assertTrue(ids.add(tool.id()));
            var args = new JsonObject();
            args.addProperty("op", tool.id());
            assertEquals(tool, AxiomTool.check(args, tool.edit()));
            assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, !tool.edit()));
            assertEquals(ATELIER_CANVAS_QUERIES.contains(tool), tool.nativePermissions().isEmpty(), tool.id());
        }

        assertTrue(ids.containsAll(Set.of("distort_selection", "move_selection", "smooth_selection",
                "material_gradient", "builder_mirror", "task_symmetry")));
    }

    @Test
    void selectionWarpsStayReadOnlyAndComposeWithoutDroppingPermissions() {
        var warp = parse("""
                {"op":"distort_selection", "config":{"seed":19},
                 "selector":{"op":"box_select","config":{"box":{"from":[0,0,0]}}}}
                """);
        assertEquals(AxiomTool.DISTORT_SELECTION, AxiomTool.check(warp, false));
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(warp, true));
        var apply = parse("""
                {"op":"fill","config":{"block":"stone"},
                 "selector":{"op":"freehand_select","config":{"points":[[0,0,0]]},"steps":[
                    {"combine":"transform","op":"expand","config":{"amount":2}},
                    {"combine":"transform","op":"distort_selection","config":{"seed":19}}]}}
                """);
        assertEquals(AxiomTool.FILL, AxiomTool.check(apply, true));
        assertEquals(Set.of(AxiomTool.FILL, AxiomTool.FREEHAND_SELECT, AxiomTool.EXPAND, AxiomTool.DISTORT_SELECTION),
                AxiomTool.instruments(apply).tools());
        var stage = AxiomTool.steps(apply.getAsJsonObject("selector")).getFirst();
        stage.addProperty("op", "box_select");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(apply, true));
        stage.addProperty("op", "expand");
        stage.addProperty("combine", "add");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(apply, true));
    }

    @Test
    void luaConditionsSeparateReadAccessAndSurviveEverySelectionPath() {
        var read = parse("""
                {"op":"mask","config":{"match":{"all":["stone",{"offset":{"by":[0,1,0],
                 "match":{"not":{"lua":{"script":"return x == 2"}}}}}]}}}
                """);
        var lookup = AxiomTool.instruments(read);
        assertTrue(lookup.scriptRead());
        assertEquals(Set.of(AxiomTool.MASK), lookup.tools());
        var composition = parse("""
                {"op":"box_select","config":{"box":{"from":[0,0,0]}},"steps":[
                 {"op":"mask","combine":"intersect","config":{"match":{"lua":{"script":"return y>0"}}}}]}
                """);
        var action = parse("{\"op\":\"fill\"}");
        action.add("selector", composition);
        var expected = Set.of(AxiomTool.FILL, AxiomTool.BOX_SELECT, AxiomTool.MASK, AxiomTool.SCRIPT_BRUSH);
        assertEquals(expected, AxiomTool.instruments(action).tools());
        var readSelection = parse("{\"op\":\"analyze\"}");
        readSelection.add("selector", composition);
        assertTrue(AxiomTool.instruments(readSelection).scriptRead());
        var stamp = parse("{\"op\":\"stamp\",\"config\":{}}");
        stamp.getAsJsonObject("config").add("sourceSelector", composition);
        assertEquals(Set.of(AxiomTool.STAMP, AxiomTool.MASK, AxiomTool.BOX_SELECT, AxiomTool.SCRIPT_BRUSH),
                AxiomTool.instruments(stamp).tools());
        var source = parse("""
                {"op":"fill_nearest","config":{"sourceMatch":{"neighbor":{"lua":{"script":"return true"}}}}}
                """);
        assertEquals(Set.of(AxiomTool.FILL_NEAREST, AxiomTool.SCRIPT_BRUSH), AxiomTool.instruments(source).tools());
        var plain = parse("""
                {"op":"mask","config":{"match":{"any":["minecraft:stone",{"air":false}]}}}
                """);
        assertFalse(AxiomTool.instruments(plain).scriptRead());
    }

    @Test
    void nativeToolsPreserveTheirSelectionAndWritePermissions() {
        assertEquals(Set.of(AxiomPermission.TOOL_BOXSELECT), AxiomTool.BOX_SELECT.nativePermissions());
        assertEquals(Set.of(AxiomPermission.TOOL_RULER), AxiomTool.RULER.nativePermissions());
        assertEquals(Set.of(AxiomPermission.TOOL_PAINTER, AxiomPermission.BUILD_SECTION),
                AxiomTool.PAINTER.nativePermissions());
        assertEquals(Set.of(AxiomPermission.BUILD_SECTION), AxiomTool.FILL.nativePermissions());
    }

    @Test
    void everySelectionDependencyIsRecheckedBeforeWriting() {
        var args = parse(
                "{'op':'painter','selector':{'op':'box_select','config':{},'steps':[{'combine':'subtract','op':'magic_select','config':{}},{'combine':'intersect','op':'freehand_select','config':{}}]}}");
        AxiomTool.check(args, true);
        assertEquals(Set.of(AxiomTool.PAINTER, AxiomTool.BOX_SELECT, AxiomTool.MAGIC_SELECT, AxiomTool.FREEHAND_SELECT),
                AxiomTool.instruments(args).tools());
        var extra = args.getAsJsonObject("selector").getAsJsonArray("steps").get(0).getAsJsonObject();
        extra.addProperty("op", "rebuild");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
        extra.addProperty("op", "painter");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
    }

    @Test
    void noisePainterRejectsGradientInterpolationWithoutChangingOtherPaintFields() {
        var args = parse("{'op':'noise_painter','config':{'palette':['stone','dirt'],'seed':3,'surface':true}}");
        assertEquals(AxiomTool.NOISE_PAINTER, AxiomTool.check(args, true));

        args.getAsJsonObject("config").addProperty("gradientInterpolation", 1);
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));

        for (var tool : List.of(AxiomTool.PAINTER, AxiomTool.GRADIENT_PAINTER)) {
            args.addProperty("op", tool.id());
            assertEquals(tool, AxiomTool.check(args, true));
        }
    }

    @Test
    void shapeAcceptsExplicitAlignmentAndOnlyFilters() {
        for (String only : List.of("'oak_stairs[facing=east,waterlogged=false]'",
                "['oak_stairs[facing=east,waterlogged=false]','stone']")) {
            var args = parse("{'op':'shape','config':{'centerEvenDiameters':false,'only':" + only + "}}");
            assertEquals(AxiomTool.SHAPE, AxiomTool.check(args, true));
        }
    }

    @Test
    void terrainFusionIsSpecificToShape() {
        var args = parse("{'op':'shape','config':{'metaballRange':3}}");
        assertEquals(AxiomTool.SHAPE, AxiomTool.check(args, true));
        args.addProperty("op", "sculpt_draw");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
    }

    @Test
    void localMetadataAndGeometrySkipSceneOnlyWhenIndependentOfWorldState() {
        for (var raw : List.of("{'op':'ruler','config':{'points':[[0,0,0],[1,0,0]]}}",
                "{'op':'annotation','config':{'mode':'erase','id':'a1b5b25b-b1c6-447a-8350-a8aa85508f2e'}}",
                "{'op':'rebuild','config':{'mode':'cancel'}}",
                "{'op':'material_gradient','config':{'start':'stone','end':'gold_block','steps':7}}",
                "{'op':'task_symmetry','config':{'mode':'get'}}",
                "{'op':'annotation','config':{'mode':'clear'}}")) {
            var args = parse(raw);
            assertTrue(AxiomTool.check(args, false).metadataOnly(args));
        }

        for (var raw : List.of("{'op':'analyze'}", "{'op':'annotation','config':{'text':'test'}}",
                "{'op':'annotation','config':{'mode':'image'}}")) {
            var args = parse(raw);
            assertFalse(AxiomTool.check(args, false).metadataOnly(args));
        }
    }

    @Test
    void queriesValidateTheirOwnInputInsteadOfIgnoringUnsupportedOptions() {
        var leak = parse("{'op':'flood_check','config':{'at':[0,64,0],'block':'water'}}");
        assertEquals(Set.of(AxiomPermission.TOOL_FLOODFILL), AxiomTool.check(leak, false).nativePermissions());
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(leak, true));
        for (var raw : List.of("{'op':'ruler','config':{'mode':'compass','closed':true}}",
                "{'op':'ruler','config':{'direction':'up'}}", "{'op':'ruler','config':{'mode':'unknown'}}",
                "{'op':'annotation','config':{'mode':'text'},'selector':{'op':'box_select','config':{}}}")) {
            assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(parse(raw), false), raw);
        }
    }

    @Test
    void modeDependentFieldsCannotBeSilentlyIgnored() {
        for (var raw : List.of("{'op':'modify','config':{'angle':30}}",
                "{'op':'modify','config':{'mode':'translate','center':[0,80,0]}}",
                "{'op':'modify','config':{'translation':[0,1,0]}}",
                "{'op':'modify','config':{'mode':'translate','relative':true}}",
                "{'op':'modify','config':{'revolve':180,'angle':90}}",
                "{'op':'path','config':{'catenarySlack':0.25}}",
                "{'op':'path','config':{'rasterization':'bresenham','radiusEasing':'linear'}}",
                "{'op':'path','config':{'section':'template','radiusEasing':['smooth']}}",
                "{'op':'script_brush','config':{'parameters':[]}}",
                "{'op':'elevation','config':{'mode':'level','height':0}}",
                "{'op':'elevation','config':{'mode':'absolute','height':300,'targetY':10}}")) {
            assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(parse(raw), true), raw);
        }

        for (var raw : List.of("{'op':'modify','config':{'rotate':90,'axis':'z','scale':2}}",
                "{'op':'modify','config':{'mode':'rotate','angle':30,'center':[0,80,0],'translation':[0,1,0]}}",
                "{'op':'modify','config':{'revolve':180,'axis':'x'}}",
                "{'op':'path','config':{'section':'ribbon','radiusEasing':'smooth'}}",
                "{'op':'script_brush','config':{'parameters':{'shape':{'n':{'type':'integer','default':1}}}}}",
                "{'op':'modify','config':{'copies':2,'offset':[1,0,0],'relative':true}}",
                "{'op':'path','config':{'curveType':'catenary','catenarySlack':0.25,'catenaryInverted':true}}",
                "{'op':'elevation','config':{'mode':'absolute','height':300,'rate':2}}")) {
            var args = parse(raw);
            assertEquals(AxiomTool.find(args.get("op").getAsString()), AxiomTool.check(args, true), raw);
        }
    }

    @Test
    void templateSourcesTransformsAndDestinationsRetainIndependentRequirements() {
        var args = parse("""
                {"op":"builder_clone","config":{"sourceSelector":{"op":"magic_select","config":{"at":[1,2,3]},
                "steps":[{"combine":"transform","op":"move_selection","config":{"axis":"y","rotate":90}},
                         {"combine":"transform","op":"smooth_selection","config":{"sigma":1}}]}},
                "selector":{"op":"box_select","config":{},"steps":[
                    {"combine":"subtract","op":"lasso_select","config":{}}]}}
                """);
        assertEquals(AxiomTool.BUILDER_CLONE, AxiomTool.check(args, true));
        assertEquals(Set.of(AxiomTool.BUILDER_CLONE, AxiomTool.MAGIC_SELECT, AxiomTool.MOVE_SELECTION,
                AxiomTool.SMOOTH_SELECTION, AxiomTool.BOX_SELECT, AxiomTool.LASSO_SELECT),
                AxiomTool.instruments(args).tools());
        args.addProperty("taskSymmetry", true);
        assertTrue(AxiomTool.instruments(args).tools().contains(AxiomTool.TASK_SYMMETRY));
        var config = args.getAsJsonObject("config");
        config.add("source", parse("{'from':[0,0,0]}"));
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
        args.addProperty("op", "path");
        config.addProperty("section", "template");
        assertEquals(AxiomTool.PATH, AxiomTool.check(args, true));
        config.getAsJsonObject("sourceSelector").addProperty("op", "fill");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
    }

    @Test
    void noUnrecognizedOptionsOrNestedExpressions() {
        for (var raw : List.of("{'op':'box_select','config':{'radius':2}}",
                "{'op':'painter','selector':{'op':'box_select','config':{},'steps':[{'combine':'add','op':'mask','config':{},'steps':[]}]}}",
                "{'op':'floodfill','selector':{'op':'box_select','config':{},'steps':[{'combine':'unknown','op':'mask','config':{}}]}}")) {
            var args = parse(raw);
            assertThrows(IllegalArgumentException.class,
                    () -> AxiomTool.check(args, AxiomTool.find(args.get("op").getAsString()).edit()));
        }
    }
}
