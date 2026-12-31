package me.bluefunny.atelier.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

final class McpServerTest {
    private static final String TOOL = "{\"name\":\"survey\",\"inputSchema\":{\"type\":\"object\"}}";

    @Test
    void callerComesOnlyFromTransportMetadata() {
        var seen = new ArrayList<McpServer.Caller>();
        var server = new McpServer(() -> ToolCatalog.managedTools(true, true), (name, args, caller) -> {
            seen.add(caller);
            return CompletableFuture.completedFuture(toolResult());
        }, false);
        server.handle(request("1", "tools/call", """
                {"name":"atelier_context","arguments":{"threadId":"forged","_meta":{"threadId":"other"}}}
                """)).join();
        server.handle(request("2", "tools/call", """
                {"name":"atelier_context","arguments":{"threadId":"forged"},
                 "_meta":{"threadId":"lead","sessionId":"run"}}
                """)).join();
        assertEquals(List.of(new McpServer.Caller("", ""), new McpServer.Caller("lead", "run")), seen);
    }

    @Test
    void invalidAndUnknownToolCallsCannotBecomeBindingCandidates() {
        var checks = new AtomicInteger();
        var server = server((name, args) -> CompletableFuture.completedFuture(toolResult()));
        for (String params : List.of("{\"name\":\"unknown\"}", "{\"name\":\"survey\",\"arguments\":[]}", """
                {"name":"survey","_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28"}}
                """)) {
            var request = response(request("1", "tools/call", params));
            var rejected = response(server.dispatch(request, new McpServer.Caller("lead", "host"), () -> {
                checks.incrementAndGet();
                return McpServer.unavailableTool("waiting_for_binding", "Wait for the player.");
            }).join());
            assertEquals(-32602, rejected.getAsJsonObject("error").get("code").getAsInt());
        }
        assertEquals(0, checks.get());
    }

    @Test
    void projectSchemaListsRecordKindsAndExplainsMinimalPut() {
        var project = ToolCatalog.tools().asList().stream().map(element -> element.getAsJsonObject())
                .filter(tool -> tool.get("name").getAsString().equals("atelier_project")).findFirst().orElseThrow();
        var kinds = project.getAsJsonObject("inputSchema").getAsJsonObject("properties")
                .getAsJsonObject("kind").getAsJsonArray("enum");
        assertEquals(ToolCatalog.PROJECT_KINDS, kinds.asList().stream().map(element -> element.getAsString()).toList());
        assertTrue(project.get("description").getAsString().contains("put"));
    }

    @Test
    void onlyCodexAppServerCompatibleCatalogAdvertisesHistoricalSelectionLookup() throws Exception {
        for (boolean codexSnapshots : new boolean[]{false, true}) {
            var catalog = codexSnapshots ? ToolCatalog.managedTools(true, true) : ToolCatalog.tools();
            var server = new McpServer(catalog, (name, arguments) -> CompletableFuture.completedFuture(toolResult()));
            var published = result(server.handle(request("1", "tools/list", "{}")).get()).getAsJsonArray("tools");
            var schema = contextSchema(published);
            var properties = schema.getAsJsonObject("properties");
            assertEquals(codexSnapshots, properties.has("message_id"));
            var discover = result(server.handle(request("2", "server/discover", modernParams())).get());
            String instructions = discover.get("instructions").getAsString();
            for (String detail : List.of("Codex App Server", "submittedMessages", "clientUserMessageId",
                    "顶层 message_id")) {
                assertEquals(codexSnapshots, instructions.contains(detail), detail);
            }
            assertTrue(instructions.contains("atelier_context"));
            assertEquals(!codexSnapshots, instructions.contains("atelier_message"));
            assertEquals(!codexSnapshots, instructions.contains("playerMessages"));
            assertEquals(!codexSnapshots, instructions.contains("op=report"));
            assertEquals(codexSnapshots, instructions.contains("正文回复"));
            assertEquals(codexSnapshots, instructions.contains("atelier_agent_reply"));
            if (codexSnapshots) {
                assertEquals("string", properties.getAsJsonObject("message_id").get("type").getAsString());
                assertFalse(schema.has("required")
                        && schema.getAsJsonArray("required").contains(new JsonPrimitive("message_id")));
            }
        }
    }

