package me.bluefunny.atelier.test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.Values;

/** Drives the published Java entry point just like an external MCP host. */
final class StdioClient implements AutoCloseable {
    private final ClientGameTestContext context;
    private final Process process;
    private final BufferedWriter input;
    private final BufferedReader output;
    private final ArrayDeque<JsonObject> notifications = new ArrayDeque<>();
    private int sequence;
    private long measuredCalls;
    private long errors;
    private long argumentChars;
    private long textChars;
    private long images;
    private boolean measuring;
    private final Map<String, JsonObject> schemas = new HashMap<>();

    StdioClient(ClientGameTestContext context, Path descriptor) {
        this(context, descriptor, null);
    }

    StdioClient(ClientGameTestContext context, Path descriptor, String id) {
        this.context = context;
        try {
            var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var cli = new ProcessBuilder(java, "-Xmx96m", "-XX:ActiveProcessorCount=2", "-jar",
                    System.getProperty("atelier.test.jar"), descriptor.toString());
            if (id != null) {
                cli.environment().put("CLAUDE_CODE_SESSION_ID", id);
            }

            process = cli.redirectError(ProcessBuilder.Redirect.INHERIT).start();
            input = process.outputWriter(StandardCharsets.UTF_8);
            output = process.inputReader(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var init = JsonParser.parseString("""
                {"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test","version":"1"}}
                """).getAsJsonObject();
        var server = request("initialize", init);
        if (!"atelier".equals(server.getAsJsonObject("serverInfo").get("name").getAsString())) {
            throw new AssertionError("Unexpected MCP server");
        }

        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        var tools = request("tools/list", new JsonObject());
        if (tools.getAsJsonArray("tools").size() < 7) {
            throw new AssertionError("Missing Atelier tools");
        }

        for (var item : tools.getAsJsonArray("tools")) {
            var tool = item.getAsJsonObject();
            schemas.put(tool.get("name").getAsString().substring("atelier_".length()),
                    tool.getAsJsonObject("inputSchema"));
        }
    }

    boolean published(String name) {
        return schemas.containsKey(name);
    }

    JsonObject call(String name, String args) {
        var result = raw(name, args);
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            throw new AssertionError("Tool failed: " + name + " " + result);
        }

        return read(result, 0);
    }

    void expectChanged(String build, BlockPos... expected) {
        var result = raw("build", build);
        var error = read(result, 0);
        if (!result.has("isError") || !result.get("isError").getAsBoolean() || !error.has("code")
                || !"world_changed".equals(error.get("code").getAsString()) || error.has("action")
                || error.get("total").getAsInt() != expected.length) {
            throw new AssertionError("Expected rejection of the whole build: " + result);
        }

        for (var pos : expected) {
            if (!error.getAsJsonArray("changes").contains(Values.point(pos))) {
                throw new AssertionError("Missing conflict at " + pos + " in " + error);
            }
        }
    }

    void reread(BlockPos from, BlockPos to) {
        call("section", """
                {"from":%s,"to":%s,"source":"world"}
                """.formatted(Values.point(from), Values.point(to)));
    }

    static JsonObject read(JsonObject result, int index) {
        var text = result.getAsJsonArray("content").get(index).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    // Exercise server-side enforcement even if a stale caller ignores the advertised schema.
    JsonObject rejectedAction(String args) {
        return rejectedOperation("action", args);
    }

    JsonObject rejectedOperation(String tool, String args) {
        var action = JsonParser.parseString(args).getAsJsonObject();
        var ops = schemas.get(tool).getAsJsonObject("properties").getAsJsonObject("op").getAsJsonArray("enum");
        if (ops.contains(action.get("op"))) {
            throw new AssertionError("Forbidden " + tool + " operation advertised to the model");
        }

        return rejectedArguments(tool, action);
    }

    JsonObject rejectedArguments(String tool, JsonObject arguments) {
        var params = new JsonObject();
        params.addProperty("name", "atelier_" + tool);
        params.add("arguments", arguments);
        return request("tools/call", params);
    }

    JsonObject rejectedLookup(String id) {
        if (schemas.get("context").getAsJsonObject("properties").has("message_id")) {
            throw new AssertionError("Codex message lookup advertised to a local client");
        }

        var args = new JsonObject();
        args.addProperty("message_id", id);
        var params = new JsonObject();
        params.addProperty("name", "atelier_context");
        params.add("arguments", args);
        return request("tools/call", params);
    }

    // Exercise game-side enforcement independently of the client schema.
    JsonObject forceBuildWithoutPreview(String args) {
        var build = JsonParser.parseString(args).getAsJsonObject();
        if (schemas.get("build").getAsJsonObject("properties").has("preview")) {
            throw new AssertionError("The model can override preview policy");
        }

        validateArguments("build", build);
        build.addProperty("preview", false);
        var params = new JsonObject();
        params.addProperty("name", "atelier_build");
        params.add("arguments", build);
        return request("tools/call", params);
    }

    JsonObject raw(String name, String args) {
        var params = new JsonObject();
        params.addProperty("name", "atelier_" + name);
        var arguments = JsonParser.parseString(args).getAsJsonObject();
        validateArguments(name, arguments);
        params.add("arguments", arguments);
        if (measuring) {
            measuredCalls++;
            argumentChars += arguments.toString().length();
        }

        var result = request("tools/call", params);
        if (measuring && result.has("isError") && result.get("isError").getAsBoolean()) {
            errors++;
        }
        if (measuring && result.has("content")) {
            for (var item : result.getAsJsonArray("content")) {
                var content = item.getAsJsonObject();
                if (content.has("type") && content.get("type").getAsString().equals("image")) {
                    images++;
                } else if (content.has("text")) {
                    textChars += content.get("text").getAsString().length();
                }
            }
        }

        return result;
    }

    void beginCounts() {
        measuredCalls = argumentChars = textChars = images = errors = 0;
        measuring = true;
    }

    String endCounts() {
        measuring = false;
        return "calls=" + measuredCalls + " argumentsUtf16=" + argumentChars
                + " contentTextUtf16=" + textChars + " images=" + images + " errors=" + errors;
    }

    private void validateArguments(String name, JsonObject arguments) {
        var schema = schemas.get(name);
        if (schema == null) {
            throw new AssertionError("Unknown published tool: " + name);
        }

        validateValue(name, arguments, schema);
    }

    private static void validateValue(String path, JsonElement value, JsonObject schema) {
        if (schema.has("type")) {
            String type = schema.get("type").getAsString();
            boolean matches = switch (type) {
                case "object" -> value.isJsonObject();
                case "array" -> value.isJsonArray();
                case "string" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
                case "boolean" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
                case "number" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
                case "integer" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                        && value.getAsBigDecimal().stripTrailingZeros().scale() <= 0;
                default -> throw new AssertionError("Unsupported published type: " + type);
            };

            if (!matches) {
                throw new AssertionError("Expected " + type + " for " + path + ": " + value);
            }
        }
        if (schema.has("enum")) {
            boolean match = false;
            for (var allowed : schema.getAsJsonArray("enum")) {
                if (allowed.equals(value)) {
                    match = true;
                    break;
                }
            }

            if (!match) {
                throw new AssertionError("Invalid value for " + path + ": " + value);
            }
        }
        if (schema.has("required")) {
            for (var required : schema.getAsJsonArray("required")) {
                if (!value.getAsJsonObject().has(required.getAsString())) {
                    throw new AssertionError("Missing required argument for " + path + ": " + required.getAsString());
                }
            }
        }

        if (value.isJsonObject() && schema.has("properties")) {
            var properties = schema.getAsJsonObject("properties");
            for (var entry : value.getAsJsonObject().entrySet()) {
                String key = entry.getKey();
                if (!properties.has(key)) {
                    if (schema.has("additionalProperties") && !schema.get("additionalProperties").getAsBoolean()) {
                        throw new AssertionError("Undeclared argument for " + path + ": " + key);
                    }
                } else {
                    validateValue(path + "." + key, entry.getValue(), properties.getAsJsonObject(key));
                }
            }
        }

        if (value.isJsonArray()) {
            var array = value.getAsJsonArray();
            if ((schema.has("minItems") && array.size() < schema.get("minItems").getAsInt())
                    || (schema.has("maxItems") && array.size() > schema.get("maxItems").getAsInt())) {
                throw new AssertionError("Invalid array length for " + path + ": " + array.size());
            }
            if (schema.has("items")) {
                for (int i = 0; i < array.size(); i++) {
                    validateValue(path + "[" + i + "]", array.get(i), schema.getAsJsonObject("items"));
                }
            }
        }
    }

    private JsonObject request(String method, JsonObject params) {
        var request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", ++sequence);
        request.addProperty("method", method);
        request.add("params", params);
        send(request.toString());
        var response = readWireMessage();

        while (!response.has("id") && response.has("method")) {
            notifications.addLast(response);
            response = readWireMessage();
        }
        if (!response.has("result") || !request.get("id").equals(response.get("id"))) {
            throw new AssertionError("Unexpected MCP reply: " + response);
        }

        return response.getAsJsonObject("result");
    }

    JsonObject readMessage() {
        var queued = notifications.pollFirst();
        return queued != null ? queued : readWireMessage();
    }

    void assertNoNotifications() {
        request("ping", new JsonObject());
        if (!notifications.isEmpty()) {
            throw new AssertionError("Unexpected MCP notification: " + notifications.getFirst());
        }
    }

    void closeInputAndWait() {
        try {
            input.close();
            // Query the OS process state directly rather than waiting on the JDK process reaper.
            context.waitFor(client -> !process.isAlive(), 100);
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                throw new AssertionError("The local MCP bridge exited with code " + exitCode + " after input EOF");
            }
            if (!notifications.isEmpty() || output.readLine() != null) {
                throw new AssertionError("The local MCP bridge emitted unexpected output after input EOF");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private boolean allowProtection;
    private Predicate<Minecraft> playerDecision;

    JsonObject withDecision(String tool, String request, Predicate<Minecraft> decision) {
        playerDecision = decision;
        try {
            var receipt = raw(tool, request);
            if (playerDecision != null) {
                throw new AssertionError(tool + " did not wait for a player decision: " + receipt);
            }
            return receipt;
        } finally {
            playerDecision = null;
        }
    }

    JsonObject changeProtection(String request) {
        var input = JsonParser.parseString(request).getAsJsonObject();
        if (!"protect".equals(input.get("kind").getAsString()) ||
                context.computeOnClient(
                        c -> AtelierClient.session().team().question() != null)) {
            throw new AssertionError("Expected a new protection request");
        }

        allowProtection = true;
        try {
            var receipt = call("project", request);
            if (allowProtection) {
                throw new AssertionError("Protection changed without player approval: " + receipt);
            }
            return receipt;
        } finally {
            allowProtection = false;
        }
    }

    private JsonObject readWireMessage() {
        var read = CompletableFuture.supplyAsync(() -> {
            try {
                return output.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        context.waitFor(client -> {
            if (allowProtection) {
                var prompt = AtelierClient.session().team().question();
                if (prompt != null) {
                    if (!prompt.approval() || prompt.nativeRequest()) {
                        throw new AssertionError("Unexpected player question");
                    }

                    allowProtection = false;
                    prompt.answer(0);
                }
            }
            if (!read.isDone() && playerDecision != null && playerDecision.test(client)) {
                playerDecision = null;
            }
            return read.isDone();
        }, Boolean.getBoolean("atelier.test.mega") ? 4800 : 600);
        var line = read.join();
        if (line == null) {
            throw new AssertionError("stdio bridge closed before replying");
        }

        return JsonParser.parseString(line).getAsJsonObject();
    }

    private void send(String line) {
        try {
            input.write(line);
            input.newLine();
            input.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        try {
            try {
                input.close();
            } finally {
                // A failed test may leave readLine holding the reader lock awaiting player input.
                // Stop the test child first so the read is guaranteed to reach EOF before close.
                process.destroy();
                output.close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
