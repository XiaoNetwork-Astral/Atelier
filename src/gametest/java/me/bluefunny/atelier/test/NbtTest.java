package me.bluefunny.atelier.test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.StreamSupport;

import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.storage.ValueOutput;

import me.lucko.fabric.api.permissions.v0.PermissionCheckEvent;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.ui.ConnectionScreen;
import me.bluefunny.atelier.client.ui.ConnectionScreenTest;
import me.bluefunny.atelier.server.ScratchLeaseTest;
import me.bluefunny.atelier.server.ScratchSpace;

final class NbtTest {
    private static final String DATA = """
            {"set":[{"path":["Items"],"value":"[{Slot:0b,id:'minecraft:stone',count:3}]"}]}
            """.strip();
    private static final String SIMULATE = "{\"op\":\"simulate\",\"block\":\"barrel\",\"nbt\":" + DATA + "}";
    private static final String PATCH = "{\"op\":\"patch\",\"at\":[3,170,2],\"nbt\":" + DATA + "}";
    private static final String BUILD = "{\"parts\":[{\"from\":[4,170,2],\"to\":[11,170,2],\"block\":\"barrel\",\"nbt\":"
            + DATA + "}]}";
    private static final String READ = "{\"op\":\"read\",\"at\":[3,170,2]}";
    private static final BlockPos START = new BlockPos(3, 170, 2);
    private static final BlockPos END = new BlockPos(11, 170, 2);

