package me.bluefunny.atelier.server;

import static me.bluefunny.atelier.server.ChestFixture.require;

import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.edit.BlockImage;
import me.bluefunny.atelier.edit.NativeBatch;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.PersistentSelections.Entry;
import me.bluefunny.atelier.server.PersistentSelections.Permission;
import me.bluefunny.atelier.survey.WorldSurvey;

/** The offline owner never logs into this world; the original host drives the registered manager. */
final class SelectionRestoreProbe {
    private static final String OFFLINE_NAME = "OfflineBuilder";
    private static final String HOST_REGION = "Rejoined host selection";
    private static final String RENAMED_WRITE = "Changed saved Write span";
    private static final int TEMP = 10;
    private static final int HOST = 11;

    private enum Region {
        WRITE("Write span", 0, 4, false, false, Permission.WRITE),
        READ("Read span", 2, 5, false, false, Permission.READ),
        DENY("Deny span", 3, 6, false, false, Permission.DENY),
        PERSONAL_READ("Personal read", 7, 7, true, false, Permission.READ),
        PERSONAL_DENY("Personal deny", 8, 8, true, false, Permission.DENY),
        ADOPTED("Adopted deny", 9, 9, true, true, Permission.DENY);

        private final String name;
        private final int from;
        private final int to;
        private final boolean ai;
        private final boolean adopted;
        private final Permission permission;

        Region(String name, int from, int to, boolean ai, boolean adopted, Permission permission) {
            this.name = name;
            this.from = from;
            this.to = to;
            this.ai = ai;
            this.adopted = adopted;
            this.permission = permission;
        }
    }

    private final UUID offlineOwner = UUID.randomUUID();
    private final EnumMap<Region, UUID> keys = new EnumMap<>(Region.class);
    private final JsonObject expected = new JsonObject();
    private final JsonObject expectedHost = new JsonObject();
    private BlockPos origin;
    private UUID host;
    private String hostName;
    private JsonObject oldDeny;

    CompletableFuture<JsonObject> prepare(ServerLevel level, ServerPlayer player, BlockPos chest) {
        // Stay within the fixture's loaded column, clear of every chest and its companion.
        origin = chest.offset(-13, 24, 5);
        host = player.getUUID();
        hostName = player.getGameProfile().getName();
        require(!offlineOwner.equals(host) && level.getServer().getPlayerList().getPlayer(offlineOwner) == null,
                "Expected the selection fixture owner to be offline");
        for (var region : Region.values()) {
            var key = UUID.randomUUID();
            keys.put(region, key);
            expected.add(key.toString(), new Entry(at(region.from), at(region.to), region.from != region.to,
                    0, region.name, region.ordinal(), region.ai, region.adopted, region.permission).encode());
        }
        // The same saved key can belong to another owner; the original host has unrelated state at that key.
        expectedHost.add(key(Region.DENY), new Entry(at(HOST), at(HOST), false, 0, HOST_REGION, 0,
                false, false, Permission.READ).encode());
        var data = PersistentSelections.get(level);
        require(data.replace(offlineOwner, OFFLINE_NAME, new JsonObject(), expected)
                && data.replace(host, hostName, new JsonObject(), expectedHost), "Could not save selection fixtures");
        SelectionAccess.refresh(level);
        return request("list", offlineOwner, true, null);
    }

    void beforeRestart(ServerLevel level, ServerPlayer player, JsonObject list) {
        oldDeny = row(list, Region.DENY.name);
        var temporary = new JsonObject();
        var hidden = new JsonArray();
        hidden.add(Values.box(BlockBox.of(at(TEMP))));
        temporary.add("private", hidden);
        SelectionAccess.install(level, host, temporary);
        expect(level, player, TEMP, Permission.DENY, Permission.DENY);
        expect(level, player, 9, Permission.DENY, Permission.DENY);
    }

