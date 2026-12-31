package me.bluefunny.atelier.test;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.preview.WindowProbe;
import me.bluefunny.atelier.protocol.Values;

final class WindowTest {
    static PreviewRenderer renderer() {
        try {
            return PreviewTest.liveRenderer();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static void require(boolean ok, String why) {
        if (!ok) {
            throw new AssertionError(why);
        }
    }

    // Fill the 32K detail budget, then cover two independent selections in one distant section.
    private static void adjacentOverviews(ClientGameTestContext ctx, TestSingleplayerContext world, StdioClient mcp,
            WindowProbe probe, PreviewRenderer display) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        var plan = session.design();
        var ids = ctx.computeOnClient(c -> {
            anchors.clear();
            anchors.add(new BlockPos(0, 96, 0));
            anchors.extend(new BlockPos(31, 127, 31));

            for (int x : new int[]{32, 40}) {
                anchors.add(new BlockPos(x, 83, 0));
                anchors.extend(new BlockPos(x + 7, 207, 15));
            }
            return anchors.entries().stream().map(a -> a.id()).toList();
        });
        mcp.call("context", "{}");
        mcp.call("action", "{\"op\":\"claim\",\"regions\":" + ids + "}");
        var build = mcp.call("build", """
                {"parts":[{"from":[0,96,0],"to":[31,127,31],"block":"stone"},
                     {"from":[32,192,0],"to":[39,207,15],"block":"gold_block"},
                     {"from":[40,192,0],"to":[47,207,15],"block":"gold_block"}]}
                """);
        require(plan.size() == 36864, "Adjacent designs missing " + build);
        var left = new BlockPos(39, 207, 0);
        var right = new BlockPos(40, 207, 0);
        ctx.waitFor(c -> probe.resident() == 32768 && probe.overview() == 4096
                && probe.overviewCeiling(left) == Double.POSITIVE_INFINITY
                && probe.overviewCeiling(right) == Double.POSITIVE_INFINITY, 160);
        measureBudget(ctx, probe);
        world.getServer().runOnServer(server -> server.getPlayerList().getPlayers().getFirst()
                .teleportTo(31.25, 81, -1.5));
        ctx.waitFor(c -> c.player.getEyePosition().distanceToSqr(31.25, 82, -1.5) < 4, 40);
        ctx.runOnClient(c -> {
            require(ids.stream().allMatch(plan::controls), "Overview selections were not claimed");
            display.layer(-1);
            require(Double.isFinite(probe.overviewCeiling(left)), "Layer did not react at " + c.player.getEyePosition()
                    + " near " + anchors.entries());
        });

        ctx.waitFor(c -> Math.abs(probe.overviewCeiling(left) - 207) < .02, 60);
        ctx.runOnClient(c -> {
            require(probe.overviewCeiling(right) == Double.POSITIVE_INFINITY,
                    "Layer clipping crossed an overview selection boundary");
            plan.discard();
        });
        ctx.waitFor(c -> probe.resident() == 0 && probe.overview() == 0 && session.link().idle()
                && !anchors.hasLocks(), 80);
    }

    private static void measureBudget(ClientGameTestContext ctx, WindowProbe probe) {
        var plan = AtelierClient.session().design();
        var rotation = ctx.computeOnClient(c -> c.player.getRotationVector());
        var eye = ctx.computeOnClient(c -> {
            c.player.setYRot(0);
            c.player.setXRot(-55);
            return c.player.getEyePosition();
        });
        try {
            // Compare the same submitted geometry at a fixed eye point, outside the reveal and streaming intervals.
            for (String phase : new String[]{"full", "hidden", "restored"}) {
                boolean visible = !phase.equals("hidden");
                int detail = visible ? 32768 : 0;
                int overview = visible ? 4096 : 0;
                ctx.runOnClient(c -> plan.projectionVisible(visible));
                ctx.waitFor(c -> probe.resident() == detail && probe.overview() == overview, 160);
                ctx.waitTicks(12);
                String label = "stream-budget-" + phase;
                GameMeasurements.baseline(ctx, label);
                ctx.runOnClient(c -> {
                    var camera = c.gameRenderer.getMainCamera();
                    require(c.screen == null && camera.getPosition().distanceToSqr(eye) < 1e-4
                            && Math.abs(camera.getYRot()) < .01f && Math.abs(camera.getXRot() + 55) < .01f,
                            "Projection camera changed during " + label);
                    require(plan.size() == 36864 && probe.resident() == detail && probe.overview() == overview,
                            "Projection budget changed during " + label);
                });
                ctx.takeScreenshot("atelier-" + label);
            }
        } finally {
            ctx.runOnClient(c -> {
                c.player.setXRot(rotation.x);
                c.player.setYRot(rotation.y);
                plan.projectionVisible(true);
            });
        }
    }

    private static void guardOnlyRevision(ClientGameTestContext ctx, TestSingleplayerContext world, StdioClient mcp,
            WindowProbe probe) {
        var session = AtelierClient.session();
        var plan = session.design();
        var bottom = new BlockPos(0, 128, 0);
        var left = new BlockPos(1, 175, 1);
        var right = left.east();
        var marker = left.south();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var leftState = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var rightState = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(left, leftState, flags);
            level.setBlock(right, rightState, flags);
            ((Container) level.getBlockEntity(left)).setItem(0, new ItemStack(Items.DIAMOND, 4));
            ((Container) level.getBlockEntity(right)).setItem(0, new ItemStack(Items.GOLD_INGOT, 7));
        });

