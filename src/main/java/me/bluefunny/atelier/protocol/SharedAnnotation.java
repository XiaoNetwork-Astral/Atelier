package me.bluefunny.atelier.protocol;

import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** Control fields stay outside the persisted annotation and the native renderer. */
public record SharedAnnotation(String mode, UUID id, long revision, JsonObject body) {

    private static final Set<String> CREATE = Set.of("draw", "lines", "freehand", "box", "text", "image");

    public static boolean requested(JsonObject args) {
        return args.get("op") instanceof JsonPrimitive op && op.isString() && op.getAsString().equals("annotation")
                && args.get("config") instanceof JsonObject config && config.has("scope");
    }

    public static boolean readOnly(JsonObject args) {
        if (!requested(args)) {
            return false;
        }
        var config = args.getAsJsonObject("config");
        return config.get("scope") instanceof JsonPrimitive scope && scope.isString()
                && scope.getAsString().equals("shared")
                && config.get("mode") instanceof JsonPrimitive mode && mode.isString()
                && (mode.getAsString().equals("list") || mode.getAsString().equals("get"));
    }

    public static SharedAnnotation parse(JsonObject args) {
        if (!requested(args) || args.has("from") || args.has("to") || args.has("source") || args.has("selector")) {
            throw new IllegalArgumentException("Shared annotations take only op=annotation and config");
        }
        var config = args.getAsJsonObject("config");
        if (!Values.text(config, "scope", "").equals("shared") || config.has("duration")) {
            throw new IllegalArgumentException("Use scope=shared without duration, or omit scope for a session note");
        }
        String mode = Values.text(config, "mode", "");
        boolean create = CREATE.contains(mode);
        boolean list = mode.equals("list");
        boolean get = mode.equals("get");
        boolean erase = mode.equals("erase");
        if (!(create || list || get || erase || mode.equals("edit") || mode.equals("move") || mode.equals("rotate"))) {
            throw new IllegalArgumentException("Specify a shared annotation mode; bulk clear is local only");
        }
        boolean existing = !list && !create;
        if (existing != config.has("id") || !existing && config.has("revision")) {
            throw new IllegalArgumentException("Only existing shared annotations take id and revision");
        }
        long revision = Values.whole(config, "revision", 0);
        if (revision == 0 && (config.has("revision") || existing && !get)) {
            throw new IllegalArgumentException("Specify the current positive annotation revision before editing");
        }
        var body = config.deepCopy();
        body.remove("scope");
        body.remove("id");
        body.remove("revision");
        if ((get || list || erase) && body.size() != 1) {
            throw new IllegalArgumentException("Unexpected shape fields for shared annotation " + mode);
        }
        return new SharedAnnotation(mode, existing ? Values.id(config, "id") : null, revision, body);
    }
}
