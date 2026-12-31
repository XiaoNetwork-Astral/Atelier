package me.bluefunny.atelier.test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.moulberry.axiom.restrictions.AxiomPermission;

import org.lwjgl.glfw.GLFW;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ServerLink;
import me.bluefunny.atelier.client.camera.WorldMesh;
import me.bluefunny.atelier.client.ui.AtelierScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.client.ui.ManagementChecks;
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
            var name = draftName(entry);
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

    private static void clickSetting(Minecraft client, String key) {
        var screen = client.screen;
        var label = Component.translatable(key);
        var button = screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> b.visible && b.getMessage().equals(label)).findFirst().orElseThrow();
        int x = button.getX() + button.getWidth() / 2;
        int y = button.getY() + button.getHeight() / 2;
        screen.mouseClicked(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT);
        if (client.screen != null) {
            client.screen.mouseReleased(x, y, GLFW.GLFW_MOUSE_BUTTON_LEFT);
        }
    }

    private static String draftName(JsonObject entry) {
        return I18n.get("atelier.scratch.name", entry.get("number").getAsInt());
    }

    private static String draftName(List<JsonObject> entries, String lease) {
        return entries.stream().filter(entry -> lease.equals(Values.required(entry, "lease")))
                .map(ScratchTest::draftName).findFirst().orElseThrow();
    }

    private static boolean draftControl(int number, String state, int live) {
        var rows = AtelierClient.session().conversations().active().lines().stream()
                .filter(line -> line.event() && line.status().startsWith("scratch:")).toList();
        String label = I18n.get("atelier.scratch.name", number);
        String status = I18n.get("atelier.scratch." + state);
        return rows.size() == live && rows.stream().filter(line -> line.text().contains(label)
                && line.text().contains(status)).count() == 1;
    }

    private static void checkModelLeaseFields(JsonObject result) {
        require(!result.has("leaseTicks") && !result.has("lifetimeMinutes") && !result.has("queueMinutes")
                && !result.has("renewVersion") && !result.has("destroyVersion"), result);
    }

    private static String waitRequest(String lease) {
        return "{\"lease\":\"" + lease + "\",\"op\":\"read\"}";
    }

    private static final class VisitLayouts implements AutoCloseable {
        private final ClientGameTestContext context;
        private final ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display> original;
        private final AtomicReference<JsonObject> layout = new AtomicReference<>();
        private final AtomicInteger cleared = new AtomicInteger();

        @SuppressWarnings("unchecked")
        VisitLayouts(ClientGameTestContext context) {
            this.context = context;
            original = context.computeOnClient(c -> {
                var type = AtelierPackets.DISPLAY_TYPE;
                var handler = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Display>) ClientPlayNetworking
                        .unregisterReceiver(type.id());
                require(handler != null, "Missing display packet receiver");
                ClientPlayNetworking.registerReceiver(type, (packet, network) -> {
                    handler.receive(packet, network);
                    var update = JsonParser.parseString(packet.json()).getAsJsonObject();
                    if (update.has("scratchPlot")) {
                        layout.set(update);
                    } else if (Values.flag(update, "scratchHidden", false)) {
                        layout.set(null);
                        cleared.incrementAndGet();
                    }
                });
                return handler;
            });
        }

        void check(JsonObject entry, Camera home) {
            int number = entry.get("number").getAsInt();
            context.waitFor(c -> {
                var shown = layout.get();
                var draft = shown == null ? null : shown.getAsJsonObject("draft");
                return draft != null && draft.get("number").getAsInt() == number;
            }, 160);
            var shown = layout.get();
            var draft = shown.getAsJsonObject("draft");
            require(shown.keySet().equals(Set.of("player", "draft", "scratchPlot", "visitOrigin"))
                    && entry.get("player").equals(shown.get("player")) && entry.get("title").equals(draft.get("title"))
                    && entry.get("from").equals(draft.get("from")) && entry.get("to").equals(draft.get("to"))
                    && entry.get("state").equals(draft.get("state"))
                    && Values.point(BlockPos.ZERO).equals(shown.get("scratchPlot")), shown);
            var origin = shown.getAsJsonObject("visitOrigin");
            require(BlockPos.containing(home.position()).equals(Values.point(origin, "position"))
                    && origin.get("yaw").getAsFloat() == home.yaw() && origin.get("pitch").getAsFloat() == home.pitch(),
                    origin);
        }

        @Override
        public void close() {
            context.runOnClient(c -> {
                var type = AtelierPackets.DISPLAY_TYPE;
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            });
        }
    }

    private record Camera(Vec3 position, float yaw, float pitch) {
        void apply(ClientGameTestContext context, TestServerContext server) {
            server.runOnServer(game -> {
                var player = game.getPlayerList().getPlayers().getFirst();
                require(player.isSpectator() && ScratchSpace.temporary(player.level()), "Missing scratch visitor");
                require(player.teleportTo(player.level(), position.x, position.y, position.z, Set.of(),
                        yaw, pitch, false), "Could not position the scratch test camera");
            });
            context.waitFor(c -> c.player.position().distanceToSqr(position) < 0.01
                    && Math.abs(Mth.wrapDegrees(c.player.getYRot() - yaw)) < 1
                    && Math.abs(c.player.getXRot() - pitch) < 1, 100);
        }
    }

    private static boolean insideVisit(Vec3 pos, BlockBox box) {
        return pos.x >= box.min().getX() && pos.x < box.max().getX() + 1.0
                && pos.z >= box.min().getZ() && pos.z < box.max().getZ() + 1.0;
    }

    private static boolean airOrUnloaded(Minecraft c, BlockPos marker) {
        return !c.level.hasChunkAt(marker) || c.level.getBlockState(marker).isAir();
    }

    private static void visitFlight(ClientGameTestContext context, TestServerContext server, BlockBox box,
            boolean above) {
        var max = box.max();
        double height = above ? max.getY() + 0.5 : box.min().getY() + 0.5;
        var start = new Vec3(max.getX() - 0.5, height, max.getZ() - 0.5);
        new Camera(start, -45, 0).apply(context, server);
        var forward = ConnectionScreenTest.binding(context, "key.forward");
        var vertical = ConnectionScreenTest.binding(context, above ? "key.jump" : "key.sneak");
        context.getInput().holdKey(forward);
        try {
            context.getInput().holdKey(vertical);
            try {
                context.waitFor(c -> c.player.getX() > max.getX() + 0.4 && c.player.getZ() > max.getZ() + 0.4
                        && (above ? c.player.getY() > max.getY() + 8 : c.player.getY() < box.min().getY() - 8), 120);
                context.runOnClient(c -> {
                    var body = c.player.getBoundingBox();
                    require(body.maxX <= max.getX() + 1.0001 && body.maxZ <= max.getZ() + 1.0001,
                            "The predicted spectator body crossed the plot while moving: " + body);
                });
            } finally {
                context.getInput().releaseKey(vertical);
            }
        } finally {
            context.getInput().releaseKey(forward);
        }
        context.waitFor(c -> c.player.isSpectator() && insideVisit(c.player.position(), box)
                && (above ? c.player.getY() > max.getY() : c.player.getY() < box.min().getY()), 100);
        server.runOnServer(game -> {
            var player = game.getPlayerList().getPlayers().getFirst();
            var body = player.getBoundingBox();
            require(ScratchSpace.temporary(player.level()) && player.isSpectator()
                    && insideVisit(player.position(), box)
                    && body.maxX <= max.getX() + 1.0001 && body.maxZ <= max.getZ() + 1.0001
                    && (above ? player.getY() > max.getY() : player.getY() < box.min().getY()),
                    "Scratch visit did not restrain X/Z and preserve Y: " + player.position());
        });
    }

    private static void visitBelowWorld(ClientGameTestContext context, TestServerContext server, BlockBox plot) {
        var min = plot.min();
        var below = new Vec3(min.getX() + 8, min.getY() - 80, min.getZ() + 8);
        float health = server.computeOnServer(game -> game.getPlayerList().getPlayers().getFirst().getHealth());
        new Camera(below, 0, 0).apply(context, server);
        int entered = server.computeOnServer(game -> game.getTickCount());
        for (int poll = 0; poll < 120; poll++) {
            boolean observed = server.computeOnServer(game -> {
                var visitor = game.getPlayerList().getPlayers().getFirst();
                require(visitor.isAlive() && visitor.isSpectator() && ScratchSpace.temporary(visitor.level())
                        && visitor.getHealth() == health && visitor.position().distanceToSqr(below) < 1,
                        "Visiting below the world changed health, mode or position");
                return game.getTickCount() - entered > 20;
            });
            if (observed) {
                return;
            }
            context.waitTick();
        }
        throw new AssertionError("No full observation interval below the scratch world");
    }

    private static void visitBoundary(ClientGameTestContext context, TestServerContext server, BlockBox plot) {
        var initial = context.computeOnClient(c -> new Camera(c.player.position(), c.player.getYRot(),
                c.player.getXRot()));
        var min = plot.min();
        context.runOnClient(c -> require(c.screen == null && !c.options.hideGui
                && AtelierClient.session().workspace().showRegions(), "Boundary screenshots need visible overlays"));
        var near = new Vec3(min.getX() + 1.5, min.getY() + 5, min.getZ() + 8);
        new Camera(near, 90, 8).apply(context, server);
        context.takeScreenshot("atelier-scratch-edge-near");
        new Camera(near.add(6.5, 0, 0), 90, 8).apply(context, server);
        context.takeScreenshot("atelier-scratch-edge-far");
        new Camera(new Vec3(near.x, plot.max().getY() + 9, near.z), 90, 8).apply(context, server);
        context.takeScreenshot("atelier-scratch-edge-above");
        visitFlight(context, server, plot, true);
        visitFlight(context, server, plot, false);
        visitBelowWorld(context, server, plot);
        initial.apply(context, server);
    }

    private static void companionPreview(ClientGameTestContext context, TestServerContext server, VisitLayouts layouts,
            String lease, BlockBox plot, BlockPos marker) {
        String request = "{\"lease\":\"" + lease + "\",";
        var running = trial(context, "companion", request
                + "\"op\":\"run\",\"ticks\":40,\"players\":[{\"at\":[1,1,1]}]}");
        context.waitFor(c -> {
            var shown = layouts.layout.get();
            var draft = shown == null ? null : shown.getAsJsonObject("draft");
            return draft != null && draft.has("probes") && !draft.getAsJsonArray("probes").isEmpty();
        }, 120);
        server.runOnServer(game -> {
            var level = game.getPlayerList().getPlayers().getFirst().level();
            var base = new BlockPos(plot.min().getX(), plot.min().getY(), -plot.max().getZ() - 1);
            var simulated = base.offset(1, 0, 1);
            require(ScratchSpace.temporary(level) && level.hasChunkAt(simulated)
                    && level.getBlockState(simulated).is(Blocks.IRON_BLOCK)
                    && level.hasChunkAt(marker) && level.getBlockState(marker).isAir(),
                    "Draft display and physical simulation did not use separate, aligned coordinates");
        });
        context.takeScreenshot("atelier-scratch-companion-probe");
        var completed = await(context, running);
        require(completed.get("resultReady").getAsBoolean(), completed);

        // Erase a visible cell without unloading its chunk, then restore it for the next visit.
        String edit = request + "\"op\":\"write\",\"parts\":[{\"from\":[1,0,1],\"block\":\"%s\"}]}";
        var removed = await(context, trial(context, "companion", edit.formatted("air")));
        require(!removed.has("error"), removed);
        context.waitFor(c -> c.level.hasChunkAt(marker) && c.level.getBlockState(marker).isAir(), 120);
        var restored = await(context, trial(context, "companion", edit.formatted("iron_block")));
        require(!restored.has("error"), restored);
        context.waitFor(c -> c.level.getBlockState(marker).is(Blocks.IRON_BLOCK), 120);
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
            if (op.equals("destroy") && !payload.has("destroyVersion")) {
                var entries = admin(context, "list", null, settings).getAsJsonArray("entries");
                if (entries != null) {
                    entries.asList().stream().map(row -> row.getAsJsonObject())
                            .filter(row -> lease.equals(Values.required(row, "lease"))).findFirst()
                            .ifPresent(row -> payload.add("destroyVersion", row.get("destroyVersion")));
                }
            }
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

    private static void creationRetry(ClientGameTestContext context, TestServerContext server) {
        var probe = server.computeOnServer(ScratchLeaseTest.CreationRetry::new);
        try {
            var initial = server.computeOnServer(game -> List.of(probe.begin(), probe.list()));
            context.waitTicks(2);
            var refreshed = server.computeOnServer(game -> probe.list());
            context.runOnClient(c -> ConnectionScreenTest.creationIssue(initial.getFirst()));
            ManagementChecks.checkRetryConfirmation(context, server, initial.getLast(), refreshed);
            for (int i = 0; i < 100; i++) {
                if (server.computeOnServer(game -> probe.finish())) {
                    System.out.println(
                            "Atelier scratch: temporary directory failure, backoff and authorized requeue passed");
                    return;
                }
                context.waitTicks(1);
            }
            throw new AssertionError("Temporary creation retry deadline did not pass");
        } finally {
            server.runOnServer(game -> probe.close());
        }
    }

    static void revokeAccess(ClientGameTestContext context,
            TestServerContext server) {
        var session = AtelierClient.session();
        var descriptor = ChannelTest.connect(context, false);
        var lease = await(context, trial(context, "access", "{\"op\":\"allocate\",\"chunks\":[1,1]}"))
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

    private static JsonObject sampleArgs(BlockPos at, String conversation, int ticks) {
        return JsonParser.parseString("""
                {"op":"simulate","at":%s,"conversation":"%s","ticks":%d,
                 "nbt":{"set":[{"path":["CustomName"],"value":"'Queue probe'"}]}}
                """.formatted(Values.point(at), conversation, ticks)).getAsJsonObject();
    }

    private static CompletableFuture<JsonObject> sample(ClientGameTestContext context, BlockPos at,
            String conversation, int ticks) {
        var payload = sampleArgs(at, conversation, ticks);
        return context.computeOnClient(c -> AtelierClient.session().link().call("atelier_nbt", payload));
    }

    private static String validation(ClientGameTestContext context, String state) {
        for (int poll = 0; poll < 30; poll++) {
            var entries = admin(context, "list", null, null).getAsJsonArray("validations");
            if (entries != null) {
                for (var entry : entries) {
                    var job = entry.getAsJsonObject();
                    if (state.equals(Values.required(job, "state"))) {
                        return Values.required(job, "id");
                    }
                }
            }

            context.waitTicks(2);
        }

        throw new AssertionError("Expected NBT validation state " + state);
    }

    private static void validationQueue(ClientGameTestContext context, StdioClient mcp,
            TestSingleplayerContext world, AtomicReference<TriState> contents) {
        var previous = admin(context, "get", null, null).getAsJsonObject("limits");
        var enabled = NbtTest.settings(context, true, true);
        require(enabled.getAsJsonObject("limits").get("nbtEdit").getAsBoolean(), enabled);
        setting(context, "perPlayer", 1);
        String stoppedScope = HistoryProbe.scope(context);
        String otherScope = UUID.randomUUID().toString();
        var allocation = await(context, trial(context, stoppedScope, "{\"op\":\"allocate\",\"chunks\":[1,1]}"));
        var lease = Values.required(allocation, "lease");
        var token = "{\"lease\":\"" + lease + "\",";
        var at = new BlockPos(6, 196, 1);
        try {
            var baseline = world.getServer().computeOnServer(server -> {
                var level = server.overworld();
                require(level.isEmptyBlock(at), "Queue fixture collided with the Overworld");
                level.setBlockAndUpdate(at, Blocks.BARREL.defaultBlockState());
                var barrel = level.getBlockEntity(at);
                ((Container) barrel).setItem(0, new ItemStack(Items.DIAMOND, 2));
                return barrel.saveWithoutMetadata(server.registryAccess());
            });
            var retained = freezeProtectedRun(context, stoppedScope, lease, at, contents);
            var first = sample(context, at, stoppedScope, 400);
            var running = validation(context, "running");
            var waiting = sample(context, at, otherScope, 100);
            var queued = validation(context, "queued");
            var caps = mcp.call("scratch", "{\"op\":\"limits\"}").getAsJsonObject("nbt");
            var status = caps.getAsJsonObject("validation");
            require(!first.isDone() && !waiting.isDone() && !running.equals(queued)
                    && status.get("running").getAsBoolean() && status.get("queued").getAsInt() == 1, caps);
            ConnectionScreenTest.cancelQueuedValidation(context);
            require(!first.isDone() && running.equals(validation(context, "running")),
                    "Cancelling the queued validation interrupted its active predecessor");
            var rejected = await(context, waiting);
            require(rejected.has("error") && !rejected.has("accepted") && !rejected.has("reloaded"), rejected);

            var survivor = sample(context, at, otherScope, 100);
            require(!queued.equals(validation(context, "queued")), "A cancelled request was reused");
            setting(context, "perPlayer", 2);
            var stop = new JsonObject();
            stop.addProperty("op", "stop");
            stop.addProperty("stopSource", "player");
            stop.addProperty("conversation", stoppedScope);
            var pendingStop = context.computeOnClient(c -> {
                var link = AtelierClient.session().link();
                return List.of(link.call("atelier_nbt", sampleArgs(at, stoppedScope, 100)),
                        link.call("atelier_action", stop));
            });
            var stopped = await(context, pendingStop.getLast());
            require(!stopped.has("error"), stopped);
            var interrupted = await(context, first);
            require(interrupted.has("error") && Values.required(interrupted, "error").contains("conversation stopped")
                    && !interrupted.has("accepted") && !interrupted.has("decoded"), interrupted);
            var earlierSource = await(context, pendingStop.getFirst());
            require(earlierSource.has("error")
                    && Values.required(earlierSource, "error").contains("conversation stopped")
                    && !earlierSource.has("accepted") && !earlierSource.has("reloaded"), earlierSource);
            var done = await(context, survivor);
            require(done.get("accepted").getAsBoolean() && done.get("ticks").getAsInt() == 100
                    && done.get("reloaded").getAsString().contains("Queue probe"), done);

            setting(context, "perPlayer", 0);
            var denied = await(context, sample(context, at, otherScope, 100));
            require(denied.has("error") && !denied.has("accepted"), denied);
            caps = mcp.call("scratch", "{\"op\":\"limits\"}").getAsJsonObject("nbt");
            status = caps.getAsJsonObject("validation");
            require(!caps.getAsJsonObject("simulate").get("allowed").getAsBoolean()
                    && !status.get("running").getAsBoolean() && status.get("queued").getAsInt() == 0, caps);
            var ordinary = await(context, trial(context, stoppedScope, token + "\"op\":\"read\",\"at\":[0,0,0]}"));
            require(ordinary.get("elapsed").equals(retained.get("elapsed"))
                    && ordinary.get("snbt").equals(retained.get("snbt")), ordinary);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var barrel = level.getBlockEntity(at);
                require(level.getBlockState(at).is(Blocks.BARREL) && barrel != null
                        && baseline.equals(barrel.saveWithoutMetadata(server.registryAccess())),
                        "Cancellation or simulated data changed the real barrel");
            });
        } finally {
            admin(context, "destroy", lease, null);
            setting(context, "perPlayer", previous.get("perPlayer").getAsInt());
            NbtTest.settings(context, previous.get("nbtEdit").getAsBoolean(), false);
        }
    }

    private static JsonObject freezeProtectedRun(ClientGameTestContext context, String conversation, String lease,
            BlockPos at, AtomicReference<TriState> contents) {
        String token = "{\"lease\":\"" + lease + "\",";
        var imported = await(context, trial(context, conversation, token + """
                "op":"import","source":"world","from":%s,"target":[0,0,0],"contents":true}
                """.formatted(Values.point(at))));
        require(!imported.has("error"), imported);
        String read = token + "\"op\":\"read\",\"at\":[0,0,0]}";
        var before = await(context, trial(context, conversation, read));
        require(before.get("snbt").getAsString().contains("diamond"), before);
        var running = trial(context, conversation, token + "\"op\":\"run\",\"ticks\":100}");
        awaitRunning(context, 1);
        contents.set(TriState.FALSE);
        try {
            admin(context, "freeze", lease, null);
            var answer = await(context, running);
            require(answer.has("error") && !answer.has("elapsed") && !answer.has("updates"), answer);
            var denied = await(context, trial(context, conversation, read));
            require(denied.has("error") && !denied.toString().contains("diamond"), denied);
            require(admin(context, "resume", lease, null).has("error"), "Resume bypassed revoked contents access");
        } finally {
            contents.set(TriState.DEFAULT);
        }
        var frozen = await(context, trial(context, conversation, read));
        require("frozen".equals(Values.required(frozen, "state")) && frozen.get("elapsed").getAsInt() > 0
                && frozen.get("elapsed").getAsInt() < 100 && frozen.get("snbt").equals(before.get("snbt")), frozen);
        return frozen;
    }

    private static void exhaustedLand(ClientGameTestContext context) {
        // Only reserve bounds. No blocks are mounted or simulated for these two plots.
        String wide = "{\"op\":\"allocate\",\"chunks\":[1000000,1000000]}";
        int height = capacityCall(context, "{\"op\":\"limits\"}").get("usableHeight").getAsInt();
        var first = capacityCall(context, wide);
        var second = capacityCall(context, wide);
        require("ready".equals(Values.required(first, "state")) && BlockPos.ZERO.equals(Values.point(first, "from"))
                && new BlockPos(15_999_999, height - 1, 15_999_999).equals(Values.point(first, "to")), first);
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
        var allocated = await(context, trial(context, "isolated", "{\"op\":\"allocate\",\"chunks\":[1,1]}"));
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
        try {
            modelControls(context, lease);
        } finally {
            admin(context, "destroy", lease, null);
        }
    }

    private static void modelControls(ClientGameTestContext context, String lease) {
        String request = "{\"lease\":\"" + lease + "\",";
        String read = request + "\"op\":\"read\",\"source\":\"design\"}";
        var design = await(context, trial(context, "isolated", request + """
                "op":"write","parts":[{"from":[2,1,1],"block":"emerald_block"}]}
                """));
        require(!design.has("error"), design);
        var running = trial(context, "isolated", request + "\"op\":\"run\",\"ticks\":80}");
        awaitRunning(context, 1);
        var freeze = await(context, trial(context, "isolated", request + "\"op\":\"freeze\"}"));
        require("frozen".equals(Values.required(freeze, "state"))
                && "model".equals(Values.required(freeze, "freezeReason")), freeze);
        checkModelLeaseFields(freeze);
        var paused = await(context, running);
        require(paused.get("elapsed").getAsInt() > 0 && paused.get("elapsed").getAsInt() < 80, paused);
        context.waitTicks(4);
        var held = await(context, trial(context, "isolated", read));
        require(held.get("elapsed").equals(paused.get("elapsed"))
                && held.get("blocks").toString().contains("minecraft:emerald_block"), held);
        var resumed = await(context, trial(context, "isolated", request + "\"op\":\"resume\"}"));
        require("running".equals(Values.required(resumed, "state")) && !resumed.has("freezeReason"), resumed);
        context.waitTicks(4);
        var later = await(context, trial(context, "isolated", waitRequest(lease)));
        require("running".equals(Values.required(later, "state"))
                && later.get("elapsed").getAsInt() > held.get("elapsed").getAsInt(), later);
        var ended = await(context, trial(context, "isolated", request + "\"op\":\"stop\"}"));
        require("ready".equals(Values.required(ended, "state")) && ended.get("elapsed").getAsInt() == 0
                && !ended.get("resultReady").getAsBoolean() && !ended.get("resetUsed").getAsBoolean(), ended);
        var stoppedDesign = await(context, trial(context, "isolated", read));
        require(stoppedDesign.get("blocks").equals(held.get("blocks")), stoppedDesign);

        require(admin(context, "freeze", lease, null).has("entries"), "Manual freeze failed");
        for (var op : List.of("resume", "stop", "reset")) {
            var blocked = await(context, trial(context, "isolated", request + "\"op\":\"" + op + "\"}"));
            require(blocked.has("error"), blocked);
        }
        var manual = await(context, trial(context, "isolated", read));
        require("frozen".equals(Values.required(manual, "state"))
                && "player".equals(Values.required(manual, "freezeReason"))
                && manual.get("blocks").equals(held.get("blocks")), manual);
        require(!admin(context, "resume", lease, null).has("error"), "Manual resume failed");
        var complete = await(context, trial(context, "isolated", request + "\"op\":\"run\",\"ticks\":1}"));
        require(complete.get("elapsed").getAsInt() == 1 && complete.get("resultReady").getAsBoolean(), complete);
        var reset = await(context, trial(context, "isolated", request + "\"op\":\"reset\"}"));
        require(reset.get("resetUsed").getAsBoolean() && reset.get("elapsed").getAsInt() == 0
                && reset.get("overloads").getAsInt() == 0 && !reset.get("resultReady").getAsBoolean(), reset);
        require(await(context, trial(context, "isolated", request + "\"op\":\"reset\"}")).has("error"),
                "Repeated autonomous reset succeeded");
        require(await(context, trial(context, "isolated", read)).get("blocks").equals(held.get("blocks")),
                "Autonomous reset erased the static design");
        var rerun = await(context, trial(context, "isolated", request + "\"op\":\"run\",\"ticks\":1}"));
        require(rerun.get("resultReady").getAsBoolean(), rerun);
        await(context, trial(context, "isolated", request + "\"op\":\"freeze\"}"));
        var selfFrozen = await(context, trial(context, "isolated", request + "\"op\":\"stop\"}"));
        require("frozen".equals(Values.required(selfFrozen, "state"))
                && "model".equals(Values.required(selfFrozen, "freezeReason"))
                && selfFrozen.get("resetUsed").getAsBoolean() && selfFrozen.get("elapsed").getAsInt() == 0
                && !selfFrozen.get("resultReady").getAsBoolean(), selfFrozen);
        require(await(context, trial(context, "isolated", read)).get("blocks").equals(held.get("blocks")),
                "Stopping the frozen trial erased its static design");
    }

    static void setting(ClientGameTestContext context, String field, int limit) {
        var current = admin(context, "get", null, null);
        var settings = current.getAsJsonObject("limits");
        settings.add("revision", current.get("revision"));
        settings.addProperty(field, limit);
        var reply = admin(context, "save", null, settings);
        require(reply.has("limits") && !reply.getAsJsonObject("limits").has("parallel"), reply);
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

    private static void capacity(ClientGameTestContext ctx, TestSingleplayerContext world) {
        var clock = new ProbeTest.Clock(true);
        var allocated = ProbeTest.allocate(world, clock,
                () -> capacityCall(ctx, "{\"op\":\"allocate\",\"preset\":\"large\"}"));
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
            clock.finishLoading();
            admin(ctx, "resume", lease, null);
            JsonObject result;
            int attempts = 0;
            do {
                ctx.waitTicks(5);
                result = capacityCall(ctx, key + """
                        "op":"read","from":[0,0,0],"to":[0,0,0]}
                        """);
            } while (++attempts < 50 && "running".equals(result.get("state").getAsString()));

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
            int chunksX = i == 2 ? 2 : 1;
            var allocated = await(context, trial(context, "trial" + i,
                    "{\"op\":\"allocate\",\"chunks\":[%d,1]}".formatted(chunksX)));
            require("ready".equals(allocated.get("state").getAsString()), allocated);
            String lease = allocated.get("lease").getAsString();
            leases.add(lease);
            String parts = switch (i) {
                case 0 -> "[{\"from\":[0,0,0],\"block\":\"redstone_block\"}]";
                case 1 -> "[{\"from\":[0,0,0],\"block\":\"redstone_lamp\"}]";
                default -> """
                        [{"from":[15,0,0],"block":"stone"},{"from":[16,0,0],"block":"redstone_lamp"},
                        {"from":[15,1,0],"block":"stone_button[face=floor]"}]
                        """;
            };
            var placed = await(context, trial(context, "trial" + i,
                    "{\"op\":\"write\",\"lease\":\"" + lease + "\",\"parts\":" + parts + "}"));
            require(!placed.has("error"), placed);
        }

        for (int i = 0; i < 3; i++) {
            String presses = i == 2
                    ? ",\"presses\":[{\"at\":[15,1,0],\"tick\":0},{\"at\":[15,1,0],\"tick\":39}]"
                    : "";
            jobs.add(trial(context, "trial" + i,
                    "{\"op\":\"run\",\"ticks\":70,\"lease\":\"" + leases.get(i) + "\"" + presses + "}"));
        }

        awaitRunning(context, 3);
        admin(context, "freeze", leases.getFirst(), null);
        setting(context, "perPlayer", 0);
        var stopped = await(context, jobs.getFirst());
        int frozen = stopped.get("elapsed").getAsInt();
        require("frozen".equals(stopped.get("state").getAsString()) && frozen > 0 && frozen < 70, stopped);
        require(await(context, trial(context, "new", "{\"op\":\"allocate\",\"chunks\":[1,1]}")).has("error"),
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
            var blocks = done.getAsJsonArray("blocks");
            if (i == 2) {
                require(blocks.toString().contains("16, 0, 0 minecraft:redstone_lamp[lit=false]"), done);
                require(done.getAsJsonArray("updates").toString().contains("lit=true"), done);
            } else {
                String block = i == 0 ? "redstone_block" : "redstone_lamp[lit=false]";
                require(blocks.size() == 1 && ("0, 0, 0 minecraft:" + block).equals(blocks.get(0).getAsString()), done);
            }

            admin(context, "destroy", leases.get(i), null);
        }
    }

    private static void checkRestoredDraftContents(ClientGameTestContext context, StdioClient mcp, String token,
            String readBarrel, String nameTag, AtomicReference<TriState> worldRead) {
        var before = mcp.call("scratch", readBarrel);
        require(before.get("elapsed").getAsInt() == 0 && before.get("snbt").getAsString().contains("Cargo"), before);
        mcp.call("scratch", token + """
                "op":"write","parts":[{"block":"air","from":[2,0,0]},
                {"block":"barrel","from":[2,0,0],"nbt":{"set":[{"path":["CustomName"],"value":%s}]}}]}
                """.formatted(new JsonPrimitive(nameTag)));
        var projects = mcp.call("project", "{\"op\":\"projects\"}").getAsJsonArray("projects");
        require(!projects.isEmpty(), "Expected a visible project before losing world read access");
        worldRead.set(TriState.FALSE);
        try {
            HistoryProbe.awaitSite(context, false);
            var visible = mcp.call("project", "{\"op\":\"projects\"}").getAsJsonArray("projects");
            require(visible.equals(projects) && visible.asList().stream()
                    .allMatch(row -> row.getAsJsonObject().keySet().equals(Set.of("region", "members"))), visible);
            require(mcp.raw("project", "{\"op\":\"history\"}").has("isError"),
                    "Project history remained readable without world access");
            var denied = mcp.raw("scratch", readBarrel);
            require(denied.has("isError") && denied.get("isError").getAsBoolean()
                    && !denied.toString().contains("Cargo"), denied);
            String independent = """
                    {"op":"simulate","block":"minecraft:barrel","ticks":100,
                     "nbt":{"set":[{"path":["CustomName"],"value":"'Independent'"}]}}
                    """;
            require(mcp.raw("nbt", independent).has("isError"), "Revoked work kept a trial grant");
            context.runOnClient(c -> require(AtelierClient.session().send("Test a new isolated barrel only"),
                    "Could not submit an independent template request"));
            var notice = mcp.raw("context", "{}");
            require(StdioClient.read(notice, 0).get("constructionPaused").getAsBoolean()
                    && StdioClient.read(notice, 1).has("playerMessages"), notice);
            var simulated = mcp.call("nbt", independent);
            require(simulated.get("accepted").getAsBoolean()
                    && simulated.get("reloaded").getAsString().contains("Independent"), simulated);
            var local = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}");
            String own = "{\"lease\":" + local.get("lease") + ",";
            mcp.call("scratch", own + "\"op\":\"write\",\"parts\":[{\"block\":\"gold_block\",\"from\":[0,0,0]}]}");
            var blocks = mcp.call("scratch", own + """
                    "op":"read","source":"design","from":[0,0,0],"to":[0,0,0]}
                    """).getAsJsonArray("blocks");
            require(blocks.size() == 1 && "0, 0, 0 minecraft:gold_block".equals(blocks.get(0).getAsString()), blocks);
            require(mcp.raw("scratch", own + "\"op\":\"export\",\"from\":[0,0,0],\"target\":[8,192,1]}").has("isError"),
                    "An isolated grant allowed a world export");
            mcp.call("scratch", own + "\"op\":\"release\"}");
            context.runOnClient(c -> AtelierClient.session().interrupt());
            require(mcp.raw("nbt", independent).has("isError"), "Player stop left an isolated trial grant active");
        } finally {
            worldRead.set(TriState.DEFAULT);
        }
        HistoryProbe.awaitSite(context, true);
        var restored = mcp.call("scratch", readBarrel);
        require(restored.get("blocks").equals(before.get("blocks")) && restored.get("snbt").equals(before.get("snbt")),
                restored);
        require(mcp.call("context", "{}").get("constructionPaused").getAsBoolean(),
                "Regaining read permission resumed writes without a new instruction");
        context.runOnClient(c -> require(AtelierClient.session().send("Continue the scratch copy"),
                "Could not send the renewed instruction"));
        var resumed = mcp.raw("context", "{}");
        require(!StdioClient.read(resumed, 0).get("constructionPaused").getAsBoolean()
                && StdioClient.read(resumed, 1).getAsJsonArray("playerMessages").get(0).getAsJsonObject()
                        .get("text").getAsString().equals("Continue the scratch copy"),
                resumed);
    }

    private static void checkDeniedDraftContents(ClientGameTestContext context, StdioClient mcp, String lease,
            String read, AtomicReference<TriState> contents) {
        contents.set(TriState.FALSE);
        try {
            var denied = mcp.raw("scratch", read);
            var data = StdioClient.read(denied, 0);
            require(Values.flag(denied, "isError", false) && !Values.flag(data, "ok", true)
                    && "Scratch block contents are currently unavailable".equals(Values.required(data, "error")),
                    denied);
            var status = mcp.call("scratch", waitRequest(lease));
            for (var reply : List.of(data, status)) {
                require(Values.flag(reply, "statusOnly", false) && "frozen".equals(Values.required(reply, "state"))
                        && "permissions_changed".equals(Values.required(reply, "freezeReason"))
                        && "access_revoked".equals(Values.required(reply, "reason"))
                        && "owner".equals(Values.required(reply, "recovery"))
                        && !reply.has("snbt") && !reply.has("blocks") && !reply.has("updates")
                        && !reply.toString().contains("Cargo"), reply);
            }
            require(!status.has("error"), status);
        } finally {
            contents.set(TriState.DEFAULT);
        }
        var resumed = admin(context, "resume", lease, null);
        require(!resumed.has("error"), resumed);
    }

    private static void copyContracts(ClientGameTestContext context, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> worldRead, AtomicReference<TriState> contents) {
        DesignTest.release(context, mcp);
        var source = new BlockPos(4, 192, 1);
        var destination = source.east(2);
        var barrel = source.east(4);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            level.setBlockAndUpdate(source, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(source.east(), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(destination, Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(destination.east(), Blocks.DIRT.defaultBlockState());
            level.setBlockAndUpdate(barrel, Blocks.AIR.defaultBlockState());
        });
        int region = DesignTest.claimArea(context, mcp, source, barrel);

        var settings = admin(context, "get", null, null);
        var limits = settings.getAsJsonObject("limits").deepCopy();
        limits.addProperty("revision", settings.get("revision").getAsInt());
        limits.addProperty("nbtEdit", true);
        if (!settings.get("nbtAcknowledged").getAsBoolean()) {
            limits.addProperty("acceptNbtRisk", true);
        }
        require(admin(context, "save", null, limits).has("limits"), "Could not enable NBT in scratch test");

        var lease = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}").get("lease").getAsString();
        String token = "{\"lease\":\"" + lease + "\",";
        try {
            mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"dirt","from":[0,0,0],"to":[1,0,0]}]}
                    """);
            String read = token + """
                    "op":"read","source":"design","from":[0,0,0],"to":[1,0,0]}
                    """;
            String importArea = token + """
                    "op":"import","source":"world","from":[4,192,1],"to":[5,192,1],"target":[0,0,0]
                    """;
            var copied = mcp.call("scratch", importArea + ",\"includeAir\":false}");
            require(copied.getAsJsonArray("sourceBlocks").size() == 1
                    && copied.get("sourceBlocks").toString().contains("minecraft:stone"), copied);
            var overlay = mcp.call("scratch", read).getAsJsonArray("blocks");
            require(overlay.size() == 2 && overlay.toString().contains("1, 0, 0 minecraft:dirt"), overlay);
            var mirrored = mcp.call("scratch", importArea + "}");
            require(mirrored.getAsJsonArray("sourceBlocks").size() == 2
                    && mirrored.get("sourceBlocks").toString().contains("minecraft:air"), mirrored);
            var mirror = mcp.call("scratch", read).getAsJsonArray("blocks");
            require(mirror.size() == 1 && mirror.toString().contains("0, 0, 0 minecraft:stone"), mirror);

            String exportArea = token + """
                    "op":"export","from":[0,0,0],"to":[1,0,0],"target":[6,192,1]
                    """;
            var dryExport = recoverExport(context, mcp, exportArea + "}");
            require("preview".equals(Values.required(dryExport, "phase")), dryExport);
            String destinationTail = """
                    {"from":[7,192,1],"to":[7,192,1],"mode":"match","block":"dirt"}
                    """;
            require(mcp.call("survey", destinationTail).get("matched").getAsInt() == 1, dryExport);
            var fullExport = mcp.call("scratch", exportArea + ",\"includeAir\":true}");
            require("preview".equals(Values.required(fullExport, "phase"))
                    && mcp.call("survey", destinationTail).get("matched").getAsInt() == 0, fullExport);

            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"glass\",\"from\":[0,0,0]}]}");
            world.getServer().runOnServer(
                    server -> server.overworld().setBlockAndUpdate(source, Blocks.ANDESITE.defaultBlockState()));
            String inPlace = token + "\"op\":\"export\",\"from\":[0,0,0],\"target\":[4,192,1]}";
            var stateConflict = mcp.raw("scratch", inPlace);
            require(stateConflict.has("isError") && stateConflict.toString().contains("4, 192, 1")
                    && stateConflict.toString().contains("minecraft:stone -> minecraft:andesite"), stateConflict);
            var refreshed = mcp.call("scratch", token + """
                    "op":"import","source":"world","refresh":true,"from":[4,192,1],"target":[0,0,0]}
                    """);
            require(refreshed.get("sourceBlocks").toString().contains("minecraft:andesite"), refreshed);
            var revised = mcp.call("scratch", inPlace);
            require("preview".equals(Values.required(revised, "phase")), revised);

            mcp.call("build", "{\"parts\":[{\"from\":[8,192,1],\"block\":\"barrel\"}]}");
            var futureBarrel = mcp.call("nbt", "{\"op\":\"read\",\"at\":[8,192,1]}");
            require("design".equals(Values.required(futureBarrel, "source"))
                    && "not_materialized".equals(Values.required(futureBarrel, "contentsSource"))
                    && futureBarrel.get("partial").getAsBoolean() && !futureBarrel.has("snbt"), futureBarrel);
            String importBarrel = token + """
                    "op":"import","from":[8,192,1],"target":[2,0,0],"contents":true
                    """;
            var projection = mcp.call("scratch", importBarrel + "}");
            require(!projection.has("sourceBlocks"), projection);
            String readBarrel = token + """
                    "op":"read","source":"design","from":[2,0,0],"to":[2,0,0],"at":[2,0,0]}
                    """;
            var empty = mcp.call("scratch", readBarrel);
            require(empty.getAsJsonArray("blocks").toString().contains("minecraft:barrel")
                    && empty.has("snbt") && !empty.get("snbt").getAsString().contains("CustomName"), empty);
            String name = token + """
                    "op":"write","parts":[{"block":"barrel","from":[2,0,0],
                    "nbt":{"set":[{"path":["CustomName"],"value":"'Cargo'"}]}}]}
                    """;
            mcp.call("scratch", name);
            String exportBarrel = token + """
                    "op":"export","from":[2,0,0],"target":[8,192,1],"contents":true}
                    """;
            var loaded = mcp.call("scratch", exportBarrel);
            require("preview".equals(Values.required(loaded, "phase")), loaded);
            var pending = mcp.call("nbt", "{\"op\":\"read\",\"at\":[8,192,1]}");
            require(pending.get("snbt").getAsString().contains("Cargo"), pending);
            world.getServer().runOnServer(server -> {
                require(server.overworld().getBlockState(barrel).isAir(), "Preview placed a barrel");
                require(server.overworld().getBlockState(destination.east()).is(Blocks.DIRT), "Preview cleared dirt");
                require(server.overworld().getBlockState(source).is(Blocks.ANDESITE), "Preview overwrote the source");
            });
            DesignTest.approve(context, mcp);
            for (var preview : List.of(fullExport, revised, loaded)) {
                var done = mcp.call("action", "{\"op\":\"wait\",\"action\":" + preview.get("action") + "}");
                require("complete".equals(Values.required(done, "phase")) && done.get("skipped").getAsInt() == 0, done);
            }

            DesignTest.release(context, mcp);
            context.runOnClient(c -> {
                var anchors = AtelierClient.session().anchors();
                require("complete".equals(anchors.activity(anchors.find(region))), "Export failed verification");
            });
            DesignTest.reclaim(context, mcp);
            mcp.call("scratch", importBarrel + ",\"source\":\"world\"}");
            var nameTag = world.getServer().computeOnServer(server -> server.overworld().getBlockEntity(barrel)
                    .saveWithoutMetadata(server.registryAccess()).get("CustomName").toString());
            checkDeniedDraftContents(context, mcp, lease, readBarrel, contents);
            checkRestoredDraftContents(context, mcp, token, readBarrel, nameTag, worldRead);
            var retained = mcp.call("scratch", readBarrel);
            require("frozen".equals(Values.required(retained, "state")), retained);
            var resumed = admin(context, "resume", lease, null);
            require(!resumed.has("error"), resumed);
            mcp.call("scratch", name.replace("Cargo", "Draft Name"));
            world.getServer().runOnServer(server -> {
                var container = (Container) server.overworld().getBlockEntity(barrel);
                container.setItem(0, new ItemStack(Items.DIAMOND, 2));
            });
            var conflict = mcp.raw("scratch", exportBarrel);
            require(conflict.has("isError") && conflict.toString().contains("8, 192, 1")
                    && conflict.toString().contains("contents changed") && !conflict.toString().contains("diamond"),
                    conflict);
            mcp.call("scratch", importBarrel + ",\"source\":\"world\",\"refresh\":true}");
            var draft = mcp.call("scratch", readBarrel);
            require(draft.get("snbt").getAsString().contains("Draft Name")
                    && !draft.get("snbt").getAsString().contains("diamond"), draft);
            var guarded = mcp.raw("scratch", exportBarrel);
            require(guarded.has("isError") && guarded.toString().contains("not copied or changed"), guarded);
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var container = (Container) level.getBlockEntity(barrel);
                var item = container.getItem(0);
                require(item.is(Items.DIAMOND) && item.getCount() == 2, "Refresh consumed the new inventory");
                require(level.getBlockState(source).is(Blocks.GLASS), "Refresh discarded the edited source block");
                require(level.getBlockState(destination.east()).isAir(), "Exact export did not clear dirt");
            });
            damagedDraft(mcp, token);
            mcp.call("scratch", token + "\"op\":\"release\"}");
            replaceDrainedContainer(mcp, barrel);
        } finally {
            var current = admin(context, "get", null, null);
            var restore = current.getAsJsonObject("limits").deepCopy();
            restore.addProperty("revision", current.get("revision").getAsInt());
            restore.addProperty("nbtEdit", settings.getAsJsonObject("limits").get("nbtEdit").getAsBoolean());
            require(admin(context, "save", null, restore).has("limits"), "Could not restore NBT settings");
            context.runOnClient(c -> AtelierClient.session().design().discard());
        }
        DesignTest.release(context, mcp);
    }

    private static void replaceDrainedContainer(StdioClient mcp, BlockPos source) {
        var allocated = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}");
        require("ready".equals(Values.required(allocated, "state")), allocated);
        String token = "{\"lease\":\"" + Values.required(allocated, "lease") + "\",";
        String restore = token + """
                "op":"import","source":"world","from":%s,"target":[1,1,1],"contents":true}
                """.formatted(Values.point(source));
        String barrel = token + "\"op\":\"read\",\"at\":[1,1,1]}";
        String hopper = token + "\"op\":\"read\",\"at\":[1,0,1]}";
        String design = token + "\"op\":\"read\",\"at\":[1,1,1],\"source\":\"design\"}";
        String belowWater = token + "\"op\":\"read\",\"from\":[6,1,6],\"to\":[6,1,6]}";
        try {
            mcp.call("scratch", restore);
            var original = mcp.call("scratch", design);
            diamonds(original, 2);
            mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":1}");
            var sameImport = mcp.call("scratch", restore);
            require(sameImport.get("resultReady").getAsBoolean(), sameImport);

            mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"hopper[facing=down]","from":[1,0,1]}]}
                    """);
            var drained = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":25}");
            require(drained.get("resultReady").getAsBoolean(), drained);
            diamonds(mcp.call("scratch", barrel), 0);
            diamonds(mcp.call("scratch", hopper), 2);
            require(original.get("snbt").equals(mcp.call("scratch", design).get("snbt")), original);

            mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"water","from":[6,2,6]}]}
                    """);
            var before = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":1}");
            require(before.get("resultReady").getAsBoolean()
                    && mcp.call("scratch", belowWater).getAsJsonArray("blocks").isEmpty(), before);

            var repeated = mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"barrel","from":[1,1,1]},
                    {"block":"hopper[facing=down]","from":[1,0,1]},{"block":"water","from":[6,2,6]}]}
                    """);
            require(repeated.get("resultReady").getAsBoolean()
                    && repeated.get("elapsed").equals(before.get("elapsed")), repeated);
            diamonds(mcp.call("scratch", barrel), 0);
            diamonds(mcp.call("scratch", hopper), 2);
            var advanced = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":5}");
            require(advanced.get("resultReady").getAsBoolean(), advanced);
            var flowed = mcp.call("scratch", belowWater);
            require(flowed.get("blocks").toString().contains("minecraft:water"), flowed);

            var restored = mcp.call("scratch", restore);
            require(!restored.get("resultReady").getAsBoolean()
                    && "mixed".equals(Values.required(restored, "resultState")), restored);
            diamonds(mcp.call("scratch", barrel), 2);
            diamonds(mcp.call("scratch", hopper), 2);
            require(original.get("snbt").equals(mcp.call("scratch", design).get("snbt")), original);
            var transferred = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":25}");
            require(transferred.get("resultReady").getAsBoolean(), transferred);
            diamonds(mcp.call("scratch", barrel), 0);
            diamonds(mcp.call("scratch", hopper), 4);
        } finally {
            mcp.call("scratch", token + "\"op\":\"release\"}");
        }
    }

    private static void diamonds(JsonObject report, int count) {
        try {
            var items = TagParser.parseCompoundFully(Values.required(report, "snbt")).getListOrEmpty("Items");
            if (count == 0) {
                require(items.isEmpty(), report);
                return;
            }

            var stack = items.getCompoundOrEmpty(0);
            require(items.size() == 1 && "minecraft:diamond".equals(stack.getStringOr("id", ""))
                    && stack.getIntOr("count", 0) == count, report);
        } catch (CommandSyntaxException invalid) {
            throw new AssertionError("Invalid container data: " + report, invalid);
        }
    }

    private static void damagedDraft(StdioClient mcp, String healthy) {
        var baseline = mcp.call("scratch", healthy + "\"op\":\"run\",\"ticks\":1}");
        require(baseline.get("resultReady").getAsBoolean() && baseline.get("elapsed").getAsInt() == 1, baseline);
        String lease = Values.required(mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}"), "lease");
        String damaged = "{\"lease\":\"" + lease + "\",";
        try {
            mcp.call("scratch", damaged + """
                    "op":"write","parts":[{"from":[0,0,0],"block":"barrel",
                    "nbt":{"set":[{"path":["CustomName"],"value":"42"}]}}]}
                    """);
            var stopped = mcp.call("scratch", damaged + "\"op\":\"run\",\"ticks\":1}");
            var diagnostics = stopped.getAsJsonObject("diagnostics");
            require("invalid_block_data".equals(Values.required(diagnostics, "reason"))
                    && stopped.has("halted") && !stopped.get("resultReady").getAsBoolean(), stopped);
            var design = mcp.call("scratch", damaged + "\"op\":\"read\",\"source\":\"design\"}");
            require(design.getAsJsonArray("blocks").toString().contains("minecraft:barrel"), design);
            var preserved = mcp.call("scratch", healthy + "\"op\":\"read\",\"source\":\"result\"}");
            require(preserved.get("resultReady").getAsBoolean() && preserved.get("elapsed").getAsInt() == 1, preserved);
            var neighbor = mcp.call("scratch", healthy + "\"op\":\"run\",\"ticks\":1}");
            require(neighbor.get("resultReady").getAsBoolean() && neighbor.get("elapsed").getAsInt() == 2, neighbor);
        } finally {
            mcp.call("scratch", damaged + "\"op\":\"release\"}");
        }
    }

    private static JsonObject frameCall(ClientGameTestContext context, String request) {
        return await(context, trial(context, "frame-continuity", request));
    }

    private static JsonObject frameDraft(ClientGameTestContext context, TestServerContext server, AtomicLong nanos) {
        server.runOnServer(game -> ScratchLeaseTest.frameTime(nanos::get));
        try {
            var result = frameCall(context, "{\"op\":\"allocate\",\"chunks\":[1,1]}");
            require("ready".equals(Values.required(result, "state")), result);
            return result;
        } finally {
            server.runOnServer(game -> ScratchLeaseTest.frameTime(null));
        }
    }

    private static void frameContinuity(ClientGameTestContext context, TestServerContext server) {
        var controlNanos = new AtomicLong();
        String control = Values.required(frameDraft(context, server, controlNanos), "lease");
        String live = "{\"lease\":\"" + control + "\",";
        String once = "\"op\":\"run\",\"ticks\":1}";
        try {
            var before = frameCall(context, live + once);
            require(before.get("resultReady").getAsBoolean() && before.get("elapsed").getAsInt() == 1, before);
            var lift = frameDraft(context, server, new AtomicLong());
            String plot = "{\"lease\":" + lift.get("lease") + ",";
            int floor = Values.point(lift, "to").getY() - 4;
            int feetY = floor + 3;
            try {
                var write = frameCall(context, plot + """
                        "op":"write","parts":[
                        {"from":[0,%1$d,0],"to":[3,%1$d,2],"block":"stone"},
                        {"from":[1,%2$d,1],"block":"sticky_piston[facing=up]"},
                        {"from":[1,%3$d,1],"block":"stone"},
                        {"from":[2,%2$d,1],"block":"lever[face=floor]"}]}
                        """.formatted(floor, floor + 1, floor + 2));
                require(!write.has("error"), write);
                String rider = "\"op\":\"run\",\"ticks\":1,\"players\":[{\"at\":[1,%d,1]}]".formatted(feetY);
                var resting = frameCall(context, plot + rider + "}");
                require(resting.get("resultReady").getAsBoolean() && resting.get("elapsed").getAsInt() == 1
                        && resting.getAsJsonObject("diagnostics").get("lastValidFrame").getAsInt() == 0
                        && resting.getAsJsonArray("players").get(0).getAsJsonObject().get("maxY")
                                .getAsDouble() == feetY,
                        resting);
                var escaped = frameCall(context, plot + rider + ",\"press\":[2,%d,1]}".formatted(floor + 1));
                var diagnostics = escaped.getAsJsonObject("diagnostics");
                var player = escaped.getAsJsonArray("players").get(0).getAsJsonObject();
                var feet = player.getAsJsonArray("feet");
                require(!escaped.has("error") && !escaped.get("resultReady").getAsBoolean()
                        && Values.required(escaped, "halted").contains("Player crossed scratch boundary")
                        && "invalid_input".equals(Values.required(diagnostics, "reason"))
                        && "player probes after pistons".equals(Values.required(diagnostics, "operation"))
                        && diagnostics.get("lastValidFrame").isJsonNull()
                        && escaped.get("ticks").getAsInt() == 0 && escaped.get("elapsed").getAsInt() == 2
                        && escaped.get("overloads").getAsInt() == 0
                        && player.get("maxY").getAsDouble() > feetY + 0.2
                        && feet.get(0).getAsDouble() == 1.5 && feet.get(1).getAsDouble() > feetY + 0.2
                        && feet.get(2).getAsDouble() == 1.5, escaped);
                var kept = frameCall(context, waitRequest(control));
                require(kept.get("resultReady").getAsBoolean() && kept.get("elapsed").getAsInt() == 1, kept);
                var continued = frameCall(context, live + once);
                require(continued.get("resultReady").getAsBoolean() && continued.get("elapsed").getAsInt() == 2,
                        continued);
            } finally {
                frameCall(context, plot + "\"op\":\"release\"}");
            }

            controlNanos.set(5_000_000L);
            var first = frameCall(context, live + "\"op\":\"run\",\"ticks\":2}");
            var slow = first.getAsJsonObject("diagnostics");
            require(first.get("resultReady").getAsBoolean() && first.get("ticks").getAsInt() == 2
                    && first.get("elapsed").getAsInt() == 4 && first.get("overloads").getAsInt() == 0
                    && "thread_cpu".equals(Values.required(slow, "timingSource"))
                    && slow.get("workNanos").getAsLong() == 5_000_000L && slow.get("slowFrames").getAsInt() == 2,
                    first);
            var last = frameCall(context, live + once);
            var over = last.getAsJsonObject("diagnostics");
            require(!last.has("error") && last.has("halted") && "frozen".equals(Values.required(last, "state"))
                    && "cpu_budget".equals(Values.required(over, "reason"))
                    && "thread_cpu".equals(Values.required(over, "timingSource"))
                    && over.get("workNanos").getAsLong() == 5_000_000L && over.get("slowFrames").getAsInt() == 3
                    && over.get("lastValidFrame").isJsonNull() && last.get("ticks").getAsInt() == 0
                    && last.get("elapsed").getAsInt() == 5 && last.get("overloads").getAsInt() == 1,
                    last);
        } finally {
            frameCall(context, live + "\"op\":\"release\"}");
        }
    }

    private enum Delivery {
        TIMEOUT,
        DELIVERED,
        UNCONFIRMED
    }

    @SuppressWarnings("unchecked")
    private static void checkAllocation(ClientGameTestContext context, TestServerContext server, StdioClient mcp,
            Delivery delivery) {
        var allocations = new AtomicInteger();
        var lookups = new AtomicInteger();
        var lost = new AtomicReference<JsonObject>();
        var untapServer = server.computeOnServer(game -> {
            var connection = game.getPlayerList().getPlayers().getFirst().connection;
            var type = AtelierPackets.REQUEST_TYPE;
            var original = (ServerPlayNetworking.PlayPayloadHandler<AtelierPackets.Request>) ServerPlayNetworking
                    .unregisterReceiver(connection, type.id());
            require(original != null, "Missing request receiver");
            ServerPlayNetworking.registerReceiver(connection, type, (packet, handler) -> {
                if ("receipt_lookup".equals(packet.tool())) {
                    lookups.incrementAndGet();
                } else if ("atelier_scratch".equals(packet.tool())) {
                    var args = JsonParser.parseString(packet.arguments()).getAsJsonObject();
                    if ("allocate".equals(Values.text(args, "op", ""))) {
                        allocations.incrementAndGet();
                        require(args.has("request"), "Allocation was sent without a recovery ID");
                    }
                }
                original.receive(packet, handler);
            });
            return (Runnable) () -> {
                ServerPlayNetworking.unregisterReceiver(connection, type.id());
                ServerPlayNetworking.registerReceiver(connection, type, original);
            };
        });
        Runnable untapClient = null;
        try {
            untapClient = context.computeOnClient(c -> {
                var anchors = AtelierClient.session().anchors();
                require(anchors.add(new BlockPos(1, 174, 1)), "Could not set up a private selection");
                var mask = anchors.find(anchors.lastId());
                var type = AtelierPackets.REPLY_TYPE;
                var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                        .unregisterReceiver(type.id());
                require(original != null, "Missing reply receiver");
                ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                    if (lost.get() == null && !AtelierPackets.WORKING.equals(packet.json())) {
                        var data = JsonParser.parseString(packet.json()).getAsJsonObject();
                        if (data.has("request") && data.has("lease")) {
                            lost.set(data);
                            anchors.permission(mask, Anchors.Permission.DENY);
                            require(anchors.permission(mask) == Anchors.Permission.DENY, "Privacy did not change");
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
                return (Runnable) () -> {
                    ClientPlayNetworking.unregisterReceiver(type.id());
                    ClientPlayNetworking.registerReceiver(type, original);
                    anchors.remove(anchors.managed().indexOf(mask));
                };
            });
            var rejected = mcp.raw("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}");
            var error = StdioClient.read(rejected, 0);
            var receipt = lost.get();
            require(receipt != null && Values.flag(rejected, "isError", false)
                    && rejected.getAsJsonArray("content").size() == 1
                    && error.keySet().equals(Set.of("ok", "error", "request", "check"))
                    && !Values.flag(error, "ok", true) && Values.required(error, "error").contains("Selection access")
                    && receipt.get("request").equals(error.get("request")), rejected);
            var check = error.getAsJsonObject("check");
            require(check.keySet().equals(Set.of("op", "request")) && "read".equals(Values.required(check, "op"))
                    && check.get("request").equals(error.get("request")), check);
            var recovered = mcp.call("scratch", check.toString());
            require(receipt.get("lease").equals(recovered.get("lease")) && Values.flag(recovered, "statusOnly", false),
                    recovered);
            mcp.call("scratch", "{\"op\":\"release\",\"lease\":" + recovered.get("lease") + "}");
            require(allocations.get() == 1 && lookups.get() == 0, "Allocation was retried or used a transport lookup");
        } finally {
            if (untapClient != null) {
                var restore = untapClient;
                context.runOnClient(c -> restore.run());
                context.waitFor(c -> AtelierClient.session().link().idle(), 100);
            }
            server.runOnServer(game -> untapServer.run());
        }
    }

    @SuppressWarnings("unchecked")
    private static JsonObject recoverExport(ClientGameTestContext context, StdioClient mcp, String args) {
        var receipt = new AtomicReference<JsonObject>();
        var verified = new AtomicReference<JsonObject>();
        var restore = context.computeOnClient(c -> {
            var type = AtelierPackets.REPLY_TYPE;
            var original = (ClientPlayNetworking.PlayPayloadHandler<AtelierPackets.Reply>) ClientPlayNetworking
                    .unregisterReceiver(type.id());
            require(original != null, "Missing export reply receiver");
            ClientPlayNetworking.registerReceiver(type, (packet, handler) -> {
                if (!AtelierPackets.WORKING.equals(packet.json())) {
                    var reply = JsonParser.parseString(packet.json()).getAsJsonObject();
                    if (reply.has("action") && "preview".equals(Values.text(reply, "phase", ""))) {
                        if (receipt.compareAndSet(null, reply)) {
                            expireReplies(AtelierClient.session().link());
                            return;
                        }
                        if (Values.flag(reply, "receiptFound", false)) {
                            verified.set(reply);
                        }
                    }
                }
                original.receive(packet, handler);
            });
            return (Runnable) () -> {
                ClientPlayNetworking.unregisterReceiver(type.id());
                ClientPlayNetworking.registerReceiver(type, original);
            };
        });
        try {
            var export = mcp.call("scratch", args);
            require(receipt.get() != null && verified.get() != null
                    && receipt.get().get("action").equals(verified.get().get("action"))
                    && receipt.get().get("design").equals(verified.get().get("design")),
                    "The missing export did not recover the original action and design: " + export);
            return export;
        } finally {
            context.runOnClient(c -> restore.run());
        }
    }

    private static void expireTrialReplies() {
        try {
            var trials = AtelierClient.class.getDeclaredField("TRIALS");
            trials.setAccessible(true);
            expireReplies((ServerLink) trials.get(null));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not access the scratch transport", failure);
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

    private static void stoppedAllocation(ClientGameTestContext context) {
        var scope = UUID.randomUUID().toString();
        var request = "{\"op\":\"allocate\",\"preset\":\"small\",\"request\":\"" + UUID.randomUUID() + "\"}";
        var allocated = await(context, trial(context, scope, request));
        require("ready".equals(Values.required(allocated, "state")), allocated);
        var released = await(context, trial(context, scope,
                "{\"op\":\"release\",\"lease\":\"" + Values.required(allocated, "lease") + "\"}"));
        require(!released.has("error"), released);

        var stop = new JsonObject();
        stop.addProperty("op", "stop");
        stop.addProperty("stopSource", "player");
        stop.addProperty("conversation", scope);
        var stopped = await(context, context.computeOnClient(
                client -> AtelierClient.session().link().call("atelier_action", stop)));
        require(!stopped.has("error") && "conversation".equals(Values.required(stopped, "scope")), stopped);
        var duplicate = await(context, trial(context, scope, request));
        require(duplicate.has("error") && Values.required(duplicate, "error").contains("Invalid lease"), duplicate);
    }

    static void advanceScratchClock(ClientGameTestContext context, TestServerContext server, long ticks) {
        // Only use this with an isolated game-test world; let the actual server process expiry.
        server.runOnServer(game -> game.getWorldData().overworldData()
                .setGameTime(game.overworld().getGameTime() + ticks));
        context.waitTick();
    }

    private static void leaseOptions(ClientGameTestContext context, JsonObject settings) {
        var next = settings.deepCopy();
        next.add("revision", admin(context, "get", null, null).get("revision"));
        var saved = admin(context, "save", null, next);
        require(settings.equals(saved.get("limits")), saved);
    }

    private static void expiryAndRenewal(ClientGameTestContext context, TestServerContext server, StdioClient mcp) {
        var original = admin(context, "get", null, null).getAsJsonObject("limits");
        var shortLease = original.deepCopy();
        shortLease.addProperty("perPlayer", 2);
        shortLease.addProperty("lifetimeMinutes", 1);
        shortLease.addProperty("queueMinutes", 2);
        leaseOptions(context, shortLease);

        var cleanup = new ArrayList<String>();
        try {
            String scope = HistoryProbe.scope(context);
            String allocate = "{\"op\":\"allocate\",\"chunks\":[1,1]}";
            String model = Values.required(mcp.call("scratch", allocate), "lease");
            cleanup.add(model);
            String manual = Values.required(mcp.call("scratch", allocate), "lease");
            cleanup.add(manual);
            String queued = Values.required(mcp.call("scratch", allocate), "lease");
            cleanup.add(queued);
            var waiting = mcp.call("scratch", waitRequest(queued));
            require("waiting_space".equals(Values.required(waiting, "state"))
                    && waiting.get("queued").getAsBoolean() && !waiting.get("expired").getAsBoolean(), waiting);
            checkModelLeaseFields(waiting);
            for (var lease : List.of(model, manual)) {
                var wrote = mcp.call("scratch", """
                        {"op":"write","lease":"%s","parts":[{"from":[0,0,0],"block":"gold_block"}]}
                        """.formatted(lease));
                checkModelLeaseFields(wrote);
                if (lease.equals(model)) {
                    var reset = mcp.call("scratch", "{\"op\":\"reset\",\"lease\":\"" + lease + "\"}");
                    require(reset.get("resetUsed").getAsBoolean(), reset);
                }
                var ran = mcp.call("scratch", "{\"op\":\"run\",\"ticks\":2,\"lease\":\"" + lease + "\"}");
                require(ran.get("resultReady").getAsBoolean() && ran.get("elapsed").getAsInt() == 2, ran);
            }
            mcp.call("scratch", "{\"op\":\"freeze\",\"lease\":\"" + model + "\"}");
            require(admin(context, "freeze", manual, null).has("entries"), "Could not freeze the manual fixture");
            advanceScratchClock(context, server, 1200);
            var modelExpired = mcp.call("scratch", waitRequest(model));
            var manualExpired = mcp.call("scratch", waitRequest(manual));
            checkRetainedTrial(modelExpired, true, true, "expired");
            checkRetainedTrial(manualExpired, true, false, "player");
            var queuedAtLeaseExpiry = mcp.call("scratch", waitRequest(queued));
            require("waiting_space".equals(Values.required(queuedAtLeaseExpiry, "state"))
                    && !queuedAtLeaseExpiry.get("expired").getAsBoolean(), queuedAtLeaseExpiry);

            advanceScratchClock(context, server, 1200);
            var expiredQueue = mcp.call("scratch", waitRequest(queued));
            require("frozen".equals(Values.required(expiredQueue, "state"))
                    && expiredQueue.get("expired").getAsBoolean()
                    && expiredQueue.get("queued").getAsBoolean() && !expiredQueue.has("blocks"), expiredQueue);
            checkModelLeaseFields(expiredQueue);
            var modelRow = remoteScratch(context, null, model);
            var manualRow = remoteScratch(context, null, manual);
            require(modelRow.get("remaining").getAsInt() == 0 && manualRow.get("remaining").getAsInt() == 0, manualRow);
            String renew = "{\"op\":\"renew\",\"lease\":\"" + model + "\"}";
            var refusedPacket = await(context, trial(context, scope, renew));
            require(refusedPacket.has("error"), "Direct model packet bypassed the player question");
            require(mcp.rejectedOperation("scratch", renew.replace("renew", "renewApprove")).has("isError"),
                    "Management approval was callable by the model");
            var args = new JsonObject();
            args.addProperty("conversation", scope);
            var review = admin(context, "renewReview", model, args);
            args.add("renewVersion", review.get("renewVersion"));
            var forged = args.deepCopy();
            forged.addProperty("op", "renew");
            forged.addProperty("lease", model);
            require(mcp.rejectedArguments("scratch", forged).has("isError"), "The model sent management arguments");
            var outdatedLimits = shortLease.deepCopy();
            outdatedLimits.addProperty("queueMinutes", 3);
            leaseOptions(context, outdatedLimits);
            require(admin(context, "renewApprove", model, args).has("error"), "A changed limits version was approved");
            require(mcp.raw("scratch", "{\"op\":\"resume\",\"lease\":\"" + model + "\"}").has("isError"),
                    "Model resume renewed an expired lease");
            require(mcp.raw("scratch", "{\"op\":\"stop\",\"lease\":\"" + model + "\"}").has("isError"),
                    "Stop discarded an expired trial");
            context.runOnClient(c -> {
                var session = AtelierClient.session();
                c.setScreen(new AtelierScreen(session, session.anchors()));
            });

            int number = modelRow.get("number").getAsInt();
            var decline = mcp.withDecision("scratch", renew,
                    c -> ManagementChecks.answerScratchRenewal(c, number, true, false));
            require(decline.has("isError"), decline);
            checkRetainedTrial(mcp.call("scratch", waitRequest(model)), true, true, "expired");

            args.remove("renewVersion");
            var fresh = admin(context, "renewReview", model, args);
            args.add("renewVersion", fresh.get("renewVersion"));
            var renewed = mcp.withDecision("scratch", renew,
                    c -> ManagementChecks.answerScratchRenewal(c, number, true, true));
            require(!renewed.has("isError") && StdioClient.read(renewed, 0).equals(
                    JsonParser.parseString("{\"renewed\":true}")), renewed);
            require(admin(context, "renewApprove", model, args).has("error"), "Used renewal approval replayed");
            checkRetainedTrial(mcp.call("scratch", waitRequest(model)), false, true, "model");
            mcp.call("scratch", "{\"op\":\"resume\",\"lease\":\"" + model + "\"}");
            var resumed = mcp.call("scratch", waitRequest(model));
            require("ready".equals(Values.required(resumed, "state")) && resumed.get("resultReady").getAsBoolean()
                    && resumed.get("elapsed").equals(modelExpired.get("elapsed"))
                    && resumed.get("blocks").equals(modelExpired.get("blocks")), resumed);

            ManagementChecks.renewDraft(context, draftName(manualRow),
                    () -> require(remoteScratch(context, null, manual).get("expired").getAsBoolean(),
                            "Shift renewed the draft"));
            checkRetainedTrial(mcp.call("scratch", waitRequest(manual)), false, false, "player");
            require(mcp.raw("scratch", "{\"op\":\"resume\",\"lease\":\"" + manual + "\"}").has("isError"),
                    "Renewal cleared a player's freeze");
            require(!admin(context, "resume", manual, null).has("error"), "Player could not restore renewed trial");
            var restored = mcp.call("scratch", waitRequest(manual));
            require("ready".equals(Values.required(restored, "state")) && restored.get("resultReady").getAsBoolean()
                    && restored.get("blocks").equals(manualExpired.get("blocks")), restored);

            int queuedNumber = remoteScratch(context, null, queued).get("number").getAsInt();
            context.runOnClient(c -> {
                var session = AtelierClient.session();
                c.setScreen(new AtelierScreen(session, session.anchors()));
            });
            var renewedQueue = mcp.withDecision("scratch", "{\"op\":\"renew\",\"lease\":\"" + queued + "\"}",
                    c -> ManagementChecks.answerScratchRenewal(c, queuedNumber, false, true));
            require(!renewedQueue.has("isError") && StdioClient.read(renewedQueue, 0).get("renewed").getAsBoolean(),
                    renewedQueue);
            var stillQueued = mcp.call("scratch", waitRequest(queued));
            require("waiting_space".equals(Values.required(stillQueued, "state"))
                    && !stillQueued.get("expired").getAsBoolean() && stillQueued.get("queued").getAsBoolean(),
                    stillQueued);
            mcp.call("scratch", "{\"op\":\"release\",\"lease\":\"" + model + "\"}");
            cleanup.remove(model);
            var promoted = mcp.call("scratch", waitRequest(queued));
            require("ready".equals(Values.required(promoted, "state"))
                    && queued.equals(Values.required(promoted, "lease"))
                    && !promoted.get("queued").getAsBoolean() && !promoted.get("expired").getAsBoolean(), promoted);
        } finally {
            context.runOnClient(c -> c.setScreen(null));
            for (var lease : cleanup) {
                admin(context, "destroy", lease, null);
            }
            leaseOptions(context, original);
        }
    }

    private static void checkRetainedTrial(JsonObject result, boolean expired, boolean reset, String reason) {
        checkModelLeaseFields(result);
        require("frozen".equals(Values.required(result, "state"))
                && reason.equals(Values.required(result, "freezeReason"))
                && result.get("expired").getAsBoolean() == expired && result.get("resetUsed").getAsBoolean() == reset
                && result.get("overloads").getAsInt() == 0 && result.get("elapsed").getAsInt() == 2
                && result.get("resultReady").getAsBoolean()
                && result.get("blocks").toString().contains("minecraft:gold_block"), result);
    }

    private record LinkedConversation(AtelierSession session, String scope, String title) {
    }

    private static LinkedConversation draftConversation(ClientGameTestContext context, String title) {
        var book = AtelierClient.session().conversations();
        var previous = context.computeOnClient(c -> {
            var active = book.active();
            if (!active.anchors().hasSelection()) {
                active.anchors().add(new BlockPos(6, 174, 2));
            }
            require(book.canCreate(), "The test requires an available new conversation");
            book.create();
            return active;
        });
        context.waitFor(c -> book.active() != previous && book.active().canAttach() && !book.opening(), 160);
        var session = context.computeOnClient(c -> book.active());
        try (var peer = new StdioClient(context, session.descriptor())) {
            peer.call("context", "{}");
            context.waitFor(c -> book.active() == session && session.ready() && !book.opening(), 160);
            return context.computeOnClient(c -> {
                session.title(title);
                var scope = book.removalScope(session);
                require(scope != null, "The new, idle conversation must be removable");
                return new LinkedConversation(session, scope, title);
            });
        }
    }

    private static JsonObject linkedRequest(String scope) {
        var args = new JsonObject();
        args.addProperty("conversation", scope);
        return args;
    }

    private static JsonArray linkedDrafts(ClientGameTestContext context, String scope) {
        var result = admin(context, "conversationDrafts", null, linkedRequest(scope));
        require(result.has("drafts"), result);
        var drafts = result.getAsJsonArray("drafts");
        for (var draft : drafts) {
            require(draft.getAsJsonObject().keySet().equals(Set.of("lease", "number", "destroyVersion")), draft);
        }
        return drafts;
    }

    private static String linkedAllocation(ClientGameTestContext context, String scope, String state) {
        var result = await(context, trial(context, scope, "{\"op\":\"allocate\",\"chunks\":[1,1]}"));
        require(state.equals(Values.required(result, "state")), result);
        return Values.required(result, "lease");
    }

    private static void linkedConversationDeletion(ClientGameTestContext context) {
        var original = admin(context, "get", null, null).getAsJsonObject("limits");
        var limited = original.deepCopy();
        limited.addProperty("perPlayer", 2);
        leaseOptions(context, limited);
        var book = AtelierClient.session().conversations();
        var cleanup = new ArrayList<String>();
        try {
            var keep = draftConversation(context, "Keeper draft test");
            String retained = linkedAllocation(context, keep.scope(), "ready");
            cleanup.add(retained);
            var beforeKeep = linkedDrafts(context, keep.scope());
            require(beforeKeep.size() == 1
                    && retained.equals(Values.required(beforeKeep.get(0).getAsJsonObject(), "lease")), beforeKeep);
            Runnable stillUntouched = () -> {
                require(context.computeOnClient(c -> book.all().contains(keep.session())),
                        "The conversation vanished before the player's choice");
                require(beforeKeep.equals(linkedDrafts(context, keep.scope())),
                        "The linked draft changed before consent");
            };
            ManagementChecks.deleteLinkedConversation(context, keep.title(), true, "gui.cancel", stillUntouched);
            stillUntouched.run();
            ManagementChecks.deleteLinkedConversation(context, keep.title(), false, "atelier.conversation.drafts_keep",
                    stillUntouched);
            context.waitFor(c -> !book.all().contains(keep.session()), 120);
            require(beforeKeep.equals(linkedDrafts(context, keep.scope())), "Keeping drafts released a linked draft");

            String outsider = linkedAllocation(context, "linked-outsider", "ready");
            cleanup.add(outsider);
            require(admin(context, "destroy", retained, null).has("entries")
                    && linkedDrafts(context, keep.scope()).isEmpty(), "Could not remove the kept fixture");
            cleanup.remove(retained);
            var release = draftConversation(context, "Release drafts test");
            String built = linkedAllocation(context, release.scope(), "ready");
            cleanup.add(built);
            String queued = linkedAllocation(context, release.scope(), "waiting_space");
            cleanup.add(queued);
            var whole = linkedDrafts(context, release.scope());
            require(whole.size() == 2 && built.equals(Values.required(whole.get(0).getAsJsonObject(), "lease"))
                    && queued.equals(Values.required(whole.get(1).getAsJsonObject(), "lease")), whole);
            var invalid = linkedRequest(release.scope());
            var partial = new JsonArray();
            partial.add(whole.get(0));
            invalid.add("drafts", partial);
            require(admin(context, "releaseDrafts", null, invalid).has("error"), "A partial group was released");
            var stale = whole.deepCopy();
            stale.get(1).getAsJsonObject().addProperty("destroyVersion", "stale");
            invalid.add("drafts", stale);
            require(admin(context, "releaseDrafts", null, invalid).has("error"), "A stale group was released");

            ManagementChecks.deleteLinkedConversation(context, release.title(), true,
                    "atelier.conversation.drafts_release_all", () -> {
                        require(context.computeOnClient(c -> book.all().contains(release.session())),
                                "Shift bypassed confirmation and removed the conversation");
                        require(whole.equals(linkedDrafts(context, release.scope())),
                                "Shift or an invalid snapshot released the linked drafts");
                    });
            context.waitFor(c -> !book.all().contains(release.session()), 120);
            require(linkedDrafts(context, release.scope()).isEmpty(), "Confirmed group release kept linked drafts");
            require("ready".equals(Values.required(remoteScratch(context, null, outsider), "state")),
                    "Group release affected the independent draft");
            invalid.add("drafts", whole);
            require(admin(context, "releaseDrafts", null, invalid).has("error"), "The group release replay succeeded");
            cleanup.removeAll(List.of(built, queued));
        } finally {
            for (var lease : cleanup) {
                admin(context, "destroy", lease, null);
            }
            leaseOptions(context, original);
        }
    }

    private static void leaseLifecycle(ClientGameTestContext context, TestSingleplayerContext world) {
        var server = world.getServer();
        var lifecycle = server.computeOnServer(s -> new ScratchLeaseTest.Lifecycle(s.getPlayerList().getPlayers()
                .getFirst()));
        try {
            for (int poll = 0; poll < 300; poll++) {
                if (server.computeOnServer(s -> lifecycle.tick())) {
                    return;
                }
                context.waitTicks(4);
            }
            throw new AssertionError("Scratch lifecycle did not finish");
        } finally {
            server.runOnServer(s -> lifecycle.close());
        }
    }

    static void diskReview(ClientGameTestContext context, TestDedicatedServerContext server, StdioClient peer) {
        var operator = context.computeOnClient(c -> c.player.getUUID());
        String name = "AtelierPeer";
        var other = server.computeOnServer(game -> game.getPlayerList().getPlayerByName(name).getUUID());
        require(!operator.equals(other), "Disk review must target a different connected player");
        var target = new JsonObject();
        target.addProperty("owner", other.toString());
        var settings = admin(context, "get", null, null);
        var effective = settings.getAsJsonObject("limits");
        int revision = settings.get("revision").getAsInt();
        int perPlayer = effective.get("perPlayer").getAsInt();
        require(perPlayer > 0, settings);

        var revoke = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT.register((source,
                node) -> node.equals("atelier.scratch.configure") && source instanceof CommandSourceStack stack
                        && stack.getEntity() instanceof ServerPlayer player
                        && operator.equals(player.getUUID()) ? revoke.get() : TriState.DEFAULT);

        ConnectionScreenTest.openScratchAdvanced(context, false);
        context.runOnClient(c -> ConnectionScreenTest.applyScratchSettings(c, false));
        require(admin(context, "get", null, null).get("revision").getAsInt() == revision,
                "Empty admin Apply advanced the settings revision");
        context.runOnClient(c -> c.setScreen(null));

        var allocation = peer.call("scratch", "{\"op\":\"allocate\",\"preset\":\"small\"}");
        String id = Values.required(allocation, "lease");
        String token = "{\"lease\":\"" + id + "\",";
        try {
            require("ready".equals(Values.required(allocation, "state")), allocation);
            peer.call("scratch", token + """
                    "op":"write","parts":[{"from":[0,0,0],"block":"gold_block"}]}
                    """);
            var fault = server.computeOnServer(game -> new ScratchLeaseTest.DiskMeasurementFailure(game, other));
            try {
                boolean exhausted = false;
                for (int waited = 0; waited < 480 && !exhausted; waited += 5) {
                    context.waitTicks(5);
                    exhausted = server.computeOnServer(game -> fault.exhausted());
                }
                require(exhausted, "The other player's real disk measurement did not exhaust its retries");
                var own = admin(context, "get", null, null);
                require(!own.has("reason") && Values.flag(own, "diskReviewRequired", false), own);
                var paused = remoteScratch(context, target, id);
                require("storage_unavailable".equals(Values.required(paused, "reason"))
                        && "settings".equals(Values.required(paused, "recovery"))
                        && Values.flag(paused, "statusOnly", false), paused);

                var review = effective.deepCopy();
                review.addProperty("revision", revision + 1);
                review.addProperty("retryDiskMeasurement", true);
                require(admin(context, "save", null, review).has("error"), "Stale review was accepted");
                review.addProperty("revision", revision);
                review.addProperty("perPlayer", "invalid");
                require(admin(context, "save", null, review).has("error"), "Invalid review was accepted");
                review.addProperty("perPlayer", perPlayer == 20 ? 19 : perPlayer + 1);
                require(admin(context, "save", null, review).has("error"), "Review changed effective limits");

                ConnectionScreenTest.inspectPausedScratch(context, name, paused.get("number").getAsInt());
                ConnectionScreenTest.openScratchAdvanced(context, true);
                context.runOnClient(c -> {
                    ConnectionScreenTest.press(c, "atelier.tab.chat");
                    ConnectionScreenTest.applyScratchSettings(c, false);
                });

                ConnectionScreenTest.openScratchAdvanced(context, true);
                context.runOnClient(c -> {
                    revoke.set(TriState.FALSE);
                    ConnectionScreenTest.applyScratchSettings(c, true);
                });
                context.waitFor(c -> ConnectionScreenTest.settingsStatus(c, "atelier.settings.revoked"), 160);
                revoke.set(TriState.DEFAULT);
                var denied = admin(context, "get", null, null);
                require(denied.get("revision").getAsInt() == revision && denied.get("limits").equals(effective)
                        && Values.flag(denied, "diskReviewRequired", false), denied);

                server.runOnServer(game -> fault.repair());
                var stillPaused = remoteScratch(context, target, id);
                require("settings".equals(Values.required(stillPaused, "recovery"))
                        && server.computeOnServer(game -> fault.exhausted()), stillPaused);
                ConnectionScreenTest.openScratchAdvanced(context, true);
                context.runOnClient(c -> {
                    ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
                    ConnectionScreenTest.press(c, Integer.toString(perPlayer == 20 ? 19 : perPlayer + 1));
                    ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
                    ConnectionScreenTest.press(c, Integer.toString(perPlayer));
                    ConnectionScreenTest.applyScratchSettings(c, true);
                });
                context.waitFor(c -> ConnectionScreenTest.settingsStatus(c, "atelier.applied"), 160);
                boolean measured = false;
                for (int waited = 0; waited < 100 && !measured; waited += 5) {
                    context.waitTicks(5);
                    measured = server.computeOnServer(game -> fault.measured());
                }
                require(measured, "Explicit recovery did not measure the repaired storage");
                var recovered = admin(context, "get", null, null);
                require(recovered.get("revision").getAsInt() == revision + 1
                        && recovered.get("limits").equals(effective)
                        && !Values.flag(recovered, "diskReviewRequired", false), recovered);
                var ready = remoteScratch(context, target, id);
                require(!ready.has("reason") && !Values.flag(ready, "statusOnly", true), ready);
                var design = peer.call("scratch", token + """
                        "op":"read","source":"design","from":[0,0,0],"to":[0,0,0]}
                        """);
                require(design.getAsJsonArray("blocks").toString().contains("minecraft:gold_block"), design);
            } finally {
                server.runOnServer(game -> fault.close());
            }
        } finally {
            revoke.set(TriState.DEFAULT);
            context.runOnClient(c -> c.setScreen(null));
            peer.call("scratch", token + "\"op\":\"release\"}");
        }
    }

    private static JsonObject remoteScratch(ClientGameTestContext context, JsonObject target, String id) {
        var response = admin(context, "list", null, target);
        return response.getAsJsonArray("entries").asList().stream().map(item -> item.getAsJsonObject())
                .filter(row -> id.equals(Values.required(row, "lease"))).findFirst().orElseThrow();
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
        ConnectionScreenTest.categorySettings(context);
        var session = AtelierClient.session();
        var path = context.computeOnClient(c -> {
            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });

        try (var mcp = new StdioClient(context, path); var layouts = new VisitLayouts(context)) {
            mcp.call("context", "{}");
            var allocationId = UUID.randomUUID().toString();
            String allocation = "{\"op\":\"allocate\",\"chunks\":[5,4],\"request\":\"" + allocationId + "\"}";
            String lookup = "{\"op\":\"read\",\"request\":\"" + allocationId + "\"}";
            var large = mcp.call("scratch", allocation);
            int height = world.getServer().computeOnServer(server -> server.overworld().getHeight());
            require("ready".equals(Values.required(large, "state"))
                    && BlockPos.ZERO.equals(Values.point(large, "from"))
                    && new BlockPos(79, height - 1, 63).equals(Values.point(large, "to")), large);
            for (var query : List.of(allocation, lookup)) {
                var status = mcp.call("scratch", query);
                require(status.get("lease").equals(large.get("lease")) && status.get("statusOnly").getAsBoolean()
                        && !status.has("blocks") && !status.has("updates"), status);
            }
            var mismatch = mcp.raw("scratch", allocation.replace("[5,4]", "[4,4]"));
            require(mismatch.has("isError") && mismatch.toString().contains("different size"), mismatch);
            mcp.call("scratch", "{\"op\":\"release\",\"lease\":\"" + Values.required(large, "lease") + "\"}");
            require(mcp.raw("scratch", lookup).has("isError") && mcp.raw("scratch", allocation).has("isError"),
                    "Retry revived a released lease");
            stoppedAllocation(context);
            require(mcp.raw("scratch", "{\"op\":\"allocate\",\"preset\":\"small\",\"ticks\":1}").has("isError"),
                    "The model may not request a lifetime");
            for (var delivery : Delivery.values()) {
                checkAllocation(context, world.getServer(), mcp, delivery);
            }
            System.out
                    .println("Atelier scratch: private allocation recovery on timeout, success and unconfirmed passed");
            var permission = new AtomicReference<>(
                    TriState.DEFAULT);
            var configure = new AtomicReference<>(TriState.FALSE);
            var visitor = new AtomicReference<>(TriState.DEFAULT);
            var contents = new AtomicReference<>(TriState.DEFAULT);
            var worldRead = new AtomicReference<>(TriState.DEFAULT);
            PermissionCheckEvent.EVENT
                    .register((source, node) -> switch (node) {
                        case "atelier.scratch.manage" -> permission.get();
                        case "atelier.scratch.configure" -> configure.get();
                        case "atelier.scratch.visit" -> visitor.get();
                        case "atelier.structure.contents" -> contents.get();
                        case "atelier.read" -> worldRead.get();
                        default -> TriState.DEFAULT;
                    });

            permission.set(TriState.TRUE);
            var restricted = admin(context, "get", null, null);
            require(!restricted.has("limits") && restricted.get("admin").getAsBoolean(), restricted);
            configure.set(TriState.TRUE);
            permission.set(TriState.FALSE);
            var configureOnly = admin(context, "get", null, null);
            require(configureOnly.has("limits") && !configureOnly.get("admin").getAsBoolean(), configureOnly);
            permission.set(TriState.DEFAULT);
            ManagementTest.run(context, mcp);
            var access = admin(context, "get", null, null);
            require(access.has("limits"), access);

            var limits = access.getAsJsonObject("limits");
            limits.addProperty("revision", access.get("revision").getAsInt());
            require(!limits.has("maxAreas") && limits.get("lifetimeMinutes").getAsInt() == 10
                    && limits.get("queueMinutes").getAsInt() == 10
                    && limits.get("requestsPer100Ticks").getAsInt() == 20, limits);
            checkModelLeaseFields(mcp.call("scratch", "{\"op\":\"limits\"}"));
            limits.addProperty("perPlayer", 3);
            var saved = admin(context, "save", null, limits);
            require(saved.has("limits"), saved);
            require(admin(context, "save", null, limits).has("error"), "Stale save accepted");
            require(!mcp.published("scratch_settings"), "admin tool leaked");
            var lease = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,1]}").get("lease").getAsString();
            String token = "{\"lease\":\"" + lease + "\",";
            var full = mcp.call("scratch", "{\"op\":\"allocate\",\"preset\":\"small\"}");
            var right = mcp.call("scratch", "{\"op\":\"allocate\",\"preset\":\"medium\"}");
            require(right.get("state").getAsString().equals("ready"), right);

            var wait = mcp.call("scratch", "{\"op\":\"allocate\",\"chunks\":[1,2]}");
            require(wait.get("state").getAsString().equals("waiting_space"), wait);
            var waiting = wait.get("lease").getAsString();
            require(wait.get("queued").getAsBoolean() && !wait.get("expired").getAsBoolean(), wait);
            checkModelLeaseFields(wait);
            require(admin(context, "visitDraft", waiting, null).has("error"), "Visited a queued draft");
            var list = admin(context, "list", null, null);
            require(list.get("mayVisit").getAsBoolean(), list);
            var ready = list.getAsJsonArray("entries").get(1).getAsJsonObject();
            var queue = list.getAsJsonArray("entries").get(3).getAsJsonObject();
            require(!queue.get("allocated").getAsBoolean() && Values.required(queue, "state").equals("waiting_space"),
                    queue);
            int firstNumber = list.getAsJsonArray("entries").get(0).getAsJsonObject().get("number").getAsInt();
            int queuedNumber = queue.get("number").getAsInt();
            context.waitFor(c -> draftControl(firstNumber, "ready", 4)
                    && draftControl(queuedNumber, "waiting_space", 4), 80);
            require(admin(context, "freeze", lease, null).has("entries"), "freeze");
            require(mcp.call("scratch", token + "\"op\":\"read\"}").get("state").getAsString().equals("frozen"),
                    "resume bypass");
            require(mcp.raw("scratch", token + "\"op\":\"run\"}").has("isError"), "frozen trial ran");
            context.waitFor(c -> draftControl(firstNumber, "frozen", 4), 80);
            context.runOnClient(c -> c.setScreen(new AtelierScreen(session, session.anchors())));
            context.waitTicks(9);
            context.takeScreenshot("atelier-draft-control");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, session)));
            context.waitTicks(12);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.tab"));
            context.waitFor(c -> ConnectionScreenTest.visibleButton(c, "atelier.advanced"), 160);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.advanced"));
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
                var settings = c.screen;
                clickSetting(c, "atelier.apply");
                var actions = settings.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                        .filter(button -> button.active && button.visible).map(Button::getMessage).toList();
                require(!actions.contains(Component.translatable("atelier.apply"))
                        && !actions.contains(Component.translatable("atelier.scratch.perPlayer")),
                        "Draft limits remained editable during their save");
                clickSetting(c, "atelier.apply");
                clickSetting(c, "atelier.scratch.perPlayer");
                require(c.screen == settings && settings.children().stream()
                        .noneMatch(child -> child instanceof Button b && b.visible
                                && b.getMessage().getString().equals("2")),
                        "A blocked draft limit control still opened its menu");

                clickSetting(c, "atelier.tab.chat");
                require(c.screen == settings && ConnectionScreenTest.visibleButton(c, "atelier.close_on_escape"),
                        "Saving draft limits blocked the chat settings tab");
                clickSetting(c, "atelier.scratch.tab");
                clickSetting(c, "atelier.scratch.manage");
                require(c.screen != null && c.screen != settings
                        && c.screen.getTitle().equals(Component.translatable("atelier.scratch.manage")),
                        "Saving draft limits blocked the draft manager");
                c.screen.keyPressed(GLFW.GLFW_KEY_ESCAPE, 0, 0);
                require(c.screen == settings, "Closing the draft manager lost the pending settings");
                ConnectionScreenTest.press(c, "atelier.advanced");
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
                require(!ConnectionScreenTest.visibleButton(c, "atelier.advanced")
                        && ConnectionScreenTest.visibleButton(c, "atelier.scratch.manage"),
                        "Revocation left a draft settings entry or hid draft management");
                ConnectionScreenTest.press(c, "atelier.selections");
                ConnectionScreenTest.press(c, "atelier.advanced");
                require(ConnectionScreenTest.visibleButton(c, "atelier.management.limit")
                        && ConnectionScreenTest.visibleButton(c, "atelier.selection.reach"),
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
            require(admin(context, "visitDraft", full.get("lease").getAsString(), null).has("error"), "Revoked visit");
            permission.set(TriState.FALSE);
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
            context.runOnClient(c -> require(!ConnectionScreenTest.visibleButton(c, "atelier.advanced")
                    && !ConnectionScreenTest.visibleButton(c, "atelier.scratch.perPlayer"),
                    "Draft configuration leaked to a player without configure access"));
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
            var promoted = mcp.call("scratch", waitRequest(waiting));
            require("ready".equals(Values.required(promoted, "state"))
                    && waiting.equals(Values.required(promoted, "lease"))
                    && new BlockPos(15, height - 1, 31).equals(Values.point(promoted, "to")), promoted);
            context.waitFor(c -> draftControl(queuedNumber, "ready", 2) && draftControl(firstNumber, "ready", 2), 80);
            int beforeDestroy = context.computeOnClient(c -> session.conversations().active().lines().size());
            admin(context, "destroy", waiting, null);
            require(mcp.raw("scratch", waitRequest(waiting)).has("isError"), "Destroyed lease remained");
            context.waitFor(c -> draftControl(firstNumber, "ready", 1), 80);
            context.runOnClient(c -> require(session.conversations().active().lines().size() == beforeDestroy,
                    "Destroy appended a new draft message"));
            setting(context, "perPlayer", 4);
            setting(context, "requestsPer100Ticks", 20);
            freezeRunning(context);
            capacity(context, world);
            simultaneous(context);
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"tnt\",\"from\":[0,0,0]}]}");
            require(mcp.call("scratch", waitRequest(lease)).toString().contains("minecraft:tnt"), "Filtered TNT");
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"air\",\"from\":[0,0,0]}]}");
            context.waitTicks(2);
            require(mcp.raw("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"stone\",\"from\":[16,0,0]}]}")
                    .has("isError"), "Out of bounds");
            context.waitTicks(2);
            mcp.call("scratch", token + """
                    "op":"write","parts":[{"block":"stone","from":[1,1,1]},
                    {"block":"stone_button[face=floor]","from":[1,2,1]},
                    {"block":"redstone_lamp[lit=true]","from":[2,1,1]},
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
            var pending = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":20}");
            require(pending.get("elapsed").getAsInt() == 21 && pending.get("resultReady").getAsBoolean(), pending);
            var pendingLamp = mcp.call("scratch", token + """
                    "op":"read","source":"result","from":[2,1,1],"to":[2,1,1]}
                    """);
            require(pendingLamp.getAsJsonArray("blocks").toString().contains("redstone_lamp[lit=true]"), pendingLamp);
            String sameLamp = token + """
                    "op":"write","parts":[{"from":[2,1,1],"block":"redstone_lamp[lit=true]"}]}
                    """;
            var unchanged = mcp.call("scratch", sameLamp);
            require(unchanged.get("resultReady").getAsBoolean(), unchanged);
            var continued = mcp.call("scratch", token + "\"op\":\"run\",\"ticks\":6}");
            require(continued.get("elapsed").getAsInt() == 27 && continued.toString().contains("lit=false"), continued);
            require(mcp.call("scratch", waitRequest(lease)).toString().contains("5, 1, 3 minecraft:stone"),
                    "Piston did not continue");
            var restored = mcp.call("scratch", sameLamp);
            require(!restored.get("resultReady").getAsBoolean()
                    && "mixed".equals(Values.required(restored, "resultState")), restored);
            mcp.call("scratch", sameLamp.replace("lit=true", "lit=false"));
            var prepared = mcp.call("scratch", token + "\"op\":\"stop\"}");
            require(!prepared.get("resetUsed").getAsBoolean() && prepared.get("elapsed").getAsInt() == 0, prepared);
            var test = mcp.call("scratch", token
                    + "\"op\":\"run\",\"ticks\":54,\"presses\":[{\"at\":[1,2,1],\"tick\":1},{\"at\":[1,2,1],\"tick\":28}]}");
            var updates = test.toString();
            require(!test.has("halted") && updates.contains("lit=false"), test);
            require(updates.split("lit=true", -1).length == 3, test);

            var after = mcp.call("scratch", token + "\"op\":\"read\"}");
            require(after.get("resultReady").getAsBoolean() && after.toString().contains("5, 1, 3 minecraft:stone"),
                    after);
            var pos = new BlockPos(3, 192, 1);
            var barrel = pos.north();
            world.getServer().runOnServer(server -> {
                var scratch = StreamSupport.stream(server.getAllLevels().spliterator(), false)
                        .filter(ScratchSpace::temporary).findFirst().orElseThrow();
                var unowned = new BlockPos(1024, 65, 1024);
                require(scratch.getBlockState(unowned).isAir(), "Scratch leak");
                require(!scratch.setBlock(unowned, Blocks.TNT.defaultBlockState(), 3),
                        "Unowned write");
                var live = server.overworld();
                live.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
                live.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
                ((Container) live.getBlockEntity(barrel)).setItem(0, new ItemStack(Items.DIAMOND, 2));
            });

            var imported = mcp.call("scratch", token + "\"op\":\"import\",\"from\":[3,192,1],\"target\":[0,0,0]}");
            require(!imported.get("resultReady").getAsBoolean()
                    && "mixed".equals(Values.required(imported, "resultState"))
                    && "previous".equals(Values.required(imported, "updatesSource"))
                    && "previous".equals(Values.required(imported, "entitiesSource"))
                    && imported.getAsJsonArray("updates").equals(test.getAsJsonArray("updates")), imported);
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
                    "{\"op\":\"allocate\",\"chunks\":[1,1],\"conversationTitle\":\"测试电路\"}"));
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
            var visiting = renamed.get(0).getAsJsonObject();
            var plot = Values.box(visiting);
            var display = plot.min();
            var companion = renamed.get(1).getAsJsonObject();
            var nextPlot = Values.box(companion);
            var nextDisplay = nextPlot.min();
            var nextMarker = nextDisplay.offset(1, 0, 1);
            require(!display.closerThan(nextDisplay, 64), "Draft plots packed together");
            var nextName = draftName(companion);
            String tiny = "{\"op\":\"allocate\",\"chunks\":[1,1]}";
            String deleting = Values.required(await(context, trial(context, "manage-first", tiny)), "lease");
            String refreshing = Values.required(await(context, trial(context, "manage-second", tiny)), "lease");
            var entries = admin(context, "list", null, null).getAsJsonArray("entries").asList().stream()
                    .map(value -> value.getAsJsonObject()).toList();
            String deletingName = draftName(entries, deleting);
            String refreshingName = draftName(entries, refreshing);
            var home = world.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                return new Camera(player.position(), player.getYRot(), player.getXRot());
            });
            var before = home.position();
            var mode = context.computeOnClient(c -> c.gameMode.getPlayerMode());
            var connection = context.computeOnClient(c -> c.getConnection());
            var workLevel = context.computeOnClient(c -> c.level);
            var legacy = admin(context, "visit", lease, null);
            require(legacy.has("error") && legacy.get("error").getAsString().contains("Unknown management action")
                    && context.computeOnClient(c -> c.level == workLevel && c.gameMode.getPlayerMode() == mode),
                    "An incompatible visitor reached the draft: " + legacy);
            String scope = HistoryProbe.scope(context);
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visitDraft");
                visit.addProperty("lease", lease);
                AtelierClient.scratch(visit);
            });

            context.waitFor(
                    c -> c.level != null && ScratchSpace.isScratch(c.level.dimension()) && c.player.isSpectator(),
                    150);
            layouts.check(visiting, home);
            context.waitFor(c -> c.level.getBlockState(display).is(Blocks.GLASS), 160);
            context.runOnClient(c -> require(insideVisit(c.player.position(), plot) && airOrUnloaded(c, nextMarker)
                    && c.getConnection() == connection && AtelierClient.workLevel() == workLevel,
                    "The visit showed a sibling draft or lost its original worksite"));
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var camera = player.position();
                var target = EntityType.ARMOR_STAND.create(player.level(), EntitySpawnReason.COMMAND);
                require(target != null, "Could not create a test camera target");
                target.setPos(nextMarker.getX() + 0.5, camera.y, nextMarker.getZ() + 0.5);
                player.setCamera(target);
                require(player.getCamera() == player && player.position().equals(camera),
                        "Spectator attachment moved the visitor into another draft");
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

            var aimed = plot.aabb();
            context.waitFor(c -> SelectionTool.hintBounds() != null, 120);
            context.runOnClient(c -> {
                var eye = c.player.getEyePosition();
                require(c.screen == null && session.workspace().showCards()
                        && (aimed.contains(eye)
                                || aimed.clip(eye, eye.add(c.player.getViewVector(1).scale(64))).isPresent()),
                        "The visit screenshot must show the inspected draft card");
            });
            context.takeScreenshot("atelier-scratch-visit");
            visitBoundary(context, world.getServer(), plot);
            var cards = ConnectionScreenTest.binding(context, "key.atelier.cards");
            context.getInput().pressKey(cards);
            context.waitFor(c -> !session.workspace().showCards(), 30);
            context.getInput().pressKey(cards);
            context.waitFor(c -> session.workspace().showCards(), 30);
            try (var windows = new ManagementChecks.Visit(context, world.getServer())) {
                windows.openDrafts();
                windows.activeFocus(nextName);
                windows.checkEmptyFooter(nextName);
                windows.blur();
                context.waitTicks(8);
                context.takeScreenshot("atelier-scratch-window-faded");
                windows.openDrafts();
                windows.useDrafts(nextName);
                context.waitTicks(8);
                context.takeScreenshot("atelier-scratch-window-refocused");

                windows.blur();
                windows.hiddenShortcuts();
                windows.openChat();
                windows.overlap();
                context.waitTicks(8);
                context.takeScreenshot("atelier-scratch-window-overlap");
                windows.useDrafts(nextName);
                windows.useChat();
                windows.blur();
                context.waitTicks(8);
                context.takeScreenshot("atelier-scratch-window-overlap-faded");
                windows.openDrafts();
                context.takeScreenshot("atelier-scratch-return");

                windows.checkRemoval(deletingName, refreshingName,
                        () -> require(admin(context, "freeze", refreshing, null).has("entries"), "Freeze failed"),
                        () -> require(admin(context, "resume", refreshing, null).has("entries"), "Resume failed"));
                var remaining = admin(context, "list", null, null).getAsJsonArray("entries");
                var remainingLeases = remaining.asList().stream()
                        .map(value -> Values.required(value.getAsJsonObject(), "lease")).toList();
                require(remainingLeases.size() == 2 && remainingLeases.containsAll(List.of(lease, other)), remaining);

                String race = Values.required(await(context, trial(context, "manage-return", tiny)), "lease");
                var updated = admin(context, "list", null, null).getAsJsonArray("entries").asList().stream()
                        .map(value -> value.getAsJsonObject()).toList();
                String raceName = draftName(updated, race);
                int cleared = layouts.cleared.get();
                windows.jump(nextName);
                layouts.check(companion, home);
                context.waitFor(c -> c.screen == null && insideVisit(c.player.position(), nextPlot)
                        && c.level.getBlockState(nextMarker).is(Blocks.IRON_BLOCK) && airOrUnloaded(c, display), 160);
                require(layouts.cleared.get() > cleared && scope.equals(HistoryProbe.scope(context)),
                        "Switching drafts retained the old overlay or replaced the working conversation");
                context.takeScreenshot("atelier-scratch-companion");
                companionPreview(context, world.getServer(), layouts, other, nextPlot, nextMarker);
                windows.openDrafts();
                windows.back(raceName);
                context.waitFor(c -> c.level != null && !ScratchSpace.isScratch(c.level.dimension())
                        && c.gameMode.getPlayerMode() == mode && c.player.position().distanceTo(before) < 2
                        && c.getConnection() == connection && AtelierClient.workLevel() == c.level
                        && AtelierClient.inWorkLevel(workLevel), 160);
                windows.verifyReturn();
            }
            require(session.design().hasDraft() && scope.equals(HistoryProbe.scope(context)),
                    "Visit removed the design or replaced its original conversation");
            // A new visit must capture the current viewpoint, not the previous trip's saved camera.
            var reentry = world.getServer().computeOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                require(player.level() == server.overworld() && player.position().distanceTo(before) < 2,
                        "The visitor did not return to the original worksite");
                var workPosition = player.position();
                require(player.teleportTo(player.level(), workPosition.x, workPosition.y, workPosition.z, Set.of(), -71,
                        13, false),
                        "Could not turn before the second visit");
                return new Camera(workPosition, -71, 13);
            });
            context.waitFor(c -> c.player.getYRot() == reentry.yaw() && c.player.getXRot() == reentry.pitch(), 100);
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visitDraft");
                visit.addProperty("lease", lease);
                AtelierClient.scratch(visit);
            });

            context.waitFor(
                    c -> c.level != null && ScratchSpace.isScratch(c.level.dimension()) && c.player.isSpectator(),
                    150);
            layouts.check(visiting, reentry);
            context.waitFor(c -> c.level.getBlockState(display).is(Blocks.GLASS) && airOrUnloaded(c, nextMarker), 160);
            permission.set(TriState.FALSE);
            require(!admin(context, "list", null, null).get("admin").getAsBoolean(), "Administrative grant remained");
            require(mcp.call("scratch", token + "\"op\":\"read\"}").has("blocks"), "Visiting read failed");
            context.runOnClient(c -> require(c.level != null && ScratchSpace.isScratch(c.level.dimension())
                    && c.getConnection() == connection && AtelierClient.inWorkLevel(workLevel),
                    "Own visit required an administrative grant or lost the worksite"));
            String liveContents = "{\"op\":\"read\",\"source\":\"world\",\"at\":" + Values.point(barrel) + "}";
            var inventory = mcp.call("nbt", liveContents);
            require("world".equals(Values.required(inventory, "source"))
                    && inventory.get("snbt").getAsString().contains("diamond"), inventory);
            contents.set(TriState.FALSE);
            try {
                var deniedContents = mcp.raw("nbt", liveContents);
                require(deniedContents.has("isError") && deniedContents.get("isError").getAsBoolean()
                        && !deniedContents.toString().contains("diamond"), deniedContents);
                world.getServer().runOnServer(server -> {
                    var liveBarrel = (Container) server.overworld().getBlockEntity(barrel);
                    var item = liveBarrel.getItem(0);
                    require(item.is(Items.DIAMOND) && item.getCount() == 2, "Visit changed the home inventory");
                });
            } finally {
                contents.set(TriState.DEFAULT);
            }
            require(mcp.call("nbt", liveContents).equals(inventory), "Restored visit lost original contents");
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
            require(mcp.raw("scratch", token + "\"op\":\"read\",\"to\":[0,0,0]}").has("isError"),
                    "Unpaired read end exposed the whole draft");
            var readBack = mcp.call("scratch", token + """
                    "op":"read","source":"design","from":[0,0,0],"to":[0,0,0]}
                    """);
            require(readBack.getAsJsonArray("blocks").size() == 1
                    && readBack.get("blocks").toString().contains("minecraft:stone"), readBack);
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
            context.runOnClient(c -> session.design().discard());
            context.waitFor(c -> !session.design().hasDraft(), 100);
            copyContracts(context, mcp, world, worldRead, contents);
            setting(context, "perPlayer", 0);
            require(admin(context, "list", null, null).getAsJsonArray("entries").isEmpty(),
                    "Released draft remained");
            setting(context, "perPlayer", 4);
            validationQueue(context, mcp, world, contents);
            exhaustedLand(context);
            ProbeTest.run(context, world);
            permission.set(TriState.DEFAULT);
            frameContinuity(context, world.getServer());
            world.getServer().runOnServer(server -> ScratchLeaseTest
                    .run(server.getPlayerList().getPlayers().getFirst()));
            creationRetry(context, world.getServer());
            leaseLifecycle(context, world);
            expiryAndRenewal(context, world.getServer(), mcp);
            linkedConversationDeletion(context);
        }
    }
}
