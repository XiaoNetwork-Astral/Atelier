package me.bluefunny.atelier.client;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;

import me.bluefunny.atelier.client.Anchors.Anchor;
import me.bluefunny.atelier.protocol.Values;

/** A narrow, transient view of a player's selections, never their chat or connection. */
public final class SelectionPanelData {
    private SelectionPanelData() {
    }

    public static Anchor unpack(JsonObject data) {
        if (Values.required(data, "dimension").length() > 256 || Values.text(data, "name", "").length() > 36
                || Values.text(data, "activity", "").length() > 32) {
            throw new IllegalArgumentException("Invalid selection header");
        }

        Anchors.Permission.valueOf(Values.required(data, "permission"));
        Values.flag(data, "locked", true);
        Values.integer(data, "linkNumber", 0, 0, Integer.MAX_VALUE);
        if (Values.text(data, "problem", "").length() > 512) {
            throw new IllegalArgumentException("Invalid problem label");
        }

        Values.integer(data, "parent", 0, 0, Integer.MAX_VALUE);
        Values.integer(data, "descendants", 0, 0, Integer.MAX_VALUE);
        return new Anchor(Values.integer(data, "id", -1, 1, Integer.MAX_VALUE), Values.point(data, "from"),
                Values.point(data, "to"), Values.flag(data, "box", true), Values.text(data, "name", ""),
                Values.integer(data, "number", 0, 0, Integer.MAX_VALUE), Values.flag(data, "ai", false),
                Values.required(data, "dimension"));
    }

    private static JsonObject pack(Anchors anchors, Anchor a, int descendants) {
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
        if (descendants > 0) {
            row.addProperty("descendants", descendants);
        }

        row.addProperty("permission", anchors.permission(a).name());
        row.addProperty("activity", anchors.activity(a, System.nanoTime()));
        row.addProperty("locked", anchors.locked(a) || anchors.dragging(a));
        row.addProperty("revision", anchors.revision(a));
        var root = AtelierClient.session();
        var linked = root.conversations().linked(a.id());
        if (linked != null) {
            row.addProperty("linkNumber", linked.number);
        }

        String problem = (linked == null ? root : linked).results().problem(a);
        if (!problem.isEmpty()) {
            row.addProperty("problem", problem);
        }
        return row;
    }

    public record Group(Anchor root, List<Anchor> members) {
        public int descendants() {
            return members.size() - 1;
        }

        private boolean matches(String query) {
            if (query.isEmpty()) {
                return true;
            }
            for (var a : members) {
                var text = a.title() + " " + a.worldName() + " " + a.from().toShortString() + " "
                        + a.to().toShortString();
                if (text.toLowerCase(Locale.ROOT).contains(query)) {
                    return true;
                }
            }

            return false;
        }
    }

    // Managed selections are in preorder. Fold search matches back into their root.
    public static List<Group> groups(Anchors anchors, String search) {
        String key = search.strip().toLowerCase(Locale.ROOT);
        var all = anchors.managed();
        var groups = new ArrayList<Group>();
        for (int first = 0; first < all.size();) {
            int end = first + 1;
            while (end < all.size() && anchors.parent(all.get(end)) != 0) {
                end++;
            }

            var group = new Group(all.get(first), all.subList(first, end));
            if (group.matches(key)) {
                groups.add(group);
            }
            first = end;
        }

        return groups;
    }

    public record Node(int id, int parent, String title, String activity, boolean ai) {
    }

    public static List<Node> family(Anchors anchors, int id) {
        var members = anchors.family(id);
        if (members.isEmpty()) {
            return List.of();
        }

        long now = System.nanoTime();
        return members.stream()
                .map(a -> new Node(a.id(), anchors.parent(a), a.title(), anchors.activity(a, now), a.ai())).toList();
    }

    // A delegated view receives just this family and no session titles or chat history.
    private static JsonArray diagram(List<Node> family) {
        var result = new JsonArray();
        for (var node : family) {
            var data = new JsonObject();
            data.addProperty("id", node.id);
            data.addProperty("parent", node.parent);
            data.addProperty("title", node.title);
            data.addProperty("activity", node.activity);
            data.addProperty("ai", node.ai);
            result.add(data);
        }

        return result;
    }

