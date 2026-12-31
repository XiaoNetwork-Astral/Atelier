package me.bluefunny.atelier.protocol;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.axiom.AxiomTool;
import me.bluefunny.atelier.server.MarkerArea;

/** Validate model arguments before flattening options or adding trusted runtime fields. */
public final class ToolArguments {
    private ToolArguments() {
    }

    private static final Set<String> EDIT = Set.of("label", "inside", "protect", "pace", "interval", "depends",
            "request", "tile", "select");
    private static final Set<String> EXPORT = Set.of("preview", "version", "contents");
    private static final Set<String> IMPORT = Set.of("contents", "air");

    static String optionNames(String operation) {
        var names = new TreeSet<String>();
        if (operation.equals("export")) {
            names.addAll(EXPORT);
        } else {
            names.addAll(EDIT);
            if (operation.equals("import")) {
                names.addAll(IMPORT);
            }
        }

        return String.join("、", names);
    }

    public static final int SCRATCH_CHUNK_SIZE = 16;
    static final int MAX_SCRATCH_CHUNKS_PER_AXIS = Integer.MAX_VALUE / SCRATCH_CHUNK_SIZE;
    private static final String SCRATCH_CHUNKS_ERROR = "Expected chunks as [x,z] with two positive integers, "
            + "each at most " + MAX_SCRATCH_CHUNKS_PER_AXIS;

    public record ScratchPreset(String name, int chunks) {
    }

    public static final List<ScratchPreset> SCRATCH_PRESETS = List.of(
            new ScratchPreset("small", 1), new ScratchPreset("medium", 1), new ScratchPreset("large", 2),
            new ScratchPreset("huge", 4), new ScratchPreset("128", 8), new ScratchPreset("256", 16),
            new ScratchPreset("512", 32), new ScratchPreset("1024", 64));

    public record ScratchFootprint(int x, int z) {
    }

    public static ScratchFootprint scratchFootprint(JsonObject args) {
        if (args.has("size")) {
            throw new IllegalArgumentException("Use chunks or preset instead of size");
        }
        if (args.has("chunks") == args.has("preset")) {
            throw new IllegalArgumentException("Choose exactly one of chunks or preset");
        }
        if (args.has("preset")) {
            String name = Values.text(args, "preset", "");
            for (var preset : SCRATCH_PRESETS) {
                if (preset.name().equals(name)) {
                    return new ScratchFootprint(preset.chunks(), preset.chunks());
                }
            }
            throw new IllegalArgumentException("Unknown scratch preset, check limits");
        }
        if (!(args.get("chunks") instanceof JsonArray chunks) || chunks.size() != 2) {
            throw new IllegalArgumentException(SCRATCH_CHUNKS_ERROR);
        }
        return new ScratchFootprint(scratchChunkCount(chunks.get(0)), scratchChunkCount(chunks.get(1)));
    }

