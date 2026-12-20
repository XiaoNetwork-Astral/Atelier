package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import me.bluefunny.atelier.protocol.Values;

public final class ScratchLeaseTest {
    private ScratchLeaseTest() {
    }

    public static void run(ServerPlayer player) {
        // Use the real server player and a separate set of leases. Advance this set only.
        var server = player.level().getServer();
        var world = server.getLevel(ScratchSpace.KEY);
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
            if (entries.size() != 1 || !"ready".equals(Values.required(entries.get(0).getAsJsonObject(), "state")))
                throw new AssertionError("Active lease under reduced quota expired early: " + entries);
            space.advance(world, now + 6000);
            if (!space.manage(player, list).getAsJsonArray("entries").isEmpty())
                throw new AssertionError("Active lease under reduced quota did not expire");
        } finally {
            current.addProperty("op", "save");
            current.add("revision", suspended.get("revision"));
            space.manage(player, current);
            space.leave(null);
        }
    }
}
