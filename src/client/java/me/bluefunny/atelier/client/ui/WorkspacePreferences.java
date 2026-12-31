package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import me.bluefunny.atelier.config.Toml;

/** Global preferences are independent of the world-specific conversation archive. */
final class WorkspacePreferences {
    private static final String CONNECTION = "connection.toml";
    private static final String DISPLAY = "interface.toml";
    private static final String SELECTION = "selection.toml";
    private static final String PROGRESS = "state/guidance.toml";
    private static final List<String> MODULES = List.of(CONNECTION, DISPLAY, SELECTION, PROGRESS);
    private static final Set<String> MODES = Set.of("API", "SUBSCRIPTION", "CODEX", "CLAUDE", "MCP");
    private static final Set<String> BOOLEANS = Set.of("hideRegions", "hideCards", "hideProjection", "hideSessions",
            "showAgents", "closeOnEscape", "throughBlocks", "playerDeny", "playerReadOnly", "aiWritable", "chatInF1",
            "tips.off", "intro", "tour", "vision");
    private static final Set<String> INTEGERS = Set.of("selectionReach", "toastLimit", "agentCount", "agentDepth");
    private static final Map<String, String> RESTRICTED = Map.of("selectionReach", "1", "agentCount", "0", "agentDepth",
            "0", "playerDeny", "true", "playerReadOnly", "true", "aiWritable", "false");

    private final Path directory;
    private final Map<String, Snapshot> saved = new LinkedHashMap<>();
    private final Set<String> blocked = new HashSet<>();
    private final Set<String> emptyPermissions = new HashSet<>();
    private final Properties current = new Properties();
    private boolean loadFailed;

    private record Snapshot(String text, JsonObject values) {
    }

    WorkspacePreferences(Path directory) {
        this.directory = directory;
    }

    private static String module(String key) {
        return switch (key) {
            case "playerDeny", "playerReadOnly", "aiWritable", "selectionReach", "throughBlocks", "hideRegions",
                    "hideCards" ->
                SELECTION;
            case "intro", "tour" -> PROGRESS;
            case "connection", "vision", "codex.tier", "agentDepth", "agentCount" -> CONNECTION;
            case "tips.off" -> DISPLAY;
            default -> {
                if (key.startsWith("tips.")) {
                    yield PROGRESS;
                }
                if (key.startsWith("provider.") || key.endsWith(".model") || key.endsWith(".effort")
                        || key.endsWith(".vision")) {
                    yield CONNECTION;
                }
                yield DISPLAY;
            }
        };
    }

    private static Properties defaults() {
        var result = new Properties();
        result.setProperty("connection", "");
        result.setProperty("selectionReach", "8");
        result.setProperty("agentDepth", "2");
        result.setProperty("agentCount", "4");
        result.setProperty("toastLimit", "3");
        for (var key : BOOLEANS) {
            if (!module(key).equals(PROGRESS) && !key.equals("vision")) {
                result.setProperty(key, "false");
            }
        }
        return result;
    }

    static String modeOf(String provider) {
        if (provider == null) {
            return null;
        }
        int separator = provider.indexOf(':');
        String mode = separator < 0 ? provider : provider.substring(0, separator);
        return MODES.contains(mode) && (separator < 0 || !provider.substring(separator + 1).isBlank()) ? mode : null;
    }

    private static void migrate(Properties old, Set<String> conflicts) {
        String picked = old.getProperty("connection");
        String mode = conflicts.contains("connection") ? null : modeOf(picked);
        var worldModes = new HashSet<String>();
        var providers = new LinkedHashMap<String, Set<String>>();
        boolean uncertain = false;
        for (var key : old.stringPropertyNames()) {
            if (!key.startsWith("connection.")) {
                continue;
            }
            String provider = (String) old.remove(key);
            int suffix = key.indexOf('.', "connection.".length());
            String candidate = modeOf(provider);
            if (conflicts.remove(key) || candidate == null
                    || suffix >= 0 && !key.substring(suffix + 1).equals(candidate)) {
                uncertain = true;
                continue;
            }
            if (suffix < 0) {
                worldModes.add(candidate);
            }
            if (suffix >= 0 || !candidate.equals(provider)) {
                providers.computeIfAbsent(candidate, unused -> new HashSet<>()).add(provider);
            }
        }
        // Only the old global key recorded an explicit last mode. World entries are unordered.
        if (picked == null && !uncertain && worldModes.size() == 1) {
            String only = worldModes.iterator().next();
            if (providers.getOrDefault(only, Set.of()).size() <= 1) {
                mode = only;
            }
        }
        if (mode != null) {
            old.setProperty("connection", mode);
            String key = "provider." + mode;
            var candidates = providers.getOrDefault(mode, Set.of());
            if (picked != null && !mode.equals(picked)) {
                old.setProperty(key, picked);
                conflicts.remove(key);
            } else if (!old.containsKey(key)) {
                if (uncertain || candidates.size() > 1
                        || picked == null && candidates.isEmpty() && !mode.equals("MCP") && !mode.equals("CLAUDE")) {
                    // A known mode with an unknown provider must not auto-connect to a default provider.
                    old.setProperty(key, "");
                } else if (candidates.size() == 1) {
                    old.setProperty(key, candidates.iterator().next());
                }
            }
        }
        old.remove("API.model");
        old.remove("API.effort");
    }

