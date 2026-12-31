package me.bluefunny.atelier.test;

import java.util.concurrent.CompletableFuture;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.StreamSupport;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

import me.bluefunny.atelier.mixin.ScratchPlayerData;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchSpace;

public final class ProbeTest {
    private static final ThreadLocal<Clock> NEXT_CLOCK = new ThreadLocal<>();

    public static final class Clock {
        private volatile boolean sliceMount;
        private volatile long run;
        private IntSupplier serverTick;
        private int frame = Integer.MIN_VALUE;
        private boolean sampled;

        Clock(boolean sliceMount) {
            this.sliceMount = sliceMount;
        }

        public long step(boolean initial) {
            int tick = serverTick.getAsInt();
            if (frame != tick) {
                frame = tick;
                sampled = false;
                return 0;
            }
            if (sampled) {
                return 0;
            }
            sampled = true;
            if (initial) {
                return sliceMount ? 100_000_000L : 0;
            }
            return run;
        }

        void finishLoading() {
            sliceMount = false;
        }
    }

    public static Clock takeClock() {
        var clock = NEXT_CLOCK.get();
        NEXT_CLOCK.remove();
        return clock;
    }

    static <T> T allocate(TestSingleplayerContext world, Clock clock, Supplier<T> request) {
        var server = world.getServer();
        server.runOnServer(game -> {
            clock.serverTick = game::getTickCount;
            NEXT_CLOCK.set(clock);
        });
        try {
            return request.get();
        } finally {
            server.runOnServer(game -> NEXT_CLOCK.remove());
        }
    }

    private final ClientGameTestContext context;
    private final String lease;

    private static void require(boolean condition, Object actual) {
        if (!condition) {
            throw new AssertionError(actual);
        }
    }

