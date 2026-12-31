package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.protocol.ChatApi;

/** Standard API recovery and an optional live-provider test. */
final class ProviderTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProviderTest.class);
    private static final String PROMPT = """
            请用深色橡木木板，在我选的两个桥头上方一格之间，铺一条直的五格宽桥面，含两端，保留中间的金块。
            只做桥面，不加栏杆或装饰。检查桥下水面以上有六格净高，简要告诉我检查结果。
            """;

    private ProviderTest() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext world) {
        ApiRecoveryTest.run(context, world);
        var keyFile = System.getenv("ATELIER_TEST_DEEPSEEK_KEY_FILE");
        if (keyFile == null || keyFile.isBlank()) {
            return;
        }

        var session = AtelierClient.session();
        world.getServer().runOnServer(server -> RiverFixture.reset(server.overworld(), false));
        var provider = provider(Path.of(keyFile));
        try {
            var existing = context.computeOnClient(client -> {
                session.anchors().clear();
                session.anchors().add(RiverFixture.NORTH);
                session.anchors().add(RiverFixture.SOUTH);
                session.connectApi(provider);
                session.design().automatic(true);
                var list = new JsonObject();
                list.addProperty("op", "list");
                return session.link().call("atelier_action", list);
            });

            context.waitFor(client -> existing.isDone(), 40);
            int priorActions = existing.join().get("total").getAsInt();
            if (!context.computeOnClient(client -> session.send(PROMPT))) {
                throw new AssertionError("Live provider rejected the bridge request");
            }

            long start = System.nanoTime();
            for (int i = 0; i < 16_000 && context.computeOnClient(client -> session.stoppable()
                    || session.design().hasDraft() || !session.link().idle()); i++) {
                if (provider.calls() > 14 || System.nanoTime() - start > TimeUnit.MINUTES.toNanos(3)) {
                    throw new AssertionError("Live provider exceeded this test's request or time budget");
                }

                context.waitTick();
            }
            context.waitTicks(16);
            LOGGER.info("Atelier live API used {} requests, {} input tokens, {} output tokens",
                    provider.calls(), provider.inputTokens(), provider.outputTokens());
            var receipts = context.computeOnClient(client -> {
                var lastMessage = session.lines().reversed().stream().filter(line -> !line.event()).findFirst();
                if (session.stoppable() || session.design().hasDraft() || !session.link().idle()
                        || lastMessage.filter(line -> !line.player() && !line.text().isBlank()).isEmpty()
                        || !session.status().equals(provider.provider()) || provider.calls() == 0) {
                    throw new AssertionError("Incomplete provider turn: " + session.status());
                }

                var list = new JsonObject();
                list.addProperty("op", "list");
                return session.link().call("atelier_action", list);
            });
            context.waitFor(client -> receipts.isDone(), 30);
            var actions = receipts.join().getAsJsonArray("actions");
            int count = receipts.join().get("total").getAsInt() - priorActions;
            if (count <= 0) {
                throw new AssertionError("Live provider recorded no new bridge actions");
            }

            for (int i = Math.max(0, actions.size() - count); i < actions.size(); i++) {
                var action = actions.get(i).getAsJsonObject();
                LOGGER.info("Live action {} {} planned, {} processed, {} changed, {} conflicts in {}",
                        action.get("phase"), action.get("planned"), action.get("processed"),
                        action.get("changed"), action.get("skipped"), action.get("bounds"));
            }

            world.getServer().runOnServer(server -> {
                int deck = 0;
                for (var pos : BlockBox.of(new BlockPos(13, 80, 0), new BlockPos(17, 80, 16))) {
                    var state = server.overworld().getBlockState(pos);
                    if (pos.equals(RiverFixture.PROTECTED)) {
                        if (!state.is(Blocks.GOLD_BLOCK)) {
                            throw new AssertionError("Provider replaced the protected gold marker");
                        }
                    } else if (state.is(Blocks.DARK_OAK_PLANKS)) {
                        deck++;
                    } else {
                        LOGGER.info("Missing deck cell at {} had {}", pos, state);
                    }
                }

                if (deck != 84) {
                    throw new AssertionError("Provider deck had " + deck + " of 84 required planks");
                }
                for (int z = 0; z <= 16; z++) {
                    for (int x : new int[]{12, 18}) {
                        if (!server.overworld().getBlockState(new BlockPos(x, 80, z)).isAir()) {
                            throw new AssertionError("Deck exceeded the requested width at " + x + ",80," + z);
                        }
                    }
                }

                for (var pos : BlockBox.of(new BlockPos(11, 73, 3), new BlockPos(19, 78, 13))) {
                    if (!server.overworld().getBlockState(pos).isAir()) {
                        throw new AssertionError("Provider obstructed navigation at " + pos);
                    }
                }
            });
            LOGGER.info("Atelier live API built the complete five-wide deck and preserved the gold marker");
        } finally {
            context.runOnClient(client -> {
                session.disconnect();
                session.design().automatic(false);
            });
        }
    }

    static ChatApi creativeProvider() {
        String deepSeek = System.getenv("ATELIER_TEST_DEEPSEEK_KEY_FILE");
        String endpoint = System.getenv("ATELIER_TEST_API_ENDPOINT");
        String model = System.getenv("ATELIER_TEST_API_MODEL");
        String key = System.getenv("ATELIER_TEST_API_KEY");
        if (endpoint == null && model == null && key == null && deepSeek != null && !deepSeek.isBlank()) {
            return provider(Path.of(deepSeek));
        }

        if (deepSeek != null || endpoint == null || model == null || key == null) {
            throw new IllegalStateException("Choose one provider and supply its own test credentials");
        }
        return new ChatApi(URI.create(endpoint), model, key, false);
    }

    static ChatApi provider(Path keyFile) {
        try {
            return new ChatApi(URI.create("https://api.deepseek.com/chat/completions"), "deepseek-flash",
                    Files.readString(keyFile), false);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
