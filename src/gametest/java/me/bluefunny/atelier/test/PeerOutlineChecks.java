package me.bluefunny.atelier.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockBox;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.PeerOutlines.Outline;
import me.bluefunny.atelier.client.ui.PeerOutlineUiProbe;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.server.SelectionAccess;
import me.bluefunny.atelier.server.SelectionRestrictionChecks;

/** Only readiness crosses through marker files; the observer gets the region from its game connection. */
final class PeerOutlineChecks {
    private static final String PRIVATE_NAME = "Unshared outline name";
    private static final BlockBox BOX = BlockBox.of(new BlockPos(12, 113, 1), new BlockPos(17, 117, 5));
    private static final BlockPos STATION = new BlockPos(14, 112, -11);

    private PeerOutlineChecks() {
    }

    static void publish(ClientGameTestContext context, TestDedicatedServerContext server, PeerClient peer,
            Path folder) {
        var support = server.computeOnServer(game -> {
            var observer = game.getPlayerList().getPlayerByName("AtelierPeer");
            var level = game.overworld();
            var before = level.getBlockState(STATION.below());
            level.setBlock(STATION.below(), Blocks.GLASS.defaultBlockState(), 2);
            require(observer.teleportTo(level, 14.5, 112, -10.5, Set.of(), 0, -8, true),
                    "Could not position the outline observer");
            return before;
        });
        awaitPeer(context, peer, folder, "baseline");
        server.runOnServer(game -> SelectionRestrictionChecks.checkPersistence(
                game.getPlayerList().getPlayerByName("AtelierPeer"), STATION.above(4)));
        UUID owner = context.computeOnClient(client -> client.player.getUUID());
        var anchors = AtelierClient.session().anchors();
        var anchor = context.computeOnClient(client -> {
            require(anchors.add(BOX.min()) && anchors.extend(BOX.max()), "Could not create the writable selection");
            int id = anchors.lastId();
            require(anchors.rename(anchors.managed().size() - 1, PRIVATE_NAME), "Could not name the selection");
            var created = anchors.find(id);
            require(anchors.permission(created) == Anchors.Permission.WRITE && !anchors.persistent(created),
                    "Expected a temporary writable selection");
            return created;
        });
        awaitPeer(context, peer, folder, "writable");
        try (var tools = new StdioClient(context, peer.descriptor())) {
            require(tools.call("context", "{}").getAsJsonArray("points").isEmpty()
                    && tools.raw("action", PeerTest.claimArgs(anchor.id())).has("isError"),
                    "The observer could see or claim the peer selection through the tools");
        }
        context.runOnClient(client -> anchors.shown(anchor, false));
        signal(folder, "owner-hidden");
        awaitPeer(context, peer, folder, "owner-hide-observed");
        context.runOnClient(client -> {
            require(!anchors.shown(anchor), "Observer changed the owner's hide preference");
            anchors.shown(anchor, true);
        });
        signal(folder, "owner-restored");
        awaitPeer(context, peer, folder, "viewer-hidden");
        context.runOnClient(client -> require(anchors.shown(anchor), "Viewer hid the owner's selection"));
        signal(folder, "viewer-restore");
        awaitPeer(context, peer, folder, "viewer-restored");
        context.runOnClient(client -> anchors.permission(anchor, Anchors.Permission.DENY));
        await(context,
                () -> server.computeOnServer(game -> SelectionAccess.current(game.getPlayerList().getPlayer(owner))
                        .hiddenCell(BOX.min())),
                "Owner's DENY was not applied by the server");
        signal(folder, "denied");
        awaitPeer(context, peer, folder, "deny-observed");
        context.runOnClient(client -> anchors.remove(anchors.managed().indexOf(anchor)));
        awaitPeer(context, peer, folder, "deleted");
        server.runOnServer(game -> {
            game.getPlayerList().getPlayerByName("AtelierPeer").teleportTo(16.5, 80, -1.5);
            game.overworld().setBlock(STATION.below(), support, 2);
        });
    }

