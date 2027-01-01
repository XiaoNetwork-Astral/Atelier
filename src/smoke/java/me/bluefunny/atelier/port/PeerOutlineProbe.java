package me.bluefunny.atelier.port;

import static me.bluefunny.atelier.port.PortChecks.BUILDER;
import static me.bluefunny.atelier.port.PortChecks.OBSERVER;
import static me.bluefunny.atelier.port.PortChecks.require;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.PeerOutlineActions;
import me.bluefunny.atelier.client.PeerOutlines.Outline;
import me.bluefunny.atelier.client.ui.PeerOutlineUiProbe;
import me.bluefunny.atelier.client.ui.SelectionTool;

/** Both actors use the loaded client. The files only fence actions and screenshots across processes. */
final class PeerOutlineProbe {
    private static final String PRIVATE_NAME = "Unshared outline name";
    private final boolean publishing;
    private int stage;
    private int waiting;
    private Anchors.Anchor anchor;
    private Outline seen;
    private int baseline;
    private int frameTicks;
    private CompletableFuture<Integer> frame;
    private CompletableFuture<Void> persistence;

    private enum Image {
        BASELINE,
        VISIBLE,
        HIDDEN
    }

    PeerOutlineProbe(boolean publishing) {
        this.publishing = publishing;
    }

    boolean tick(Minecraft client) {
        if (CinemaSite.reached("outline-finished")) {
            return true;
        }
        TestWorld.resume(client);
        int previous = stage;
        if (publishing) {
            publish();
        } else {
            observe(client);
        }
        if (previous != stage) {
            waiting = 0;
        } else if (++waiting > 800) {
            throw new AssertionError("Timed out at " + (publishing ? "builder" : "observer") + " outline stage "
                    + stage + ", frames=" + frameTicks + ", " + PeerOutlineActions.status());
        }
        return false;
    }

    private void publish() {
        var anchors = AtelierClient.session().anchors();
        switch (stage) {
            case 0 -> {
                if (!peer(OBSERVER, "baseline") || !PeerOutlineActions.ready()) {
                    return;
                }
                var bounds = PeerOutlineFixture.BOX;
                require(anchors.add(bounds.min()) && anchors.extend(bounds.max()), "Could not create peer selection");
                int id = anchors.lastId();
                require(anchors.rename(anchors.managed().size() - 1, PRIVATE_NAME), "Could not name peer selection");
                anchor = anchors.find(id);
                require(anchors.permission(anchor) == Anchors.Permission.WRITE && !anchors.persistent(anchor),
                        "Expected a new temporary writable selection");
            }
            case 1 -> {
                if (!peer(OBSERVER, "writable")) {
                    return;
                }
                require(outline() == null, "The publisher received its own peer outline");
                anchors.shown(anchor, false);
                signal("owner-hidden");
            }
            case 2 -> {
                if (!peer(OBSERVER, "owner-hide-observed")) {
                    return;
                }
                require(!anchors.shown(anchor), "The observer changed the owner's hide preference");
                anchors.shown(anchor, true);
                signal("owner-restored");
            }
            case 3 -> {
                if (!peer(OBSERVER, "viewer-hidden")) {
                    return;
                }
                require(anchors.shown(anchor), "The observer hid the owner's selection");
                signal("viewer-restore");
            }
            case 4 -> {
                if (!peer(OBSERVER, "viewer-restored")) {
                    return;
                }
                anchors.permission(anchor, Anchors.Permission.DENY);
                signal("deny-published");
            }
            case 5 -> {
                if (!peer(OBSERVER, "deny-observed")) {
                    return;
                }
                persistence = PeerOutlineActions.persist(anchor, true);
            }
            case 6 -> {
                if (!persistence.isDone()) {
                    return;
                }
                persistence.join();
                signal("persistent");
            }
            case 7 -> {
                if (!peer(OBSERVER, "persisted")) {
                    return;
                }
                persistence = PeerOutlineActions.persist(anchor, false);
            }
            case 8 -> {
                if (!persistence.isDone()) {
                    return;
                }
                persistence.join();
                persistence = null;
                signal("temporary");
            }
            case 9 -> {
                if (!peer(OBSERVER, "returned")) {
                    return;
                }
                anchors.remove(anchors.managed().indexOf(anchor));
            }
            default -> {
                return;
            }
        }
        stage++;
    }

