package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.TagParser;

import me.bluefunny.atelier.edit.BuildPlan;
import me.bluefunny.atelier.edit.NbtPatch;

final class ToolCatalogTest {
    @Test
    void entityCommandsAreScopedAndCannotCarryPlayerApproval() {
        assertTrue(strings(ToolCatalog.help("context").getAsJsonArray("topics")).contains("entity"));
        for (var role : Set.of(ToolRole.OBSERVER, ToolRole.BUILDER)) {
            assertFalse(role.allows("atelier_entity", "create"));
            assertFalse(role.allows("atelier_axiom_query", "task_symmetry"));
            assertTrue(role.allows("atelier_axiom_query", "move_selection"));
        }
        for (var entry : ToolCatalog.help("entity").getAsJsonArray("examples")) {
            var args = entry.getAsJsonObject();
            ToolCatalog.expandOptions("atelier_entity", args);
            args.addProperty("entityTicket", "forged");
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity", args));
        }
        for (var raw : Set.of("{op:'delete'}", "{op:'move',from:[0,0,0]}", "{op:'entity_commit'}",
                "{op:'list',from:[0,0,0],to:[1,1,1],offset:[2,0,0]}",
                "{op:'edit',from:[0,0,0],to:[1,1,1],config:{}}", "{op:'create',at:[0,0,0]}")) {
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity",
                    JsonParser.parseString(raw).getAsJsonObject()), raw);
        }
    }

    @Test
    void markerEditsRequireOneExplicitIdentityAndCannotCarryDisplayOrDataFields() {
        var request = JsonParser.parseString("""
                {"op":"edit","type":"minecraft:marker","from":[0,64,0],"to":[3,66,3],
                 "config":{"area":{"from":[2,64,2],"to":[4,65,4]}}}
                """).getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity", request));
        var ids = new JsonArray();
        ids.add("cc5c3d55-a45a-4bc8-8dda-eb0cc73c1bce");
        request.add("ids", ids);
        ToolCatalog.expandOptions("atelier_entity", request);
        var config = request.getAsJsonObject("config");
        config.addProperty("name", "影院：" + "东".repeat(61));
        ToolCatalog.expandOptions("atelier_entity", request);
        for (var name : Set.of("西".repeat(65), "入口\n出口", "左\u202E右")) {
            config.addProperty("name", name);
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity", request));
        }
        config.remove("name");
        for (var key : Set.of("data", "text", "kind", "nbt")) {
            var invalid = request.deepCopy();
            invalid.getAsJsonObject("config").addProperty(key, "unexpected");
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity", invalid));
        }
        ids.add("7cba5043-c90c-4e9c-a75c-adf768542a98");
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_entity", request));
    }

    @Test
    void textOnlyObserverDiscoversOnlyToolsAvailableToTheAssignment() {
        var help = ToolCatalog.help("context", false, true, ToolRole.OBSERVER);
        assertEquals(Set.of("context", "section", "survey", "nbt", "scratch", "axiom", "axiom_query", "action", "team"),
                strings(help.getAsJsonArray("topics")));
        assertFalse(usage(help).contains("atelier_message"));
        assertFalse(usage(ToolCatalog.help("survey", false, true, ToolRole.OBSERVER)).contains("options.image"));
        var noImage = assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.help("capture", false, true, ToolRole.BUILDER));
        assertTrue(noImage.getMessage().contains("survey map or section"));

        var denied = assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.help("atelier_project", true, true, ToolRole.BUILDER));
        assertTrue(denied.getMessage().contains("main agent"));
        assertTrue(strings(ToolCatalog.help("context").getAsJsonArray("topics")).contains("project"));
        assertTrue(strings(ToolCatalog.help("context").getAsJsonArray("topics")).contains("message"));
        assertFalse(strings(ToolCatalog.help("context", true, true, ToolRole.LEAD).getAsJsonArray("topics"))
                .contains("message"));
    }

    @Test
    void workersCanResolveCameraNamesWithoutBeingSentToProject() {
        for (var role : new ToolRole[]{ToolRole.BUILDER, ToolRole.OBSERVER}) {
            var help = ToolCatalog.help("atelier_capture", true, true, role);
            assertTrue(usage(help).contains("cameraSource"));
            assertTrue(usage(help).contains("from/to"));
            assertTrue(usage(help).contains("主代理"));
            assertFalse(usage(help).contains("project list"));
            boolean offersSave = false;
            for (var example : help.getAsJsonArray("examples")) {
                var args = example.getAsJsonObject();
                offersSave |= args.has("save");
                role.check("atelier_capture", args);
                ToolCatalog.expandOptions("atelier_capture", args);
            }
            assertEquals(role == ToolRole.BUILDER, offersSave);
        }
        assertTrue(usage(ToolCatalog.help("capture")).contains("project list"));
    }

    @Test
    void observerHelpRetainsInspectionAndTemporaryExperimentsWithoutWorldEdits() {
        var help = ToolCatalog.help("nbt", true, true, ToolRole.OBSERVER);
        assertEquals(Set.of("inspect", "read", "diff"), advertisedOperations(help));
        assertTrue(usage(help).contains("nextOffset"));
        assertTrue(usage(help).contains("snapshot"));
        assertTrue(usage(help).contains("changedPaths"));
        assertFalse(usage(help).contains("action present"));
        assertFalse(usage(help).contains("simulate"));
        assertFalse(usage(ToolCatalog.help("axiom_query", true, true, ToolRole.OBSERVER)).contains("编辑使用设计来源"));
        assertTrue(usage(ToolCatalog.help("axiom_query", true, true, ToolRole.BUILDER)).contains("编辑使用设计来源"));
        var scratch = usage(ToolCatalog.help("scratch", true, true, ToolRole.OBSERVER));
        assertTrue(scratch.contains("parts[].nbt"));
        assertTrue(scratch.contains("ifPresent"));
        assertFalse(scratch.contains("export"));
        assertFalse(usage(ToolCatalog.help("action", true, true, ToolRole.BUILDER)).contains("present"));
        assertFalse(usage(ToolCatalog.help("team", true, true, ToolRole.OBSERVER)).contains("report"));
        assertTrue(usage(ToolCatalog.help("team", true, false, ToolRole.OBSERVER)).contains("report"));
    }

    @Test
    void advertisedLiveUpdateFormsDecodeTheSameInclusiveBoundsUsedForConfirmation() {
        var examples = ToolCatalog.help("team").getAsJsonArray("examples").asList().stream()
                .map(item -> item.getAsJsonObject())
                .filter(item -> "update".equals(item.get("op").getAsString())).toList();
        var expected = JsonParser.parseString("""
                [{"from":[1,50,1],"to":[1,50,1]},
                 {"from":[-1,48,-1],"to":[3,52,3]},
                 {"from":[1,50,1],"to":[4,54,4]}]
                """).getAsJsonArray();

        assertEquals(expected.size(), examples.size());
        for (int i = 0; i < examples.size(); i++) {
            var args = examples.get(i);
            var original = args.deepCopy();
            ToolCatalog.expandOptions("atelier_team", args);
            assertEquals(original, args);
            assertEquals(expected.get(i), Values.box(ToolArguments.updateArea(args)));
        }

        var zero = JsonParser.parseString("""
                {"op":"update","at":[1,50,1],"radius":0}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_team", zero);
        assertEquals(expected.get(0), Values.box(ToolArguments.updateArea(zero)));

        var reversed = JsonParser.parseString("""
                {"op":"update","from":[4,54,4],"to":[1,50,1]}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_team", reversed);
        assertEquals(expected.get(2), Values.box(ToolArguments.updateArea(reversed)));
    }

    @Test
    void selectionPolicyRequestsCannotCarryOwnerOrApprovalAndAreLeadOnly() {
        for (String op : Set.of("read_only", "persist", "promote")) {
            var request = new JsonObject();
            request.addProperty("op", op);
            request.addProperty("region", 7);
            ToolCatalog.expandOptions("atelier_team", request);

            for (var catalog : new JsonArray[]{ToolCatalog.tools(), ToolCatalog.managedTools(true, true)}) {
                var lead = properties(catalog, "atelier_team");
                assertTrue(strings(lead.getAsJsonObject("op").getAsJsonArray("enum")).contains(op));
            }
            for (var role : Set.of(ToolRole.BUILDER, ToolRole.OBSERVER)) {
                var scoped = properties(role.scope(ToolCatalog.tools()), "atelier_team");
                assertFalse(strings(scoped.getAsJsonObject("op").getAsJsonArray("enum")).contains(op));
                assertThrows(IllegalArgumentException.class, () -> role.check("atelier_team", request));
            }

            request.addProperty("region", 1.5);
            assertRejected("atelier_team", request.toString(), "region");
            request.remove("region");
            assertRejected("atelier_team", request.toString(), "region");
            request.addProperty("region", 7);
            for (String field : Set.of("owner", "approved", "request", "question", "choices", "readOnly", "worker")) {
                request.addProperty(field, "old token");
                assertRejected("atelier_team", request.toString(), field);
                request.remove(field);
            }
        }
    }

    @Test
    void liveUpdateRejectsAmbiguousScopesAndOldImplicitTargets() {
        assertRejected("atelier_team", "{\"op\":\"update\"}", "Choose exactly one");
        assertRejected("atelier_team", "{\"op\":\"update\",\"radius\":1}", "Choose exactly one");
        assertRejected("atelier_team", "{\"op\":\"update\",\"from\":[0,64,0]}", "Choose exactly one");
        assertRejected("atelier_team", "{\"op\":\"update\",\"to\":[0,64,0]}", "Choose exactly one");
        assertRejected("atelier_team", """
                {"op":"update","at":[0,64,0],"from":[0,64,0],"to":[1,64,0]}
                """, "Choose exactly one");
        assertRejected("atelier_team", """
                {"op":"update","radius":1,"from":[0,64,0],"to":[1,64,0]}
                """, "Choose exactly one");
        assertRejected("atelier_team", "{\"op\":\"update\",\"region\":3}", "region");
        assertRejected("atelier_team", "{\"op\":\"update\",\"at\":[0,64,0],\"area\":{}}", "area");
        assertRejected("atelier_team", "{\"op\":\"update\",\"options\":{\"at\":[0,64,0]}}", "options");
        assertRejected("atelier_team", "{\"op\":\"update\",\"at\":[0.5,64,0]}", "at");
        assertRejected("atelier_team", "{\"op\":\"update\",\"at\":[0,64,0],\"radius\":-1}", "radius");
        assertRejected("atelier_team", "{\"op\":\"update\",\"at\":[2147483647,64,0],\"radius\":1}", "radius");
        assertRejected("atelier_team", "{\"op\":\"resize\",\"region\":1,\"from\":[0,64,0]}", "from");
    }

    @Test
    void advancedNbtExampleAppliesRealTypedInsertionAndSkipsAbsentOptionalKey() throws CommandSyntaxException {
        var help = ToolCatalog.help("nbt", true, true, ToolRole.BUILDER);
        assertEquals(Set.of("inspect", "read", "diff", "simulate", "patch"), advertisedOperations(help));
        assertFalse(usage(help).contains("action present"));
        assertTrue(usage(ToolCatalog.help("nbt")).contains("action present"));
        for (var example : help.getAsJsonArray("examples")) {
            var args = example.getAsJsonObject();
            ToolRole.BUILDER.check("atelier_nbt", args);
            ToolCatalog.expandOptions("atelier_nbt", args);
            if (args.get("op").getAsString().equals("patch")) {
                var original = TagParser.parseCompoundFully("{Items:[{Slot:2b,id:'minecraft:stone',count:1}]}");
                var changed = new NbtPatch(args.getAsJsonObject("nbt")).apply(original);
                var expected = TagParser.parseCompoundFully("""
                        {Items:[{Slot:2b,id:'minecraft:stone',count:1},{Slot:0b,id:'minecraft:stone',count:1}]}
                        """);
                assertEquals(expected, changed);
            }
        }
    }

    @Test
    void publishedNbtSchemaDescribesTheSamePatchForStandaloneAndPartUse() {
        var catalog = ToolCatalog.tools();
        var nbt = properties(catalog, "atelier_nbt");
        assertEquals(Set.of("inspect", "read", "diff", "simulate", "patch"),
                strings(nbt.getAsJsonObject("op").getAsJsonArray("enum")));
        assertEquals("string", nbt.getAsJsonObject("path").getAsJsonObject("items").get("type").getAsString());
        assertEquals(128, nbt.getAsJsonObject("limit").get("maximum").getAsInt());
        assertEquals("string", nbt.getAsJsonObject("snapshot").get("type").getAsString());
        var patch = nbt.getAsJsonObject("nbt").getAsJsonObject("properties");
        assertEquals(Set.of("set", "insert", "remove"), patch.keySet());
        assertEquals("boolean", patch.getAsJsonObject("remove").getAsJsonObject("items")
                .getAsJsonObject("properties").getAsJsonObject("ifPresent").get("type").getAsString());
        for (String name : new String[]{"atelier_build", "atelier_scratch"}) {
            var part = properties(catalog, name).getAsJsonObject("parts").getAsJsonObject("items");
            assertEquals(nbt.get("nbt"), part.getAsJsonObject("properties").get("nbt"));
        }

        var observer = properties(ToolRole.OBSERVER.scope(ToolCatalog.managedTools(false, true)), "atelier_nbt");
        assertEquals(Set.of("inspect", "read", "diff"), strings(observer.getAsJsonObject("op").getAsJsonArray("enum")));
        assertFalse(observer.has("nbt"));
        assertFalse(observer.has("ticks"));
    }

    @Test
    void scratchDiscoveryAndHelpAdvertiseTheExclusiveChunkFootprint() {
        var scratch = schema(ToolCatalog.tools(), "atelier_scratch");
        var properties = scratch.getAsJsonObject("properties");
        var chunks = properties.getAsJsonObject("chunks");
        assertFalse(properties.has("size"));
        assertEquals("array", chunks.get("type").getAsString());
        assertEquals(2, chunks.get("minItems").getAsInt());
        assertEquals(2, chunks.get("maxItems").getAsInt());
        var item = chunks.getAsJsonObject("items");
        assertEquals("integer", item.get("type").getAsString());
        assertEquals(1, item.get("minimum").getAsInt());
        assertEquals(134_217_727, item.get("maximum").getAsInt());
        assertEquals(Set.of("small", "medium", "large", "huge", "128", "256", "512", "1024"),
                strings(properties.getAsJsonObject("preset").getAsJsonArray("enum")));
        assertEquals("allocate", scratch.getAsJsonObject("if").getAsJsonObject("properties")
                .getAsJsonObject("op").get("const").getAsString());
        assertEquals(Set.of("op", "chunks", "preset", "request", "worker"),
                strings(scratch.getAsJsonObject("then").getAsJsonObject("propertyNames").getAsJsonArray("enum")));
        var managed = schema(ToolCatalog.managedTools(true, true), "atelier_scratch");
        assertEquals(Set.of("op", "chunks", "preset", "request"),
                strings(managed.getAsJsonObject("then").getAsJsonObject("propertyNames").getAsJsonArray("enum")));
        var alternatives = new HashSet<Set<String>>();
        scratch.getAsJsonObject("then").getAsJsonArray("oneOf").forEach(
                branch -> alternatives.add(strings(branch.getAsJsonObject().getAsJsonArray("required"))));
        assertEquals(Set.of(Set.of("chunks"), Set.of("preset")), alternatives);

        var help = ToolCatalog.help("scratch");
        assertTrue(usage(help).contains("chunks=[x,z]"));
        assertTrue(usage(help).contains("usableHeight-1"));
        var examples = help.getAsJsonArray("examples");
        assertTrue(examples.asList().stream().anyMatch(entry -> entry.getAsJsonObject().has("chunks")));
        for (var entry : examples) {
            ToolCatalog.expandOptions("atelier_scratch", entry.getAsJsonObject());
        }
    }

    @Test
    void ponderSeparatesLocalLookupsFromLeaseChangesAndRejectsModelSuppliedFrames() {
        String lease = "'3d344750-85a3-4554-9af9-fa2dd52b9e50'";
        for (var body : Set.of("action:'inspect',item:'create:shaft',scene:0",
                "action:'list',item:'shaft'", "action:'list',item:'create:shaft',scene:1",
                "action:'load',item:'create:shaft'", "action:'next'", "action:'jump',lease:" + lease,
                "action:'jump',lease:" + lease + ",step:0", "action:'jump',lease:" + lease + ",step:1.5",
                "action:'reset',lease:" + lease + ",step:2",
                "action:'previous',lease:" + lease + ",item:'create:shaft'",
                "action:'load',lease:" + lease + ",item:'create:shaft',lesson:{palette:['stone'],frames:[[0]]}")) {
            var request = JsonParser.parseString("{op:'ponder'," + body + "}").getAsJsonObject();
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_scratch", request),
                    body);
        }
    }

    @Test
    void scratchAllocateRejectsInvalidDimensionsAndFields() {
        for (var raw : Set.of("{}", "{chunks:[1,2]}", "{op:'allocate'}", "{op:'allocate',chunks:null}",
                "{op:'allocate',chunks:'[1,2]'}", "{op:'allocate',chunks:{x:1,z:2}}",
                "{op:'allocate',chunks:[1]}", "{op:'allocate',chunks:[1,2,3]}", "{op:'allocate',chunks:[0,1]}",
                "{op:'allocate',chunks:[1,-1]}", "{op:'allocate',chunks:[1,1.5]}",
                "{op:'allocate',chunks:[true,1]}", "{op:'allocate',chunks:['1',1]}",
                "{op:'allocate',chunks:[1,null]}", "{op:'allocate',chunks:[134217728,1]}",
                "{op:'allocate',chunks:[9223372036854775808,1]}", "{op:'allocate',preset:'missing'}",
                "{op:'allocate',preset:128}", "{op:'allocate',chunks:[1,2],preset:'small'}",
                "{op:'allocate',size:[16,384,32]}", "{op:'allocate',chunks:[1,2],height:384}",
                "{op:'allocate',chunks:[1,2],lease:'a'}", "{op:'allocate',chunks:[1,2],request:'not-a-uuid'}",
                "{op:'allocate',chunks:[1,2],request:null}", "{op:'limits',chunks:[1,2]}")) {
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions("atelier_scratch",
                    JsonParser.parseString(raw).getAsJsonObject()), raw);
        }
        for (var raw : Set.of("{op:'allocate',chunks:[1.0,2e0]}",
                "{op:'allocate',chunks:[134217727,1]}", "{op:'allocate',preset:'128'}")) {
            ToolCatalog.expandOptions("atelier_scratch", JsonParser.parseString(raw).getAsJsonObject());
        }
    }

    @Test
    void nbtHelpExpandsTheBuildPatchForThisConversation() {
        var history = new JsonArray();
        var lookup = new JsonObject();
        lookup.addProperty("role", "tool");
        lookup.addProperty("content", ToolCatalog.help("nbt", false, true, ToolRole.LEAD).toString());
        history.add(lookup);
        var catalog = ToolCatalog.direct(history, false);
        var part = properties(catalog, "atelier_build").getAsJsonObject("parts").getAsJsonObject("items");
        var patch = properties(catalog, "atelier_nbt").getAsJsonObject("nbt");
        assertTrue(patch.getAsJsonObject("properties").has("insert"));
        assertEquals(patch, part.getAsJsonObject("properties").get("nbt"));
    }

    @Test
    void nbtPagingRejectsMisplacedAndInvalidArgumentsWithoutChangingTheRequest() {
        assertRejected("atelier_nbt", """
                {"op":"read","at":[1,50,1],"path":["Items",0]}
                """, "NBT paths");
        assertRejected("atelier_nbt", """
                {"op":"diff","at":[1,50,1],"other":[2,50,1],"path":[],"limit":129}
                """, "limit");
        assertRejected("atelier_nbt", """
                {"op":"read","at":[1,50,1],"offset":4}
                """, "snapshot");
        assertRejected("atelier_nbt", """
                {"op":"read","at":[1,50,1],"options":{"path":["Items"]}}
                """, "options");
        assertRejected("atelier_nbt", """
                {"op":"patch","at":[1,50,1],"path":["Items"],"nbt":{"remove":[{"path":["Items"]}]}}
                """, "path");
        assertRejected("atelier_nbt", """
                {"op":"simulate","block":"minecraft:chest","nbt":[]}
                """, "nbt");
    }

    @Test
    void repairDecisionIsNotLimitedToOneEvidencePage() {
        var positions = properties(ToolCatalog.tools(), "atelier_action").getAsJsonObject("positions");
        assertFalse(positions.has("maxItems"));
        for (String operation : new String[]{"repair", "repair_accept", "repair_replan"}) {
            var request = new JsonObject();
            request.addProperty("op", operation);
            request.addProperty("ticket", "3d344750-85a3-4554-9af9-fa2dd52b9e50");
            if (!operation.equals("repair")) {
                request.addProperty("reason", "Verified the relevant differences");
            }
            var chosen = new JsonArray();
            for (int x = 0; x < 1024; x++) {
                var position = new JsonArray();
                position.add(1000 + x);
                position.add(64);
                position.add(-2000);
                chosen.add(position);
            }
            request.add("positions", chosen);
            var expected = request.deepCopy();
            ToolCatalog.expandOptions("atelier_action", request);
            assertEquals(expected, request);
            request.addProperty("selection", "3722cb49-3707-4b50-bc9a-4168d32726d2");
            assertRejected("atelier_action", request.toString(), "selection");
            request.remove("selection");

            var options = new JsonObject();
            request.add("options", options);
            options.addProperty("offset", 64);
            assertRejected("atelier_action", request.toString(), "options.offset");
            options.remove("offset");
            options.addProperty("nbtCursor", "cursor");
            assertRejected("atelier_action", request.toString(), "options.nbtCursor");
        }
    }

    @Test
    void taskPageDoesNotReplaceThePlan() {
        var plan = new TaskPlan();
        var set = JsonParser.parseString("""
                {"op":"set","steps":[{"id":"survey","title":"Survey","done":true},
                 {"id":"build","title":"Construct"},{"id":"verify","title":"Verify"}]}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_task", set);
        plan.update(set, false);
        var get = JsonParser.parseString("""
                {"op":"get","offset":1,"limit":1}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_task", get);
        var page = plan.update(get, false);
        assertEquals(3, page.get("total").getAsInt());
        assertEquals(2, page.get("nextOffset").getAsInt());
        var steps = page.getAsJsonArray("steps");
        assertEquals(1, steps.size());
        assertEquals("build", steps.get(0).getAsJsonObject().get("id").getAsString());
        get.add("offset", page.get("nextOffset"));
        ToolCatalog.expandOptions("atelier_task", get);
        var last = plan.update(get, false);
        assertEquals("verify", last.getAsJsonArray("steps").get(0).getAsJsonObject().get("id").getAsString());
        assertFalse(last.has("nextOffset"));
        assertEquals("build", last.get("current").getAsString());
        assertRejected("atelier_task", """
                {"op":"set","steps":[],"offset":2}
                """, "offset");
        assertRejected("atelier_task", """
                {"op":"get","steps":[]}
                """, "steps");
    }

    @Test
    void explicitZeroIntervalKeepsLoadBasedScheduling() {
        var omitted = JsonParser.parseString("""
                {"parts":[{"from":[0,64,0],"block":"stone"}]}
                """).getAsJsonObject();
        var immediate = omitted.deepCopy();
        immediate.add("options", JsonParser.parseString("{\"interval\":0}"));
        var delayed = omitted.deepCopy();
        delayed.add("options", JsonParser.parseString("{\"interval\":1}"));
        var limited = omitted.deepCopy();
        limited.add("options", JsonParser.parseString("{\"interval\":1,\"pace\":256}"));
        for (var request : new JsonObject[]{omitted, immediate, delayed, limited}) {
            ToolCatalog.expandOptions("atelier_build", request);
        }
        assertEquals(4096, BuildPlan.pace(omitted));
        assertEquals(4096, BuildPlan.pace(immediate));
        assertEquals(32, BuildPlan.pace(delayed));
        assertEquals(256, BuildPlan.pace(limited));
        assertRejected("atelier_build", """
                {"parts":[{"from":[0,64,0],"block":"stone"}],"options":{"pace":2049}}
                """, "pace");
    }

    @Test
    void inspectHasNoTargetOrExportOptionsAndPreflightDoesNotPromiseSave() {
        var help = ToolCatalog.help("structure");
        assertEquals(Set.of("inspect", "export", "import"), advertisedOperations(help));
        for (var example : help.getAsJsonArray("examples")) {
            var args = example.getAsJsonObject();
            if (args.get("op").equals(new JsonPrimitive("inspect"))) {
                assertEquals(Set.of("op", "name", "format"), args.keySet());
            }
            ToolCatalog.expandOptions("atelier_structure", args);
        }
        String usage = usage(help);
        assertTrue(usage.contains("payloadChecked=false"));
        assertTrue(usage.contains("transferVerified=false"));
        assertTrue(usage.contains("targetVerified=false"));
        assertTrue(usage.contains("saved=false"));
        assertRejected("atelier_structure", """
                {"op":"inspect","name":"pier","format":"nbt","at":[1,50,1]}
                """, "at");
        assertRejected("atelier_structure", """
                {"op":"inspect","name":"pier","options":{"preview":true}}
                """, "options");
    }

    @Test
    void sharedBlueprintOperationsAreAdvertisedOnlyToTheLead() {
        var tool = "atelier_structure";
        var fields = properties(ToolCatalog.tools(), tool);
        assertEquals(Set.of("list", "inspect", "upload", "download", "import", "export"),
                strings(fields.getAsJsonObject("op").getAsJsonArray("enum")));
        assertFalse(fields.has("worker"));

        var examples = ToolCatalog.help("structure").getAsJsonArray("sharedExamples");
        var operations = new HashSet<String>();
        for (var example : examples) {
            var args = example.getAsJsonObject();
            ToolRole.LEAD.check(tool, args);
            operations.add(args.get("op").getAsString());
            ToolCatalog.expandOptions(tool, args.deepCopy());
        }
        assertEquals(Set.of("list", "inspect", "upload", "download", "import"), operations);
        for (var role : Set.of(ToolRole.OBSERVER, ToolRole.BUILDER)) {
            assertFalse(strings(ToolCatalog.help("context", true, true, role).getAsJsonArray("topics"))
                    .contains("structure"));
            assertThrows(IllegalArgumentException.class, () -> ToolCatalog.help("structure", true, false, role));
            assertThrows(IllegalArgumentException.class, () -> role.check(tool, examples.get(0).getAsJsonObject()));
        }
    }

    @Test
    void sharedBlueprintPathsPreserveLogicalNamesAndRejectAmbiguousSegments() {
        assertEquals("", BlueprintPath.check("", true));
        assertEquals("桥梁/拱 门.v2", BlueprintPath.check("桥梁/拱 门.v2", false));
        String longest = "𠀀".repeat(80);
        assertEquals(longest, BlueprintPath.check(longest, false));
        assertThrows(IllegalArgumentException.class, () -> BlueprintPath.check("", false));
        for (var path : Set.of("/桥", "桥/", "桥//墩", "桥/.", "桥/../墩", "桥/．．", "桥\\墩",
                "桥／墩", "C:/桥", "桥/ 墩", "桥/墩 ", "桥/\n墩", "桥/\u0001墩", "桥/\u202E墩", "桥/\u034F墩",
                "桥/\u200B墩", "桥/墩\uFE0F", "\uD800", longest + "桥")) {
            assertThrows(IllegalArgumentException.class, () -> BlueprintPath.check(path, false), path);
            assertThrows(IllegalArgumentException.class, () -> BlueprintPath.check(path, true), path);
        }
    }

    @Test
    void sharedBlueprintListKeepsRootAndLongVersionsAndRequiresCatalogForContinuation() {
        var root = expandedStructure("{\"op\":\"list\"}");
        assertFalse(root.has("directory"));
        var empty = expandedStructure("{\"op\":\"list\",\"directory\":\"\",\"offset\":0,\"catalog\":0}");
        assertEquals("", empty.get("directory").getAsString());
        assertEquals(0L, empty.get("catalog").getAsLong());

        var page = expandedStructure("""
                {"op":"list","directory":"桥梁","since":9007199254740992,"catalog":9007199254740993,"offset":32}
                """);
        assertEquals("桥梁", page.get("directory").getAsString());
        assertEquals(9007199254740992L, page.get("since").getAsLong());
        assertEquals(9007199254740993L, page.get("catalog").getAsLong());
        assertEquals(32, page.get("offset").getAsInt());

        var tool = "atelier_structure";
        assertRejected(tool, "{\"op\":\"list\",\"offset\":1}", "catalog");
        assertRejected(tool, "{\"op\":\"list\",\"directory\":\"桥梁/\"}", "directory");
        assertRejected(tool, "{\"op\":\"list\",\"directory\":null}", "directory");
        assertRejected(tool, "{\"op\":\"list\",\"since\":-1}", "since");
        assertRejected(tool, "{\"op\":\"list\",\"catalog\":9223372036854775808}", "catalog");
        assertRejected(tool, "{\"op\":\"list\",\"catalog\":1,\"offset\":1.5}", "offset");
    }

    @Test
    void sharedBlueprintRevisionAndLocalFilenameRulesDependOnTheOperation() {
        var inspect = expandedStructure("{\"op\":\"inspect\",\"shared\":\"桥/桥墩\",\"image\":true}");
        assertFalse(inspect.has("revision"));
        assertTrue(inspect.get("image").getAsBoolean());

        var upload = expandedStructure("""
                {"op":"upload","shared":"桥/桥墩","name":"Pier.BP","options":{"contents":true}}
                """);
        assertFalse(upload.has("revision"));
        assertEquals("Pier.BP", upload.get("name").getAsString());
        assertFalse(upload.has("options"));
        assertTrue(upload.get("contents").getAsBoolean());

        var download = expandedStructure("""
                {"op":"download","shared":"桥/桥墩","revision":9223372036854775807,"name":"pier"}
                """);
        assertEquals(Long.MAX_VALUE, download.get("revision").getAsLong());
        assertFalse(download.has("contents"));

        var tool = "atelier_structure";
        assertRejected(tool, "{\"op\":\"download\",\"shared\":\"桥/桥墩\",\"name\":\"pier.bp\"}", "revision");
        assertRejected(tool, "{\"op\":\"import\",\"shared\":\"桥/桥墩\",\"at\":[1,50,1]}", "revision");
        assertRejected(tool, "{\"op\":\"import\",\"shared\":\"桥/桥墩\",\"revision\":1}", "at");
        assertRejected(tool, "{\"op\":\"inspect\",\"shared\":\"桥/桥墩\",\"image\":\"true\"}", "image");
        assertRejected(tool, "{\"op\":\"inspect\",\"shared\":\"桥/桥墩\",\"revision\":0}", "revision");
        assertRejected(tool, "{\"op\":\"upload\",\"shared\":\"桥/桥墩\",\"name\":\"pier\",\"revision\":-1}", "revision");
        assertRejected(tool, "{\"op\":\"upload\",\"shared\":\"桥/桥墩\",\"name\":\"pier\",\"revision\":1.5}", "revision");
        for (var name : Set.of(".bp", "pier.nbt", "sub/pier.bp", "C:pier.bp")) {
            assertRejected(tool, """
                    {"op":"upload","shared":"桥/桥墩","name":"%s"}
                    """.formatted(name), "name");
        }
    }

    @Test
    void sharedBlueprintArgumentsDoNotMixWithLocalOrInternalControls() {
        var tool = "atelier_structure";
        assertRejected(tool, "{\"op\":\"list\",\"options\":{}}", "options");
        assertRejected(tool, "{\"op\":\"list\",\"name\":\"pier\"}", "name");
        assertRejected(tool, "{\"op\":\"inspect\",\"shared\":\"桥/桥墩\",\"name\":\"pier\"}", "name");
        assertRejected(tool, "{\"op\":\"inspect\",\"name\":\"pier\",\"revision\":1}", "revision");
        assertRejected(tool, "{\"op\":\"inspect\",\"shared\":\"桥/桥墩\",\"at\":[1,50,1]}", "at");
        assertRejected(tool, "{\"op\":\"export\",\"name\":\"pier\",\"shared\":\"桥/桥墩\"}", "shared");
        assertRejected(tool, """
                {"op":"import","shared":"桥/桥墩","revision":1,"at":[1,50,1],"name":"pier"}
                """, "name");
        for (var field : Set.of("format", "worker", "contents", "request", "conversation", "partIndex", "partAt",
                "lastPart", "data")) {
            assertRejected(tool, """
                    {"op":"upload","shared":"桥/桥墩","name":"pier","%s":1}
                    """.formatted(field), field);
        }
        assertRejected(tool, """
                {"op":"upload","shared":"桥/桥墩","name":"pier","options":{"air":true}}
                """, "options.air");
        assertRejected(tool, """
                {"op":"upload","shared":"桥/桥墩","name":"pier","options":{"contents":"true"}}
                """, "contents");
        assertRejected(tool, """
                {"op":"download","shared":"桥/桥墩","revision":1,"name":"pier","options":{"contents":false}}
                """, "options");
        assertRejected(tool, """
                {"op":"download","shared":"桥/桥墩","revision":1,"name":"pier","format":"bp"}
                """, "format");
    }

    @Test
    void bothStructureImportsRetainTheExistingConstructionOptions() {
        var shared = expandedStructure("""
                {"op":"import","shared":"桥/桥墩","revision":8,"at":[9,50,1],
                 "options":{"contents":true,"air":true,"label":"桥墩","pace":128}}
                """);
        assertEquals(JsonParser.parseString("""
                {"op":"import","shared":"桥/桥墩","revision":8,"at":[9,50,1],
                 "contents":true,"air":true,"label":"桥墩","pace":128}
                """), shared);

        var local = expandedStructure("""
                {"op":"import","name":"pier","format":"litematic","at":[9,50,1],
                 "options":{"contents":false,"air":true,"label":"桥墩","pace":128}}
                """);
        assertEquals(JsonParser.parseString("""
                {"op":"import","name":"pier","format":"litematic","at":[9,50,1],
                 "contents":false,"air":true,"label":"桥墩","pace":128}
                """), local);
    }

    private static JsonObject expandedStructure(String input) {
        var args = JsonParser.parseString(input).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_structure", args);
        return args;
    }

    private static Set<String> advertisedOperations(JsonObject help) {
        var operations = new HashSet<String>();
        for (var entry : help.getAsJsonArray("examples")) {
            operations.add(entry.getAsJsonObject().get("op").getAsString());
        }
        return operations;
    }

    private static Set<String> strings(JsonArray array) {
        var strings = new HashSet<String>();
        array.forEach(item -> strings.add(item.getAsString()));
        return strings;
    }

    private static JsonObject properties(JsonArray catalog, String name) {
        return schema(catalog, name).getAsJsonObject("properties");
    }

    private static JsonObject schema(JsonArray catalog, String name) {
        for (var item : catalog) {
            var tool = item.getAsJsonObject();
            if (name.equals(tool.get("name").getAsString())) {
                return tool.getAsJsonObject("inputSchema");
            }
        }
        throw new AssertionError("Missing tool " + name);
    }

    private static String usage(JsonObject help) {
        return help.get("usage").getAsString();
    }

    private static void assertRejected(String tool, String input, String field) {
        var request = JsonParser.parseString(input).getAsJsonObject();
        var original = request.deepCopy();
        var error = assertThrows(IllegalArgumentException.class, () -> ToolCatalog.expandOptions(tool, request));
        assertTrue(error.getMessage().contains(field), error.getMessage());
        assertEquals(original, request);
    }
}
