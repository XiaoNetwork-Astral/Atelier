package me.bluefunny.atelier.edit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;

import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.ToolRole;

final class NbtPatchTest {
    private static JsonObject object(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static NbtPatch patch(String s) {
        return new NbtPatch(object(s));
    }

    private static NbtPatch set(String field, String value) {
        var request = object("{\"set\":[{\"path\":[\"" + field + "\"]}]}");
        request.getAsJsonArray("set").get(0).getAsJsonObject().addProperty("value", value);
        return new NbtPatch(request);
    }

    @Test
    void literalPathsPreserveTypesAndDoNotMutateTheSource() throws Exception {
        var initial = TagParser.parseCompoundFully("{a:{b:8s},list:[{key:0b},{key:1b}],other:7L}");
        var original = initial.copy();
        var edit = patch("""
                {"set":[{"path":["list","0","key"],"value":"2b"},{"path":["a.b"],"value":"1s"},
                {"path":["new","foo:bar"],"value":"[I;1,2,3]"}],"remove":[{"path":["a","b"]}]}
                """);
        var result = edit.apply(initial);
        assertEquals(original, initial);
        assertEquals(TagParser.parseCompoundFully(
                "{a:{},'a.b':1s,list:[{key:2b},{key:1b}],other:7L,new:{'foo:bar':[I;1,2,3]}}"), result);
        assertTrue(NbtPatch.retained(result, result.copy()));
        assertFalse(NbtPatch.retained(result, initial));
    }

    @Test
    void removingAListItemChecksTheShiftedContents() throws Exception {
        var edit = patch("""
                {"remove":[{"path":["items","0"]}]}
                """);
        var source = TagParser.parseCompoundFully("{items:[5,7]}");
        var result = edit.apply(source);
        assertEquals(TagParser.parseCompoundFully("{items:[7]}"), result);
        assertTrue(NbtPatch.retained(result, result));
        assertFalse(NbtPatch.retained(result, source));
    }

    @Test
    void deniesReservedPathsAndAbusiveDepthOrSize() {
        for (String field : List.of("id", "x", "y", "z", "keepPacked")) {
            assertThrows(IllegalArgumentException.class, () -> set(field, "0"));
        }

        assertThrows(IllegalArgumentException.class, () -> set("v", "[".repeat(10000) + "1" + "]".repeat(10000)));
        assertThrows(IllegalArgumentException.class, () -> set("v", "'a'" + " ".repeat(6) + "suffix"));
        assertThrows(IllegalArgumentException.class, () -> set("v", "x".repeat(32769)));
        assertThrows(IllegalArgumentException.class, () -> set("v", "[I;1,2,"));
        assertThrows(IllegalArgumentException.class, () -> patch("{\"set\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> patch("""
                {"remove":[{"path":["a"]}]}
                """).apply(new CompoundTag()));
        assertThrows(IllegalArgumentException.class, () -> patch("""
                {"set":[{"path":["x"],"value":1}]}
                """));
    }

    @Test
    void rejectsLossyNumericArrayCasts() throws Exception {
        var edit = patch("""
                {"set":[{"path":["values","0"],"value":"256"}]}
                """);
        var data = TagParser.parseCompoundFully("{values:[B;1b]}");
        assertThrows(IllegalArgumentException.class, () -> edit.apply(data));
        assertFalse(NbtPatch.retained(data, TagParser.parseCompoundFully("{values:[B;]}")));
    }

    @Test
    void firstDecodeMustKeepUntouchedSiblingsAndNestedFields() throws Exception {
        var contents = TagParser.parseCompoundFully(
                "{CustomName:'Old',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1s}}");
        var edited = set("CustomName", "'Cargo'").apply(contents);
        assertTrue(NbtPatch.retained(edited, edited.copy()));
        for (String invalid : List.of("{CustomName:'Cargo',other:{number:1s}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond'}],other:{number:1s}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1}}",
                "{CustomName:'Cargo',Items:[{Slot:7b,id:'minecraft:diamond',count:5}],other:{number:1s},newKey:1}")) {
            assertFalse(NbtPatch.retained(edited, TagParser.parseCompoundFully(invalid)), invalid);
        }
    }

    @Test
    void runningDataMayRegainOnlyTheExactStartupFields() throws Exception {
        var input = TagParser.parseCompoundFully("{init:1b,speed:42}");
        var saved = TagParser.parseCompoundFully("{speed:42,progress:{elapsed:60L}}");
        var reloaded = TagParser.parseCompoundFully("{init:1b,speed:42,progress:{elapsed:60L}}");
        assertTrue(NbtPatch.preservesRunningData(input, saved, reloaded));
        assertTrue(NbtPatch.preservesRunningData(input, saved, saved.copy()));

        for (String invalid : List.of("{speed:42}", "{speed:41,progress:{elapsed:60L}}",
                "{speed:42,progress:{elapsed:60}}", "{speed:42,progress:{elapsed:60L},init:1}",
                "{speed:42,progress:{elapsed:60L},newKey:1b}")) {
            assertFalse(NbtPatch.preservesRunningData(input, saved, TagParser.parseCompoundFully(invalid)), invalid);
        }
    }

    @Test
    void validatesRolesAndExactFieldPlacement() {
        assertTrue(ToolRole.OBSERVER.allows("atelier_nbt", "diff"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_nbt", "simulate"));
        assertFalse(ToolRole.OBSERVER.allows("atelier_nbt", "patch"));
        assertTrue(ToolRole.BUILDER.allows("atelier_nbt", "patch"));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_nbt", object("""
                {"op":"read","at":[1,2,3],"nbt":{}}
                """)));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_nbt", object("""
                {"op":"simulate","at":[1,2,3],"block":"chest","nbt":{}}
                """)));
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_scratch", object("""
                {"op":"allocate","size":[1,2,3],"preset":"small"}
                """)));
        ToolCatalog.expandOptions("atelier_scratch", object("{\"op\":\"allocate\",\"preset\":\"huge\"}"));
    }
}
