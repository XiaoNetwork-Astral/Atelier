package me.bluefunny.atelier.protocol;

import java.util.Set;
import java.util.TreeSet;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.axiom.AxiomTool;

/** Validate model arguments before flattening options or adding trusted runtime fields. */
final class ToolArguments {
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

    private static final Set<String> PART = Set.of("shape", "block", "palette", "seed", "waxed", "only", "nbt");

    static void check(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        switch (tool) {
            case "axiom_query", "axiom_edit" ->
                AxiomTool.check(args, tool.equals("axiom_edit"));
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

            case "structure" -> {
                if ("import".equals(op)) {
                    fields("structure.import", args, "op", "name", "format", "at", "options");
                }
                if ("export".equals(op)) {
                    fields("structure.export", args, "op", "name", "format", "from", "to", "options");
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
            }

            case "nbt" -> {
                switch (op) {
                    case "inspect" -> fields("nbt.inspect", args, "op", "block");
                    case "read" -> fields("nbt.read", args, "op", "at", "source");
                    case "diff" -> fields("nbt.diff", args, "op", "at", "other", "source");
                    case "simulate" -> {
                        fields("nbt.simulate", args, "op", "at", "block", "nbt", "ticks", "source");
                        if (args.has("at") == args.has("block") || args.has("block") && args.has("source")) {
                            invalid("nbt.simulate", "choose one of at or block");
                        }
                    }

                    case "patch" -> fields("nbt.patch", args, "op", "at", "nbt", "options");
                    default -> throw new IllegalArgumentException("Unknown NBT operation");
                }
            }
            case "scratch" -> {
                switch (op) {
                    case "limits" -> fields("scratch.limits", args, "op");
                    case "allocate" -> {
                        fields("scratch.allocate", args, "op", "size", "preset");
                        if (args.has("size") == args.has("preset")) {
                            invalid("scratch.allocate", "choose exactly one of preset or size");
                        }
                    }

                    case "read" -> {
                        fields("scratch.read", args, "op", "lease", "from", "to", "at", "source",
                                "offset", "updateOffset", "entityOffset");
                        if (!Set.of("design", "result").contains(Values.text(args, "source", "result"))) {
                            invalid("scratch.read", "source");
                        }

                        if (args.has("to") && !args.has("from")) {
                            invalid("scratch.read", "to without from");
                        }
                    }
                    case "write" -> {
                        fields("scratch.write", args, "op", "lease", "parts");
                        ToolCatalog.checkBuildParts(args);
                    }

                    case "import", "export" -> {
                        fields("scratch." + op, args, "op", "lease", "from", "to", "target", "source", "includeAir",
                                "contents");
                        if (op.equals("import") && args.has("includeAir")) {
                            invalid("scratch.import", "includeAir");
                        }

                        String source = Values.text(args, "source", "design");
                        if (!source.equals("design") && !source.equals(op.equals("import") ? "world" : "result")) {
                            invalid("scratch." + op, "source=" + source);
                        }
                    }

                    case "reset", "release" -> fields("scratch." + op, args, "op", "lease");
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
            case "structure" ->
                op.equals("export") ? EXPORT : IMPORT;
            case "terrain" -> switch (op) {
                case "noise" -> Set.of("surface", "amplitude", "frequency", "seed");
                case "slope" -> Set.of("surface", "start", "end");
                default -> Set.of("surface");
            };

            case "stamp" -> Set.of("air", "count", "step", "path", "orient", "rotations", "ground");
            case "survey" -> switch (mode) {
                case "distance" -> Set.of();
                case "connectivity" -> Set.of("area", "source", "start", "end", "detail");
                case "corridor" -> Set.of("area", "source", "requiredHeight", "detail");
                case "terrain" -> Set.of("area", "source", "referenceY", "detail");
                case "map" -> Set.of("area", "source", "image", "interval", "detail");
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
                case "repair_accept", "repair_replan" -> Set.of("offset");
                default -> Set.of();
            };

            default -> Set.of();
        };
        for (var key : opts.keySet()) {
            if (!allowed.contains(key) && !(edit && EDIT.contains(key))) {
                invalid(tool + (op.isEmpty() ? "" : "." + op), "options." + key);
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
