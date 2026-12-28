package me.bluefunny.atelier.port;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.FeedbackProbe;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchFaultProbe;

/** Send model-shaped requests across the real client/server connection in a disposable test world. */
final class SimulationProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("AtelierSimulation");
    private static final String TOOL = "atelier_scratch";
    private String scope = UUID.randomUUID().toString();
    private String failedDimension;
    private long notices;
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private CompletableFuture<JsonObject> response;
    private Consumer<JsonObject> verify;
    private String lease;
    private final String claim = UUID.randomUUID().toString();
    private String version;
    private String request;
    private int attempts;
    private String second;
    private JsonObject limits;
    private int revision;
    private long queuedTicks;
    private String queuedDuringFailure;
    private Vec3 home;
    private int frame;
    private int pollDelay;
    private int count;
    private int step;

    SimulationProbe(boolean create) {
        if (create) {
            drive();
            machines();
        } else {
            large();
            mechanics();
            safeguards();
            capacity();
            plots();
            blockData();
            viewing();
            fault();
            disk();
            waitingList();
        }
    }

    boolean tick() {
        if (response != null) {
            if (!response.isDone()) {
                return false;
            }

            var result = response.join();
            response = null;
            verify.accept(result);
        }
        if (pollDelay > 0) {
            pollDelay--;
            return false;
        }
        if (steps.isEmpty()) {
            return true;
        }
        ++step;
        steps.removeFirst().run();
        return false;
    }

    private void large() {
        expect("{'op':'allocate','size':[64,4,64]}", this::allocated);
        expect("{'op':'write','parts':[{'block':'stone','from':[0,0,0],'to':[63,1,63]}]}", this::ok);
        expect("{'op':'read'}", this::page);
        expect("{'op':'write','parts':[{'block':'air','from':[0,0,0]},{'block':'glass','from':[64,0,0]}]}",
                r -> require(r.has("error"), r));
        expect("{'op':'read','from':[0,0,0]}", r -> contains(r, "blocks", "minecraft:stone"));
        expect("{'op':'run','ticks':2,'async':true}", r -> require("running".equals(state(r)), r));
        expect("{'op':'read','from':[63,1,63]}", this::completed);
        expect("{'op':'read','from':[63,1,63]}", r -> contains(r, "blocks", "minecraft:stone"));
        review();
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("8192 dense cells, 32 read pages, atomic bounds failure and full mount passed");
        });
    }

    private void review() {
        control("selection_claim", "{'task':'" + claim + "','regions':[{'id':1,'from':[0,160,0],"
                + "'to':[63,166,63]}]}", this::ok);
        expect("{'op':'export','source':'result','from':[0,0,0],'to':[63,1,63],'target':[0,160,0]}", r -> {
            contains(r, "phase", "preview");
            require(r.get("planned").getAsInt() == 8192, r);
        });
        review("design_approve", r -> containsError(r, "Review expired"));
        expect("{'op':'import','source':'world','from':[0,160,0],'to':[63,161,63],'target':[0,2,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[0,2,0],'to':[63,3,63]}",
                r -> require(r.getAsJsonArray("blocks").isEmpty(), r));
        expect("{'op':'import','source':'design','from':[0,160,0],'to':[63,161,63],'target':[0,2,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[63,3,63]}", r -> contains(r, "blocks", "minecraft:stone"));
        review("design_present", r -> contains(r, "presented", "true"));
        review("design_approve", r -> contains(r, "started", "true"));
        steps.add(this::checkConstruction);
        expect("{'op':'import','source':'world','from':[0,160,0],'to':[63,161,63],'target':[0,0,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[63,1,63]}", r -> contains(r, "blocks", "minecraft:stone"));
    }

    private void checkConstruction() {
        var server = Minecraft.getInstance().getSingleplayerServer();
        response = server.submit(() -> {
            var world = server.overworld();
            int found = 0;
            for (var pos : BlockPos.betweenClosed(0, 160, 0, 63, 161, 63)) {
                if (world.getBlockState(pos).is(Blocks.STONE)) {
                    found++;
                }
            }

            var actual = new JsonObject();
            actual.addProperty("found", found);
            return actual;
        });
        verify = r -> {
            if (r.get("found").getAsInt() == 8192) {
                LOGGER.info("Reviewed export passed. Empty world, projected design, then 8192 approved stone blocks");
                attempts = 0;
            } else {
                require(++attempts < 350, r);
                steps.addFirst(this::checkConstruction);
            }
        };
    }

    private void review(String operation, Consumer<JsonObject> check) {
        steps.add(() -> send(operation, parse("{'version':'" + version + "','actions':['" + request + "']}"), check));
    }

    private void control(String tool, String json, Consumer<JsonObject> check) {
        steps.add(() -> send(tool, parse(json), check));
    }

    private void page(JsonObject result) {
        ok(result);
        count += result.getAsJsonArray("blocks").size();
        if (result.has("nextOffset")) {
            require(result.get("nextOffset").getAsInt() == count, result);
            repeat("{'op':'read','offset':" + count + "}", this::page);
        } else {
            require(count == 8192, result);
        }
    }

    private void mechanics() {
        expect("{'op':'allocate','preset':'medium'}", this::allocated);
        expect("""
                {'op':'write','parts':[
                {'from':[0,0,0],'to':[15,0,15],'block':'stone'},
                {'from':[0,1,0],'to':[9,1,2],'block':'stone','shell':1},
                {'from':[1,1,1],'to':[8,1,1],'block':'air'},
                {'from':[1,1,1],'block':'water'},
                {'from':[4,1,6],'block':'barrel'},
                {'from':[4,2,6],'block':'hopper[facing=down]'},
                {'from':[6,5,6],'block':'sand'},
                {'from':[1,10,1],'to':[14,10,14],'block':'oak_leaves[distance=7,persistent=false]'},
                {'from':[10,1,6],'block':'lever[face=floor]'}]}
                """, this::ok);
        expect("""
                {'op':'run','ticks':260,'presses':[{'at':[10,1,6],'tick':220}],
                'entities':[{'at':[4,3,6],'item':'diamond','count':3},{'type':'armor_stand','at':[9,1,9]}]}
                """, r -> require("running".equals(state(r)), r));
        steps.add(() -> manage("freeze", this::ok));
        expect("{'op':'read'}", r -> {
            require("frozen".equals(state(r)), r);
            frame = r.get("elapsed").getAsInt();
        });
        expect("{'op':'read'}", r -> require(r.get("elapsed").getAsInt() == frame, r));
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'read','from':[0,0,0]}", this::completed);
        expect("{'op':'read','from':[0,1,0],'to':[15,6,15],'at':[4,1,6]}", r -> {
            require(r.get("elapsed").getAsInt() == 260, r);
            contains(r, "blocks", "5, 1, 1 minecraft:water");
            contains(r, "blocks", "6, 1, 6 minecraft:sand");
            contains(r, "blocks", "powered=true");
            contains(r, "snbt", "diamond");
            contains(r, "entities", "armor_stand");
        });

        expect("{'op':'read','from':[0,10,0],'to':[15,10,15]}", r -> {
            ok(r);
            int leaves = r.getAsJsonArray("blocks").size();
            require(leaves < 196 && leaves > 0, r);
            LOGGER.info("Water, sand, hopper to barrel, dropped items, armor stand, clock resume and 260 ticks passed. "
                    + "Random leaf changes {}", 196 - leaves);
        });
        expect("{'op':'release'}", this::ok);
    }

    private void viewing() {
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'gold_block'}]}", this::ok);
        steps.add(() -> {
            home = Minecraft.getInstance().player.position();
            manage("visit", this::ok);
        });
        waitFor("visitor display", () -> visiting(Blocks.GOLD_BLOCK));
        visitWork();
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'diamond_block'}]}", this::ok);
        waitFor("live visitor change", () -> visiting(Blocks.DIAMOND_BLOCK));
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'air'}]}", this::ok);
        waitFor("removed visitor block", () -> visiting(Blocks.AIR));
        steps.add(() -> manage("back", this::ok));
        waitFor("original position and mode", () -> {
            var player = Minecraft.getInstance().player;
            return player.isCreative() && !player.isSpectator() && player.position().distanceTo(home) < 0.1;
        });

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Spectator visit, virtual states, live update, removal and exact return passed");
        });
    }

    private void visitWork() {
        // The earlier approved export filled only the two lowest layers with stone.
        control("atelier_survey", "{'mode':'match','block':'stone','from':[0,160,0],'to':[63,168,63]}",
                r -> require(r.has("matched") && r.get("matched").getAsInt() == 8192, r));
        steps.add(() -> {
            var other = parse("{'mode':'section','from':[0,160,0],'to':[63,161,63]}");
            other.addProperty("conversation", UUID.randomUUID().toString());
            response = AtelierClient.session().link().call("atelier_survey", other);
            verify = r -> {
                contains(r, "runs", "minecraft:stone");
                require(!r.has("nextOffset") && r.getAsJsonArray("runs").size() == 1, r);
            };
        });
        expect("{'op':'import','source':'world','from':[0,160,0],'target':[0,0,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[0,0,0]}", r -> contains(r, "blocks", "minecraft:stone"));
        control("selection_claim", "{'task':'" + claim + "','regions':[{'id':1,'from':[7,163,7],"
                + "'to':[7,163,7]}]}", this::ok);
        expect("{'op':'export','from':[1,1,1],'target':[7,163,7]}", r -> contains(r, "phase", "preview"));
        review("design_present", r -> contains(r, "presented", "true"));
        review("design_approve", r -> contains(r, "started", "true"));
        steps.add(this::verifyVisitWork);
        control("selection_claim", "{'task':'" + claim + "','regions':[]}", this::ok);
    }

    private void verifyVisitWork() {
        var server = Minecraft.getInstance().getSingleplayerServer();
        response = server.submit(() -> {
            var report = new JsonObject();
            var level = server.overworld();
            report.addProperty("placed", level.getBlockState(new BlockPos(7, 163, 7)).is(Blocks.GOLD_BLOCK));
            return report;
        });
        verify = r -> {
            require(Minecraft.getInstance().player.isSpectator(), r);
            if (r.get("placed").getAsBoolean()) {
                LOGGER.info("Original world reads, import, preview, approval and construction during visit passed");
                attempts = 0;
            } else {
                require(++attempts < 150, r);
                steps.addFirst(this::verifyVisitWork);
            }
        };
    }

    private boolean visiting(Block block) {
        var client = Minecraft.getInstance();
        var player = client.player;
        // The first 8x8x8 draft is viewed from four blocks east, eight up and 7.2 north.
        return player.isSpectator() && client.level.getBlockState(player.blockPosition().offset(-3, -7, 9)).is(block);
    }

    private void waitFor(String name, BooleanSupplier condition) {
        steps.add(new Runnable() {
            @Override
            public void run() {
                if (condition.getAsBoolean()) {
                    attempts = 0;
                } else if (++attempts < 150) {
                    steps.addFirst(this);
                } else {
                    var player = Minecraft.getInstance().player;
                    throw new AssertionError("Timeout at " + name + " " + player.position() + " "
                            + player.isSpectator());
                }
            }
        });
    }

    private void safeguards() {
        steps.add(() -> manage("get", this::settings));
        configure("{'perPlayer':1,'maxUpdates':64}", this::settings);
        expect("{'op':'allocate','preset':'medium'}", this::allocated);
        steps.add(() -> {
            var packet = parse("{'op':'read'}");
            packet.addProperty("lease", lease);
            packet.addProperty("conversation", UUID.randomUUID().toString());
            response = AtelierClient.session().link().call(TOOL, packet);
            verify = r -> containsError(r, "Invalid lease");
        });

        expect("{'op':'allocate','preset':'small'}", r -> {
            require("waiting_space".equals(state(r)), r);
            second = Values.required(r, "lease");
        });
        steps.add(() -> manage(second, "freeze", this::ok));
        expect("{'op':'write','parts':[{'block':'hopper','from':[0,0,0],'to':[9,0,9]}]}", this::ok);
        expect("{'op':'run','ticks':4}", r -> {
            require("frozen".equals(Values.required(r, "state")) && r.has("halted"), r);
            require(r.get("overloads").getAsInt() == 1, r);
        });

        expect("{'op':'write','parts':[{'block':'hopper','from':[0,0,0]}]}",
                this::stillOverloaded);
        expect("""
                {'op':'write','parts':[{'block':'stone','from':[0,0,0]},{'block':'hopper','from':[0,0,0]}]}
                """, this::stillOverloaded);
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        configure("{'maxUpdates':2048}", this::settings);
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'run','ticks':4}", r -> require(r.get("resultReady").getAsBoolean(), r));
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });
        expect("{'op':'read'}", r -> require("frozen".equals(state(r)), r));
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'read'}", this::allocated);
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Cross-conversation denial, frozen queue, update budget and recovery passed");
        });

        configure("{'perPlayer':4}", this::settings);
    }

    private void stillOverloaded(JsonObject result) {
        require(result.has("halted") && "frozen".equals(Values.required(result, "state")), result);
    }

    private void waitingList() {
        // Raise the rate only for this burst so the capacity check runs independently of client speed.
        configure("{'perPlayer':20,'requestsPer100Ticks':100}", this::settings);
        var waiting = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            expect("{'op':'allocate','preset':'small'}", r -> {
                boolean queued = waiting.size() >= 20;
                require((queued ? "waiting_space" : "ready").equals(state(r)), r);
                require(r.get("queued").getAsBoolean() == queued && r.get("leaseTicks").getAsLong() == 12000, r);
                waiting.add(Values.required(r, "lease"));
            });
        }

        expect("{'op':'allocate','preset':'small'}", r -> containsError(r, "Scratch queue full"));
        steps.add(() -> manage(waiting.getLast(), "visit", r -> containsError(r, "Waiting for scratch space")));
        steps.add(() -> manage(waiting.getLast(), "freeze", r -> {
            ok(r);
            var rows = r.getAsJsonArray("entries");
            require(rows.size() == waiting.size(), r);
            var ids = waiting.iterator();
            int index = 0;
            for (var row : rows) {
                var entry = row.getAsJsonObject();
                require(ids.next().equals(Values.required(entry, "lease")), entry);
                require(entry.get("ambiguous").getAsBoolean(), entry);
                require(entry.get("allocated").getAsBoolean() == (index < 20), entry);
                require(entry.get("remaining").getAsInt() > 0, entry);
                index++;
            }

            require(Values.required(rows.get(39).getAsJsonObject(), "state").equals("frozen"), r);
        }));
        steps.add(() -> {
            lease = waiting.getLast();
            call("{'op':'read'}", r -> require("frozen".equals(state(r)) && r.get("queued").getAsBoolean(), r));
        });
        steps.add(() -> {
            lease = waiting.get(20);
            call("{'op':'read'}", r -> {
                require("waiting_space".equals(state(r)), r);
                queuedTicks = r.get("leaseTicks").getAsLong();
            });
        });
        steps.add(() -> {
            lease = waiting.removeFirst();
            call("{'op':'release'}", this::ok);
        });
        steps.add(() -> {
            lease = waiting.get(19);
            call("{'op':'read'}", r -> {
                allocated(r);
                require(!r.get("queued").getAsBoolean(), r);
                require(r.get("leaseTicks").getAsLong() > queuedTicks, r);
                LOGGER.info("20 plots and 20 queued drafts, capacity, frozen status and renewed lifetime passed");
            });
        });
        for (int i = 0; i < 39; i++) {
            steps.add(() -> {
                lease = waiting.removeLast();
                call("{'op':'release'}", this::ok);
            });
        }
        exhaustedLand();
        configure("{'perPlayer':4,'requestsPer100Ticks':20}", this::settings);
    }

    private void exhaustedLand() {
        // Only reserve bounds. No blocks are mounted or simulated for these two plots.
        String wide = "{'op':'allocate','size':[16000000,1,16000000]}";
        expect(wide, this::allocated);
        expect(wide, r -> {
            require("waiting_space".equals(state(r)), r);
            second = Values.required(r, "lease");
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
            attempts = 0;
        });
        expect("{'op':'read','from':[0,0,0]}", this::waitForLand);
        expect("{'op':'release'}", this::ok);
    }

    private void waitForLand(JsonObject result) {
        require(lease.equals(Values.required(result, "lease")), result);
        if ("waiting_space".equals(state(result))) {
            require(++attempts <= 20, result);
            pollDelay = 40;
            repeat("{'op':'read','from':[0,0,0]}", this::waitForLand);
            return;
        }

        require(attempts > 0 && "ready".equals(state(result)), result);
        LOGGER.info("Polling preserved idle disposal and promoted the same waiting lease");
    }

    private void settings(JsonObject r) {
        ok(r);
        require(r.get("allowed").getAsBoolean(), r);
        limits = r.getAsJsonObject("limits");
        revision = r.get("revision").getAsInt();
    }

    private void configure(String change, Consumer<JsonObject> check) {
        steps.add(() -> {
            var packet = limits.deepCopy();
            parse(change).entrySet().forEach(e -> packet.add(e.getKey(), e.getValue()));
            packet.addProperty("op", "save");
            packet.addProperty("revision", revision);
            response = AtelierClient.scratch(packet);
            verify = check;
        });
    }

    private void capacity() {
        expect("{'op':'limits'}", r -> {
            ok(r);
            require(r.get("maxEdge").getAsInt() == 0 && r.get("maxVolume").getAsLong() == 0
                    && r.get("maxDiskMiB").getAsInt() == 256 && r.get("usableHeight").getAsInt() == 382, r);
            require(r.getAsJsonObject("presets").size() == 8, r);
            require(r.get("perPlayer").getAsInt() == 4 && !r.has("maxAreas"), r);
            require(r.get("lifetimeMinutes").getAsInt() == 10 && r.get("requestsPer100Ticks").getAsInt() == 20, r);
        });
        expect("{'op':'allocate','size':[128,128,128]}", this::allocated);
        expect("{'op':'write','parts':[{'from':[0,0,0],'to':[127,127,127],'block':'stone'}]}", this::ok);
        expect("{'op':'read','offset':2097150}", r -> {
            contains(r, "blocks", "127, 127, 127 minecraft:stone");
            require(r.getAsJsonArray("blocks").size() == 2 && !r.has("nextOffset"), r);
        });

        configure("{'maxEdge':64,'maxVolume':262144}", this::settings);
        expect("{'op':'write','parts':[{'from':[0,0,0],'to':[127,127,127],'block':'air'},"
                + "{'from':[128,0,0],'block':'gold_block'}]}", r -> containsError(r, "Outside scratch"));
        expect("{'op':'read','from':[0,0,0]}", r -> contains(r, "blocks", "minecraft:stone"));
        expect("{'op':'allocate','size':[128,128,128]}", r -> require(r.has("error"), r));
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("2097152-cell write, last page, atomic failure and grandfathered size passed");
        });
    }

    private void plots() {
        configure("{'maxEdge':0,'maxVolume':0}", this::settings);
        expect("{'op':'allocate','size':[1,383,1]}", r -> containsError(r, "usable layers"));
        expect("{'op':'allocate','preset':'1024'}", r -> {
            allocated(r);
            contains(r, "to", "[1023,381,1023]");
        });
        expect("{'op':'write','parts':[{'from':[0,0,0],'block':'stone'},"
                + "{'from':[1023,381,1023],'block':'gold_block'}]}", this::ok);
        expect("{'op':'run','ticks':3}", this::completed);
        expect("{'op':'read'}", r -> {
            contains(r, "blocks", "1023, 381, 1023 minecraft:gold_block");
            require(r.getAsJsonArray("blocks").size() == 2, r);
        });

        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> ScratchFaultProbe.barriers(server));
            verify = r -> require(r.get("faces").getAsInt() == 6, r);
        });
        expect("{'op':'allocate','size':[8192,100,8192]}", r -> {
            second = lease;
            allocated(r);
        });

        expect("{'op':'write','parts':[{'from':[8191,99,8191],'block':'sea_lantern'}]}", this::ok);
        expect("{'op':'run','ticks':2}", this::completed);
        expect("{'op':'read','offset':4294967296}", r -> require(r.getAsJsonArray("blocks").isEmpty(), r));
        expect("{'op':'read'}", r -> contains(r, "blocks", "8191, 99, 8191 minecraft:sea_lantern"));
        steps.add(() -> {
            home = Minecraft.getInstance().player.position();
            manage("visit", this::ok);
        });
        waitFor("far sparse work", () -> viewingLarge(Blocks.SEA_LANTERN, 14));
        steps.add(() -> manage(second, "visit", this::ok));
        waitFor("other independent plot", () -> viewingLarge(Blocks.STONE, 0));
        steps.add(() -> manage("visit", this::ok));
        waitFor("sky and block light after returning", () -> viewingLarge(Blocks.SEA_LANTERN, 14));
        steps.add(() -> manage("back", this::ok));
        waitFor("return after changing plots", () -> {
            var player = Minecraft.getInstance().player;
            return player.isCreative() && !player.isSpectator() && player.position().distanceTo(home) < 0.1;
        });

        expect("{'op':'import','source':'world','from':[0,161,0],'to':[256,161,256],'target':[1,0,1]}", this::ok);
        expect("{'op':'read','source':'design','from':[64,0,64]}", r -> {
            contains(r, "blocks", "minecraft:stone");
            LOGGER.info("Automatic import across 289 columns passed");
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });

        expect("{'op':'write','parts':[{'shape':'ellipsoid','center':[512,48,512],"
                + "'radii':[160,22,160],'block':'gold_block'},{'shape':'line','width':321,"
                + "'from':[512,80,400],'to':[512,80,600],'block':'iron_block'},"
                + "{'shape':'brush','brush':'disk','center':[512,85,512],'radius':144,'block':'stone'}]}", this::ok);
        expect("{'op':'read','source':'design','from':[672,48,512]}", r -> contains(r, "blocks", "gold_block"));
        expect("{'op':'read','source':'design','from':[352,80,512]}", r -> contains(r, "blocks", "iron_block"));
        expect("{'op':'read','source':'design','from':[640,85,512]}", r -> contains(r, "blocks", "minecraft:stone"));
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Large staged ellipsoid, wide line and Axiom disk passed");
            LOGGER.info(
                    "1024 preset, six barriers, unloaded middle, 6710886400-cell sparse trial and plot visits passed");
        });
    }

    private boolean viewingLarge(Block block, int light) {
        var client = Minecraft.getInstance();
        var player = client.player;
        var target = player.blockPosition().offset(0, -6, 19);
        var level = client.level;
        return player.isSpectator() && level.getBlockState(target).is(block)
                && level.getBrightness(LightLayer.SKY, target.above()) == 15
                && level.getBrightness(LightLayer.BLOCK, target.above()) == light;
    }

    private void blockData() {
        String write = """
                {'op':'write','parts':[{'block':'barrel','from':[0,0,0],
                'nbt':{'set':[{'path':['Items'],'value':'[{Slot:0b,id:diamond,count:2}]'}]}},
                {'block':'barrel','from':[0,0,0],'nbt':{'set':[{'path':['Items','0','count'],'value':'3'}]}}]}
                """;
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect(write, r -> containsError(r, "disabled"));
        configure("{'nbtEdit':true}", r -> containsError(r, "Confirm"));
        configure("{'nbtEdit':true,'acceptNbtRisk':true,'perPlayer':1}", this::settings);
        expect(write, this::ok);
        expect("{'op':'read','at':[0,0,0],'source':'design'}", r -> contains(r, "snbt", "count:3"));
        expect("{'op':'run','ticks':3}", this::ok);
        expect("{'op':'read','at':[0,0,0]}", r -> contains(r, "snbt", "diamond"));
        steps.add(() -> manage("visit", this::ok));
        waitFor("view container", () -> Minecraft.getInstance().player.isSpectator());
        expect("{'op':'read','at':[0,0,0]}", r -> {
            contains(r, "snbt", "diamond");
            require("ready".equals(state(r)), r);
        });

        steps.add(() -> manage("back", this::ok));
        waitFor("return before NBT export", () -> Minecraft.getInstance().player.isCreative());
        expect("{'op':'export','source':'result','from':[0,0,0],'target':[0,164,0],'contents':true}", r -> {
            contains(r, "phase", "preview");
            var trial = r.getAsJsonObject("feedback").getAsJsonObject("nbtTrial");
            require(trial.get("accepted").getAsBoolean() && trial.get("samples").getAsInt() == 1
                    && trial.get("ticks").getAsInt() >= 100, r);
        });
        review("design_present", r -> contains(r, "presented", "true"));
        review("design_approve", r -> contains(r, "started", "true"));
        waitFor("written container", () -> Minecraft.getInstance().level.getBlockState(
                new BlockPos(0, 164, 0)).is(Blocks.BARREL));
        expect("{'op':'import','source':'world','from':[0,164,0],'target':[1,0,0],'contents':true}", this::ok);
        expect("{'op':'read','at':[1,0,0],'source':'design'}", r -> contains(r, "snbt", "diamond"));
        expect("{'op':'import','source':'world','from':[0,164,0],'target':[2,0,0]}", this::ok);
        expect("{'op':'export','from':[2,0,0],'target':[0,164,0],'contents':true}",
                r -> containsError(r, "Re-import with contents"));
        replaceContainers();
        // Re-use the canonical, reloaded data. The original shorthand item id is normalized by Minecraft.
        expect("{'op':'export','from':[1,0,0],'target':[1,164,0],'contents':true}",
                r -> contains(r, "phase", "preview"));
        review("design_present", r -> contains(r, "presented", "true"));
        configure("{'nbtEdit':false,'perPlayer':4}", this::settings);
        review("design_approve", r -> {
            require(r.has("error") && r.get("error").getAsString().contains("NBT"), r);
            require(Minecraft.getInstance().level.getBlockState(new BlockPos(1, 164, 0)).isAir(), r);
        });
        expect("{'op':'read','at':[0,0,0]}", r -> containsError(r, "disabled"));
        review("design_discard", this::ok);
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("NBT disabled by default, explicit consent, loaded contents, 100 ticks and revocation passed");
        });

        control("selection_claim", "{'task':'" + claim + "','regions':[]}", this::ok);
    }

    private void replaceContainers() {
        // The third hopper gains its items only from ticking. Editing either neighbor must keep that live inventory.
        for (int x = 3; x <= 5; x++) {
            expect("{'op':'import','source':'world','from':[0,164,0],'target':[" + x
                    + ",1,0],'contents':true}", this::ok);
        }
        expect("{'op':'write','parts':[{'block':'hopper[facing=down]','from':[5,0,0]}]}", this::ok);
        expect("{'op':'run','ticks':25}", this::ok);
        diamonds(3, 1, 3);
        diamonds(4, 1, 3);
        diamonds(5, 0, 3);

        expect("{'op':'import','source':'world','from':[0,164,0],'target':[3,1,0],'contents':false}", this::ok);
        expect("""
                {'op':'write','parts':[{'block':'air','from':[4,1,0]},
                {'block':'barrel','from':[4,1,0]},
                {'block':'hopper[facing=down]','from':[3,0,0],'to':[4,0,0]}]}
                """, this::ok);
        diamonds(3, 1, 0);
        diamonds(4, 1, 0);
        expect("{'op':'run','ticks':25}", this::ok);
        for (int x = 3; x <= 4; x++) {
            diamonds(x, 1, 0);
            diamonds(x, 0, 0);
        }
        diamonds(5, 0, 3);

        // Prove the receiving hopper works, even when the block above it has the same state again.
        expect("{'op':'import','source':'world','from':[0,164,0],'target':[3,1,0],'contents':true}", this::ok);
        expect("{'op':'run','ticks':25}", this::ok);
        diamonds(3, 0, 3);
        diamonds(4, 0, 0);
        diamonds(5, 0, 3);
        steps.add(() -> LOGGER.info(
                "Container replacement, explicit contents and untouched live hopper passed with exact item counts"));
    }

    private void diamonds(int x, int y, int expected) {
        expect("{'op':'read','at':[" + x + "," + y + ",0]}", r -> {
            ok(r);
            try {
                var data = TagParser.parseCompoundFully(Values.required(r, "snbt"));
                var items = data.getListOrEmpty("Items");
                if (expected == 0) {
                    require(items.isEmpty(), r);
                    return;
                }

                require(items.size() == 1, r);
                var stack = items.getCompoundOrEmpty(0);
                require("minecraft:diamond".equals(stack.getStringOr("id", "")), r);
                require(stack.getIntOr("count", 0) == expected, r);
            } catch (CommandSyntaxException invalid) {
                throw new AssertionError("Invalid container data at " + x + ", " + y, invalid);
            }
        });
    }

    private void fault() {
        var lead = new FeedbackProbe();
        steps.add(() -> {
            scope = lead.startTrial();
            notices = FeedbackProbe.resetNotices();
        });
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'stone'}]}", this::ok);
        expect("{'op':'run','ticks':1,'players':[{'at':[1,1,1]}]}", r -> containsHalt(r, "inside a solid"));
        expect("{'op':'read','from':[1,1,1]}", r -> containsHalt(r, "inside a solid"));
        expect("{'op':'run','ticks':1}", this::ok);
        expect("{'op':'allocate','preset':'small'}", r -> second = Values.required(r, "lease"));
        expect("{'op':'run','ticks':400,'async':true}", r -> require("running".equals(state(r)), r));
        steps.add(() -> observe(true, r -> {
            require(r.get("firstUnloaded").getAsBoolean(), r);
            failedDimension = Values.required(r, "dimension");
        }));

        waitFor("single lead notification", () -> FeedbackProbe.resetNotices() == notices + 1);
        waitFor("model continuation after a reset", lead::notified);
        expect("{'op':'read'}", r -> {
            containsError(r, "Invalid lease");
            lease = second;
        });
        expect("{'op':'read'}", r -> containsError(r, "Invalid lease"));
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'run','ticks':3}", this::ok);
        steps.add(() -> observe(false, r -> {
            require(!failedDimension.equals(Values.required(r, "dimension")), r);
            require(FeedbackProbe.resetNotices() == notices + 1, r);
        }));

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Unloaded old chunks, refused unowned writes, isolated bad route, reset two leases, "
                    + "sent one notification and started a fresh dimension");
        });
    }

    private void disk() {
        var lead = new FeedbackProbe();
        steps.add(() -> {
            scope = lead.startTrial();
            notices = FeedbackProbe.quotaNotices();
        });
        configure("{'maxDiskMiB':1,'perPlayer':2}", this::settings);
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'allocate','preset':'medium'}", r -> second = Values.required(r, "lease"));
        expect("{'op':'allocate','preset':'small'}", r -> {
            require("waiting_space".equals(state(r)), r);
            queuedDuringFailure = Values.required(r, "lease");
        });
        expect("{'op':'run','ticks':400,'async':true}", r -> require("running".equals(state(r)), r));
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> ScratchFaultProbe.exceedQuota(server));
            verify = r -> failedDimension = Values.required(r, "dimension");
        });

        waitFor("disk limit notification", () -> FeedbackProbe.quotaNotices() == notices + 1);
        waitFor("lead received the disk limit", lead::diskNotified);
        waitFor("over-limit directory removed", ScratchFaultProbe::discarded);
        expect("{'op':'read'}", r -> {
            containsError(r, "Invalid lease");
            lease = second;
        });
        expect("{'op':'read'}", r -> {
            containsError(r, "Invalid lease");
            lease = queuedDuringFailure;
        });
        expect("{'op':'read'}", r -> {
            require("ready".equals(state(r)) && !r.get("queued").getAsBoolean(), r);
            require(queuedDuringFailure.equals(Values.required(r, "lease")), r);
        });
        configure("{'maxDiskMiB':256,'perPlayer':4}", this::settings);
        expect("{'op':'run','ticks':1}", this::completed);
        steps.add(() -> observe(false, r -> {
            require(!failedDimension.equals(Values.required(r, "dimension")), r);
            require(FeedbackProbe.quotaNotices() == notices + 1, r);
        }));

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Per-owner disk quota stopped two leases, notified once, deleted sidecars "
                    + "and promoted the waiting lease in the new level");
        });
    }

    private void containsHalt(JsonObject result, String value) {
        require(result.has("halted") && result.get("halted").getAsString().contains(value), result);
    }

    private void observe(boolean fail, Consumer<JsonObject> check) {
        var server = Minecraft.getInstance().getSingleplayerServer();
        response = server.submit(() -> ScratchFaultProbe.observe(server, fail));
        verify = check;
    }

    private void drive() {
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("""
                {'op':'write','parts':[
                {'from':[1,2,2],'block':'create:creative_motor[facing=east]'},
                {'from':[2,2,2],'block':'create:shaft[axis=x]'},
                {'from':[3,2,2],'block':'create:clutch[axis=x]'},
                {'from':[4,2,2],'block':'create:shaft[axis=x]'}]}
                """, this::ok);
        for (boolean power : new boolean[]{false, true, false}) {
            expect("{'op':'write','parts':[{'from':[3,3,2],'block':'" + (power ? "redstone_block" : "air")
                    + "'}]}", this::ok);
            expect("{'op':'run','ticks':30}", this::ok);
            for (int x = 1; x <= 4; ++x) {
                int at = x;
                expect("{'op':'read','at':[" + x + ",2,2]}", r -> {
                    ok(r);
                    String expected = power && at == 4 ? "0.0f" : "16.0f";
                    contains(r, "snbt", "Speed:" + expected);
                    if (at == 3) {
                        contains(r, "blocks", "powered=" + power);
                    }

                    LOGGER.info("Create motor line powered={} x={} verified speed={}", power, at, expected);
                });
            }
        }
        expect("{'op':'release'}", this::ok);
    }

    private void machines() {
        steps.add(() -> manage("get", this::settings));
        configure("{'nbtEdit':true,'acceptNbtRisk':true}", this::settings);
        expect("{'op':'allocate','preset':'medium'}", this::allocated);
        var list = new StringBuilder();
        for (int x : new int[]{1, 4, 7, 10, 13}) {
            if (!list.isEmpty()) {
                list.append(',');
            }

            boolean vertical = x == 13;
            String at = "[" + x + "," + (vertical ? "3,2" : "2,1") + "]";
            String motor = "creative_motor[facing=" + (vertical ? "down" : "south") + "]";
            appendMachine(list, at, motor, vertical ? 128 : 12);
            if (x >= 7) {
                list.append(',');
                appendMachine(list, "[" + x + ",2,2]",
                        "sequenced_gearshift[axis=z,vertical=" + vertical + "]", 0);
                if (!vertical) {
                    list.append(',');
                    appendMachine(list, "[" + x + ",2,3]", "mechanical_bearing[facing=south]", 1);
                }
            }
        }

        expect("{'op':'write','parts':[" + list + "]}", this::ok);
        var parts = parse("{'parts':[" + list + "]}").getAsJsonArray("parts");
        for (boolean live : new boolean[]{false, true}) {
            if (live) {
                expect("{'op':'run','ticks':60}", this::ok);
            }

            for (var item : parts) {
                var part = item.getAsJsonObject();
                var at = part.get("from").toString();
                var block = Values.required(part, "block");
                expect("{'op':'read','from':" + at + ",'at':" + at + "}", r -> {
                    ok(r);
                    String data = Values.required(r, "snbt");
                    LOGGER.info("Create test {} {} {} {}", live ? "after" : "before", at, block, data);
                    require(data.contains("NeedsSpeedUpdate") != live, r);

                    if (part.has("nbt")) {
                        var field = part.getAsJsonObject("nbt").getAsJsonArray("set").get(0).getAsJsonObject();
                        require(data.contains("ScrollValue:" + Values.required(field, "value")), r);
                    }
                    if (block.contains("sequenced_gearshift")) {
                        // Create Fly for 26.3 serializes sequencer identifiers in lower case.
                        require(data.contains("Instructions:[{Modifier:\"forward\",Type:\"turn_angle\",Value:90},"
                                + "{Modifier:\"forward\",Type:\"end\",Value:1}]"), r);
                    }

                    if (live && !block.contains("bearing")) {
                        require(data.contains("Network:") && data.contains(at.startsWith("[13,")
                                ? "Speed:-128.0f"
                                : "Speed:12.0f"), r);
                    }
                });
            }
        }

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Create ten devices changed full NBT while retaining configured motor and bearing values");
        });
        configure("{'nbtEdit':false}", this::settings);
    }

    private void appendMachine(StringBuilder list, String at, String block, int value) {
        list.append("{'from':").append(at).append(",'block':'create:").append(block).append("'");
        if (value > 0) {
            list.append(",'nbt':{'set':[{'path':['ScrollValue'],'value':'").append(value).append("'}]}");
        }

        list.append('}');
    }

    private void completed(JsonObject result) {
        ok(result);
        if ("running".equals(state(result))) {
            repeat("{'op':'read','from':[0,0,0]}", this::completed);
        } else {
            require(result.get("resultReady").getAsBoolean(), result);
        }
    }

    private void allocated(JsonObject result) {
        require("ready".equals(state(result)), result);
        lease = Values.required(result, "lease");
    }

    private String state(JsonObject result) {
        ok(result);
        return Values.required(result, "state");
    }

    private void expect(String json, Consumer<JsonObject> check) {
        steps.add(() -> call(json, check));
    }

    private void repeat(String json, Consumer<JsonObject> check) {
        steps.addFirst(() -> call(json, check));
    }

    private void call(String json, Consumer<JsonObject> check) {
        var args = parse(json);
        if (!Set.of("allocate", "limits").contains(Values.required(args, "op"))) {
            args.addProperty("lease", lease);
        }

        ToolCatalog.expandOptions(TOOL, args);
        var op = Values.required(args, "op");
        if (op.equals("export")) {
            request = UUID.randomUUID().toString();
            version = UUID.randomUUID().toString();
            args.addProperty("request", request);
            args.addProperty("review", version);
            args.addProperty("preview", true);
        }

        if (op.equals("import") && "design".equals(Values.text(args, "source", ""))) {
            args.addProperty("review", version);
        }
        args.addProperty("agent", "Test@" + scope);
        args.addProperty("operator", step % 2);
        if (op.equals("allocate")) {
            args.addProperty("conversationTitle", "Workshop");
        }

        send(TOOL, args, check);
    }

    private JsonObject parse(String json) {
        return JsonParser.parseString(json.replace((char) 39, '"')).getAsJsonObject();
    }

    private void send(String tool, JsonObject args, Consumer<JsonObject> check) {
        args.addProperty("conversation", scope);
        verify = check;
        response = AtelierClient.session().link().call(tool, args);
    }

    private void manage(String op, Consumer<JsonObject> check) {
        manage(lease, op, check);
    }

    private void manage(String id, String op, Consumer<JsonObject> check) {
        var args = new JsonObject();
        args.addProperty("lease", id);
        args.addProperty("op", op);
        verify = check;
        response = AtelierClient.scratch(args);
    }

    private void contains(JsonObject result, String key, String value) {
        ok(result);
        require(result.has(key) && result.get(key).toString().contains(value), result);
    }

    private void containsError(JsonObject result, String value) {
        require(result.has("error") && result.get("error").toString().contains(value), result);
    }

    private void ok(JsonObject result) {
        require(!result.has("error") && !result.has("halted"), result);
    }

    private void require(boolean success, JsonObject result) {
        if (!success) {
            String details = result.toString();
            throw new AssertionError(
                    "Simulation step " + step + " " + details.substring(0, Math.min(2500, details.length())));
        }
    }
}