    Properties load(Path legacy) {
        var missing = new ArrayList<String>();
        var result = defaults();
        for (String name : MODULES) {
            try {
                String text = read(directory.resolve(name));
                if (text == null) {
                    missing.add(name);
                    continue;
                }
                var values = Toml.parse(text);
                saved.put(name, new Snapshot(text, values));
                var valid = new HashSet<String>();
                for (var entry : values.entrySet()) {
                    String key = entry.getKey();
                    if (!name.equals(module(key)) || key.startsWith("connection.")
                            || !(entry.getValue() instanceof JsonPrimitive value)) {
                        blocked.add(name);
                        continue;
                    }
                    try {
                        var normalized = scalar(key, value.getAsString());
                        if (typed(key) && (value.isNumber() != normalized.isNumber()
                                || value.isBoolean() != normalized.isBoolean())) {
                            throw new IOException("Unexpected preference type");
                        }
                        result.setProperty(key, normalized.getAsString());
                        valid.add(key);
                    } catch (IOException invalid) {
                        blocked.add(name);
                        if (key.startsWith("provider.")) {
                            result.setProperty(key, "");
                        }
                    }
                }
                restrict(result, name, valid);
                if (blocked.contains(name)) {
                    restrictProvider(result, name, valid);
                } else if (valid.isEmpty() && (name.equals(SELECTION) || name.equals(CONNECTION))) {
                    emptyPermissions.add(name);
                }
            } catch (IOException | SecurityException invalid) {
                blocked.add(name);
                restrict(result, name, Set.of());
            }
        }
        if (!missing.isEmpty()) {
            loadMissing(legacy, missing, result);
        }
        current.putAll(result);
        return result;
    }

    private void loadMissing(Path legacy, List<String> missing, Properties result) {
        var duplicates = new HashSet<String>();
        var old = new Properties() {
            @Override
            public synchronized Object put(Object key, Object value) {
                Object previous = super.put(key, value);
                if (previous != null && !previous.equals(value)) {
                    duplicates.add((String) key);
                }
                return previous;
            }
        };
        Set<String> conflicts;
        try {
            String source = read(legacy);
            if (source != null) {
                old.load(new java.io.StringReader(source));
            } else if (missing.size() != MODULES.size()) {
                for (var name : missing) {
                    restrict(result, name, Set.of());
                }
            }
            conflicts = new HashSet<>(duplicates);
            migrate(old, conflicts);
        } catch (IOException | IllegalArgumentException | SecurityException invalid) {
            for (var name : missing) {
                blocked.add(name);
                restrict(result, name, Set.of());
            }
            return;
        }
        var valid = new HashSet<String>();
        for (var key : old.stringPropertyNames()) {
            String name = module(key);
            if (!missing.contains(name)) {
                continue;
            }
            try {
                if (conflicts.contains(key)) {
                    throw new IOException("Conflicting legacy preference");
                }
                result.setProperty(key, scalar(key, old.getProperty(key)).getAsString());
                valid.add(key);
            } catch (IOException invalid) {
                blocked.add(name);
                if (key.startsWith("provider.")) {
                    result.setProperty(key, "");
                }
            }
        }
        var generated = new LinkedHashMap<String, JsonObject>();
        for (var name : missing) {
            if (blocked.contains(name)) {
                restrict(result, name, valid);
                restrictProvider(result, name, valid);
            } else {
                generated.put(name, new JsonObject());
            }
        }
        try {
            for (String key : new TreeSet<>(result.stringPropertyNames())) {
                var values = generated.get(module(key));
                if (values != null) {
                    values.add(key, scalar(key, result.getProperty(key)));
                }
            }
            write(generated);
        } catch (IOException invalid) {
            loadFailed = true;
        }
    }

    private static void restrict(Properties result, String name, Set<String> valid) {
        RESTRICTED.forEach((key, value) -> {
            if (name.equals(module(key)) && !valid.contains(key)) {
                result.setProperty(key, value);
            }
        });
    }

    private static void restrictProvider(Properties result, String name, Set<String> valid) {
        String mode = result.getProperty("connection");
        if (name.equals(CONNECTION) && !mode.isEmpty() && !valid.contains("provider." + mode)) {
            result.setProperty("provider." + mode, "");
        }
    }

    private static boolean typed(String key) {
        return BOOLEANS.contains(key) || INTEGERS.contains(key) || key.startsWith("tips.") || key.endsWith(".vision")
                || key.equals("connection") || key.startsWith("provider.") || key.endsWith(".model")
                || key.endsWith(".effort") || key.equals("codex.tier");
    }

