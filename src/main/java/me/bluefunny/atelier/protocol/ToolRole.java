package me.bluefunny.atelier.protocol;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.bluefunny.atelier.axiom.AxiomTool;

/** A role belongs to a conversation or a verified worker, never to model-supplied arguments. */
public enum ToolRole {
    LEAD,
    BUILDER,
    OBSERVER;

    private static final Set<String> WORKER_QUERY = Set.of("list", "details", "wait", "status", "change_page");
    private static final Set<String> WORKER_TEAM = Set.of("ask", "status", "delegate", "report");
    private static final Set<String> NBT_QUERIES = Set.of("inspect", "read", "diff");

    private static final class AxiomQueries {
        private static final Set<String> OPERATIONS = Arrays.stream(AxiomTool.values())
                .filter(op -> !op.edit()).map(AxiomTool::id).collect(Collectors.toUnmodifiableSet());
    }

    public boolean allows(String tool, String operation) {
        if (this == LEAD) {
            return true;
        }
        if ((tool.equals("atelier_axiom") || tool.equals("atelier_axiom_query"))
                && AxiomTool.TASK_SYMMETRY.id().equals(operation)) {
            return false;
        }
        return switch (tool) {
            case "atelier_axiom" -> this == BUILDER || operation == null || operation.isBlank()
                    || AxiomQueries.OPERATIONS.contains(operation);
            case "atelier_axiom_query", "atelier_context", "atelier_survey", "atelier_section", "atelier_capture" ->
                true;
            case "atelier_action" -> operation == null || WORKER_QUERY.contains(operation);
            case "atelier_team" -> operation == null || WORKER_TEAM.contains(operation);
            case "atelier_scratch" -> this == BUILDER || !"export".equals(operation);
            case "atelier_nbt" -> this == BUILDER || operation == null || NBT_QUERIES.contains(operation);
            case "atelier_axiom_edit", "atelier_build", "atelier_shape", "atelier_terrain", "atelier_stamp" ->
                this == BUILDER;
            default -> false;
        };
    }

    public void check(String tool, JsonObject args) {
        String op = Values.text(args, "op", "");
        if (!allows(tool, op)) {
            throw new IllegalArgumentException(this == OBSERVER && BUILDER.allows(tool, op)
                    ? "This operation is unavailable to observers. Return it to the lead."
                    : "Only the lead can perform this operation. Report what the lead needs to do.");
        }

        if (this != LEAD && tool.equals("atelier_axiom_query") && SharedAnnotation.requested(args)) {
            throw new IllegalArgumentException("Only the lead can use shared annotations");
        }
        if (this != LEAD && tool.equals("atelier_context") && args.has("message_id")) {
            throw new IllegalArgumentException("Use the current assignment instead of another message's selection.");
        }

        if (this == OBSERVER && tool.equals("atelier_capture") && args.has("save")) {
            throw new IllegalArgumentException("Observers can view images but cannot save cameras. Remove save.");
        }
    }

    public JsonObject scopeAxiom(JsonObject catalog) {
        if (this != LEAD && catalog.has("shared")) {
            catalog.remove("shared");
            catalog.remove("canShare");
            catalog.remove("sharePending");
        }
        if (this != LEAD && catalog.has("query")) {
            String prefix = AxiomTool.TASK_SYMMETRY.id() + " ";
            catalog.getAsJsonArray("query").asList().removeIf(entry -> entry.getAsString().startsWith(prefix));
        }
        if (!allows("atelier_axiom_edit", null) && catalog.has("usage")) {
            catalog.remove("editor");
            catalog.remove("builder");
            catalog.remove("operation");
            catalog.addProperty("usage", "传 op 查选取或测量参数与权限，用 atelier_axiom_query。from/to 含两端。");
        }

        return catalog;
    }

    public JsonArray scope(JsonArray catalog) {
        if (this == LEAD) {
            return catalog;
        }
        catalog.asList().removeIf(item -> !allows(item.getAsJsonObject().get("name").getAsString(), null));
        for (var item : catalog) {
            var tool = item.getAsJsonObject();
            String name = tool.get("name").getAsString();
            var fields = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            if (fields.has("op") && fields.getAsJsonObject("op").has("enum")) {
                fields.getAsJsonObject("op").getAsJsonArray("enum").asList()
                        .removeIf(op -> !allows(name, op.getAsString()));
            }

            switch (name) {
                case "atelier_context" -> {
                    fields.remove("message_id");
                    tool.addProperty("description", "查看经验证的分工、范围和当前条件。"
                            + "help=context 查看本角色可查主题，help=工具短名查看参数。"
                            + (this == BUILDER ? "仅在分配的可写范围内修改设计。" : "只观察，不修改施工设计。"));
                }

                case "atelier_action" -> {
                    fields.keySet().retainAll(Set.of("action", "op", "ticket", "options", "worker"));
                    tool.addProperty("description", "查 list、status、details；wait 仅等待已经开工的动作。"
                            + "有现场变化 ticket 才用 change_page 翻页。交稿和收工由主代理处理。");
                }
                case "atelier_team" -> {
                    fields.keySet().retainAll(Set.of("op", "region", "name", "task", "area", "selection", "readOnly",
                            "question", "choices", "text", "worker"));
                    tool.addProperty("description", "ask 提问、status 查进度、delegate 细分自己的分工，不扩大权限。"
                            + (fields.has("text")
                                    ? "外部子代理用实际获派的 worker 和 report 的 text 返回结果。"
                                    : "用正文返回结果。"));
                }

                case "atelier_axiom" -> {
                    if (this == OBSERVER) {
                        tool.addProperty("description", "列出 Axiom 选取和测量，或用 op 查参数和权限。"
                                + "独立选取不更改玩家选区或剪贴板；查询不会授权施工。");
                    }
                }

                case "atelier_nbt" -> {
                    if (this == OBSERVER) {
                        fields.keySet().removeAll(Set.of("nbt", "ticks", "options"));
                        tool.addProperty("description", "inspect 用方块名查模板，read 或 diff 在权限允许时读取实际内容。");
                    }
                }

                case "atelier_scratch" -> {
                    if (this == OBSERVER) {
                        tool.addProperty("description", "独立的临时草稿试验。先查 limits；用 lease 查看试验，"
                                + "分配回执不确定时用 request 查询。仅限草稿，不可写回。");
                    }
                }

                case "atelier_capture" -> {
                    String camera = "同名机位需已知 cameraSource；未确定时改用坐标，或交主代理查询。";
                    if (this == OBSERVER) {
                        fields.remove("save");
                        tool.addProperty("description", "用 action、from/to 或 camera 观察。不能保存机位。" + camera);
                    } else {
                        tool.addProperty("description", tool.get("description").getAsString() + camera);
                    }
                }
            }
        }

        return catalog;
    }
}
