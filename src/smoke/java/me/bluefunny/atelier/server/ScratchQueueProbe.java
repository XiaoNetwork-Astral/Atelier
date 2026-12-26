package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.server.level.ServerPlayer;

/** Run against two connected players and a single shared lease slot in the disposable peer world. */
public final class ScratchQueueProbe {
    private static ServerPlayer waiting;
    private static boolean allowed;

    private ScratchQueueProbe() {
    }

    public static Boolean access(ServerPlayer player) {
        if (waiting == null || player != waiting) {
            return null;
        }
        return allowed;
    }

    public static void check(ServerPlayer builder, ServerPlayer observer) {
        var space = new ScratchSpace();
        waiting = observer;
        try {
            resume(space, builder, observer, false);
            resume(space, builder, observer, true);
            LoggerFactory.getLogger("AtelierPortServer").info("Scratch queue permission recovery passed");
        } finally {
            waiting = null;
            space.leave(null);
        }
    }

    private static void resume(ScratchSpace space, ServerPlayer builder, ServerPlayer observer, boolean poll) {
        allowed = true;
        var first = call(space, builder, "allocate", null);
        expect(first, "ready");
        var earlier = call(space, observer, "allocate", null);
        expect(earlier, "waiting_space");

        allowed = false;
        call(space, builder, "release", first);
        if (ScratchSpace.canUse(observer)) {
            throw new AssertionError("Expected the queued player's permission to be suspended");
        }

        var list = new JsonObject();
        list.addProperty("op", "list");
        var entry = space.manage(observer, list).getAsJsonArray("entries").get(0).getAsJsonObject();
        if (entry.get("allocated").getAsBoolean()) {
            throw new AssertionError("The suspended player received a slot");
        }

        allowed = true;
        if (poll) {
            expect(call(space, observer, "read", earlier), "ready");
        }
        var later = call(space, builder, "allocate", null);
        expect(later, "waiting_space");
        expect(call(space, observer, "read", earlier), "ready");
        call(space, observer, "release", earlier);
        expect(call(space, builder, "read", later), "ready");
        call(space, builder, "release", later);
    }

    private static JsonObject call(ScratchSpace space, ServerPlayer player, String operation, JsonObject lease) {
        var request = new JsonObject();
        request.addProperty("conversation", "queue");
        request.addProperty("op", operation);
        if (lease == null) {
            request.addProperty("preset", "small");
        } else {
            request.add("lease", lease.get("lease"));
        }

        return space.call(player, null, request).join();
    }

    private static void expect(JsonObject lease, String expected) {
        if (!expected.equals(lease.get("state").getAsString())) {
            throw new AssertionError("Expected " + expected + ", received " + lease);
        }
    }
}
