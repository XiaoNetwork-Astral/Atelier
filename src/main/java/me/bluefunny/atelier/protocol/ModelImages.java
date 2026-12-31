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
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/** Only look up metadata on the configured origin. Never probe using a player's images. */
final class ModelImages {
    private ModelImages() {
    }

    enum ImageSupport {
        UNKNOWN,
        UNSUPPORTED,
        SUPPORTED
    }

    record Metadata(ImageSupport images, int contextWindow) {
    }

    private static final Metadata UNKNOWN = new Metadata(ImageSupport.UNKNOWN, 0);

    // A failed probe is not a capability claim and must not be cached as one.
    static Metadata detect(HttpClient client, URI endpoint, String key, ApiOptions options)
            throws InterruptedException {
        String path = endpoint.getRawPath();
        String suffix = "/" + options.format().path;
        if (!path.endsWith(suffix)) {
            return UNKNOWN;
        }

        try {
            URI models = ApiProfile.withPath(endpoint, path.substring(0, path.length() - suffix.length()) + "/models");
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
                    return null;
                }

                int limit = 2 * 1024 * 1024;
                byte[] data = stream.readNBytes(limit + 1);
                if (data.length > limit) {
                    return null;
                }

                var catalog = JsonParser.parseString(new String(data, StandardCharsets.UTF_8));
                return catalog.isJsonObject() ? metadata(catalog.getAsJsonObject(), options.model()) : null;
            }
        } catch (IOException | JsonParseException unavailable) {
            return null;
        }
    }

    static Metadata metadata(JsonObject catalog, String id) {
        var data = catalog.get("data");
        if (data == null || !data.isJsonArray()) {
            return null;
        }
        for (var element : data.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }

            var model = element.getAsJsonObject();
            var advertised = model.get("id");
            if (advertised != null && advertised.isJsonPrimitive() && advertised.getAsJsonPrimitive().isString()
                    && id.equals(advertised.getAsString())) {
                return new Metadata(imageSupport(model), ModelChoice.contextWindow(model));
            }
        }

        return UNKNOWN;
    }

    static boolean supports(JsonObject model) {
        return imageSupport(model) == ImageSupport.SUPPORTED;
    }

    private static ImageSupport imageSupport(JsonObject model) {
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
                    return value.getAsBoolean() ? ImageSupport.SUPPORTED : ImageSupport.UNSUPPORTED;
                }
            }
            for (String field : List.of("inputModalities", "input_modalities")) {
                var modalities = info.get(field);
                if (modalities == null || !modalities.isJsonArray()) {
                    continue;
                }

                var inputs = modalities.getAsJsonArray();
                boolean known = !inputs.isEmpty();
                for (var input : inputs) {
                    if (!input.isJsonPrimitive() || !input.getAsJsonPrimitive().isString()
                            || input.getAsString().isBlank()) {
                        known = false;
                    } else if ("image".equals(input.getAsString())) {
                        return ImageSupport.SUPPORTED;
                    }
                }
                if (known) {
                    return ImageSupport.UNSUPPORTED;
                }
            }
        }

        return ImageSupport.UNKNOWN;
    }
}
