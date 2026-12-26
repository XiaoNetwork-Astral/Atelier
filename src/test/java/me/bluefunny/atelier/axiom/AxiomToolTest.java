package me.bluefunny.atelier.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

final class AxiomToolTest {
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
            assertTrue(!tool.nativePermissions().isEmpty());
        }

        assertEquals(58, ids.size());
    }

    @Test
    void everySelectionDependencyIsRecheckedBeforeWriting() {
        var args = parse(
                "{'op':'painter','selector':{'op':'box_select','config':{},'steps':[{'combine':'subtract','op':'magic_select','config':{}},{'combine':'intersect','op':'freehand_select','config':{}}]}}");
        AxiomTool.check(args, true);
        assertEquals(Set.of(AxiomTool.PAINTER, AxiomTool.BOX_SELECT, AxiomTool.MAGIC_SELECT, AxiomTool.FREEHAND_SELECT),
                AxiomCanvas.tools(args));
        var extra = args.getAsJsonObject("selector").getAsJsonArray("steps").get(0).getAsJsonObject();
        extra.addProperty("op", "rebuild");
        assertThrows(IllegalArgumentException.class, () -> AxiomTool.check(args, true));
        extra.addProperty("op", "painter");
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
