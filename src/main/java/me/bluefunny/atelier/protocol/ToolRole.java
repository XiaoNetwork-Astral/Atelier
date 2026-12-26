package me.bluefunny.atelier.protocol;

import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** A role belongs to a conversation or a verified worker, never to model-supplied arguments. */
public enum ToolRole {
    LEAD,
    BUILDER,
    OBSERVER;

    private static final Set<String> WORKER_QUERY = Set.of("list", "details", "wait", "status");
    private static final Set<String> WORKER_TEAM = Set.of("ask", "status", "delegate", "report");

    public boolean allows(String tool, String operation) {
        if (this == LEAD) {
            return true;
        }
        return switch (tool) {
            case "atelier_axiom", "atelier_axiom_query", "atelier_context", "atelier_survey", "atelier_section",
                    "atelier_capture" ->
                true;
            case "atelier_action" -> operation == null || WORKER_QUERY.contains(operation);
            case "atelier_team" -> operation == null || WORKER_TEAM.contains(operation);
            case "atelier_scratch" -> this == BUILDER || !"export".equals(operation);
            case "atelier_nbt" ->
                this == BUILDER || operation == null || Set.of("inspect", "read", "diff").contains(operation);
            case "atelier_axiom_edit", "atelier_build", "atelier_shape", "atelier_terrain", "atelier_stamp" ->
                this == BUILDER;
            default -> false;
        };
    }

    public void check(String tool, JsonObject args) {
        if (!allows(tool, Values.text(args, "op", ""))
                || this == OBSERVER && tool.equals("atelier_capture") && args.has("save")) {
            throw new IllegalArgumentException(
                    this == OBSERVER ? "Read-only assignment" : "Only the main agent can perform this operation");
        }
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
                    tool.addProperty("description", "查当前分工和范围。help=工具短名查参数并加载。可查 axiom 原生工具、scratch 草稿区试验、nbt 方块实体。"
                            + (this == BUILDER ? "另有 shape 造型、stamp 复制、terrain 地形。" : "仅观察，不能申请真实施工。"));
                }

                case "atelier_action" -> {
                    fields.keySet().retainAll(Set.of("action", "op", "options"));
                    tool.addProperty("description", "只查 list、status、wait、details，交稿和收工由主代理处理。");
                }
                case "atelier_team" -> {
                    fields.keySet().retainAll(Set.of("op", "region", "name", "task", "area", "selection", "readOnly",
                            "question", "choices", "text", "worker"));
                    tool.addProperty("description",
                            "ask 提问、status 查进度、delegate 细分自己的任务。" + (fields.has("text") ? "report 返回结果。" : ""));
                }

                case "atelier_capture" -> {
                    if (this == OBSERVER) {
                        fields.remove("save");
                        tool.addProperty("description", "用 action、from/to 或 camera 观察。不能保存机位。");
                    }
                }
            }
        }

        return catalog;
    }
}