    CompletableFuture<JsonObject> afterRestart(ServerLevel level, ServerPlayer player) {
        require(level.getServer().getPlayerList().getPlayer(offlineOwner) == null,
                "Fixture owner unexpectedly logged in on restart");
        // Before touching the saved data or issuing any management query, use the policy loaded by the server.
        expect(level, player, 0, Permission.WRITE, Permission.WRITE);
        expect(level, player, 2, Permission.READ, Permission.READ);
        expect(level, player, 3, Permission.DENY, Permission.DENY);
        expect(level, player, 6, Permission.DENY, Permission.DENY);
        expect(level, player, 7, Permission.WRITE, Permission.READ);
        expect(level, player, 8, Permission.WRITE, Permission.DENY);
        expect(level, player, 9, Permission.DENY, Permission.DENY);
        expect(level, player, TEMP, Permission.WRITE, Permission.WRITE);
        expect(level, player, HOST, Permission.READ, Permission.READ);

        var data = PersistentSelections.get(level);
        require(expected.equals(data.entries(offlineOwner)) && expectedHost.equals(data.entries(host))
                && OFFLINE_NAME.equals(data.ownerName(offlineOwner)) && hostName.equals(data.ownerName(host)),
                "Restart did not restore the saved owners, source, bounds and permissions");
        var renamed = checkOfflineViewInvalidation(player, data);

        return request("players", null, false, null).thenCompose(players -> {
            require(Values.flag(players, "allowed", false), "Original host cannot manage selections: " + players);
            playerRow(players, offlineOwner, OFFLINE_NAME, false);
            playerRow(players, host, hostName, true);
            return request("list", offlineOwner, true, null);
        }).thenCompose(list -> {
            var deny = row(list, Region.DENY.name);
            require(list.getAsJsonArray("entries").size() == Region.values().length
                    && !Values.flag(list, "online", true),
                    "Offline list did not recover all saved selections: " + list);
            for (var region : Region.values()) {
                String name = region == Region.WRITE ? RENAMED_WRITE : region.name;
                var entry = row(list, name);
                var saved = renamed.getAsJsonObject(key(region));
                require(key(region).equals(Values.required(entry, "key")) && Values.flag(entry, "offline", false)
                        && Values.flag(entry, "persistent", false) && !Values.flag(entry, "locked", true)
                        && saved.entrySet().stream()
                                .allMatch(field -> field.getValue().equals(entry.get(field.getKey()))),
                        "Wrong offline selection row: " + entry);
            }
            return request("inspect", offlineOwner, true, deny).thenCompose(detail -> {
                require(!Values.flag(detail, "online", true) && deny.equals(detail.get("entry"))
                        && detail.getAsJsonArray("tree").isEmpty(), "Wrong offline inspection: " + detail);
                return forbidOfflineEdits(deny);
            }).thenCompose(ignored -> request("remove", offlineOwner, true, oldDeny))
                    .thenCompose(reply -> {
                        rejected(reply, false, "changed");
                        return checkRejoinedHost(deny);
                    }).thenCompose(ignored -> remove(deny));
        });
    }

    private JsonObject checkOfflineViewInvalidation(ServerPlayer player, PersistentSelections data) {
        // Use the real manager on the server thread to exercise its join hook without a second client.
        var manager = new ManagementServer();
        var listed = manager.handle(player, arguments("list", offlineOwner, true, null)).join();
        var write = row(listed, Region.WRITE.name);
        var deny = row(listed, Region.DENY.name);
        // Change only a saved label; this deliberately requires no mask refresh.
        var renamed = expected.deepCopy();
        renamed.getAsJsonObject(key(Region.WRITE)).addProperty("name", RENAMED_WRITE);
        require(data.replace(offlineOwner, OFFLINE_NAME, expected, renamed), "Could not revise saved write row");
        rejected(manager.handle(player, arguments("remove", offlineOwner, true, write)).join(), false, "changed");
        var detail = manager.handle(player, arguments("inspect", offlineOwner, true, deny)).join();
        require(deny.equals(detail.get("entry")), "Offline row was already invalid before join: " + detail);
        manager.joined(offlineOwner);
        rejected(manager.handle(player, arguments("remove", offlineOwner, true, deny)).join(), false, "changed");
        return renamed;
    }

    private CompletableFuture<Void> forbidOfflineEdits(JsonObject deny) {
        return CompletableFuture.allOf(List.of("visit", "rename", "permission").stream().map(op -> {
            var args = arguments(op, offlineOwner, true, deny);
            if (op.equals("rename")) {
                args.addProperty("value", "Forbidden rename");
            } else if (op.equals("permission")) {
                args.addProperty("value", Permission.WRITE.name());
            }
            return request(args).thenAccept(reply -> rejected(reply, false, null));
        }).toArray(CompletableFuture<?>[]::new));
    }

    private CompletableFuture<Void> checkRejoinedHost(JsonObject offlineRow) {
        return request("list", host, false, null).thenCompose(before -> {
            checkUnlockedHost(before);
            return request("remove", host, true, oldDeny).thenCompose(reply -> {
                rejected(reply, true, null);
                return request("remove", host, false, offlineRow);
            }).thenCompose(reply -> {
                rejected(reply, true, null);
                return request("list", host, false, null);
            }).thenAccept(after -> require(before.equals(after), "Offline replay changed online state: " + after));
        });
    }

    private CompletableFuture<JsonObject> remove(JsonObject deny) {
        return request("remove", offlineOwner, true, deny).thenCompose(reply -> {
            require(!Values.flag(reply, "online", true) && Values.flag(reply, "changed", false),
                    "Offline protected selection was not removed: " + reply);
            return request("list", offlineOwner, true, null);
        }).thenCompose(list -> {
            var rows = list.getAsJsonArray("entries");
            require(!Values.flag(list, "online", true) && rows.size() == Region.values().length - 1
                    && rows.asList().stream().map(item -> item.getAsJsonObject())
                            .noneMatch(row -> key(Region.DENY).equals(Values.required(row, "key"))
                                    || Values.flag(row, "locked", true)),
                    "Offline removal retained its row or created a lock: " + list);
            return request("list", host, false, null);
        }).thenApply(online -> {
            checkUnlockedHost(online);
            return online;
        });
    }