    private static JsonPrimitive scalar(String key, String value) throws IOException {
        if (INTEGERS.contains(key) || key.startsWith("tips.") && !key.equals("tips.off")) {
            try {
                int number = Integer.parseInt(value);
                if (number >= 0) {
                    return new JsonPrimitive(number);
                }
            } catch (NumberFormatException invalid) {
                // Reject non-integers as well as out-of-range integers.
            }
            throw new IOException("Expected a nonnegative integer preference");
        }
        if (BOOLEANS.contains(key) || key.endsWith(".vision") && !value.equals("auto")) {
            if (value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false")) {
                return new JsonPrimitive(Boolean.parseBoolean(value));
            }
            throw new IOException("Expected a boolean preference");
        }
        if (key.equals("connection") && !value.isEmpty() && !MODES.contains(value)) {
            throw new IOException("Unknown connection mode");
        }
        if (key.startsWith("provider.")) {
            String mode = key.substring("provider.".length());
            if (!MODES.contains(mode) || !value.isEmpty() && !mode.equals(modeOf(value))) {
                throw new IOException("Provider does not match its connection mode");
            }
        }
        return new JsonPrimitive(value);
    }

    boolean loadFailed() {
        return loadFailed || !blocked.isEmpty() || !emptyPermissions.isEmpty();
    }

    void restore(Properties destination) {
        destination.clear();
        destination.putAll(current);
    }

    void persist(Properties properties, boolean explicit) throws IOException {
        if (current.equals(properties)) {
            return;
        }
        var changed = new LinkedHashMap<String, JsonObject>();
        var keys = new TreeSet<>(current.stringPropertyNames());
        keys.addAll(properties.stringPropertyNames());
        for (var key : keys) {
            var value = properties.getProperty(key);
            if (Objects.equals(value, current.getProperty(key))) {
                continue;
            }
            String name = module(key);
            if (blocked.contains(name)) {
                throw new IOException("An edited preference module could not be loaded");
            }
            var values = changed.get(name);
            if (values == null) {
                boolean recovering = emptyPermissions.contains(name);
                if (recovering && (!explicit || !changesLimits(name, properties))) {
                    throw new IOException("An empty permission module requires an explicit permission or limit change");
                }
                var prior = saved.get(name);
                // Explicit recovery starts from all effective values, not just the keys changed in the UI.
                values = prior == null || recovering ? materialize(name) : prior.values().deepCopy();
                changed.put(name, values);
            }
            if (value == null) {
                values.remove(key);
            } else {
                values.add(key, scalar(key, value));
            }
        }
        write(changed);
        emptyPermissions.removeAll(changed.keySet());
        current.clear();
        current.putAll(properties);
    }

    private boolean changesLimits(String name, Properties properties) {
        for (var key : RESTRICTED.keySet()) {
            if (name.equals(module(key)) && !Objects.equals(current.getProperty(key), properties.getProperty(key))) {
                return true;
            }
        }
        return false;
    }

    private JsonObject materialize(String name) throws IOException {
        var values = new JsonObject();
        for (var key : new TreeSet<>(current.stringPropertyNames())) {
            if (name.equals(module(key))) {
                values.add(key, scalar(key, current.getProperty(key)));
            }
        }
        return values;
    }

    private static String read(Path file) throws IOException {
        if (Files.isSymbolicLink(file.getParent())) {
            throw new IOException("Invalid preference directory");
        }
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid preference file");
        }
        return Files.readString(file);
    }

    private void write(Map<String, JsonObject> changed) throws IOException {
        if (changed.isEmpty()) {
            return;
        }
        var next = new LinkedHashMap<String, Snapshot>();
        var written = new ArrayList<String>();
        try {
            for (var name : MODULES) {
                var values = changed.get(name);
                if (values != null) {
                    next.put(name, new Snapshot(Toml.format(values), values));
                }
            }
            for (var entry : next.entrySet()) {
                String name = entry.getKey();
                var file = directory.resolve(name);
                var previous = saved.get(name);
                if (!Objects.equals(previous == null ? null : previous.text(), read(file))) {
                    throw new IOException("A preference module changed on disk");
                }
                Toml.write(file, entry.getValue().text());
                written.add(name);
            }
        } catch (IOException | SecurityException failure) {
            // A single Apply can touch more than one module. Restore the original text on failure.
            for (var name : written.reversed()) {
                try {
                    Path file = directory.resolve(name);
                    if (Objects.equals(next.get(name).text(), read(file))) {
                        var previous = saved.get(name);
                        if (previous == null) {
                            Files.deleteIfExists(file);
                        } else {
                            Toml.write(file, previous.text());
                        }
                    }
                } catch (IOException | SecurityException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw new IOException("Could not save client preferences", failure);
        }
        saved.putAll(next);
    }
}
