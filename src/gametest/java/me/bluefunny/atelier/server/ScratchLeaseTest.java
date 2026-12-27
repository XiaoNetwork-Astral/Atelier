package me.bluefunny.atelier.server;

import java.util.UUID;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.protocol.Values;

public final class ScratchLeaseTest {
    private ScratchLeaseTest() {
    }

    public static void owners(ServerPlayer player) {
        var space = new ScratchSpace();
        var server = player.getServer();
        var otherId = UUID.randomUUID();
        var first = space.world(player);
        try {
            var second = space.world(server, otherId);
            if (first == second || first.dimension() == second.dimension() || first != space.world(player)
                    || second != space.world(server, otherId) || !first.noSave() || !second.noSave()) {
                throw new AssertionError("Shared or persistent scratch level");
            }

            first.fault("test", new IllegalArgumentException());
            if (second.failed() || !first.failed()) {
                throw new AssertionError("Cross-owner fault");
            }
        } finally {
            space.leave(null);
        }

        try {
            var restarted = space.world(player);
            if (restarted.dimension() == first.dimension() || restarted.failed()) {
                throw new AssertionError("Reused temporary world");
            }

            System.out.println(
                    "Atelier NBT: distinct private dimensions per UUID, owner-local fault and fresh restart passed");
        } finally {
            space.leave(null);
        }
    }

    public static void run(ServerPlayer player) {
        var space = new ScratchSpace();
        var original = space.manage(player, new JsonObject()).getAsJsonObject("limits");
        try {
            renewal(space, player, original.deepCopy());
            expiry(space, player, original.deepCopy());
            space.leave(null);
            capacity(space, player, original.deepCopy());
        } finally {
            try {
                save(space, player, original);
            } finally {
                space.leave(null);
            }
        }
    }

    private static void renewal(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        var world = player.level().getServer().overworld();
        long now = world.getGameTime();
        var request = new JsonObject();
        request.addProperty("conversation", "renewal");
        request.addProperty("op", "allocate");
        request.addProperty("preset", "small");

        limits.addProperty("perPlayer", 1);
        limits.addProperty("lifetimeMinutes", 1);
        save(space, player, limits);
        var first = space.call(player, site, request).join();
        limits.addProperty("lifetimeMinutes", 10);
        save(space, player, limits);
        var second = space.call(player, site, request).join();
        if (first.get("leaseTicks").getAsLong() != 1200 || !second.get("queued").getAsBoolean()) {
            throw new AssertionError("Expected one short lease and one waiter");
        }

        var list = new JsonObject();
        list.addProperty("op", "list");
        space.advance(world, now + 1200);
        var live = space.manage(player, list).getAsJsonArray("entries");
        if (live.size() != 1 || !live.get(0).getAsJsonObject().get("lease").equals(second.get("lease"))
                || !live.get(0).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("The first waiting lease was not promoted: " + live);
        }

        space.advance(world, now + 13199);
        if (space.manage(player, list).getAsJsonArray("entries").size() != 1) {
            throw new AssertionError("The wait consumed part of the assigned lifetime");
        }
        space.advance(world, now + 13200);
        if (!space.manage(player, list).getAsJsonArray("entries").isEmpty()) {
            throw new AssertionError("The promoted lease survived its second deadline");
        }
    }

