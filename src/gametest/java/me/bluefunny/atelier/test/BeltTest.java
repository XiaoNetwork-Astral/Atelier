package me.bluefunny.atelier.test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;

final class BeltTest {
    private static final BlockPos START = new BlockPos(325, 67, -1040);
    private static final BlockPos END = new BlockPos(343, 67, -1040);
    private static final BlockPos CASING = new BlockPos(333, 66, -1040);
    private static final BlockPos MOTOR = START.north();
    private static final BlockPos CORRUPTED = START.east(9);
    private static final Component CARGO = Component.literal("Atelier belt transport probe");
    private static final String CASING_ID = "create:brass_casing";
    private static final List<BlockPos> BELT = BlockPos.betweenClosedStream(START, END)
            .map(BlockPos::immutable).toList();
    private static final BlockBox NEIGHBORS = BlockBox.of(START.offset(-1, -1, -1), END.offset(1, 1, 1));
    private static final int SETTLE_TICKS = 6;
    private static Trace active;

    private enum Damage {
        NONE,
        CLEARED,
        NATURAL,
        INITIALIZATION
    }

    static {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var trace = active;
            if (trace != null && trace.player.level().getServer() == server) {
                trace.tick();
            }
        });
    }

    private BeltTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        var mod = FabricLoader.getInstance().getModContainer("create").orElseThrow(
                () -> new AssertionError("The belt workflow needs Create Fly for Fabric 1.21.8"));
        require(mod.getMetadata().getName().equals("Create Fly"),
                "Expected Create Fly, found " + mod.getMetadata().getName());

        var server = world.getServer();
        var end = server.computeOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var level = game.getLevel(Level.END);
            require(level != null && player.teleportTo(level, 334.5, 80, -1037.5, Set.of(), 0, 0, false),
                    "Could not enter the End");
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.setDeltaMovement(Vec3.ZERO);
            return level;
        });
        context.waitFor(client -> client.level != null && Level.END.equals(client.level.dimension()), 200);
        RiverTest.awaitAxiom(context, server);
        for (int tick = 0; tick < 200 && !server.computeOnServer(game -> loaded(end)); tick++) {
            context.waitTick();
        }
        var trace = server.computeOnServer(game -> {
            require(loaded(end), "End fixture chunks did not load around the player");
            var player = game.getPlayerList().getPlayers().getFirst();
            BELT.forEach(pos -> clear(player, pos));
            clear(player, CASING);
            return new Trace(end, player);
        });

        var session = AtelierClient.session();
        try (var mcp = new StdioClient(context, ChannelTest.connect(context, false))) {
            context.runOnClient(client -> {
                session.anchors().clear();
                session.design().automatic(false);
            });
            mcp.call("context", "{}");
            DesignTest.claimArea(context, mcp, START.below(), END);

            var forward = draft(mcp, trace, false);
            var first = execute(context, world, mcp, trace, forward, false, Damage.NONE);
            verified(context, mcp, first);
            DesignTest.release(context, mcp);
            reset(context, world, mcp, trace);

            var reverse = draft(mcp, trace, true);
            String stage = execute(context, world, mcp, trace, reverse, true, Damage.CLEARED);
            var report = lateReport(context, mcp);
            for (var part : reverse.entrySet()) {
                checkReceipt(mcp, part.getKey(), part.getValue());
            }
            var page = mcp.call("action", """
                    {"op":"repair_page","ticket":"%s"}
                    """.formatted(Values.required(report, "ticket")));
            var targets = trace.targets(0, BELT.size());
            targets.put(CASING, trace.casing);
            checkDifferences(page, targets);

            var repair = mcp.call("action", """
                    {"op":"repair","ticket":"%s"}
                    """.formatted(Values.required(report, "ticket")));
            var repairs = new LinkedHashMap<String, Map<BlockPos, BlockState>>();
            var sections = new HashMap<BlockPos, Map<BlockPos, BlockState>>();
            sections.put(START, trace.targets(0, 1));
            sections.put(START.east(), trace.targets(1, BELT.size()));
            sections.put(CASING, Map.of(CASING, trace.casing));
            repairPart(repair, reverse, sections, repairs);
            for (var part : repair.getAsJsonArray("parts")) {
                repairPart(part.getAsJsonObject(), reverse, sections, repairs);
            }
            require(sections.isEmpty(), "Repair left out original targets: " + sections);
            String checked = execute(context, world, mcp, trace, repairs, true, Damage.NONE);
            require(stage.equals(checked), "Ordinary repair replaced the original verification cycle");
            verified(context, mcp, stage);
            for (var part : reverse.entrySet()) {
                checkReceipt(mcp, part.getKey(), part.getValue());
            }
            DesignTest.release(context, mcp);
            reset(context, world, mcp, trace);

            naturalResidual(context, world, mcp, trace);
            reset(context, world, mcp, trace);

            initializationOnly(context, world, mcp, trace);
        } finally {
            server.runOnServer(game -> {
                active = null;
                trace.cleanTransport();
            });
            context.runOnClient(client -> session.disconnect());
        }
    }

    private static void reset(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp,
            Trace trace) {
        world.getServer().runOnServer(game -> {
            trace.check(Damage.NONE);
            active = null;
            BELT.forEach(pos -> clear(trace.player, pos));
            clear(trace.player, CASING);
        });
        DesignTest.reclaim(context, mcp);
    }

    private static void naturalResidual(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp,
            Trace trace) {
        var original = draft(mcp, trace, true);
        String stage = execute(context, world, mcp, trace, original, true, Damage.NATURAL);
        var report = lateReport(context, mcp);
        var before = world.getServer().computeOnServer(game -> trace.beltStates());
        require(before.get(END) == trace.shaft, "The natural end shaft was removed before acceptance");
        var expected = trace.targets(0, BELT.size());
        var page = repairPage(mcp, report);
        checkBlocked(page, expected, before);
        denyReplay(mcp, report, END);
        for (var part : original.entrySet()) {
            checkReceipt(mcp, part.getKey(), part.getValue());
        }

        var positions = new JsonArray();
        BELT.forEach(pos -> positions.add(Values.point(pos)));
        var decision = mcp.call("action", """
                {"op":"repair_replan","ticket":"%s","positions":%s,"reason":"Rebuild across the natural shaft residual"}
                """.formatted(Values.required(report, "ticket"), positions));
        require(Values.flag(decision, "replan", false), "Missing approved-chain redesign: " + decision);
        mcp.reread(START.below(), END);
        // A section read cannot acknowledge the residual shaft's block entity.
        var shaft = mcp.call("nbt", """
                {"op":"read","source":"world","at":%s}
                """.formatted(Values.point(END)));
        require(Values.flag(shaft, "readComplete", false), "Incomplete shaft observation: " + shaft);
        var correction = new LinkedHashMap<String, Map<BlockPos, BlockState>>();
        stageStart(mcp, trace, correction);
        stageTail(mcp, trace, correction);
        require(correction.keySet().stream().noneMatch(original::containsKey), "Redesign reused a write receipt");
        var checked = execute(context, world, mcp, trace, correction, true, Damage.NONE, before);
        require(stage.equals(checked), "Natural residual redesign left its verification cycle");
        verified(context, mcp, stage);
        for (var part : original.entrySet()) {
            checkReceipt(mcp, part.getKey(), part.getValue());
        }
        DesignTest.release(context, mcp);
    }

    private static void initializationOnly(ClientGameTestContext context, TestSingleplayerContext world,
            StdioClient mcp, Trace trace) {
        var original = draft(mcp, trace, false);
        String stage = execute(context, world, mcp, trace, original, false, Damage.INITIALIZATION);
        var report = lateReport(context, mcp);
        var targets = trace.targets(0, BELT.size());
        var page = repairPage(mcp, report);
        checkBlocked(page, targets, targets);
        for (var item : page.getAsJsonArray("differences")) {
            var row = item.getAsJsonObject();
            require(Values.flag(row, "linkedChanged", false), "A same-state member was not part of the failed chain");
        }
        denyReplay(mcp, report, CORRUPTED);
        for (var part : original.entrySet()) {
            checkReceipt(mcp, part.getKey(), part.getValue());
        }

        world.getServer().runOnServer(game -> {
            trace.check(Damage.INITIALIZATION);
            active = null;
            trace.load(CORRUPTED, trace.savedInitialization);
            trace.checkInitialization();
        });
        operationalTransport(context, world, trace);
        var args = new JsonObject();
        args.addProperty("design", stage);
        args.addProperty("conversation", HistoryProbe.scope(context));
        var pending = context.computeOnClient(client -> AtelierClient.session().link().call("repair_check", args));
        context.waitFor(client -> pending.isDone(), 180);
        var rechecked = pending.join();
        require(rechecked.has("remaining") && rechecked.get("remaining").getAsInt() == 0
                && rechecked.has("verifiedAtTick") && !rechecked.has("ticket"),
                "Restoring only the live initialization did not close the original server cycle: " + rechecked);
        for (var part : original.entrySet()) {
            checkReceipt(mcp, part.getKey(), part.getValue());
        }
    }

    private static JsonObject repairPage(StdioClient mcp, JsonObject report) {
        return mcp.call("action", """
                {"op":"repair_page","ticket":"%s"}
                """.formatted(Values.required(report, "ticket")));
    }

    private static void denyReplay(StdioClient mcp, JsonObject report, BlockPos pos) {
        var reply = mcp.raw("action", """
                {"op":"repair","ticket":"%s","positions":[%s]}
                """.formatted(Values.required(report, "ticket"), Values.point(pos)));
        var denial = StdioClient.read(reply, 0);
        var unselectable = denial.getAsJsonArray("unselectable");
        require(!denial.has("action") && unselectable != null && unselectable.contains(Values.point(pos)),
                "An unconfirmed chain could be replayed: " + reply);
    }

    private static void checkBlocked(JsonObject page, Map<BlockPos, BlockState> targets,
            Map<BlockPos, BlockState> actual) {
        require(page.get("remaining").getAsInt() == targets.size() && page.get("blocked").getAsInt() == targets.size()
                && !page.has("nextOffset") && !page.has("nextNbtCursor"), "Unexpected blocked footprint: " + page);
        var seen = new HashSet<BlockPos>();
        for (var item : page.getAsJsonArray("differences")) {
            var row = item.getAsJsonObject();
            var pos = Values.point(row, "at");
            var target = targets.get(pos);
            require(target != null && seen.add(pos) && describes(actual.get(pos), Values.required(row, "actual"))
                    && describes(target, Values.required(row, "target")) && Values.flag(row, "requiresReplan", false)
                    && !Values.flag(row, "canAccept", false),
                    "Incorrect blocked member or target ownership: " + row);
        }
        require(seen.equals(targets.keySet()), "Missing blocked members: " + page);
    }

    private static void operationalTransport(ClientGameTestContext context, TestSingleplayerContext world,
            Trace trace) {
        var server = world.getServer();
        server.runOnServer(game -> {
            trace.check(Damage.NONE);
            active = null;
            trace.power(true);
        });
        awaitSpeed(context, world, trace, true);
        server.runOnServer(game -> trace.feed());
        awaitDelivery(context, world, trace);

        server.runOnServer(game -> trace.power(false));
        awaitSpeed(context, world, trace, false);
        server.runOnServer(game -> {
            trace.checkInitialization();
            trace.feed();
        });
        context.waitTicks(80);
        server.runOnServer(game -> {
            require(trace.speed(END) == 0 && !trace.delivered() && trace.cargo().stream()
                    .noneMatch(item -> Math.abs(item.getX() - (CORRUPTED.getX() + 0.5)) > 1),
                    "The unpowered belt still transported the tagged item");
            trace.checkInitialization();
            trace.power(true);
        });
        awaitSpeed(context, world, trace, true);
        awaitDelivery(context, world, trace);
        server.runOnServer(game -> {
            trace.cleanTransport();
            trace.checkInitialization();
        });
    }

    private static void awaitSpeed(ClientGameTestContext context, TestSingleplayerContext world, Trace trace,
            boolean powered) {
        for (int tick = 0; tick < 120; tick++) {
            if (world.getServer().computeOnServer(game -> {
                float start = trace.speed(START);
                float end = trace.speed(END);
                return powered ? start != 0 && start == end : start == 0 && end == 0;
            })) {
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("Drive did not reach the other end of the approved chain: powered=" + powered);
    }

    private static void awaitDelivery(ClientGameTestContext context, TestSingleplayerContext world, Trace trace) {
        var server = world.getServer();
        for (int tick = 0; tick < 480; tick++) {
            if (server.computeOnServer(game -> trace.delivered())) {
                server.runOnServer(game -> trace.cleanCargo());
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("The powered belt did not deliver the tagged item to either endpoint");
    }

    private static Map<String, Map<BlockPos, BlockState>> draft(StdioClient mcp, Trace trace, boolean reverse) {
        mcp.reread(START.below(), END);
        var parts = new LinkedHashMap<String, Map<BlockPos, BlockState>>();
        if (reverse) {
            stageTail(mcp, trace, parts);
            stageStart(mcp, trace, parts);
            String casing = preview(mcp.call("build", """
                    {"label":"Belt foundation", "parts":[{"from":%s,"block":"%s"}]}
                    """.formatted(Values.point(CASING), CASING_ID)), 1);
            require(parts.put(casing, Map.of(CASING, trace.casing)) == null, "Duplicate foundation action");
        } else {
            stageStart(mcp, trace, parts);
            stageTail(mcp, trace, parts);
        }
        return parts;
    }

    private static void stageStart(StdioClient mcp, Trace trace, Map<String, Map<BlockPos, BlockState>> parts) {
        String id = preview(mcp.call("build", """
                {"label":"Belt start","options":{"pace":1,"interval":4,"request":"%s"},
                 "parts":[{"from":%s,"block":"%s"}]}
                """.formatted(UUID.randomUUID(), Values.point(START), belt("start"))), 1);
        require(parts.put(id, trace.targets(0, 1)) == null, "Duplicate belt start action");
    }

    private static void stageTail(StdioClient mcp, Trace trace, Map<String, Map<BlockPos, BlockState>> parts) {
        int count = BELT.size() - 1;
        String id = preview(mcp.call("build", """
                {"label":"Belt tail","options":{"pace":%d,"interval":4,"request":"%s"},
                 "parts":[{"from":%s,"to":%s,"block":"%s"},{"from":%s,"block":"%s"}]}
                """.formatted(count - 1, UUID.randomUUID(), Values.point(START.east()), Values.point(END.west()),
                belt("middle"), Values.point(END), belt("end"))), count);
        require(parts.put(id, trace.targets(1, BELT.size())) == null, "Duplicate belt tail action");
    }

    private static String belt(String part) {
        return "create:belt[facing=east,part=" + part + ",slope=horizontal,casing=false,waterlogged=false]";
    }

    private static void repairPart(JsonObject receipt, Map<String, ?> original,
            Map<BlockPos, Map<BlockPos, BlockState>> sections, Map<String, Map<BlockPos, BlockState>> repairs) {
        var expected = sections.remove(Values.point(receipt.getAsJsonObject("bounds"), "from"));
        require(expected != null, "Unexpected or duplicate repair section: " + receipt);
        String id = preview(receipt, expected.size());
        require(!original.containsKey(id) && repairs.put(id, expected) == null, "Reused write receipt: " + id);
    }

    private static String preview(JsonObject receipt, int count) {
        require(Values.text(receipt, "phase", "").equals("preview") && receipt.get("planned").getAsInt() == count
                && Values.integer(receipt, "excludedTotal", 0, 0, Integer.MAX_VALUE) == 0,
                "Unexpected preview footprint: " + receipt);
        return Values.required(receipt, "action");
    }

    private static String execute(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp,
            Trace trace, Map<String, Map<BlockPos, BlockState>> parts, boolean casing, Damage damage) {
        return execute(context, world, mcp, trace, parts, casing, damage, Map.of());
    }

    private static String execute(ClientGameTestContext context, TestSingleplayerContext world, StdioClient mcp,
            Trace trace, Map<String, Map<BlockPos, BlockState>> parts, boolean casing, Damage damage,
            Map<BlockPos, BlockState> before) {
        var server = world.getServer();
        try (var watch = new Receipts(context, parts)) {
            server.runOnServer(game -> {
                trace.arm(watch, casing, damage);
                active = trace;
            });
            DesignTest.present(context, mcp);
            context.waitTicks(2);
            server.runOnServer(game -> trace.untouched());
            DesignTest.approvePresented(context);
            context.waitFor(client -> watch.done || watch.failure != null || trace.failure != null, 240);
            require(watch.failure == null, watch.failure);
            context.waitFor(client -> (damage == Damage.NONE ? trace.settled : trace.damaged)
                    || trace.failure != null, 60);
            server.runOnServer(game -> trace.check(damage));
            if (damage == Damage.NONE) {
                for (var part : parts.entrySet()) {
                    checkReceipt(mcp, part.getKey(), part.getValue(), before);
                }
            }
            require(watch.stage != null, "Missing verification cycle in terminal receipts");
            return watch.stage;
        }
    }

    private static void checkReceipt(StdioClient mcp, String id, Map<BlockPos, BlockState> targets) {
        checkReceipt(mcp, id, targets, Map.of());
    }

    private static void checkReceipt(StdioClient mcp, String id, Map<BlockPos, BlockState> targets,
            Map<BlockPos, BlockState> before) {
        var status = mcp.call("action", "{\"op\":\"status\",\"action\":\"" + id + "\"}");
        require(id.equals(Values.required(status, "action")) && complete(status, targets.size()),
                "The action did not confirm its exact footprint: " + status);
        var details = mcp.call("action", "{\"op\":\"details\",\"action\":\"" + id + "\"}");
        var seen = new HashSet<BlockPos>();
        for (var item : details.getAsJsonArray("changes")) {
            var change = item.getAsJsonObject();
            var pos = Values.point(change, "at");
            var target = targets.get(pos);
            var source = before.getOrDefault(pos, Blocks.AIR.defaultBlockState());
            require(target != null && seen.add(pos) && describes(target, Values.required(change, "to"))
                    && describes(source, Values.required(change, "from")),
                    "Incorrect cell in " + id + ": " + change);
        }
        require(seen.equals(targets.keySet()) && !details.has("nextOffset"), "Missing write receipts: " + details);
    }

    private static boolean describes(BlockState state, String encoded) {
        return state.isAir() ? air(encoded) : BlockStateParser.serialize(state).equals(encoded);
    }

    private static boolean air(String state) {
        return state.equals("minecraft:air") || state.equals("minecraft:cave_air")
                || state.equals("minecraft:void_air");
    }

    private static boolean complete(JsonObject result, int count) {
        return Values.text(result, "phase", "").equals("complete") && result.get("planned").getAsInt() == count
                && result.get("processed").getAsInt() == count && result.get("changed").getAsInt() == count
                && result.get("skipped").getAsInt() == 0 && result.get("unconfirmed").getAsInt() == 0;
    }

    private static void verified(ClientGameTestContext context, StdioClient mcp, String stage) {
        HistoryProbe.awaitVerified(context);
        var result = mcp.call("context", "{}").getAsJsonObject("lastVerification");
        require(result != null && stage.equals(Values.required(result, "stage"))
                && Values.flag(result, "verified", false) && result.get("remaining").getAsInt() == 0,
                "The verification cycle did not close cleanly: " + result);
    }

    private static JsonObject lateReport(ClientGameTestContext context, StdioClient mcp) {
        for (int attempt = 0; attempt < 80; attempt++) {
            var delivery = mcp.raw("context", "{}");
            if (delivery.getAsJsonArray("content").size() > 1) {
                for (var item : StdioClient.read(delivery, 1).getAsJsonArray("playerMessages")) {
                    String text = Values.required(item.getAsJsonObject(), "text");
                    if (text.contains("自动验收")) {
                        return JsonParser.parseString(text.substring(text.indexOf('{'))).getAsJsonObject();
                    }
                }
            }
            context.waitTick();
        }
        throw new AssertionError("No verification report after a post-receipt break");
    }

    private static void checkDifferences(JsonObject page, Map<BlockPos, BlockState> targets) {
        require(page.get("remaining").getAsInt() == targets.size() && page.get("blocked").getAsInt() == 0
                && !page.has("nextOffset"), "Unexpected late difference count or eligibility: " + page);
        var seen = new HashSet<BlockPos>();
        for (var item : page.getAsJsonArray("differences")) {
            var cell = item.getAsJsonObject();
            var pos = Values.point(cell, "at");
            var target = targets.get(pos);
            require(target != null && seen.add(pos) && air(Values.required(cell, "actual"))
                    && BlockStateParser.serialize(target).equals(Values.required(cell, "target"))
                    && !Values.flag(cell, "requiresReplan", false) && !Values.flag(cell, "runtimeOnly", false),
                    "Incorrect late difference: " + cell);
        }
        require(seen.equals(targets.keySet()), "Missing late differences: " + page);
    }

    private static boolean loaded(ServerLevel level) {
        for (int x = NEIGHBORS.min().getX() >> 4; x <= NEIGHBORS.max().getX() >> 4; x++) {
            for (int z = NEIGHBORS.min().getZ() >> 4; z <= NEIGHBORS.max().getZ() >> 4; z++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void clear(ServerPlayer player, BlockPos pos) {
        if (!player.level().getBlockState(pos).isAir()) {
            require(player.gameMode.destroyBlock(pos) && player.level().getBlockState(pos).isAir(),
                    "Player could not clear fixture cell " + pos);
        }
    }

    private static final class Trace {
        final ServerLevel level;
        final ServerPlayer player;
        final BlockState casing;
        final BlockState shaft;
        final BlockState motor;
        final BlockState[] expected = new BlockState[BELT.size()];
        final BlockState[] before = new BlockState[BELT.size()];
        final Map<BlockPos, BlockState> neighbors = new HashMap<>();
        private Receipts receipts;
        private BlockState beforeCasing;
        private boolean expectCasing;
        private Damage damage;
        private Map<BlockPos, BlockState> residual;
        private CompoundTag savedInitialization;
        private Method readSpeed;
        private boolean motorPlaced;
        private boolean sawCasing;
        private int fullTicks;
        volatile boolean settled;
        volatile boolean damaged;
        volatile String failure;

        Trace(ServerLevel level, ServerPlayer player) {
            this.level = level;
            this.player = player;
            casing = Values.state(level, CASING_ID);
            shaft = Values.state(level, "create:shaft[axis=z]");
            motor = Values.state(level, "create:creative_motor[facing=south]");
            var middle = Values.state(level, belt("middle"));
            for (int i = 0; i < expected.length; i++) {
                expected[i] = i == 0
                        ? Values.state(level, belt("start"))
                        : i == expected.length - 1 ? Values.state(level, belt("end")) : middle;
            }
            for (var pos : NEIGHBORS) {
                if (!BELT.contains(pos) && !CASING.equals(pos)) {
                    neighbors.put(pos.immutable(), level.getBlockState(pos));
                }
            }
        }

        Map<BlockPos, BlockState> targets(int from, int to) {
            var result = new LinkedHashMap<BlockPos, BlockState>();
            for (int i = from; i < to; i++) {
                result.put(BELT.get(i), expected[i]);
            }
            return result;
        }

        void arm(Receipts watch, boolean withCasing, Damage nextDamage) {
            require(failure == null, failure);
            receipts = watch;
            expectCasing = withCasing;
            damage = nextDamage;
            for (int i = 0; i < before.length; i++) {
                before[i] = level.getBlockState(BELT.get(i));
            }
            beforeCasing = level.getBlockState(CASING);
            sawCasing = beforeCasing == casing;
            fullTicks = 0;
            settled = damaged = false;
            residual = null;
            savedInitialization = null;
        }

        void untouched() {
            require(failure == null, failure);
            for (int i = 0; i < before.length; i++) {
                require(before[i] == level.getBlockState(BELT.get(i)), "Presenting a draft changed " + BELT.get(i));
            }
            require(beforeCasing == level.getBlockState(CASING), "Presenting a draft changed the brass casing");
        }

        Map<BlockPos, BlockState> beltStates() {
            var result = new LinkedHashMap<BlockPos, BlockState>();
            BELT.forEach(pos -> result.put(pos, level.getBlockState(pos)));
            return result;
        }

        void load(BlockPos pos, CompoundTag tag) {
            var entity = level.getChunkAt(pos).getBlockEntities().get(pos);
            require(entity != null, "Missing the live Create belt entity at " + pos);
            var problems = new ProblemReporter.Collector();
            entity.loadWithComponents(TagValueInput.create(problems, level.registryAccess(), tag));
            require(problems.isEmpty(), "The Create belt could not load its test initialization");
            entity.setChanged();
        }

        float speed(BlockPos pos) {
            var entity = level.getChunkAt(pos).getBlockEntities().get(pos);
            require(entity != null, "No live kinetic entity at " + pos);
            try {
                if (readSpeed == null) {
                    readSpeed = entity.getClass().getMethod("getSpeed");
                }
                return ((Number) readSpeed.invoke(entity)).floatValue();
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Create Fly did not expose the live kinetic speed", failure);
            }
        }

        void power(boolean on) {
            if (on) {
                require(level.isEmptyBlock(MOTOR) && level.setBlock(MOTOR, motor, Block.UPDATE_ALL),
                        "Could not connect the Create creative motor to the controller");
                motorPlaced = true;
            } else if (motorPlaced) {
                require(level.removeBlock(MOTOR, false), "Could not disconnect the Create creative motor");
                motorPlaced = false;
            }
        }

        void feed() {
            require(cargo().isEmpty(), "A previous cargo entity is still present");
            var stack = new ItemStack(Items.ECHO_SHARD);
            stack.set(DataComponents.CUSTOM_NAME, CARGO);
            var item = new ItemEntity(level, CORRUPTED.getX() + 0.5, CORRUPTED.getY() + 1.0,
                    CORRUPTED.getZ() + 0.5, stack);
            item.setDeltaMovement(Vec3.ZERO);
            require(level.addFreshEntity(item), "Could not drop the tagged cargo on the belt");
        }

        List<ItemEntity> cargo() {
            var area = new AABB(START.getX() - 2, START.getY() - 5, START.getZ() - 1,
                    END.getX() + 3, END.getY() + 3, END.getZ() + 2);
            return level.getEntitiesOfClass(ItemEntity.class, area,
                    entity -> CARGO.equals(entity.getItem().get(DataComponents.CUSTOM_NAME)));
        }

        boolean delivered() {
            return cargo().stream().anyMatch(item -> item.getX() <= START.getX() + 1
                    || item.getX() >= END.getX());
        }

        void cleanCargo() {
            cargo().forEach(ItemEntity::discard);
        }

        void cleanTransport() {
            power(false);
            cleanCargo();
        }

        void tick() {
            if (failure != null) {
                return;
            }
            try {
                sample();
            } catch (AssertionError error) {
                failure = "End tick " + level.getGameTime() + ": " + error.getMessage();
            }
        }

        private void sample() {
            require(loaded(level), "A neighboring fixture chunk unloaded");
            for (var entry : neighbors.entrySet()) {
                if (level.getBlockState(entry.getKey()) != entry.getValue()) {
                    throw new AssertionError("A non-target neighbor changed at " + entry.getKey());
                }
            }
            if (damaged) {
                var base = level.getBlockState(CASING);
                boolean stableCasing = damage == Damage.CLEARED
                        ? base.isAir()
                        : base == (expectCasing ? casing : beforeCasing);
                require(beltStates().equals(residual) && stableCasing,
                        "World changed after fixture damage but before any approved correction");
                return;
            }
            int matching = 0;
            for (int i = 0; i < expected.length; i++) {
                var pos = BELT.get(i);
                var state = level.getBlockState(pos);
                if (state == expected[i]) {
                    matching++;
                } else if (state != before[i]) {
                    throw new AssertionError("Unexpected belt state at " + pos + ": " + state);
                }
            }
            var base = level.getBlockState(CASING);
            if (matching != expected.length && (matching != 0 || fullTicks != 0)) {
                throw new AssertionError("An incomplete belt was visible to Create: " + matching + "/"
                        + expected.length);
            }
            if (!(expectCasing && base == casing || !sawCasing && base.isAir())) {
                throw new AssertionError("The brass casing changed: " + base);
            }
            sawCasing |= base == casing;
            if (matching == expected.length) {
                fullTicks++;
                if (!settled && fullTicks >= SETTLE_TICKS && (!expectCasing || sawCasing)) {
                    checkInitialization();
                    settled = true;
                }
            }
            if (damage != Damage.NONE && receipts.done && settled) {
                if (damage == Damage.INITIALIZATION) {
                    var entity = level.getChunkAt(CORRUPTED).getBlockEntities().get(CORRUPTED);
                    savedInitialization = entity.saveWithoutMetadata(level.registryAccess());
                    var invalid = savedInitialization.copy();
                    invalid.putInt("Index", expected.length + 1);
                    load(CORRUPTED, invalid);
                    require(beltStates().equals(targets(0, BELT.size())), "Corrupting Index changed a block state");
                } else {
                    clear(player, START);
                    require(level.getBlockState(END) == shaft, "Create did not dismantle into the Z-axis end shaft");
                    require(BELT.stream().allMatch(pos -> level.getBlockState(pos).isAir()
                            || level.getBlockState(pos) == shaft), "Unexpected natural belt residual");
                    if (damage == Damage.CLEARED) {
                        BELT.forEach(pos -> clear(player, pos));
                        clear(player, CASING);
                    }
                }
                residual = beltStates();
                damaged = true;
            }
        }

        private void checkInitialization() {
            for (int i = 0; i < expected.length; i++) {
                var pos = BELT.get(i);
                var entity = level.getChunkAt(pos).getBlockEntities().get(pos);
                require(level.getBlockState(pos) == expected[i] && entity != null && expected[i].canSurvive(level, pos),
                        "Missing a live belt part at " + pos);
                var tag = entity.saveWithoutMetadata(level.registryAccess());
                var controller = tag.get("Controller");
                require(tag.getIntOr("Length", -1) == expected.length && tag.getIntOr("Index", -1) == i
                        && tag.getBooleanOr("IsController", false) == (i == 0)
                        && controller != null && BlockPos.CODEC.parse(NbtOps.INSTANCE, controller).result()
                                .filter(START::equals).isPresent(),
                        "Create did not initialize the chain at " + pos);
            }
        }

        void check(Damage expectedDamage) {
            require(failure == null, failure);
            require(settled && (expectedDamage == Damage.NONE || damaged),
                    "Missing stable belt or expected damage: ticks=" + fullTicks + ", damage=" + expectedDamage);
            if (expectedDamage == Damage.NONE) {
                checkInitialization();
            } else if (expectedDamage == Damage.INITIALIZATION) {
                var entity = level.getChunkAt(CORRUPTED).getBlockEntities().get(CORRUPTED);
                require(entity != null && entity.saveWithoutMetadata(level.registryAccess())
                        .getIntOr("Index", -1) == expected.length + 1,
                        "Create repaired the invalid Index before audit");
            }
        }
    }

    private static final class Receipts implements AutoCloseable {
        private final ClientGameTestContext context;
        private final Map<String, Map<BlockPos, BlockState>> expected;
        private final Set<String> terminal = new HashSet<>();
        private final ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display> original;
        volatile boolean done;
        volatile String failure;
        String stage;

        @SuppressWarnings("unchecked")
        Receipts(ClientGameTestContext context, Map<String, Map<BlockPos, BlockState>> expected) {
            this.context = context;
            this.expected = expected;
            var type = AtelierPackets.DISPLAY_TYPE;
            original = context.computeOnClient(client -> {
                var receiver = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                        .unregisterReceiver(type.id());
                require(receiver != null, "Missing Atelier progress receiver");
                ClientPlayNetworking.registerReceiver(type, (packet, call) -> {
                    receiver.receive(packet, call);
                    receive(JsonParser.parseString(packet.json()).getAsJsonObject());
                });
                return receiver;
            });
        }

        private void receive(JsonObject event) {
            String id = Values.text(event, "action", "");
            var part = expected.get(id);
            String phase = Values.text(event, "phase", "");
            if (part == null || phase.equals("preview") || !Values.flag(event, "personal", false)) {
                return;
            }
            int changed = event.get("changed").getAsInt();
            // A build containing a separate casing can confirm that cell independently of its belt group.
            int singles = part.containsKey(CASING) ? 1 : 0;
            int linked = part.size() - singles;
            if (changed > singles && changed < linked || event.get("skipped").getAsInt() != 0
                    || phase.equals("conflict") || phase.equals("stopped")) {
                failure = "Unexpected progress receipt: " + event;
            } else if (phase.equals("complete")) {
                String verify = Values.text(event, "verify", "");
                if (!complete(event, part.size()) || verify.isEmpty() || stage != null && !stage.equals(verify)) {
                    failure = "Unexpected terminal receipt: " + event;
                    return;
                }
                stage = verify;
                terminal.add(id);
                done = terminal.size() == expected.size();
            }
        }

        @Override
        public void close() {
            context.runOnClient(client -> {
                var type = AtelierPackets.DISPLAY_TYPE;
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            });
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
