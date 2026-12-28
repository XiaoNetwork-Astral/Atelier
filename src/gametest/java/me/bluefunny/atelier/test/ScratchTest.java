package me.bluefunny.atelier.test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.moulberry.axiom.restrictions.AxiomPermission;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.camera.WorldMesh;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.network.AtelierPackets;
import me.bluefunny.atelier.protocol.Values;
import me.bluefunny.atelier.server.ScratchLeaseTest;
import me.bluefunny.atelier.server.ScratchSpace;

final class ScratchTest {
    private static void require(boolean ok, Object value) {
        if (!ok) {
            throw new AssertionError(value);
        }
    }

    private static void visitTargets(ClientGameTestContext context, JsonObject entry, boolean enabled) {
        context.runOnClient(client -> {
            var search = client.screen.children().stream().filter(EditBox.class::isInstance)
                    .map(EditBox.class::cast).findFirst().orElseThrow();
            var name = I18n.get("atelier.scratch.name", entry.get("number").getAsInt());
            search.setValue(name);
            var buttons = client.screen.children().stream().filter(Button.class::isInstance)
                    .map(Button.class::cast).filter(button -> button.visible).toList();
            var row = buttons.stream().filter(button -> button.getMessage().getString().startsWith(name + " "))
                    .findFirst().orElseThrow();
            var jump = buttons.stream()
                    .filter(button -> button.getMessage().getString().equals(I18n.get("atelier.jump")))
                    .findFirst().orElseThrow();
            require(row.active == enabled && jump.active == enabled, entry);
            search.setValue("");
        });
    }

    private static String waitRequest(String lease) {
        return "{\"lease\":\"" + lease + "\",\"op\":\"read\"}";
    }

    private static void checkScratchParts(ClientGameTestContext context, StdioClient mcp, String id) {
        var prefix = "{\"lease\":\"" + id + "\",\"op\":\"write\",\"parts\":[";
        require(mcp.raw("scratch", prefix + """
                {"block":"stone","from":[1,3,2],"width":3,"shape":"box"}]}
                """).has("isError"), "Box silently ignored line width");
        context.waitTicks(2);
        var line = mcp.call("scratch", prefix + """
                {"block":"stone","from":[1,3,2],"to":[3,3,2],"width":3,"height":2}]}
                """);
        require(!line.get("resultReady").getAsBoolean(), line);
        context.waitTicks(2);
        mcp.call("scratch", prefix + """
                {"block":"glass","from":[1,3,1],"to":[1,3,3],"only":"stone"},
                {"block":"glass","from":[2,3,2],"only":"air"}]}
                """);
        var data = mcp.call("scratch", waitRequest(id)).getAsJsonArray("blocks");
        require(data.size() == 18 && data.asList().stream().filter(b -> b.getAsString().endsWith(":glass")).count() == 3
                && data.toString().contains("2, 3, 2 minecraft:stone"), data);
    }

    static JsonObject admin(ClientGameTestContext context, String op, String lease, JsonObject settings) {
        var payload = settings == null ? new JsonObject() : settings.deepCopy();
        payload.addProperty("op", op);
        if (lease != null) {
            payload.addProperty("lease", lease);
        }

        var response = context.computeOnClient(c -> AtelierClient.scratch(payload));
        context.waitFor(c -> response.isDone(), 120);
        return response.join();
    }

    static CompletableFuture<JsonObject> trial(ClientGameTestContext context,
            String conversation, String params) {
        var payload = JsonParser.parseString(params).getAsJsonObject();
        payload.addProperty("conversation", conversation);
        return context.computeOnClient(c -> AtelierClient.session().link().call("atelier_scratch", payload));
    }

    static JsonObject await(ClientGameTestContext context,
            CompletableFuture<JsonObject> f) {
        context.waitFor(c -> f.isDone(), 160);
        return f.join();
    }

