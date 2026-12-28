package me.bluefunny.atelier.protocol;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Extract just the provider's diagnostic fields. Never print a raw response, URL or authorization header. */
public final class ServiceError extends IllegalStateException implements ModelConnection.Problem {
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)https?://\\S+|\\S+@\\S+|(?:bearer\\s+|(?:authorization|x-api-key|api[_ -]?key|access_token"
                    + "|refresh_token|id_token|account_id|user_id|client_id|nonce|state|code_verifier|code|sub)"
                    + "[\"']?\\s*[:=]\\s*[\"']?)[^\\s,;&]+|(?:sk-|oaiapp_|acct_|user[-_]|org[-_]|sess-|eyJ)[\\w./+=*-]+"
                    + "|(?!(?-i:[a-z_]{40,90})(?![a-z0-9_]))\\b[a-zA-Z0-9_+./=-]{40,}|[\\da-f]{8}(?:-[\\da-f]{4}){3}-[\\da-f]{12}");
    private final String detail;
    private final Duration retryAfter;
    private final boolean transportFailure;

    public ServiceError(String summary, String detail) {
        this(summary, detail, Duration.ZERO, false);
    }

    public ServiceError(String summary, String detail, Duration retryAfter, boolean transportFailure) {
        super(summary);
        this.detail = detail;
        this.retryAfter = retryAfter;
        this.transportFailure = transportFailure;
    }

    public static ServiceError transport(IOException failure, String... secrets) {
        return new ServiceError("Model request failed", local(failure, secrets), Duration.ZERO,
                ModelRequests.temporary(failure));
    }

    @Override
    public Duration retryAfter() {
        return retryAfter;
    }

    @Override
    public boolean transportFailure() {
        return transportFailure;
    }

    @Override
    public String code() {
        return getMessage();
    }

    @Override
    public String detail() {
        return detail;
    }

    public static String http(int status, String body, String... secrets) {
        try {
            return http(status, JsonParser.parseString(body).getAsJsonObject(), secrets);
        } catch (RuntimeException malformed) {
            return "HTTP " + status;
        }
    }

    public static String http(int status, JsonObject object, String... secrets) {
        String header = "HTTP " + status;
        if (object == null) {
            return header;
        }

        var error = object.has("error") && object.get("error").isJsonObject()
                ? object.getAsJsonObject("error")
                : object;
        String code = field(error, "code", "error", "type");
        String text = field(error, "message", "error_description", "detail");
        return header + fields(code, text, secrets);
    }

    public static String fields(String code, String message, String... secrets) {
        String original = (code == null ? "" : code) + " " + (message == null ? "" : message);
        String value = clean(original, secrets);
        return value.isEmpty() ? "" : "  " + value;
    }

    private static String field(JsonObject object, String... names) {
        for (var name : names) {
            var value = object.get(name);
            if (value != null && value.isJsonPrimitive()
                    && (value.getAsJsonPrimitive().isString() || value.getAsJsonPrimitive().isNumber())) {
                return value.getAsString();
            }
        }

        return "";
    }

    public static String local(Throwable error, String... secrets) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        String type = error.getClass().getSimpleName();
        return error.getMessage() == null ? type : type + fields("", error.getMessage(), secrets);
    }

    public static String clean(String value, String... secrets) {
        if (value == null || value.length() > 8192) {
            return "";
        }
        for (String secret : secrets) {
            if (secret != null && !secret.isBlank()) {
                value = value.replace(secret, "[redacted]");
                value = value.replace(URLEncoder.encode(secret, StandardCharsets.UTF_8),
                        "[redacted]");
            }
        }

        value = PRIVATE.matcher(value.replaceAll("[\\p{Cc}\\p{Cf}§]", " ")).replaceAll("[redacted]")
                .strip().replaceAll("\\s+", " ");
        int block = value.indexOf('{');
        if (block >= 0) {
            value = value.substring(0, block).strip();
        }

        return value.length() > 360 ? value.substring(0, 357) + "..." : value;
    }
}
