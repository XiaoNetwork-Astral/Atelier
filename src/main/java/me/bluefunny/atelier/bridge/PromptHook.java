package me.bluefunny.atelier.bridge;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.bluefunny.atelier.protocol.ExternalInput;

/** Optional host hook. The prompt stays in this short-lived process. */
public final class PromptHook {
    private static final int MAX_EVENT_BYTES = 1024 * 1024;
    private static final Pattern SESSION_ID = Pattern.compile("[a-zA-Z0-9_:-]{1,160}");
    private static final Pattern CLAUDE_MENTION = Pattern.compile("(?si)^@atelier\\s+\\S.*");
    private static final List<String> AGENT_FIELDS = List.of("agent_id", "agent_type");

    private PromptHook() {
    }

    public static JsonObject configuration(Path jar, Path descriptor) {
        var result = JsonParser.parseString("""
                {"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","timeout":5}]}]}}
                """).getAsJsonObject();
        String command = command(jar, descriptor).stream().map(arg -> {
            if (arg.chars().anyMatch(
                    c -> c == '"' || c == '$' || c == 96 || c == '%' || c == '!' || Character.isISOControl(c))) {
                throw new IllegalArgumentException("Invalid local hook path");
            }

            return "\"" + arg.replace('\\', '/') + "\"";
        }).collect(Collectors.joining(" "));
        result.getAsJsonObject("hooks").getAsJsonArray("UserPromptSubmit").get(0).getAsJsonObject()
                .getAsJsonArray("hooks").get(0).getAsJsonObject().addProperty("command", command);
        return result;
    }

    public static List<String> command(Path jar, Path descriptor) {
        try {
            var gson = Path.of(JsonParser.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    jar.toAbsolutePath() + File.pathSeparator + gson, PromptHook.class.getName(),
                    descriptor.toAbsolutePath().toString());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    record Signal(String frame, String reason) {
    }

    static Signal signal(JsonObject event, String claude, long at) {
        if (!"UserPromptSubmit".equals(text(event.get("hook_event_name")))) {
            return new Signal(null, "UNSUPPORTED_EVENT");
        }
        var sidechain = event.get("is_sidechain");
        if (sidechain != null && (!sidechain.isJsonPrimitive() || !sidechain.getAsJsonPrimitive().isBoolean())) {
            return new Signal(null, "UNKNOWN_SOURCE");
        }
        if (sidechain != null && sidechain.getAsBoolean()) {
            return new Signal(null, "SUBAGENT");
        }
        for (var field : AGENT_FIELDS) {
            var metadata = event.get(field);
            if (metadata != null && !metadata.isJsonNull()) {
                var value = text(metadata);
                if (value == null || !value.isBlank()) {
                    return new Signal(null, value == null ? "UNKNOWN_SOURCE" : "SUBAGENT");
                }
            }
        }

        String id = text(event.get("session_id"));
        String turn = text(event.get("turn_id"));
        if (id == null || !SESSION_ID.matcher(id).matches()
                || (claude != null ? !claude.equals(id) : turn == null || turn.isBlank())) {
            return new Signal(null, "UNKNOWN_SOURCE");
        }

        String prompt = text(event.get("prompt"));
        if (prompt == null || prompt.isBlank()) {
            return new Signal(null, "EMPTY_PROMPT");
        }
        // Claude also submits background prompts. Keep the explicit mention gate.
        if (claude != null && !CLAUDE_MENTION.matcher(prompt.strip()).matches()) {
            return new Signal(null, "NO_EXPLICIT_MENTION");
        }

        return new Signal(id + " " + at, null);
    }

    private static String text(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }

    private static void report(String reason) {
        System.err.println("[Atelier] External prompt: " + reason);
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            report("INVALID_ARGUMENTS");
            return;
        }

        Signal signal;
        try {
            var started = ProcessHandle.current().info().startInstant().orElseGet(Instant::now);
            byte[] bytes = System.in.readNBytes(MAX_EVENT_BYTES + 1);
            if (bytes.length > MAX_EVENT_BYTES) {
                report("EVENT_TOO_LARGE");
                return;
            }
            var event = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            signal = signal(event, System.getenv("CLAUDE_CODE_SESSION_ID"), started.toEpochMilli());
        } catch (IOException | RuntimeException invalidEvent) {
            report("INVALID_EVENT");
            return;
        }

        if (signal.reason() != null) {
            report(signal.reason());
            return;
        }
        try {
            String reply = StdioBridge.prompt(Path.of(args[0]), signal.frame());
            report(reply == null ? "BRIDGE_UNAVAILABLE" : ExternalInput.Observation.valueOf(reply).name());
        } catch (IOException | IllegalArgumentException unavailable) {
            report("BRIDGE_UNAVAILABLE");
        }
    }
}