    private static void expiry(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        // Use the real server player and a separate set of leases. Advance this set only.
        var server = player.level().getServer();
        var world = server.overworld();
        long now = world.getGameTime();
        limits.addProperty("perPlayer", 1);
        limits.addProperty("lifetimeMinutes", 10);
        save(space, player, limits);
        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.add("size", Values.point(new BlockPos(1, 1, 1)));
        request.addProperty("conversation", "expiry");
        request.addProperty("operator", 42);
        var site = new Worksite(player);
        var first = space.call(player, site, request).join();
        var second = space.call(player, site, request).join();
        if (!second.get("queued").getAsBoolean() || second.get("leaseTicks").getAsLong() != 12000) {
            throw new AssertionError("Missing queued lease or wrong deadline: " + second);
        }

        reject(space, player, site, request, "queue full");

        var run = new JsonObject();
        run.addProperty("op", "run");
        run.add("lease", first.get("lease"));
        run.addProperty("conversation", "unrelated");
        run.addProperty("operator", 1);
        run.addProperty("ticks", 100);
        try {
            space.call(player, site, run);
            throw new AssertionError("Another session started a trial");
        } catch (IllegalArgumentException expected) {
            if (!"Invalid lease".equals(expected.getMessage())) {
                throw expected;
            }
        }

        run.addProperty("conversation", "expiry");
        var pending = space.call(player, site, run);
        var freeze = new JsonObject();
        freeze.addProperty("op", "freeze");
        freeze.add("lease", second.get("lease"));
        space.manage(player, freeze);

        limits.addProperty("perPlayer", 0);
        save(space, player, limits);
        var list = new JsonObject();
        list.addProperty("op", "list");
        space.advance(world, now + 11999);
        var entries = space.manage(player, list).getAsJsonArray("entries");
        if (pending.isDone() || entries.size() != 2
                || !"running".equals(Values.required(entries.get(0).getAsJsonObject(), "state"))
                || !"frozen".equals(Values.required(entries.get(1).getAsJsonObject(), "state"))
                || entries.get(1).getAsJsonObject().get("allocated").getAsBoolean()) {
            throw new AssertionError("A lease changed before its deadline: " + entries);
        }

        space.advance(world, now + 12000);
        if (!space.manage(player, list).getAsJsonArray("entries").isEmpty()
                || !pending.isDone() || !"Lease closed".equals(Values.required(pending.join(), "halted"))) {
            throw new AssertionError("Expiry did not reclaim both leases and finish the pending call");
        }
    }

    private static void capacity(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var site = new Worksite(player);
        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.addProperty("preset", "small");
        limits.addProperty("perPlayer", 20);
        limits.addProperty("requestsPer100Ticks", 20);
        save(space, player, limits);
        for (int i = 0; i < 20; i++) {
            request.addProperty("conversation", "first-" + i);
            var result = space.call(player, site, request).join();
            if (result.get("queued").getAsBoolean()) {
                throw new AssertionError("A plot was available: " + result);
            }
        }

        request.addProperty("conversation", "extra");
        reject(space, player, site, request, "request rate");
        limits.addProperty("requestsPer100Ticks", 100);
        save(space, player, limits);
        for (int i = 0; i < 20; i++) {
            request.addProperty("conversation", "second-" + i);
            var result = space.call(player, site, request).join();
            if (!result.get("queued").getAsBoolean() || !"waiting_space".equals(Values.required(result, "state"))) {
                throw new AssertionError("Missing queue status: " + result);
            }
        }

        reject(space, player, site, request, "queue full");
        var list = new JsonObject();
        list.addProperty("op", "list");
        var entries = space.manage(player, list).getAsJsonArray("entries");
        if (entries.size() != 40) {
            throw new AssertionError("Expected 20 plots and 20 waiting leases: " + entries.size());
        }

        var visit = new JsonObject();
        visit.addProperty("op", "visit");
        visit.add("lease", entries.get(20).getAsJsonObject().get("lease"));
        try {
            space.manage(player, visit);
            throw new AssertionError("Visited a queued draft");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("Waiting for scratch space")) {
                throw expected;
            }
        }
        limits.addProperty("requestsPer100Ticks", 20);
        save(space, player, limits);
        space.leave(player.getUUID());
        reject(space, player, site, request, "request rate");
        System.out.println("Atelier scratch: 20 active, 20 queued, reconnect rate and visit guard passed");
    }

    private static void reject(ScratchSpace space, ServerPlayer player, Worksite site, JsonObject request,
            String reason) {
        try {
            space.call(player, site, request).join();
            throw new AssertionError("Expected rejection for " + reason);
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains(reason)) {
                throw expected;
            }
        }
    }

    private static void save(ScratchSpace space, ServerPlayer player, JsonObject limits) {
        var request = limits.deepCopy();
        request.addProperty("op", "save");
        request.add("revision", space.manage(player, new JsonObject()).get("revision"));
        space.manage(player, request);
    }
}