    private ProbeTest(ClientGameTestContext context, int chunksX, int chunksZ) {
        this.context = context;
        var value = ScratchTest.await(context, ScratchTest.trial(context, "probes",
                "{\"op\":\"allocate\",\"chunks\":[%d,%d]}".formatted(chunksX, chunksZ)));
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

    private static void mountNeighbors(ClientGameTestContext context, TestSingleplayerContext world) {
        var clock = new Clock(true);
        var circuit = allocate(world, clock, () -> new ProbeTest(context, 2, 1));
        try {
            circuit.place("""
                    {"from":[14,0,0],"to":[18,0,0],"block":"stone"},
                    {"from":[14,1,0],"block":"redstone_block"},
                    {"from":[15,1,0],"to":[17,1,0],"block":"redstone_wire[east=side,west=side]"},
                    {"from":[18,1,0],"block":"redstone_lamp"}
                    """);
            var opening = circuit.submit("\"op\":\"run\",\"ticks\":1");
            JsonObject yielded = null;
            for (int i = 0; i < 80 && !opening.isDone(); i++) {
                var progress = circuit.read();
                var phase = progress.getAsJsonObject("diagnostics");
                if ("activating".equals(Values.text(phase, "phase", ""))
                        && "initialization_timeslice".equals(Values.text(phase, "reason", ""))) {
                    yielded = progress;
                    clock.finishLoading();
                    break;
                }
                context.waitTick();
            }
            require(yielded != null && yielded.get("elapsed").getAsInt() == 0
                    && yielded.get("overloads").getAsInt() == 0, "Mounting neighbor activation did not yield");
            var done = ScratchTest.await(context, opening);
            var result = circuit.call("\"op\":\"read\",\"source\":\"result\"");
            require(done.get("resultReady").getAsBoolean()
                    && result.getAsJsonArray("blocks").toString().contains("redstone_lamp[lit=true]"), result);
        } finally {
            circuit.close();
        }
    }

    private static void overload(ClientGameTestContext context, TestSingleplayerContext world) {
        long allowance = ScratchTest.admin(context, "get", null, null)
                .getAsJsonObject("limits").get("cpuMillis").getAsLong() * 1_000_000L;
        var clock = new Clock(false);
        var heavy = allocate(world, clock, () -> new ProbeTest(context, 3, 3));
        try {
            heavy.place("{\"from\":[0,0,0],\"to\":[45,0,45],\"block\":\"hopper\"}");
            var fast = heavy.call("\"op\":\"run\",\"ticks\":1");
            require(fast.get("resultReady").getAsBoolean() && fast.get("overloads").getAsInt() == 0
                    && fast.getAsJsonObject("diagnostics").get("updates").getAsInt() > 2048, fast);
            clock.run = allowance + 1;
            checkCorrections(context, world, heavy, allowance + 1);
            clock.run = 0;
            var recovered = heavy.call("\"op\":\"run\",\"ticks\":1");
            require(recovered.get("resultReady").getAsBoolean() && recovered.get("overloads").getAsInt() == 0
                    && recovered.get("resetUsed").getAsBoolean(), recovered);
        } finally {
            heavy.close();
        }
        require(ScratchTest.await(context, heavy.submit("\"op\":\"read\"")).has("error"),
                "Overloaded lease remained after early release");
    }

    private void reject(String op) {
        var response = ScratchTest.await(context, submit("\"op\":\"" + op + "\""));
        require(response.has("error"), op + " bypassed the current hold: " + response);
    }

    private static void checkOverload(JsonObject result, int count, boolean used, String reason) {
        var diagnostics = result.getAsJsonObject("diagnostics");
        require(result.get("overloads").getAsInt() == count && "frozen".equals(Values.required(result, "state"))
                && result.get("resetUsed").getAsBoolean() == used && !result.get("expired").getAsBoolean()
                && reason.equals(Values.required(result, "freezeReason")) && result.has("halted") && result.has("next")
                && "cpu_budget".equals(Values.required(diagnostics, "reason"))
                && result.get("ticks").getAsInt() == 2 && diagnostics.get("lastValidFrame").getAsInt() == 1
                && diagnostics.get("slowFrames").getAsInt() == 3, result);
    }

    private static String material(String block) {
        return "\"op\":\"write\",\"parts\":[{\"from\":[45,0,45],\"block\":\"" + block + "\"}]";
    }

    private static void checkCorrections(ClientGameTestContext context, TestSingleplayerContext world, ProbeTest heavy,
            long slowNanos) {
        String corner = """
                "op":"read","source":"design","from":[45,0,45],"to":[45,0,45]
                """;
        for (boolean used : new boolean[]{false, true}) {
            for (int count = 1; count <= 3; count++) {
                String reason = count < 3 ? "correction" : used ? "inspection" : "reset_required";
                checkOverload(heavy.call("\"op\":\"run\",\"ticks\":4"), count, used, reason);
                heavy.reject("run");
                heavy.reject("resume");
                if (used && count == 3) {
                    heavy.reject("stop");
                }
                if (count == 1) {
                    ScratchTest.await(context, heavy.submit("""
                            "op":"write","parts":[
                            {"from":[45,0,45],"block":"stone"},{"from":[45,0,45],"block":"hopper"}]
                            """));
                    var unchanged = heavy.call(corner);
                    var blocks = unchanged.getAsJsonArray("blocks");
                    require("correction".equals(Values.required(unchanged, "freezeReason"))
                            && unchanged.get("overloads").getAsInt() == count && blocks.size() == 1
                            && blocks.get(0).getAsString().startsWith("45, 0, 45 minecraft:hopper["), unchanged);
                    heavy.reject("run");
                }
                if (!used && (count == 1 || count == 3)) {
                    var stopped = heavy.call("\"op\":\"stop\"");
                    require(stopped.get("elapsed").getAsInt() == 0 && !stopped.get("resultReady").getAsBoolean()
                            && stopped.get("overloads").getAsInt() == count && !stopped.get("resetUsed").getAsBoolean()
                            && reason.equals(Values.required(stopped, "freezeReason")), stopped);
                    heavy.reject("run");
                }
                if (count < 3) {
                    heavy.call(material(count == 1 ? "stone" : "glass"));
                }
            }
            var locked = heavy.call(corner);
            var blocks = locked.getAsJsonArray("blocks");
            require(blocks.size() == 1 && "45, 0, 45 minecraft:glass".equals(blocks.get(0).getAsString()), locked);
            if (!used) {
                ScratchTest.advanceScratchClock(context, world.getServer(), 12000);
                var expired = heavy.read();
                require(expired.get("expired").getAsBoolean() && expired.get("overloads").getAsInt() == 3, expired);
                var args = new JsonObject();
                args.addProperty("conversation", "probes");
                var review = ScratchTest.admin(context, "renewReview", heavy.lease, args);
                args.add("renewVersion", review.get("renewVersion"));
                var renewed = ScratchTest.admin(context, "renewApprove", heavy.lease, args);
                require(renewed.has("renewed") && renewed.get("renewed").getAsBoolean(), renewed);
                var stillLocked = heavy.read();
                require(!stillLocked.get("expired").getAsBoolean() && stillLocked.get("overloads").getAsInt() == 3
                        && "reset_required".equals(Values.required(stillLocked, "freezeReason")), stillLocked);
                heavy.reject("run");
                var reset = heavy.call("\"op\":\"reset\"");
                require(reset.get("resetUsed").getAsBoolean() && reset.get("overloads").getAsInt() == 0
                        && reset.get("elapsed").getAsInt() == 0 && !reset.get("resultReady").getAsBoolean()
                        && "correction".equals(Values.required(reset, "freezeReason")), reset);
                heavy.reject("run");
                heavy.reject("reset");
                heavy.call(material("hopper"));
            } else {
                heavy.reject("reset");
                var blocked = ScratchTest.await(context, heavy.submit(material("stone")));
                require(blocked.has("error"), blocked);
                checkIndependentDraft(context, world, slowNanos);
                var resume = ScratchTest.admin(context, "resume", heavy.lease, null);
                require(!resume.has("error"), resume);
                heavy.reject("reset");
            }
        }
    }

    private static void checkIndependentDraft(ClientGameTestContext context, TestSingleplayerContext world,
            long slowNanos) {
        var clock = new Clock(false);
        var neighbor = allocate(world, clock, () -> new ProbeTest(context, 1, 1));
        try {
            neighbor.place("{\"from\":[0,0,0],\"block\":\"gold_block\"}");
            var healthy = neighbor.call("\"op\":\"run\",\"ticks\":1");
            require(healthy.get("resultReady").getAsBoolean() && healthy.get("overloads").getAsInt() == 0
                    && !healthy.get("resetUsed").getAsBoolean(), healthy);
            clock.run = slowNanos;
            checkOverload(neighbor.call("\"op\":\"run\",\"ticks\":4"), 1, false, "correction");
            var reset = neighbor.call("\"op\":\"reset\"");
            require(reset.get("resetUsed").getAsBoolean() && reset.get("overloads").getAsInt() == 0
                    && "correction".equals(Values.required(reset, "freezeReason")), reset);
            neighbor.reject("reset");
            neighbor.reject("run");
            var design = neighbor.call("\"op\":\"read\",\"source\":\"design\"");
            require(design.get("blocks").toString().contains("minecraft:gold_block") && !design.has("remaining"),
                    design);
            neighbor.place("{\"from\":[0,0,0],\"block\":\"iron_block\"}");
            clock.run = 0;
            var changed = neighbor.call("\"op\":\"run\",\"ticks\":1");
            require(changed.get("elapsed").getAsInt() == 1 && changed.get("resultReady").getAsBoolean()
                    && changed.get("resetUsed").getAsBoolean(), changed);
        } finally {
            neighbor.close();
        }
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
        var walk = new ProbeTest(context, 1, 1);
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
        var plate = walk.read();
        require(plate.get("blocks").toString().contains("stone_pressure_plate"), plate);
        var pending = walk.call("\"op\":\"read\",\"source\":\"result\"");
        require(!pending.has("blocks") && !pending.get("resultReady").getAsBoolean()
                && "not_run".equals(pending.get("resultState").getAsString()), pending);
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

        var lift = new ProbeTest(context, 1, 1);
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
        var progress = lift.read();
        for (int i = 0; i < 80 && !job.isDone() && progress.get("elapsed").getAsInt() == 0; i++) {
            context.waitTick();
            progress = lift.read();
        }
        require(progress.get("elapsed").getAsInt() > 0 && progress.has("players") && !job.isDone(), progress);
        ScratchTest.admin(context, "freeze", lift.lease, null);
        var stopped = ScratchTest.await(context, job);
        require("frozen".equals(stopped.get("state").getAsString()) && stopped.has("players")
                && stopped.get("remaining").getAsInt() > 0 && stopped.get("elapsed").getAsInt() < 18, stopped);
        ScratchTest.admin(context, "resume", lift.lease, null);
        var carried = lift.read();
        for (int i = 0; i < 80 && carried.has("remaining"); i++) {
            context.waitTick();
            carried = lift.read();
        }
        require(carried.get("resultReady").getAsBoolean() && carried.get("elapsed").getAsInt() == 44, carried);
        var rider = carried.getAsJsonArray("players").get(0).getAsJsonObject();
        require(!carried.has("halted") && rider.get("maxY").getAsDouble() >= 3.95 &&
                Math.abs(rider.getAsJsonArray("feet").get(1).getAsDouble() - 3) < 0.05, carried);
        lift.close();

        int height = ScratchTest.await(context, ScratchTest.trial(context, "probes", "{\"op\":\"limits\"}"))
                .get("usableHeight").getAsInt();
        var boundary = new ProbeTest(context, 1, 1);
        try {
            var fallen = boundary.call("\"op\":\"run\",\"ticks\":12,\"players\":[{\"at\":[0,0,0]}]");
            require(Values.required(fallen, "halted").contains("Player crossed scratch boundary")
                    && "invalid_input".equals(Values.required(fallen.getAsJsonObject("diagnostics"), "reason"))
                    && fallen.getAsJsonArray("players").get(0).getAsJsonObject().get("minY").getAsDouble() < 0
                    && fallen.get("overloads").getAsInt() == 0, fallen);
            boundary.place("{\"from\":[0,0,0],\"block\":\"stone\"}");
            var supported = boundary.call("\"op\":\"run\",\"ticks\":12,\"players\":[{\"at\":[0,1,0]}]");
            require(!supported.has("halted") && supported.get("ticks").getAsInt() == 12
                    && supported.getAsJsonArray("players").get(0).getAsJsonObject().get("minY").getAsDouble() == 1
                    && supported.get("overloads").getAsInt() == 0, supported);
            var above = ScratchTest.await(context, boundary.submit("""
                    "op":"run","ticks":1,"players":[{"at":[0,%d,0]}]
                    """.formatted(height - 1)));
            require(above.has("error") && Values.required(above, "error").contains("feet and head"), above);
        } finally {
            boundary.close();
        }
        mountNeighbors(context, world);
        overload(context, world);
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
