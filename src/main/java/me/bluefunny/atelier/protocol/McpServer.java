package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Shared JSON-RPC handling for stdio and HTTP. */
public final class McpServer {
    public interface Peer {
        boolean isOpen();
    }

    private static final String SERVER_VERSION = serverVersion();
    private static final String JSON_RPC_VERSION = "2.0";
    static final String MODERN_VERSION = "2026-07-28";
    private static final String LATEST_LEGACY_VERSION = "2025-11-25";
    static final List<String> LEGACY_VERSIONS = List.of(
            LATEST_LEGACY_VERSION, "2025-06-18", "2025-03-26", "2024-11-05");
    static final String PROTOCOL_VERSION_KEY = "io.modelcontextprotocol/protocolVersion";
    private static final String CLIENT_CAPABILITIES_KEY = "io.modelcontextprotocol/clientCapabilities";

    private final boolean claudeChannel;
    private final Supplier<JsonArray> tools;
    private final Set<String> retainedToolNames;

    public record Caller(String thread, String session, String item) {
        static Caller from(JsonObject params) {
            var value = params.get("_meta");
            var meta = value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
            return new Caller(id(meta, "threadId"), id(meta, "sessionId"), id(meta, "itemId"));
        }

        private static String id(JsonObject meta, String key) {
            String id = stringValue(meta.get(key));
            return id != null && id.matches("[A-Za-z0-9_.:-]{1,160}") ? id : "";
        }
    }

    @FunctionalInterface
    public interface ToolHandler {
        CompletableFuture<JsonObject> call(String name, JsonObject arguments, Caller caller);
    }

    private final ToolHandler invoke;

    public McpServer(JsonArray tools, BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke) {
        this(tools, invoke, false);
    }

    public McpServer(JsonArray tools, BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke,
            boolean claudeChannel) {
        this(fixedTools(tools), invoke, claudeChannel);
    }

    public McpServer(Supplier<JsonArray> tools, BiFunction<String, JsonObject, CompletableFuture<JsonObject>> invoke,
            boolean claudeChannel, String... retainedToolNames) {
        this(tools, (tool, args, caller) -> invoke.apply(tool, args), claudeChannel, retainedToolNames);
    }

    public McpServer(Supplier<JsonArray> tools, ToolHandler invoke, boolean claudeChannel,
            String... retainedToolNames) {
        this.retainedToolNames = Set.of(retainedToolNames);
        this.claudeChannel = claudeChannel;
        this.tools = Objects.requireNonNull(tools, "tools");
        this.invoke = Objects.requireNonNull(invoke, "invoke");
    }

    private static Supplier<JsonArray> fixedTools(JsonArray tools) {
        var snapshot = Objects.requireNonNull(tools, "tools").deepCopy();
        return () -> snapshot;
    }

    private JsonArray currentTools() {
        return Objects.requireNonNull(tools.get(), "tools result").deepCopy();
    }

    /** Handles one JSON-RPC message and returns {@code null} for notifications. */
    public CompletableFuture<String> handle(String line) {
        JsonObject request;
        try {
            JsonElement parsed = JsonParser.parseString(line);
            if (!parsed.isJsonObject()) {
                return completed(error(JsonNull.INSTANCE, -32600, "Invalid Request"));
            }

            request = parsed.getAsJsonObject();
        } catch (RuntimeException failure) {
            return completed(error(JsonNull.INSTANCE, -32700, "Parse error"));
        }

        return dispatch(request);
    }

