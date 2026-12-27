package me.bluefunny.atelier.test;

import java.util.concurrent.CompletableFuture;
import java.util.stream.StreamSupport;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

import me.bluefunny.atelier.mixin.ScratchPlayerData;
import me.bluefunny.atelier.server.ScratchSpace;

final class ProbeTest {
    private final ClientGameTestContext context;
    private final String lease;

    private static void require(boolean condition, Object actual) {
        if (!condition) {
            throw new AssertionError(actual);
        }
    }

    private ProbeTest(ClientGameTestContext context, String size) {
        this.context = context;
        var value = ScratchTest.await(context, ScratchTest.trial(context, "probes",
                "{\"op\":\"allocate\",\"size\":" + size + "}"));
        require(value.has("lease"), value);
        lease = value.get("lease").getAsString();
    }

    private CompletableFuture<JsonObject> submit(String body) {
        return ScratchTest.trial(context, "probes", "{\"lease\":\"" + lease + "\"," + body + "}");
    }

    private JsonObject call(String body) {
        var value = ScratchTest.await(context, submit(body));
        require(!value.has("error"), value);
        return value;
    }

    private JsonObject read() {
        return call("\"op\":\"read\"");
    }

    private void place(String parts) {
        call("\"op\":\"write\",\"parts\":[" + parts + "]");
    }

    private void close() {
        call("\"op\":\"release\"");
    }

