package me.bluefunny.atelier.server;

import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.server.level.ServerPlayer;

/** Both connected players have a single plot and waiting slot. Ignore the legacy global limit of one. */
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
            expire(space, builder, observer);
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
        var current = call(space, observer, "allocate", null);
        expect(current, "ready");
        if (space.world(builder) == space.world(observer)) {
            throw new AssertionError("Players shared a private draft dimension");
        }
        // Even an identical session string and a valid lease cannot cross the UUID boundary.
        try {
            call(space, observer, "release", first);
            throw new AssertionError("Another player released the builder's draft");
        } catch (IllegalArgumentException expected) {
            if (!"Invalid lease".equals(expected.getMessage())) {
                throw expected;
            }
        }
        var earlier = call(space, observer, "allocate", null);
        expect(earlier, "waiting_space");

        allowed = false;
        var destroy = new JsonObject();
        destroy.addProperty("op", "destroy");
        destroy.add("lease", current.get("lease"));
        var list = space.manage(observer, destroy).getAsJsonArray("entries");
        if (ScratchSpace.canUse(observer) || list.size() != 1 || list.get(0).getAsJsonObject()
                .get("allocated").getAsBoolean()) {
            throw new AssertionError("The suspended player received a slot: " + list);
        }

        allowed = true;
        if (poll) {
            expect(call(space, observer, "read", earlier), "ready");
        } else {
            var world = builder.level().getServer().overworld();
            space.advance(world, world.getGameTime());
            var query = new JsonObject();
            query.addProperty("op", "list");
            var restored = space.manage(observer, query).getAsJsonArray("entries");
            if (restored.size() != 1 || !restored.get(0).getAsJsonObject().get("allocated").getAsBoolean()) {
                throw new AssertionError("Access returned but the queue still required a tool call: " + restored);
            }
        }
        var later = call(space, observer, "allocate", null);
        expect(later, "waiting_space");
        expect(call(space, observer, "read", earlier), "ready");
        call(space, observer, "release", earlier);
        expect(call(space, observer, "read", later), "ready");
        call(space, observer, "release", later);
        expect(call(space, builder, "read", first), "ready");
        call(space, builder, "release", first);
    }

    private static void expire(ScratchSpace space, ServerPlayer builder, ServerPlayer observer) {
        var frozen = call(space, builder, "allocate", null);
        var queued = call(space, builder, "allocate", null);
        var other = call(space, observer, "allocate", null);
        expect(queued, "waiting_space");
        expect(other, "ready");

        var freeze = new JsonObject();
        freeze.addProperty("op", "freeze");
        freeze.add("lease", frozen.get("lease"));
        space.manage(builder, freeze);
        var list = new JsonObject();
        list.addProperty("op", "list");
        var world = builder.level().getServer().overworld();
        long now = world.getGameTime();
        space.advance(world, now + 11999);
        if (space.manage(builder, list).getAsJsonArray("entries").size() != 2) {
            throw new AssertionError("Lease expired before ten minutes");
        }

        space.advance(world, now + 12000);
        if (!space.manage(builder, list).getAsJsonArray("entries").isEmpty()
                || !space.manage(observer, list).getAsJsonArray("entries").isEmpty()) {
            throw new AssertionError("Ready, waiting and frozen leases must all expire");
        }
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