    private static int scratchChunkCount(JsonElement value) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int count = value.getAsBigDecimal().intValueExact();
                if (count > 0 && count <= MAX_SCRATCH_CHUNKS_PER_AXIS) {
                    return count;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Report the same field error for fractional and oversized counts.
            }
        }
        throw new IllegalArgumentException(SCRATCH_CHUNKS_ERROR);
    }

    static final int NBT_PAGE_LIMIT = 128;
    static final int NBT_PATH_LENGTH = 24;
    static final int NBT_PATH_COMPONENT_LENGTH = 256;
    private static final Set<String> PART = Set.of("shape", "block", "palette", "seed", "waxed", "only", "nbt");

    static void check(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        switch (tool) {
            case "entity" -> {
                if (MarkerArea.requested(args)) {
                    MarkerArea.validateRequest(args);
                    return;
                }
                switch (op) {
                    case "history" -> fields("entity.history", args, "op");
                    case "undo" -> {
                        fields("entity.undo", args, "op", "action");
                        Values.id(args, "action");
                    }
                    case "create" -> {
                        fields("entity.create", args, "op", "at", "config");
                        if (!args.has("at") || !(args.get("config") instanceof JsonObject)) {
                            throw new IllegalArgumentException("entity.create needs at and config.");
                        }
                    }
                    case "list", "move", "copy", "edit", "delete", "group", "ungroup" -> {
                        if (!args.has("from") || !args.has("to")) {
                            throw new IllegalArgumentException("Specify from/to for entity selection.");
                        }
                        Values.box(args);
                        switch (op) {
                            case "copy", "move" -> fields("entity." + op, args, "op", "from", "to", "ids", "type",
                                    "selection", "offset", "destination", "rotate", "mirror", "yaw", "pitch",
                                    "yawOffset", "pitchOffset");
                            case "edit" -> {
                                fields("entity.edit", args, "op", "from", "to", "ids", "type", "selection", "config");
                                if (!(args.get("config") instanceof JsonObject cfg) || cfg.size() == 0) {
                                    throw new IllegalArgumentException("Provide display properties in config.");
                                }
                            }
                            case "group", "ungroup" -> {
                                fields("entity." + op, args, "op", "from", "to", "ids", "type", "selection", "root");
                                Values.id(args, "root");
                            }
                            default -> fields("entity." + op, args, "op", "from", "to", "ids", "type", "selection");
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown entity operation. See help=entity.");
                }
            }
            case "axiom_query" -> {
                var operation = AxiomTool.check(args, false);
                if (SharedAnnotation.requested(args)) {
                    fields("axiom_query.annotation", args, "op", "config");
                    return;
                }
                boolean from = args.has("from");
                boolean to = args.has("to");
                if (from != to) {
                    throw new IllegalArgumentException("Provide both axiom_query from and to, or neither.");
                }
                if (!from && !operation.metadataOnly(args)) {
                    throw new IllegalArgumentException("This axiom_query operation requires from and to.");
                }
                if (!Set.of("design", "world").contains(Values.text(args, "source", "design"))) {
                    invalid("axiom_query." + op, "source");
                }
                if (args.has("analysisVersion")) {
                    if (operation != AxiomTool.ANALYZE) {
                        invalid("axiom_query." + op, "analysisVersion");
                    }
                    Values.required(args, "analysisVersion");
                }
                if (args.has("blockOffset")) {
                    if (operation != AxiomTool.ANALYZE) {
                        invalid("axiom_query." + op, "blockOffset");
                    }
                    Values.integer(args, "blockOffset", 0, 0, Integer.MAX_VALUE);
                }
                for (var field : List.of("sampleOffset", "stateOffset", "biomeOffset")) {
                    if (args.has(field)) {
                        if (operation.kind != AxiomTool.Kind.SELECT && operation != AxiomTool.ANALYZE) {
                            invalid("axiom_query." + op, field);
                        }
                        Values.integer(args, field, 0, 0, Integer.MAX_VALUE);
                    }
                }
            }

            case "axiom_edit" -> {
                var operation = AxiomTool.check(args, true);
                if (operation == AxiomTool.SHAPE && args.has("config")) {
                    var config = args.getAsJsonObject("config");
                    only(config, "config.only");
                    Values.flag(config, "centerEvenDiameters", true);
                }
            }
            case "survey" -> {
                String mode = Values.text(args, "mode", "summary");
                if ("section".equals(mode)) {
                    throw new IllegalArgumentException(
                            "Use atelier_section with from, to, source and offset at the top level. Remove mode and options.");
                }

                if (args.has("block") && !"match".equals(mode)) {
                    throw new IllegalArgumentException("Use survey.block only with match.");
                }
                if ("distance".equals(mode)) {
                    fields("survey.distance", args, "mode", "from", "to", "options");
                }
            }

            case "capture" -> {
                if (args.has("camera")) {
                    fields("capture.camera", args, "camera", "region", "cameraSource", "options");
                }
                if (args.has("region")) {
                    Values.integer(args, "region", 0, 1, Integer.MAX_VALUE);
                }

                if (!args.has("camera") && !args.has("save") && (args.has("region") || args.has("cameraSource"))) {
                    throw new IllegalArgumentException("Use region and cameraSource only with camera or save.");
                }
                if (args.has("action") && (args.has("from") || args.has("to"))) {
                    throw new IllegalArgumentException("Specify capture.action or capture.from/to separately.");
                }
            }

            case "structure" -> structure(args, op);

            case "team" -> {
                if ("update".equals(op)) {
                    fields("team.update", args, "op", "at", "radius", "from", "to");
                    updateArea(args);
                } else {
                    for (var key : args.keySet()) {
                        switch (key) {
                            case "at", "radius", "from", "to" -> invalid("team." + op, key);
                        }
                    }
                }
            }

            case "task" -> {
                switch (op) {
                    case "get" -> {
                        fields("task.get", args, "op", "offset", "limit");
                        Values.integer(args, "offset", 0, 0, 128);
                        Values.integer(args, "limit", 32, 1, 128);
                    }

                    case "set" -> fields("task.set", args, "op", "steps");
                    default -> throw new IllegalArgumentException("Choose task.get or task.set.");
                }
            }

            case "action" -> {
                var allowed = switch (op) {
                    case "claim" -> Set.of("regions");
                    case "status", "wait", "details", "parameters", "stop" -> Set.of("action");
                    case "repair" -> Set.of("ticket", "positions");
                    case "repair_accept", "repair_replan" -> Set.of("ticket", "positions", "reason");
                    case "repair_end" -> Set.of("ticket", "reason");
                    case "repair_page", "resume" -> Set.of("ticket");
                    case "change_page" -> {
                        Values.id(args, "ticket");
                        yield Set.of("ticket");
                    }
                    case "list", "finish", "present" -> Set.<String>of();
                    case "start", "undo", "redo", "replace_remaining" -> throw new IllegalArgumentException(
                            "Only the player can change live work. Submit the complete design with action present.");
                    default -> throw new IllegalArgumentException("Choose an action op from the current tool list.");
                };

                for (var key : args.keySet()) {
                    if (!Set.of("worker", "op", "options").contains(key) && !allowed.contains(key)) {
                        invalid("action." + op, key);
                    }
                }
                if (args.has("positions")) {
                    if (!(args.get("positions") instanceof JsonArray positions) || positions.isEmpty()) {
                        throw new IllegalArgumentException("Specify a nonempty array of repair positions.");
                    }
                    positions.forEach(pos -> Values.point(pos, "positions"));
                } else if (op.equals("repair_accept") || op.equals("repair_replan")) {
                    throw new IllegalArgumentException("Specify positions from the verified differences.");
                }
            }

            case "nbt" -> {
                switch (op) {
                    case "inspect" -> {
                        fields("nbt.inspect", args, "op", "block");
                        Values.required(args, "block");
                    }
                    case "read", "diff" -> nbtRead(args, op);
                    case "simulate" -> {
                        fields("nbt.simulate", args, "op", "at", "block", "nbt", "ticks", "source");
                        if (args.has("at") == args.has("block") || args.has("block") && args.has("source")) {
                            throw new IllegalArgumentException("Choose one of at or block; source only applies to at.");
                        }
                        nbtObject(args, "nbt");
                    }

                    case "patch" -> {
                        fields("nbt.patch", args, "op", "at", "nbt", "options");
                        nbtObject(args, "nbt");
                    }
                    default -> throw new IllegalArgumentException("Unknown NBT operation");
                }
            }
            case "scratch" -> {
                switch (op) {
                    case "limits" -> fields("scratch.limits", args, "op");
                    case "ponder" -> ponder(args);
                    case "allocate" -> {
                        fields("scratch.allocate", args, "op", "chunks", "preset", "request");
                        scratchFootprint(args);
                        if (args.has("request")) {
                            Values.id(args, "request");
                        }
                    }

                    case "read" -> {
                        if (args.has("request")) {
                            fields("scratch.read", args, "op", "request");
                            Values.id(args, "request");
                            break;
                        }
                        fields("scratch.read", args, "op", "lease", "from", "to", "at", "source",
                                "offset", "updateOffset", "entityOffset");
                        Values.required(args, "lease");
                        if (args.has("from") != args.has("to")) {
                            throw new IllegalArgumentException("Provide both scratch.read from and to, or neither.");
                        }
                        if (args.has("from")) {
                            Values.point(args, "from");
                            Values.point(args, "to");
                        }
                        if (args.has("at")) {
                            Values.point(args, "at");
                        }
                        if (!Set.of("design", "result").contains(Values.text(args, "source", "result"))) {
                            invalid("scratch.read", "source");
                        }
                    }
                    case "write" -> {
                        fields("scratch.write", args, "op", "lease", "parts");
                        ToolCatalog.checkBuildParts(args);
                    }

                    case "import", "export" -> {
                        boolean importing = op.equals("import");
                        fields("scratch." + op, args, "op", "lease", "from", "to", "target", "source", "includeAir",
                                "contents", "refresh");
                        Values.point(args, "from");
                        if (args.has("to")) {
                            Values.point(args, "to");
                        }
                        Values.point(args, "target");
                        String source = Values.text(args, "source", "design");
                        if (!source.equals("design") && !source.equals(importing ? "world" : "result")) {
                            invalid("scratch." + op, "source=" + source);
                        }
                        Values.flag(args, "contents", false);
                        boolean includeAir = Values.flag(args, "includeAir", importing);
                        if (args.has("refresh")) {
                            if (!importing || !source.equals("world")) {
                                throw new IllegalArgumentException(
                                        "Use refresh only with scratch.import source=world.");
                            }
                            if (Values.flag(args, "refresh", false) && !includeAir) {
                                throw new IllegalArgumentException("Scratch refresh must include air.");
                            }
                        }
                    }

                    case "freeze", "resume", "stop", "reset", "renew", "release" -> {
                        fields("scratch." + op, args, "op", "lease");
                        Values.required(args, "lease");
                    }
                    case "run" -> {
                        fields("scratch.run", args, "op", "lease", "ticks", "async", "press", "presses",
                                "players", "entities");
                        if (args.has("presses")) {
                            for (var value : args.getAsJsonArray("presses")) {
                                fields("scratch.run.presses", value.getAsJsonObject(), "at", "tick", "face", "item");
                            }
                        }

                        if (args.has("entities")) {
                            for (var value : args.getAsJsonArray("entities")) {
                                var actor = value.getAsJsonObject();
                                fields("scratch.run.entities", actor, "at", "tick", "type", "item", "count");
                                if (actor.has("type") == actor.has("item") || actor.has("type") && actor.has("count")) {
                                    invalid("scratch.run.entities", "choose an entity type or an item with count");
                                }
                            }
                        }
                    }

                    default -> throw new IllegalArgumentException("Unknown scratch op");
                }
            }
            case "agent_reply" -> {
                Values.required(args, "request");
                if ("deny".equals(op)) {
                    fields("agent_reply.deny", args, "op", "request");
                } else if (!"allow".equals(op)) {
                    throw new IllegalArgumentException("Choose allow or deny");
                }
            }
        }
    }

    private static void structure(JsonObject args, String op) {
        String operation = "structure." + op;
        boolean shared = args.has("shared");
        switch (op) {
            case "list" -> {
                fields(operation, args, "op", "directory", "since", "offset", "catalog");
                BlueprintPath.check(Values.text(args, "directory", ""), true);
                Values.whole(args, "since", 0);
                Values.whole(args, "catalog", 0);
                if (Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE) > 0 && !args.has("catalog")) {
                    throw new IllegalArgumentException("Provide catalog with a nonzero structure.list offset.");
                }
            }
            case "inspect" -> {
                if (shared) {
                    fields(operation, args, "op", "shared", "revision", "image");
                    sharedPath(args);
                    if (args.has("revision")) {
                        blueprintRevision(args);
                    }
                    Values.flag(args, "image", false);
                } else {
                    fields(operation, args, "op", "name", "format");
                    Values.required(args, "name");
                }
            }
            case "upload" -> {
                fields(operation, args, "op", "shared", "revision", "name", "options");
                sharedPath(args);
                if (args.has("revision")) {
                    blueprintRevision(args);
                }
                blueprintFilename(args);
            }
            case "download" -> {
                fields(operation, args, "op", "shared", "revision", "name");
                sharedPath(args);
                blueprintRevision(args);
                blueprintFilename(args);
            }
            case "import" -> {
                if (shared) {
                    fields(operation, args, "op", "shared", "revision", "at", "options");
                    sharedPath(args);
                    blueprintRevision(args);
                    Values.point(args, "at");
                } else {
                    fields(operation, args, "op", "name", "format", "at", "options");
                    Values.required(args, "name");
                }
            }
            case "export" -> {
                fields(operation, args, "op", "name", "format", "from", "to", "options");
                Values.required(args, "name");
            }
            default ->
                throw new IllegalArgumentException("Use structure.list, inspect, upload, download, import or export.");
        }
    }

    private static void sharedPath(JsonObject args) {
        BlueprintPath.check(Values.text(args, "shared", ""), false);
    }

    private static void blueprintRevision(JsonObject args) {
        if (Values.whole(args, "revision", 0) == 0) {
            throw new IllegalArgumentException("Expected a positive integer for revision.");
        }
    }

    private static void blueprintFilename(JsonObject args) {
        String name = Values.required(args, "name");
        int dot = name.lastIndexOf('.');
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || dot >= 0 && (dot == 0 || dot != name.length() - 3 || !name.regionMatches(true, dot, ".bp", 0, 3))) {
            throw new IllegalArgumentException("Expected a bare local blueprint name, with an optional .bp extension.");
        }
    }

    /** Decode the same inclusive update bounds for the confirmation and the live work. */
    public static BlockBox updateArea(JsonObject args) {
        boolean centered = args.has("at");
        boolean from = args.has("from");
        boolean to = args.has("to");
        boolean expanded = args.has("radius");
        if (centered ? from || to : !from || !to || expanded) {
            throw new IllegalArgumentException("Choose exactly one of at, at with radius, or from and to.");
        }

        if (!centered) {
            return BlockBox.of(Values.point(args, "from"), Values.point(args, "to"));
        }

        var center = Values.point(args, "at");
        int radius = Values.integer(args, "radius", 0, 0, Integer.MAX_VALUE);
        if (radius == 0) {
            return BlockBox.of(center, center);
        }

        try {
            var min = new BlockPos(Math.subtractExact(center.getX(), radius), Math.subtractExact(center.getY(), radius),
                    Math.subtractExact(center.getZ(), radius));
            var max = new BlockPos(Math.addExact(center.getX(), radius), Math.addExact(center.getY(), radius),
                    Math.addExact(center.getZ(), radius));
            return BlockBox.of(min, max);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("radius extends beyond the integer coordinate range.");
        }
    }

    static void options(String tool, JsonObject args, JsonObject opts) {
        String op = Values.text(args, "op", "");
        var mode = Values.text(args, "mode", "summary");
        if (tool.equals("survey") && opts.has("area") && !mode.equals("walk") && (args.has("from") || args.has("to"))) {
            throw new IllegalArgumentException("Choose survey.from/to or options.area.");
        }

        boolean edit = switch (tool) {
            case "axiom_edit", "build", "shape", "stamp", "terrain" -> true;
            case "structure" -> "import".equals(op);
            case "nbt" -> "patch".equals(op);
            default -> false;
        };
        Set<String> allowed = switch (tool) {
            case "axiom_edit" -> Set.of();
            case "build" -> Set.of("only");
            case "shape" -> Set.of("only", "centerEvenDiameters", "ringH", "ringV", "thickness", "capHeight",
                    "coneRounding", "exponent");
            case "structure" -> switch (op) {
                case "export" -> EXPORT;
                case "import" -> IMPORT;
                case "upload" -> Set.of("contents");
                default -> Set.of();
            };
            case "terrain" -> switch (op) {
                case "noise" -> Set.of("surface", "amplitude", "frequency", "seed");
                case "slope" -> Set.of("surface", "start", "end");
                default -> Set.of("surface");
            };

            case "stamp" -> Set.of("air", "count", "step", "path", "orient", "rotations", "ground");
            case "survey" -> switch (mode) {
                case "distance" -> Set.of();
                case "connectivity" -> Set.of("area", "source", "start", "end", "detail");
                case "corridor" -> Set.of("area", "source", "requiredHeight", "detail", "offset");
                case "terrain" -> Set.of("area", "source", "referenceY", "detail", "offset");
                case "map" -> Set.of("area", "source", "image", "interval", "detail", "offset");
                case "heightmap", "walk", "cavities" -> Set.of("area", "source", "detail");
                default -> Set.of("area", "source");
            };

            case "capture" -> args.has("camera")
                    ? Set.of("source")
                    : Set.of("source", "regions", "focus", "quality", "eye", "target", "rotation", "orthoWidth",
                            "width", "height", "anchors", "fov");
            case "action" -> switch (op) {
                case "list", "details" -> Set.of("offset", "limit");
                case "repair_page" -> Set.of("offset", "nbtCursor");
                case "change_page" -> Set.of("offset");
                default -> Set.of();
            };

            default -> Set.of();
        };
        for (var key : opts.keySet()) {
            if (!allowed.contains(key) && !(edit && EDIT.contains(key))) {
                invalid(tool + (op.isEmpty() ? "" : "." + op), "options." + key);
            }
        }
        if (tool.equals("survey") && opts.has("offset")) {
            if (!mode.equals("map") && !Values.flag(opts, "detail", false)) {
                throw new IllegalArgumentException("Use survey options.offset with a flat map or with detail=true.");
            }
            Values.whole(opts, "offset", 0);
        }
        if (edit) {
            Values.integer(opts, "pace", 1, 1, 2048);
            Values.integer(opts, "interval", 0, 0, 200);
        }
        if (tool.equals("build") || tool.equals("shape")) {
            only(opts, "options.only");
        }
        if (tool.equals("shape")) {
            Values.flag(opts, "centerEvenDiameters", true);
        }
        if (tool.equals("structure") && args.has("shared")) {
            if (op.equals("upload") || op.equals("import")) {
                Values.flag(opts, "contents", false);
            }
            if (op.equals("import")) {
                Values.flag(opts, "air", false);
            }
        }
        if (tool.equals("action") && (op.equals("change_page") || op.equals("repair_page"))) {
            Values.integer(opts, "offset", 0, 0, Integer.MAX_VALUE);
            if (opts.has("nbtCursor")) {
                Values.required(opts, "nbtCursor");
            }
        }
    }

    static void part(JsonObject part, int index) {
        String shape = Values.text(part, "shape", part.has("width") ? "line" : "box");
        var allowed = switch (shape) {
            case "box" -> Set.of("from", "to", "shell");
            case "line" -> Set.of("from", "to", "width", "height");
            case "bezier" -> Set.of("points", "width", "height");
            case "revolve" -> Set.of("center", "points", "axisDirection", "tolerance", "shell");
            case "dome", "ellipsoid" -> Set.of("center", "radii", "shell");
            case "sweep" -> Set.of("points", "section", "bezier");
            case "brush" -> Set.of("brush", "points", "center", "radius", "height");
            default -> throw new IllegalArgumentException("Unsupported parts[" + index + "].shape " + shape);
        };

        for (var key : part.keySet()) {
            if (!allowed.contains(key) && !PART.contains(key)) {
                invalid("parts[" + index + "]", key);
            }
        }
        only(part, "parts[" + index + "].only");
        if (part.has("nbt")) {
            nbtObject(part, "parts[" + index + "].nbt");
        }
    }

    private static void nbtRead(JsonObject args, String op) {
        if (op.equals("read")) {
            fields("nbt.read", args, "op", "at", "source", "path", "offset", "limit", "snapshot");
        } else {
            fields("nbt.diff", args, "op", "at", "other", "source", "path", "offset", "limit", "snapshot");
            Values.point(args, "other");
        }
        Values.point(args, "at");
        if (args.has("path")) {
            var path = args.get("path");
            if (!path.isJsonArray() || path.getAsJsonArray().size() > NBT_PATH_LENGTH) {
                throw new IllegalArgumentException("Expected an NBT path of at most " + NBT_PATH_LENGTH + " strings");
            }
            for (var item : path.getAsJsonArray()) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()
                        || item.getAsString().isEmpty() || item.getAsString().length() > NBT_PATH_COMPONENT_LENGTH) {
                    throw new IllegalArgumentException("Use literal nonempty strings in NBT paths");
                }
            }
        }
        Values.integer(args, "limit", NBT_PAGE_LIMIT, 1, NBT_PAGE_LIMIT);
        int offset = Values.integer(args, "offset", 0, 0, Integer.MAX_VALUE);
        if (args.has("snapshot")) {
            Values.required(args, "snapshot");
        } else if (offset > 0) {
            throw new IllegalArgumentException("Continue with both nextOffset and snapshot from the last page");
        }
    }

    private static void nbtObject(JsonObject args, String field) {
        if (!(args.get("nbt") instanceof JsonObject)) {
            throw new IllegalArgumentException("Expected a patch object for " + field);
        }
    }

    private static void ponder(JsonObject args) {
        String action = Values.text(args, "action", "");
        String operation = "scratch.ponder." + action;
        switch (action) {
            case "list" -> fields(operation, args, "op", "action", "item");
            case "inspect" -> fields(operation, args, "op", "action", "item", "scene");
            case "load" -> fields(operation, args, "op", "action", "item", "scene", "step", "lease");
            case "jump" -> fields(operation, args, "op", "action", "lease", "step");
            case "next", "previous", "reset" -> fields(operation, args, "op", "action", "lease");
            default -> throw new IllegalArgumentException("Unknown Ponder action");
        }
        boolean query = PonderData.query(args);
        if (!query) {
            Values.id(args, "lease");
        }
        if (query || action.equals("load")) {
            PonderData.item(args);
        }
        if (args.has("scene")) {
            Values.integer(args, "scene", 1, 1, Integer.MAX_VALUE);
        }
        if (args.has("step") || action.equals("jump")) {
            Values.integer(args, "step", 0, 1, PonderData.MAX_STEPS);
        }
    }

    private static void only(JsonObject args, String field) {
        var value = args.get("only");
        if (value == null) {
            return;
        }
        if (value.isJsonArray()) {
            var matches = value.getAsJsonArray();
            if (matches.isEmpty() || matches.size() > Values.MAX_ONLY_MATCHES) {
                throw new IllegalArgumentException(field + " needs 1–" + Values.MAX_ONLY_MATCHES + " matches");
            }
            matches.forEach(match -> Values.onlyMatch(match, field));
        } else {
            Values.onlyMatch(value, field);
        }
    }

    private static void fields(String operation, JsonObject args, String... fields) {
        var accepted = Set.of(fields);
        for (var key : args.keySet()) {
            if (!key.equals("worker") && !accepted.contains(key)) {
                invalid(operation, key);
            }
        }
    }

    private static void invalid(String operation, String key) {
        throw new IllegalArgumentException("Remove " + key + " from " + operation + " or check the operation's help.");
    }
}
