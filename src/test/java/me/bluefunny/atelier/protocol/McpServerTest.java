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
        var server = new McpServer(() -> ToolCatalog.managedTools(true), (name, args, caller) -> {
            seen.add(caller);
            return CompletableFuture.completedFuture(toolResult());
        }, false);
        server.handle(request("1", "tools/call", """
                {"name":"atelier_context","arguments":{"threadId":"forged","_meta":{"threadId":"other"}}}
                """)).join();
        server.handle(request("2", "tools/call",
                """
                        {"name":"atelier_context","arguments":{"threadId":"forged"},"_meta":{"threadId":"lead","sessionId":"run","itemId":"1"}}
                        """))
                .join();
        assertEquals(List.of(new McpServer.Caller("", "", ""), new McpServer.Caller("lead", "run", "1")), seen);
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
    void onlyCodexAttachableCatalogAdvertisesHistoricalSelectionLookup() throws Exception {
        var server = new McpServer(ToolCatalog.tools(true),
                (name, arguments) -> CompletableFuture.completedFuture(toolResult()));
        var published = result(server.handle(request("1", "tools/list", "{}")).get()).getAsJsonArray("tools");
        assertEquals(ToolCatalog.tools().size(), published.size());
        assertFalse(contextSchema(ToolCatalog.tools()).getAsJsonObject("properties").has("message_id"));
        var schema = contextSchema(published);
        assertTrue(schema.getAsJsonObject("properties").getAsJsonObject("message_id")
                .get("description").getAsString().contains("仅增强 Codex"));
        assertFalse(schema.has("required"));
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

        McpServer asynchronousFailure = new McpServer(tools,
                (name, arguments) -> CompletableFuture.failedFuture(new IllegalStateException("failure")));
        assertEquals(-32603, response(asynchronousFailure.handle(request("2", "tools/call",
                "{\"name\":\"survey\"}")).get()).getAsJsonObject("error").get("code").getAsInt());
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
        JsonArray tools = new JsonArray();
        McpServer regular = new McpServer(tools, (name, args) -> CompletableFuture.completedFuture(toolResult()));
        McpServer channel = new McpServer(tools, (name, args) -> CompletableFuture.completedFuture(toolResult()), true);
        JsonObject normal = result(
                regular.handle(request("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}")).get());
        assertFalse(normal.getAsJsonObject("capabilities").has("experimental"));
        String instructions = normal.get("instructions").getAsString();
        assertTrue(instructions.contains(BuildingGuidance.INSTRUCTIONS));
        assertTrue(instructions.contains("游戏对话只显示纯文本"));
        assertTrue(instructions.contains("submittedMessages"));
        assertFalse(instructions.contains("切换到增强 Codex"));
        assertTrue(instructions.contains("atelier_message"));
        assertTrue(instructions.contains("玩家停工后仅本会话"));
        assertFalse(BuildingGuidance.INSTRUCTIONS.contains("submittedMessages"));
        assertFalse(BuildingGuidance.INSTRUCTIONS.contains("atelier_message"));
        assertTrue(BuildingGuidance.INSTRUCTIONS.contains("输入已有 selection 时直接使用"));
        JsonObject enabled = result(
                channel.handle(request("1", "initialize", "{\"protocolVersion\":\"2025-11-25\"}")).get());
        assertEquals(0, enabled.getAsJsonObject("capabilities").getAsJsonObject("experimental")
                .getAsJsonObject("claude/channel").size());
        assertTrue(enabled.get("instructions").getAsString().contains("atelier_message"));
        assertFalse(enabled.get("instructions").getAsString().contains("message_id"));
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
        assertTrue(result(server.handle(request("4", "server/discover", "{}"))
                .get()).get("instructions").getAsString().contains("submittedMessages"));
    }

    @Test
    void onDemandHelpExposesSessionAndAdvancedOperationBoundaries() {
        String context = ToolCatalog.help("context").get("usage").getAsString();
        for (String field : List.of("lastStop", "unconfirmedActions")) {
            assertTrue(context.contains(field), field);
        }

        String action = ToolCatalog.help("action").get("usage").getAsString();
        assertTrue(action.contains("unconfirmedActions"));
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
        for (var name : List.of("axiom", "axiom_query", "axiom_edit", "structure")) {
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
        example.add("options", new JsonObject());
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.expandOptions("atelier_axiom_query", example));
        var structure = ToolCatalog.help("structure").getAsJsonArray("examples");

        for (var entry : structure) {
            var args = entry.getAsJsonObject();
            args.getAsJsonObject("options").addProperty(args.has("at") ? "preview" : "air", true);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> ToolCatalog.expandOptions("atelier_structure", args));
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