    public static List<Node> nodes(JsonObject response, int selected) {
        var nodes = new ArrayList<Node>();
        var ids = new HashSet<Integer>();
        for (var entry : response.getAsJsonArray("tree")) {
            var node = entry.getAsJsonObject();
            int id = Values.integer(node, "id", 0, 1, Integer.MAX_VALUE);
            int parent = Values.integer(node, "parent", -1, 0, Integer.MAX_VALUE);
            String title = Values.required(node, "title");
            String state = Values.required(node, "activity");
            if (id <= 0 || (ids.isEmpty() ? parent != 0 : !ids.contains(parent)) || !ids.add(id)
                    || title.length() > 128 || state.length() > 32) {
                throw new IllegalArgumentException("Invalid selection tree");
            }

            nodes.add(new Node(id, parent, title, state, Values.flag(node, "ai", false)));
        }
        if (!nodes.isEmpty() && !ids.contains(selected)) {
            throw new IllegalArgumentException("Missing selected node");
        }

        return List.copyOf(nodes);
    }

    private static JsonObject apply(Anchors anchors, JsonObject command) {
        String op = Values.required(command, "op");
        var data = new JsonObject();
        if (op.equals("list")) {
            int size = Values.integer(command, "size", 6, 1, 16);
            var list = groups(anchors, Values.text(command, "search", ""));
            int pages = Math.max(1, (list.size() + size - 1) / size);
            int page = Math.min(pages - 1, Values.integer(command, "page", 0, 0, Integer.MAX_VALUE));
            data.addProperty("pages", pages);
            data.addProperty("page", page);
            var rows = new JsonArray();

            for (int i = page * size; i < Math.min(list.size(), (page + 1) * size); i++) {
                rows.add(pack(anchors, list.get(i).root(), list.get(i).descendants()));
            }
            data.add("entries", rows);
            return data;
        }

        var before = command.getAsJsonObject("expected");
        var target = anchors.find(Values.integer(before, "id", -1, 1, Integer.MAX_VALUE));
        if (target == null) {
            return Values.error("removed");
        }

        var tree = family(anchors, target.id());
        int count = anchors.parent(target) == 0 ? Math.max(0, tree.size() - 1) : 0;
        var current = pack(anchors, target, count);
        if (op.equals("inspect")) {
            data.add("entry", current);
            data.add("tree", diagram(tree));
            return data;
        }

        if (!current.equals(before)) {
            return Values.error("changed");
        }
        if (op.equals("visit")) {
            data.addProperty("valid", true);
            return data;
        }

        if (anchors.locked(target) || anchors.dragging(target)) {
            return Values.error("locked");
        }
        int index = anchors.managed().indexOf(target);
        switch (op) {
            case "remove" -> {
                if (anchors.managed().stream().anyMatch(a -> anchors.parent(a) == target.id())) {
                    return Values.error("children");
                }

                anchors.remove(index);
                if (anchors.find(target.id()) != null) {
                    return Values.error("locked");
                }
            }

            case "permission" -> {
                if (anchors.parent(target) != 0) {
                    return Values.error("child");
                }
                anchors.permission(target, Anchors.Permission.valueOf(Values.required(command, "value")));
            }

            case "rename" -> {
                if (!anchors.rename(index, Values.text(command, "value", ""))) {
                    return Values.error("name");
                }
            }

            default -> throw new IllegalArgumentException("Unsupported selection edit");
        }
        if (!op.equals("remove")) {
            data.add("entry", pack(anchors, anchors.find(target.id()), count));
        }

        data.addProperty("changed", true);
        return data;
    }

    static void receive(JsonObject event) {
        var reply = new JsonObject();
        reply.addProperty("op", "response");
        reply.addProperty("ticket", Values.required(event, "selectionRequest"));
        try {
            var command = event.getAsJsonObject("action");
            var player = Minecraft.getInstance().player;
            if (player == null || !player.getUUID().equals(Values.id(command, "owner"))) {
                throw new IllegalArgumentException("Wrong owner");
            }

            reply.add("data", apply(AtelierClient.session().anchors(), command));
        } catch (RuntimeException ignored) {
            reply.add("data", Values.error("Invalid or stale selection request"));
        }
        AtelierClient.management(reply);
    }
}
