package dev.axiomatelier.protocol;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** A single, explicitly selected Chat Completions endpoint. Credentials never enter the tool protocol. */
public final class ChatApi implements ModelConnection {
    private final URI endpoint;
    private final String model;
    private final String key;
    private final JsonArray tools = new JsonArray();
    private final HttpClient http;
    private final boolean vision;
    private long calls;
    private long inputTokens;
    private long outputTokens;

    public ChatApi(URI endpoint, String model, String key, boolean vision) {
        validate(endpoint, model);
        this.vision = vision;
        this.endpoint = endpoint;
        this.model = model;
        this.key = key.strip();
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        for (var tool : ToolCatalog.tools()) {
            var schema = tool.getAsJsonObject();
            String name = schema.get("name").getAsString();
            if (name.equals("atelier_message") || (!vision && name.equals("atelier_capture"))) {
                continue;
            }
            var function = new JsonObject();
            function.addProperty("name", name);
            function.add("description", schema.get("description"));
            function.add("parameters", schema.get("inputSchema"));
            var definition = new JsonObject();
            definition.addProperty("type", "function");
            definition.add("function", function);
            tools.add(definition);
        }
    }

    public static void validate(URI endpoint, String model) {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null || endpoint.getQuery() != null || model.isBlank()
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535 || endpoint.getRawAuthority().endsWith(":")
                || !("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalArgumentException("Provide a model and a full HTTP or HTTPS endpoint");
        }
    }

    /** Classify literal loopback addresses without resolving user-entered host names. */
    public static String remoteHttpDestination(URI endpoint) {
        if (endpoint == null || !"http".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null) {
            return null;
        }
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.equals("localhost.") || host.matches("127(?:\\.\\d{1,3}){3}")
                || host.matches("\\[[0:]+:0*1\\]")) {
            return null;
        }
        return host + ":" + (endpoint.getPort() == -1 ? 80 : endpoint.getPort());
    }

    @Override
    public String provider() {
        return model + " · " + endpoint.getHost();
    }

    public long calls() {
        return calls;
    }

    public long inputTokens() {
        return inputTokens;
    }

    public long outputTokens() {
        return outputTokens;
    }

    @Override
    public CompletableFuture<JsonObject> complete(JsonArray messages) {
        var request = new JsonObject();
        request.addProperty("model", model);
        request.add("messages", vision ? messages.deepCopy() : withoutImages(messages));
        request.add("tools", tools);
        request.addProperty("stream", false);
        var builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString(), StandardCharsets.UTF_8));
        if (!key.isEmpty()) {
            builder.header("Authorization", "Bearer " + key);
        }
        calls++;
        return http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(this::read);
    }

    private static JsonArray withoutImages(JsonArray source) {
        var messages = source.deepCopy();
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!message.has("content") || !message.get("content").isJsonArray())
                continue;
            var content = message.getAsJsonArray("content");
            for (int j = content.size() - 1; j >= 0; j--) {
                var block = content.get(j);
                if (block.isJsonObject() && block.getAsJsonObject().has("type")
                        && "image_url".equals(block.getAsJsonObject().get("type").getAsString()))
                    content.remove(j);
            }
            if (content.isEmpty())
                messages.remove(i);
        }
        return messages;
    }

    private JsonObject read(HttpResponse<String> response) {
        if (response.statusCode() != 200) {
            // Some servers echo authentication failures with the credential in the body.
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        try {
            return readBody(response.body());
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Invalid provider response");
        }
    }

    private JsonObject readBody(String raw) {
        var body = JsonParser.parseString(raw).getAsJsonObject();
        if (body.has("usage") && body.get("usage").isJsonObject()) {
            var usage = body.getAsJsonObject("usage");
            if (usage.has("prompt_tokens") && usage.has("completion_tokens")) {
                inputTokens += usage.get("prompt_tokens").getAsLong();
                outputTokens += usage.get("completion_tokens").getAsLong();
            }
        }
        var choice = body.getAsJsonArray("choices").get(0).getAsJsonObject();
        if (choice.has("finish_reason") && "length".equals(choice.get("finish_reason").getAsString())) {
            throw new IllegalStateException("Response length limit");
        }
        return choice.getAsJsonObject("message");
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
