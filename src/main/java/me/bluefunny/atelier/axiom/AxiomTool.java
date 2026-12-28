package me.bluefunny.atelier.axiom;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

/** One authoritative mapping for discovery, input validation and server-side permissions. */
public enum AxiomTool {
    // @formatter:off
    MAGIC_SELECT(Kind.SELECT, AxiomPermission.TOOL_MAGICSELECT, "连通选取",
            "at compare:block/state/material/collision/solid range limit surface up down horizontal"),
    BOX_SELECT(Kind.SELECT, AxiomPermission.TOOL_BOXSELECT, "长方体选取",
            "box:{from,to}"),
    FREEHAND_SELECT(Kind.SELECT, AxiomPermission.TOOL_FREEHANDSELECT, "笔刷选取",
            "stroke"),
    LASSO_SELECT(Kind.SELECT, AxiomPermission.TOOL_LASSOSELECT, "多边形套索",
            "points axis:x/y/z"),

    RULER(Kind.QUERY, AxiomPermission.TOOL_RULER, "长度面积与角度",
            "points closed"),
    ANNOTATION(Kind.QUERY, AxiomPermission.TOOL_ANNOTATION, "临时标注",
            "mode:draw/freehand/lines/box/text/image/erase/clear points text color width scale billboard direction shadow opacity url id duration"),