    static void revokeAccess(ClientGameTestContext context,
            TestServerContext server) {
        var session = AtelierClient.session();
        var descriptor = ChannelTest.connect(context, false);
        var lease = await(context, trial(context, "access", "{\"op\":\"allocate\",\"size\":[1,1,1]}"))
                .get("lease").getAsString();
        try (var client = new StdioClient(context, descriptor)) {
            client.call("context", "{}");
            int region = context.computeOnClient(c -> {
                session.anchors().clear();
                session.anchors().add(new BlockPos(6, 174, 2));
                session.conversations().create();
                require(session.conversations().active() != session && session.conversations().active().connected(),
                        "Second MCP session unavailable");
                return session.anchors().lastId();
            });

            client.call("action", "{\"op\":\"claim\",\"regions\":[" + region + "]}");
            client.call("build", "{\"parts\":[{\"from\":[6,174,2],\"block\":\"stone\"}]}");
            client.call("action", "{\"op\":\"present\"}");
            context.waitFor(c -> session.design().ready() && session.anchors().hasLocks(), 100);
            server.runOnServer(
                    game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                            AxiomPermission.PLAYER_TELEPORT));

            try {
                context.waitTicks(4);
                context.runOnClient(c -> require(session.ready() && session.design().ready(),
                        "Losing teleport permission closed the conversation"));
            } finally {
                server.runOnServer(game -> TestAccess.restore());
            }

            var job = trial(context, "access", "{\"op\":\"run\",\"ticks\":80,\"lease\":\"" + lease + "\"}");
            awaitRunning(context, 1);
            require(!job.isDone(), "Trial did not start");
            server.runOnServer(game -> TestAccess.deny(game.getPlayerList().getPlayers().getFirst(),
                    AxiomPermission.USE));
            try {
                context.waitTicks(6);
                context.runOnClient(c -> {
                    require(!session.connected() && !session.connecting()
                            && !session.conversations().active().connected(), "Revocation left an active peer");
                    require(!session.design().hasDraft() && !session.anchors().hasLocks(),
                            "Revocation retained a design or selection claim");
                    require(session.lines().stream().anyMatch(line -> line.text().equals(
                            I18n.get("atelier.access.revoked"))),
                            "Missing permission notice");

                    try {
                        session.connectMcp();
                        throw new AssertionError("Reconnected while revoked");
                    } catch (IOException expected) {
                        // A client-side refusal avoids opening another transport.
                    }
                });
                require(job.isDone(), "Pending tool not cancelled");
                require(admin(context, "resume", lease, null).has("error"),
                        "Administration restarted a trial without owner access");
                var late = await(context, trial(context, "access", waitRequest(lease)));
                require(late.has("error"), "Late request accepted");
            } finally {
                server.runOnServer(game -> TestAccess.restore());
            }

            context.waitTicks(5);
            // Deliver a pre-revocation request after access has already returned.
            context.runOnClient(c -> ClientPlayNetworking.send(
                    new AtelierPackets.Request(-87, c.level.dimension().location(),
                            "atelier_scratch",
                            "{\"op\":\"release\",\"conversation\":\"access\",\"lease\":\"" + lease + "\"}")));
            var held = await(context, trial(context, "access", waitRequest(lease)));
            require("frozen".equals(held.get("state").getAsString()), held);
            var elapsed = held.get("elapsed").getAsInt();
            require(elapsed > 0 && elapsed < 80, held);
            context.waitTicks(5);
            require(await(context, trial(context, "access", waitRequest(lease))).get("elapsed").getAsInt() == elapsed,
                    "Regaining access restarted a frozen trial");
            admin(context, "resume", lease, null);
            context.waitTicks(90);
            require(await(context, trial(context, "access", waitRequest(lease))).get("elapsed").getAsInt() == 80,
                    "Explicit resume did not finish the retained trial");
        } finally {
            admin(context, "destroy", lease, null);
        }
    }

    private static void exhaustedLand(ClientGameTestContext context) {
        // Only reserve bounds. No blocks are mounted or simulated for these two plots.
        String wide = "{\"op\":\"allocate\",\"size\":[16000000,1,16000000]}";
        var first = capacityCall(context, wide);
        var second = capacityCall(context, wide);
        require("ready".equals(Values.required(first, "state")), first);
        require("waiting_space".equals(Values.required(second, "state")), second);
        require(second.get("queued").getAsBoolean() && !second.has("halted")
                && !Values.required(second, "queueReason").isBlank(), second);
        admin(context, "destroy", Values.required(first, "lease"), null);
        String lease = Values.required(second, "lease");
        for (int poll = 0; poll < 20; poll++) {
            context.waitTicks(40);
            var current = capacityCall(context, waitRequest(lease));
            require(lease.equals(Values.required(current, "lease")), current);
            if (!current.get("queued").getAsBoolean()) {
                require(poll > 0 && "ready".equals(Values.required(current, "state")), current);
                require(!current.has("queueReason") && !current.has("halted"), current);
                admin(context, "destroy", lease, null);
                System.out.println("Atelier scratch: polling preserved idle disposal and promoted the same lease");
                return;
            }
        }

        throw new AssertionError("Polling kept an exhausted dimension alive");
    }

    private static void awaitRunning(ClientGameTestContext context, int expected) {
        // Loading chunks also reports "running". Freeze only after each machine has actually ticked.
        for (int i = 0; i < 24; i++) {
            context.waitTicks(2);
            var view = admin(context, "list", null, null);
            long active = view.getAsJsonArray("entries").asList().stream().map(v -> v.getAsJsonObject())
                    .filter(e -> "running".equals(e.get("state").getAsString()) && e.get("elapsed").getAsLong() > 0)
                    .count();
            if (active == expected) {
                return;
            }
        }
        throw new AssertionError("Expected " + expected + " running trials with elapsed ticks");
    }

    private static void freezeRunning(ClientGameTestContext context) {
        var allocated = await(context, trial(context, "isolated", "{\"op\":\"allocate\",\"size\":[1,1,1]}"));
        var lease = allocated.get("lease").getAsString();
        require(await(context, trial(context, "other", waitRequest(lease))).has("error"), "Lease leaked across chats");
        var job = trial(context, "isolated", "{\"op\":\"run\",\"ticks\":50,\"lease\":\"" + lease + "\"}");
        awaitRunning(context, 1);
        admin(context, "freeze", lease, null);
        var stopped = await(context, job);
        require("frozen".equals(stopped.get("state").getAsString()), stopped);
        var elapsed = stopped.get("elapsed").getAsInt();
        require(elapsed > 0 && elapsed < 50, stopped);
        context.waitTicks(12);
        var paused = await(context, trial(context, "isolated", waitRequest(lease)));
        require(paused.get("elapsed").getAsInt() == elapsed, paused);
        admin(context, "resume", lease, null);
        context.waitTicks(60);

        var done = await(context, trial(context, "isolated", waitRequest(lease)));
        require(done.get("elapsed").getAsInt() == 50, done);
        admin(context, "destroy", lease, null);
    }

    static JsonObject setting(ClientGameTestContext context, String field, int limit) {
        var current = admin(context, "get", null, null);
        var settings = current.getAsJsonObject("limits").deepCopy();
        settings.add("revision", current.get("revision"));
        settings.addProperty(field, limit);
        var reply = admin(context, "save", null, settings);
        require(reply.has("limits") && !reply.getAsJsonObject("limits").has("parallel"), reply);
        return reply;
    }

    private static JsonObject capacityCall(ClientGameTestContext ctx, String request) {
        return await(ctx, trial(ctx, "capacity", request));
    }

    private static void slab(ClientGameTestContext ctx, String key, int y, String block) {
        ctx.waitTicks(2);
        var reply = capacityCall(ctx, key + """
                "op":"write","parts":[{"from":[0,%d,0],"to":[31,%d,31],"block":"%s"}]}
                """.formatted(y, y, block));
        require(!reply.has("error"), reply);
    }

    private static void capacity(ClientGameTestContext ctx) {
        var allocated = capacityCall(ctx, "{\"op\":\"allocate\",\"preset\":\"large\"}");
        String lease = allocated.get("lease").getAsString();
        String key = "{\"lease\":\"" + lease + "\",";
        String run = key + "\"op\":\"run\",\"ticks\":2}";
        try {
            for (int y = 0; y < 4; y++) {
                slab(ctx, key, y, "stone");
            }

            ctx.waitTicks(2);
            var extra = capacityCall(ctx, key + """
                    "op":"write","parts":[{"from":[0,4,0],"block":"stone"}]}
                    """);
            require(!extra.has("error"), extra);
            ctx.waitTicks(2);
            var loading = trial(ctx, "capacity", run);
            ctx.waitTicks(5);
            admin(ctx, "freeze", lease, null);
            var paused = await(ctx, loading);
            require(paused.get("elapsed").getAsInt() == 0 && "frozen".equals(paused.get("state").getAsString()),
                    paused);
            admin(ctx, "resume", lease, null);
            var result = new JsonObject();

            for (int i = 0; i < 50; i++) {
                ctx.waitTicks(5);
                result = capacityCall(ctx, key + """
                        "op":"read","from":[0,0,0],"to":[0,0,0]}
                        """);
                if (!"running".equals(result.get("state").getAsString())) {
                    break;
                }
            }

            require(result.get("resultReady").getAsBoolean() && result.get("elapsed").getAsInt() == 2, result);
            int total = 0;
            while (true) {
                var slice = capacityCall(ctx, key + """
                        "op":"read","offset":%d}
                        """.formatted(total));
                int count = slice.getAsJsonArray("blocks").size();
                require(count > 0 && count <= 256, slice);
                total += count;
                if (!slice.has("nextOffset")) {
                    break;
                }
                require(total == slice.get("nextOffset").getAsInt() && total < 4097, slice);
            }
            require(total == 4097, "Lost part of a frozen draft: " + total);
            slab(ctx, key, 4, "air");
            ctx.waitTicks(20);
            for (int y = 0; y < 4; y++) {
                slab(ctx, key, y, "air");
            }

            require(capacityCall(ctx, waitRequest(lease)).getAsJsonArray("blocks").isEmpty(), "Empty cells retained");
            for (int y = 4; y < 8; y++) {
                slab(ctx, key, y, "stone");
            }
            var moved = capacityCall(ctx, run);
            require(moved.get("resultReady").getAsBoolean() && moved.get("elapsed").getAsInt() == 4, moved);
            ctx.waitTicks(20);
            slab(ctx, key, 4, "redstone_block");
            var loaded = capacityCall(ctx, run);
            require(loaded.get("resultReady").getAsBoolean() && loaded.get("overloads").getAsInt() == 0, loaded);
            System.out.println("Atelier scratch: 4097 blocks, paged read, freeze during loading and move passed");
        } finally {
            admin(ctx, "destroy", lease, null);
        }
    }

    private static void simultaneous(ClientGameTestContext context) {
        var leases = new ArrayList<String>();
        var jobs = new ArrayList<CompletableFuture<JsonObject>>();
        for (int i = 0; i < 3; i++) {
            String size = i == 2 ? "[2,2,1]" : "[1,1,1]";
            var allocated = await(context, trial(context, "trial" + i, "{\"op\":\"allocate\",\"size\":" + size + "}"));
            require("ready".equals(allocated.get("state").getAsString()), allocated);
            String lease = allocated.get("lease").getAsString();
            leases.add(lease);
            String parts = switch (i) {
                case 0 -> "[{\"from\":[0,0,0],\"block\":\"redstone_block\"}]";
                case 1 -> "[{\"from\":[0,0,0],\"block\":\"redstone_lamp\"}]";
                default -> """
                        [{"from":[0,0,0],"block":"stone"},{"from":[1,0,0],"block":"redstone_lamp"},
                        {"from":[0,1,0],"block":"stone_button[face=floor]"}]
                        """;
            };
            var placed = await(context, trial(context, "trial" + i,
                    "{\"op\":\"write\",\"lease\":\"" + lease + "\",\"parts\":" + parts + "}"));
            require(!placed.has("error"), placed);
        }

        for (int i = 0; i < 3; i++) {
            String presses = i == 2 ? ",\"presses\":[{\"at\":[0,1,0],\"tick\":0},{\"at\":[0,1,0],\"tick\":39}]" : "";
            jobs.add(trial(context, "trial" + i,
                    "{\"op\":\"run\",\"ticks\":70,\"lease\":\"" + leases.get(i) + "\"" + presses + "}"));
        }

        awaitRunning(context, 3);
        admin(context, "freeze", leases.getFirst(), null);
        setting(context, "perPlayer", 0);
        var stopped = await(context, jobs.getFirst());
        int frozen = stopped.get("elapsed").getAsInt();
        require("frozen".equals(stopped.get("state").getAsString()) && frozen > 0 && frozen < 70, stopped);
        require(await(context, trial(context, "new", "{\"op\":\"allocate\",\"size\":[1,1,1]}")).has("error"),
                "disabled allocation");

        for (int i = 1; i < 3; i++) {
            var complete = await(context, jobs.get(i));
            require("ready".equals(complete.get("state").getAsString()) && complete.get("elapsed").getAsInt() == 70,
                    complete);
        }

        var paused = await(context, trial(context, "trial0", waitRequest(leases.getFirst())));
        require("frozen".equals(paused.get("state").getAsString()) && paused.get("elapsed").getAsInt() == frozen,
                paused);
        require(!admin(context, "resume", leases.getFirst(), null).has("error"),
                "Manual resume failed under reduced quota");
        context.waitTicks(73);
        setting(context, "perPlayer", 4);

        for (int i = 0; i < 3; i++) {
            var done = await(context, trial(context, "trial" + i, waitRequest(leases.get(i))));
            require(done.get("elapsed").getAsInt() == 70, done);
            if (i == 2) {
                require(done.getAsJsonArray("blocks").toString().contains("lit=false"), done);
                require(done.getAsJsonArray("updates").toString().contains("lit=true"), done);
            }

            admin(context, "destroy", leases.get(i), null);
        }
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        context.runOnClient(mc -> {
            var foot = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART,
                    BedPart.FOOT);
            var head = foot.setValue(BedBlock.PART,
                    BedPart.HEAD);
            var mesh = WorldMesh.capture(mc.level,
                    Map.of(BlockPos.ZERO, foot, BlockPos.ZERO.north(), head));
            require(mesh.quadCount() > 12, "No bed geometry " + mesh.quadCount());
        });

        context.waitFor(c -> c.getOverlay() == null, 400);
        context.runOnClient(
                c -> require("zh_cn".equals(c.getLanguageManager().getSelected()), "Expected Chinese scratch UI"));
        ConnectionScreenTest.apiAdministration(context);
        var session = AtelierClient.session();
        var path = context.computeOnClient(c -> {
            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });

        try (var mcp = new StdioClient(context, path)) {
            mcp.call("context", "{}");
            var large = mcp.call("scratch", "{\"op\":\"allocate\",\"size\":[65,64,64]}");
            require("ready".equals(Values.required(large, "state")), large);
            mcp.call("scratch", "{\"op\":\"release\",\"lease\":\"" + Values.required(large, "lease") + "\"}");
            require(mcp.raw("scratch", "{\"op\":\"allocate\",\"preset\":\"small\",\"ticks\":1}").has("isError"),
                    "The model may not request a lifetime");
            var permission = new AtomicReference<>(
                    TriState.DEFAULT);
            var configure = new AtomicReference<>(TriState.FALSE);
            var visitor = new AtomicReference<>(TriState.DEFAULT);
            PermissionCheckEvent.EVENT
                    .register((source, node) -> switch (node) {
                        case "atelier.scratch.manage" -> permission.get();
                        case "atelier.scratch.configure" -> configure.get();
                        case "atelier.scratch.visit" -> visitor.get();
                        default -> TriState.DEFAULT;
                    });

            permission.set(TriState.TRUE);
            var restricted = admin(context, "get", null, null);
            require(!restricted.has("limits") && restricted.get("admin").getAsBoolean(), restricted);
            configure.set(TriState.TRUE);
            permission.set(TriState.FALSE);
            var settings = admin(context, "get", null, null);
            require(settings.has("limits") && !settings.get("admin").getAsBoolean(), settings);
            permission.set(TriState.DEFAULT);
            ManagementTest.run(context, mcp);
            var access = admin(context, "get", null, null);
            require(access.has("limits"), access);

            var limits = access.getAsJsonObject("limits");
            limits.addProperty("revision", access.get("revision").getAsInt());
            require(!limits.has("maxAreas") && limits.get("lifetimeMinutes").getAsInt() == 10
                    && limits.get("requestsPer100Ticks").getAsInt() == 20, limits);
            limits.addProperty("perPlayer", 3);
            var saved = admin(context, "save", null, limits);
            require(saved.has("limits"), saved);
            require(admin(context, "save", null, limits).has("error"), "Stale save accepted");
            require(!mcp.published("scratch_settings"), "admin tool leaked");
            var lease = mcp.call("scratch", "{\"op\":\"allocate\",\"size\":[8,6,8]}").get("lease").getAsString();
            String token = "{\"lease\":\"" + lease + "\",";
            var full = mcp.call("scratch", "{\"op\":\"allocate\",\"size\":[6,24,6]}");
            var right = mcp.call("scratch", "{\"op\":\"allocate\",\"size\":[6,24,6]}");
            require(right.get("state").getAsString().equals("ready"), right);

            var wait = mcp.call("scratch", "{\"op\":\"allocate\",\"size\":[12,7,12]}");
            require(wait.get("state").getAsString().equals("waiting_space"), wait);
            var waiting = wait.get("lease").getAsString();
            require(wait.get("queued").getAsBoolean() && wait.get("leaseTicks").getAsLong() == 12000, wait);
            require(admin(context, "visit", waiting, null).has("error"), "Visited a queued draft");
            var list = admin(context, "list", null, null);
            require(list.get("mayVisit").getAsBoolean(), list);
            var ready = list.getAsJsonArray("entries").get(1).getAsJsonObject();
            var queue = list.getAsJsonArray("entries").get(3).getAsJsonObject();
            require(!queue.get("allocated").getAsBoolean() && Values.required(queue, "state").equals("waiting_space"),
                    queue);
            require(admin(context, "freeze", lease, null).has("entries"), "freeze");
            require(mcp.call("scratch", token + "\"op\":\"read\"}").get("state").getAsString().equals("frozen"),
                    "resume bypass");
            require(mcp.raw("scratch", token + "\"op\":\"run\"}").has("isError"), "frozen trial ran");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, session)));
            context.waitTicks(12);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.advanced"));
            context.waitTicks(6);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.settings.admin"));
            context.waitTicks(8);
            context.waitFor(c -> c.getOverlay() == null, 400);
            context.waitTicks(6);
            context.takeScreenshot("atelier-scratch-settings");
            context.runOnClient(c -> {
                ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
                ConnectionScreenTest.press(c, "2");
            });

            var concurrent = saved.getAsJsonObject("limits").deepCopy();
            concurrent.addProperty("revision", saved.get("revision").getAsInt());
            concurrent.addProperty("requestsPer100Ticks", 21);
            require(admin(context, "save", null, concurrent).has("limits"), "Concurrent settings save failed");
            context.runOnClient(c -> {
                ConnectionScreenTest.press(c, "atelier.apply");
                require(c.screen.children().stream()
                        .noneMatch(item -> item instanceof AbstractWidget w
                                && w.active && w.visible),
                        "Settings accepted edits during a pending save");
            });

            context.waitTicks(10);
            var rejected = admin(context, "get", null, null).getAsJsonObject("limits");
            require(rejected.get("perPlayer").getAsInt() == 3 && rejected.get("requestsPer100Ticks").getAsInt() == 21,
                    "Stale settings may not overwrite a concurrent edit");
            context.takeScreenshot("atelier-settings-conflict");
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.apply"));
            context.waitTicks(6);
            var immediate = admin(context, "get", null, null);
            require(immediate.getAsJsonObject("limits").get("perPlayer").getAsInt() == 2
                    && immediate.getAsJsonObject("limits").get("requestsPer100Ticks").getAsInt() == 21, immediate);
            context.runOnClient(c -> {
                ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
                ConnectionScreenTest.press(c, "3");
                ConnectionScreenTest.press(c, "atelier.apply");
            });

            context.waitTicks(5);
            require(admin(context, "get", null, null).getAsJsonObject("limits").get("perPlayer").getAsInt() == 3,
                    "Setting was not restored");

            context.runOnClient(c -> {
                ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
                ConnectionScreenTest.press(c, "20");
                configure.set(TriState.FALSE);
                ConnectionScreenTest.press(c, "atelier.apply");
            });

            context.waitFor(c -> !ConnectionScreenTest.visibleButton(c, "atelier.scratch.perPlayer"), 120);
            context.runOnClient(c -> {
                require(ConnectionScreenTest.visibleButton(c, "atelier.management.limit"),
                        "Scratch revocation hid unrelated selection settings");
                ConnectionScreenTest.press(c, "atelier.scratch.tab");
            });
            context.waitTicks(6);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.manage"));
            context.waitTicks(12);
            context.takeScreenshot("atelier-scratch-manage");
            visitTargets(context, queue, false);
            visitTargets(context, ready, true);
            visitor.set(TriState.FALSE);
            require(admin(context, "visit", full.get("lease").getAsString(), null).has("error"), "Revoked visit");
            permission.set(TriState.FALSE);
            configure.set(TriState.FALSE);
            var otherOwner = new JsonObject();
            otherOwner.addProperty("owner", UUID.randomUUID().toString());
            require(!admin(context, "destroy", lease, otherOwner).get("allowed").getAsBoolean(), "Revoked delegation");

            var own = admin(context, "list", null, null);
            require(own.get("allowed").getAsBoolean() && !own.get("admin").getAsBoolean()
                    && !own.has("limits") && own.getAsJsonArray("entries").size() == 4, own);
            limits.addProperty("revision", saved.get("revision").getAsInt());
            require(!admin(context, "save", null, limits).get("allowed").getAsBoolean(), "Revoked save");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, session)));
            context.waitTicks(10);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.tab"));
            context.waitTicks(6);
            context.runOnClient(c -> require(c.screen.children().stream()
                    .noneMatch(item -> item instanceof Button b &&
                            b.getMessage().getString()
                                    .equals(Component
                                            .translatable("atelier.scratch.perPlayer").getString())),
                    "Administrative settings leaked"));
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.manage"));
            context.waitTicks(8);
            context.takeScreenshot("atelier-scratch-own");
            visitTargets(context, ready, false);
            visitor.set(TriState.DEFAULT);
            permission.set(TriState.TRUE);
            configure.set(TriState.TRUE);
            require(admin(context, "get", null, null).has("limits"), "Node grant");
            context.runOnClient(c -> c.setScreen(null));
            admin(context, "resume", lease, null);
            checkScratchParts(context, mcp, full.get("lease").getAsString());
            admin(context, "destroy", full.get("lease").getAsString(), null);
            admin(context, "destroy", right.get("lease").getAsString(), null);
            require(mcp.call("scratch", waitRequest(waiting)).get("state").getAsString().equals("ready"),
                    "Not granted");
            admin(context, "destroy", waiting, null);
            require(mcp.raw("scratch", waitRequest(waiting)).has("isError"), "Destroyed lease remained");
            setting(context, "perPlayer", 4);
            setting(context, "requestsPer100Ticks", 20);
            freezeRunning(context);
            capacity(context);
            simultaneous(context);
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"tnt\",\"from\":[0,0,0]}]}");
            require(mcp.call("scratch", waitRequest(lease)).toString().contains("minecraft:tnt"), "Filtered TNT");
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"air\",\"from\":[0,0,0]}]}");
            context.waitTicks(2);
            require(mcp.raw("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"stone\",\"from\":[8,0,0]}]}")
                    .has("isError"), "Out of bounds");
            context.waitTicks(2);
            mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"stone","from":[1,1,1]},
                    {"block":"stone_button[face=floor]","from":[1,2,1]},
                    {"block":"redstone_lamp","from":[2,1,1]},
                    {"block":"piston[facing=east]","from":[3,1,3]},
                    {"block":"stone","from":[4,1,3]},
                    {"block":"redstone_block","from":[2,1,3]}]}
                    """);
            context.waitTicks(2);
            var first = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":1,\"press\":[1,2,1]}");
            require(!first.has("halted") && first.get("elapsed").getAsInt() == 1, first);
            context.waitTicks(32);
            var frozen = mcp.call("scratch", waitRequest(lease));
            require(frozen.toString().contains("lit=true") && frozen.get("elapsed").getAsInt() == 1, frozen);
            var continued = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":26}");
            require(continued.get("elapsed").getAsInt() == 27 && continued.toString().contains("lit=false"), continued);
            require(mcp.call("scratch", waitRequest(lease)).toString().contains("5, 1, 3 minecraft:stone"),
                    "Piston did not continue");
            mcp.call("scratch", token + "\"op\":\"reset\"}");
            var test = mcp.call("scratch", token
                    + "\"op\":\"run\",\"ticks\":54,\"presses\":[{\"at\":[1,2,1],\"tick\":1},{\"at\":[1,2,1],\"tick\":28}]}");
            require(!test.has("halted") && test.toString().contains("lit=true")
                    && test.toString().contains("lit=false"), test);
            require(test.toString().split("lit=true", -1).length == 3, test);

            var after = mcp.call("scratch", token + "\"op\":\"read\"}");
            require(after.get("resultReady").getAsBoolean() && after.toString().contains("5, 1, 3 minecraft:stone"),
                    after);
            var pos = new BlockPos(3, 192, 1);
            world.getServer().runOnServer(server -> {
                var scratch = StreamSupport.stream(server.getAllLevels().spliterator(), false)
                        .filter(ScratchSpace::temporary).findFirst().orElseThrow();
                var unowned = new BlockPos(1024, 65, 1024);
                require(scratch.getBlockState(unowned).isAir(), "Scratch leak");
                require(!scratch.setBlock(unowned, Blocks.TNT.defaultBlockState(), 3),
                        "Unowned write");
                server.overworld().setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            });

            var imported = mcp.call("scratch", token + "\"op\":\"import\",\"from\":[3,192,1],\"target\":[0,0,0]}");
            require(!imported.get("resultReady").getAsBoolean() && imported.getAsJsonArray("updates").isEmpty(),
                    imported);
            context.waitTicks(2);
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"glass\",\"from\":[0,0,0]}]}");
            context.waitTicks(2);
            DesignTest.claimArea(context, mcp, pos, pos);
            var stale = mcp.raw("scratch", token + """
                    "op":"export","from":[0,0,0],"target":[3,192,1],"source":"result"}
                    """);
            require(stale.has("isError") && stale.toString().contains("Run a valid trial first"), stale);
            context.waitTicks(2);
            var receipt = mcp.call("scratch", token + "\"op\":\"export\",\"from\":[0,0,0],\"target\":[3,192,1]}");
            require("preview".equals(receipt.get("phase").getAsString()), receipt);
            world.getServer().runOnServer(
                    server -> require(server.overworld().getBlockState(pos).is(Blocks.STONE), "Export went live"));
            var neighbor = await(context, trial(context, "companion",
                    "{\"op\":\"allocate\",\"size\":[4,4,4],\"conversationTitle\":\"测试电路\"}"));
            var other = neighbor.get("lease").getAsString();
            var placed = await(context, trial(context, "companion", "{\"op\":\"write\",\"lease\":\"" + other
                    + "\",\"parts\":[{\"from\":[1,0,1],\"to\":[2,0,2],\"block\":\"iron_block\"}]}"));
            require(!placed.has("error"), placed);
            context.runOnClient(c -> session.title("测试电路"));
            var same = admin(context, "list", null, null).getAsJsonArray("entries");
            require(same.size() == 2
                    && same.asList().stream().allMatch(v -> v.getAsJsonObject().get("ambiguous").getAsBoolean()), same);
            require(!same.get(0).getAsJsonObject().get("group").equals(same.get(1).getAsJsonObject().get("group")),
                    same);
            context.runOnClient(c -> session.title("载人测试"));

            var renamed = admin(context, "list", null, null).getAsJsonArray("entries");
            require(renamed.asList().stream().noneMatch(v -> v.getAsJsonObject().get("ambiguous").getAsBoolean())
                    && renamed.asList().stream()
                            .anyMatch(v -> v.getAsJsonObject().get("title").getAsString().equals("载人测试")),
                    renamed);
            var display = Values.box(renamed.get(0).getAsJsonObject()).min();
            var companion = renamed.get(1).getAsJsonObject();
            var nextDisplay = Values.box(companion).min();
            require(!display.closerThan(nextDisplay, 64), "Draft plots packed together");
            var nextName = I18n.get("atelier.scratch.name", companion.get("number").getAsInt());
            var before = context.computeOnClient(c -> c.player.position());
            var mode = context.computeOnClient(c -> c.gameMode.getPlayerMode());
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visit");
                visit.addProperty("lease", lease);
                AtelierClient.scratch(visit);
            });

            context.waitFor(
                    c -> c.level != null && ScratchSpace.isScratch(c.level.dimension()) && c.player.isSpectator(),
                    150);
            context.waitFor(c -> c.level.getBlockState(display).is(Blocks.GLASS), 160);
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var output = TagValueOutput
                        .createWithContext(ProblemReporter.DISCARDING, server.registryAccess());
                player.saveWithoutId(output);
                var tag = output.buildResult();
                require(tag.getStringOr("Dimension", "").equals("minecraft:overworld"), "Saved a temporary dimension");
                require(tag.read("Pos", Vec3.CODEC).orElseThrow().distanceTo(before) < 1,
                        "Visitor position persisted");
                require(tag.read("playerGameType", GameType.LEGACY_ID_CODEC)
                        .orElseThrow() == mode, "Spectator mode persisted");
                System.out.println("Atelier scratch: saved the visitor's permanent position, mode and dimension");
            });

            context.waitTicks(85);
            context.runOnClient(c -> require(SelectionTool.hintBounds() != null,
                    "Visit hints expired"));
            context.takeScreenshot("atelier-scratch-visit");
            var cards = ConnectionScreenTest.binding(context, "key.atelier.cards");
            context.getInput().pressKey(cards);
            context.waitFor(c -> !session.workspace().showCards(), 30);
            context.getInput().pressKey(cards);
            context.waitFor(c -> session.workspace().showCards(), 30);
            context.runOnClient(c -> c.options.hideGui = true);
            context.waitTicks(5);
            context.runOnClient(
                    c -> require(SelectionTool.hintBounds() == null, "F1 hints"));
            context.runOnClient(c -> c.options.hideGui = false);
            context.waitTicks(4);
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
            context.waitTicks(12);
            context.takeScreenshot("atelier-scratch-return");
            context.runOnClient(c -> c.screen.children().stream()
                    .filter(v -> v instanceof Button b && b.getMessage().getString().startsWith(nextName + " "))
                    .map(Button.class::cast)
                    .findFirst().orElseThrow().onPress());
            context.waitFor(c -> c.screen == null && c.player.blockPosition().closerThan(nextDisplay, 24)
                    && c.level.getBlockState(nextDisplay.offset(1, 0, 1)).is(Blocks.IRON_BLOCK), 160);
            context.waitTicks(12);
            context.takeScreenshot("atelier-scratch-companion");
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
            context.waitTicks(12);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.back"));
            context.waitFor(c -> c.level != null && !ScratchSpace.isScratch(c.level.dimension())
                    && c.gameMode.getPlayerMode() == mode && c.player.position().distanceTo(before) < 2, 160);
            context.waitTicks(6);
            require(session.design().hasDraft(), "Visit removed the design");
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visit");
                visit.addProperty("lease", lease);
                AtelierClient.scratch(visit);
            });

            context.waitFor(
                    c -> c.level != null && ScratchSpace.isScratch(c.level.dimension()) && c.player.isSpectator(),
                    150);
            permission.set(TriState.FALSE);
            context.waitTicks(25);
            require(context.computeOnClient(c -> c.level != null && ScratchSpace.isScratch(c.level.dimension())),
                    "Own visit required an administrative grant");
            require(mcp.call("scratch", token + "\"op\":\"read\"}").has("blocks"), "Visiting read failed");
            var progress = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":8}");
            require(progress.get("ticks").getAsInt() == 8, progress);
            var live = mcp.call("survey", """
                    {"from":[3,192,1],"to":[3,192,1],"mode":"match","block":"stone","options":{"source":"world"}}
                    """);
            require(live.get("matched").getAsInt() == 1, live);
            var proposed = mcp.call("survey", """
                    {"from":[3,192,1],"to":[3,192,1],"mode":"match","block":"glass"}
                    """);
            require(proposed.get("matched").getAsInt() == 1, proposed);
            mcp.call("scratch", token + """
                    "op":"import","source":"world","from":[3,192,1],"target":[0,0,0]}
                    """);
            var readBack = mcp.call("scratch", token + """
                    "op":"read","source":"design","from":[0,0,0]}
                    """);
            require(readBack.getAsJsonArray("blocks").toString().contains("minecraft:stone"), readBack);
            world.getServer().runOnServer(server -> require(server.overworld().getBlockState(pos).is(Blocks.STONE),
                    "The projected design was written during the visit"));
            context.runOnClient(c -> {
                var back = new JsonObject();
                back.addProperty("op", "back");
                AtelierClient.scratch(back);
            });

            context.waitFor(c -> c.level != null && !ScratchSpace.isScratch(c.level.dimension())
                    && c.gameMode.getPlayerMode() == mode && c.player.position().distanceTo(before) < 2, 160);
            context.waitTicks(6);
            require(admin(context, "destroy", other, null).get("allowed").getAsBoolean(),
                    "Owner could not destroy own draft");
            permission.set(TriState.TRUE);
            require(session.design().hasDraft(), "Revocation removed the design");
            var reviewed = mcp.call("action", "{\"op\":\"present\"}");
            require(!reviewed.has("error") && session.design().ready(), reviewed);
            mcp.call("scratch", token + "\"op\":\"release\"}");
            require(mcp.raw("scratch", token + "\"op\":\"read\"}").has("isError"), "Expired lease");
            setting(context, "perPlayer", 0);
            require(admin(context, "list", null, null).getAsJsonArray("entries").isEmpty(),
                    "Released draft remained");
            setting(context, "perPlayer", 4);
            exhaustedLand(context);
            ProbeTest.run(context, world);
            world.getServer().runOnServer(server -> ScratchLeaseTest
                    .run(server.getPlayerList().getPlayers().getFirst()));
        }
    }
}
