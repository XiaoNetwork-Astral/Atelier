package me.bluefunny.atelier.port;

import java.util.function.Consumer;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.DistantView;
import me.bluefunny.atelier.client.ui.FeedbackWindows;

/** First-person comparison with and without the actual border and grid. */
final class GridProbe {
    private int ticks;

    boolean tick(Minecraft client, Consumer<String> capture) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        client.player.setXRot(0);
        client.player.setYRot(0);
        int step = ticks++;
        if (step >= 108) {
            return distant(client, capture, step - 108);
        }

        boolean sword = step >= 54;
        String prefix = sword ? "sword" : "hand";
        switch (step % 54) {
            case 0 -> {
                FeedbackWindows.dismissIntro(session);
                TestWorld.resume(client);
                anchors.clear();
                FeedbackWindows.through(session, false);
                if (!sword) {
                    wall(client, true);
                }

                if (sword) {
                    var server = client.getSingleplayerServer();
                    server.execute(() -> server.getPlayerList().getPlayers().getFirst()
                            .setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_SWORD)));
                }
            }

            case 24 -> {
                if (TestWorld.screen(client) != null || client.player.getMainHandItem().is(Items.IRON_SWORD) != sword) {
                    throw new AssertionError("Unexpected first-person scene");
                }
                capture.accept(prefix + "-bare");
            }

            case 26 -> {
                var pos = client.player.blockPosition();
                if (!anchors.add(pos.offset(-50, -30, -2)) || !anchors.extend(pos.offset(50, 32, 28))) {
                    throw new AssertionError("Could not create surrounding selection");
                }
            }

            case 39 -> capture.accept(prefix + "-depth");
            case 41 -> FeedbackWindows.through(session, true);
            case 50 -> capture.accept(prefix + "-through");
            case 53 -> {
                anchors.clear();
                FeedbackWindows.through(session, false);
                if (sword) {
                    wall(client, false);
                    return !Boolean.getBoolean("atelier.farProbe");
                }
            }
        }

        return false;
    }

    private static void wall(Minecraft client, boolean place) {
        var server = client.getSingleplayerServer();
        var base = client.player.blockPosition();
        server.execute(() -> {
            for (var at : BlockPos.betweenClosed(base.offset(1, -2, 8), base.offset(6, 5, 8))) {
                server.overworld().setBlockAndUpdate(at, (place ? Blocks.STONE : Blocks.AIR).defaultBlockState());
            }
        });
    }

    private static boolean distant(Minecraft client, Consumer<String> capture, int step) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        switch (step) {
            case 1 -> {
                session.design().automatic(false);
                session.design().projectionVisible(true);
                var pos = client.player.blockPosition();
                if (!anchors.add(pos.offset(-91, -90, 392)) || !anchors.extend(pos.offset(91, 90, 482))) {
                    throw new AssertionError("Could not create distant selection");
                }

                ProjectionProbe.far(session, true);
                LoggerFactory.getLogger("AtelierProjection").info(
                        "Distant view: vanilla {} chunks, overview {} blocks",
                        client.options.renderDistance().get(),
                        DistantView.overview());
            }

            case 24 -> capture.accept("distant");
            case 26 -> anchors.clear();
            case 36 -> capture.accept("distant-preview");
            case 38 -> {
                ProjectionProbe.far(session, false);
                anchors.clear();
                return true;
            }
        }

        return false;
    }
}
