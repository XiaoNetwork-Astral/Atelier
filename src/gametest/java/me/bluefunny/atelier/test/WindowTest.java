package me.bluefunny.atelier.test;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.PreviewRenderer;
import me.bluefunny.atelier.client.preview.WindowProbe;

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
        world.getServer().runOnServer(server -> server.getPlayerList().getPlayers().getFirst()
                .teleportTo(31.25, 81, -1.5));
        ctx.waitFor(c -> c.player.getEyePosition().distanceToSqr(31.25, 82, -1.5) < 4, 40);
        ctx.runOnClient(c -> {
            require(ids.stream().allMatch(plan::controls), "Overview selections were not claimed");
            display.layer(-1, plan);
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
            ctx.runOnClient(c -> {
                display.layer(-2, plan);
            });
            ctx.waitFor(c -> Math.abs(probe.ceiling(near) - 199) < .02, 60);
            ctx.runOnClient(c -> {
                plan.projectionVisible(false);
                display.layer(-90, plan);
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
                display.layer(-1, plan);
            });

            ctx.waitFor(c -> Math.abs(probe.ceiling(far) - 110) < .02, 60);
            world.getServer()
                    .runOnServer(server -> server.getPlayerList().getPlayers().getFirst().teleportTo(15.5, 81, -1.5));
            ctx.waitFor(c -> probe.loaded(near) && !probe.loaded(far), 100);
            ctx.runOnClient(c -> {
                require(probe.ceiling(near) == Double.POSITIVE_INFINITY, "Second area changed first area");
                plan.discard();
            });
            ctx.waitFor(c -> probe.resident() == 0 && session.link().idle() && !anchors.hasLocks(), 80);
            GameMeasurements.end();
            adjacentOverviews(ctx, world, mcp, probe, display);
        } finally {
            ctx.runOnClient(c -> {
                c.options.renderDistance().set(originalDistance);
                c.options.broadcastOptions();
            });
        }
    }
}
