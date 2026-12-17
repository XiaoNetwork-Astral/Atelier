package dev.axiomatelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import dev.axiomatelier.client.AxiomAtelierClient;

/** An explicit, synthetic handoff from a stdio client to a fresh text-only provider. */
final class LiveResumeTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(LiveResumeTest.class);
    private static final BlockPos MANUAL = new BlockPos(16, 80, 5);

    private LiveResumeTest() {
    }

    static void prepare(ClientGameTestContext context, TestServerContext world) {
        var session = AxiomAtelierClient.session();
        var path = context.computeOnClient(client -> {
            try {
                session.connectMcp();
                return session.descriptor().toAbsolutePath();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        try (var mcp = new StdioClient(context, path)) {
            mcp.call("project", """
                    {"op":"put","kind":"goal","name":"河岸步道","state":"active",
                     "note":"云杉木板桥面，总宽五格。中线从北岸 [15,80,0] 到南岸 [15,80,16]，含两端。只铺桥面。"}
                    """);
            var deck = mcp.call("build", """
                    {"label":"北半桥","parts":[{"from":[15,80,0],"to":[15,80,8],"width":5,"block":"spruce_planks"}]}
                    """);
            var result = mcp.call("action",
                    "{\"op\":\"wait\",\"action\":\"" + deck.get("action").getAsString() + "\"}");
            require(result.get("changed").getAsInt() == 45, "Synthetic handoff did not prepare the north span");
            mcp.call("project", """
                    {"op":"put","kind":"joint","name":"桥中线","state":"ready",
                     "note":"北半桥到 [15,80,8] 已完工，衔接时沿用中心线和标高。"}
                    """);
            mcp.call("project", """
                    {"op":"put","kind":"task","name":"南半桥","state":"pending",
                     "note":"南半桥尚未铺设，接到南岸，保留金块和玩家新修改的绿宝石块。"}
                    """);
            world.runOnServer(
                    server -> server.overworld().setBlock(MANUAL, Blocks.EMERALD_BLOCK.defaultBlockState(), 2));
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
    }

    static void run(ClientGameTestContext context, TestServerContext world) {
        var session = AxiomAtelierClient.session();
        String path = System.getenv("ATELIER_TEST_DEEPSEEK_KEY_FILE");
        require(path != null && !path.isBlank(), "The optional provider test needs a local key file");
        var provider = ProviderTest.provider(Path.of(path));
        try {
            context.runOnClient(client -> {
                require(session.lines().isEmpty() && session.anchors().all().isEmpty(), "Old chat or points leaked");
                session.connectApi(provider);
                session.send("接着当前工程把桥面铺完，保留我改的地方和金块。只补缺口，最后检查一遍。");
            });
            long start = System.nanoTime();
            while (context.computeOnClient(client -> session.busy())) {
                require(provider.calls() <= 14 && System.nanoTime() - start < TimeUnit.MINUTES.toNanos(3),
                        "Handoff exceeded the test budget");
                context.waitTick();
            }
            context.waitTicks(10);
            var result = context.computeOnClient(client -> {
                var args = new JsonObject();
                args.addProperty("op", "list");
                return session.link().call("atelier_action", args);
            });
            context.waitFor(client -> result.isDone(), 60);
            int changed = 0;
            for (var item : result.join().getAsJsonArray("actions")) {
                changed += item.getAsJsonObject().get("changed").getAsInt();
            }
            LOGGER.info("Atelier live handoff used {} requests, {} input and {} output tokens, {} changed blocks",
                    provider.calls(), provider.inputTokens(), provider.outputTokens(), changed);
            require(changed == 39, "Fresh model did not fill exactly the remaining 39 cells");
            world.runOnServer(server -> {
                for (var pos : BlockBox.of(new BlockPos(12, 80, 0), new BlockPos(18, 80, 16))) {
                    var expected = pos.equals(MANUAL)
                            ? Blocks.EMERALD_BLOCK
                            : pos.equals(RiverFixture.PROTECTED)
                                    ? Blocks.GOLD_BLOCK
                                    : pos.getX() == 12 || pos.getX() == 18 ? Blocks.AIR : Blocks.SPRUCE_PLANKS;
                    require(server.overworld().getBlockState(pos).is(expected), "Unexpected result at " + pos);
                }
            });
            LOGGER.info("Fresh text-only provider connected both banks and kept both markers");
        } finally {
            context.runOnClient(client -> session.disconnect());
        }
    }

    private static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