        ctx.runOnClient(c -> session.anchors().clear());
        DesignTest.claimArea(ctx, mcp, bottom, new BlockPos(31, 175, 31));
        mcp.reread(left, right);
        int bulk = 9 * 32 * 32;
        var base = mcp.call("build", """
                {"parts":[{"from":[0,128,0],"to":[31,136,31],"block":"stone"}]}
                """);
        require(base.get("planned").getAsInt() == bulk, "Incorrect streaming fixture " + base);
        var original = mcp.call("nbt", """
                {"op":"patch","at":%s,
                 "nbt":{"set":[{"path":["Items"],"value":"[{Slot:0b,id:'minecraft:stone',count:3}]"}]}}
                """.formatted(Values.point(left)));
        require(original.get("planned").getAsInt() == 1, "Companion was included as a write " + original);
        ctx.waitFor(c -> probe.resident() == bulk + 1 && probe.loaded(bottom) && probe.loaded(left)
                && !probe.loaded(right), 160);
        DesignTest.present(ctx, mcp);

        ctx.runOnClient(c -> require(session.send("Keep the chest contents and add a marker"), "Could not revise"));
        mcp.call("context", "{}");
        // Replacing the left write without a new patch preserves the original right-side guard.
        var replacement = mcp.call("build", """
                {"parts":[{"from":%s,"block":"chest[facing=north,type=left,waterlogged=false]"},
                          {"from":%s,"block":"gold_block"}]}
                """.formatted(Values.point(left), Values.point(marker)));
        require(replacement.get("planned").getAsInt() == 2, "Replacement did not carry the chest contents "
                + replacement);
        var retained = mcp.call("action", """
                {"op":"status","action":%s}
                """.formatted(original.get("action")));
        require(retained.get("planned").getAsInt() == 0 && "preview".equals(Values.required(retained, "phase")),
                "The guard-only action was not retained " + retained);
        ctx.waitFor(c -> plan.size() == bulk + 2 && probe.resident() == bulk + 2 && probe.loaded(left)
                && probe.loaded(marker) && !probe.loaded(right), 160);

