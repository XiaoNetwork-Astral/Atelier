package me.bluefunny.atelier.bridge;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Optional host hook. The prompt stays in this short-lived process. */
public final class PromptHook {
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

    static String signal(JsonObject event, String claude, long at) {
        if (!event.has("hook_event_name") || !"UserPromptSubmit".equals(event.get("hook_event_name").getAsString()) ||
                event.has("agent_id") || event.has("agent_type") || event.has("is_sidechain") || !event.has("prompt")) {
            return null;
        }

        String id = event.get("session_id").getAsString();
        String text = event.get("prompt").getAsString().strip();
        if (!id.matches("[a-zA-Z0-9_:-]{1,160}") || text.isEmpty() || text.startsWith("<")) {
            return null;
        }
        // Claude fires UserPromptSubmit for scheduled tasks and other agents too.
        if (claude != null) {
            if (!claude.equals(id) || !text.matches("(?si)^@atelier\\s+\\S.*")) {
                return null;
            }
        } else if (!event.has("turn_id") || event.get("turn_id").getAsString().isBlank()) {
            return null;
        }

        return id + " " + at;
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            return;
        }
        try {
            var started = ProcessHandle.current().info().startInstant().orElseThrow();
            byte[] bytes = System.in.readNBytes(1024 * 1024 + 1);
            if (bytes.length > 1024 * 1024) {
                return;
            }

            var parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            String signal = signal(parsed, System.getenv("CLAUDE_CODE_SESSION_ID"), started.toEpochMilli());
            if (signal == null) {
                return;
            }

            String reply = StdioBridge.prompt(Path.of(args[0]), signal);
            if (reply == null || !reply.matches("[0-9a-f-]{36}")) {
                return;
            }
            var msg = new JsonObject();
            var hook = new JsonObject();
            hook.addProperty("hookEventName", "UserPromptSubmit");
            hook.addProperty("additionalContext",
                    "[Atelier] The player sent new instructions after stopping. Call atelier_action op=resume ticket="
                            + reply + " only in this conversation before continuing.");
            msg.add("hookSpecificOutput", hook);
            System.out.println(msg);
        } catch (IOException | RuntimeException unavailable) {
            // No active game binding. Never print prompt text, paths or credentials.
        }
    }
}
