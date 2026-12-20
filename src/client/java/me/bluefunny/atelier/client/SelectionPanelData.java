package me.bluefunny.atelier.client;

import java.util.Locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import me.bluefunny.atelier.client.Anchors.Anchor;
import me.bluefunny.atelier.protocol.Values;

/** A narrow, transient view of a player's selections, never their chat or connection. */
public final class SelectionPanelData {
    private SelectionPanelData() {
    }

    public static Anchor unpack(JsonObject data) {
        if (Values.required(data, "dimension").length() > 256 || Values.text(data, "name", "").length() > 36
                || Values.text(data, "activity", "").length() > 32)
            throw new IllegalArgumentException("Invalid selection header");
        Anchors.Permission.valueOf(Values.required(data, "permission"));
        Values.flag(data, "locked", true);
        Values.integer(data, "linkNumber", 0, 0, Integer.MAX_VALUE);
        if (Values.text(data, "problem", "").length() > 512)
            throw new IllegalArgumentException("Invalid problem label");
        Values.integer(data, "parent", 0, 0, Integer.MAX_VALUE);
        Values.integer(data, "depth", 0, 0, 8);
        if (Values.text(data, "parentTitle", "").length() > 128)
            throw new IllegalArgumentException("Invalid parent title");
        return new Anchor(Values.integer(data, "id", -1, 1, Integer.MAX_VALUE), Values.point(data, "from"),
                Values.point(data, "to"), Values.flag(data, "box", true), Values.text(data, "name", ""),
                Values.integer(data, "number", 0, 0, Integer.MAX_VALUE), Values.flag(data, "ai", false),
                Values.required(data, "dimension"));
    }

    private static JsonObject pack(Anchors anchors, Anchor a) {
        var row = new JsonObject();
        row.addProperty("id", a.id());
        row.add("from", Values.point(a.from()));
        row.add("to", Values.point(a.to()));
        row.addProperty("dimension", a.dimension());
        row.addProperty("box", a.box());
        row.addProperty("name", a.name());
        row.addProperty("number", a.number());
        row.addProperty("ai", a.ai());
        row.addProperty("parent", anchors.parent(a));
        var parent = anchors.find(anchors.parent(a));
        if (parent != null) {
            row.addProperty("depth", anchors.depth(a));
            row.addProperty("parentTitle", parent.title());
        }
        row.addProperty("permission", anchors.permission(a).name());
        row.addProperty("activity", anchors.activity(a, System.nanoTime()));
        row.addProperty("locked", anchors.locked(a) || anchors.dragging(a));
        row.addProperty("revision", anchors.revision(a));
        var root = AtelierClient.session();
        var linked = root.conversations().linked(a.id());
        if (linked != null)
            row.addProperty("linkNumber", linked.number);
        String problem = (linked == null ? root : linked).results().problem(a);
        if (!problem.isEmpty())
            row.addProperty("problem", problem);
        return row;
    }

    public static String search(Anchor a) {
        return a.title() + " " + a.worldName() + " " + a.from().toShortString() + " " + a.to().toShortString();
    }

    private static JsonObject apply(Anchors anchors, JsonObject command) {
        String op = Values.required(command, "op");
        var data = new JsonObject();
        if (op.equals("list")) {
            int size = Values.integer(command, "size", 6, 1, 16);
            String query = Values.text(command, "search", "").strip().toLowerCase(Locale.ROOT);
            var list = anchors.managed().stream().filter(a -> query.isEmpty() ||
                    search(a).toLowerCase(Locale.ROOT).contains(query)).toList();
            int pages = Math.max(1, (list.size() + size - 1) / size);
            int page = Math.min(pages - 1, Values.integer(command, "page", 0, 0, Integer.MAX_VALUE));
            data.addProperty("pages", pages);
            data.addProperty("page", page);
            var rows = new JsonArray();
            for (int i = page * size; i < Math.min(list.size(), (page + 1) * size); i++)
                rows.add(pack(anchors, list.get(i)));
            data.add("entries", rows);
            return data;
        }
        var before = command.getAsJsonObject("expected");
        var target = anchors.find(Values.integer(before, "id", -1, 1, Integer.MAX_VALUE));
        if (target == null)
            return Values.error("removed");
        var current = pack(anchors, target);
        if (op.equals("inspect")) {
            data.add("entry", current);
            return data;
        }
        if (!current.equals(before))
            return Values.error("changed");
        if (op.equals("visit")) {
            data.addProperty("valid", true);
            return data;
        }
        if (anchors.locked(target) || anchors.dragging(target))
            return Values.error("locked");
        int index = anchors.managed().indexOf(target);
        switch (op) {
            case "remove" -> {
                if (anchors.managed().stream().anyMatch(a -> anchors.parent(a) == target.id()))
                    return Values.error("children");
                anchors.remove(index);
                if (anchors.find(target.id()) != null)
                    return Values.error("locked");
            }
            case "permission" -> {
                if (anchors.parent(target) != 0)
                    return Values.error("child");
                anchors.permission(target, Anchors.Permission.valueOf(Values.required(command, "value")));
            }
            case "rename" -> {
                if (!anchors.rename(index, Values.text(command, "value", "")))
                    return Values.error("name");
            }
            default -> throw new IllegalArgumentException("Unsupported selection edit");
        }
        if (!op.equals("remove"))
            data.add("entry", pack(anchors, anchors.find(target.id())));
        data.addProperty("changed", true);
        return data;
    }

    static void receive(JsonObject event) {
        var reply = new JsonObject();
        reply.addProperty("op", "response");
        reply.addProperty("ticket", Values.required(event, "selectionRequest"));
        try {
            var command = event.getAsJsonObject("action");
            var player = net.minecraft.client.Minecraft.getInstance().player;
            if (player == null || !player.getUUID().equals(Values.id(command, "owner")))
                throw new IllegalArgumentException("Wrong owner");
            reply.add("data", apply(AtelierClient.session().anchors(), command));
        } catch (RuntimeException ignored) {
            reply.add("data", Values.error("Invalid or stale selection request"));
        }
        AtelierClient.management(reply);
    }
}