    private void checkUnlockedHost(JsonObject list) {
        var restored = row(list, HOST_REGION);
        var saved = expectedHost.getAsJsonObject(key(Region.DENY));
        require(Values.flag(list, "online", false) && list.getAsJsonArray("entries").size() == 1
                && Values.flag(restored, "persistent", false) && !Values.flag(restored, "locked", true)
                && "idle".equals(Values.text(restored, "activity", ""))
                && saved.get("permission").equals(restored.get("permission"))
                && saved.get("from").equals(restored.get("from")) && saved.get("to").equals(restored.get("to")),
                "Rejoined host should have only the original unlocked selection: " + list);
    }

    void deleted(ServerLevel level, ServerPlayer player) {
        var data = PersistentSelections.get(level);
        var remaining = expected.deepCopy();
        remaining.remove(key(Region.DENY));
        remaining.getAsJsonObject(key(Region.WRITE)).addProperty("name", RENAMED_WRITE);
        require(remaining.equals(data.entries(offlineOwner)) && expectedHost.equals(data.entries(host)),
                "Removal altered other selections");
        expect(level, player, 3, Permission.READ, Permission.READ);
        expect(level, player, 6, Permission.WRITE, Permission.WRITE);
        expect(level, player, 7, Permission.WRITE, Permission.READ);
        expect(level, player, 8, Permission.WRITE, Permission.DENY);
        expect(level, player, 9, Permission.DENY, Permission.DENY);
    }

    private void expect(ServerLevel level, ServerPlayer player, int offset, Permission actualHost, Permission owner) {
        var pos = at(offset);
        var edits = List.of(new NativeBatch.Edit(pos, ChestFixture.observe(level, pos),
                BlockImage.of(Blocks.STONE.defaultBlockState())));
        var box = BlockBox.of(pos);
        try {
            WorldSurvey.checkRegion(player, box);
            require(actualHost != Permission.DENY, "Host read bypassed a denied selection at " + pos);
        } catch (IllegalArgumentException denied) {
            require(actualHost == Permission.DENY && denied.getMessage().startsWith("Private selection."),
                    "Unexpected build-survey access at " + pos + ": " + denied);
        }
        expect(SelectionAccess.current(player), pos, edits, actualHost);
        expect(SelectionAccess.current(level, offlineOwner), pos, edits, owner);
    }

    private static void expect(SelectionAccess access, BlockPos pos, List<NativeBatch.Edit> edits,
            Permission expected) {
        require(access.hiddenCell(pos) == (expected == Permission.DENY)
                && access.restricted(edits) == (expected != Permission.WRITE),
                "Expected " + expected + " selection access at " + pos + ", got " + access);
    }

    private BlockPos at(int x) {
        return origin.offset(x, 0, 0);
    }

    private String key(Region region) {
        return keys.get(region).toString();
    }

    private static void playerRow(JsonObject list, UUID id, String name, boolean online) {
        require(list.getAsJsonArray("players").asList().stream().map(item -> item.getAsJsonObject()).anyMatch(
                player -> id.toString().equals(Values.required(player, "id"))
                        && name.equals(Values.required(player, "name")) && player.has("online")
                        && Values.flag(player, "online", !online) == online),
                "Owner missing or wrong status: " + list);
    }

    private static JsonObject row(JsonObject list, String name) {
        require(list.has("entries"), "Selection list unavailable: " + list);
        return list.getAsJsonArray("entries").asList().stream().map(item -> item.getAsJsonObject())
                .filter(entry -> name.equals(Values.text(entry, "name", ""))).findFirst()
                .orElseThrow(() -> new AssertionError("Missing selection " + name + ": " + list));
    }

    private static void rejected(JsonObject reply, boolean online, String reason) {
        require(Values.flag(reply, "online", !online) == online && reply.has("error")
                && (reason == null || reason.equals(Values.text(reply, "error", "")))
                && !Values.flag(reply, "changed", false), "Unexpected management result: " + reply);
    }

    private static JsonObject arguments(String op, UUID owner, boolean offline, JsonObject expected) {
        var args = new JsonObject();
        args.addProperty("op", op);
        if (owner != null) {
            args.addProperty("owner", owner.toString());
            args.addProperty("offline", offline);
        }
        if (op.equals("list")) {
            args.addProperty("size", 16);
        }
        if (expected != null) {
            args.add("expected", expected);
        }
        return args;
    }

    private static CompletableFuture<JsonObject> request(String op, UUID owner, boolean offline, JsonObject expected) {
        return request(arguments(op, owner, offline, expected));
    }

    private static CompletableFuture<JsonObject> request(JsonObject args) {
        return CompletableFuture.supplyAsync(() -> AtelierClient.management(args), Minecraft.getInstance())
                .thenCompose(reply -> reply);
    }
}
