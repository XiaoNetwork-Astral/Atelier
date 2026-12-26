package me.bluefunny.atelier.port;

import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;

import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.Design;
import me.bluefunny.atelier.client.ui.FeedbackWindows;

/** Optional A/B run in the same world. Fixed camera, actual stream packets, no terrain changes. */
final class ProjectionProbe {
    private static final String ID = "projection-load-test";
    private final long[] samples = new long[4096];
    private int n;
    private int ticks;
    private long last;
    private boolean measuring;
    private int count;

    void frame() {
        if (measuring && n < samples.length) {
            long now = System.nanoTime();
            if (last != 0) {
                samples[n++] = now - last;
            }

            last = now;
        }
    }

    boolean tick(Minecraft client, Consumer<String> capture) {
        var session = AtelierClient.session();
        client.player.setXRot(0);
        client.player.setYRot(0);
        switch (++ticks) {
            case 1 -> {
                FeedbackWindows.dismissIntro(session);
                TestWorld.resume(client);
                client.options.enableVsync().set(false);
                client.options.framerateLimit().set(260);
                session.anchors().clear();
                session.design().automatic(false);
                session.design().projectionVisible(true);
            }

            case 20, 112, 196 -> {
                if (TestWorld.screen(client) != null) {
                    throw new AssertionError("A screen is covering the measured scene");
                }
                n = 0;
                last = 0;
                measuring = true;
            }

            case 80, 172, 256 -> {
                measuring = false;
                if (n < 2) {
                    throw new AssertionError("No display frames");
                }

                Arrays.sort(samples, 0, n);
                LoggerFactory.getLogger("AtelierProjection").info(
                        "Frame sample, cells {}, frames {}, median {} us, p95 {} us", count, n,
                        samples[n / 2] / 1000, samples[n * 95 / 100] / 1000);
                if (ticks != 256) {
                    capture.accept(ticks == 80 ? "empty" : "dense");
                }
            }

            case 82 -> install(session);
            case 174 -> {
                var end = new JsonObject();
                end.addProperty("dismiss", ID);
                sink(session).accept(end, session.design());
                count = 0;
            }

            case 258 -> {
                client.options.framerateLimit().set(40);
                return true;
            }
        }

        return false;
    }

    @SuppressWarnings("unchecked")
    private static BiConsumer<JsonObject, Design> sink(AtelierSession session) {
        try {
            var field = AtelierSession.class.getDeclaredField("renderer");
            field.setAccessible(true);
            return (BiConsumer<JsonObject, Design>) field.get(session);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    static void far(AtelierSession session, boolean show) {
        var render = sink(session);
        var event = new JsonObject();
        if (!show) {
            event.addProperty("dismiss", ID);
            render.accept(event, session.design());
            return;
        }

        event.addProperty("action", ID);
        event.addProperty("design", ID);
        event.addProperty("stream", 2L);
        event.addProperty("phase", "preview");
        event.add("heights", new JsonArray());
        render.accept(event, session.design());
        event.remove("heights");
        var mask = new BitSet(4096);
        mask.set(0, 4096);
        String full = Base64.getEncoder().encodeToString(mask.toByteArray());
        event.addProperty("coverage", full);

        for (int x = -4; x < 4; x++) {
            for (int y = 6; y < 14; y++) {
                if (x >= -1 && x <= 0 && y >= 9 && y <= 10) {
                    continue;
                }

                event.addProperty("section", SectionPos.asLong(x, y, 24));
                event.addProperty("removed", x < 0 ? full : "");
                render.accept(event, session.design());
            }
        }
    }

    private void install(AtelierSession session) {
        var render = sink(session);
        var event = new JsonObject();
        event.addProperty("action", ID);
        event.addProperty("design", ID);
        event.addProperty("stream", 1L);
        event.addProperty("phase", "preview");
        event.add("heights", new JsonArray());
        render.accept(event, session.design());
        event.remove("heights");
        event.addProperty("removed", "");

        for (int x = -3; x < 3; x++) {
            for (int y = 4; y < 16; y++) {
                for (int z = -1; z <= 1; z++) {
                    var mask = new BitSet(4096);
                    for (int i = 0; i < 4096; i++) {
                        int a = x * 16 + (i >>> 8);
                        int b = y * 16 + (i & 15) - 160;
                        int c = z * 16 + (i >>> 4 & 15);
                        // A central window and a mix of solid, slatted and perforated layers.
                        if ((Math.abs(a) > 6 || Math.abs(b) > 6)
                                && (Math.abs(a) > 31 || (c & 3) == 0 || (a + b + c & 7) < 2)) {
                            mask.set(i);
                        }
                    }

                    event.addProperty("section", SectionPos.asLong(x, y, z));
                    event.addProperty("coverage", Base64.getEncoder().encodeToString(mask.toByteArray()));
                    render.accept(event, session.design());
                    count += mask.cardinality();
                }
            }
        }
    }
}