    PAINTER(Kind.EDITOR, AxiomPermission.TOOL_PAINTER, "表面及渐变绘制",
            "stroke paint mode:solid/random/gradient/clipboard source:{from,to} probabilities softEdge minimumRadius mergeStrokes copyProperties typeReplace"),
    NOISE_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_NOISEPAINTER, "噪声绘制",
            "stroke paint noiseType scale octaves gain lacunarity threeDimensional jitter weights thresholds probabilities metaballRange copyProperties typeReplace"),
    BIOME_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_BIOMEPAINTER, "生物群系",
            "stroke biome fillVertically"),
    GRADIENT_PAINTER(Kind.EDITOR, AxiomPermission.TOOL_GRADIENTPAINTER, "定向渐变",
            "stroke paint start end gradientShape:linear/radial/cylinder clampToEdge copyProperties typeReplace"),
    SCRIPT_BRUSH(Kind.EDITOR, AxiomPermission.TOOL_SCRIPTBRUSH, "脚本笔刷",
            "stroke script variables seed block"),
    FREEHAND_DRAW(Kind.EDITOR, AxiomPermission.TOOL_FREEHANDDRAW, "自由绘制",
            "stroke block"),
    SCULPT_DRAW(Kind.EDITOR, AxiomPermission.TOOL_SCULPTDRAW, "推拉雕刻",
            "stroke invert strength maskY denoise"),
    ROCK(Kind.EDITOR, AxiomPermission.TOOL_ROCK, "岩石",
            "stroke block seed noisiness noiseRadius smoothingStddev solidBlockInfluence replaceSolidBlocks extendToGround"),
    WELD(Kind.EDITOR, AxiomPermission.TOOL_WELD, "焊接",
            "stroke smoothStrength smoothThreshold replaceSolidBlocks"),
    MELT(Kind.EDITOR, AxiomPermission.TOOL_MELT, "融蚀",
            "stroke smoothStrength smoothThreshold"),
    STAMP(Kind.EDITOR, AxiomPermission.TOOL_STAMP, "沿笔迹盖章",
            "stroke source:{from,to} blueprints seed baseChance minSpacingPercentage randomYaw randomXZFlip direction placeMode maskMode"),
    TEXT(Kind.EDITOR, AxiomPermission.TOOL_TEXT, "文字",
            "at block text size direction useFullBlocks"),
    SHAPE(Kind.EDITOR, AxiomPermission.TOOL_SHAPE, "三维造型",
            "center type size block hollow yaw ringH ringV thickness capHeight coneRounding exponent"),
    PATH(Kind.EDITOR, AxiomPermission.TOOL_PATH, "路径",
            "points block radius endRadius curveType:linear/spline/catenary/bezier looped extendToGround catenarySlack catenaryInverted keepExisting"),
    MODELLING(Kind.EDITOR, AxiomPermission.TOOL_MODELLING, "截面建模",
            "sections:[[point,...],...] block mode hollow thickness"),
    FLOODFILL(Kind.EDITOR, AxiomPermission.TOOL_FLOODFILL, "连通填充",
            "at block limit compare up down horizontal"),
    FLUID_BALL(Kind.EDITOR, AxiomPermission.TOOL_FLUIDBALL, "流体球",
            "stroke block quality flowLength fillEdges infiniteSources requireSupportToFlow removeFluidsWithoutSource"),
    ELEVATION(Kind.EDITOR, AxiomPermission.TOOL_ELEVATION, "地形抬升",
            "stroke height rate smoothing mode applyMode falloffType heightmap"),
    SLOPE(Kind.EDITOR, AxiomPermission.TOOL_SLOPE, "坡道",
            "stroke height smoothing shape raiseLowerMode falloffType"),
    SMOOTH(Kind.EDITOR, AxiomPermission.TOOL_SMOOTH, "平滑",
            "stroke smoothStrength blockRatio meltStableGrowMode fixEdges"),
    DISTORT(Kind.EDITOR, AxiomPermission.TOOL_DISTORT, "扰动",
            "stroke seed distance scale iterations smoothEdges"),
    ROUGHEN(Kind.EDITOR, AxiomPermission.TOOL_ROUGHEN, "粗糙化",
            "stroke minFaces ratio seed addBlocks removeBlocks"),
    BLEND(Kind.EDITOR, AxiomPermission.TOOL_BLEND, "混合",
            "stroke mode distance scale spreadPower falloff surface seed"),
    SHATTER(Kind.EDITOR, AxiomPermission.TOOL_SHATTER, "破碎",
            "stroke block scale width seed axis"),
    EXTRUDE(Kind.EDITOR, AxiomPermission.TOOL_EXTRUDE, "表面挤出",
            "at direction count compare limit shrink displace"),
    MODIFY(Kind.EDITOR, AxiomPermission.TOOL_MODIFY, "变换选取",
            "source:{from,to} at rotate mirror scale revolve axis air mode:translate/rotate/twist/revolve copies angle offset relative center translation"),

    BUILDER_MOVE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_MOVE, "移动",
            "source:{from,to} offset rotate mirror air"),
    BUILDER_CLONE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_CLONE, "克隆",
            "source:{from,to} offset rotate mirror air"),
    BUILDER_STACK(Kind.BUILDER, AxiomPermission.BUILDERTOOL_STACK, "堆叠",
            "source:{from,to} offset count rotate mirror air"),
    BUILDER_SMEAR(Kind.BUILDER, AxiomPermission.BUILDERTOOL_SMEAR, "拖抹",
            "source:{from,to} offset air"),
    BUILDER_EXTRUDE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_EXTRUDE, "拉伸",
            "source:{from,to} direction count air"),
    BUILDER_ERASE(Kind.BUILDER, AxiomPermission.BUILDERTOOL_ERASE, "擦除",
            "source:{from,to}"),
    BUILDER_MIRROR(Kind.BUILDER, AxiomPermission.BUILDERTOOL_SETUPSYMMETRY, "对称放置",
            "source:{from,to} axis center even air"),

    ANALYZE(Kind.QUERY, AxiomPermission.BUILD_SECTION, "统计选块",
            ""),

    MASK(Kind.SELECT, AxiomPermission.BUILD_SECTION, "条件筛选",
            "match"),
    EXPAND(Kind.SELECT, AxiomPermission.BUILD_SECTION, "扩展收缩选取",
            "source:{from,to} amount axis"),

    FILL(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "填充",
            "block"),
    DRAIN(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "排空流体",
            ""),
    REPLACE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换",
            "match block"),
    REPLACE_COPY_PROPERTIES(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换保留属性",
            "match block"),
    TYPE_REPLACE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "替换同类",
            "match block"),
    FILL_NEAREST(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "邻近填充",
            ""),
    GENERATE_COLOUR_FIELD(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "色域生成",
            "palette axis"),
    SET_BIOME(Kind.OPERATION, AxiomPermission.TOOL_BIOMEPAINTER, "设置生物群系",
            "biome"),
    AUTOSHADE(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "自动明暗",
            "palette direction"),
    DISTORT_SELECTION(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "扰动选取",
            "seed distance scale"),
    SIMULATE_GRAVITY(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "模拟重力",
            ""),
    HOLLOW(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "掏空",
            "thickness block"),
    REBUILD(Kind.QUERY, AxiomPermission.BUILD_SECTION, "重建回放",
            "startDelay maxDelay airDelay sameBlockDelay differentBlockDelay randomExtraDelay horizontalDelayMultiplier verticalDelayMultiplier seed at"),

    SMOOTH_SNOW(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "积雪平滑",
            ""),
    WATERLOG(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "含水",
            "water"),
    UPDATE_BLOCKS(Kind.OPERATION, AxiomPermission.BUILD_SECTION, "更新连接",
            "");
    // @formatter:on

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
                case "paint" ->
                    accepted.addAll(List.of("block", "palette", "seed", "surface", "gradientInterpolation"));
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

    public static AxiomTool find(String id) {
        for (var tool : values()) {
            if (tool.id().equals(id)) {
                return tool;
            }
        }

        throw new IllegalArgumentException("Unknown Axiom tool " + id + ". List ids with atelier_axiom.");
    }

    public EnumSet<AxiomPermission> nativePermissions() {
        var result = EnumSet.of(permission);
        if (edit()) {
            result.add(this == BUILDER_MIRROR ? AxiomPermission.BUILD_PLACE : AxiomPermission.BUILD_SECTION);
        }

        return result;
    }

    public boolean allowed(ServerPlayer player) {
        for (var permission : nativePermissions()) {
            if (!WorkOrigin.canUseAxiom(player, permission)) {
                return false;
            }
        }

        return edit() ? NativeBatch.canBuild(player) : WorldSurvey.canRead(player);
    }

    public void require(ServerPlayer player) {
        if (!allowed(player)) {
            throw new IllegalStateException("Missing Axiom permission for " + id() + ": " + nativePermissions());
        }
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

        tool.validate(args.has("config") ? args.getAsJsonObject("config") : new JsonObject());
        if (args.has("selector")) {
            var selector = args.getAsJsonObject("selector");
            checkSelector(selector, false);
            for (var extra : steps(selector)) {
                checkSelector(extra, true);
            }
        }

        return tool;
    }

    public static List<JsonObject> steps(JsonObject selector) {
        if (!selector.has("steps")) {
            return List.of();
        }
        if (!selector.get("steps").isJsonArray() || selector.getAsJsonArray("steps").size() > 15) {
            throw new IllegalArgumentException("selector.steps accepts up to 15 additional selections");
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
        if (step && !Set.of("add", "subtract", "intersect", "replace").contains(Values.required(selector, "combine"))) {
            throw new IllegalArgumentException("combine must be add, subtract, intersect or replace");
        }

        for (String k : selector.keySet()) {
            if (!Set.of("op", "config", "invert", step ? "combine" : "steps").contains(k)) {
                throw new IllegalArgumentException("Unknown selector field " + k);
            }
        }
    }

    private void validate(JsonObject config) {
        if (config == null) {
            throw new IllegalArgumentException("Pass config object for " + id());
        }
        for (String key : config.keySet()) {
            if (!accepted.contains(key)) {
                throw new IllegalArgumentException(id() + " does not accept config." + key + ". Allowed: " + accepted);
            }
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

                answer.getAsJsonArray(group)
                        .add(tool.id() + " " + tool.label + (tool.allowed(player) ? "" : " [denied]"));
            }
            answer.addProperty("usage",
                    "传 op 查单项。select/query 用 atelier_axiom_query，其余用 atelier_axiom_edit。范围 from/to 含两端。");
        } else {
            var tool = find(id);
            answer.addProperty("name", tool.label);
            answer.addProperty("call", "atelier_axiom_" + (tool.edit() ? "edit" : "query"));
            answer.addProperty("allowed", tool.allowed(player));
            answer.addProperty("permissions", tool.nativePermissions().toString());
            answer.addProperty("config", tool.parameters);
            if (tool.parameters.contains("stroke")) {
                answer.addProperty("stroke",
                        "points 为 1–64 个绝对坐标，radius 半径 0–32，brushHeight 为半高，brush 可用 sphere/cube/cylinder/cone/capsule/disk/octahedron。");
            }

            if (tool.parameters.contains("paint")) {
                answer.addProperty("paint", "block 或 palette 方块数组，seed 随机种子，surface 仅表面，gradientInterpolation 渐变方式。");
            }
            if (tool == DISTORT || tool == DISTORT_SELECTION) {
                answer.addProperty("axes", "distance 和 scale 各自可用数字或 [x,y,z] 分轴设置。");
            }

            if (tool == NOISE_PAINTER) {
                answer.addProperty("noise",
                        "scale 为整数或 [x,y,z]，thresholds 为 0 到 1 递增分界。或 probabilities 每个材料一份相对权重。weights 指三个 Worley 权重。");
            }
            if (tool == SCRIPT_BRUSH) {
                answer.addProperty("script",
                        "局部 Lua 表达式，用 x/y/z、blocks、getBlock、getBlockState、getBlockProperty、withBlockProperty、isSolid、isSelected、getHighestBlockYAt、setBlock 和 math。示例 return blocks.stone。config.block 指定 activeBlockState，未指定时为 nil。玩家位置可见时提供 player_x、player_y、player_z、player_yaw、player_pitch。variables 仅数值，不允许外部库、文件、网络、动态加载或无界循环。");
            }

            if (tool == BIOME_PAINTER || tool == SET_BIOME) {
                answer.addProperty("cell", "使用完整 4×4×4 生物群系格，格子原点为坐标向下对齐 4 的倍数，所有格都须符合权限。");
            }
            if (tool == REBUILD) {
                answer.addProperty("playback", "按时序在客户端回放，delay 为秒。可指定 at 起始点。保留真实方块和历史。");
            }

            if (tool == ANNOTATION) {
                answer.addProperty("local",
                        "当前会话的临时 Axiom 标注。duration 秒，color 为 RGB 整数，image 仅可使用玩家本次消息中给出的受信任 HTTPS 原址。erase 传 id，clear 仅清本会话。");
            }
            if (tool == MODIFY) {
                answer.addProperty("transform",
                        "at 为粘贴原点，rotate 为 90 度的倍数。mode 选 translate / rotate / twist / revolve，copies 为份数，angle 为旋转度数，center 为轴心，offset 为副本间距，relative 按各轴尺寸换算。translation 为曲线末端平移量，允许小数。");
            }

            answer.addProperty("fields", String.join(" ", tool.accepted));
            answer.addProperty("scope",
                    "from/to 是独立运算边界，框外为空。selector:{op,config,invert?,steps?} 临时过滤输出。steps 逐项传 {combine:add/subtract/intersect/replace,op,config,invert?}，不授予施工权限。");
        }
        return answer;
    }
}