    CompletableFuture<String> dispatch(JsonObject request) {
        JsonElement id = request.get("id");
        boolean notification = id == null;
        if (!JSON_RPC_VERSION.equals(stringValue(request.get("jsonrpc")))
                || !isValidId(id)
                || !request.has("method")
                || !request.get("method").isJsonPrimitive()
                || !request.get("method").getAsJsonPrimitive().isString()) {
            return notification
                    ? CompletableFuture.completedFuture(null)
                    : completed(error(id, -32600, "Invalid Request"));
        }

        String method = request.get("method").getAsString();
        if (notification) {
            return CompletableFuture.completedFuture(null);
        }

        JsonObject params = request.has("params") && request.get("params").isJsonObject()
                ? request.getAsJsonObject("params")
                : new JsonObject();
        JsonObject versionError = validateModernMetadata(method, params, id);
        if (versionError != null) {
            return completed(versionError);
        }

        boolean modern = params.has("_meta") && params.get("_meta").isJsonObject()
                && params.getAsJsonObject("_meta").has(PROTOCOL_VERSION_KEY);

        try {
            return switch (method) {
                case "initialize" -> completed(success(id, initializeResult(params)));
                case "server/discover" -> completed(success(id, discoverResult()));
                case "ping" -> completed(success(id, new JsonObject()));
                case "tools/list" -> completed(success(id, toolsResult(modern)));
                case "tools/call" -> callTool(id, params, modern);
                default -> completed(error(id, -32601, "Method not found"));
            };
        } catch (RuntimeException failure) {
            return completed(error(id, -32602, "Invalid params"));
        }
    }

    private JsonObject validateModernMetadata(String method, JsonObject params, JsonElement id) {
        if ("initialize".equals(method)) {
            return null;
        }
        if (!params.has("_meta") || !params.get("_meta").isJsonObject()) {
            return null;
        }

        JsonObject metadata = params.getAsJsonObject("_meta");
        boolean modernMetadata = metadata.has(PROTOCOL_VERSION_KEY)
                || metadata.has(CLIENT_CAPABILITIES_KEY)
                || metadata.has("io.modelcontextprotocol/clientInfo");
        if (!modernMetadata) {
            return null;
        }

        if (!metadata.has(PROTOCOL_VERSION_KEY) || !metadata.has(CLIENT_CAPABILITIES_KEY)
                || !metadata.get(CLIENT_CAPABILITIES_KEY).isJsonObject()) {
            return error(id, -32602, "Invalid params");
        }
        String requestedVersion = stringValue(metadata.get(PROTOCOL_VERSION_KEY));
        if (requestedVersion == null) {
            return error(id, -32602, "Invalid params");
        }

        if (!MODERN_VERSION.equals(requestedVersion)) {
            JsonObject data = new JsonObject();
            JsonArray supported = new JsonArray();
            supported.add(MODERN_VERSION);
            data.add("supported", supported);
            data.addProperty("requested", requestedVersion);
            return error(id, -32022, "Unsupported protocol version", data);
        }

        return null;
    }

    private JsonObject initializeResult(JsonObject params) {
        String requested = params.has("protocolVersion") ? stringValue(params.get("protocolVersion")) : null;
        String negotiated = LEGACY_VERSIONS.contains(requested) ? requested : LATEST_LEGACY_VERSION;
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", negotiated);
        result.add("capabilities", capabilities());
        result.add("serverInfo", serverInfo());
        result.addProperty("instructions", instructions());
        return result;
    }

    private JsonObject discoverResult() {
        JsonObject result = privateResult();
        JsonArray versions = new JsonArray();
        versions.add(MODERN_VERSION);
        result.add("supportedVersions", versions);
        result.add("capabilities", capabilities());
        JsonObject metadata = new JsonObject();
        metadata.add("io.modelcontextprotocol/serverInfo", serverInfo());
        result.add("_meta", metadata);
        result.addProperty("instructions", instructions());
        return result;
    }

    private String instructions() {
        return BuildingGuidance.INSTRUCTIONS
                + (claudeChannel
                        ? "\nChannel 事件自带提交时的 selection。用 atelier_message 在游戏内回复。\n"
                        : """

                                普通 MCP 从下次工具结果的 playerMessages 读取委托及其 context 快照，用 atelier_message 在游戏内回复。\
                                玩家停工后仅本会话收到新的玩家消息才能恢复。无法验证外部输入时请等待游戏内新委托。模型主动停止动作后可自行继续。
                                仅在独立 Codex 模式中，缺少 selection 时查 atelier_context 的 submitted，\
                                用 submittedMessages 的 clientUserMessageId 作为 message_id 可查旧提交。
                                """);
    }

    private static JsonObject privateResult() {
        var result = new JsonObject();
        result.addProperty("resultType", "complete");
        result.addProperty("ttlMs", 0);
        result.addProperty("cacheScope", "private");
        return result;
    }

