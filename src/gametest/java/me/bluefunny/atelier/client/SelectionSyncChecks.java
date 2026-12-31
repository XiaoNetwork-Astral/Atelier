package me.bluefunny.atelier.client;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonObject;

import me.bluefunny.atelier.client.ui.AtelierScreen.Line;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;

/** Real owner requests and administrative commands on either side of a dedicated-server reconnect. */
public final class SelectionSyncChecks {
    private static final String NAME = "Portal check";
    private static final String HOME = "minecraft:overworld";
    private static final String REMOTE = "minecraft:the_nether";
    private static Line expired;

    private SelectionSyncChecks() {
    }

    private static void require(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static CompletableFuture<JsonObject> read(String dimension) {
        var request = new JsonObject();
        request.addProperty("dimension", dimension);
        request.addProperty("persistent", true);
        return AtelierClient.ADMIN.call("selection_masks", request).thenApply(reply -> {
            require(dimension.equals(Values.text(reply, "dimension", "")) && reply.has("persistent"), reply);
            return reply.getAsJsonObject("persistent");
        });
    }

    private static JsonObject entry(JsonObject entries, String permission) {
        var rows = entries.entrySet().stream().map(e -> e.getValue().getAsJsonObject())
                .filter(row -> NAME.equals(Values.required(row, "name"))).toList();
        require(rows.size() == 1 && permission.equals(Values.required(rows.getFirst(), "permission")), rows);
        return rows.getFirst();
    }

    private static Line receipt(AtelierSession session, Anchors.Anchor anchor) {
        return new Line("", anchor.name(), "expired", false, anchor.id(), 0, true, null, false, "",
                session.persistenceReceipt(UUID.randomUUID(), anchor));
    }

    public static Runnable checkAfterExit() {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var anchor = anchors.entries().stream().filter(a -> anchors.persistent(a) && anchors.readOnly(a))
                .findFirst().orElseThrow();
        var card = receipt(session, anchor);
        var displayed = session.persistenceStatus();
        require(displayed != null && displayed.keptReadOnly(card), "No live receipt before leaving the world");
        return () -> require(!displayed.keptReadOnly(card),
                "An open chat layout retained the disconnected world's confirmed selection");
    }

    public static CompletableFuture<Void> prepare() {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        return session.accessReady().thenCompose(ignored -> {
            require(session.persistenceStatus() == null, "A fresh world carried another world's kept selection");
            require(anchors.add(SelectionRestrictionChecks.POINT), "Create restriction probe");
            int id = anchors.lastId();
            require(anchors.rename(anchors.find(id), NAME), "Name restriction probe");
            var a = anchors.find(id);
            anchors.permission(a, Anchors.Permission.READ);
            require(anchors.setPersistent(a, true), "Persist restriction probe");
            return session.accessReady().thenCompose(done -> read(HOME)).thenCompose(before -> {
                entry(before, "READ");
                expired = receipt(session, a);
                var displayed = session.persistenceStatus();
                require(displayed != null && displayed.keptReadOnly(expired),
                        "An expired card failed to reflect its confirmed selection");
                anchors.permission(a, Anchors.Permission.WRITE);
                return dropReply(session);
            }).thenCompose(saved -> {
                entry(saved, "WRITE");
                anchors.permission(a, Anchors.Permission.READ);
                return session.accessReady();
            }).thenCompose(done -> read(HOME)).thenCompose(reversed -> {
                entry(reversed, "READ");
                // Lose another receipt, this time without a subsequent owner gesture to repair the queue.
                anchors.permission(a, Anchors.Permission.WRITE);
                return session.accessReady();
            }).thenCompose(done -> {
                anchors.permission(a, Anchors.Permission.READ);
                return dropReply(session);
            });
        }).thenCompose(saved -> {
            var remote = entry(saved, "READ").deepCopy();
            remote.addProperty("permission", "DENY");
            return read(REMOTE).thenCompose(previous -> {
                var next = previous.deepCopy();
                next.add(UUID.randomUUID().toString(), remote);
                var update = new JsonObject();
                update.addProperty("dimension", REMOTE);
                update.add("expected", previous);
                update.add("persistent", next);
                return AtelierClient.ADMIN.call("selection_access", update);
            });
        }).thenAccept(reply -> require(Values.flag(reply, "applied", false), reply));
    }

    private static CompletableFuture<JsonObject> dropReply(AtelierSession session) {
        var lost = session.accessReady();
        require(!lost.isDone(), "Expected a write in flight");
        // Drop the local receiver after sending, without disconnecting the player or canceling the save.
        AtelierClient.ADMIN.disconnect();
        require(lost.isCompletedExceptionally(), "Expected an unconfirmed save");
        return read(HOME);
    }

    public static CompletableFuture<Void> checkConflictingSnapshot(UUID owner) {
        return read(HOME).thenCompose(saved -> {
            var concurrent = saved.deepCopy();
            entry(concurrent, "READ").addProperty("name", "Concurrent title");
            return replaceHome(saved, concurrent).thenCompose(ignored -> command(owner, "list", null, 0))
                    .thenCompose(reply -> {
                        require(reply.has("error") && !reply.has("entries"), reply);
                        return read(HOME);
                    }).thenCompose(current -> {
                        require(concurrent.equals(current), "A list overwrote a conflicting selection");
                        return replaceHome(concurrent, saved);
                    });
        });
    }

    private static CompletableFuture<Void> replaceHome(JsonObject expected, JsonObject next) {
        var update = AtelierClient.session().anchors().restrictions(HOME);
        update.add("expected", expected);
        update.add("persistent", next);
        return AtelierClient.ADMIN.call("selection_access", update)
                .thenAccept(reply -> require(Values.flag(reply, "applied", false), reply));
    }

    public static CompletableFuture<Void> queryUnconfirmed(UUID owner) {
        return command(owner, "list", null, 0).thenCompose(result -> {
            var one = listed(result, 0);
            return command(owner, "list", null, 1).thenAccept(reply -> {
                var two = listed(reply, 1);
                var home = HOME.equals(Values.required(one, "dimension")) ? one : two;
                require(HOME.equals(Values.required(home, "dimension"))
                        && "READ".equals(Values.required(home, "permission")), home);
            });
        });
    }

    public static CompletableFuture<Void> rejoined() {
        var session = AtelierClient.session();
        return session.accessReady().thenRun(() -> {
            var anchors = session.anchors();
            var rows = anchors.managed().stream().filter(a -> NAME.equals(a.name())).toList();
            require(rows.size() == 1 && HOME.equals(rows.getFirst().dimension()) && anchors.persistent(rows.getFirst())
                    && anchors.readOnly(rows.getFirst())
                    && SelectionRestrictionChecks.POINT.equals(rows.getFirst().from()),
                    "Reconnection must restore the read-only home row before visiting the Nether: " + rows);
            var current = session.persistenceStatus();
            require(current != null && current.keptReadOnly(expired),
                    "The same server's reloaded selection did not match its archived receipt");
            expired = null;
        });
    }

    private static CompletableFuture<JsonObject> command(UUID owner, String op, JsonObject expected, int page) {
        var args = new JsonObject();
        args.addProperty("op", op);
        args.addProperty("owner", owner.toString());
        if (expected == null) {
            args.addProperty("page", page);
            args.addProperty("size", 1);
            args.addProperty("search", NAME);
        } else {
            args.add("expected", expected);
            if (op.equals("rename")) {
                args.addProperty("value", "Portal renamed");
            }
        }
        return AtelierClient.management(args);
    }

    private static JsonObject listed(JsonObject reply, int page) {
        require(Values.flag(reply, "online", false) && reply.get("page").getAsInt() == page
                && reply.get("pages").getAsInt() == 2 && reply.getAsJsonArray("entries").size() == 1, reply);
        var row = reply.getAsJsonArray("entries").get(0).getAsJsonObject();
        require(NAME.equals(Values.required(row, "name")) && Values.flag(row, "persistent", false), row);
        return row;
    }

    public static CompletableFuture<Void> manage(UUID owner) {
        return command(owner, "list", null, 0).thenCompose(first -> {
            var one = listed(first, 0);
            return command(owner, "list", null, 1).thenCompose(second -> {
                var two = listed(second, 1);
                var home = HOME.equals(Values.required(one, "dimension")) ? one : two;
                var remote = home == one ? two : one;
                require(HOME.equals(Values.required(home, "dimension"))
                        && "READ".equals(Values.required(home, "permission"))
                        && REMOTE.equals(Values.required(remote, "dimension"))
                        && "DENY".equals(Values.required(remote, "permission"))
                        && !home.get("id").equals(remote.get("id")),
                        "Missing or duplicated managed dimension: " + one + " / " + two);
                return deleteRemote(owner, remote).thenCompose(done -> command(owner, "remove", home, 0));
            });
        }).thenAccept(reply -> require(Values.flag(reply, "changed", false), reply));
    }

    public static CompletableFuture<Void> removed() {
        return read(HOME).thenCombine(read(REMOTE), (home, remote) -> {
            for (var saved : List.of(home, remote)) {
                require(saved.entrySet().stream().noneMatch(e -> Values.required(e.getValue().getAsJsonObject(), "name")
                        .startsWith("Portal ")), saved);
            }
            return null;
        });
    }

    private static CompletableFuture<Void> deleteRemote(UUID owner, JsonObject before) {
        return command(owner, "inspect", before, 0).thenCompose(detail -> {
            require(before.equals(detail.get("entry")), detail);
            return command(owner, "rename", before, 0);
        }).thenCompose(rename -> {
            require(Values.flag(rename, "changed", false), rename);
            var latest = rename.getAsJsonObject("entry");
            require("Portal renamed".equals(Values.required(latest, "name")), latest);
            return command(owner, "remove", before, 0).thenCompose(stale -> {
                require("changed".equals(Values.text(stale, "error", "")), stale);
                return command(owner, "remove", latest, 0);
            });
        }).thenAccept(reply -> require(Values.flag(reply, "changed", false), reply));
    }
}
