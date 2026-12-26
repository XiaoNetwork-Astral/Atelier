package me.bluefunny.atelier.test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.util.TriState;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.ManagementChecks;

final class ManagementTest {
    private ManagementTest() {
    }

    private static void require(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static JsonObject request(ClientGameTestContext context, String op, JsonObject args) {
        var copy = args.deepCopy();
        copy.addProperty("op", op);
        return ScratchTest.await(context, context.computeOnClient(c -> AtelierClient.management(copy)));
    }

    private static JsonObject limit(ClientGameTestContext context, JsonObject current, int n) {
        var job = new JsonObject();
        job.addProperty("selectionLimit", n);
        job.add("revision", current.get("revision"));
        return request(context, "save", job);
    }

    private static JsonObject first(ClientGameTestContext context, JsonObject query) {
        var result = request(context, "list", query);
        require(result.has("entries"), result);
        return result.getAsJsonArray("entries").get(0).getAsJsonObject();
    }

    static void run(ClientGameTestContext context, StdioClient mcp) {
        var right = new AtomicReference<>(TriState.TRUE);
        var configure = new AtomicReference<>(TriState.FALSE);
        var teleport = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT
                .register((source, node) -> switch (node) {
                    case "atelier.selection.manage" -> right.get();
                    case "atelier.selection.configure" -> configure.get();
                    case "atelier.selection.teleport" -> teleport.get();
                    default -> TriState.DEFAULT;
                });

        var id = context.computeOnClient(c -> c.player.getUUID());
        var restricted = request(context, "get", new JsonObject());
        require(!restricted.has("selectionLimit") && restricted.get("admin").getAsBoolean(), restricted);
        configure.set(TriState.TRUE);
        right.set(TriState.FALSE);
        require(!request(context, "players", new JsonObject()).get("allowed").getAsBoolean(),
                "Configuration delegated player control");
        var initial = request(context, "get", new JsonObject());
        require(!initial.get("admin").getAsBoolean(), initial);
        right.set(TriState.TRUE);
        require(initial.has("selectionLimit") && !mcp.published("management"), initial);

        var restored = initial.get("selectionLimit").getAsInt();
        var query = new JsonObject();
        query.addProperty("owner", id.toString());
        var roster = request(context, "players", query);
        require(roster.getAsJsonArray("players").asList().stream()
                .anyMatch(val -> val.getAsJsonObject().get("id").getAsString().equals(id.toString())), roster);
        var one = limit(context, initial, 1);

        try {
            require(one.has("revision") && limit(context, initial, 2).has("error"), one);
            String area = "{\"name\":\"Bridge\",\"from\":[3,86,1],\"to\":[15,90,5]}";
            var first = mcp.call("mark", area);
            require(first.equals(mcp.call("mark", area)), "Duplicate at cap");
            require(mcp.raw("mark", area.replace("Bridge", "Road")).has("isError"), "Ignored limit");
            context.waitTicks(4);
            one = limit(context, one, 0);
            require(one.has("revision"), one);
            require(first.equals(mcp.call("mark", area)), "Limit damaged existing selections");
            require(mcp.raw("mark", area.replace("Bridge", "Road")).has("isError"), "0 cap");
            query.addProperty("search", "Bridge");
            var before = first(context, query);
            require(!before.has("conversation") && !before.has("session") && before.get("ai").getAsBoolean(), before);

            var job = query.deepCopy();
            job.add("expected", before);
            job.addProperty("value", "Bridge B");
            require(request(context, "rename", job).has("changed"), "Rename failed");
            require(request(context, "remove", job).has("error"), "Stale delete");
            job.add("expected", first(context, query));
            job.addProperty("value", "WRITE");
            require(request(context, "permission", job).has("changed"), "Change permission");
            var current = first(context, query);
            require(current.get("permission").getAsString().equals("WRITE"), current);
            job.add("expected", current);
            teleport.set(TriState.FALSE);
            var from = context.computeOnClient(c -> c.player.position());
            var denied = request(context, "visit", job);
            require(denied.get("error").getAsString().equals("permission"), denied);
            require(context.computeOnClient(c -> c.player.position().distanceTo(from) < 1), "Denied visit teleported");
            teleport.set(TriState.TRUE);

            var stale = job.deepCopy();
            stale.getAsJsonObject("expected").addProperty("dimension", "minecraft:the_nether");
            require(request(context, "visit", stale).has("error"), "Visit bypassed the owner snapshot");
            var trip = request(context, "visit", job);
            require(trip.has("visited") || trip.has("error") && trip.get("error").getAsString().equals("unsafe"), trip);
            teleport.set(TriState.DEFAULT);
            var wrong = query.deepCopy();
            wrong.addProperty("owner", UUID.randomUUID().toString());
            require(request(context, "list", wrong).has("error"), "Offline owner");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, AtelierClient.session())));
            context.waitTicks(8);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.selections"));
            context.waitTicks(6);
            context.takeScreenshot("atelier-selection-settings");
            ManagementChecks.inspect(context, id);
            right.set(TriState.FALSE);
            configure.set(TriState.FALSE);

            for (var op : List.of("players", "list", "remove", "save", "visit", "get")) {
                require(!request(context, op, job).get("allowed").getAsBoolean(), "Allowed " + op);
            }
            right.set(TriState.TRUE);
            require(request(context, "remove", job).has("changed"), "Removal");
            require(request(context, "list", query).getAsJsonArray("entries").isEmpty(), "Selection remained");
        } finally {
            right.set(TriState.TRUE);
            configure.set(TriState.TRUE);
            context.waitTicks(5);
            var latest = request(context, "get", new JsonObject());
            require(limit(context, latest, restored).get("selectionLimit").getAsInt() == restored, "Restore cap");
            right.set(TriState.DEFAULT);
            configure.set(TriState.DEFAULT);
            teleport.set(TriState.DEFAULT);
        }

        System.out.println(
                "Atelier selection management: online roster, loopback review, stale delete, permissions, cap 1/0, restore passed");
    }
}
