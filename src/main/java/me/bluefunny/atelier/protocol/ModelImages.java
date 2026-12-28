package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Only look up metadata on the configured origin. Never probe using a player's images. */
final class ModelImages {
    private ModelImages() {
    }

    static JsonObject detect(HttpClient client, URI endpoint, String key, ApiOptions options)
            throws InterruptedException {
        String path = endpoint.getRawPath();
        String suffix = "/" + options.format().path;
        if (!path.endsWith(suffix)) {
            return new JsonObject();
        }

        try {
            URI models = URI.create(endpoint.getScheme() + "://" + endpoint.getRawAuthority()
                    + path.substring(0, path.length() - suffix.length()) + "/models");
            var get = HttpRequest.newBuilder(models).timeout(Duration.ofSeconds(4)).GET();
            boolean messages = options.format() == ApiOptions.Format.MESSAGES;
            if (messages) {
                get.header("anthropic-version", "2023-06-01");
            }

            if (!key.isEmpty()) {
                get.header(messages ? "x-api-key" : "Authorization", messages ? key : "Bearer " + key);
            }
            var response = client.send(get.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                if (response.statusCode() != 200) {
                    return new JsonObject();
                }

                byte[] data = stream.readNBytes(2_097_153);
                if (data.length > 2_097_152) {
                    return new JsonObject();
                }
                return find(JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject(),
                        options.model());
            }
        } catch (IOException | RuntimeException unavailable) {
            return new JsonObject();
        }
    }

    static boolean supports(JsonObject list, String id) {
        return supports(find(list, id));
    }

    private static JsonObject find(JsonObject list, String id) {
        if (!list.has("data") || !list.get("data").isJsonArray()) {
            return new JsonObject();
        }
        for (var element : list.getAsJsonArray("data")) {
            if (!element.isJsonObject()) {
                continue;
            }

            var model = element.getAsJsonObject();
            if (!model.has("id") || !model.get("id").isJsonPrimitive() || !id.equals(model.get("id").getAsString())) {
                continue;
            }
            return model;
        }

        return new JsonObject();
    }

    static boolean supports(JsonObject model) {
        for (String key : List.of("capabilities", "architecture", "")) {
            if (!key.isEmpty() && (!model.has(key) || !model.get(key).isJsonObject())) {
                continue;
            }

            var info = key.isEmpty() ? model : model.getAsJsonObject(key);
            for (String name : List.of("vision", "image_input", "supports_vision", "supports_image_input")) {
                var value = info.get(name);
                if (value != null && value.isJsonObject()) {
                    value = value.getAsJsonObject().get("supported");
                }

                if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
                    return value.getAsBoolean();
                }
            }
            for (String field : List.of("inputModalities", "input_modalities")) {
                if (info.has(field) && info.get(field).isJsonArray()) {
                    return info.getAsJsonArray(field).asList().stream()
                            .anyMatch(v -> v.isJsonPrimitive() && "image".equals(v.getAsString()));
                }
            }
        }

        return false;
    }
}
