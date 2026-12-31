package me.bluefunny.atelier.port;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.moulberry.axiom.AxiomServer;
import com.moulberry.axiom.hooks.MinecraftServerExt;
import com.moulberry.axiom.hooks.ServerLevelExt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;
import me.lucko.fabric.api.permissions.v0.Permissions;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.FeedbackProbe;
import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.HttpMcp;
import me.bluefunny.atelier.protocol.ToolCatalog;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.CpuProbe;
import me.bluefunny.atelier.server.ScratchFaultProbe;
import me.bluefunny.atelier.server.ScratchSpace;
import me.bluefunny.atelier.server.WorkOrigin;
import me.bluefunny.atelier.survey.WorldSurvey;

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
    private int queuedSeconds;
    private String queuedDuringFailure;
    private String interrupted;
    private ScratchFaultProbe.CreationRetry creationRetry;
    private int usableHeight;
    private VisitHome home;
    private VisitLedger visitLedger;
    private VisitDraft primaryVisit;
    private VisitDraft alternateVisit;
    private ClientLevel visitLevel;
    private volatile JsonObject visitLayout;
    private volatile int visitClears;
    private int clearsBeforeTransfer;
    private Vec3 visitTarget;
    private BlockBox compactDisplay;
    private BlockBox sparseDisplay;
    private int frame;
    private int pollDelay;
    private int count;
    private int step;
    private final AtomicInteger wireAllocations = new AtomicInteger();
    private final AtomicInteger transportLookups = new AtomicInteger();
    private HttpClient mcp;
    private int mcpSequence;
    private CompletableFuture<JsonObject> activeSample;
    private CompletableFuture<JsonObject> queuedSample;
    private CompletableFuture<JsonObject> renewal;
    private long confirmAt;
    private JsonObject lostExport;
    private boolean recoveredExport;
    private JsonObject lostAllocation;
    private JsonObject allocationLookup;
    private Runnable restoreClient;
    private Runnable restoreServer;
    private ScratchFaultProbe.Lifecycle lifecycle;

    private final Consumer<String> visitCapture;

    private SimulationProbe(Consumer<String> visitCapture) {
        this.visitCapture = visitCapture;
        steps.add(() -> FeedbackWindows.dismissIntro(AtelierClient.session()));
    }

    static SimulationProbe visit(Consumer<String> capture) {
        var probe = new SimulationProbe(capture);
        probe.large();
        probe.viewing();
        return probe;
    }

    SimulationProbe(boolean create, Consumer<String> visitCapture) {
        this(visitCapture);
        if (create) {
            drive();
            machines();
        } else {
            large();
            mechanics();
            frameContinuity();
            safeguards();
            capacity();
            plots();
            blockData();
            cancelOneValidation();
            scratchMcp();
            viewing();
            fault();
            disk();
            reviewMeasurement();
            steps.add(this::leaseLifecycle);
            waitingList();
            renewalApproval();
            steps.add(() -> {
                attempts = 0;
                checkCreationRetry();
            });
        }
    }

    boolean tick() {
        if (response != null) {
            if (!response.isDone()) {
                return false;
            }

            var result = response.join();
            response = null;
            if (verify != null) {
                verify.accept(result);
            }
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
        var id = UUID.randomUUID().toString();
        String allocation = "{'op':'allocate','chunks':[4,4],'request':'" + id + "'}";
        String lookup = "{'op':'read','request':'" + id + "'}";
        expect("{'op':'limits'}", r -> {
            ok(r);
            usableHeight = r.get("usableHeight").getAsInt();
            require(usableHeight == 384 && usableHeight == Minecraft.getInstance().level.dimensionType().height(), r);
        });
        expect(allocation, r -> {
            allocated(r);
            localBounds(r, 64, 64);
        });
        for (var query : List.of(allocation, lookup)) {
            expect(query, result -> {
                ok(result);
                require(lease.equals(Values.required(result, "lease")) && Values.flag(result, "statusOnly", false)
                        && !result.has("blocks") && !result.has("updates"), result);
            });
        }
        expect(allocation.replace("[4,4]", "[3,4]"),
                result -> containsError(result, "Allocation request already used with a different size"));
        expect("{'op':'write','parts':[{'block':'stone','from':[0,0,0],'to':[63,1,63]}]}", this::ok);
        expect("{'op':'read'}", this::page);
        expect("{'op':'write','parts':[{'block':'air','from':[0,0,0]},{'block':'glass','from':[64,0,0]}]}",
                r -> containsError(r, "Outside scratch"));
        expect("{'op':'read','from':[0,0,0],'to':[0,0,0]}", r -> contains(r, "blocks", "minecraft:stone"));
        expect("{'op':'run','ticks':2,'async':true}", r -> require("running".equals(state(r)), r));
        expect("{'op':'read','from':[63,1,63],'to':[63,1,63]}", this::completed);
        expect("{'op':'read','from':[63,1,63],'to':[63,1,63]}", r -> contains(r, "blocks", "minecraft:stone"));
        review();
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("8192 dense cells, 32 read pages, atomic bounds failure and full mount passed");
        });
        expect(lookup, result -> containsError(result, "Invalid lease"));
        expect(allocation, result -> containsError(result, "Invalid lease"));
        control("atelier_action", "{'op':'stop','stopSource':'player'}", r -> contains(r, "scope", "conversation"));
        expect(allocation, result -> containsError(result, "Invalid lease"));
    }

    private void review() {
        control("selection_claim", "{'task':'" + claim + "','regions':[{'id':1,'from':[0,160,0],"
                + "'to':[63,166,63]}]}", this::ok);
        steps.add(this::dropExportReply);
        expect("{'op':'export','source':'result','from':[0,0,0],'to':[63,1,63],'target':[0,160,0]}", r -> {
            restoreClient.run();
            contains(r, "phase", "preview");
            require(recoveredExport && r.get("planned").getAsInt() == 8192, r);
        });
        review("design_approve", r -> containsError(r, "Review expired"));
        expect("{'op':'import','source':'world','from':[0,160,0],'to':[63,161,63],'target':[0,2,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[0,2,0],'to':[63,3,63]}",
                r -> require(r.getAsJsonArray("blocks").isEmpty(), r));
        expect("{'op':'import','source':'design','from':[0,160,0],'to':[63,161,63],'target':[0,2,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[63,3,63],'to':[63,3,63]}",
                r -> contains(r, "blocks", "minecraft:stone"));
        review("design_present", r -> contains(r, "presented", "true"));
        review("design_approve", r -> contains(r, "started", "true"));
        steps.add(this::checkConstruction);
        expect("{'op':'import','source':'world','from':[0,160,0],'to':[63,161,63],'target':[0,0,0]}", this::ok);
        expect("{'op':'read','source':'design','from':[63,1,63],'to':[63,1,63]}",
                r -> contains(r, "blocks", "minecraft:stone"));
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
        expect("{'op':'allocate','preset':'medium'}", r -> {
            allocated(r);
            localBounds(r, 16, 16);
        });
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
        expect("{'op':'freeze'}", r -> {
            hold(r, "model", 0, false);
            frame = r.get("elapsed").getAsInt();
            require(frame < 260, r);
        });
        expect("{'op':'read'}", r -> {
            hold(r, "model", 0, false);
            require(r.get("elapsed").getAsInt() == frame, r);
        });
        expect("{'op':'resume'}", r -> require("running".equals(state(r)) && !r.has("freezeReason"), r));
        steps.add(() -> manage("freeze", this::ok));
        expect("{'op':'read'}", r -> {
            hold(r, "player", 0, false);
            frame = r.get("elapsed").getAsInt();
        });
        expect("{'op':'resume'}", r -> containsError(r, "protected freeze"));
        expect("{'op':'read'}", r -> {
            hold(r, "player", 0, false);
            require(r.get("elapsed").getAsInt() == frame, r);
        });
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'read','from':[0,0,0],'to':[0,0,0]}", this::completed);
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

    private void frameContinuity() {
        expect("{'op':'allocate','chunks':[1,1]}", this::allocated);
        cpuRun(1, 0, r -> {
            cpuReady(r, 1);
            require(r.get("elapsed").getAsInt() == 1, r);
        }, 0L);
        expect("{'op':'allocate','chunks':[1,1]}", r -> {
            second = lease;
            allocated(r);
        });
        steps.add(() -> {
            int floor = usableHeight - 5;
            call("""
                    {'op':'write','parts':[
                    {'from':[0,%d,0],'to':[3,%d,2],'block':'stone'},
                    {'from':[1,%d,1],'block':'sticky_piston[facing=up]'},
                    {'from':[1,%d,1],'block':'stone'},
                    {'from':[2,%d,1],'block':'lever[face=floor]'}]}
                    """.formatted(floor, floor, floor + 1, floor + 2, floor + 1), this::ok);
        });
        cpuRun(() -> roofRun(false), 0, r -> {
            cpuReady(r, 1);
            require(r.getAsJsonArray("players").get(0).getAsJsonObject().get("maxY").getAsDouble() == usableHeight - 2,
                    r);
        }, 0L);
        cpuRun(() -> roofRun(true), 0, r -> {
            var diagnostics = r.getAsJsonObject("diagnostics");
            require(!r.has("error") && !r.get("resultReady").getAsBoolean()
                    && Values.required(r, "halted").contains("Player crossed scratch boundary")
                    && "invalid_input".equals(Values.required(diagnostics, "reason"))
                    && "player probes after pistons".equals(Values.required(diagnostics, "operation"))
                    && r.get("ticks").getAsInt() == 0 && r.get("elapsed").getAsInt() == 2
                    && r.get("overloads").getAsInt() == 0
                    && r.getAsJsonArray("players").get(0).getAsJsonObject().get("maxY").getAsDouble() > usableHeight
                            - 1.8,
                    r);
        }, 0L);
        expect("{'op':'read','source':'result'}", r -> {
            containsHalt(r, "Player crossed scratch boundary");
            require(!r.get("resultReady").getAsBoolean() && "partial".equals(Values.required(r, "resultState"))
                    && "result".equals(Values.required(r, "source"))
                    && r.getAsJsonObject("diagnostics").get("lastValidFrame").isJsonNull()
                    && r.getAsJsonArray("blocks").asList().stream().anyMatch(block -> block.getAsString()
                            .equals("0, " + (usableHeight - 5) + ", 0 minecraft:stone")),
                    r);
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });
        expect("{'op':'read'}", r -> {
            cpuReady(r, 1);
            require(r.get("elapsed").getAsInt() == 1, r);
        });
        cpuRun(1, 0, r -> {
            cpuReady(r, 1);
            require(r.get("elapsed").getAsInt() == 2, r);
        }, 0L);

        cpuRun(2, 0, r -> {
            cpuReady(r, 2);
            require(r.get("elapsed").getAsInt() == 4 && r.get("overloads").getAsInt() == 0
                    && r.getAsJsonObject("diagnostics").get("slowFrames").getAsInt() == 2, r);
        }, 5_000_000L, 5_000_000L);
        cpuRun(1, 0, r -> {
            cpuHalted(r, 0, 1);
            var diagnostics = r.getAsJsonObject("diagnostics");
            require(r.get("elapsed").getAsInt() == 5 && diagnostics.get("slowFrames").getAsInt() == 3
                    && diagnostics.get("lastValidFrame").isJsonNull(), r);
        }, 5_000_000L);
        expect("{'op':'release'}", this::ok);
    }

    private String roofRun(boolean powered) {
        return "{'op':'run','ticks':1,'players':[{'at':[1," + (usableHeight - 2) + ",1]}]"
                + (powered ? ",'press':[2," + (usableHeight - 4) + ",1]" : "") + "}";
    }

    private void viewing() {
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'gold_block'}]}", this::ok);
        expect("{'op':'allocate','chunks':[1,1]}", r -> {
            second = lease;
            allocated(r);
        });
        expect("""
                {'op':'write','parts':[{'from':[2,1,2],'block':'emerald_block'},{'from':[5,0,5],'block':'stone'}]}
                """, r -> {
            ok(r);
            String alternate = lease;
            lease = second;
            second = alternate;
        });
        steps.add(() -> manage("list", r -> {
            primaryVisit = visitDraft(draftRow(r, lease), new BlockPos(1, 1, 1));
            alternateVisit = visitDraft(draftRow(r, second), new BlockPos(2, 1, 2));
            require(primaryVisit.number() != alternateVisit.number()
                    && !primaryVisit.box().equals(alternateVisit.box()), r);
            restoreClient = watchVisitDisplay();
        }));
        steps.add(() -> manage("visit", r -> containsError(r, "Unknown management action")));
        steps.add(() -> armVisitLedger(true));
        steps.add(() -> {
            rememberHome();
            manage("visitDraft", r -> {
                ok(r);
                visitLedger.checkCrossed();
            });
        });
        waitFor("only the first visitor display", () -> isolatedVisit(primaryVisit, Blocks.GOLD_BLOCK,
                alternateVisit, false));
        steps.add(() -> {
            var client = Minecraft.getInstance();
            visitLevel = client.level;
            var server = client.getSingleplayerServer();
            response = server.submit(() -> visitLedger.requestSurvey()).thenCompose(future -> future);
            verify = this::ok;
        });
        waitFor("gameplay after transfer", () -> TestWorld.screen(Minecraft.getInstance()) == null);
        var windows = new me.bluefunny.atelier.client.ui.VisitWindows();
        waitFor("draft window shortcuts and stacking", () -> windows.tick(Minecraft.getInstance(), visitCapture));
        visitWork();
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'diamond_block'}]}", this::ok);
        waitFor("live visitor change", () -> isolatedVisit(primaryVisit, Blocks.DIAMOND_BLOCK, alternateVisit, false));

        steps.add(() -> switchVisit(second));
        waitFor("the old display cleared and only the second draft loaded", () -> visitClears > clearsBeforeTransfer
                && isolatedVisit(alternateVisit, Blocks.EMERALD_BLOCK, primaryVisit, false));
        steps.add(() -> {
            String primary = lease;
            lease = second;
            call("{'op':'run','ticks':400,'async':true,'players':[{'at':[5,1,5]}]}",
                    r -> require("running".equals(state(r)), r));
            lease = primary;
        });
        waitFor("only the second draft's simulated player", () -> isolatedVisit(alternateVisit, Blocks.EMERALD_BLOCK,
                primaryVisit, true));
        steps.add(() -> switchVisit(lease));
        waitFor("the first draft and no second marker or probe", () -> visitClears > clearsBeforeTransfer
                && isolatedVisit(primaryVisit, Blocks.DIAMOND_BLOCK, alternateVisit, false));

        visitCamera("near the west edge", box -> Vec3.atLowerCornerOf(box.min()).add(1.5, 4, 8), 90, 0);
        steps.add(() -> visitCapture.accept("visit-edge-01-near"));
        visitCamera("away from every edge", box -> Vec3.atLowerCornerOf(box.min()).add(8, 4, 8), 90, 0);
        steps.add(() -> visitCapture.accept("visit-edge-02-far"));
        visitCamera("near the west edge above the build height",
                box -> Vec3.atLowerCornerOf(box.min()).add(1.5, usableHeight + 6, 8), 90, 0);
        steps.add(() -> visitCapture.accept("visit-edge-03-above-build-height"));
        crossVisitCorner(false);
        crossVisitCorner(true);
        visitCamera("below the vanilla void damage threshold",
                box -> Vec3.atLowerCornerOf(box.min()).add(8, -80, 8), 90, 0);
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            Vec3 target = visitTarget;
            response = server.submit(() -> visitLedger.watchVoid(target)).thenCompose(future -> future);
            verify = this::ok;
        });

        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'air'}]}", this::ok);
        waitFor("removed visitor block", () -> isolatedVisit(primaryVisit, Blocks.AIR, alternateVisit, false));
        steps.add(() -> armVisitLedger(false));
        steps.add(() -> {
            clearsBeforeTransfer = visitClears;
            manage("back", r -> {
                ok(r);
                visitLedger.checkCrossed();
            });
        });
        waitFor("original position, view and mode", () -> returnedHome() && visitLayout == null
                && visitClears > clearsBeforeTransfer);
        waitFor("edited visit draft after return", () -> windows.verifyReturn(Minecraft.getInstance()));
        steps.add(() -> {
            restoreClient.run();
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> {
                visitLedger.finish();
                return new JsonObject();
            });
            verify = this::ok;
        });

        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Isolated visits, live states and probes, bounded X/Z, free Y and exact return passed");
        });
    }

    private record VisitHome(Vec3 position, float yaw, float pitch, boolean flying) {
    }

    private record VisitDraft(BlockBox box, int number, String title, BlockPos marker) {
    }

    private void rememberHome() {
        var player = Minecraft.getInstance().player;
        home = new VisitHome(player.position(), player.getYRot(), player.getXRot(), player.getAbilities().flying);
    }

    private boolean returnedHome() {
        var client = Minecraft.getInstance();
        var player = client.player;
        return player.isCreative() && !player.isSpectator() && !ScratchSpace.isScratch(client.level.dimension())
                && AtelierClient.workLevel() == client.level && player.position().distanceTo(home.position()) < 0.1
                && sameAngle(player.getYRot(), home.yaw()) && sameAngle(player.getXRot(), home.pitch())
                && player.getAbilities().flying == home.flying();
    }

    private static boolean sameAngle(float actual, float expected) {
        return Math.abs(Mth.wrapDegrees(actual - expected)) < 0.1;
    }

    private VisitDraft visitDraft(JsonObject row, BlockPos localMarker) {
        var box = displayBox(row, 16, 16);
        return new VisitDraft(box, row.get("number").getAsInt(), Values.required(row, "title"),
                box.min().offset(localMarker.getX(), localMarker.getY(), localMarker.getZ()));
    }

    @SuppressWarnings("unchecked")
    private Runnable watchVisitDisplay() {
        var type = AtelierPackets.DISPLAY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        PortChecks.require(original != null, "Missing draft display receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
            var data = JsonParser.parseString(packet.json()).getAsJsonObject();
            if (Values.flag(data, "scratchHidden", false)) {
                visitLayout = null;
                ++visitClears;
            } else if (data.has("scratchPlot") || data.has("visitOrigin")) {
                require(data.has("player") && data.has("draft") && data.get("draft").isJsonObject()
                        && !data.has("drafts") && BlockPos.ZERO.equals(Values.point(data, "scratchPlot")), data);
                visitLayout = data;
            }
            original.receive(packet, handler);
        });
        return () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
        };
    }

    private boolean isolatedVisit(VisitDraft expected, Block material, VisitDraft other, boolean probe) {
        var client = Minecraft.getInstance();
        var player = client.player;
        var layout = visitLayout;
        if (!player.isSpectator() || !ScratchSpace.isScratch(client.level.dimension()) || layout == null
                || !insideVisit(player.position(), expected.box())) {
            return false;
        }
        var active = layout.getAsJsonObject("draft");
        if (active.get("number").getAsInt() != expected.number()) {
            return false;
        }
        require((visitLevel == null || visitLevel.dimension().equals(client.level.dimension()))
                && player.getName().getString().equals(Values.required(layout, "player"))
                && expected.title().equals(Values.required(active, "title"))
                && !Values.required(active, "state").isBlank()
                && expected.box().equals(displayBox(active, 16, 16)), layout);
        var origin = layout.getAsJsonObject("visitOrigin");
        require(BlockPos.containing(home.position()).equals(Values.point(origin, "position"))
                && sameAngle(origin.get("yaw").getAsFloat(), home.yaw())
                && sameAngle(origin.get("pitch").getAsFloat(), home.pitch()), layout);
        var probes = active.getAsJsonArray("probes");
        if (probe ? probes == null || probes.size() != 1 : probes != null && !probes.isEmpty()) {
            return false;
        }
        return client.level.getBlockState(expected.marker()).is(material)
                && client.level.getBlockState(other.marker()).isAir();
    }

    private static boolean insideVisit(Vec3 position, BlockBox box) {
        return position.x >= box.min().getX() && position.x < box.max().getX() + 1
                && position.z >= box.min().getZ() && position.z < box.max().getZ() + 1;
    }

    private void switchVisit(String id) {
        clearsBeforeTransfer = visitClears;
        manage(id, "visitDraft", this::ok);
    }

    private void visitCamera(String name, Function<BlockBox, Vec3> station, float yaw, float pitch) {
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            visitTarget = station.apply(primaryVisit.box());
            Vec3 target = visitTarget;
            response = server.submit(() -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                PortChecks.require(player.isSpectator() && ScratchSpace.temporary(player.serverLevel())
                        && player.teleportTo(player.serverLevel(), target.x, target.y, target.z, Set.of(), yaw, pitch),
                        "Could not position the draft visitor at " + target);
                return new JsonObject();
            });
            verify = this::ok;
        });
        waitFor(name, () -> {
            var player = Minecraft.getInstance().player;
            return player.isSpectator() && player.position().distanceTo(visitTarget) < 0.05
                    && sameAngle(player.getYRot(), yaw) && sameAngle(player.getXRot(), pitch);
        });
    }

    private void crossVisitCorner(boolean positive) {
        visitCamera(positive ? "inside the southeast corner above the draft" : "inside the northwest corner below",
                box -> positive
                        ? Vec3.atLowerCornerOf(box.max()).add(0.2, 6, 0.2)
                        : Vec3.atLowerCornerOf(box.min()).add(0.8, -6, 0.8),
                90, 0);
        steps.add(() -> {
            var player = Minecraft.getInstance().player;
            double direction = positive ? 1.25 : -1.25;
            // The local spectator sends a real movement packet across both edges in the next player tick.
            player.setPos(visitTarget.x + direction, visitTarget.y + 0.25, visitTarget.z + direction);
        });
        waitFor(positive ? "corrected southeast corner" : "corrected northwest corner", () -> {
            var player = Minecraft.getInstance().player;
            var box = primaryVisit.box();
            double halfWidth = player.getBbWidth() / 2.0;
            var corrected = positive
                    ? Vec3.atLowerCornerOf(box.max()).add(1 - halfWidth, 6.25, 1 - halfWidth)
                    : Vec3.atLowerCornerOf(box.min()).add(halfWidth, -5.75, halfWidth);
            return player.isSpectator() && player.position().distanceTo(corrected) < 0.08;
        });
    }

    private void armVisitLedger(boolean entering) {
        var server = Minecraft.getInstance().getSingleplayerServer();
        response = server.submit(() -> {
            if (entering) {
                visitLedger = new VisitLedger(server.getPlayerList().getPlayers().getFirst());
            }
            visitLedger.arm(entering);
            return new JsonObject();
        });
        verify = this::ok;
    }

    private static final class VisitLedger {
        private static final int MAX_SENDS = 1024;
        private static final int CREDITS_PER_SEND = 20;
        private static final int CAPACITY = MAX_SENDS * CREDITS_PER_SEND;
        private static final int REFILL = 1024;
        private static final String READ = "atelier.read";
        private static final BlockPos COLD = new BlockPos(3072, 176, -3072);
        private static final ResourceLocation BEFORE = ResourceLocation.fromNamespaceAndPath("atelier",
                "visit_ledger_before");

        private ServerPlayer player;
        private final float homeHealth;
        private final Object2IntMap<?> dispatch;
        private final Object limiter;
        private CompletableFuture<Void> crossing;
        private boolean entering;
        private int before;
        private CompletableFuture<JsonObject> surveyed;
        private CompletableFuture<Boolean> survey;
        private int partial;
        private int surveyDeadline;
        private boolean sawPending;
        private boolean denyHomeRead;
        private CompletableFuture<JsonObject> voidObservation;
        private Vec3 voidTarget;
        private int voidDeadline;

        VisitLedger(ServerPlayer player) {
            this.player = player;
            homeHealth = player.getHealth();
            dispatch = nativeDispatch(player.serverLevel().getServer());
            limiter = AxiomServer.getBlockEntityDecompressionLimiter(player);
            PermissionCheckEvent.EVENT.register((source, node) -> {
                if (!denyHomeRead || !(source instanceof CommandSourceStack stack)
                        || stack.getEntity() != this.player || !READ.equals(node)) {
                    return TriState.DEFAULT;
                }
                return ScratchSpace.temporary(stack.getLevel()) ? TriState.TRUE : TriState.FALSE;
            });
            var change = ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD;
            // Bracket Axiom's default-phase dimension change listener without allowing a refill tick.
            change.addPhaseOrdering(BEFORE, Event.DEFAULT_PHASE);
            change.register(BEFORE, (actor, from, to) -> {
                if (boundary(actor, from, to)) {
                    before = credits();
                }
            });
            change.register((actor, from, to) -> {
                if (boundary(actor, from, to)) {
                    try {
                        checkPartial(before);
                        PortChecks.require(credits() == before,
                                "Dispatch balance changed on " + (entering ? "entry" : "return"));
                        checkLimiter();
                        crossing.complete(null);
                    } catch (AssertionError failure) {
                        crossing.completeExceptionally(failure);
                    }
                }
            });
            var start = ServerTickEvents.START_WORLD_TICK;
            // The server tick has accounted for the player; the home level has not processed its queue yet.
            start.addPhaseOrdering(BEFORE, Event.DEFAULT_PHASE);
            start.register(BEFORE, this::checkSurvey);
            ServerTickEvents.END_SERVER_TICK.register(this::endTick);
        }

        private static Object2IntMap<?> nativeDispatch(MinecraftServer game) {
            try {
                var field = AxiomServer.class.getDeclaredField("availableDispatchSends");
                field.setAccessible(true);
                return (Object2IntMap<?>) field.get(((MinecraftServerExt) game).axiom$getAxiomServer());
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("Could not read the native dispatch ledger", failure);
            }
        }

        private int credits() {
            return dispatch.getOrDefault(player.getUUID(), -1);
        }

        void arm(boolean entering) {
            PortChecks.require(ScratchSpace.temporary(player.serverLevel()) != entering,
                    "Wrong side of the visit boundary");
            this.entering = entering;
            debit();
            crossing = new CompletableFuture<>();
        }

        void checkCrossed() {
            PortChecks.require(crossing.isDone(), "Did not observe the expected visit boundary");
            crossing.join();
        }

        private boolean boundary(ServerPlayer actor, ServerLevel from, ServerLevel to) {
            if (actor != player || crossing == null || crossing.isDone()) {
                return false;
            }
            var home = from.getServer().overworld();
            return entering ? from == home && ScratchSpace.temporary(to) : ScratchSpace.temporary(from) && to == home;
        }

        private void debit() {
            int balance = credits();
            int sends = Math.max(1, balance / CREDITS_PER_SEND - 80);
            PortChecks.require(AxiomServer.consumeDispatchSends(player, sends, MAX_SENDS),
                    "Could not debit native dispatch");
            int remaining = credits();
            checkPartial(remaining);
            PortChecks.require(remaining < balance, "Native dispatch was not debited");
            checkLimiter();
        }

        private static void checkPartial(int balance) {
            PortChecks.require(balance > 0 && balance < CAPACITY, "Expected a partial dispatch balance: " + balance);
        }

        private void checkLimiter() {
            PortChecks.require(limiter != null && AxiomServer.getBlockEntityDecompressionLimiter(player) == limiter,
                    "The visitor lost its native decompression limiter");
        }

        CompletableFuture<JsonObject> requestSurvey() {
            surveyDeadline = player.serverLevel().getServer().getTickCount() + 240;
            surveyed = new CompletableFuture<>();
            return surveyed;
        }

        CompletableFuture<JsonObject> watchVoid(Vec3 target) {
            voidTarget = target;
            // Observe several vanilla damage intervals rather than just the initial teleport.
            voidDeadline = player.serverLevel().getServer().getTickCount() + 30;
            voidObservation = new CompletableFuture<>();
            return voidObservation;
        }

        private void endTick(MinecraftServer game) {
            if (player == null || game != player.serverLevel().getServer()) {
                return;
            }
            if (voidObservation != null && !voidObservation.isDone()) {
                if (!player.isSpectator() || !ScratchSpace.temporary(player.serverLevel())
                        || player.position().distanceTo(voidTarget) >= 0.1 || player.getHealth() != homeHealth) {
                    voidObservation.completeExceptionally(new AssertionError(
                            "Void changed the visitor: " + player.position() + ", spectator=" + player.isSpectator()
                                    + ", health=" + player.getHealth() + " instead of " + homeHealth));
                } else if (game.getTickCount() >= voidDeadline) {
                    voidObservation.complete(new JsonObject());
                }
            }
            if (crossing != null && !crossing.isDone() && credits() >= CAPACITY - REFILL) {
                // Keep headroom if the live packet has not arrived before the bucket nearly refills.
                try {
                    debit();
                } catch (AssertionError failure) {
                    crossing.completeExceptionally(failure);
                }
            }
            if (surveyed == null || surveyed.isDone()) {
                return;
            }
            if (game.getTickCount() >= surveyDeadline) {
                surveyed.completeExceptionally(
                        new AssertionError("Timed out waiting for the original survey and refill"));
                return;
            }
            if (survey != null || !AxiomServer.canUseAxiom(player) || pending(player.serverLevel())) {
                return;
            }
            try {
                var home = game.overworld();
                PortChecks.require(player.isSpectator() && ScratchSpace.temporary(player.serverLevel())
                        && WorkOrigin.level(player) == home && WorldSurvey.canRead(player),
                        "Expected a spectator with original-world read access");
                denyHomeRead = true;
                try {
                    PortChecks.require(
                            Permissions.getPermissionValue(player.createCommandSourceStack(), READ) == TriState.TRUE
                                    && !WorldSurvey.canRead(player),
                            "A camera-only read grant authorized the original world");
                } finally {
                    denyHomeRead = false;
                }
                PortChecks.require(home.getChunkSource().getChunkNow(COLD.getX() >> 4, COLD.getZ() >> 4) == null,
                        "The remote survey needs an unloaded home chunk");
                debit();
                partial = credits();
                survey = WorldSurvey.read(player, BlockBox.of(COLD), true).thenApply(view -> {
                    var chunk = view.chunk(COLD);
                    return chunk != null && chunk.getLevel() == home && player.isSpectator()
                            && ScratchSpace.temporary(player.serverLevel())
                            && view.state(COLD) == chunk.getBlockState(COLD);
                });
                PortChecks.require(!survey.isDone() && pending(home),
                        "The cold read did not enter the original native queue");
            } catch (RuntimeException | AssertionError failure) {
                surveyed.completeExceptionally(failure);
            }
        }

        private void checkSurvey(ServerLevel home) {
            if (player == null || surveyed == null || surveyed.isDone() || survey == null
                    || home != player.serverLevel().getServer().overworld()) {
                return;
            }
            try {
                PortChecks.require(
                        player.isSpectator() && player.serverLevel() != home && AxiomServer.canUseAxiom(player)
                                && !pending(player.serverLevel()),
                        "Expected only the active visitor's original queue to be busy");
                checkLimiter();
                int balance = credits();
                if (pending(home)) {
                    PortChecks.require(balance == partial,
                            "Dispatch refilled during an original-world load: " + balance);
                    sawPending |= !survey.isDone();
                } else {
                    PortChecks.require(sawPending && survey.isDone() && survey.join(),
                            "The visitor did not finish a queued read in the original world");
                    PortChecks.require(balance > partial && balance <= partial + REFILL,
                            "Dispatch did not resume with one normal refill: " + balance + " after " + partial);
                    surveyed.complete(new JsonObject());
                }
            } catch (RuntimeException | AssertionError failure) {
                surveyed.completeExceptionally(failure);
            }
        }

        private boolean pending(ServerLevel level) {
            return ((ServerLevelExt) level).axiom$getChunkLoadProvider().hasPendingTasks(player.getUUID());
        }

        void finish() {
            try {
                checkLimiter();
            } finally {
                player = null;
            }
        }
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
        expect("{'op':'read','source':'design','from':[0,0,0],'to':[0,0,0]}",
                r -> contains(r, "blocks", "minecraft:stone"));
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
        steps.add(() -> manage("get", r -> {
            settings(r);
            require(!limits.has("maxUpdates"), r);
        }));
        expect("{'op':'limits'}", r -> {
            ok(r);
            require(!r.has("maxUpdates") && !r.has("lifetimeMinutes") && !r.has("queueMinutes"), r);
        });
        configure("{'perPlayer':2}", this::settings);
        expect("{'op':'allocate','chunks':[2,2]}", this::allocated);
        expect("{'op':'write','parts':[{'block':'hopper','from':[0,0,0],'to':[31,2,31]}]}", this::ok);
        // Count real hopper ticks in one live frame, without relying on mount work or elapsed wall time.
        cpuRun(1, 3072, r -> cpuReady(r, 1), 0L);
        expect("{'op':'allocate','preset':'medium'}", r -> {
            second = lease;
            allocated(r);
        });
        steps.add(() -> {
            var packet = parse("{'op':'read'}");
            packet.addProperty("lease", lease);
            packet.addProperty("conversation", UUID.randomUUID().toString());
            response = AtelierClient.session().link().call(TOOL, packet);
            verify = r -> containsError(r, "Invalid lease");
        });
        expect("{'op':'write','parts':[{'block':'hopper','from':[0,0,0],'to':[9,0,9]}]}", this::ok);
        // Two slow frames, a frame exactly at the limit, then the three consecutive overruns.
        cpuRun(7, 0, r -> cpuHalted(r, 5, 1),
                31_999_999L, 4_000_001L, 4_000_000L, 4_000_001L, 4_000_001L, 4_000_001L);
        steps.add(() -> {
            String first = lease;
            lease = second;
            second = first;
        });
        // The already-mounted control must not inherit the first draft's slow-frame streak.
        cpuRun(1, 3072, r -> cpuReady(r, 1), 4_000_001L);
        expect("""
                {'op':'write','parts':[{'block':'air','from':[0,0,0],'to':[31,2,31]},
                {'block':'hopper','from':[31,2,31]}]}
                """, this::ok);
        expect("{'op':'run','ticks':400,'async':true}", r -> require("running".equals(state(r)), r));
        expect("{'op':'freeze'}", r -> hold(r, "model", 0, false));
        expect("{'op':'stop'}", r -> {
            hold(r, "model", 0, false);
            staticOnly(r, false);
        });
        expect("{'op':'resume'}", r -> require("ready".equals(state(r)), r));
        expect("{'op':'read','source':'design','from':[31,2,31],'to':[31,2,31]}",
                r -> contains(r, "blocks", "minecraft:hopper"));
        cpuRun(1, 1, r -> cpuReady(r, 1), 0L);
        expect("{'op':'stop'}", r -> staticOnly(r, false));
        cpuRun(1, 0, r -> overload(r, 1, "correction", false), 32_000_000L);
        expect("{'op':'reset'}", r -> {
            hold(r, "correction", 0, true);
            staticOnly(r, true);
        });
        expect("{'op':'reset'}", r -> containsError(r, "one autonomous reset"));
        expect("{'op':'read','source':'design','from':[31,2,31],'to':[31,2,31]}",
                r -> contains(r, "blocks", "minecraft:hopper"));
        expect("{'op':'write','parts':[{'block':'hopper','from':[31,2,31]}]}",
                r -> hold(r, "correction", 0, true));
        expect("{'op':'run','ticks':1}", r -> containsError(r, "revise"));
        revise("glass", 0, true);
        cpuRun(1, 1, r -> cpuReady(r, 1), 0L);
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });

        configure("{'perPlayer':1}", this::settings);
        expect("{'op':'allocate','preset':'small'}", r -> {
            require("waiting_space".equals(state(r)) && r.get("queued").getAsBoolean(), r);
            second = Values.required(r, "lease");
        });
        expect("{'op':'write','parts':[{'block':'hopper','from':[0,0,0]}]}", r -> cpuHalted(r, 5, 1));
        expect("""
                {'op':'write','parts':[{'block':'stone','from':[0,0,0]},{'block':'hopper','from':[0,0,0]}]}
                """, r -> cpuHalted(r, 5, 1));
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        expect("{'op':'stop'}", r -> stoppedForRedesign(r, "correction", 1));
        expect("{'op':'read','source':'design','from':[0,0,0],'to':[0,0,0]}",
                r -> contains(r, "blocks", "minecraft:hopper"));
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        expect("{'op':'resume'}", r -> containsError(r, "protected freeze"));
        revise("stone", 1, false);
        cpuRun(4, 0, r -> cpuReady(r, 4), 0L, 0L, 0L, 0L);
        cpuRun(4, 0, r -> overload(r, 2, "correction", false), 32_000_000L);
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        revise("glass", 2, false);
        cpuRun(4, 0, r -> overload(r, 3, "reset_required", false), 32_000_000L);
        expect("{'op':'run','ticks':4}", r -> containsError(r, "Reset and redesign"));
        expect("{'op':'write','parts':[{'block':'gold_block','from':[15,0,0]}]}",
                r -> containsError(r, "Reset and redesign"));
        expect("{'op':'stop'}", r -> stoppedForRedesign(r, "reset_required", 3));
        expect("{'op':'run','ticks':4}", r -> containsError(r, "Reset and redesign"));
        expect("{'op':'reset'}", r -> {
            hold(r, "correction", 0, true);
            staticOnly(r, true);
        });
        expect("{'op':'read','source':'design','from':[15,0,0],'to':[15,0,0]}",
                r -> contains(r, "blocks", "minecraft:glass"));
        expect("{'op':'write','parts':[{'block':'glass','from':[15,0,0]}]}",
                r -> hold(r, "correction", 0, true));
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        expect("{'op':'reset'}", r -> containsError(r, "one autonomous reset"));
        revise("gold_block", 0, true);
        cpuRun(4, 0, r -> overload(r, 1, "correction", true), 32_000_000L);
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        revise("iron_block", 1, true);
        cpuRun(4, 0, r -> overload(r, 2, "correction", true), 32_000_000L);
        expect("{'op':'run','ticks':4}", r -> containsError(r, "revise"));
        revise("diamond_block", 2, true);
        cpuRun(4, 0, r -> overload(r, 3, "inspection", true), 32_000_000L);
        expect("{'op':'reset'}", r -> containsError(r, "player to inspect"));
        expect("{'op':'run','ticks':4}", r -> containsError(r, "player to inspect"));
        expect("{'op':'stop'}", r -> containsError(r, "player to inspect"));
        expect("{'op':'read','source':'result'}", r -> {
            overload(r, 3, "inspection", true);
            require("result".equals(Values.required(r, "source"))
                    && "partial".equals(Values.required(r, "resultState")), r);
        });
        expect("{'op':'resume'}", r -> containsError(r, "protected freeze"));
        steps.add(() -> manage("list", r -> require(Values.flag(draftRow(r, lease), "mayResume", false), r)));
        steps.add(FeedbackWindows::openValidations);
        waitFor("inspection recovery control", () -> FeedbackWindows.draftControlReady("atelier.scratch.resume"));
        steps.add(() -> visitCapture.accept("scratch-inspection-required"));
        steps.add(() -> clickSetting("atelier.scratch.resume"));
        steps.add(() -> checkModelStatus(r -> "ready".equals(Values.required(r, "state"))
                && r.get("overloads").getAsInt() == 0 && r.get("resetUsed").getAsBoolean()));
        steps.add(() -> TestWorld.resume(Minecraft.getInstance()));
        expect("{'op':'read','source':'design','from':[15,0,0],'to':[15,0,0]}",
                r -> contains(r, "blocks", "minecraft:diamond_block"));
        cpuRun(4, 0, r -> cpuReady(r, 4), 0L, 0L, 0L, 0L);
        steps.add(() -> manage("list", r -> {
            var queued = draftRow(r, second);
            require("waiting_space".equals(state(queued)) && queued.get("overloads").getAsInt() == 0
                    && !queued.get("resetUsed").getAsBoolean() && !queued.get("expired").getAsBoolean(), queued);
        }));
        steps.add(() -> manage(second, "freeze", this::ok));
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });
        expect("{'op':'read'}", r -> {
            hold(r, "player", 0, false);
            require(r.get("queued").getAsBoolean(), r);
        });
        expect("{'op':'resume'}", r -> containsError(r, "protected freeze"));
        expect("{'op':'stop'}", r -> containsError(r, "Draft frozen"));
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'read'}", this::allocated);
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info(
                    "Model and player freezes, stop versus reset, two sequences of three overloads and recovery passed");
        });

        configure("{'perPlayer':4}", this::settings);
    }

    private void revise(String block, int overloads, boolean used) {
        expect("{'op':'write','parts':[{'block':'" + block + "','from':[15,0,0]}]}", r -> {
            require("ready".equals(state(r)) && !r.has("freezeReason")
                    && r.get("overloads").getAsInt() == overloads && r.get("resetUsed").getAsBoolean() == used, r);
        });
    }

    private void overload(JsonObject result, int count, String reason, boolean used) {
        cpuHalted(result, 0, count);
        require(reason.equals(Values.required(result, "freezeReason"))
                && result.get("resetUsed").getAsBoolean() == used, result);
    }

    private void hold(JsonObject result, String reason, int count, boolean used) {
        require("frozen".equals(state(result)) && reason.equals(Values.required(result, "freezeReason"))
                && result.get("overloads").getAsInt() == count && result.get("resetUsed").getAsBoolean() == used
                && !result.get("expired").getAsBoolean(), result);
    }

    private void staticOnly(JsonObject result, boolean used) {
        ok(result);
        require(result.get("overloads").getAsInt() == 0 && result.get("resetUsed").getAsBoolean() == used, result);
        noResult(result);
    }

    private void stoppedForRedesign(JsonObject result, String reason, int count) {
        hold(result, reason, count, false);
        noResult(result);
    }

    private void noResult(JsonObject result) {
        require(result.get("elapsed").getAsInt() == 0 && !result.get("resultReady").getAsBoolean(), result);
    }

    private void cpuRun(int ticks, int minimumUpdates, Consumer<JsonObject> check, long... spent) {
        cpuRun("{'op':'run','ticks':" + ticks + "}", minimumUpdates, check, spent);
    }

    private void cpuRun(String request, int minimumUpdates, Consumer<JsonObject> check, long... spent) {
        cpuRun(() -> request, minimumUpdates, check, spent);
    }

    private void cpuRun(Supplier<String> request, int minimumUpdates, Consumer<JsonObject> check, long... spent) {
        cpuRun(request, minimumUpdates, check, false, spent);
    }

    private void cpuRun(Supplier<String> request, int minimumUpdates, Consumer<JsonObject> check, boolean expire,
            long... spent) {
        steps.add(() -> cpuProbe((server, id) -> CpuProbe.arm(server, id, spent)));
        steps.add(() -> call(request.get(), result -> {
            check.accept(result);
            var metrics = result.getAsJsonObject("diagnostics");
            require(metrics.get("updates").getAsInt() >= minimumUpdates
                    && metrics.get("workNanos").getAsLong() == spent[spent.length - 1]
                    && "thread_cpu".equals(Values.required(metrics, "timingSource")), result);
        }));
        steps.add(() -> cpuProbe(expire ? CpuProbe::verifyAndExpire : CpuProbe::verify));
    }

    private void cpuProbe(BiConsumer<MinecraftServer, String> operation) {
        var server = Minecraft.getInstance().getSingleplayerServer();
        String id = lease;
        response = server.submit(() -> {
            operation.accept(server, id);
            return new JsonObject();
        });
        verify = this::ok;
    }

    private void cpuReady(JsonObject result, int ticks) {
        require("ready".equals(state(result)) && result.get("resultReady").getAsBoolean()
                && result.get("ticks").getAsInt() == ticks, result);
    }

    private void cpuHalted(JsonObject result, int ticks, int overloads) {
        require(!result.has("error") && "frozen".equals(Values.required(result, "state")) && result.has("halted")
                && "cpu_budget".equals(Values.required(result.getAsJsonObject("diagnostics"), "reason")), result);
        require(result.get("ticks").getAsInt() == ticks && result.get("overloads").getAsInt() == overloads, result);
    }

    private void waitingList() {
        // Raise the rate only for this burst so the capacity check runs independently of client speed.
        configure("{'perPlayer':20,'requestsPer100Ticks':100,'lifetimeMinutes':10,'queueMinutes':2}", this::settings);
        steps.add(() -> TestWorld.settings(Minecraft.getInstance()));
        waitFor("scratch settings tab", () -> settingsButton("atelier.scratch.tab") != null);
        steps.add(() -> clickSetting("atelier.scratch.tab"));
        waitFor("advanced scratch settings", () -> settingsButton("atelier.advanced") != null);
        steps.add(() -> clickSetting("atelier.advanced"));
        waitFor("independent lease and queue settings", () -> FeedbackWindows.scratchClocksVisible(10, 2));
        steps.add(() -> visitCapture.accept("scratch-separate-clocks"));
        steps.add(() -> TestWorld.resume(Minecraft.getInstance()));

        var waiting = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            String allocation = i % 2 == 0 ? "{'op':'allocate','chunks':[2,1]}" : "{'op':'allocate','preset':'small'}";
            expect(allocation, r -> {
                boolean queued = waiting.size() >= 20;
                require((queued ? "waiting_space" : "ready").equals(state(r)), r);
                require(r.get("queued").getAsBoolean() == queued, r);
                waiting.add(Values.required(r, "lease"));
            });
        }

        expect("{'op':'allocate','preset':'small'}", r -> containsError(r, "Scratch queue full"));
        steps.add(() -> manage(waiting.getLast(), "visitDraft", r -> containsError(r, "Waiting for scratch space")));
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
            queuedSeconds = draftRow(r, waiting.get(20)).get("remaining").getAsInt();
            require(queuedSeconds > 0 && queuedSeconds <= 120
                    && draftRow(r, waiting.getFirst()).get("remaining").getAsInt() > 120, r);
        }));
        steps.add(() -> {
            lease = waiting.getLast();
            call("{'op':'read'}", r -> require("frozen".equals(state(r)) && r.get("queued").getAsBoolean(), r));
        });
        steps.add(() -> {
            lease = waiting.get(20);
            call("{'op':'read'}", r -> require("waiting_space".equals(state(r)) && !r.has("remaining"), r));
        });
        steps.add(() -> {
            lease = waiting.removeFirst();
            call("{'op':'release'}", this::ok);
        });
        steps.add(() -> {
            lease = waiting.get(19);
            call("{'op':'read'}", r -> {
                require(lease.equals(Values.required(r, "lease")), r);
                allocated(r);
                localBounds(r, 32, 16);
                require(!r.get("queued").getAsBoolean() && !r.has("remaining"), r);
            });
        });
        steps.add(() -> manage("list", r -> {
            int remaining = draftRow(r, lease).get("remaining").getAsInt();
            require(remaining > queuedSeconds && remaining <= 600, r);
            LOGGER.info("20 plots and 20 queued drafts, capacity, frozen status and fresh allocation lifetime passed");
        }));
        for (int i = 0; i < 39; i++) {
            steps.add(() -> {
                lease = waiting.removeLast();
                call("{'op':'release'}", this::ok);
            });
        }
        exhaustedLand();
        configure("{'perPlayer':4,'requestsPer100Ticks':20,'queueMinutes':10}", this::settings);
    }

    private void renewalApproval() {
        var lead = new FeedbackProbe();
        steps.add(() -> {
            scope = lead.startTrial();
            var session = AtelierClient.session();
            session.conversations().select(session);
        });
        waitFor("renewal conversation ready", () -> {
            var session = AtelierClient.session();
            return session.ready() && session.conversations().active() == session;
        });

        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'write','parts':[{'block':'emerald_block','from':[15,0,0]}]}", this::ok);
        cpuRun(() -> "{'op':'run','ticks':1}", 0, r -> overload(r, 1, "correction", false), true, 32_000_000L);
        expect("{'op':'read','source':'design','from':[15,0,0],'to':[15,0,0]}", this::expiredDesign);
        steps.add(() -> manage("list", r -> {
            var row = draftRow(r, lease);
            require(Values.flag(row, "expired", false) && row.get("remaining").getAsInt() == 0
                    && row.get("renewVersion").getAsJsonPrimitive().isString(), row);
        }));
        expect("{'op':'renew'}", r -> containsError(r, "player approval"));
        expect("{'op':'resume'}", r -> containsError(r, "protected freeze"));
        expect("{'op':'stop'}", r -> containsError(r, "Draft expired"));

        renewalQuestion(lead, "atelier.prompt.deny", "scratch-renewal-decline");
        expect("{'op':'read','source':'design','from':[15,0,0],'to':[15,0,0]}", this::expiredDesign);
        renewalQuestion(lead, "atelier.scratch.renew", "scratch-renewal-approve");
        steps.add(() -> {
            var args = parse("{'op':'read','source':'design','from':[15,0,0],'to':[15,0,0]}");
            args.addProperty("lease", lease);
            response = lead.modelScratch(args);
            verify = r -> {
                modelPrivacy(r);
                overload(r, 1, "correction", false);
                require(!Values.flag(r, "expired", true) && r.getAsJsonArray("blocks").toString()
                        .contains("minecraft:emerald_block"), r);
            };
        });
        expect("{'op':'run','ticks':1}", r -> containsError(r, "revise"));
        revise("lapis_block", 1, false);
        cpuRun(() -> "{'op':'run','ticks':1}", 0, r -> cpuReady(r, 1), true, 0L);

        steps.add(FeedbackWindows::openValidations);
        waitFor("management renewal control", () -> FeedbackWindows.draftControlReady("atelier.scratch.renew"));
        waitFor("armed management renewal", () -> {
            if (settingsButton("atelier.scratch.confirm_renew") != null) {
                return true;
            }
            if (settingsButton("atelier.scratch.renew") != null) {
                clickSetting("atelier.scratch.renew");
            }
            return false;
        });
        steps.add(() -> {
            confirmAt = System.nanoTime() + 350_000_000L;
            visitCapture.accept("scratch-management-renewal");
        });
        expect("{'op':'read'}", r -> require(Values.flag(r, "expired", false), r));
        waitFor("management renewal click guard", () -> System.nanoTime() >= confirmAt);
        steps.add(() -> checkModelStatus(r -> !Values.flag(r, "expired", true)
                && Values.flag(r, "resultReady", false) && r.get("overloads").getAsInt() == 1, () -> {
                    if (settingsButton("atelier.scratch.confirm_renew") != null) {
                        clickSetting("atelier.scratch.confirm_renew");
                    }
                }));
        waitFor("manual release control", () -> FeedbackWindows.draftControlReady("atelier.scratch.destroy"));
        steps.add(() -> {
            require(!Screen.hasShiftDown(), new JsonObject());
            clickSetting("atelier.scratch.destroy");
        });
        waitFor("manual release confirmation", () -> FeedbackWindows.draftControlReady("atelier.scratch.confirm"));
        steps.add(() -> {
            confirmAt = System.nanoTime() + 350_000_000L;
            visitCapture.accept("scratch-manual-release");
        });
        expect("{'op':'read'}", r -> cpuReady(r, 1));
        waitFor("manual release click guard", () -> System.nanoTime() >= confirmAt);
        steps.add(() -> clickSetting("atelier.scratch.confirm"));
        steps.add(() -> checkModelStatus(r -> r.has("error") && Values.required(r, "error").contains("Invalid lease")));
        steps.add(() -> manage("list", r -> {
            require(r.getAsJsonArray("entries").isEmpty(), r);
            LOGGER.info("Draft renewal decisions, overload preservation and confirmed manual release passed");
        }));
        steps.add(() -> TestWorld.resume(Minecraft.getInstance()));
    }

    private void renewalQuestion(FeedbackProbe lead, String key, String screenshot) {
        steps.add(() -> {
            var client = Minecraft.getInstance();
            var session = AtelierClient.session();
            require(session.team().question() == null, new JsonObject());
            client.setScreen(new AtelierScreen(session, session.anchors()));
            var args = parse("{'op':'renew'}");
            args.addProperty("lease", lease);
            renewal = lead.modelScratch(args);
        });
        waitFor("player renewal approval prompt", () -> {
            if (renewal.isDone()) {
                throw new AssertionError("Renewal exited before player input: " + renewal.join());
            }
            var question = AtelierClient.session().team().question();
            return question != null && question.approval()
                    && question.choices()
                            .equals(List.of(I18n.get("atelier.scratch.renew"), I18n.get("atelier.prompt.deny")))
                    && settingsButton(key) != null;
        });
        steps.add(() -> confirmAt = System.nanoTime() + 350_000_000L);
        waitFor("renewal approval surface", () -> System.nanoTime() >= confirmAt && settingsButton(key) != null);
        steps.add(() -> visitCapture.accept(screenshot));
        steps.add(() -> clickSetting(key));
        waitFor("player renewal decision receipt", () -> renewal.isDone());
        steps.add(() -> {
            var decision = renewal.join();
            modelPrivacy(decision);
            require(AtelierClient.session().team().question() == null, decision);
            if ("atelier.scratch.renew".equals(key)) {
                require(Values.flag(decision, "renewed", false) && decision.size() == 1, decision);
            } else {
                containsError(decision, "declined scratch renewal");
                require(!decision.has("renewed"), decision);
            }
            TestWorld.resume(Minecraft.getInstance());
        });
    }

    private void expiredDesign(JsonObject result) {
        require(!result.has("error") && "frozen".equals(Values.required(result, "state"))
                && Values.flag(result, "expired", false) && "expired".equals(Values.required(result, "freezeReason"))
                && result.get("overloads").getAsInt() == 1 && !Values.flag(result, "resetUsed", true)
                && result.getAsJsonArray("blocks").toString().contains("minecraft:emerald_block"), result);
    }

    private void checkModelStatus(Predicate<JsonObject> check) {
        checkModelStatus(check, () -> {
        });
    }

    private void checkModelStatus(Predicate<JsonObject> check, Runnable beforeRead) {
        beforeRead.run();
        call("{'op':'read'}", result -> {
            if (check.test(result)) {
                attempts = 0;
            } else {
                require(++attempts < 60, result);
                steps.addFirst(() -> checkModelStatus(check, beforeRead));
            }
        });
    }

    private void exhaustedLand() {
        // Only reserve bounds. No blocks are mounted or simulated for these two plots.
        String wide = "{'op':'allocate','chunks':[1000000,1000000]}";
        expect(wide, r -> {
            allocated(r);
            localBounds(r, 16000000, 16000000);
        });
        expect(wide, r -> {
            require("waiting_space".equals(state(r)), r);
            second = Values.required(r, "lease");
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
            attempts = 0;
        });
        expect("{'op':'read','from':[0,0,0],'to':[0,0,0]}", this::waitForLand);
        expect("{'op':'release'}", this::ok);
    }

    private void waitForLand(JsonObject result) {
        require(lease.equals(Values.required(result, "lease")), result);
        if ("waiting_space".equals(state(result))) {
            require(++attempts <= 20, result);
            pollDelay = 40;
            repeat("{'op':'read','from':[0,0,0],'to':[0,0,0]}", this::waitForLand);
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
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> {
                ScratchFaultProbe.chunkQuota(server);
                return null;
            });
            verify = null;
        });
        expect("{'op':'limits'}", r -> {
            ok(r);
            require(r.get("maxChunks").getAsLong() == 0 && !r.has("maxEdge") && !r.has("maxVolume")
                    && r.get("maxDiskMiB").getAsInt() == 256 && r.get("usableHeight").getAsInt() == usableHeight, r);
            var presets = r.getAsJsonObject("presets");
            var names = List.of("small", "medium", "large", "huge", "128", "256", "512", "1024");
            require(presets.size() == names.size(), r);
            for (int index = 0; index < names.size(); index++) {
                int edge = 16 << Math.max(0, index - 1);
                require(Values.point(new BlockPos(edge, usableHeight, edge)).equals(presets.get(names.get(index))), r);
            }
            require(r.get("perPlayer").getAsInt() == 4 && !r.has("maxAreas"), r);
            require(!r.has("lifetimeMinutes") && !r.has("queueMinutes")
                    && r.get("requestsPer100Ticks").getAsInt() == 20, r);
        });
        steps.add(() -> manage("get", r -> {
            settings(r);
            require(limits.get("lifetimeMinutes").getAsInt() == 10 && limits.get("queueMinutes").getAsInt() == 10, r);
        }));
        for (String invalid : List.of("", ",'chunks':[1,1],'preset':'small'")) {
            steps.add(() -> send(TOOL, parse("{'op':'allocate'" + invalid + "}"),
                    r -> containsError(r, "Choose exactly one of chunks or preset")));
        }
        for (String invalid : List.of("[1,0]", "[1,1,1]", "[1.5,1]", "[134217728,1]")) {
            steps.add(() -> send(TOOL, parse("{'op':'allocate','chunks':" + invalid + "}"),
                    r -> containsError(r, "Expected chunks as [x,z] with two positive integers")));
        }
        var dense = "{'op':'allocate','chunks':[8,8],'request':'" + UUID.randomUUID() + "'}";
        expect(dense, r -> {
            allocated(r);
            localBounds(r, 128, 128);
        });
        expect("{'op':'write','parts':[{'from':[0,0,0],'to':[127,127,127],'block':'stone'}]}", this::ok);
        expect("{'op':'read','offset':2097150}", r -> {
            contains(r, "blocks", "127, 127, 127 minecraft:stone");
            require(r.getAsJsonArray("blocks").size() == 2 && !r.has("nextOffset"), r);
        });

        configure("{'maxChunks':16}", this::settings);
        expect("{'op':'write','parts':[{'from':[0,0,0],'to':[127,127,127],'block':'air'},"
                + "{'from':[128,0,0],'block':'gold_block'}]}", r -> containsError(r, "Outside scratch"));
        expect("{'op':'read','from':[0,0,0],'to':[0,0,0]}", r -> contains(r, "blocks", "minecraft:stone"));
        expect(dense, r -> {
            ok(r);
            require(lease.equals(Values.required(r, "lease")) && Values.flag(r, "statusOnly", false), r);
        });
        expect("{'op':'allocate','chunks':[8,8]}", r -> containsError(r, "administrator's scratch limits"));
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("2097152-cell write, last page, atomic failure and grandfathered size passed");
        });
    }

    private void plots() {
        configure("{'maxChunks':0}", this::settings);
        expect("{'op':'allocate','preset':'1024'}", r -> {
            allocated(r);
            localBounds(r, 1024, 1024);
        });
        steps.add(() -> call("{'op':'write','parts':[{'from':[0,0,0],'block':'stone'},"
                + "{'from':[1023," + (usableHeight - 1) + ",1023],'block':'gold_block'}]}", this::ok));
        steps.add(() -> call("{'op':'write','parts':[{'from':[1023," + usableHeight
                + ",1023],'block':'glass'}]}", r -> containsError(r, "Outside scratch")));
        expect("{'op':'run','ticks':3}", this::completed);
        expect("{'op':'read'}", r -> {
            contains(r, "blocks", "1023, " + (usableHeight - 1) + ", 1023 minecraft:gold_block");
            require(r.getAsJsonArray("blocks").size() == 2, r);
        });

        steps.add(() -> manage("list", r -> compactDisplay = displayBox(draftRow(r, lease), 1024, 1024)));
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> {
                ScratchFaultProbe.sparsePlot(server, compactDisplay);
                return null;
            });
            verify = null;
        });
        expect("{'op':'allocate','chunks':[512,512]}", r -> {
            second = lease;
            allocated(r);
            localBounds(r, 8192, 8192);
        });
        steps.add(() -> manage("list", r -> sparseDisplay = displayBox(draftRow(r, lease), 8192, 8192)));

        expect("{'op':'write','parts':[{'from':[8191,99,8191],'block':'sea_lantern'}]}", this::ok);
        expect("{'op':'run','ticks':2}", this::completed);
        expect("{'op':'read','offset':4294967296}", r -> require(r.getAsJsonArray("blocks").isEmpty(), r));
        expect("{'op':'read'}", r -> contains(r, "blocks", "8191, 99, 8191 minecraft:sea_lantern"));
        steps.add(() -> {
            rememberHome();
            manage("visitDraft", this::ok);
        });
        waitFor("far sparse work", () -> viewingLarge(sparseDisplay, 8191, 99, 8191, Blocks.SEA_LANTERN, 14));
        steps.add(() -> manage(second, "visitDraft", this::ok));
        waitFor("other independent plot", () -> viewingLarge(compactDisplay, 0, 0, 0, Blocks.STONE, 0));
        steps.add(() -> manage("visitDraft", this::ok));
        waitFor("sky and block light after returning",
                () -> viewingLarge(sparseDisplay, 8191, 99, 8191, Blocks.SEA_LANTERN, 14));
        steps.add(() -> manage("back", this::ok));
        waitFor("return after changing plots", this::returnedHome);

        expect("{'op':'import','source':'world','from':[0,161,0],'to':[256,161,256],'target':[1,0,1]}", this::ok);
        expect("{'op':'read','source':'design','from':[64,0,64],'to':[64,0,64]}", r -> {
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
        expect("{'op':'read','source':'design','from':[672,48,512],'to':[672,48,512]}",
                r -> contains(r, "blocks", "gold_block"));
        expect("{'op':'read','source':'design','from':[352,80,512],'to':[352,80,512]}",
                r -> contains(r, "blocks", "iron_block"));
        expect("{'op':'read','source':'design','from':[640,85,512],'to':[640,85,512]}",
                r -> contains(r, "blocks", "minecraft:stone"));
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Large staged ellipsoid, wide line and Axiom disk passed");
            LOGGER.info(
                    "1024 preset, open faces, unloaded middle, 25769803776-cell sparse trial and plot visits passed");
        });
    }

    private boolean viewingLarge(BlockBox display, int x, int y, int z, Block block, int light) {
        var client = Minecraft.getInstance();
        if (!client.player.isSpectator() || !insideVisit(client.player.position(), display)) {
            return false;
        }
        var level = client.level;
        var target = display.min().offset(x, y, z);
        var above = target.above();
        return level.getBlockState(target).is(block) && level.getBrightness(LightLayer.SKY, above) == 15
                && level.getBrightness(LightLayer.BLOCK, above) == light;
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
        steps.add(() -> manage("visitDraft", this::ok));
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
        expect("{'op':'export','from':[2,0,0],'target':[0,164,0],'contents':true}", r -> {
            containsError(r, "Block entity contents at 0, 164, 0 were not copied or changed since import");
            require(!r.toString().contains("diamond"), r);
        });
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
        expect("{'op':'read','at':[0,0,0]}", r -> {
            containsError(r, "Scratch block contents are currently unavailable");
            require(!Values.flag(r, "ok", true) && Values.flag(r, "statusOnly", false)
                    && "frozen".equals(Values.required(r, "state"))
                    && "permissions_changed".equals(Values.required(r, "freezeReason"))
                    && "access_revoked".equals(Values.required(r, "reason"))
                    && "owner".equals(Values.required(r, "recovery")), r);
            require(!r.has("snbt") && !r.has("blocks") && !r.has("updates") && !r.toString().contains("diamond"), r);
        });
        review("design_discard", this::ok);
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("NBT disabled by default, explicit consent, loaded contents, 100 ticks and revocation passed");
        });

        control("selection_claim", "{'task':'" + claim + "','regions':[]}", this::ok);
    }

    private void cancelOneValidation() {
        configure("{'nbtEdit':true,'acceptNbtRisk':true,'perPlayer':1}", this::settings);
        steps.add(() -> {
            activeSample = sample(150);
            queuedSample = sample(100);
            FeedbackWindows.openValidations();
        });
        waitFor("second validation", FeedbackWindows::cancelQueuedValidation);
        steps.add(() -> confirmAt = System.nanoTime() + 350_000_000L);
        waitFor("validation click guard", () -> System.nanoTime() >= confirmAt);
        steps.add(FeedbackWindows::confirmValidation);
        waitFor("queued task removal", () -> queuedSample.isDone());
        steps.add(() -> {
            var cancelled = queuedSample.join();
            require(cancelled.has("error") && !cancelled.has("accepted") && !cancelled.has("reloaded")
                    && !activeSample.isDone(), cancelled);
            Minecraft.getInstance().setScreen(null);
            response = activeSample;
            verify = completed -> require(Values.flag(completed, "accepted", false)
                    && completed.get("ticks").getAsInt() == 150
                    && Values.required(completed, "reloaded").contains("Validation probe"), completed);
        });
        configure("{'nbtEdit':false,'perPlayer':4}", this::settings);
    }

    private CompletableFuture<JsonObject> sample(int ticks) {
        var args = JsonParser.parseString("""
                {"op":"simulate","block":"minecraft:barrel",
                 "nbt":{"set":[{"path":["CustomName"],"value":"'\\\"Validation probe\\\"'"}]}}
                """).getAsJsonObject();
        args.addProperty("ticks", ticks);
        args.addProperty("conversation", UUID.randomUUID().toString());
        return AtelierClient.session().link().call("atelier_nbt", args);
    }

    @SuppressWarnings("unchecked")
    private void dropExportReply() {
        var type = AtelierPackets.REPLY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        PortChecks.require(original != null, "Missing export reply receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
            if (!AtelierPackets.WORKING.equals(packet.json())) {
                var data = JsonParser.parseString(packet.json()).getAsJsonObject();
                if (lostExport == null && data.has("action") && "preview".equals(Values.text(data, "phase", ""))) {
                    lostExport = data;
                    expireReplies(AtelierClient.session().link());
                    return;
                }
                if (Values.flag(data, "receiptFound", false)) {
                    require(lostExport != null && lostExport.get("action").equals(data.get("action"))
                            && lostExport.get("design").equals(data.get("design")), data);
                    recoveredExport = true;
                }
            }
            original.receive(packet, handler);
        });
        restoreClient = () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
        };
    }

    private enum Delivery {
        TIMEOUT,
        DELIVERED,
        UNCONFIRMED
    }

    private void recoverAllocation(Delivery delivery) {
        steps.add(() -> {
            lostAllocation = null;
            restoreClient = interceptAllocation(delivery);
        });
        if (delivery == Delivery.TIMEOUT) {
            waitFor("binding the scratch MCP caller", () -> AtelierClient.session().conversations().canCreate());
            steps.add(() -> {
                var session = AtelierClient.session();
                session.conversations().create();
                PortChecks.require(session.ready() && wireAllocations.get() == 0,
                        "Binding the scratch caller replayed an unclaimed request or did not activate it");
            });
        }
        mcpScratch("{'op':'allocate','chunks':[1,1]}", rejected -> {
            var error = mcpData(rejected);
            require(lostAllocation != null && Values.flag(rejected, "isError", false)
                    && rejected.getAsJsonArray("content").size() == 1
                    && error.keySet().equals(Set.of("ok", "error", "request", "check"))
                    && !Values.flag(error, "ok", true) && Values.required(error, "error").contains("Selection access")
                    && lostAllocation.get("request").equals(error.get("request")), rejected);
            allocationLookup = error.getAsJsonObject("check");
            require(allocationLookup.keySet().equals(Set.of("op", "request"))
                    && "read".equals(Values.required(allocationLookup, "op"))
                    && allocationLookup.get("request").equals(error.get("request")), rejected);
        });
        waitFor("private selection synchronization", () -> AtelierClient.session().link().idle());
        steps.add(() -> sendMcpScratch(allocationLookup, reply -> {
            var data = mcpSuccess(reply);
            require(lostAllocation.get("lease").equals(data.get("lease")) && Values.flag(data, "statusOnly", false),
                    reply);
            lease = Values.required(data, "lease");
        }));
        steps.add(() -> restoreClient.run());
        waitFor("private selection cleanup", () -> AtelierClient.session().link().idle());
    }

    private void scratchMcp() {
        configure("{'nbtEdit':true}", this::settings);
        steps.add(this::openScratchMcp);
        mcpScratch("{'op':'allocate','chunks':[1,1]}", rejected -> require(Values.flag(rejected, "isError", false)
                && "waiting_for_binding".equals(Values.text(rejected, "state", ""))
                && !Values.flag(rejected, "retryable", true) && wireAllocations.get() == 0, rejected));
        for (var delivery : Delivery.values()) {
            recoverAllocation(delivery);
            if (delivery != Delivery.UNCONFIRMED) {
                mcpDraft("{'op':'release'}", this::mcpSuccess);
            }
        }
        mcpDraft("{'op':'write','parts':[{'block':'barrel','from':[0,0,0],"
                + "'nbt':{'set':[{'path':['Items'],'value':'[{Slot:0b,id:diamond,count:2}]'}]}}]}",
                this::mcpSuccess);
        String contents = "{'op':'read','at':[0,0,0],'source':'design'}";
        mcpDraft(contents, reply -> contains(mcpSuccess(reply), "snbt", "diamond"));
        configure("{'nbtEdit':false}", this::settings);
        mcpDraft(contents, reply -> {
            var data = mcpData(reply);
            require(Values.flag(reply, "isError", false) && !Values.flag(data, "ok", true), reply);
            containsError(data, "Scratch block contents are currently unavailable");
            deniedDraftStatus(data);
        });
        mcpDraft("{'op':'read'}", reply -> deniedDraftStatus(mcpSuccess(reply)));
        mcpDraft("{'op':'release'}", this::mcpSuccess);
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            verify = null;
            response = server.submit(() -> {
                restoreServer.run();
                PortChecks.require(wireAllocations.get() == Delivery.values().length && transportLookups.get() == 0,
                        "Allocation was retried or used a transport lookup");
                return new JsonObject();
            });
            var session = AtelierClient.session();
            session.stopHttp();
            session.disconnect();
            mcp.close();
            LOGGER.info("Scratch MCP rejected protected contents and recovered a lost allocation without replay");
            LOGGER.info("Private allocation recovery on timeout, success and unconfirmed passed");
        });
    }

    private void deniedDraftStatus(JsonObject data) {
        require(Values.flag(data, "statusOnly", false) && "frozen".equals(Values.required(data, "state"))
                && "permissions_changed".equals(Values.required(data, "freezeReason"))
                && "access_revoked".equals(Values.required(data, "reason"))
                && "owner".equals(Values.required(data, "recovery"))
                && !data.has("snbt") && !data.has("blocks") && !data.has("updates")
                && !data.toString().contains("diamond"), data);
    }

    private void openScratchMcp() {
        var session = AtelierClient.session();
        try {
            session.connectMcp();
            session.startHttp(new HttpMcp.Settings("127.0.0.1", 0, false, ""));
        } catch (IOException failure) {
            throw new AssertionError("Could not open the fixture MCP listener", failure);
        }
        mcp = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        var server = Minecraft.getInstance().getSingleplayerServer();
        verify = null;
        response = server.submit(() -> {
            restoreServer = watchScratchRequests(server);
            return new JsonObject();
        });
    }

    @SuppressWarnings("unchecked")
    private Runnable watchScratchRequests(MinecraftServer server) {
        var connection = server.getPlayerList().getPlayers().getFirst().connection;
        var type = AtelierPackets.REQUEST_TYPE;
        var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                .unregisterReceiver(connection, type.id());
        PortChecks.require(original != null, "Missing request receiver");
        ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
            if ("receipt_lookup".equals(packet.tool())) {
                transportLookups.incrementAndGet();
            } else if (TOOL.equals(packet.tool())) {
                var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                if ("allocate".equals(Values.text(args, "op", ""))) {
                    require(args.has("request"), args);
                    wireAllocations.incrementAndGet();
                }
            }
            original.receive(packet, handler);
        });
        return () -> {
            ServerPlayNetworking.unregisterReceiver(connection, type.id());
            ServerPlayNetworking.registerReceiver(connection, type, original);
        };
    }

    @SuppressWarnings("unchecked")
    private Runnable interceptAllocation(Delivery delivery) {
        var anchors = AtelierClient.session().anchors();
        PortChecks.require(anchors.add(new BlockPos(1, 150, 1)), "Could not set up a private selection");
        var mask = anchors.find(anchors.lastId());
        var type = AtelierPackets.REPLY_TYPE;
        var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                .unregisterReceiver(type.id());
        PortChecks.require(original != null, "Missing reply receiver");
        ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
            if (lostAllocation == null && !AtelierPackets.WORKING.equals(packet.json())) {
                var data = JsonParser.parseString(packet.json()).getAsJsonObject();
                if (data.has("request") && data.has("lease")) {
                    lostAllocation = data;
                    anchors.permission(mask, Anchors.Permission.DENY);
                    require(anchors.permission(mask) == Anchors.Permission.DENY, data);
                    switch (delivery) {
                        case TIMEOUT -> expireTrialReplies();
                        case DELIVERED -> original.receive(packet, handler);
                        case UNCONFIRMED -> original.receive(new AtelierPackets.Reply(packet.id(),
                                "{\"submission\":\"unconfirmed\"}"), handler);
                    }
                    return;
                }
            }
            original.receive(packet, handler);
        });
        return () -> {
            ClientPlayNetworking.unregisterReceiver(type.id());
            ClientPlayNetworking.registerReceiver(type, original);
            anchors.remove(anchors.managed().indexOf(mask));
        };
    }

    private static void expireTrialReplies() {
        try {
            var trials = AtelierClient.class.getDeclaredField("TRIALS");
            trials.setAccessible(true);
            expireReplies((ServerLink) trials.get(null));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Missing trial link", failure);
        }
    }

    private static void expireReplies(ServerLink link) {
        try {
            var expire = ServerLink.class.getDeclaredMethod("expireReplies", long.class, long.class);
            expire.setAccessible(true);
            expire.invoke(link, System.nanoTime(), 0L);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not advance the scratch reply timeout", failure);
        }
    }

    private void mcpScratch(String json, Consumer<JsonObject> check) {
        steps.add(() -> sendMcpScratch(parse(json), check));
    }

    private void mcpDraft(String json, Consumer<JsonObject> check) {
        steps.add(() -> {
            var args = parse(json);
            args.addProperty("lease", lease);
            sendMcpScratch(args, check);
        });
    }

    private void sendMcpScratch(JsonObject args, Consumer<JsonObject> check) {
        String version = "2026-07-28";
        int id = ++mcpSequence;
        var params = new JsonObject();
        params.addProperty("name", TOOL);
        params.add("arguments", args);
        var metadata = new JsonObject();
        metadata.addProperty("sessionId", "scratch-probe");
        metadata.addProperty("io.modelcontextprotocol/protocolVersion", version);
        metadata.add("io.modelcontextprotocol/clientCapabilities", new JsonObject());
        params.add("_meta", metadata);
        var request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", "tools/call");
        request.add("params", params);
        var endpoint = URI.create(AtelierClient.session().http().url());
        var call = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(6))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", version)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", TOOL)
                .POST(HttpRequest.BodyPublishers.ofString(request.toString())).build();
        verify = check;
        response = mcp.sendAsync(call, HttpResponse.BodyHandlers.ofString()).thenApply(reply -> {
            if (reply.statusCode() != 200) {
                throw new AssertionError("Scratch MCP HTTP " + reply.statusCode() + ": " + reply.body());
            }
            var rpc = JsonParser.parseString(reply.body()).getAsJsonObject();
            require(rpc.has("result") && request.get("id").equals(rpc.get("id")), rpc);
            return rpc.getAsJsonObject("result");
        });
    }

    private JsonObject mcpSuccess(JsonObject reply) {
        require(!Values.flag(reply, "isError", false), reply);
        var data = mcpData(reply);
        ok(data);
        return data;
    }

    private JsonObject mcpData(JsonObject reply) {
        var text = reply.getAsJsonArray("content").get(0).getAsJsonObject();
        return JsonParser.parseString(Values.required(text, "text")).getAsJsonObject();
    }

    private void replaceContainers() {
        // The third hopper gains its items only from ticking. Editing either neighbor must keep that live inventory.
        for (int x = 3; x <= 6; x++) {
            expect("{'op':'import','source':'world','from':[0,164,0],'target':[" + x
                    + ",1,0],'contents':true}", this::ok);
        }
        expect("{'op':'write','parts':[{'block':'hopper[facing=down]','from':[5,0,0],'to':[6,0,0]}]}", this::ok);
        expect("{'op':'run','ticks':25}", this::ok);
        diamonds(3, 1, 3);
        diamonds(4, 1, 3);
        diamonds(5, 0, 3);
        repeatContainerContents();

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

    private void repeatContainerContents() {
        String source = "{'op':'import','source':'world','from':[0,164,0],'contents':true,'target':";
        String belowWater = "{'op':'read','from':[6,1,6],'to':[6,1,6]}";
        var design = new JsonObject();
        expect("{'op':'read','at':[6,1,0],'source':'design'}", r -> {
            diamonds(r, 3);
            design.add("snbt", r.get("snbt"));
        });
        diamonds(6, 1, 0);
        diamonds(6, 0, 3);
        expect(source + "[3,1,0]}", this::completed);

        expect("{'op':'write','parts':[{'block':'water','from':[6,2,6]}]}", this::ok);
        expect("{'op':'run','ticks':1}", r -> {
            completed(r);
            frame = r.get("elapsed").getAsInt();
        });
        expect(belowWater, r -> require(r.getAsJsonArray("blocks").isEmpty(), r));
        expect("""
                {'op':'write','parts':[{'block':'barrel','from':[6,1,0]},
                {'block':'hopper[facing=down]','from':[6,0,0]},{'block':'water','from':[6,2,6]}]}
                """, r -> {
            ok(r);
            require(r.get("resultReady").getAsBoolean() && r.get("elapsed").getAsInt() == frame, r);
        });
        diamonds(6, 1, 0);
        diamonds(6, 0, 3);
        expect("{'op':'run','ticks':5}", this::completed);
        expect(belowWater, r -> contains(r, "blocks", "minecraft:water"));

        expect(source + "[6,1,0]}", r -> {
            ok(r);
            require(!r.get("resultReady").getAsBoolean() && "mixed".equals(Values.required(r, "resultState")), r);
        });
        expect("{'op':'read','at':[6,1,0],'source':'design'}", r -> {
            diamonds(r, 3);
            require(design.get("snbt").equals(r.get("snbt")), r);
        });
        diamonds(6, 1, 3);
        diamonds(6, 0, 3);
        expect("{'op':'run','ticks':25}", this::completed);
        diamonds(6, 1, 0);
        diamonds(6, 0, 6);
    }

    private void diamonds(int x, int y, int expected) {
        expect("{'op':'read','at':[" + x + "," + y + ",0]}", r -> diamonds(r, expected));
    }

    private void diamonds(JsonObject r, int expected) {
        ok(r);
        try {
            var raw = TagParser.parseTag(Values.required(r, "snbt")).get("Items");
            if (expected == 0) {
                require(raw == null || raw instanceof ListTag items && items.isEmpty(), r);
                return;
            }

            require(raw instanceof ListTag items && items.size() == 1 && items.get(0) instanceof CompoundTag stack
                    && "minecraft:diamond".equals(stack.getString("id")) && stack.getInt("count") == expected, r);
        } catch (CommandSyntaxException invalid) {
            throw new AssertionError("Invalid container data: " + r, invalid);
        }
    }

    private boolean draftStatus(String state) {
        var events = AtelierClient.session().lines().stream()
                .filter(line -> line.event() && line.status().startsWith("scratch:")).toList();
        return events.size() == 1 && events.getFirst().text().contains(I18n.get("atelier.scratch." + state));
    }

    private void fault() {
        var lead = new FeedbackProbe();
        steps.add(() -> {
            scope = lead.startTrial();
            notices = FeedbackProbe.resetNotices();
        });
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        waitFor("owned draft control", () -> draftStatus("ready"));
        steps.add(() -> manage("freeze", this::ok));
        expect("{'op':'read'}", r -> require("frozen".equals(state(r)), r));
        waitFor("one frozen control after reading", () -> draftStatus("frozen"));
        steps.add(() -> {
            var session = AtelierClient.session();
            Minecraft.getInstance().setScreen(new AtelierScreen(session, session.anchors()));
            pollDelay = 9;
        });
        steps.add(() -> visitCapture.accept("draft-control-frozen"));
        steps.add(() -> Minecraft.getInstance().setScreen(null));
        steps.add(() -> manage("resume", this::ok));
        waitFor("resumed draft control", () -> draftStatus("ready"));
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'stone'}]}", this::ok);
        expect("{'op':'run','ticks':1,'players':[{'at':[1,1,1]}]}", r -> containsHalt(r, "inside a solid"));
        expect("{'op':'read','from':[1,1,1],'to':[1,1,1]}", r -> containsHalt(r, "inside a solid"));
        expect("{'op':'run','ticks':1}", this::ok);
        expect("{'op':'allocate','preset':'small'}", r -> second = Values.required(r, "lease"));
        expect("{'op':'run','ticks':400,'async':true}", r -> require("running".equals(state(r)), r));
        steps.add(() -> observe(true, r -> {
            require(r.get("firstUnloaded").getAsBoolean(), r);
            failedDimension = Values.required(r, "dimension");
        }));

        waitFor("single lead notification", () -> FeedbackProbe.resetNotices() == notices + 1);
        waitFor("model continuation after a reset", lead::notified);
        expect("{'op':'read','source':'design','from':[1,1,1],'to':[1,1,1]}", r -> {
            contains(r, "blocks", "minecraft:stone");
            recovered(r);
        });
        expect("{'op':'read','source':'result'}", r -> {
            require(!r.has("blocks") && !r.get("resultReady").getAsBoolean(), r);
        });
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = second;
        });
        expect("{'op':'read'}", this::recovered);
        expect("{'op':'run','ticks':3}", this::completed);
        steps.add(() -> observe(false, r -> {
            require(!failedDimension.equals(Values.required(r, "dimension")), r);
            require(FeedbackProbe.resetNotices() == notices + 1, r);
        }));

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Unloaded old chunks, refused unowned writes, recovered two leases and their designs, "
                    + "sent one notification and started a fresh dimension");
        });
        waitFor("released controls", () -> AtelierClient.session().lines().stream()
                .noneMatch(line -> line.event() && line.status().startsWith("scratch:")));
    }

    private void recovered(JsonObject result) {
        require(lease.equals(Values.required(result, "lease")) && "ready".equals(state(result))
                && !result.get("resultReady").getAsBoolean() && !result.has("remaining")
                && "not_run".equals(Values.required(result, "resultState")) && result.get("ticks").getAsInt() == 0,
                result);
        var diagnostics = result.getAsJsonObject("diagnostics");
        require("recovered".equals(Values.required(diagnostics, "phase"))
                && "world_reset".equals(Values.required(diagnostics, "reason")), result);
    }

    private void diskStopped(JsonObject result) {
        require(lease.equals(Values.required(result, "lease")) && "frozen".equals(state(result))
                && Values.flag(result, "statusOnly", false) && "storage_limit".equals(Values.required(result, "reason"))
                && "administrator".equals(Values.required(result, "recovery")) && !result.has("blocks")
                && !result.has("remaining") && !result.get("resultReady").getAsBoolean(), result);
    }

    private void disk() {
        var lead = new FeedbackProbe();
        steps.add(() -> {
            scope = lead.startTrial();
            notices = FeedbackProbe.quotaNotices();
        });
        configure("{'maxDiskMiB':1,'perPlayer':2}", this::settings);
        expect("{'op':'allocate','preset':'small'}", r -> {
            allocated(r);
            interrupted = lease;
        });
        expect("{'op':'write','parts':[{'from':[1,1,1],'block':'gold_block'}]}", this::ok);
        cpuRun(1, 0, r -> overload(r, 1, "correction", false), 32_000_000L);
        revise("stone", 1, false);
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
            diskStopped(r);
            require(r.get("overloads").getAsInt() == 1 && !r.get("resetUsed").getAsBoolean(), r);
            lease = second;
        });
        expect("{'op':'read'}", this::diskStopped);
        expect("{'op':'run','ticks':1}", r -> containsError(r, "administrator must resume"));
        expect("{'op':'stop'}", r -> containsError(r, "administrator must resume"));
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = queuedDuringFailure;
        });
        expect("{'op':'read'}", r -> {
            require("ready".equals(state(r)) && !r.get("queued").getAsBoolean(), r);
            require(queuedDuringFailure.equals(Values.required(r, "lease")), r);
        });
        configure("{'maxDiskMiB':256,'perPlayer':4}", this::settings);
        expect("{'op':'run','ticks':1}", this::completed);
        expect("{'op':'release'}", r -> {
            ok(r);
            lease = interrupted;
        });
        expect("{'op':'read'}", this::diskStopped);
        steps.add(() -> manage("resume", this::ok));
        expect("{'op':'read','source':'design','from':[1,1,1],'to':[1,1,1]}", r -> {
            contains(r, "blocks", "minecraft:gold_block");
            require(!r.get("resultReady").getAsBoolean() && !r.has("remaining")
                    && r.get("overloads").getAsInt() == 1 && !r.get("resetUsed").getAsBoolean(), r);
        });
        expect("{'op':'run','ticks':1}", r -> {
            this.completed(r);
            require(r.get("overloads").getAsInt() == 1, r);
        });
        steps.add(() -> observe(false, r -> {
            require(!failedDimension.equals(Values.required(r, "dimension")), r);
            require(FeedbackProbe.quotaNotices() == notices + 1, r);
        }));

        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Per-owner disk quota stopped two leases, notified once, deleted sidecars "
                    + "and promoted the waiting lease before explicit design recovery");
        });
    }

    private void leaseLifecycle() {
        var server = Minecraft.getInstance().getSingleplayerServer();
        response = server.submit(() -> {
            if (lifecycle == null) {
                lifecycle = new ScratchFaultProbe.Lifecycle(server);
            }
            boolean pending = false;
            try {
                pending = !lifecycle.tick();
                var result = new JsonObject();
                result.addProperty("pending", pending);
                return result;
            } finally {
                if (!pending) {
                    lifecycle.close();
                    lifecycle = null;
                }
            }
        });
        verify = r -> {
            if (Values.flag(r, "pending", false)) {
                steps.addFirst(this::leaseLifecycle);
            } else {
                LOGGER.info("Consumed requests survived lease closure and stopped drafts cleared their disk report");
            }
        };
    }

    private void reviewMeasurement() {
        steps.add(() -> manage("get", this::settings));
        expect("{'op':'allocate','preset':'small'}", this::allocated);
        expect("{'op':'write','parts':[{'from':[0,0,0],'block':'gold_block'}]}", this::ok);
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            int limit = limits.get("maxDiskMiB").getAsInt();
            response = server.submit(() -> ScratchFaultProbe.exhaustMeasurement(server, limit));
            verify = r -> require(r.has("diskPause") && !r.has("diskUsedBytes"), r);
        });
        steps.add(() -> manage("get", r -> require(Values.flag(r, "diskReviewRequired", false)
                && "settings".equals(Values.required(r, "recovery"))
                && r.getAsJsonObject("limits").equals(limits), r)));

        steps.add(() -> TestWorld.settings(Minecraft.getInstance()));
        steps.add(() -> clickSetting("atelier.scratch.tab"));
        waitFor("advanced draft settings", () -> settingsButton("atelier.advanced") != null);
        steps.add(() -> clickSetting("atelier.advanced"));
        waitFor("scratch quota settings", () -> settingsButton("atelier.scratch.perPlayer") != null);
        steps.add(() -> {
            clickSetting("atelier.apply");
            if (settingsButton("atelier.apply") != null) {
                throw new AssertionError("Unchanged Apply did not submit the measurement review");
            }
            pollDelay = 5;
        });
        steps.add(() -> manage("get", r -> {
            require(!Values.flag(r, "diskReviewRequired", true) && r.get("revision").getAsInt() == revision + 1
                    && r.getAsJsonObject("limits").equals(limits), r);
            settings(r);
        }));
        steps.add(() -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            response = server.submit(() -> ScratchFaultProbe.verifyMeasurement(server));
            verify = this::ok;
        });

        steps.add(() -> TestWorld.resume(Minecraft.getInstance()));
        expect("{'op':'read','source':'design','from':[0,0,0],'to':[0,0,0]}",
                r -> contains(r, "blocks", "minecraft:gold_block"));
        expect("{'op':'release'}", r -> {
            ok(r);
            LOGGER.info("Draft advanced Apply rechecked exhausted storage without changing any limits");
        });
    }

    private static Button settingsButton(String key) {
        var screen = TestWorld.screen(Minecraft.getInstance());
        if (screen == null) {
            return null;
        }

        var label = Component.translatable(key).getString();
        return screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.visible && button.active && button.getMessage().getString().equals(label))
                .findFirst().orElse(null);
    }

    private static void clickSetting(String key) {
        var screen = TestWorld.screen(Minecraft.getInstance());
        var button = settingsButton(key);
        if (button == null || !TestWorld.click(screen, button.getX() + button.getWidth() / 2,
                button.getY() + button.getHeight() / 2)) {
            throw new AssertionError("Unreachable setting " + key);
        }
    }

    private void containsHalt(JsonObject result, String value) {
        require(result.has("halted") && result.get("halted").getAsString().contains(value), result);
    }

    private void checkCreationRetry() {
        var server = Minecraft.getInstance().getSingleplayerServer();
        int poll = attempts++;
        response = server.submit(() -> {
            if (poll == 0) {
                creationRetry = new ScratchFaultProbe.CreationRetry(server);
            }
            boolean waiting = false;
            try {
                JsonObject report = poll == 0 ? creationRetry.begin() : null;
                boolean finished = creationRetry.finish();
                if (!finished && poll >= 149) {
                    throw new AssertionError("Temporary creation retry deadline did not pass");
                }
                waiting = !finished;
                var result = new JsonObject();
                result.addProperty("finished", finished);
                if (report != null) {
                    result.add("report", report);
                }
                return result;
            } finally {
                if (!waiting) {
                    creationRetry.close();
                }
            }
        });
        verify = result -> {
            if (result.has("report")) {
                me.bluefunny.atelier.client.ui.VisitWindows.creationIssue(result.getAsJsonObject("report"));
            }
            if (result.get("finished").getAsBoolean()) {
                LOGGER.info("Temporary directory failure, backoff and authorized requeue passed");
            } else {
                steps.addFirst(this::checkCreationRetry);
            }
        };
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
                expect("{'op':'read','from':" + at + ",'to':" + at + ",'at':" + at + "}", r -> {
                    ok(r);
                    String data = Values.required(r, "snbt");
                    LOGGER.info("Create test {} {} {} {}", live ? "after" : "before", at, block, data);
                    require(data.contains("NeedsSpeedUpdate") != live, r);

                    if (part.has("nbt")) {
                        var field = part.getAsJsonObject("nbt").getAsJsonArray("set").get(0).getAsJsonObject();
                        require(data.contains("ScrollValue:" + Values.required(field, "value")), r);
                    }
                    if (block.contains("sequenced_gearshift")) {
                        require(data.contains("Instructions:[{Modifier:\"FORWARD\",Type:\"TURN_ANGLE\",Value:90},"
                                + "{Modifier:\"FORWARD\",Type:\"END\",Value:1}]"), r);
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
        if ("running".equals(state(result))) {
            repeat("{'op':'read','from':[0,0,0],'to':[0,0,0]}", this::completed);
        } else {
            require(result.get("resultReady").getAsBoolean(), result);
        }
    }

    private void allocated(JsonObject result) {
        require("ready".equals(state(result)), result);
        lease = Values.required(result, "lease");
    }

    private void localBounds(JsonObject result, int width, int depth) {
        require(BlockPos.ZERO.equals(Values.point(result, "from"))
                && new BlockPos(width - 1, usableHeight - 1, depth - 1).equals(Values.point(result, "to")), result);
    }

    private JsonObject draftRow(JsonObject result, String id) {
        ok(result);
        return result.getAsJsonArray("entries").asList().stream().map(item -> item.getAsJsonObject())
                .filter(item -> id.equals(Values.required(item, "lease"))).findFirst()
                .orElseThrow(() -> new AssertionError("Missing draft " + id + " in " + result));
    }

    private BlockBox displayBox(JsonObject draft, int width, int depth) {
        var from = Values.point(draft, "from");
        var to = Values.point(draft, "to");
        require(Math.floorMod(from.getX(), 16) == 0 && Math.floorMod(from.getZ(), 16) == 0
                && to.equals(from.offset(width - 1, usableHeight - 1, depth - 1))
                && from.getY() == Minecraft.getInstance().level.getMinBuildHeight(), draft);
        return BlockBox.of(from, to);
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
        var op = Values.required(args, "op");
        if (!Set.of("allocate", "limits").contains(op) && !(op.equals("read") && args.has("request"))) {
            args.addProperty("lease", lease);
        }

        ToolCatalog.expandOptions(TOOL, args);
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

        send(TOOL, args, result -> {
            modelPrivacy(result);
            check.accept(result);
        });
    }

    private void modelPrivacy(JsonObject result) {
        require(!result.has("leaseTicks") && !result.has("renewVersion") && !result.has("destroyVersion")
                && !result.has("lifetimeMinutes") && !result.has("queueMinutes"), result);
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
