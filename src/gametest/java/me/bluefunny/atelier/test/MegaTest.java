package me.bluefunny.atelier.test;

import java.nio.file.Files;
import java.nio.file.Path;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.WindowProbe;

final class MegaTest {
    private static long files() {
        try (var list = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), "atelier-*.pages")) {
            return java.util.stream.StreamSupport.stream(list.spliterator(), false).count();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    static void run(ClientGameTestContext ctx, TestSingleplayerContext world) {
        ctx.runOnClient(c -> me.bluefunny.atelier.client.preview.PreviewMotionChecks.run());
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
            if (plan.size() != 1157163)
                throw new AssertionError("Expected 1157163 targets, got " + plan.size() + ": " + draft);
            GameMeasurements.begin("million-present");
            var response = mcp.call("action", "{\"op\":\"present\"}");
            GameMeasurements.end();
            if (!response.has("awaitingPlayer") || !plan.ready())
                throw new AssertionError("Missing single confirmation " + response);
            ctx.waitFor(c -> probe.resident() > 0, 120);
            ctx.runOnClient(c -> {
                if (probe.resident() > 32768 || probe.loaded(new BlockPos(106, 106, 133)))
                    throw new AssertionError("Projection exceeded resident budget");
            });
            if (!mcp.call("section", "{\"from\":[106,106,133],\"to\":[106,106,133]}").toString().contains("gold_block"))
                throw new AssertionError("Missing far design cell");
            ctx.runOnClient(c -> plan.discard());
            ctx.waitFor(c -> probe.resident() == 0 && session.link().idle() && !anchors.hasLocks(), 240);
            if (files() > initial)
                throw new AssertionError("Temporary design survived discard");
            mcp.call("action", "{\"op\":\"claim\",\"regions\":" + ids + "}");
            var build = mcp.call("build", target);
            var approval = mcp.call("action", "{\"op\":\"present\"}");
            if (!approval.has("awaitingPlayer") || !plan.ready())
                throw new AssertionError("Cannot confirm " + approval);
            GameMeasurements.begin("million-apply");
            try {
                ctx.runOnClient(c -> plan.approve());
                ctx.waitFor(c -> !plan.hasDraft(), 1800);
                ctx.waitFor(c -> session.link().idle() && !anchors.hasLocks(), 4800);
            } finally {
                GameMeasurements.end();
            }
            var result = mcp.call("action", "{\"op\":\"status\",\"action\":" + build.get("action") + "}");
            if (result.get("changed").getAsInt() != 1157163 || result.get("skipped").getAsInt() != 0)
                throw new AssertionError("Incomplete physical build " + result);
            if (files() > initial)
                throw new AssertionError("Temporary design survived application");

        }
    }
}
