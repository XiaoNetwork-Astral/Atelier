package me.bluefunny.atelier.protocol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;

/** A view of visible parent selections. Recompute on change so removing a bridge can split a project. */
public final class ProjectRegions {
    private ProjectRegions() {
    }

    public record Root(int id, UUID key, BlockBox area) {
        public JsonObject encode() {
            var item = Values.box(area);
            item.addProperty("id", id);
            item.addProperty("key", key.toString());
            return item;
        }
    }

    public record Group(List<Root> members) {
        public Group {
            members = List.copyOf(members);
        }

        public Root leader() {
            return members.getFirst();
        }

        public boolean has(int id) {
            return members.stream().anyMatch(root -> root.id == id);
        }

        public boolean owns(String key) {
            return members.stream().anyMatch(root -> root.key.toString().equals(key));
        }

        public boolean contains(BlockPos pos) {
            return members.stream().anyMatch(root -> root.area.contains(pos));
        }

        public boolean touches(BlockBox area) {
            return members.stream().anyMatch(root -> overlaps(area, root.area));
        }

        public JsonObject metadata() {
            var result = new JsonObject();
            result.addProperty("region", leader().id);
            var ids = new JsonArray();
            members.forEach(root -> ids.add(root.id));
            result.add("members", ids);
            return result;
        }
    }

    public static List<Root> decode(JsonArray data) {
        var result = new ArrayList<Root>();
        var keys = new HashSet<UUID>();
        var ids = new HashSet<Integer>();
        for (var element : data) {
            var item = element.getAsJsonObject();
            var root = new Root(Values.integer(item, "id", 0, 1, Integer.MAX_VALUE), Values.id(item, "key"),
                    Values.box(item));
            if (!keys.add(root.key) || !ids.add(root.id)) {
                throw new IllegalArgumentException("Duplicate project region");
            }

            result.add(root);
        }
        return result;
    }

    private static boolean overlaps(BlockBox a, BlockBox b) {
        return a.min().getX() <= b.max().getX() && b.min().getX() <= a.max().getX()
                && a.min().getY() <= b.max().getY() && b.min().getY() <= a.max().getY()
                && a.min().getZ() <= b.max().getZ() && b.min().getZ() <= a.max().getZ();
    }

    /** Input is in creation order, including restored selections. A face shared between cells is not an overlap. */
    public static List<Group> groups(List<Root> roots) {
        int[] parent = new int[roots.size()];
        for (int i = 0; i < roots.size(); i++) {
            parent[i] = i;
            for (int j = 0; j < i; j++) {
                if (!overlaps(roots.get(i).area, roots.get(j).area)) {
                    continue;
                }

                int a = find(parent, i);
                int b = find(parent, j);
                parent[Math.max(a, b)] = Math.min(a, b);
            }
        }

        var result = new LinkedHashMap<Integer, List<Root>>();
        for (int i = 0; i < roots.size(); i++) {
            result.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(roots.get(i));
        }
        return result.values().stream().map(Group::new).toList();
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }

        return i;
    }
}