    static void observe(ClientGameTestContext context, Path folder) {
        context.waitFor(client -> client.player != null && client.player.blockPosition().equals(STATION), 400);
        int baseline = capture(context, folder, "baseline");
        signal(folder, "baseline");
        context.waitFor(client -> outline() != null, 240);
        var seen = context.computeOnClient(client -> {
            var entry = outline();
            require(entry != null && !client.player.getUUID().equals(entry.owner()), "Expected a foreign outline");
            var peer = client.getConnection().getPlayerInfo(entry.owner());
            require(peer != null && peer.getProfile().getName().equals(entry.creator()), "Wrong outline creator");
            require(AtelierClient.outlines().shown(entry), "Peer outline was hidden by default");
            var eye = client.player.getEyePosition();
            require(entry.bounds().aabb().clip(eye, eye.add(client.player.getViewVector(1).scale(32))).isPresent()
                    && SelectionTool.pointed(client) == null, "The aimed-at peer outline was selectable");
            PeerOutlineUiProbe.verify(entry.owner(), entry.key());
            checkView(entry, true);
            return entry;
        });
        visible(capture(context, folder, "writable"), baseline, "writable");
        signal(folder, "writable");
        await(context, () -> reached(folder, "owner-hidden"), "Owner did not hide the selection");
        context.runOnClient(client -> checkView(seen, true));
        visible(capture(context, folder, "owner-hidden"), baseline, "owner-hidden");
        signal(folder, "owner-hide-observed");
        await(context, () -> reached(folder, "owner-restored"), "Owner did not restore the selection");
        context.runOnClient(client -> {
            AtelierClient.outlines().shown(seen, false);
            checkView(seen, false);
        });
        hidden(capture(context, folder, "viewer-hidden"), baseline, "viewer-hidden");
        signal(folder, "viewer-hidden");
        await(context, () -> reached(folder, "viewer-restore"), "Owner did not check the viewer hide");
        context.runOnClient(client -> {
            AtelierClient.outlines().shown(seen, true);
            checkView(seen, true);
        });
        visible(capture(context, folder, "viewer-restored"), baseline, "viewer-restored");
        signal(folder, "viewer-restored");
        await(context, () -> reached(folder, "denied"), "Owner did not set DENY");
        context.runOnClient(client -> {
            checkView(seen, true);
            var clientContext = AtelierClient.session().anchors().snapshot(client);
            require(clientContext.getAsJsonArray("points").isEmpty()
                    && !clientContext.toString().contains(PRIVATE_NAME),
                    "The DENY selection leaked to the observer's selection tools");
        });
        visible(capture(context, folder, "denied"), baseline, "denied");
        signal(folder, "deny-observed");
        context.waitFor(client -> outline() == null, 240);
        hidden(capture(context, folder, "deleted"), baseline, "deleted");
        signal(folder, "deleted");
    }

    private static Outline outline() {
        return AtelierClient.outlines().entries().stream().filter(entry -> entry.bounds().equals(BOX)).findFirst()
                .orElse(null);
    }

    private static void checkView(Outline seen, boolean shown) {
        require(AtelierClient.outlines().entries().equals(List.of(seen))
                && AtelierClient.outlines().shown(seen) == shown
                && AtelierClient.session().anchors().managed().isEmpty(),
                "Wrong peer outline visibility or leaked editable selection");
    }

    private static int capture(ClientGameTestContext context, Path folder, String phase) {
        context.waitTicks(4);
        var captured = new CompletableFuture<Integer>();
        context.runOnClient(client -> Screenshot.takeScreenshot(client.getMainRenderTarget(), image -> {
            try (image) {
                // The fixed camera frames the box in the center third. The player arm can appear mid-sample.
                int width = image.getWidth();
                int height = image.getHeight();
                int left = width / 3;
                int right = 2 * width / 3;
                int bottom = 2 * height / 3;
                int orange = 0;
                for (int y = height / 3; y < bottom; y++) {
                    for (int x = left; x < right; x++) {
                        int pixel = image.getPixel(x, y);
                        int red = pixel >>> 16 & 255;
                        int green = pixel >>> 8 & 255;
                        int blue = pixel & 255;
                        if (red > 165 && red - green > 37 && green - blue > 13) {
                            orange++;
                        }
                    }
                }
                var screenshots = Files.createDirectories(folder.resolve("verification"));
                image.writeToFile(screenshots.resolve("atelier-peer-outline-" + phase + ".png"));
                captured.complete(orange);
            } catch (IOException | RuntimeException | AssertionError error) {
                captured.completeExceptionally(error);
            }
        }));
        context.waitFor(client -> captured.isDone(), 120);
        return captured.join();
    }

    private static void visible(int pixels, int baseline, String phase) {
        require(pixels >= baseline + 24, phase + " outline did not render: " + pixels + " vs " + baseline);
    }

    private static void hidden(int pixels, int baseline, String phase) {
        require(pixels <= baseline + 8, phase + " outline still rendered: " + pixels + " vs " + baseline);
    }

    private static void awaitPeer(ClientGameTestContext context, PeerClient peer, Path folder, String phase) {
        await(context, () -> {
            require(peer.isAlive(), "Outline observer exited during " + phase + ". See " + folder.resolve("peer.log"));
            return reached(folder, phase);
        }, "Outline observer did not reach " + phase);
    }

    private static void await(ClientGameTestContext context, BooleanSupplier ready, String failure) {
        for (int ticks = 0; ticks < 400; ticks++) {
            if (ready.getAsBoolean()) {
                return;
            }
            context.waitTick();
        }
        throw new AssertionError(failure);
    }

    private static boolean reached(Path folder, String phase) {
        return Files.isRegularFile(folder.resolve("outline-" + phase));
    }

    private static void signal(Path folder, String phase) {
        try {
            Files.createFile(folder.resolve("outline-" + phase));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new AssertionError(reason);
        }
    }
}
