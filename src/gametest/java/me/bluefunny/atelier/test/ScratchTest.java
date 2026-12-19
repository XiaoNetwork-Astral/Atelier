package me.bluefunny.atelier.test;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.server.ScratchSpace;

final class ScratchTest {
    private static void require(boolean ok, Object value) {
        if (!ok)
            throw new AssertionError(value);
    }
    private static String waitRequest(String lease) {
        return "{\"lease\":\"" + lease + "\",\"op\":\"read\"}";
    }
    private static JsonObject admin(ClientGameTestContext context, String op, String lease, JsonObject settings) {
        var payload = settings == null ? new JsonObject() : settings.deepCopy();
        payload.addProperty("op", op);
        if (lease != null)
            payload.addProperty("lease", lease);
        var response = context.computeOnClient(c -> me.bluefunny.atelier.client.AtelierClient.scratch(payload));
        context.waitFor(c -> response.isDone(), 120);
        return response.join();
    }
    private static java.util.concurrent.CompletableFuture<JsonObject> trial(ClientGameTestContext context,
            String conversation, String params) {
        var payload = com.google.gson.JsonParser.parseString(params).getAsJsonObject();
        payload.addProperty("conversation", conversation);
        return context.computeOnClient(c -> AtelierClient.session().link().call("atelier_scratch", payload));
    }
    private static JsonObject await(ClientGameTestContext context,
            java.util.concurrent.CompletableFuture<JsonObject> f) {
        context.waitFor(c -> f.isDone(), 160);
        return f.join();
    }
    private static void freezeRunning(ClientGameTestContext context) {
        var allocated = await(context, trial(context, "isolated", "{\"op\":\"allocate\",\"size\":[1,1,1]}"));
        var lease = allocated.get("lease").getAsString();
        require(await(context, trial(context, "other", waitRequest(lease))).has("error"), "Lease leaked across chats");
        var job = trial(context, "isolated", "{\"op\":\"run\",\"ticks\":50,\"lease\":\"" + lease + "\"}");
        context.waitTicks(7);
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
    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        context.runOnClient(mc -> {
            var foot = Blocks.RED_BED.defaultBlockState().setValue(net.minecraft.world.level.block.BedBlock.PART,
                    net.minecraft.world.level.block.state.properties.BedPart.FOOT);
            var head = foot.setValue(net.minecraft.world.level.block.BedBlock.PART,
                    net.minecraft.world.level.block.state.properties.BedPart.HEAD);
            var mesh = me.bluefunny.atelier.client.camera.WorldMesh.capture(mc.level,
                    java.util.Map.of(BlockPos.ZERO, foot, BlockPos.ZERO.north(), head));
            require(mesh.quadCount() > 12, "No bed geometry " + mesh.quadCount());
        });
        var reload = context.computeOnClient(c -> {
            c.getLanguageManager().setSelected("zh_cn");
            return c.reloadResourcePacks();
        });
        context.waitFor(c -> reload.isDone() && c.getOverlay() == null, 400);
        reload.join();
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
            require(mcp.raw("scratch", "{\"op\":\"allocate\",\"size\":[12,24,12]}").has("isError"), "Volume limit");
            var permission = new java.util.concurrent.atomic.AtomicReference<>(
                    net.fabricmc.fabric.api.util.TriState.DEFAULT);
            me.lucko.fabric.api.permissions.v0.PermissionCheckEvent.EVENT
                    .register((source, node) -> node.equals("atelier.scratch.manage")
                            ? permission.get()
                            : net.fabricmc.fabric.api.util.TriState.DEFAULT);
            var access = admin(context, "get", null, null);
            require(access.has("limits"), access);
            var limits = access.getAsJsonObject("limits");
            limits.addProperty("revision", access.get("revision").getAsInt());
            limits.addProperty("perPlayer", 4);
            limits.addProperty("maxAreas", 128);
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
            require(admin(context, "freeze", lease, null).has("entries"), "freeze");
            require(mcp.call("scratch", token + "\"op\":\"read\"}").get("state").getAsString().equals("frozen"),
                    "resume bypass");
            require(mcp.raw("scratch", token + "\"op\":\"run\"}").has("isError"), "frozen trial ran");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, session)));
            context.waitTicks(12);
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.tab"));
            context.waitTicks(8);
            context.waitFor(c -> c.getOverlay() == null, 400);
            context.waitTicks(6);
            context.takeScreenshot("atelier-scratch-settings");
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.manage"));
            context.waitTicks(12);
            context.takeScreenshot("atelier-scratch-manage");
            permission.set(net.fabricmc.fabric.api.util.TriState.FALSE);
            require(!admin(context, "destroy", lease, null).get("allowed").getAsBoolean(), "Revoked destroy");
            limits.addProperty("revision", saved.get("revision").getAsInt());
            require(!admin(context, "save", null, limits).get("allowed").getAsBoolean(), "Revoked save");
            context.runOnClient(c -> c.setScreen(new ConnectionScreen(null, session)));
            context.waitTicks(10);
            context.runOnClient(
                    c -> require(
                            c.screen.children().stream()
                                    .noneMatch(item -> item instanceof net.minecraft.client.gui.components.Button button
                                            && button.getMessage().getString().equals(
                                                    net.minecraft.network.chat.Component
                                                            .translatable("atelier.scratch.tab").getString())),
                            "Permission tab leak"));
            permission.set(net.fabricmc.fabric.api.util.TriState.TRUE);
            require(admin(context, "get", null, null).has("limits"), "Node grant");
            context.runOnClient(c -> c.setScreen(null));
            admin(context, "resume", lease, null);
            admin(context, "destroy", full.get("lease").getAsString(), null);
            admin(context, "destroy", right.get("lease").getAsString(), null);
            require(mcp.call("scratch", waitRequest(waiting)).get("state").getAsString().equals("ready"),
                    "Not granted");
            admin(context, "destroy", waiting, null);
            require(mcp.raw("scratch", waitRequest(waiting)).has("isError"), "Destroyed lease remained");
            freezeRunning(context);
            require(mcp.raw("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"tnt\",\"from\":[0,0,0]}]}")
                    .has("isError"), "TNT");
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
            require(after.toString().contains("5, 1, 3 minecraft:stone"), after);
            var pos = new BlockPos(3, 192, 1);
            world.getServer().runOnServer(server -> {
                var scratch = server.getLevel(ScratchSpace.KEY);
                require(scratch != null && scratch.getBlockState(new BlockPos(2051, 65, 2051)).isAir(), "Scratch leak");
                require(!scratch.setBlock(new BlockPos(2051, 65, 2051), Blocks.TNT.defaultBlockState(), 3),
                        "Unowned write");
                server.overworld().setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            });
            mcp.call("scratch", token + "\"op\":\"import\",\"from\":[3,192,1],\"target\":[0,0,0]}");
            context.waitTicks(2);
            mcp.call("scratch", token + "\"op\":\"write\",\"parts\":[{\"block\":\"glass\",\"from\":[0,0,0]}]}");
            context.waitTicks(2);
            var receipt = mcp.call("scratch", token + "\"op\":\"export\",\"from\":[0,0,0],\"target\":[3,192,1]}");
            require("preview".equals(receipt.get("phase").getAsString()), receipt);
            world.getServer().runOnServer(
                    server -> require(server.overworld().getBlockState(pos).is(Blocks.STONE), "Export went live"));
            var before = context.computeOnClient(c -> c.player.position());
            var mode = context.computeOnClient(c -> c.gameMode.getPlayerMode());
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visit");
                visit.addProperty("lease", lease);
                me.bluefunny.atelier.client.AtelierClient.scratch(visit);
            });
            context.waitFor(c -> c.level != null && c.level.dimension() == ScratchSpace.KEY && c.player.isSpectator(),
                    150);
            context.waitFor(c -> c.level.getBlockState(new BlockPos(-4094, 64, -4094)).is(Blocks.GLASS), 160);
            context.waitTicks(10);
            context.takeScreenshot("atelier-scratch-visit");
            context.getInput().pressKey(ConnectionScreenTest.binding(context, "key.axiom_atelier.open"));
            context.waitTicks(12);
            context.takeScreenshot("atelier-scratch-return");
            context.runOnClient(c -> ConnectionScreenTest.press(c, "atelier.scratch.back"));
            context.waitFor(c -> c.level != null && c.level.dimension() != ScratchSpace.KEY
                    && c.gameMode.getPlayerMode() == mode && c.player.position().distanceTo(before) < 2, 160);
            context.waitTicks(6);
            require(session.design().hasDraft(), "Visit removed the design");
            context.runOnClient(c -> {
                var visit = new JsonObject();
                visit.addProperty("op", "visit");
                visit.addProperty("lease", lease);
                AtelierClient.scratch(visit);
            });
            context.waitFor(c -> c.level != null && c.level.dimension() == ScratchSpace.KEY && c.player.isSpectator(),
                    150);
            permission.set(net.fabricmc.fabric.api.util.TriState.FALSE);
            context.waitFor(c -> c.level != null && c.level.dimension() != ScratchSpace.KEY
                    && c.gameMode.getPlayerMode() == mode && c.player.position().distanceTo(before) < 2, 160);
            context.waitTicks(6);
            permission.set(net.fabricmc.fabric.api.util.TriState.TRUE);
            require(session.design().hasDraft(), "Revocation removed the design");
            var reviewed = mcp.call("action", "{\"op\":\"present\"}");
            require(!reviewed.has("error") && session.design().ready(), reviewed);
            mcp.call("scratch", token + "\"op\":\"release\"}");
            require(mcp.raw("scratch", token + "\"op\":\"read\"}").has("isError"), "Expired lease");
        }
    }
}