    private void observe(Minecraft client) {
        switch (stage) {
            case 0 -> {
                if (!reached("station") || !PeerOutlineActions.ready()
                        || !client.player.blockPosition().equals(PeerOutlineFixture.STATION)
                        || !client.level.hasChunkAt(PeerOutlineFixture.BOX.min())
                        || !capture(client, "baseline", Image.BASELINE, () -> require(outline() == null,
                                "Expected no peer outline before publication"))) {
                    return;
                }
                signal("baseline");
            }
            case 1 -> {
                if (outline() == null || !capture(client, "writable", Image.VISIBLE, () -> {
                    seen = outline();
                    var source = client.player.connection.getPlayerInfo(BUILDER);
                    require(source != null && seen.owner().equals(source.getProfile().getId())
                            && BUILDER.equals(seen.creator()), "Wrong peer outline creator");
                    var eye = client.player.getEyePosition();
                    require(seen.bounds().aabb().clip(eye, eye.add(client.player.getViewVector(1).scale(32)))
                            .isPresent()
                            && SelectionTool.pointed(client) == null, "The aimed-at peer outline was selectable");
                    PeerOutlineUiProbe.verify(seen.owner(), seen.key());
                    checkView(client, true);
                })) {
                    return;
                }
                signal("writable");
            }
            case 2 -> {
                if (!peer(BUILDER, "owner-hidden") || !capture(client, "owner-hidden", Image.VISIBLE,
                        () -> checkView(client, true))) {
                    return;
                }
                signal("owner-hide-observed");
            }
            case 3 -> {
                if (!peer(BUILDER, "owner-restored") || !capture(client, "viewer-hidden", Image.HIDDEN, () -> {
                    AtelierClient.outlines().shown(seen, false);
                    checkView(client, false);
                })) {
                    return;
                }
                signal("viewer-hidden");
            }
            case 4 -> {
                if (!peer(BUILDER, "viewer-restore") || !capture(client, "viewer-restored", Image.VISIBLE, () -> {
                    AtelierClient.outlines().shown(seen, true);
                    checkView(client, true);
                })) {
                    return;
                }
                signal("viewer-restored");
            }
            case 5 -> {
                if (!reached("denied") || !capture(client, "denied", Image.VISIBLE, () -> checkView(client, true))) {
                    return;
                }
                signal("deny-observed");
            }
            case 6 -> {
                if (!peer(BUILDER, "persistent") || !capture(client, "persistent", Image.VISIBLE,
                        () -> checkView(client, true))) {
                    return;
                }
                checkView(client, true);
                signal("persisted");
            }
            case 7 -> {
                if (!peer(BUILDER, "temporary") || !capture(client, "temporary", Image.VISIBLE,
                        () -> checkView(client, true))) {
                    return;
                }
                checkView(client, true);
                signal("access-ready");
            }
            case 8 -> {
                if (!reached("read-revoked") || outline() != null
                        || !capture(client, "read-revoked", Image.HIDDEN, () -> checkTools(client))) {
                    return;
                }
                signal("access-hidden");
            }
            case 9 -> {
                if (!reached("read-restored") || outline() == null
                        || !capture(client, "read-restored", Image.VISIBLE, () -> checkView(client, true))) {
                    return;
                }
                signal("dimension-ready");
            }
            case 10 -> {
                if (client.level.dimension() != Level.END || !PeerOutlineActions.ready()) {
                    return;
                }
                require(outline() == null, "Peer outline leaked into a different dimension");
                signal("dimension-hidden");
            }
            case 11 -> {
                if (client.level.dimension() != Level.OVERWORLD || outline() == null
                        || !client.player.blockPosition().equals(PeerOutlineFixture.STATION)
                        || !client.level.hasChunkAt(PeerOutlineFixture.BOX.min())
                        || !capture(client, "dimension-returned", Image.VISIBLE, () -> checkView(client, true))) {
                    return;
                }
                signal("returned");
            }
            case 12 -> {
                if (outline() != null || !capture(client, "deleted", Image.HIDDEN, () -> checkTools(client))) {
                    return;
                }
                signal("deleted");
                LoggerFactory.getLogger("AtelierPeer").info("Atelier peer outline framebuffer checks passed");
            }
            default -> {
                return;
            }
        }
        stage++;
    }

    private static Outline outline() {
        return AtelierClient.outlines().entries().stream()
                .filter(entry -> entry.bounds().equals(PeerOutlineFixture.BOX))
                .findFirst().orElse(null);
    }

    private void checkView(Minecraft client, boolean shown) {
        var rows = AtelierClient.outlines().entries().stream().filter(entry -> entry.owner().equals(seen.owner())
                && entry.bounds().equals(seen.bounds())).toList();
        require(rows.size() == 1 && seen.equals(rows.getFirst()) && AtelierClient.outlines().shown(seen) == shown,
                "Peer outline identity or visibility changed: " + rows);
        checkTools(client);
    }

    private static void checkTools(Minecraft client) {
        var anchors = AtelierClient.session().anchors();
        var snapshot = anchors.snapshot(client);
        require(anchors.managed().isEmpty() && snapshot.getAsJsonArray("points").isEmpty()
                && !snapshot.toString().contains(PRIVATE_NAME), "Peer selection leaked into the observer's tools");
    }

    private boolean capture(Minecraft client, String phase, Image expected, Runnable prepare) {
        if (frameTicks++ == 0) {
            prepare.run();
        }
        if (frameTicks == 5) {
            var pending = new CompletableFuture<Integer>();
            frame = pending;
            TestWorld.capture(client, image -> {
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
                            int pixel = image.getPixelRGBA(x, y);
                            int red = pixel & 255;
                            int green = pixel >>> 8 & 255;
                            int blue = pixel >>> 16 & 255;
                            if (red > 165 && red - green > 37 && green - blue > 13) {
                                orange++;
                            }
                        }
                    }
                    var dir = Files.createDirectories(Path.of("verification"));
                    image.writeToFile(dir.resolve("atelier-peer-outline-" + phase + ".png"));
                    pending.complete(orange);
                } catch (IOException | RuntimeException | AssertionError failure) {
                    pending.completeExceptionally(failure);
                }
            });
        }
        if (frame == null || !frame.isDone()) {
            return false;
        }
        int pixels = frame.join();
        frame = null;
        frameTicks = 0;
        switch (expected) {
            case BASELINE -> baseline = pixels;
            case VISIBLE ->
                require(pixels >= baseline + 24, phase + " outline did not render: " + pixels + "/" + baseline);
            case HIDDEN ->
                require(pixels <= baseline + 8, phase + " outline still rendered: " + pixels + "/" + baseline);
        }
        return true;
    }

    private static boolean reached(String phase) {
        return CinemaSite.reached("outline-" + phase);
    }

    private static boolean peer(String role, String phase) {
        return CinemaSite.reached(Path.of("..", role).toString(), "outline-" + phase);
    }

    private static void signal(String phase) {
        CinemaSite.signal("outline-" + phase);
    }
}