    private static void overload(ClientGameTestContext context) {
        ScratchTest.setting(context, "maxUpdates", 64);
        try {
            var heavy = new ProbeTest(context, "[10,10,10]");
            heavy.place("""
                    {"from":[0,0,0],"to":[9,0,9],"block":"hopper"}
                    """);
            var first = heavy.call("\"op\":\"run\",\"ticks\":2");
            require(first.get("overloads").getAsInt() == 1 && first.get("state").getAsString().equals("frozen")
                    && first.has("halted") && first.has("next"), first);
            require(ScratchTest.await(context, heavy.submit("\"op\":\"reset\"")).has("error"),
                    "Reset bypassed overload");
            heavy.place("""
                    {"from":[0,0,0],"block":"stone"},{"from":[0,0,0],"block":"hopper"}
                    """);
            require(ScratchTest.await(context, heavy.submit("\"op\":\"run\"")).has("error"),
                    "An unchanged design bypassed overload");
            heavy.place("{\"from\":[0,0,0],\"block\":\"stone\"}");
            var again = heavy.call("\"op\":\"run\",\"ticks\":2");
            require(again.get("overloads").getAsInt() == 2 && again.get("state").getAsString().equals("frozen")
                    && again.get("next").getAsString().contains("player"), again);
            require(ScratchTest.await(context, heavy.submit("\"op\":\"run\"")).has("error"),
                    "Bypassed player inspection");
            require(heavy.read().has("blocks"), "Frozen state not inspectable");
            heavy.close();
            require(ScratchTest.await(context, heavy.submit("\"op\":\"read\"")).has("error"),
                    "Overloaded lease remained after early release");
        } finally {
            ScratchTest.setting(context, "maxUpdates", 2048);
        }
        System.out.println("Atelier scratch overload: two trips, manual inspection, reset guard and release passed");
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var counts = new int[3];
        world.getServer().runOnServer(server -> {
            var list = server.getPlayerList();
            var data = (ScratchPlayerData) list;
            counts[0] = list.getPlayerCount();
            counts[1] = data.atelier$advancements().size();
            counts[2] = data.atelier$stats().size();
        });
        var walk = new ProbeTest(context, "[7,4,3]");
        walk.place("""
                {"from":[0,0,0],"to":[6,0,2],"block":"stone"},
                {"from":[2,1,1],"block":"stone_pressure_plate"},
                {"from":[3,1,0],"block":"lever[face=floor]"},
                {"from":[5,1,1],"to":[5,2,1],"block":"stone"}
                """);
        walk.place("""
                {"from":[1,0,1],"to":[3,0,1],"width":1,"only":"stone","block":"glass"},
                {"from":[2,1,1],"only":"glass","block":"air"}
                """);
        require(walk.read().get("blocks").toString().contains("stone_pressure_plate"), walk.read());
        var crossed = walk.call("""
                "op":"run","ticks":32,"players":[{"at":[0,1,1],"to":[6,1,1],"tick":1}],
                "presses":[{"at":[3,1,0],"tick":2},{"at":[3,1,0],"tick":14}]
                """);
        var path = crossed.getAsJsonArray("players").get(0).getAsJsonObject();
        String log = crossed.get("updates").toString();
        require(!crossed.has("halted") && log.contains("stone_pressure_plate[powered=true]")
                && log.contains("lever[face=floor") && log.contains("powered=false")
                && !path.get("arrived").getAsBoolean() && path.get("blocked").getAsBoolean(), crossed);
        walk.place("{\"from\":[3,0,1],\"block\":\"stone\"}");
        require(ScratchTest.await(context, walk.submit("""
                "op":"export","source":"result","from":[3,0,1],"target":[3,0,1]
                """)).has("error"), "Stale trial exported after edit");
        walk.close();

        var lift = new ProbeTest(context, "[4,6,3]");
        lift.place("""
                {"from":[0,0,0],"to":[3,0,2],"block":"stone"},
                {"from":[1,1,1],"block":"sticky_piston[facing=up]"},
                {"from":[1,2,1],"block":"stone"},
                {"from":[2,1,1],"block":"lever[face=floor]"}
                """);
        var job = lift.submit("""
                "op":"run","ticks":44,"players":[{"at":[1,3,1]}],
                "presses":[{"at":[2,1,1],"tick":18},{"at":[2,1,1],"tick":30}]
                """);
        context.waitTicks(6);
        ScratchTest.admin(context, "freeze", lift.lease, null);
        var stopped = ScratchTest.await(context, job);
        require("frozen".equals(stopped.get("state").getAsString()) && stopped.has("players"), stopped);
        ScratchTest.admin(context, "resume", lift.lease, null);
        context.waitTicks(47);
        var carried = lift.read();
        var rider = carried.getAsJsonArray("players").get(0).getAsJsonObject();
        require(!carried.has("halted") && rider.get("maxY").getAsDouble() >= 3.95 &&
                Math.abs(rider.getAsJsonArray("feet").get(1).getAsDouble() - 3) < 0.05, carried);
        lift.close();

        var boundary = new ProbeTest(context, "[1,3,1]");
        var fallen = boundary.call("\"op\":\"run\",\"ticks\":12,\"players\":[{\"at\":[0,0,0]}]");
        require(!fallen.has("halted")
                && fallen.getAsJsonArray("players").get(0).getAsJsonObject().get("minY").getAsDouble() >= 0, fallen);
        require(ScratchTest.await(context, boundary.submit("""
                "op":"run","ticks":1,"players":[{"at":[0,2,0]}]
                """)).has("error"), "Accepted a probe outside the ceiling");
        require(fallen.get("overloads").getAsInt() == 0, fallen);
        boundary.close();
        overload(context);
        world.getServer().runOnServer(server -> {
            var list = server.getPlayerList();
            var data = (ScratchPlayerData) list;
            require(list.getPlayerCount() == counts[0] && data.atelier$advancements().size() == counts[1]
                    && data.atelier$stats().size() == counts[2], "Probe leaked into player records");
            require(StreamSupport.stream(server.getAllLevels().spliterator(), false)
                    .filter(ScratchSpace::temporary).allMatch(w -> w.players().isEmpty()), "Persistent scratch probe");
        });

        System.out.println(
                "Atelier scratch probes: pressure plate, timed lever, blocked path, frozen passenger, boundary, identity cleanup passed");
    }
}
