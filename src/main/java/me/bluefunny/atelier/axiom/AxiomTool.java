package me.bluefunny.atelier.axiom;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.SharedAnnotation;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.AtelierPermission;
import me.bluefunny.atelier.server.AtelierPermission.Decision;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One authoritative mapping for discovery, input validation and server-side permissions. */
public enum AxiomTool {
    // @formatter:off
    MAGIC_SELECT(Kind.SELECT, AxiomPermission.TOOL_MAGICSELECT, "连通选取",
            "at compare:block/state/material/collision/solid range limit surface up down horizontal corners"),
    BOX_SELECT(Kind.SELECT, AxiomPermission.TOOL_BOXSELECT, "长方体选取",
            "box:{from,to} fit"),
    FREEHAND_SELECT(Kind.SELECT, AxiomPermission.TOOL_FREEHANDSELECT, "笔刷选取",
            "stroke"),
    LASSO_SELECT(Kind.SELECT, AxiomPermission.TOOL_LASSOSELECT, "多边形套索",
            "points axis:x/y/z mode:visible/through direction depth"),

    RULER(Kind.QUERY, AxiomPermission.TOOL_RULER, "长度面积与角度",
            "points closed mode:line/compass direction offset"),
    ANNOTATION(Kind.QUERY, AxiomPermission.TOOL_ANNOTATION, "标注",
            "mode:draw/freehand/lines/box/text/image/get/edit/erase/clear/list/move/rotate points text color "
                    + "width scale billboard direction shadow opacity url id duration scope:shared revision offset axis angle center"),