        ctx.runOnClient(c -> plan.projectionVisible(false));
        ctx.waitFor(c -> probe.resident() == 0 && probe.overview() == 0, 80);
        ctx.runOnClient(c -> plan.projectionVisible(true));
        ctx.waitFor(c -> probe.resident() == bulk + 2 && probe.loaded(bottom) && probe.loaded(left)
                && probe.loaded(marker) && !probe.loaded(right), 160);
        DesignTest.present(ctx, mcp);
        require(ctx.computeOnClient(c -> plan.size() == bulk + 2 && probe.resident() == bulk + 2),
                "Present reinstated the retired projection");
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            var leftItem = ((Container) level.getBlockEntity(left)).getItem(0);
            var rightItem = ((Container) level.getBlockEntity(right)).getItem(0);
            require(level.getBlockState(left) == leftState && leftItem.is(Items.DIAMOND) && leftItem.getCount() == 4
                    && level.getBlockState(right) == rightState && rightItem.is(Items.GOLD_INGOT)
                    && rightItem.getCount() == 7 && level.isEmptyBlock(marker) && level.isEmptyBlock(bottom),
                    "The unapproved revision wrote to the world");
        });
        ctx.runOnClient(c -> plan.discard());
        ctx.waitFor(c -> probe.resident() == 0 && probe.overview() == 0 && session.link().idle()
                && !session.anchors().hasLocks(), 100);
    }

    static void run(ClientGameTestContext ctx, TestSingleplayerContext world) {
        var session = AtelierClient.session();
        var plan = session.design();
        var anchors = session.anchors();
        var near = new BlockPos(0, 83, 0);
        var high = new BlockPos(1, 200, 1);
        var far = new BlockPos(160, 83, 0);
        var display = ctx.computeOnClient(c -> renderer());
        var probe = ctx.computeOnClient(c -> new WindowProbe(display));
        int originalDistance = ctx.computeOnClient(c -> c.options.renderDistance().get());
        var path = ctx.computeOnClient(c -> {
            c.options.renderDistance().set(5);
            c.options.broadcastOptions();
            anchors.clear();
            anchors.add(near);
            anchors.extend(new BlockPos(31, 213, 31));
            anchors.add(far);
            anchors.extend(new BlockPos(175, 213, 15));
            plan.automatic(false);
            plan.projectionVisible(true);

            try {
                session.connectMcp();
                return session.descriptor();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        try (var mcp = new StdioClient(ctx, path)) {
            mcp.call("context", "{}");
            var ids = ctx.computeOnClient(c -> anchors.entries().stream().map(a -> a.id()).toList());
            mcp.call("action", "{\"op\":\"claim\",\"regions\":" + ids + "}");
            GameMeasurements.begin("stream-two-areas");
            mcp.call("build", """
                    {"parts":[{"from":[0,83,0],"to":[31,95,31],"block":"stone"},
                         {"from":[1,200,1],"block":"gold_block"},
                         {"from":[160,83,0],"to":[175,110,15],"block":"iron_block"}]}
                    """);
            ctx.waitFor(c -> probe.resident() == 13313 && probe.loaded(near) && probe.loaded(high), 160);
            ctx.runOnClient(c -> {
                require(plan.size() == 20481 && !probe.loaded(far) && probe.loaded(high), "Incorrect column range");
                c.options.renderDistance().set(12);
                c.options.broadcastOptions();
            });
            ctx.waitFor(c -> probe.resident() == 20481 && probe.loaded(far), 200);
            ctx.runOnClient(c -> {
                c.options.renderDistance().set(5);
                c.options.broadcastOptions();
            });

            ctx.waitFor(c -> probe.resident() == 13313 && !probe.loaded(far), 200);
            ctx.runOnClient(c -> display.layer(-2));
            ctx.waitFor(c -> Math.abs(probe.ceiling(near) - 199) < .02, 60);
            ctx.runOnClient(c -> {
                plan.projectionVisible(false);
                display.layer(-90);
            });

            ctx.waitFor(c -> probe.resident() == 0, 60);
            ctx.runOnClient(c -> plan.projectionVisible(true));
            ctx.waitFor(c -> Math.abs(probe.ceiling(near) - 199) < .02, 80);
            ctx.takeScreenshot("atelier-stream-near");
            var survey = mcp.call("section", "{\"from\":[1,200,1],\"to\":[1,200,1]}");
            require(survey.toString().contains("gold_block"), "Remote design missing in model read");
            mcp.call("build", "{\"parts\":[{\"from\":[1,200,1],\"block\":\"air\"}]}");
            ctx.waitFor(c -> probe.resident() == 13312 && probe.ceiling(near) == Double.POSITIVE_INFINITY, 100);
            var response = mcp.call("action", "{\"op\":\"present\"}");
            require(response.has("awaitingPlayer") && plan.ready() && plan.size() == 20480,
                    "Unable to review full design with remote cells unloaded " + response);
            world.getServer()
                    .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(165.5, 81, -1.5));
            ctx.waitFor(c -> probe.resident() == 7168 && probe.loaded(far), 100);
            ctx.runOnClient(c -> {
                require(!probe.loaded(near) && probe.ceiling(far) == Double.POSITIVE_INFINITY,
                        "Layer leaked to far region");
                display.layer(-1);
            });

            ctx.waitFor(c -> Math.abs(probe.ceiling(far) - 110) < .02, 60);
            world.getServer()
                    .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 81, -1.5));
            ctx.waitFor(c -> probe.loaded(near) && !probe.loaded(far), 100);
            ctx.runOnClient(c -> {
                require(probe.ceiling(near) == Double.POSITIVE_INFINITY, "Second area changed first area");
                display.layer(0);
                require(!probe.loaded(far), "Restoring all layers fetched remote block models");
            });
            world.getServer()
                    .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(165.5, 81, -1.5));
            ctx.waitFor(c -> probe.loaded(far) && probe.ceiling(far) == Double.POSITIVE_INFINITY, 100);
            ctx.runOnClient(c -> {
                require(plan.size() == 20480 && plan.ready(), "Restoring all layers changed approval scope");
                plan.discard();
            });
            ctx.waitFor(c -> probe.resident() == 0 && session.link().idle() && !anchors.hasLocks(), 80);
            GameMeasurements.end();
            world.getServer()
                    .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 81, -1.5));
            ctx.waitFor(c -> c.player.blockPosition().getX() == 15, 60);
            adjacentOverviews(ctx, world, mcp, probe, display);
            boolean enabled = ScratchTest.admin(ctx, "get", null, null)
                    .getAsJsonObject("limits").get("nbtEdit").getAsBoolean();
            if (!enabled) {
                var saved = NbtTest.settings(ctx, true, true);
                require(saved.has("limits") && Values.flag(saved.getAsJsonObject("limits"), "nbtEdit", false),
                        "NBT consent failed: " + saved);
            }
            try {
                guardOnlyRevision(ctx, world, mcp, probe);
            } finally {
                if (!enabled) {
                    var restored = NbtTest.settings(ctx, false, false);
                    require(restored.has("limits") && !Values.flag(restored.getAsJsonObject("limits"), "nbtEdit", true),
                            "Could not restore the NBT setting: " + restored);
                }
            }
        } finally {
            ctx.runOnClient(c -> {
                c.options.renderDistance().set(originalDistance);
                c.options.broadcastOptions();
            });
        }
    }
}
