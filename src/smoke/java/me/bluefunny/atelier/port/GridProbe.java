package me.bluefunny.atelier.port;

import java.util.function.Consumer;

import com.moulberry.axiom.buildertools.BuilderToolManager;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.preview.DistantView;
import me.bluefunny.atelier.client.ui.FeedbackWindows;
import me.bluefunny.atelier.client.ui.SelectionTool;

/** First-person comparison with and without the actual border and grid. */
final class GridProbe {
    private static final String[] ANGLES = {"single-west", "single-east", "single-still",
            "intersect-left", "intersect-right", "touch-left", "touch-right", "touch-still"};
    private static final int VIEW_TICKS = 6;
    private int ticks;
    private Vec3 home;
    private BlockPos base;
    private boolean toolActive;

    boolean tick(Minecraft client, Consumer<String> capture) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        int step = ticks++;
        int motion = step - 108;
        int duration = ANGLES.length * VIEW_TICKS;
        if (motion >= 0 && motion < duration) {
            stability(client, capture, motion);
            return false;
        }
        client.player.setXRot(0);
        client.player.setYRot(0);
        if (motion >= duration) {
            if (motion == duration) {
                anchors.clear();
                client.player.setPos(home.x, home.y, home.z);
                BuilderToolManager.setToolSlotActive(toolActive, false);
                FeedbackWindows.through(session, false);
            }
            return !Boolean.getBoolean("atelier.farProbe") || distant(client, capture, motion - duration);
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
                }
            }
        }

        return false;
    }

    private void stability(Minecraft client, Consumer<String> capture, int step) {
        var session = AtelierClient.session();
        var anchors = session.anchors();
        int view = step / VIEW_TICKS;
        int tick = step % VIEW_TICKS;
        if (step == 0) {
            home = client.player.position();
            base = client.player.blockPosition();
            toolActive = BuilderToolManager.isToolSlotActive();
            BuilderToolManager.setToolSlotActive(false, false);
            FeedbackWindows.through(session, true);
        }
        double x = base.getX() + (view == 0 ? -.04 : view < 5 ? .04 : 0);
        if (tick == 0 && view != 2 && view != 7) {
            switch (view) {
                case 0 -> select(anchors, base.offset(-20, -2, 3), base.offset(19, 7, 52));
                case 3 -> {
                    anchors.clear();
                    select(anchors, base.offset(-12, -2, -2), base.offset(5, 5, 5));
                    select(anchors, base.offset(-5, -3, -3), base.offset(12, 7, 9));
                }
                case 5 -> {
                    anchors.clear();
                    select(anchors, base.offset(-10, -2, 3), base.offset(-1, 6, 19));
                    select(anchors, base.offset(0, -2, 3), base.offset(9, 6, 19));
                }
                default -> {
                }
            }
            client.player.setPos(x, home.y, home.z);
            client.player.setDeltaMovement(Vec3.ZERO);
            client.player.setXRot(0);
            client.player.setYRot(view < 3 ? 0 : view == 3 || view == 5 ? .8f : -.8f);
        }
        if (tick == VIEW_TICKS - 2) {
            int index = view >= 6 ? 1 : 0;
            var entries = anchors.entries();
            if (Math.abs(client.player.getX() - x) > .001 || entries.size() != (view < 3 ? 1 : 2)
                    || !entries.get(index).equals(SelectionTool.pointed(client))) {
                throw new AssertionError("Unexpected reachable target in grid-" + ANGLES[view]);
            }
            capture.accept("grid-" + ANGLES[view]);
        }
    }

    private static void select(Anchors anchors, BlockPos from, BlockPos to) {
        if (!anchors.add(from) || !anchors.extend(to)) {
            throw new AssertionError("Could not create grid selection " + from + " to " + to);
        }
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