    @Test
    void mcpDiscoveryAdvertisesExplicitLiveUpdatesOnlyToTheLead() throws Exception {
        for (var role : ToolRole.values()) {
            var catalog = role.scope(ToolCatalog.managedTools(false, true));
            var server = new McpServer(catalog, (name, args) -> CompletableFuture.completedFuture(toolResult()));
            var published = result(server.handle(request("1", "tools/list", "{}")).get()).getAsJsonArray("tools");
            var team = published.asList().stream().map(element -> element.getAsJsonObject())
                    .filter(tool -> tool.get("name").getAsString().equals("atelier_team")).findFirst().orElseThrow();
            var fields = team.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            var operations = fields.getAsJsonObject("op").getAsJsonArray("enum");
            boolean lead = role == ToolRole.LEAD;
            assertEquals(lead, operations.contains(new JsonPrimitive("update")));
            assertFalse(operations.contains(new JsonPrimitive("outline")));
            assertTrue(operations.contains(new JsonPrimitive("delegate")));
            assertTrue(fields.has("area"));
            assertTrue(fields.has("selection"));
            for (String field : List.of("at", "radius", "from", "to")) {
                assertEquals(lead, fields.has(field), field);
            }

            var discover = result(server.handle(request("2", "server/discover", modernParams())).get());
            String instructions = discover.get("instructions").getAsString();
            assertEquals(lead, instructions.contains("team update"));
            assertFalse(instructions.contains("team outline"));
        }
    }

    @Test
    void workerCatalogDoesNotDispatchLeadToolsButRetainsTheSessionOwnedReplyPath() throws Exception {
        var calls = new ArrayList<String>();
        var workerTools = ToolRole.BUILDER.scope(ToolCatalog.managedTools(true, true));
        var server = new McpServer(() -> workerTools, (name, args, caller) -> {
            calls.add(name);
            var denied = toolResult();
            denied.addProperty("isError", true);
            return CompletableFuture.completedFuture(denied);
        }, false, "atelier_message");
        var initialized = result(server.handle(request("1", "initialize",
                "{\"protocolVersion\":\"2025-11-25\"}")).get());
        String instructions = initialized.get("instructions").getAsString();
        assertFalse(instructions.contains("atelier_message"));
        assertFalse(instructions.contains("atelier_agent_reply"));
        assertFalse(instructions.contains("message_id"));
        assertFalse(instructions.contains("project resume"));

        var project = response(server.handle(request("2", "tools/call", """
                {"name":"atelier_project","arguments":{"op":"history","region":1}}
                """)).get());
        assertEquals(-32602, project.getAsJsonObject("error").get("code").getAsInt());
        assertTrue(calls.isEmpty());

        var reply = result(server.handle(request("3", "tools/call", """
                {"name":"atelier_message","arguments":{"text":"reply"}}
                """)).get());
        assertTrue(reply.get("isError").getAsBoolean());
        assertEquals(List.of("atelier_message"), calls);
    }