    PAINTER(Kind.EDITOR, AxiomPermission.TOOL_PAINTER, "表面及渐变绘制",
            "stroke paint mode:solid/random/gradient/clipboard source:{from,to} sourceMatch probabilities "
                    + "softEdge minimumRadius mergeStrokes gradientInterpolation copyProperties typeReplace"),
    NOISE_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_NOISEPAINTER, "噪声绘制",
            "stroke paint sourceMatch noiseMode:quantity/threshold/white coverage noiseType scale octaves gain lacunarity threeDimensional jitter weights thresholds probabilities metaballRange copyProperties typeReplace"),
    BIOME_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_BIOMEPAINTER, "生物群系",
            "stroke biome fillVertically"),
    GRADIENT_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_GRADIENTPAINTER, "定向渐变",
            "stroke paint sourceMatch gradientWeights start end gradientShape:linear/radial/cylinder clampToEdge "
                    + "gradientInterpolation copyProperties typeReplace"),
    SCRIPT_BRUSH(Kind.EDITOR, AxiomPermission.TOOL_SCRIPTBRUSH, "脚本笔刷",
            "stroke script variables parameters seed block sourceMatch mode:brush/command at"),
    FREEHAND_DRAW(Kind.EDITOR, AxiomPermission.TOOL_FREEHANDDRAW, "自由绘制",
            "stroke block"),
    SCULPT_DRAW(Kind.EDITOR, AxiomPermission.TOOL_SCULPTDRAW, "推拉雕刻",
            "stroke invert strength maskY denoise sourceMatch"),
    ROCK(Kind.EDITOR, AxiomPermission.TOOL_ROCK, "岩石",
            "stroke block seed noisiness noiseRadius smoothingStddev solidBlockInfluence replaceSolidBlocks extendToGround"),
    WELD(Kind.EDITOR, AxiomPermission.TOOL_WELD, "焊接",
            "stroke block sourceMatch smoothStrength smoothThreshold replaceSolidBlocks"),
    MELT(Kind.EDITOR, AxiomPermission.TOOL_MELT, "融蚀",
            "stroke sourceMatch smoothStrength smoothThreshold"),
    STAMP(Kind.EDITOR, AxiomPermission.TOOL_STAMP, "沿笔迹盖章",
            "stroke source:{from,to} sourceSelector blueprints weights offset gravity extendToGround seed baseChance minSpacingPercentage randomYaw randomXZFlip direction placeMode maskMode match air"),
    TEXT(Kind.EDITOR, AxiomPermission.TOOL_TEXT, "文字",
            "at block text size direction useFullBlocks"),
    SHAPE(Kind.EDITOR, AxiomPermission.TOOL_SHAPE, "三维造型",
            "center type size block hollow yaw pitch roll pivotFromBase cutoff extendToGround centerEvenDiameters metaballRange ringH ringV thickness capHeight coneRounding exponent sides turns only"),
    PATH(Kind.EDITOR, AxiomPermission.TOOL_PATH, "路径",
            "points block radius endRadius radiusEasing section:sphere/ribbon/stairs/slabs/template thickness roll source:{from,to} sourceSelector spacing air rasterization:dda/bresenham pointRadii pointBlocks curveType:linear/spline/catenary/bezier looped extendToGround catenarySlack catenaryInverted keepExisting"),
    MODELLING(Kind.EDITOR, AxiomPermission.TOOL_MODELLING, "截面建模",
            "sections:[[point,...],...] block mode gridColor activeRow hollow thickness"),
    FLOODFILL(Kind.EDITOR, AxiomPermission.TOOL_FLOODFILL, "连通填充",
            "at block limit compare up down horizontal corners"),
    FLUID_BALL(Kind.EDITOR, AxiomPermission.TOOL_FLUIDBALL, "流体球",
            "stroke block amount quality flowLength fillEdges infiniteSources requireSupportToFlow removeFluidsWithoutSource"),
    ELEVATION(Kind.EDITOR, AxiomPermission.TOOL_ELEVATION, "地形抬升",
            "stroke height targetY amount duration rate smoothing mode applyMode falloffType heightmap verticalSearch sourceMatch raiseLowerMode"),
    SLOPE(Kind.EDITOR, AxiomPermission.TOOL_SLOPE, "坡道",
            "stroke height start end smoothing shape raiseLowerMode falloffType verticalSearch sourceMatch"),
    SMOOTH(Kind.EDITOR, AxiomPermission.TOOL_SMOOTH, "平滑",
            "stroke sourceMatch smoothStrength blockRatio meltStableGrowMode fixEdges"),
    DISTORT(Kind.EDITOR, AxiomPermission.TOOL_DISTORT, "扰动",
            "stroke seed sourceMatch distance scale iterations smoothEdges"),
    ROUGHEN(Kind.EDITOR, AxiomPermission.TOOL_ROUGHEN, "粗糙化",
            "stroke minFaces ratio seed addBlocks removeBlocks sourceMatch"),
    BLEND(Kind.EDITOR, AxiomPermission.TOOL_BLEND, "混合",
            "stroke mode distance scale spreadPower falloff surface seed sourceMatch"),
    SHATTER(Kind.EDITOR, AxiomPermission.TOOL_SHATTER, "破碎",
            "stroke block sourceMatch scale width seed axis"),
    EXTRUDE(Kind.EDITOR, AxiomPermission.TOOL_EXTRUDE, "表面挤出",
            "at direction count compare limit shrink displace corners sourceMatch"),
    MODIFY(Kind.EDITOR, AxiomPermission.TOOL_MODIFY, "变换选取",
            "source:{from,to} at rotate mirror scale revolve axis air mode:translate/rotate/twist/revolve copies angle offset relative center translation"),

    BUILDER_MOVE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_MOVE, "移动",
            "source:{from,to} sourceSelector offset rotate mirror air keepExisting"),
    BUILDER_CLONE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_CLONE, "克隆",
            "source:{from,to} sourceSelector offset rotate mirror air keepExisting"),
    BUILDER_STACK(Kind.BUILDER, AxiomPermission.BUILDERTOOL_STACK, "堆叠",
            "source:{from,to} sourceSelector repeat offset count rotate mirror air"),
    BUILDER_SMEAR(Kind.BUILDER, AxiomPermission.BUILDERTOOL_SMEAR, "拖抹",
            "source:{from,to} offset air"),
    BUILDER_EXTRUDE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_EXTRUDE, "拉伸",
            "at direction shrink keepExisting"),
    BUILDER_ERASE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_ERASE, "擦除",
            "source:{from,to} at limit"),
    BUILDER_MIRROR(Kind.BUILDER, AxiomPermission.BUILDERTOOL_SETUPSYMMETRY, "一次镜像复制（不设置持续对称）",
            "source:{from,to} sourceSelector axis center even air"),

    ANALYZE(Kind.QUERY, null, "统计选块",
            "blockEntitiesOnly"),

    MASK(Kind.SELECT, null, "条件筛选",
            "match box:{from,to}"),
    EXPAND(Kind.SELECT, null, "扩展收缩选取",
            "source:{from,to} amount axis members"),

    FILL(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "填充",
            "block mode:all/interior/shell/walls/top/bottom"),
    DRAIN(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "排空流体",
            ""),
    REPLACE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换",
            "match block"),
    REPLACE_COPY_PROPERTIES(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换保留属性",
            "match block"),
    TYPE_REPLACE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换同类",
            "match block"),
    FILL_NEAREST(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "邻近填充",
            "input:box/points sourceMatch"),
    GENERATE_COLOUR_FIELD(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "色域生成",
            "palette block axis"),
    SET_BIOME(Kind.OPERATION, AxiomPermission.TOOL_BIOMEPAINTER, "设置生物群系",
            "biome fillVertically sourceSelector"),
    AUTOSHADE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "自动明暗",
            "palette direction sourceMatch sunlight ambientOcclusion lightDirection lightPosition lightStrength globalLight paletteWeights dither seed"),
    DISTORT_SELECTION(Kind.SELECT, null, "扰动选取",
            "source:{from,to} seed distance scale members"),
    SIMULATE_GRAVITY(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "模拟重力",
            "sourceSelector sourceMatch"),
    HOLLOW(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "掏空",
            "mode:hollow/fillGaps/shell thickness block"),
    REBUILD(Kind.QUERY, null, "重建回放",
            "mode:play/cancel speed startDelay maxDelay airDelay sameBlockDelay differentBlockDelay randomExtraDelay horizontalDelayMultiplier verticalDelayMultiplier seed at"),

    SMOOTH_SNOW(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "积雪平滑",
            "input:box/points"),
    WATERLOG(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "含水",
            "water"),
    UPDATE_BLOCKS(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "更新方块形态",
            ""),

    SMOOTH_SELECTION(Kind.SELECT, null, "平滑选区",
            "source:{from,to} sigma threshold members"),
    MOVE_SELECTION(Kind.SELECT, null, "变换选区",
            "source:{from,to} center offset rotate axis mirror scale members"),
    MATERIAL_GRADIENT(Kind.QUERY, null, "查询渐变材料表",
            "start end steps palette"),
    TASK_SYMMETRY(Kind.QUERY, AxiomPermission.BUILDERTOOL_SETUPSYMMETRY, "会话局部对称",
            "mode:set/get/clear area:{from,to} center axes rotate"),
    FLOOD_CHECK(Kind.QUERY, AxiomPermission.TOOL_FLOODFILL, "只读连通查漏",
            "at block limit compare up down horizontal corners");
    // @formatter:on

    public static final int MAX_SELECTOR_STEPS = 15;

    public enum Kind {
        SELECT,
        QUERY,
        EDITOR,
        BUILDER,
        OPERATION
    }

    public final Kind kind;
    private final AxiomPermission permission;
    private final String label;
    private final String parameters;
    private final Set<String> accepted;

    AxiomTool(Kind kind, AxiomPermission permission, String label, String parameters) {
        this.kind = kind;
        this.permission = permission;
        this.label = label;
        this.parameters = parameters;
        this.accepted = new LinkedHashSet<>();
        for (String field : parameters.split(" ")) {
            switch (field) {
                case "stroke" -> accepted.addAll(List.of("points", "radius", "brush", "brushHeight"));
                case "paint" -> accepted.addAll(List.of("block", "palette", "seed", "surface"));
                case "" -> {
                }

                default -> accepted.add(field.split(":")[0]);
            }
        }
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean edit() {
        return kind != Kind.QUERY && kind != Kind.SELECT;
    }

    public static int metaballRange(JsonObject cfg) {
        int metaballRange = Values.integer(cfg, "metaballRange", 0, 0, 16);
        if (metaballRange == 1) {
            throw new IllegalArgumentException("metaballRange must be 0 or an integer from 2 to 16");
        }
        return metaballRange;
    }

    public boolean stateOnlyTransform(JsonObject args) {
        return groupedEdit(args) || this == AUTOSHADE || this == UPDATE_BLOCKS;
    }

    public boolean groupedEdit(JsonObject args) {
        return Values.flag(args, "taskSymmetry", false) || kind == Kind.BUILDER || switch (this) {
            case PATH, STAMP, MODIFY, EXTRUDE, FLUID_BALL, SIMULATE_GRAVITY, ELEVATION, SLOPE,
                    SCULPT_DRAW, ROCK, ROUGHEN, BLEND, SMOOTH, DISTORT, SMOOTH_SNOW, GENERATE_COLOUR_FIELD ->
                true;
            default -> false;
        };
    }

    public boolean selectionTransform() {
        return this == EXPAND || this == DISTORT_SELECTION || this == SMOOTH_SELECTION || this == MOVE_SELECTION;
    }

    public boolean transformsSelection(JsonObject cfg) {
        return selectionTransform() && !cfg.has("source");
    }

    public boolean metadataOnly(JsonObject args) {
        if (this == RULER || this == MATERIAL_GRADIENT || this == TASK_SYMMETRY) {
            return true;
        }
        if (this == REBUILD && args.has("config")) {
            return Values.text(args.getAsJsonObject("config"), "mode", "play").equals("cancel");
        }
        if (this != ANNOTATION || !args.has("config")) {
            return false;
        }
        var mode = Values.text(args.getAsJsonObject("config"), "mode", "");
        return SharedAnnotation.requested(args) || mode.equals("erase") || mode.equals("clear");
    }

    public static AxiomTool find(String id) {
        for (var tool : values()) {
            if (tool.id().equals(id)) {
                return tool;
            }
        }

        throw new IllegalArgumentException("Unknown Axiom tool " + id + ". List ids with atelier_axiom.");
    }

    private AxiomPermission nativeWritePermission() {
        return this == BUILDER_MIRROR ? AxiomPermission.BUILD_PLACE : AxiomPermission.BUILD_SECTION;
    }

    public EnumSet<AxiomPermission> nativePermissions() {
        var result = EnumSet.noneOf(AxiomPermission.class);
        if (permission != null) {
            result.add(permission);
        }
        if (edit()) {
            result.add(nativeWritePermission());
        }

        return result;
    }

    private String nativeDenial(ServerPlayer player, AxiomPermission permission) {
        return switch (WorkOrigin.axiomDecision(player, permission)) {
            case ALLOWED -> null;
            case DENIED -> "Axiom permission " + permission.name() + " is required for " + id();
            case UNAVAILABLE -> "Could not verify Axiom permission " + permission.name();
        };
    }

    private String denial(ServerPlayer player) {
        var read = WorldSurvey.readDenial(player);
        if (read != null) {
            return read;
        }
        if (permission != null) {
            var reason = nativeDenial(player, permission);
            if (reason != null) {
                return reason;
            }
        }
        if (edit() && !NativeBatch.canBuild(player)) {
            return switch (AtelierPermission.BUILD.decision(player)) {
                case ALLOWED -> {
                    var reason = nativeDenial(player, AxiomPermission.BUILD_SECTION);
                    yield reason != null ? reason : "Construction permissions changed. Read the workspace again.";
                }
                case DENIED -> "Atelier permission atelier.build is required";
                case UNAVAILABLE -> "Could not verify Atelier permission atelier.build";
            };
        }
        return this == BUILDER_MIRROR ? nativeDenial(player, nativeWritePermission()) : null;
    }

    public Decision decision(ServerPlayer player) {
        var result = edit() ? NativeBatch.buildDecision(player) : WorldSurvey.readDecision(player);
        if (result != Decision.DENIED && permission != null) {
            result = result.and(WorkOrigin.axiomDecision(player, permission));
        }
        return result != Decision.DENIED && this == BUILDER_MIRROR
                ? result.and(WorkOrigin.axiomDecision(player, nativeWritePermission()))
                : result;
    }

    public boolean allowed(ServerPlayer player) {
        return decision(player) == Decision.ALLOWED;
    }

    public void require(ServerPlayer player) {
        var reason = denial(player);
        if (reason != null) {
            throw new IllegalStateException(reason);
        }
    }

    /** Queries need the script capability, but must not inherit the brush's write permission. */
    public record Instruments(Set<AxiomTool> tools, boolean scriptRead) {
        public void require(ServerPlayer player) {
            tools.forEach(t -> t.require(player));
            if (scriptRead) {
                var reason = SCRIPT_BRUSH.nativeDenial(player, SCRIPT_BRUSH.permission);
                if (reason != null) {
                    throw new IllegalStateException(reason);
                }
            }
        }

        public boolean allowed(ServerPlayer player) {
            return tools.stream().allMatch(t -> t.allowed(player))
                    && (!scriptRead || WorkOrigin.axiomDecision(player, SCRIPT_BRUSH.permission) == Decision.ALLOWED);
        }
    }

    public static Instruments instruments(JsonObject args) {
        var tool = find(Values.required(args, "op"));
        var tools = EnumSet.of(tool);
        if (Values.flag(args, "taskSymmetry", false)) {
            tools.add(TASK_SYMMETRY);
        }
        var cfg = args.getAsJsonObject("config");
        boolean script = usesScript(cfg);
        if (args.has("selector")) {
            script |= collectSelector(tools, args.getAsJsonObject("selector"));
        }
        if (cfg != null && cfg.has("sourceSelector")) {
            script |= collectSelector(tools, cfg.getAsJsonObject("sourceSelector"));
        }
        if (script && tool.edit()) {
            // Persist the capability with the action for approval, later pages and undo.
            tools.add(SCRIPT_BRUSH);
        }
        return new Instruments(tools, script && !tool.edit());
    }

    private static boolean collectSelector(Set<AxiomTool> tools, JsonObject selector) {
        tools.add(find(Values.required(selector, "op")));
        boolean script = usesScript(selector.getAsJsonObject("config"));
        for (var step : steps(selector)) {
            tools.add(find(Values.required(step, "op")));
            script |= usesScript(step.getAsJsonObject("config"));
        }
        return script;
    }

    private static boolean usesScript(JsonObject cfg) {
        return cfg != null && (scripted(cfg.get("match"), 0) || scripted(cfg.get("sourceMatch"), 0));
    }

    // Inspect only condition trees. An offset or an array operator takes two JSON levels.
    private static boolean scripted(JsonElement node, int depth) {
        if (node == null || node.isJsonPrimitive() || node.isJsonNull()) {
            return false;
        }
        if (depth > 16) {
            throw new IllegalArgumentException("Block conditions allow at most 8 nested levels");
        }
        if (node.isJsonObject() && node.getAsJsonObject().has("lua")) {
            return true;
        }
        var children = node.isJsonArray() ? node.getAsJsonArray().asList() : node.getAsJsonObject().asMap().values();
        for (var child : children) {
            if (scripted(child, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    public static AxiomTool check(JsonObject args, boolean edit) {
        var tool = find(Values.required(args, "op"));
        if (tool.edit() != edit) {
            throw new IllegalArgumentException(
                    "Use atelier_axiom_" + (tool.edit() ? "edit" : "query") + " for " + tool.id());
        }

        for (var key : List.of("config", "selector")) {
            if (args.has(key) && !args.get(key).isJsonObject()) {
                throw new IllegalArgumentException("Expected an object for " + key);
            }
        }

        if (args.has("config")) {
            var config = args.getAsJsonObject("config");
            tool.validate(config);
            if (tool == ANNOTATION && SharedAnnotation.requested(args)) {
                SharedAnnotation.parse(args);
            }
            if (config.has("sourceSelector")) {
                if (!config.get("sourceSelector").isJsonObject() || tool != PATH && config.has("source")) {
                    throw new IllegalArgumentException("Provide one of source or sourceSelector, not both");
                }
                checkExpression(config.getAsJsonObject("sourceSelector"));
            }
        }
        if ((tool == TASK_SYMMETRY || tool == MATERIAL_GRADIENT)
                && (args.has("selector") || args.has("source") || args.has("from") || args.has("to"))) {
            throw new IllegalArgumentException("This local operation takes config only, not a world selection.");
        }
        if (args.has("selector")) {
            if (tool == ANNOTATION) {
                throw new IllegalArgumentException("Use explicit annotation points, not a selector.");
            }
            checkExpression(args.getAsJsonObject("selector"));
        }
        return tool;
    }

    private static void checkExpression(JsonObject selector) {
        checkSelector(selector, false);
        for (var extra : steps(selector)) {
            checkSelector(extra, true);
        }
    }

    public static List<JsonObject> steps(JsonObject selector) {
        if (!selector.has("steps")) {
            return List.of();
        }
        if (!selector.get("steps").isJsonArray() || selector.getAsJsonArray("steps").size() > MAX_SELECTOR_STEPS) {
            throw new IllegalArgumentException("selector.steps accepts up to " + MAX_SELECTOR_STEPS
                    + " additional selections");
        }

        return selector.getAsJsonArray("steps").asList().stream().map(raw -> {
            if (!raw.isJsonObject()) {
                throw new IllegalArgumentException("Expected selection object");
            }
            return raw.getAsJsonObject();
        }).toList();
    }

    private static void checkSelector(JsonObject selector, boolean step) {
        var select = find(Values.required(selector, "op"));
        if (select.kind != Kind.SELECT) {
            throw new IllegalArgumentException("selector.op must be a selection tool");
        }
        if (!selector.has("config") || !selector.get("config").isJsonObject()) {
            throw new IllegalArgumentException("Expected selector.config object");
        }

        select.validate(selector.getAsJsonObject("config"));
        Values.flag(selector, "invert", false);
        var cfg = selector.getAsJsonObject("config");
        String combine = step ? Values.required(selector, "combine") : null;
        if (select.transformsSelection(cfg)) {
            if (!"transform".equals(combine) || select == EXPAND && cfg.has("axis") || selector.has("invert")) {
                throw new IllegalArgumentException("Use combine=transform for an existing selection, or config.source");
            }
        } else if (step && !Set.of("add", "subtract", "intersect", "replace").contains(combine)) {
            throw new IllegalArgumentException("Use add, subtract, intersect or replace for independent selections");
        }

        for (String k : selector.keySet()) {
            if (!Set.of("op", "config", "invert", step ? "combine" : "steps").contains(k)) {
                throw new IllegalArgumentException("Unknown selector field " + k);
            }
        }
    }

    private void validate(JsonObject config) {
        for (String key : config.keySet()) {
            if (!accepted.contains(key)) {
                throw new IllegalArgumentException(id() + " does not accept config." + key + ". Allowed: " + accepted);
            }
        }

        if (this == RULER) {
            var mode = Values.text(config, "mode", "line");
            if (mode.equals("compass")
                    ? config.has("closed")
                    : !mode.equals("line") || config.has("direction") || config.has("offset")) {
                throw new IllegalArgumentException(
                        "Use line with optional closed, or compass with direction and optional offset.");
            }
        } else if (this == MODIFY) {
            validateTransform(config);
        } else if (this == PATH && (config.has("catenarySlack") || config.has("catenaryInverted"))
                && !Values.text(config, "curveType", "linear").equals("catenary")) {
            throw new IllegalArgumentException("catenarySlack and catenaryInverted require curveType=catenary");
        } else if (this == PATH && config.has("radiusEasing")
                && (Values.text(config, "section", "sphere").equals("template")
                        || Values.text(config, "rasterization", "dda").equals("bresenham"))) {
            throw new IllegalArgumentException("radiusEasing requires a DDA material section");
        } else if (this == ELEVATION) {
            var mode = Values.text(config, "mode", "relative");
            if (config.has("height") && mode.equals("level")) {
                throw new IllegalArgumentException("mode=level uses the first point's Y instead of height");
            }
            if (config.has("targetY") && (config.has("height") || config.has("mode") && !mode.equals("absolute"))) {
                throw new IllegalArgumentException("targetY is an absolute Y; omit height and use mode=absolute");
            }
            if (config.has("amount") && (!mode.equals("relative") || config.has("targetY") || config.has("height")
                    || config.has("rate") || config.has("duration"))) {
                throw new IllegalArgumentException("amount specifies a relative displacement on its own");
            }
        } else if (this == SCRIPT_BRUSH) {
            for (String key : List.of("variables", "parameters")) {
                if (config.has(key) && !config.get(key).isJsonObject()) {
                    throw new IllegalArgumentException("Expected an object for " + key);
                }
            }
        }
    }

    private static void validateTransform(JsonObject config) {
        boolean revolve = config.has("revolve");
        var mode = Values.text(config, "mode", revolve ? "revolve" : "translate");
        boolean compound = config.has("mode") || revolve || config.has("copies") || config.has("offset");
        boolean turns = Set.of("rotate", "twist", "revolve").contains(mode);
        if (config.has("mode") && !turns && !mode.equals("translate")) {
            throw new IllegalArgumentException("mode must be translate, rotate, twist or revolve");
        }
        if (config.has("angle") && revolve) {
            throw new IllegalArgumentException("Provide angle or revolve, not both");
        }
        if ((config.has("angle") || revolve || config.has("center")) && !turns) {
            throw new IllegalArgumentException("angle, revolve and center require mode=rotate, twist or revolve");
        }
        if (config.has("axis") && !config.has("rotate") && !turns) {
            throw new IllegalArgumentException("axis requires rotate or mode=rotate, twist or revolve");
        }
        if (config.has("relative") && !config.has("offset")) {
            throw new IllegalArgumentException("relative requires offset");
        }
        if (config.has("translation") && !compound) {
            throw new IllegalArgumentException("translation requires a compound transform; specify mode");
        }
        if (config.has("scale") && compound) {
            throw new IllegalArgumentException("Use scale separately from a compound transform");
        }
    }

    public static JsonObject catalog(ServerPlayer player, JsonObject args) {
        var answer = new JsonObject();
        var id = Values.text(args, "op", "");
        if (id.isBlank()) {
            for (var tool : values()) {
                String group = tool.kind.name().toLowerCase(Locale.ROOT);
                if (!answer.has(group)) {
                    answer.add(group, new JsonArray());
                }

                String status = switch (tool.decision(player)) {
                    case ALLOWED -> "";
                    case DENIED -> " [denied]";
                    case UNAVAILABLE -> " [unavailable]";
                };
                answer.getAsJsonArray(group).add(tool.id() + " " + tool.label + status);
            }
            answer.addProperty("usage",
                    "传 op 查单项。select/query 用 atelier_axiom_query，其余用 atelier_axiom_edit。范围 from/to 含两端。");
        } else {
            var tool = find(id);
            answer.addProperty("name", tool.label);
            answer.addProperty("call", "atelier_axiom_" + (tool.edit() ? "edit" : "query"));
            var decision = tool.decision(player);
            answer.addProperty("allowed", decision == Decision.ALLOWED);
            answer.addProperty("accessPending", decision == Decision.UNAVAILABLE);
            var reason = switch (decision) {
                case ALLOWED -> null;
                case DENIED -> tool.denial(player);
                case UNAVAILABLE -> "Could not verify permissions for " + tool.id();
            };
            if (reason != null) {
                answer.addProperty("reason", reason);
            }
            answer.addProperty("canRequestChunks", WorldSurvey.canRequestChunks(player));
            answer.addProperty("permissions", tool.nativePermissions().toString());
            answer.addProperty("config", tool.parameters);
            if (tool == MATERIAL_GRADIENT) {
                answer.addProperty("gradient", "start/end 为完整方块状态，steps=2–64 含两端。可传 1–64 个 palette 候选。"
                        + "按地图色在 Oklab 空间等距插值，返回含重复项的完整状态数组 palette。无需 from/to。");
            }
            if (tool == TASK_SYMMETRY) {
                answer.addProperty("scope", "主代理传 mode=set，area 为有限范围，center 为世界坐标，可取半格；"
                        + "axes 组合 xyz，rotate=true 加入四向 Y 旋转。先按 X、Y、Z 反射组合，再绕 Y 转。"
                        + "对本会话随后 atelier_axiom_edit 的方块差异生效，仍走设计审批，不修改玩家设置。"
                        + "mode=get 查询，mode=clear 清除。一次镜像和群系不再展开。");
            }
            if (tool == STAMP) {
                answer.addProperty("templates", "source 盒或异形 sourceSelector 在 blueprints 各框之前；可用 weights 同序赋权。"
                        + "offset 为世界轴增量。向上盖章可用 gravity 或 extendToGround，延地基优先。");
            }
            if (tool == BUILDER_STACK) {
                answer.addProperty("copies", "repeat 为三轴额外份数 [nx,ny,nz]；负值反向，按源尺寸排布。"
                        + "不要与线性 offset/count 同用。最多额外复制 256 份。");
            }
            if (tool == BUILDER_ERASE) {
                answer.addProperty("connected", "source 框与 at 连通擦除二选一。后者按同种方块的 26 邻接搜索，limit 至多 100000。");
            }
            if (tool.accepted.contains("sourceSelector") && tool != PATH) {
                answer.addProperty("sourceSelector", "sourceSelector 可传上一项返回的异形选区，不能与 source 同用。"
                        + "输入、计算框和输出 selector 分别判断；读取边界外的邻格须扩大 from/to。");
            }
            if (tool.parameters.contains("stroke")) {
                String extension = switch (tool) {
                    case SHATTER -> "";
                    case PAINTER -> "random、clipboard 另可用 cuboid。";
                    case GRADIENT_PAINTER -> "最近档、cylinder 或带 gradientWeights 时另可用 cuboid。";
                    default -> "另可用 cuboid，水平半宽为 radius，竖直半高为 brushHeight。";
                };
                answer.addProperty("stroke", "points 为 1–64 个绝对坐标，radius 半径 0–32，brushHeight 为半高，"
                        + "默认等于 radius；brush 可用 sphere/cube/cylinder/cone/capsule/disk/octahedron。" + extension);
            }

            if (tool.parameters.contains("paint")) {
                String interpolation = tool.accepted.contains("gradientInterpolation")
                        ? "，gradientInterpolation 渐变方式"
                        : "";
                answer.addProperty("paint", "block 或 palette 方块数组，seed 随机种子" + interpolation
                        + "。默认 surface=true，仅涂有碰撞且至少一面已知无碰撞的方块。无法判断时请在 from/to 留一格邻域，保留原 selector。");
            }
            if (tool == UPDATE_BLOCKS) {
                answer.addProperty("neighbors", "按原邻居逐面更新一次。用 selector 限制更新目标，在 from/to 内留足所需邻域。"
                        + "不会持续运行物理模拟，也不改变玩家的 No Updates 设置。");
            }
            if (tool == DISTORT) {
                answer.addProperty("axes", "distance 和 scale 各自可用数字或 [x,y,z] 分轴设置。");
            }

            if (tool == MASK || tool == STAMP || tool.accepted.contains("sourceMatch")) {
                answer.addProperty("luaAllowed", decision == Decision.ALLOWED
                        && WorkOrigin.axiomDecision(player, SCRIPT_BRUSH.permission) == Decision.ALLOWED);
                answer.addProperty("lua", "条件节点 {lua:{script:'return getBlock(x,y,z)==blocks.stone',variables:{}}}，"
                        + "可放在 mask.match、stamp.match 或 sourceMatch 中，与 all/any/not 等组合。每格必须返回一个布尔值。"
                        + "用 selector 或 steps 的 intersect 把原选区作为候选；要复用请传回查询结果的 selector。"
                        + "坐标是绝对 x/y/z，只读原画布，支持 getBlock、getBlockState、getHighestBlockYAt、材料/噪声函数、"
                        + "blocks、确定性 math、variables（布尔、数值或方块字符串）。不提供 setBlock、math.random、isSelected 或玩家变量。"
                        + "每段最多 2048 个 UTF-16 单元，一次操作的所有脚本共用 150 万条指令和 100 ms 执行预算。"
                        + "需要 TOOL_SCRIPTBRUSH，筛选本身不要求建造权。");
                answer.addProperty("scriptParameters", "Atelier 的 Lua 笔刷和条件均可传 parameters，例如 "
                        + "{shape:{width:{type:'integer',min:1,max:8,default:2}}}。用 variables:{shape:{width:5}} 覆盖，"
                        + "脚本读取 variables['shape.width']。最多 16 组、总计 64 项，组名不能有点号，组名与字段名各 1–64 字符。"
                        + "type 为 boolean、block（方块状态字符串）、integer 或 float；数值范围 ±10 亿，可用 min/max 收窄。"
                        + "未给 default 的字段必须提供；不传 parameters 时沿用扁平 variables。");
            }
            if (tool.accepted.contains("sourceMatch")) {
                answer.addProperty("sourceMatch", "独立限制取样源，可传方块、显式属性、标签或 mask 的组合条件，不代替目标 selector。");
            }
            if (tool == NOISE_PAINTER) {
                answer.addProperty("noise", "scale 为整数或 [x,y,z]。quantity 按种子样本估计分位，probabilities 为相对权重，coverage 为覆盖率。"
                        + "threshold/white 传总和不超过 1 的比例。thresholds 优先，按材料顺序传递增上限，少一项则最后材料兜底。"
                        + "white 为按坐标取样的独立白噪声，weights 指三个 Worley 权重。");
            }
            if (tool == GRADIENT_PAINTER) {
                answer.addProperty("gradient", "clampToEdge=true 跳过区间外，默认沿用两端。gradientWeights 为各档相对权重。"
                        + "cylinder 为 Atelier 的轴向圆柱距离扩展。");
            }
            if (tool == BOX_SELECT) {
                answer.addProperty("fit", "fit=true 先贴合框内非空气的外接盒，仍包含内部空气。没有非空气则取消本次框选。");
            }
            if (tool == FLOOD_CHECK) {
                answer.addProperty("leak", "与 floodfill 共用起点、材料和通行条件，仅查询。open 表示可到达运算边界；"
                        + "indeterminate 表示超限或未读，不能据此判定密闭。");
            }
            if (tool == MAGIC_SELECT || tool == FLOODFILL || tool == FLOOD_CHECK) {
                answer.addProperty("connectivity", "at 传实际起点，最多 100000 格。"
                        + (tool == MAGIC_SELECT
                                ? "默认同方块连角；material 仅面邻，collision 按碰撞，solid 按非空气。"
                                        + "range 1 到 5，大于 1 走跨格面邻，不连角。"
                                : "默认向下和水平通过无碰撞格，水可填干燥可含水块；compare 明确指定时按同类连通替换。"));
            }
            if (tool == SHATTER) {
                answer.addProperty("fracture", "默认 scale=8、width=1，阈值 width/(2×scale)，不传 block 则清除裂纹。"
                        + "宽度达到尺度两倍可能清空或替换全部匹配的非空气格，请先预览。");
            }
            if (tool == FLUID_BALL) {
                answer.addProperty("simulation", "水、熔岩或层雪，默认水。amount=8，quality=10，flowLength=8（至少 1）。"
                        + "只整理参与局部模拟的液量，不做世界全局清理。落地后的自然流动可能改变结果。");
            }
            if (tool == WELD) {
                answer.addProperty("weld", "block 指定焊料，默认平滑强度 2、阈值 0.1。只从笔内适用的碰撞格扩散。");
            }
            if (tool == SMOOTH) {
                answer.addProperty("volume", "体素平滑，默认 stable、blockRatio=1；非正比例不操作，目标格数不等于改动格数。");
            }
            if (tool == EXTRUDE || tool == BUILDER_EXTRUDE) {
                answer.addProperty("face", "at 为命中格，direction 是朝外方向，shrink=true 缩入。"
                        + (tool == BUILDER_EXTRUDE
                                ? "只取同方块、面内四邻，一次一层。keepExisting 保留已有格。"
                                : "遇碰撞停止。count 为层数，displace 为单步位移，corners 为连角。"));
            }
            if (tool == STAMP) {
                answer.addProperty("stamp", "match 作用于 maskMode=origin（默认，只筛锚点）、blocks（落格）或 all（两者）。selector 始终限制输出。"
                        + "air 控制显式空气。间距按投影面上变换后的占地计算，使用前核对实际落格。");
            }
            if (tool == SCRIPT_BRUSH) {
                answer.addProperty("script",
                        "每格执行受限 Lua，用 x/y/z、blocks、isSelected、getBlock、getBlockState、getHighestBlockYAt、"
                                + "isSolid、isBlockTagged、getFluidBlockStateOrAir、getBlockProperty、withBlockProperty、"
                                + "getBlockRGB、findClosestBlockToRGB、getSimplexNoise、getVoronoiEdgeNoise、setBlock。"
                                + "可返回方块 ID 或 nil，例如 return blocks.stone。block 指定 activeBlockState，未指定时为 nil。"
                                + "math 提供 pi、sin、cos、tan、atan、atan2、abs、min、max、floor、ceil、sqrt、exp、log、"
                                + "pow、random。mode=command 仅在 at 执行一次；variables 支持布尔、数值和方块字符串；玩家位置可见时提供 player_x、player_y、player_z、"
                                + "player_yaw、player_pitch。脚本语法中的引号、括号和逗号使用半角符号。"
                                + "最多 2048 个 UTF-16 单元；整笔共享 150 万条 Lua 指令和 100 ms 执行预算，"
                                + "另受画布运算预算约束。分别报告语法、运行或预算错误。"
                                + "不允许外部库、文件、网络、动态加载或修改全局变量。");
            }

            if (tool == BIOME_PAINTER || tool == SET_BIOME) {
                answer.addProperty("cell", "仅改完整 4×4×4 群系格，原点向下对齐 4 的倍数。fillVertically 只在 from/to 高度内扩展命中列。");
            }
            if (tool == REBUILD) {
                answer.addProperty("playback",
                        "按时序在客户端回放，startDelay 和 maxDelay 按秒，后者限制相邻事件。可用 at、seed 与 speed，mode=cancel 停止，不改世界。");
            }

            if (tool == ANNOTATION) {
                var shared = decision.and(AtelierPermission.ANNOTATION_SHARE.decision(player))
                        .and(NativeBatch.buildDecision(player));
                answer.addProperty("canShare", shared == Decision.ALLOWED);
                answer.addProperty("sharePending", shared == Decision.UNAVAILABLE);
                answer.addProperty("shared", "仅主代理。config.scope=shared 按维度持久保存，可见区域内同步。"
                        + "不传 from/to、selector、source 或 duration。mode=list 列出可见标注，get 加 id 读完整配置。"
                        + "创建用 draw、freehand、lines、box、text 或 image。改动需 atelier.annotation.share、建造权限、"
                        + "完整认领更改前后的范围并经玩家确认。只能改自己的共享标注，带 id 和当前 revision，不能批量清除。"
                        + "edit 改同类字段；move 传 offset；rotate 传 angle（90 度的整数倍，右手系）、axis（默认 y）、"
                        + "center（默认首点）；erase 删除。图片仅在各查看者本人也明确提供过相同受信任地址时显示。");
                answer.addProperty("local",
                        "当前会话临时标注。不接受 selector。duration 单位秒，color 为 RGB 整数。opacity 仅图片，scale/shadow 仅文字。"
                                + "image 仅可使用玩家本次消息中给出的受信任 HTTPS 原址。"
                                + "get、edit 和 erase 传本会话 id，clear 仅清本会话。get/edit 要有可读画布，erase/clear 不读现场。");
            }
            if (tool == MODIFY) {
                answer.addProperty("transform",
                        "at 为粘贴原点。rotate 先作 90 度的整数倍旋转；axis 需 rotate 或旋转模式。"
                                + "scale 仅用于非复合变换。mode=rotate/twist/revolve 时可用 angle（角度）和 center（轴心）；"
                                + "横轴旋转不能保真表示的状态会拒绝整笔，例如将半砖立起。"
                                + "revolve 是旧角度字段，仅用于 revolve 模式；未指定 mode 时自动选此模式，不与 angle 并用。"
                                + "copies 仅用于 translate 或 rotate；offset 是位移，relative 按各轴尺寸换算 offset。"
                                + "复合变换中的 translation 为末端平移量，允许小数。");
            }
            if (tool == PATH) {
                answer.addProperty("section", "section 选球形、ribbon（thickness、roll）、stairs、slabs 或 template。"
                        + "模板用 source 框、可选精确 sourceSelector、spacing、air，不再传 block 或半径。");
                answer.addProperty("radius",
                        "radius、endRadius 为 0–16，按 1/8 格取值，沿整条曲线路径长度插值；闭环的返回段也计入。"
                                + "catenarySlack 和 catenaryInverted 仅用于 curveType=catenary。"
                                + "输入 1–64 个工作框内的绝对坐标，控制折线长度最多 4096 格。pointRadii、pointBlocks 与点同序，null 用默认值。"
                                + "多点 bresenham 只用活动材料画中心线，不延地基。"
                                + "bezier 最多使用 16 个控制点，闭环补上的首点也计入。");
                answer.addProperty("radiusEasing", "Atelier 多点 DDA 材料截面可用 linear（默认）、in（二次渐入）、"
                        + "out（二次渐出）、smooth（平滑步进）。单值按整条弧长缓动；传 pointRadii 时每段独立缓动。"
                        + "也可按段依次给数组，闭环含返回段。只改变半径，不移动换材点。模板和像素线不使用。");
            }
            if (tool == ELEVATION || tool == SLOPE) {
                answer.addProperty("height", tool == ELEVATION
                        ? "relative 的 height 是 ±256 内的增量，可用 rate；absolute 的 height 是当前维度可建的 Y；"
                                + "level 使用首点 Y，targetY 表示绝对高度，rate 可与 duration 用来限制本笔升降。"
                        : "用 start/end 定义参考平面或圆锥，笔迹限定范围。兼容 height 相对高差，最终目标应在画布内。");
            }
            if (tool == TEXT) {
                answer.addProperty("glyph", "size 默认 64。默认用已映射的细分方块，无映射时回报 fullBlockFallback。useFullBlocks=true 强制整块。");
            }
            if (tool == SCULPT_DRAW) {
                answer.addProperty("sculpt", "radius 默认 5，strength 默认 0.5，范围 0–32。按原画布表面法线推拉，invert 改为向内移除。"
                        + "maskY 只保留归一化后的垂直分量，denoise 默认开启。from/to 必须覆盖每个完整采样球和预期目标。"
                        + "sourceMatch 会改变包含空气在内的法线采样；只想限制写入位置时用 selector。非球形笔刷仅裁剪目标。");
            }
            if (tool == SHAPE) {
                answer.addProperty("metaballRange", "立体造型与原画布地形融合，0 关闭（默认），开启时用整数 2–16。"
                        + "from/to 必须覆盖旋转和融合外扩后的全部采样格，一并计入 131072 上限。融合不叠加普通 cutoff。"
                        + "融合保留原画布上有碰撞体的方块，only 只能进一步缩小范围；对称目标被挡时整组拒绝。");
                answer.addProperty("plane",
                        "Atelier 平面用 size:[x,1,z]，局部 XZ 平面可旋转。type:disk、rectangle、polygon（sides 3–32，默认 6）、"
                                + "superellipse（exponent 0.5–20）、spiral（向 +X 起笔朝 +Z，turns 0.25–8，thickness 1–64）。螺旋不再空心，平面不截断。");
                answer.addProperty("alignment",
                        "centerEvenDiameters 默认 true。yaw/pitch/roll 为度；pivotFromBase 使用底部枢轴，cutoff 为上方截去比例，extendToGround 延地基。");
                answer.addProperty("raster",
                        "size 每轴 1–64；原生计算在裁剪前最多检查 131072 个候选格。"
                                + "画布写入独立计费，输出按窗口传输；窗口不会放宽原生计算上限。");
                answer.addProperty("only", "筛选造型覆盖的原方块。可传 all、air、solid、方块状态字符串或 1–16 个字符串的实际数组，"
                        + "数组任一匹配即可。方块状态只检查方块 ID 和显式属性，省略 only 不筛选。");
            }
            if (tool == MASK) {
                answer.addProperty("match",
                        "方块 ID 与显式属性或 #minecraft:logs 等标签。可嵌套 all/any/not、相对 offset、同层 adjacent 或六邻 neighbor、surface 和只读 lua；box 限定测试域。");
            }
            if (tool.selectionTransform()) {
                answer.addProperty("input", "把上一步的 selector 作为输入，不是输出裁剪；也可传 config.source 指定原盒。"
                        + "只改 AI 集合，返回的 selector 可原样复用，members 校验范围与结果，变化时必须重查。");
                answer.addProperty("effect", switch (tool) {
                    case EXPAND -> "默认球形扩张 2，amount 负数内缩，幅度限至 1000。传 axis 仅对 source 盒逐轴改边。";
                    case SMOOTH_SELECTION -> "按选区占用进行三轴高斯平滑，sigma 默认 1，threshold 默认 0.5。不会改方块。";
                    case MOVE_SELECTION -> "格坐标为格心；默认绕集合包围盒中心，先沿 mirror 轴翻转，再绕 axis 旋转 rotate（90° 整数倍），"
                            + "然后按正数 scale 缩放，最后偏移 offset。半格平局取较小格。";
                    default -> "噪声尺度 scale 默认 5 且须为正，平滑距离 distance 默认 2。AI 默认种子 0，复用时不重新抽签。";
                });
            }
            if (tool == LASSO_SELECT) {
                answer.addProperty("projection", "世界坐标轮廓，沿 axis 正交投影；direction 指入射方向，默认沿负轴。"
                        + "visible 深度默认 1 仅首个碰撞，负数取向观察者的空隙，0 取消；through 显式贯穿整柱。");
            }
            if (tool == ANALYZE) {
                answer.addProperty("blocks",
                        "按注册 ID 与完整状态计数，不区分同 ID 下的自定义身份。count 是分母。blockEntitiesOnly 只数声明方块实体的状态。续页传 analysisVersion 防止混用。无版本跳页独立重算，不可与前页拼接。");
            }
            if (tool == RULER) {
                answer.addProperty("units", "length 为格心欧氏长度，manhattan 为各轴差绝对值之和，segmentBlocks 为各段含端点计格。"
                        + "mode=compass 传中心和半径点、direction 定面，按投影距离加 0.35 取整，半径至多 4096。整数中点圆每页至多 64 格，按 nextOffset 传 config.offset。");
            }
            if (tool == REPLACE || tool == REPLACE_COPY_PROPERTIES || tool == TYPE_REPLACE) {
                answer.addProperty("match", switch (tool) {
                    case REPLACE -> "匹配方块 ID 和显式属性或标签，写入目标完整状态。";
                    case REPLACE_COPY_PROPERTIES -> "按整个方块类型或标签匹配并复制共有属性。只改特定属性请再用 mask 选取。";
                    default -> "传登记的来源和目标家族基块，保留匹配的形制，共有属性随变体保留。无对应形制时不改。";
                });
            }

            answer.addProperty("fields", String.join(" ", tool.accepted));
            if (tool == RULER) {
                answer.addProperty("scope", "只用输入点测量，不读区块、不按 selector 筛选。可省略 from/to；提供时运算框须包住测量点和整圆。");
            } else if (tool != TASK_SYMMETRY && tool != MATERIAL_GRADIENT && tool != ANNOTATION) {
                answer.addProperty("scope", "from/to 是运算边界，框外未观测。selector:{op,config,invert?,steps?} 临时筛选，不授予施工权限。"
                        + "steps 逐项传 {combine:add/subtract/intersect/replace,op,config,invert?}。对已有集合变换用 combine=transform。");
            }
        }
        return answer;
    }
}