    private JsonObject capabilities() {
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());
        if (claudeChannel) {
            JsonObject experimental = new JsonObject();
            experimental.add("claude/channel", new JsonObject());
            capabilities.add("experimental", experimental);
        }

        return capabilities;
    }

    private static String serverVersion() {
        try (var input = McpServer.class.getResourceAsStream("/atelier.version")) {
            return new String(Objects.requireNonNull(input, "Missing Atelier version").readAllBytes(),
                    StandardCharsets.UTF_8).strip();
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private JsonObject serverInfo() {
        JsonObject info = new JsonObject();
        info.addProperty("name", "atelier");
        info.addProperty("version", SERVER_VERSION);
        return info;
    }

    /** Creates a channel event from a player submission and its captured selection. */
    public static String channelEvent(Mailbox.Message message) {
        Objects.requireNonNull(message, "message");
        JsonObject content = new JsonObject();
        content.addProperty("message", message.text());
        content.add("selection", message.context());
        JsonObject params = new JsonObject();
        params.addProperty("content", content.toString());
        JsonObject meta = new JsonObject();
        meta.addProperty("message_id", Long.toString(message.id()));
        params.add("meta", meta);
        JsonObject event = new JsonObject();
        event.addProperty("jsonrpc", JSON_RPC_VERSION);
        event.addProperty("method", "notifications/claude/channel");
        event.add("params", params);
        return event.toString();
    }

    private JsonObject toolsResult(boolean modern) {
        JsonObject result = modern ? privateResult() : new JsonObject();
        result.add("tools", currentTools());
        return result;
    }

    private CompletableFuture<String> callTool(JsonElement id, JsonObject params, boolean modern) {
        if (!params.has("name") || stringValue(params.get("name")) == null) {
            return completed(error(id, -32602, "Invalid params"));
        }
        String name = params.get("name").getAsString();
        boolean known = false;
        for (JsonElement tool : currentTools()) {
            if (tool.isJsonObject() && name.equals(stringValue(tool.getAsJsonObject().get("name")))) {
                known = true;
                break;
            }
        }

        if (!known && !retainedToolNames.contains(name)) {
            return completed(error(id, -32602, "Unknown tool: " + name));
        }
        JsonObject arguments = params.has("arguments") && params.get("arguments").isJsonObject()
                ? params.getAsJsonObject("arguments")
                : new JsonObject();

        CompletableFuture<JsonObject> invocation;
        try {
            invocation = Objects.requireNonNull(invoke.call(name, arguments.deepCopy(), Caller.from(params)),
                    "invoke future");
        } catch (RuntimeException failure) {
            return completed(error(id, -32603, "Tool invocation failed"));
        }

        return invocation.handle((result, failure) -> {
            if (failure != null || result == null) {
                return error(id, -32603, "Tool invocation failed");
            }
            var output = result.deepCopy();
            if (modern) {
                output.addProperty("resultType", "complete");
            }

            return success(id, output);
        }).thenApplyAsync(JsonElement::toString);
    }

    static boolean isValidId(JsonElement id) {
        if (id == null) {
            return true;
        }
        if (!id.isJsonPrimitive()) {
            return false;
        }

        return id.getAsJsonPrimitive().isString() || id.getAsJsonPrimitive().isNumber();
    }

    static String stringValue(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }

    private static CompletableFuture<String> completed(JsonObject response) {
        return CompletableFuture.completedFuture(response == null ? null : response.toString());
    }

    private static JsonObject success(JsonElement id, JsonObject result) {
        JsonObject response = responseBase(id);
        response.add("result", result);
        return response;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        return error(id, code, message, null);
    }

    static JsonObject error(JsonElement id, int code, String message, JsonObject data) {
        JsonObject response = responseBase(id);
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        if (data != null) {
            error.add("data", data);
        }

        response.add("error", error);
        return response;
    }

    private static JsonObject responseBase(JsonElement id) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSON_RPC_VERSION);
        response.add("id", id == null ? JsonNull.INSTANCE : id.deepCopy());
        return response;
    }
}
