package me.bluefunny.atelier.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.StreamSupport;

import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.HistoryProbe;
import me.bluefunny.atelier.client.preview.PreviewMotionChecks;
import me.bluefunny.atelier.client.preview.WindowProbe;

final class MegaTest {
    private static long files() {
        try (var list = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), "atelier-*.pages")) {
            return StreamSupport.stream(list.spliterator(), false).count();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    static void run(ClientGameTestContext ctx, TestSingleplayerContext world) {
        ctx.runOnClient(c -> PreviewMotionChecks.run());
        var session = AtelierClient.session();
        var plan = session.design();
        var anchors = session.anchors();
        var probe = ctx.computeOnClient(c -> new WindowProbe(WindowTest.renderer()));
        long initial = files();
        var path = ctx.computeOnClient(c -> {
            anchors.clear();
            anchors.add(new BlockPos(-136, 96, -132));
            anchors.extend(new BlockPos(135, 111, 133));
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
            GameMeasurements.begin("million-prepare");
            String target = """
                    {"parts":[{"from":[-136,96,-132],"to":[135,111,132],"block":"stone"},
                         {"from":[-136,96,133],"to":[105,111,133],"block":"stone"},
                         {"from":[106,96,133],"to":[106,106,133],"block":"gold_block"}]}
                    """;
            var draft = mcp.call("build", target);
            GameMeasurements.end();
            if (plan.size() != 1157163) {
                throw new AssertionError("Expected 1157163 targets, got " + plan.size() + ": " + draft);
            }

            GameMeasurements.begin("million-present");
            var response = mcp.call("action", "{\"op\":\"present\"}");
            GameMeasurements.end();
            if (!response.has("awaitingPlayer") || !plan.ready()) {
                throw new AssertionError("Missing single confirmation " + response);
            }

            int distance = ctx.computeOnClient(c -> c.options.renderDistance().get());
            try {
                ctx.runOnClient(c -> {
                    c.options.renderDistance().set(32);
                    c.options.broadcastOptions();
                });
                ctx.waitTicks(2);
                ctx.waitFor(c -> probe.resident() > 0 && probe.resident() + probe.overview() == 1157163, 320);
                ctx.runOnClient(c -> {
                    int chunks = c.options.renderDistance().get();
                    if (chunks != 32) {
                        throw new AssertionError("Requested 32 chunks, got " + chunks + "; check the client heap");
                    }
                    var edge = new BlockPos(106, 106, 133);
                    int resident = probe.resident();
                    if (resident > 32768 || probe.loaded(edge) || Double.isNaN(probe.overviewCeiling(edge))) {
                        throw new AssertionError("Incomplete 32-chunk overview or exceeded model budget");
                    }
                    LoggerFactory.getLogger("MegaTest").info("Million preview: {} chunks, {} resident, {} overview",
                            chunks, resident, probe.overview());
                });
                ctx.takeScreenshot("atelier-million-overview");
            } finally {
                ctx.runOnClient(c -> {
                    c.options.renderDistance().set(distance);
                    c.options.broadcastOptions();
                });
            }

            if (!mcp.call("section", "{\"from\":[106,106,133],\"to\":[106,106,133]}").toString()
                    .contains("gold_block")) {
                throw new AssertionError("Missing far design cell");
            }
            ctx.runOnClient(c -> plan.discard());
            ctx.waitFor(
                    c -> probe.resident() == 0 && probe.overview() == 0 && session.link().idle() && !anchors.hasLocks(),
                    240);
            if (files() > initial) {
                throw new AssertionError("Temporary design survived discard");
            }

            mcp.call("action", "{\"op\":\"claim\",\"regions\":" + ids + "}");
            var marker = new HistoryProbe(ctx);
            var build = mcp.call("build", target);
            var approval = mcp.call("action", "{\"op\":\"present\"}");
            if (!approval.has("awaitingPlayer") || !plan.ready()) {
                throw new AssertionError("Cannot confirm " + approval);
            }

            GameMeasurements.begin("million-apply");
            try {
                ctx.runOnClient(c -> plan.approve());
                ctx.waitFor(c -> !plan.hasDraft(), 1800);
                ctx.waitFor(c -> session.link().idle() && !anchors.hasLocks(), 4800);
            } finally {
                GameMeasurements.end();
            }

            var result = mcp.call("action", "{\"op\":\"status\",\"action\":" + build.get("action") + "}");
            if (result.get("changed").getAsInt() != 1157163 || result.get("skipped").getAsInt() != 0) {
                throw new AssertionError("Incomplete physical build " + result);
            }
            if (files() > initial) {
                throw new AssertionError("Temporary design survived application");
            }

            GameMeasurements.begin("million-restore");
            try {
                marker.rewind(1157163);
            } finally {
                GameMeasurements.end();
            }

            if (files() > initial) {
                throw new AssertionError("Temporary design survived rewind");
            }
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var cursor = new BlockPos.MutableBlockPos();
                for (int x = -136; x <= 135; x++) {
                    for (int z = -132; z <= 133; z++) {
                        for (int y = 96; y <= 111; y++) {
                            if (!level.getBlockState(cursor.set(x, y, z)).isAir()) {
                                throw new AssertionError("Unexpected remaining block at " + cursor);
                            }
                        }
                    }
                }
            });

            sparse(ctx, world, mcp, probe, initial);
        }
    }

    private static void sparse(ClientGameTestContext ctx, TestSingleplayerContext world, StdioClient mcp,
            WindowProbe probe, long initial) {
        var session = AtelierClient.session();
        var plan = session.design();
        var anchors = session.anchors();
        ctx.waitFor(c -> session.link().idle() && !anchors.hasLocks(), 240);
        var ids = ctx.computeOnClient(c -> {
            anchors.clear();
            anchors.add(new BlockPos(-160, 152, -144));
            anchors.extend(new BlockPos(159, 154, 143));
            plan.automatic(true);
            return anchors.entries().stream().map(a -> a.id()).toList();
        });

        String claim = "{\"op\":\"claim\",\"regions\":" + ids + "}";
        String body = """
                {"parts":[{"from":[-160,152,-144],"to":[143,153,143],"block":"black_concrete"},
                {"from":[-160,154,-144],"to":[143,154,-56],"block":"yellow_concrete"},
                {"from":[144,152,-144],"to":[156,152,-129],"block":"orange_concrete"},
                {"from":[157,152,-144],"to":[157,152,-141],"block":"yellow_concrete"}]}
                """;
        mcp.call("action", claim);
        var marker = new HistoryProbe(ctx);
        var build = mcp.call("build", body);
        if (plan.size() != 202372 || plan.ready() || plan.projectionVisible() || probe.resident() != 0) {
            throw new AssertionError("Unexpected automatic stage " + build);
        }

        GameMeasurements.begin("343-chunk-apply");
        try {
            if (!mcp.call("action", "{\"op\":\"present\"}").get("started").getAsBoolean()) {
                throw new AssertionError("Automatic stage requested approval");
            }

            ctx.waitFor(c -> session.link().idle() && !anchors.hasLocks(), 2400);
        } finally {
            GameMeasurements.end();
        }
        var status = mcp.call("action", "{\"op\":\"status\",\"action\":" + build.get("action") + "}");
        if (status.get("changed").getAsInt() != 202372 || status.get("skipped").getAsInt() != 0) {
            throw new AssertionError("Unexpected 343 chunk stage " + status);
        }

        marker.rewind(202372);
        ctx.waitFor(c -> session.link().idle() && !anchors.hasLocks(), 240);
        mcp.call("action", claim);
        // The previous rewind was a player operation. Read the restored scene through the same
        // interface an agent uses, including remote chunks which may have unloaded between receipts.
        for (int x = -160; x < 160; x += 80) {
            for (int z = -144; z < 144; z += 96) {
                var area = mcp.call("section", """
                        {"from":[%d,152,%d],"to":[%d,154,%d],"source":"world"}
                        """.formatted(x, z, x + 79, z + 95));
                var runs = area.getAsJsonArray("runs");
                if (runs.size() != 1 || runs.get(0).getAsJsonArray().get(3).getAsInt() != 80 * 96 * 3
                        || !"minecraft:air".equals(runs.get(0).getAsJsonArray().get(4).getAsString())) {
                    throw new AssertionError("Sparse rewind at " + x + ", " + z + " expected one air run, got "
                            + runs.size() + " runs and volume " + area.get("volume") + ": "
                            + runs.asList().stream().limit(3).toList());
                }
            }
        }

        var stopPoint = new HistoryProbe(ctx);
        var stopped = mcp.call("build", body);
        mcp.call("action", "{\"op\":\"present\"}");
        ctx.waitTicks(12);
        ctx.runOnClient(c -> session.interrupt());
        ctx.waitFor(c -> !anchors.hasLocks() && session.link().idle(), 400);
        var report = mcp.call("action", "{\"op\":\"status\",\"action\":" + stopped.get("action") + "}");
        int written = report.get("changed").getAsInt();
        if (!"stopped".equals(report.get("phase").getAsString()) || written < 1 || written >= 202372) {
            throw new AssertionError("In-flight stop did not settle " + report);
        }

        stopPoint.rewind(written);
        if (files() > initial) {
            throw new AssertionError("Temporary pages survived stop");
        }
        world.getServer().runOnServer(server -> {
            var level = server.overworld();
            var cursor = new BlockPos.MutableBlockPos();

            for (int x = -160; x <= 159; x++) {
                for (int z = -144; z <= 143; z++) {
                    for (int y = 152; y <= 154; y++) {
                        if (!level.getBlockState(cursor.set(x, y, z)).isAir()) {
                            throw new AssertionError("Incomplete partial rewind at " + cursor);
                        }
                    }
                }
            }
        });

        LoggerFactory.getLogger("MegaTest")
                .info("343 chunk stage verified, interrupted and rewound {} writes", written);
    }
}
