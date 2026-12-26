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
        // Use the real server player and a separate set of leases. Advance this set only.
        var server = player.level().getServer();
        var world = server.overworld();
        long now = server.getTickCount();
        var space = new ScratchSpace();
        var request = new JsonObject();
        request.addProperty("op", "allocate");
        request.add("size", Values.point(new BlockPos(1, 1, 1)));
        request.addProperty("conversation", "expiry");
        space.call(player, new Worksite(player), request).join();
        var config = space.manage(player, new JsonObject());
        var current = config.getAsJsonObject("limits");
        var save = current.deepCopy();
        save.addProperty("op", "save");
        save.add("revision", config.get("revision"));
        save.addProperty("maxAreas", 0);
        var suspended = space.manage(player, save);

        try {
            var list = new JsonObject();
            list.addProperty("op", "list");
            space.advance(world, now + 5999);
            var entries = space.manage(player, list).getAsJsonArray("entries");
            if (entries.size() != 1 || !"ready".equals(Values.required(entries.get(0).getAsJsonObject(), "state"))) {
                throw new AssertionError("Active lease under reduced quota expired early: " + entries);
            }

            space.advance(world, now + 6000);
            if (!space.manage(player, list).getAsJsonArray("entries").isEmpty()) {
                throw new AssertionError("Active lease under reduced quota did not expire");
            }
        } finally {
            current.addProperty("op", "save");
            current.add("revision", suspended.get("revision"));
            space.manage(player, current);
            space.leave(null);
        }
    }
}