    private static void require(boolean ok, Object message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    private static JsonObject settings(ClientGameTestContext ctx, boolean enable, boolean acknowledge) {
        var config = ScratchTest.admin(ctx, "get", null, null);
        var next = config.getAsJsonObject("limits").deepCopy();
        next.add("revision", config.get("revision"));
        next.addProperty("nbtEdit", enable);
        if (acknowledge) {
            next.addProperty("acceptNbtRisk", true);
        }

        return ScratchTest.admin(ctx, "save", null, next);
    }

    private static void verify(TestSingleplayerContext world, boolean changed) {
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            for (int x = 3; x <= 11; x++) {
                var pos = new BlockPos(x, 170, 2);
                if (!changed && x != 3) {
                    require(level.getBlockState(pos).isAir(), "Leaked proposal at " + pos);
                    continue;
                }

                var entity = level.getBlockEntity(pos);
                require(entity instanceof Container, "Barrel missing at " + pos);
                var item = ((Container) entity).getItem(0);
                require(changed
                        ? item.is(Items.STONE) && item.getCount() == 3
                        : item.isEmpty(), "Unexpected inventory at " + pos + " " + item);
            }
        });
    }

    private static void rotateAndName(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        world.getServer().runOnServer(server -> {
            var barrel = (Container) server.overworld().getBlockEntity(START);
            barrel.setItem(7, new ItemStack(Items.DIAMOND, 5));
        });
        DesignTest.reclaim(ctx, mcp);
        var marker = new HistoryProbe(ctx);
        String live = READ.replace("}", ",\"source\":\"world\"}");
        mcp.reread(START, START);
        var original = mcp.call("nbt", live);
        require(original.get("snbt").getAsString().contains("diamond"), original);
        mcp.call("build", """
                {"parts":[{"from":[3,170,2],"block":"barrel[facing=east]"}]}
                """);
        var turned = mcp.call("nbt", READ);
        require(turned.get("block").getAsString().contains("facing=east")
                && turned.get("snbt").equals(original.get("snbt")), turned);
        String request = """
                {"op":"patch","at":[3,170,2],"nbt":{"set":[{"path":["CustomName"],"value":"'Cargo'"}]}}
                """;
        var trial = mcp.call("nbt", request.replace("patch", "simulate"));
        require(trial.get("accepted").getAsBoolean() && trial.get("ticks").getAsInt() == 100
                && trial.get("reloaded").getAsString().contains("diamond"), trial);
        var edit = mcp.call("nbt", request);
        var staged = mcp.call("nbt", READ);
        require(staged.get("snbt").getAsString().contains("Cargo")
                && staged.get("snbt").getAsString().contains("diamond"), "Lost barrel contents: " + staged);
        require(mcp.call("nbt", live).equals(original), "World changed before review");
        DesignTest.approve(ctx, mcp);
        complete(mcp, edit);
        world.getServer().runOnServer(server -> {
            var barrel = (Container) server.overworld().getBlockEntity(START);
            var item = barrel.getItem(7);
            require(item.is(Items.DIAMOND) && item.getCount() == 5, item);
        });

        var placed = mcp.call("nbt", live);
        require(placed.get("snbt").equals(staged.get("snbt")) && placed.get("block").equals(turned.get("block")),
                placed);
        marker.rewind(1);
        require(mcp.call("nbt", live).equals(original), "Rewind lost the original barrel");
        System.out.println(
                "Atelier NBT: rotation, name patch, trial, review, placement and rewind kept all five diamonds");
    }

    private static void complete(StdioClient mcp, JsonObject receipt) {
        require(receipt.has("action"), receipt);
        var done = mcp.call("action", "{\"op\":\"wait\",\"action\":" + receipt.get("action") + "}");
        require("complete".equals(done.get("phase").getAsString()) && done.get("skipped").getAsInt() == 0, done);
    }

    private static void biomeAndRedo(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> permission) {
        HistoryProbe.awaitVerified(ctx);
        DesignTest.release(ctx, mcp);
        var from = new BlockPos(12, 168, 4);
        var to = from.offset(3, 3, 3);
        DesignTest.claimArea(ctx, mcp, from, to);
        var server = world.getServer();
        var initial = server.computeOnServer(s -> s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow());
        String biome = initial == Biomes.DESERT ? "forest" : "desert";
        String change = """
                {"op":"set_biome","from":[12,168,4],"to":[15,171,7],"config":{"biome":"%s"}}
                """.formatted(biome);
        mcp.call("build",
                """
                        {"parts":[{"from":[12,168,4],"block":"barrel","nbt":{"set":[{"path":["CustomName"],"value":"'Cargo'"}]}}]}
                        """);
        var turn = mcp.call("build", """
                {"parts":[{"from":[12,168,4],"block":"barrel[facing=south]"}]}
                """);
        require(turn.getAsJsonObject("feedback").getAsJsonObject("nbtTrial").get("ticks").getAsInt() == 100, turn);
        var merged = mcp.call("axiom_edit", change);
        var draft = mcp.call("nbt", READ.replace("3,170,2", "12,168,4"));
        require(draft.get("snbt").getAsString().contains("Cargo")
                && draft.get("block").getAsString().contains("facing=south"), draft);
        DesignTest.approve(ctx, mcp);
        complete(mcp, merged);
        HistoryProbe.awaitVerified(ctx);
        server.runOnServer(s -> {
            var level = s.overworld();
            require(level.getBlockEntity(from).saveWithoutMetadata(s.registryAccess()).toString().contains("Cargo"),
                    "Merged edit lost its NBT");
            require(level.getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow().location().getPath().equals(biome),
                    "Biome did not change");
        });

        String action = ",\"action\":" + merged.get("action") + "}";
        String undo = "{\"op\":\"undo\"" + action;
        String redo = "{\"op\":\"redo\"" + action;
        complete(mcp, HistoryProbe.playerAction(ctx, undo));
        HistoryProbe.awaitVerified(ctx);
        permission.set(TriState.FALSE);
        try {
            var denied = HistoryProbe.playerAction(ctx, redo);
            require(denied.has("error") && !denied.has("action") && denied.toString().contains("NBT"), denied);
            server.runOnServer(s -> require(s.overworld().getBlockState(from).isAir()
                    && s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow() == initial,
                    "Revoked NBT edit was replayed"));
        } finally {
            permission.set(TriState.DEFAULT);
        }

        complete(mcp, HistoryProbe.playerAction(ctx, redo));
        HistoryProbe.awaitVerified(ctx);
        complete(mcp, HistoryProbe.playerAction(ctx, undo));
        HistoryProbe.awaitVerified(ctx);
        permission.set(TriState.FALSE);
        try {
            DesignTest.release(ctx, mcp);
            DesignTest.reclaim(ctx, mcp);
            mcp.reread(from, to);
            var plain = mcp.call("axiom_edit", change);
            DesignTest.approve(ctx, mcp);
            complete(mcp, plain);
            server.runOnServer(s -> require(s.overworld().getBlockState(from).isAir()
                    && s.overworld().getNoiseBiome(3, 42, 1).unwrapKey().orElseThrow().location().getPath()
                            .equals(biome),
                    "Unrelated biome editing was blocked"));
        } finally {
            permission.set(TriState.DEFAULT);
        }

        System.out.println(
                "Atelier NBT: rotated staged data resampled, biome merge retained redo permission, plain biome unaffected");
    }

    private static void sizes(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world) {
        require(mcp.raw("scratch", "{\"op\":\"allocate\",\"size\":[1,383,1]}").has("isError"),
                "A plot must leave room for its floor and ceiling");
        require(mcp.raw("scratch", "{\"op\":\"allocate\",\"size\":[1,1,1],\"preset\":\"small\"}").has("isError"),
                "Ambiguous dimensions");
        var huge = mcp.call("scratch", "{\"op\":\"allocate\",\"preset\":\"1024\"}");
        require(huge.get("to").toString().equals("[1023,381,1023]"), huge);
        String key = "\"lease\":\"" + huge.get("lease").getAsString() + "\"";
        contextWait(ctx);
        mcp.call("scratch",
                "{" + key + ",\"op\":\"write\",\"parts\":[{\"from\":[1023,381,1023],\"block\":\"glass\"}]}");
        contextWait(ctx);
        var run = mcp.call("scratch", "{" + key + ",\"op\":\"run\",\"ticks\":2}");
        require(run.get("resultReady").getAsBoolean(), run);

        var blocks = mcp.call("scratch", "{" + key + ",\"op\":\"read\"}").getAsJsonArray("blocks");
        require(blocks.size() == 1 && blocks.toString().contains("1023, 381, 1023"), blocks);
        world.getServer().runOnServer(server -> {
            long count = StreamSupport.stream(server.getAllLevels().spliterator(), false)
                    .filter(ScratchSpace::temporary).count();
            require(count == 1, "Expected one private level: " + count);
        });
        mcp.call("scratch", "{" + key + ",\"op\":\"release\"}");
        System.out.println("Atelier NBT: private sparse 1024-wide scratch, exact bounds and distant corner passed");
    }

    private static void contextWait(ClientGameTestContext ctx) {
        ctx.waitTicks(3);
    }

    private static void failureCases(ClientGameTestContext ctx, StdioClient mcp, TestSingleplayerContext world,
            AtomicReference<TriState> edit) {
        var hook = new AtomicReference<Consumer<ServerLevel>>();
        var location = new BlockPos(2, 64, 2);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (hook.get() == null) {
                return;
            }

            for (var level : server.getAllLevels()) {
                if (!ScratchSpace.temporary(level) || level.getChunkSource().getChunkNow(0, 0) == null ||
                        !level.getBlockState(location).is(Blocks.BARREL)) {
                    continue;
                }

                var test = hook.getAndSet(null);
                if (test != null) {
                    test.accept(level);
                }
                break;
            }
        });
        hook.set(level -> edit.set(TriState.FALSE));

        try {
            var revoked = mcp.raw("nbt", SIMULATE);
            require(hook.get() == null && revoked.has("isError") && !revoked.toString().contains("decoded")
                    && !revoked.toString().contains("minecraft:stone"),
                    revoked);
        } finally {
            edit.set(TriState.DEFAULT);
        }

        var key = new AtomicReference<ResourceKey<Level>>();
        hook.set(level -> {
            key.set(level.dimension());
            var bad = new BarrelBlockEntity(location,
                    level.getBlockState(location)) {
                @Override
                protected void saveAdditional(ValueOutput output) {
                    throw new IllegalStateException("fixture-secret-not-for-the-user");
                }
            };

            level.setBlockEntity(bad);
        });
        var failure = mcp.raw("nbt", SIMULATE);
        require(key.get() != null && failure.has("isError") && failure.toString().contains("scratch_reset")
                && !failure.toString().contains("fixture-secret"), failure);
        ctx.waitTicks(4);
        world.getServer()
                .runOnServer(server -> require(server.getLevel(key.get()) == null, "Failed scratch level not retired"));
        verify(world, false);
        System.out.println(
                "Atelier NBT: mid-trial permission revocation and block entity serialization fault contained, faulty level removed");
    }

    private static void click(ClientGameTestContext ctx, String key) {
        ctx.runOnClient(c -> ConnectionScreenTest.press(c, key));
        ctx.waitTicks(8);
    }

    private static void lostPermission(ClientGameTestContext ctx, AtomicReference<TriState> config) {
        ctx.runOnClient(c -> {
            ConnectionScreenTest.press(c, "atelier.scratch.perPlayer");
            ConnectionScreenTest.press(c, "20");
            ConnectionScreenTest.press(c, "atelier.scratch.nbtEdit");
            config.set(TriState.FALSE);
            ConnectionScreenTest.press(c, "atelier.apply");
        });

        try {
            ctx.waitFor(c -> !ConnectionScreenTest.visibleButton(c, "atelier.scratch.nbtEdit"), 120);
            var denied = ScratchTest.admin(ctx, "get", null, null).getAsJsonObject("limits");
            require(denied.get("nbtEdit").getAsBoolean() && denied.get("perPlayer").getAsInt() == 4, denied);
            click(ctx, "atelier.apply");
            var retained = ScratchTest.admin(ctx, "get", null, null).getAsJsonObject("limits");
            require(retained.get("nbtEdit").getAsBoolean() && retained.get("perPlayer").getAsInt() == 20, retained);
        } finally {
            config.set(TriState.DEFAULT);
        }

        click(ctx, "atelier.scratch.perPlayer");
        click(ctx, "4");
        click(ctx, "atelier.apply");
        ctx.waitFor(c -> ConnectionScreenTest.visibleButton(c, "atelier.scratch.nbtEdit"), 500);
    }

    private static void enable(ClientGameTestContext ctx, AtomicReference<TriState> config) {
        ctx.runOnClient(c -> c.setScreen(new ConnectionScreen(null, AtelierClient.session())));
        ctx.waitTicks(12);
        click(ctx, "atelier.advanced");
        click(ctx, "atelier.settings.admin");
        click(ctx, "atelier.scratch.nbtEdit");
        ctx.takeScreenshot("atelier-scratch-nbt-risk");
        click(ctx, "gui.cancel");
        var cancelled = ScratchTest.admin(ctx, "get", null, null);
        require(!cancelled.get("nbtAcknowledged").getAsBoolean()
                && !cancelled.getAsJsonObject("limits").get("nbtEdit").getAsBoolean(), "Cancelled consent persisted");
        click(ctx, "atelier.scratch.nbtEdit");
        click(ctx, "atelier.scratch.nbtEnable");
        var pending = ScratchTest.admin(ctx, "get", null, null);
        require(!pending.get("nbtAcknowledged").getAsBoolean(), "Unapplied consent persisted");
        click(ctx, "atelier.apply");
        var saved = ScratchTest.admin(ctx, "get", null, null);
        require(saved.get("nbtAcknowledged").getAsBoolean()
                && saved.getAsJsonObject("limits").get("nbtEdit").getAsBoolean(), saved);
        ctx.takeScreenshot("atelier-scratch-nbt-enabled");
        lostPermission(ctx, config);
        click(ctx, "atelier.scratch.nbtEdit");
        click(ctx, "atelier.apply");
        click(ctx, "atelier.scratch.nbtEdit");
        ctx.runOnClient(c -> require(c.screen instanceof ConnectionScreen, "Prompt repeated after consent"));
        click(ctx, "atelier.apply");
        click(ctx, "screen.atelier.close");
        ctx.waitTicks(8);
        System.out.println(
                "Atelier NBT: first-use risk dialog, cancellation, staged consent, save and repeat enable passed");
    }

    static void run(ClientGameTestContext ctx, TestSingleplayerContext world) {
        var edit = new AtomicReference<>(TriState.DEFAULT);
        var config = new AtomicReference<>(TriState.DEFAULT);
        PermissionCheckEvent.EVENT.register((source, node) -> switch (node) {
            case "atelier.nbt.edit" -> edit.get();
            case "atelier.nbt.configure" -> config.get();
            default -> TriState.DEFAULT;
        });
        world.getServer()
                .runOnServer(server -> server.overworld().setBlockAndUpdate(START, Blocks.BARREL.defaultBlockState()));
        ctx.waitFor(c -> c.level.getBlockState(START).is(Blocks.BARREL), 100);
        world.getServer().runOnServer(server -> ScratchLeaseTest
                .owners(server.getPlayerList().getPlayers().getFirst()));
        var session = AtelierClient.session();
        var path = ctx.computeOnClient(c -> {
            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });

        try (var mcp = new StdioClient(ctx, path)) {
            mcp.call("context", "{}");
            require(mcp.published("nbt"), "NBT tool missing");
            var caps = mcp.call("scratch", "{\"op\":\"limits\"}");
            var presets = caps.getAsJsonObject("presets");
            require(presets.get("huge").toString().equals("[64,64,64]")
                    && presets.get("1024").toString().equals("[1024,382,1024]")
                    && caps.get("maxVolume").getAsLong() == 0 && caps.get("maxEdge").getAsInt() == 0, caps);
            sizes(ctx, mcp, world);
            var info = mcp.call("nbt", "{\"op\":\"inspect\",\"block\":\"barrel\"}");
            var fields = info.getAsJsonObject("observedFields");
            require("list<codec>".equals(fields.get("Items").getAsString()) && info.get("defaultDecoded").getAsBoolean()
                    && !info.get("canEdit").getAsBoolean(), info);
            require(mcp.raw("nbt", SIMULATE).has("isError"), "Unprivileged simulation");
            require(mcp.raw("build", BUILD).has("isError"), "Disabled NBT via build");

            var original = ScratchTest.admin(ctx, "get", null, null);
            if (!original.get("nbtAcknowledged").getAsBoolean()) {
                require(settings(ctx, true, false).has("error"), "Missing consent");
            }
            config.set(TriState.FALSE);
            require(settings(ctx, true, true).has("error"), "Permission override ignored");
            config.set(TriState.DEFAULT);
            enable(ctx, config);

            try {
                require(settings(ctx, false, false).get("nbtAcknowledged").getAsBoolean(), "Consent forgotten");
                require(settings(ctx, true, false).getAsJsonObject("limits").get("nbtEdit").getAsBoolean(),
                        "Re-enable");
                edit.set(TriState.FALSE);
                require(mcp.raw("nbt", SIMULATE).has("isError"), "Denied edit node");
                edit.set(TriState.DEFAULT);
                require(mcp.raw("nbt", SIMULATE.replace("Items", "x")).has("isError"), "Identity change accepted");
                failureCases(ctx, mcp, world, edit);
                var simulated = mcp.call("nbt", SIMULATE);
                require(simulated.get("accepted").getAsBoolean() && simulated.get("ticks").getAsInt() == 100
                        && simulated.get("chunkWaitTicks").getAsInt() > 0, simulated);
                System.out.println("Atelier NBT: cold chunk waited " + simulated.get("chunkWaitTicks")
                        + " ticks before the full 100-tick simulation");
                var hot = mcp.call("nbt", SIMULATE.replace("barrel", "furnace")
                        .replace("id:'minecraft:stone',count:3}",
                                "id:'minecraft:iron_ore',count:3},{Slot:1b,id:'minecraft:coal',count:2}"));
                require(hot.get("accepted").getAsBoolean() && hot.get("tickerCalls").getAsInt() == 100, hot);
                System.out.println("Atelier NBT: a live furnace processed 100 server ticks through reload");

                var bad = mcp.call("nbt", SIMULATE.replace("Items", "NotAField"));
                require(!bad.get("accepted").getAsBoolean(), bad);
                System.out.println(
                        "Atelier NBT: admin consent, independent permission, discovery, simulation, unknown field rejection passed");
                DesignTest.claimArea(ctx, mcp, START, END);
                var marker = new HistoryProbe(ctx);
                var before = mcp.call("nbt", READ);
                require(mcp.raw("nbt", PATCH.replace("Items", "NotAField")).has("isError"),
                        "Unvalidated patch previewed");
                verify(world, false);
                require(!before.get("snbt").getAsString().contains("stone"), before);

                var first = mcp.call("nbt", PATCH);
                require("preview".equals(first.get("phase").getAsString()), first);
                var staged = mcp.call("nbt", READ);
                require(staged.get("snbt").getAsString().contains("stone"), staged);
                var live = mcp.call("nbt", READ.replace("}", ",\"source\":\"world\"}"));
                require(!live.get("snbt").getAsString().contains("stone"), live);
                var many = mcp.call("build", BUILD);
                require("preview".equals(many.get("phase").getAsString()) && many.get("planned").getAsInt() == 8, many);
                require(many.getAsJsonObject("feedback").getAsJsonObject("nbtTrial").get("samples").getAsInt() == 1,
                        "Repeated NBT should share one sample: " + many);
                var diff = mcp.call("nbt", "{\"op\":\"diff\",\"at\":[3,170,2],\"other\":[4,170,2]}");
                require(diff.getAsJsonArray("changedPaths").isEmpty(), diff);
                verify(world, false);
                DesignTest.approve(ctx, mcp);

                for (var result : List.of(first, many)) {
                    var done = mcp.call("action",
                            "{\"op\":\"wait\",\"action\":\"" + result.get("action").getAsString() + "\"}");
                    require("complete".equals(done.get("phase").getAsString()) && done.get("skipped").getAsInt() == 0,
                            done);
                }

                verify(world, true);
                marker.rewind(9);
                verify(world, false);
                System.out.println(
                        "Atelier NBT: existing barrel, batch of eight, diff, review, native write and nine-position rewind passed");
                rotateAndName(ctx, mcp, world);
                biomeAndRedo(ctx, mcp, world, edit);
            } finally {
                settings(ctx, false, false);
            }
        }
    }
}
