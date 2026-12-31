package me.bluefunny.atelier.test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.server.level.ServerPlayer;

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

    private static void onPlayer(ClientGameTestContext context, Consumer<ServerPlayer> run) {
        var task = context.computeOnClient(c -> {
            var server = c.getSingleplayerServer();
            return server.submit(() -> run.accept(server.getPlayerList().getPlayers().getFirst()));
        });
        context.waitFor(c -> task.isDone(), 100);
        task.join();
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

    private static JsonObject draft(ClientGameTestContext context, String lease) {
        var result = ScratchTest.admin(context, "list", null, null);
        require(result.get("allowed").getAsBoolean(), result);
        return result.getAsJsonArray("entries").asList().stream().map(row -> row.getAsJsonObject())
                .filter(row -> lease.equals(row.get("lease").getAsString())).findFirst().orElseThrow();
    }

    private static void scratchManagement(ClientGameTestContext context, StdioClient mcp,
            AtomicReference<TriState> scratchManage, AtomicReference<TriState> scratchUse) {
        var settings = ScratchTest.admin(context, "get", null, null);
        var invalid = settings.getAsJsonObject("limits").deepCopy();
        invalid.add("revision", settings.get("revision"));
        invalid.addProperty("perPlayer", "invalid");
        require(ScratchTest.admin(context, "save", null, invalid).has("error"), "Malformed settings were saved");
        var unchanged = ScratchTest.admin(context, "get", null, null);
        require(settings.get("revision").equals(unchanged.get("revision"))
                && settings.get("limits").equals(unchanged.get("limits")), unchanged);

        var allocated = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}");
        String lease = allocated.get("lease").getAsString();
        boolean destroyed = false;
        try {
            mcp.call("scratch", """
                    {"op":"write","lease":"%s","parts":[{"block":"diamond_block","from":[0,0,0]}]}
                    """.formatted(lease));
            scratchManage.set(TriState.FALSE);
            var other = new JsonObject();
            other.addProperty("owner", UUID.randomUUID().toString());
            var denied = ScratchTest.admin(context, "freeze", lease, other);
            require(!denied.get("allowed").getAsBoolean() && !denied.has("entries"), denied);
            require(!draft(context, lease).has("reason"), "Denied freeze changed the draft");

            ScratchTest.admin(context, "freeze", lease, null);
            var manual = draft(context, lease);
            require("owner_frozen".equals(manual.get("reason").getAsString())
                    && "owner".equals(manual.get("recovery").getAsString())
                    && manual.get("mayResume").getAsBoolean() && !manual.get("adminFrozen").getAsBoolean(), manual);
            require(!ScratchTest.admin(context, "resume", lease, null).has("error"), "Owner resume was denied");
            require(!draft(context, lease).has("reason"), "Manual freeze remained");

            scratchUse.set(TriState.FALSE);
            context.waitTicks(4);
            var revoked = draft(context, lease);
            require("access_revoked".equals(revoked.get("reason").getAsString())
                    && revoked.get("statusOnly").getAsBoolean() && !revoked.get("mayResume").getAsBoolean()
                    && !revoked.has("title") && !revoked.has("size") && !revoked.has("from") && !revoked.has("to")
                    && !revoked.has("blocks") && !revoked.has("snbt"), revoked);
            require(ScratchTest.admin(context, "resume", lease, null).has("error"), "Revoked draft resumed");

            scratchUse.set(TriState.DEFAULT);
            require("frozen".equals(draft(context, lease).get("state").getAsString()), "Grant silently resumed");
            require(!ScratchTest.admin(context, "resume", lease, null).has("error"), "Explicit resume was denied");
            require(!draft(context, lease).has("reason"), "Access freeze remained");

            scratchUse.set(TriState.FALSE);
            var cleared = ScratchTest.admin(context, "destroy", lease, null);
            require(cleared.getAsJsonArray("entries").asList().stream()
                    .noneMatch(row -> lease.equals(row.getAsJsonObject().get("lease").getAsString())), cleared);
            destroyed = true;
        } finally {
            scratchUse.set(TriState.DEFAULT);
            scratchManage.set(TriState.DEFAULT);
            if (!destroyed) {
                ScratchTest.admin(context, "destroy", lease, null);
            }
        }
    }

    static void run(ClientGameTestContext context, StdioClient mcp) {
        var right = new AtomicReference<>(TriState.TRUE);
        var configure = new AtomicReference<>(TriState.FALSE);
        var unavailable = new AtomicBoolean();
        var teleport = new AtomicReference<>(TriState.DEFAULT);
        var scratchManage = new AtomicReference<>(TriState.DEFAULT);
        var scratchUse = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT
                .register((source, node) -> switch (node) {
                    case "atelier.selection.manage" -> right.get();
                    case "atelier.selection.configure" -> {
                        if (unavailable.get()) {
                            throw new IllegalStateException("Selection configuration permission query failed");
                        }
                        yield configure.get();
                    }
                    case "atelier.selection.teleport" -> teleport.get();
                    case "atelier.scratch.manage" -> scratchManage.get();
                    case "atelier.scratch.use" -> scratchUse.get();
                    default -> TriState.DEFAULT;
                });

        scratchManagement(context, mcp, scratchManage, scratchUse);

        var id = context.computeOnClient(c -> c.player.getUUID());
        var restricted = request(context, "get", new JsonObject());
        require(!restricted.has("selectionLimit") && !restricted.has("code")
                && restricted.get("admin").getAsBoolean(), restricted);
        ConnectionScreenTest.openScratchAdvanced(context, false);
        context.runOnClient(c -> {
            require(ConnectionScreenTest.visibleButton(c, "atelier.scratch.perPlayer"),
                    "Denied selection configuration hid permitted scratch settings");
            ConnectionScreenTest.press(c, "atelier.selections");
            ConnectionScreenTest.press(c, "atelier.advanced");
            require(ConnectionScreenTest.visibleButton(c, "atelier.selection.reach")
                    && !ConnectionScreenTest.visibleButton(c, "atelier.management.limit"),
                    "Denied selection configuration leaked the quota or hid local reach");
            ConnectionScreenTest.press(c, "screen.atelier.close");
        });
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
            require(one.has("revision"), one);
            var staleSave = limit(context, initial, 2);
            require(staleSave.has("error") && staleSave.get("code").getAsString().equals("revision_conflict"),
                    staleSave);
            unavailable.set(true);
            var pending = limit(context, one, 2);
            require(!pending.get("allowed").getAsBoolean() && !pending.has("revision")
                    && !pending.has("selectionLimit") && pending.get("code").getAsString().equals("access_pending"),
                    pending);
            unavailable.set(false);
            var stillOne = request(context, "get", new JsonObject());
            require(stillOne.get("selectionLimit").equals(one.get("selectionLimit"))
                    && stillOne.get("revision").equals(one.get("revision")), stillOne);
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
            try {
                onPlayer(context, p -> TestAccess.deny(p, AxiomPermission.PLAYER_TELEPORT));
                var axiomDenied = request(context, "visit", job);
                require(axiomDenied.has("error") && axiomDenied.get("error").getAsString().equals("permission"),
                        axiomDenied);
                require(context.computeOnClient(c -> c.player.position().distanceTo(from) < 1),
                        "Axiom-denied visit teleported");
            } finally {
                onPlayer(context, p -> TestAccess.restore());
            }

            boolean flying = context.computeOnClient(c -> c.player.getAbilities().flying);
            try {
                onPlayer(context, p -> {
                    require(p.getAbilities().mayfly, "Expected a player with flight ability");
                    p.getAbilities().flying = true;
                    p.onUpdateAbilities();
                    p.teleportTo(from.x, from.y + 8, from.z);
                });
                context.waitFor(c -> c.player.getAbilities().flying && c.player.getY() > from.y + 6, 40);
                var airborne = context.computeOnClient(c -> c.player.position());
                var trip = request(context, "visit", job);
                require(trip.has("visited") && trip.get("visited").getAsBoolean(), trip);
                context.waitFor(c -> c.player.position().distanceTo(airborne) > 1, 40);
                require(context.computeOnClient(c -> c.player.getAbilities().flying), "Visit dropped active flight");
            } finally {
                onPlayer(context, p -> {
                    p.teleportTo(from.x, from.y, from.z);
                    p.getAbilities().flying = flying;
                    p.onUpdateAbilities();
                });
            }
            teleport.set(TriState.DEFAULT);
            var wrong = query.deepCopy();
            wrong.addProperty("owner", UUID.randomUUID().toString());
            require(request(context, "list", wrong).has("error"), "Offline owner");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, AtelierClient.session())));
            context.waitTicks(8);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.selections"));
            context.waitTicks(6);
            context.takeScreenshot("atelier-selection-settings");
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.advanced"));
            context.waitFor(c -> ConnectionScreenTest.visibleButton(c, "atelier.management.limit"), 160);
            context.takeScreenshot("atelier-selection-advanced");
            context.runOnClient(c -> c.screen.onClose());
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
            unavailable.set(false);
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