    @Test
    void managedHelpMatchesImageAvailabilityWithoutLosingTextSurveyHelp() {
        for (var role : ToolRole.values()) {
            var capture = new JsonPrimitive("capture");
            var textTopics = ToolCatalog.help("context", false, true, role).getAsJsonArray("topics");
            assertFalse(textTopics.contains(capture));
            assertTrue(textTopics.contains(new JsonPrimitive("survey")));
            var error = Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.help("capture", false, true, role));
            assertTrue(error.getMessage().contains("Images disabled"));

            String textSurvey = ToolCatalog.help("survey", false, true, role).get("usage").getAsString();
            String imageSurvey = ToolCatalog.help("survey", true, true, role).get("usage").getAsString();
            assertFalse(textSurvey.contains("options.image"));
            assertTrue(textSurvey.contains("options.interval"));
            assertTrue(imageSurvey.contains("options.image=true"));
            assertTrue(ToolCatalog.help("context", true, true, role).getAsJsonArray("topics").contains(capture));
            var example = ToolCatalog.help("capture", true, true, role).getAsJsonArray("examples")
                    .get(0).getAsJsonObject();
            assertEquals(role != ToolRole.OBSERVER, example.has("save"));
        }
    }

    private static JsonObject contextSchema(JsonArray tools) {
        return tools.asList().stream().map(item -> item.getAsJsonObject())
                .filter(tool -> "atelier_context".equals(tool.get("name").getAsString()))
                .findFirst().orElseThrow().getAsJsonObject("inputSchema");
    }

    @Test
    void handlesLegacyInitializationAndCoreMethodsAcrossSupportedVersions() throws Exception {
        McpServer server = server((name, arguments) -> CompletableFuture.completedFuture(toolResult()));
        for (String version : new String[]{"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"}) {
            JsonObject result = result(server.handle(request("1", "initialize",
                    "{\"protocolVersion\":\"" + version + "\"}")).get());
            assertEquals(version, result.get("protocolVersion").getAsString());
            assertTrue(result.getAsJsonObject("capabilities").has("tools"));
        }

        assertEquals("2025-11-25", result(server.handle(request("\"fallback\"", "initialize",
                "{\"protocolVersion\":\"2026-07-28\"}")).get()).get("protocolVersion").getAsString());
        assertEquals("{}", result(server.handle(request("2", "ping", "{}")).get()).toString());
        assertEquals(1, result(server.handle(request("3", "tools/list", "{}")).get())
                .getAsJsonArray("tools").size());
    }

    @Test
    void modernDiscoveryAndVersionMetadataAreStateless() throws Exception {
        McpServer server = server((name, arguments) -> CompletableFuture.completedFuture(toolResult()));
        JsonObject discover = result(server.handle(request("\"d\"", "server/discover", modernParams())).get());
        assertEquals("2026-07-28", discover.getAsJsonArray("supportedVersions").get(0).getAsString());
        assertEquals("atelier", discover.getAsJsonObject("_meta")
                .getAsJsonObject("io.modelcontextprotocol/serverInfo").get("name").getAsString());
        assertEquals(System.getProperty("atelier.test.version", "0.1.0-dev"), discover.getAsJsonObject("_meta")
                .getAsJsonObject("io.modelcontextprotocol/serverInfo").get("version").getAsString());
        JsonObject supported = result(server.handle(request("4", "tools/list", modernParams())).get());
        for (var response : List.of(discover, supported)) {
            assertEquals("complete", response.get("resultType").getAsString());
            assertEquals("private", response.get("cacheScope").getAsString());
            assertEquals(0, response.get("ttlMs").getAsInt());
        }

        assertEquals(1, supported.getAsJsonArray("tools").size());
        String modernProgressParams = "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{},\"progressToken\":7,"
                + "\"com.example/client-mode\":\"fast\"},\"name\":\"survey\"}";
        assertTrue(result(server.handle(request("\"progress\"", "tools/call", modernProgressParams)).get())
                .has("content"));
        JsonObject unsupported = response(server.handle(request("5", "tools/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"1900-01-01\","
                        + "\"io.modelcontextprotocol/clientCapabilities\":{}}}"))
                .get());
        assertEquals(-32022, unsupported.getAsJsonObject("error").get("code").getAsInt());
        assertEquals("1900-01-01", unsupported.getAsJsonObject("error").getAsJsonObject("data")
                .get("requested").getAsString());
    }

    @Test
    void notificationsAndMalformedOrUnknownRequestsFollowJsonRpcErrors() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        McpServer server = server((name, arguments) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(toolResult());
        });
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").get());
        assertEquals(0, calls.get());
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":1,\"reason\":\"cancelled\"}}").get());
        assertTrue(result(server.handle(request("\"legacy-progress\"", "tools/call",
                "{\"_meta\":{\"progressToken\":\"legacy-token\",\"com.example/trace\":\"abc\"},"
                        + "\"name\":\"survey\"}"))
                .get()).has("content"));
        assertEquals(1, calls.get());
        assertEquals(-32700, response(server.handle("not json").get()).getAsJsonObject("error")
                .get("code").getAsInt());
        assertEquals(-32601, response(server.handle(request("\"u\"", "missing", "{}")).get())
                .getAsJsonObject("error").get("code").getAsInt());
        assertEquals(-32602, response(server.handle(request("7", "tools/call",
                "{\"name\":\"absent\"}")).get()).getAsJsonObject("error").get("code").getAsInt());
    }

    @Test
    void reportsSynchronousAndAsynchronousToolFailuresAsJsonRpcErrors() throws Exception {
        JsonArray tools = new JsonArray();
        tools.add(JsonParser.parseString(TOOL));
        McpServer synchronousFailure = new McpServer(tools, (name, arguments) -> {
            throw new IllegalStateException("failure");
        });
        JsonObject synchronousError = response(synchronousFailure.handle(request("1", "tools/call",
                "{\"name\":\"survey\"}")).get()).getAsJsonObject("error");
        assertEquals(-32603, synchronousError.get("code").getAsInt());
        assertEquals("Tool invocation failed", synchronousError.get("message").getAsString());
        assertFalse(synchronousError.get("message").getAsString().contains("failure"));
        assertEquals("outcome_unknown", synchronousError.getAsJsonObject("data").get("state").getAsString());
        assertFalse(synchronousError.getAsJsonObject("data").get("retryable").getAsBoolean());

        McpServer asynchronousFailure = new McpServer(tools,
                (name, arguments) -> CompletableFuture.failedFuture(new IllegalStateException("failure")));
        var asynchronousError = response(asynchronousFailure.handle(request("2", "tools/call",
                "{\"name\":\"survey\"}")).get()).getAsJsonObject("error");
        assertEquals(-32603, asynchronousError.get("code").getAsInt());
        assertEquals("outcome_unknown", asynchronousError.getAsJsonObject("data").get("state").getAsString());
        assertFalse(asynchronousError.getAsJsonObject("data").get("retryable").getAsBoolean());
    }

    @Test
    void callsPreserveCompleteToolResultAndSupportConcurrentIds() throws Exception {
        CountDownLatch invoked = new CountDownLatch(2);
        CompletableFuture<JsonObject> first = new CompletableFuture<>();
        CompletableFuture<JsonObject> second = new CompletableFuture<>();
        McpServer server = server((name, arguments) -> {
            invoked.countDown();
            return arguments.get("value").getAsString().equals("first") ? first : second;
        });

        CompletableFuture<String> firstReply = server.handle(request("8", "tools/call",
                "{\"name\":\"survey\",\"arguments\":{\"value\":\"first\"}}"));
        CompletableFuture<String> secondReply = server.handle(request("\"nine\"", "tools/call",
                "{\"name\":\"survey\",\"arguments\":{\"value\":\"second\"}}"));
        assertTrue(invoked.await(2, TimeUnit.SECONDS));
        JsonObject secondResult = new JsonObject();
        secondResult.add("content", JsonParser.parseString("[{\"type\":\"text\",\"text\":\"second\"}]")
                .getAsJsonArray());
        secondResult.addProperty("isError", true);
        second.complete(secondResult);
        JsonObject firstResult = new JsonObject();
        firstResult.add("content", JsonParser.parseString("[{\"type\":\"text\",\"text\":\"first\"}]")
                .getAsJsonArray());
        firstResult.addProperty("isError", false);
        first.complete(firstResult);

        JsonObject firstResponse = response(firstReply.get());
        JsonObject secondResponse = response(secondReply.get());
        assertEquals(8, firstResponse.get("id").getAsInt());
        assertEquals("nine", secondResponse.get("id").getAsString());
        assertEquals(firstResult, firstResponse.getAsJsonObject("result"));
        assertEquals(secondResult, secondResponse.getAsJsonObject("result"));
        assertFalse(firstResponse.has("error"));
        assertTrue(secondResponse.getAsJsonObject("result").get("isError").getAsBoolean());
        assertFalse(secondResponse.has("error"));
    }

    @Test
    void channelIsOptInAndEventPreservesMessageAndSelection() throws Exception {
        JsonArray tools = ToolCatalog.tools();
        McpServer regular = new McpServer(tools, (name, args) -> CompletableFuture.completedFuture(toolResult()));
        McpServer channel = new McpServer(tools, (name, args) -> CompletableFuture.completedFuture(toolResult()), true);
        JsonObject normal = result(
                regular.handle(request("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}")).get());
        assertFalse(normal.getAsJsonObject("capabilities").has("experimental"));
        String instructions = normal.get("instructions").getAsString();
        for (String detail : List.of("用玩家的语言和纯文本回复", "输入已有 selection 时使用提交时的选点", "playerMessages",
                "atelier_message")) {
            assertTrue(instructions.contains(detail), detail);
        }
        JsonObject enabled = result(
                channel.handle(request("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}")).get());
        assertEquals(0, enabled.getAsJsonObject("capabilities").getAsJsonObject("experimental")
                .getAsJsonObject("claude/channel").size());
        String channelInstructions = enabled.get("instructions").getAsString();
        assertTrue(channelInstructions.contains("atelier_message"));
        assertTrue(channelInstructions.contains("Channel 事件自带提交时的 selection"));
        assertFalse(channelInstructions.contains("playerMessages"));
        assertFalse(channelInstructions.contains("message_id"));
        JsonObject selection = JsonParser.parseString("{\"point\":[1,2,3]}").getAsJsonObject();
        Mailbox.Message message = new Mailbox.Message(42, "原话\n\"quoted\"", selection);
        selection.addProperty("later", true);
        JsonObject event = response(McpServer.channelEvent(message));
        assertEquals("notifications/claude/channel", event.get("method").getAsString());
        assertFalse(event.has("id"));
        JsonObject params = event.getAsJsonObject("params");
        JsonObject content = JsonParser.parseString(params.get("content").getAsString()).getAsJsonObject();
        assertEquals(message.text(), content.get("message").getAsString());
        assertEquals(message.context(), content.getAsJsonObject("selection"));
        assertEquals("42", params.getAsJsonObject("meta").get("message_id").getAsString());
    }

    @Test
    void dynamicToolsReflectCurrentSession() throws Exception {
        JsonArray tools = new JsonArray();
        tools.add(JsonParser.parseString(TOOL));
        McpServer server = new McpServer(() -> tools,
                (name, arguments) -> CompletableFuture.completedFuture(toolResult()), false);
        assertEquals(1, result(server.handle(request("1", "tools/list", "{}")).get())
                .getAsJsonArray("tools").size());
        tools.remove(0);
        assertEquals(0, result(server.handle(request("2", "tools/list", "{}")).get())
                .getAsJsonArray("tools").size());
        assertEquals(-32602, response(server.handle(request("3", "tools/call", "{\"name\":\"survey\"}"))
                .get()).getAsJsonObject("error").get("code").getAsInt());
    }

    @Test
    void onDemandHelpExposesSessionAndAdvancedOperationBoundaries() {
        String context = ToolCatalog.help("context").get("usage").getAsString();
        for (String field : List.of("lastStop", "unconfirmedActions")) {
            assertTrue(context.contains(field), field);
        }

        String action = ToolCatalog.help("action").get("usage").getAsString();
        for (String field : List.of("excludedNextOffset", "conflictsNextOffset", "nextNbtCursor",
                "options.nbtCursor")) {
            assertTrue(action.contains(field), field);
        }
        String project = ToolCatalog.help("project").get("usage").getAsString();
        for (String field : List.of("openTasks", "review", "changedStates", "unknown", "conflictsAvailable=false")) {
            assertTrue(project.contains(field), field);
        }

        String build = ToolCatalog.help("build").get("usage").getAsString();
        for (String field : List.of("options.tile", "options.select", "palette", "seed")) {
            assertTrue(build.contains(field), field);
        }
        String stamp = ToolCatalog.help("stamp").get("usage").getAsString();
        for (String field : List.of("orient=path", "rotations", "footprint")) {
            assertTrue(stamp.contains(field), field);
        }

        String structure = ToolCatalog.help("structure").get("usage").getAsString();
        assertTrue(structure.contains("options.preview=true"));
        assertTrue(structure.contains("format=bp"));
        assertTrue(structure.contains("自动分页"));
    }

    @Test
    void publishedExamplesMatchTheirOwnToolAndOperation() {
        for (var name : List.of("axiom", "axiom_query", "axiom_edit", "structure", "scratch")) {
            var help = ToolCatalog.help(name);
            var examples = help.getAsJsonArray("examples");
            assertFalse(examples.isEmpty());
            for (var example : examples) {
                ToolCatalog.expandOptions(help.get("tool").getAsString(), example.getAsJsonObject().deepCopy());
            }
        }

        var query = ToolCatalog.help("axiom_query");
        assertFalse(query.toString().contains("pace"));
        var example = query.getAsJsonArray("examples").get(0).getAsJsonObject();
        example.add("options", JsonParser.parseString("{'source':'world'}"));
        var queryError = Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", example));
        assertTrue(queryError.getMessage().contains("options"));
        var structure = ToolCatalog.help("structure").getAsJsonArray("examples");

        for (var entry : structure) {
            var args = entry.getAsJsonObject();
            String operation = args.get("op").getAsString();
            String rejectedField;
            if ("inspect".equals(operation)) {
                args.add("options", new JsonObject());
                rejectedField = "options";
            } else {
                String key = "import".equals(operation) ? "preview" : "air";
                args.getAsJsonObject("options").addProperty(key, true);
                rejectedField = "options." + key;
            }
            var error = Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_structure", args));
            assertTrue(error.getMessage().contains(rejectedField));
        }
    }

    @Test
    void nativeShapeUsesItsEntrypointSpecificFilterAndAlignmentFields() {
        var shape = JsonParser.parseString("""
                {"type":"cuboid","center":[3,64,5],"size":[2,1,4],"block":"stone",
                 "options":{"only":["oak_stairs[facing=east]","air"],"centerEvenDiameters":false}}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_shape", shape);
        assertEquals(JsonParser.parseString("""
                {"type":"cuboid","center":[3,64,5],"size":[2,1,4],"block":"stone",
                 "only":["oak_stairs[facing=east]","air"],"centerEvenDiameters":false}
                """), shape);

        var axiom = JsonParser.parseString("""
                {"op":"shape","from":[0,64,0],"to":[6,64,8],
                 "config":{"type":"cuboid","center":[3,64,5],"size":[2,1,4],"block":"stone",
                           "only":["oak_stairs[facing=east]","air"],"centerEvenDiameters":false}}
                """).getAsJsonObject();
        var expected = axiom.deepCopy();
        ToolCatalog.expandOptions("atelier_axiom_edit", axiom);
        assertEquals(expected, axiom);

        for (var field : List.of("only", "centerEvenDiameters")) {
            var invalid = axiom.deepCopy();
            var options = new JsonObject();
            options.add(field, invalid.getAsJsonObject("config").remove(field));
            invalid.add("options", options);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_axiom_edit", invalid));
        }
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_shape", shape));

        var wrongType = axiom.deepCopy();
        wrongType.getAsJsonObject("config").addProperty("centerEvenDiameters", "false");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_edit", wrongType));
    }

    @Test
    void rejectsMalformedOnlyBeforeFlatteningOptions() {
        for (String only : List.of("[]", "[\"stone\",42]", "\"[\\\"stone\\\"]\"", "null",
                "[" + "\"stone\",".repeat(16) + "\"air\"]")) {
            var args = JsonParser.parseString("""
                    {"type":"cuboid","center":[3,64,5],"size":[2,1,4],"block":"stone","options":{"only":%s}}
                    """.formatted(only)).getAsJsonObject();
            var request = args.deepCopy();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_shape", args), only);
            assertEquals(request, args);
        }
    }

    @Test
    void buildRetainsBothTheBatchAndPartFilters() {
        var args = JsonParser.parseString("""
                {"parts":[{"from":[4,65,7],"block":"stone","only":"oak_stairs[facing=east]"}],
                 "options":{"only":["oak_stairs[half=bottom]","air"]}}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_build", args);
        ToolCatalog.checkBuildParts(args);
        assertEquals(JsonParser.parseString("""
                {"parts":[{"from":[4,65,7],"block":"stone","only":"oak_stairs[facing=east]"}],
                 "only":["oak_stairs[half=bottom]","air"]}
                """), args);
    }

    @Test
    void scratchReadRejectsEitherMissingEndpointButCanReadBlockDataAlongsidePages() {
        var read = JsonParser.parseString("""
                {"op":"read","lease":"trial","from":[1,0,2],"to":[7,5,8],"at":[2,1,3],
                 "source":"design","offset":16}
                """).getAsJsonObject();
        var expected = read.deepCopy();
        ToolCatalog.expandOptions("atelier_scratch", read);
        assertEquals(expected, read);

        for (var key : List.of("from", "to")) {
            var oneSided = read.deepCopy();
            oneSided.remove(key);
            var request = oneSided.deepCopy();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_scratch", oneSided));
            assertEquals(request, oneSided);
        }
    }

    @Test
    void scratchRequestLookupOnlyAcceptsAnAllocationKeyForStatus() {
        String request = "3d344750-85a3-4554-9af9-fa2dd52b9e50";
        var allocate = new JsonObject();
        allocate.addProperty("op", "allocate");
        allocate.addProperty("preset", "small");
        allocate.addProperty("request", request);
        ToolCatalog.expandOptions("atelier_scratch", allocate);

        var lookup = new JsonObject();
        lookup.addProperty("op", "read");
        lookup.addProperty("request", allocate.get("request").getAsString());
        ToolCatalog.expandOptions("atelier_scratch", lookup);

        for (var extra : List.of(
                "{\"lease\":\"c8d927d3-4278-4750-b66a-dc4bc2d17ce2\"}",
                "{\"from\":[0,0,0],\"to\":[1,1,1]}",
                "{\"at\":[0,0,0]}",
                "{\"source\":\"result\"}",
                "{\"offset\":16}")) {
            var withSelector = JsonParser.parseString(extra).getAsJsonObject();
            withSelector.addProperty("op", "read");
            withSelector.addProperty("request", request);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_scratch", withSelector));
        }

        for (var args : List.of(allocate, lookup)) {
            args.addProperty("request", "not-an-allocation-id");
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_scratch", args));
        }

        lookup.remove("request");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_scratch", lookup));
    }

    @Test
    void scratchCopyKeepsAirPolicyExplicitAndLimitsBaselineRefreshToWorldImports() {
        var copy = JsonParser.parseString("""
                {"op":"import","lease":"trial","from":[2,64,7],"target":[0,0,0],"includeAir":false}
                """).getAsJsonObject();
        var expected = copy.deepCopy();
        ToolCatalog.expandOptions("atelier_scratch", copy);
        assertEquals(expected, copy);

        copy.addProperty("refresh", true);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_scratch", copy));
        copy.addProperty("source", "world");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_scratch", copy));

        copy.remove("includeAir");
        expected = copy.deepCopy();
        ToolCatalog.expandOptions("atelier_scratch", copy);
        assertEquals(expected, copy);
        copy.addProperty("op", "export");
        copy.addProperty("source", "design");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_scratch", copy));
    }

    @Test
    void axiomQueryPagingRetainsTheOriginalCompositeSelection() {
        var query = JsonParser.parseString("""
                {"op":"mask","from":[1,64,3],"to":[30,66,9],"source":"world",
                 "config":{"match":"oak_stairs[facing=east]"},
                 "selector":{"op":"box_select","config":{"box":{"from":[1,64,3],"to":[20,66,9]}},
                             "steps":[{"combine":"subtract","op":"mask","config":{"match":"oak_stairs[half=top]"}}]},
                 "sampleOffset":16,"stateOffset":48,"biomeOffset":0}
                """).getAsJsonObject();
        var original = query.deepCopy();
        ToolCatalog.expandOptions("atelier_axiom_query", query);
        assertEquals(original, query);

        query.addProperty("sampleOffset", -1);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", query));

        var ruler = JsonParser.parseString("""
                {"op":"ruler","from":[1,64,3],"to":[2,64,3],"config":{"points":[[1,64,3],[2,64,3]]},"sampleOffset":16}
                """).getAsJsonObject();
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", ruler));
    }

    @Test
    void sharedNotesAreLeadOnlyVersionedAndNeverImplicitlyClearOtherPlayers() {
        var request = JsonParser.parseString("""
                {"op":"annotation","config":{"scope":"shared","mode":"move",
                 "id":"01234567-89ab-cdef-0123-456789abcdef","revision":37,"offset":[1,2,3]}}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_axiom_query", request);
        var move = SharedAnnotation.parse(request);
        assertEquals(37, move.revision());
        assertEquals(JsonParser.parseString("""
                {"mode":"move","offset":[1,2,3]}
                """), move.body());
        for (var worker : List.of(ToolRole.BUILDER, ToolRole.OBSERVER)) {
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> worker.check("atelier_axiom_query", request));
        }
        var config = request.getAsJsonObject("config");
        config.remove("revision");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", request));
        config.remove("offset");
        config.addProperty("mode", "get");
        ToolCatalog.expandOptions("atelier_axiom_query", request);
        assertTrue(SharedAnnotation.readOnly(request));
        config.remove("id");
        config.addProperty("mode", "clear");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", request));
        config.addProperty("mode", "list");
        request.add("from", JsonParser.parseString("[0,64,0]"));
        request.add("to", JsonParser.parseString("[1,66,2]"));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", request));
    }

    @Test
    void geometryAndLocalMarkerRemovalMayOmitTheCanvasButLocalDrawingNeedsIt() {
        for (String args : List.of(
                """
                        {"op":"ruler","config":{"points":[[1,64,3],[2,64,3]]}}
                        """,
                """
                        {"op":"annotation","config":{"mode":"erase","id":"marker"}}
                        """,
                """
                        {"op":"annotation","config":{"mode":"clear"}}
                        """)) {
            var request = JsonParser.parseString(args).getAsJsonObject();
            var expected = request.deepCopy();
            ToolCatalog.expandOptions("atelier_axiom_query", request);
            assertEquals(expected, request);

            for (String boundary : List.of("from", "to")) {
                request.add(boundary, JsonParser.parseString("[1,64,3]"));
                Assertions.assertThrows(IllegalArgumentException.class,
                        () -> ToolCatalog.expandOptions("atelier_axiom_query", request));
                request.remove(boundary);
            }
        }
        for (String args : List.of(
                """
                        {"op":"annotation","config":{"mode":"draw","points":[[1,64,3],[2,64,3]]}}
                        """,
                """
                        {"op":"mask","config":{"match":"stone"}}
                        """)) {
            var request = JsonParser.parseString(args).getAsJsonObject();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_axiom_query", request));
        }
    }

    @Test
    void exactSurveyContinuationKeepsTheOriginalScopeAndLongOffset() {
        for (String mode : List.of("map", "corridor", "terrain")) {
            var request = JsonParser.parseString("""
                    {"mode":"%s","from":[-3000000,64,-3000000],"to":[3000000,64,3000000],"load":false,
                     "options":{"source":"world","detail":true,"offset":2147483648}}
                    """.formatted(mode)).getAsJsonObject();
            var expected = request.deepCopy();
            var options = expected.remove("options").getAsJsonObject();
            options.entrySet().forEach(field -> expected.add(field.getKey(), field.getValue()));
            ToolCatalog.expandOptions("atelier_survey", request);
            assertEquals(expected, request);
        }
        for (String args : List.of(
                """
                        {"mode":"map","options":{"offset":-1}}
                        """,
                """
                        {"mode":"map","options":{"offset":9223372036854775808}}
                        """,
                """
                        {"mode":"corridor","options":{"detail":true,"offset":1.5}}
                        """,
                """
                        {"mode":"heightmap","options":{"offset":4}}
                        """,
                """
                        {"mode":"terrain","options":{"offset":4}}
                        """)) {
            var request = JsonParser.parseString(args).getAsJsonObject();
            var expected = request.deepCopy();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_survey", request));
            assertEquals(expected, request);
        }
    }

    @Test
    void repairEvidenceRejectsMalformedContinuationBeforeFlattening() {
        for (String options : List.of("{\"offset\":-1}", "{\"offset\":64,\"nbtCursor\":\" \"}",
                "{\"offset\":64,\"nbtCursor\":42}")) {
            var request = JsonParser.parseString("""
                    {"op":"repair_page","ticket":"3d344750-85a3-4554-9af9-fa2dd52b9e50","options":%s}
                    """.formatted(options)).getAsJsonObject();
            var expected = request.deepCopy();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_action", request));
            assertEquals(expected, request);
        }
    }

    @Test
    void changePageRequiresTheIssuedTicketAndAValidPageOffset() {
        var args = JsonParser.parseString("""
                {"op":"change_page","ticket":"3d344750-85a3-4554-9af9-fa2dd52b9e50","options":{"offset":48}}
                """).getAsJsonObject();
        ToolCatalog.expandOptions("atelier_action", args);
        assertEquals(JsonParser.parseString("""
                {"op":"change_page","ticket":"3d344750-85a3-4554-9af9-fa2dd52b9e50","offset":48}
                """), args);

        for (var invalid : List.of(
                "{\"op\":\"change_page\",\"options\":{\"offset\":48}}",
                "{\"op\":\"change_page\",\"ticket\":\"not-a-ticket\"}",
                """
                        {"op":"change_page","ticket":"3d344750-85a3-4554-9af9-fa2dd52b9e50","options":{"offset":-1}}
                        """)) {
            var request = JsonParser.parseString(invalid).getAsJsonObject();
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_action", request));
        }
    }

    @Test
    void surveyDiscoveryExplainsAutomaticBatchingBeforeTheFirstCall() {
        JsonObject survey = null;
        for (var item : ToolCatalog.tools()) {
            JsonObject tool = item.getAsJsonObject();
            if ("atelier_survey".equals(tool.get("name").getAsString())) {
                survey = tool;
            }
        }

        assertTrue(survey != null);
        String description = survey.get("description").getAsString();
        for (String detail : List.of("summary", "walk", "脚下地面整块", "含两端", "32768", "64 区块", "section",
                "自动分批", "完整范围", "heightmap", "自动采样")) {
            assertTrue(description.contains(detail), detail);
        }

        String section = ToolCatalog.help("section").get("usage").getAsString();
        assertTrue(section.contains("nextOffset"));
        assertFalse(section.contains("512"));

        String help = ToolCatalog.help("survey").get("usage").getAsString();
        for (String detail : List.of("加 1", "1024", "自动增大步距", "unsampledColumns", "volume.unsampled",
                "volume.unknown", "walk", "脚下地面块", "options.area", "connected", "disconnected", "unknown")) {
            assertTrue(help.contains(detail), detail);
        }

        assertTrue(survey.getAsJsonObject("inputSchema").getAsJsonObject("properties")
                .getAsJsonObject("mode").getAsJsonArray("enum").contains(new JsonPrimitive("walk")));
    }

    private static McpServer server(
            BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke) {
        JsonArray tools = new JsonArray();
        tools.add(JsonParser.parseString(TOOL));
        return new McpServer(tools, invoke);
    }

    private static String modernParams() {
        return "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}";
    }

    private static String request(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method
                + "\",\"params\":" + params + "}";
    }

    private static JsonObject toolResult() {
        JsonObject result = new JsonObject();
        result.add("content", new JsonArray());
        result.addProperty("isError", false);
        return result;
    }

    private static JsonObject result(String json) {
        return response(json).getAsJsonObject("result");
    }

    private static JsonObject response(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
