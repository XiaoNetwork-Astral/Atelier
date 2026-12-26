package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.protocol.AccountQuota;
import me.bluefunny.atelier.protocol.CodexSocket;

/** Managed connection settings and model-usage hints shared by both selectors. */
final class CodexScreen {
    private CodexScreen() {
    }

    static CompletableFuture<String> connect(AtelierSession session, String thread, Path path) throws IOException {
        return session.connectCodex(CodexSocket.LOCAL, thread, path);
    }

    static List<Component> images() {
        return List.of(Component.translatable("atelier.api.vision_auto"),
                Component.translatable("atelier.api.vision_on"),
                Component.translatable("atelier.api.vision_off"));
    }

    static void warnings(GuiGraphicsExtractor g, Font font, String effort, String speed, int x, int y, int width,
            float opacity) {
        warning(g, font, effort, x, y, width, opacity);
        warning(g, font, speed, x, y + (effort.isEmpty() ? 0 : 11), width, opacity);
    }

    private static void warning(GuiGraphicsExtractor g, Font font, String hint, int x, int y, int width,
            float opacity) {
        if (hint.isEmpty() || width <= 0) {
            return;
        }

        var text = Component.translatable(hint);
        float scale = Math.min(1f, width / (float) Math.max(1, font.width(text)));
        g.pose().pushMatrix();
        g.pose().translate(x, y).scale(scale);
        g.text(font, text, 0, 0, Panel.alpha(0xffffb866, opacity), false);
        g.pose().popMatrix();
    }

    private static final int HOURS = 300;
    private static final int WEEK = 10080;
    private static final int[] COLORS = {0xff91e7ed, 0xff96e4b8};

    record Pixel(int dx, int dy, int threshold) {
    }

    static final List<List<Pixel>> ARCS = List.of(arc(7), arc(4));

    private static List<Pixel> arc(int radius) {
        var pixels = new ArrayList<Pixel>();
        // The header center lies between pixels. Map the two sides of twelve o'clock to 0 and 99.
        double first = Math.atan2(.5, radius - .5);
        for (int dx = -radius; dx < radius; dx++) {
            for (int dy = -radius; dy < radius; dy++) {
                double x = dx + .5;
                double y = dy + .5;
                double distance = Math.hypot(x, y);
                if (distance > radius || distance < radius - 1.5) {
                    continue;
                }

                double angle = Math.atan2(x, -y);
                if (angle < 0) {
                    angle += 2 * Math.PI;
                }
                int threshold = (int) Math.round(99 * (angle - first) / (2 * (Math.PI - first)));
                pixels.add(new Pixel(dx, dy, threshold));
            }
        }

        return List.copyOf(pixels);
    }

    private static AccountQuota.Window period(List<AccountQuota.Window> windows, int slot) {
        // Keep the two indicators in place even if only the weekly window was reported.
        int minutes = slot == 0 ? HOURS : WEEK;
        for (var value : windows) {
            if (value.minutes() == minutes) {
                return value;
            }
        }

        boolean normal = windows.stream().anyMatch(w -> w.minutes() == HOURS || w.minutes() == WEEK);
        for (int i = 0; i < windows.size(); i++) {
            var value = windows.get(i);
            if (value.minutes() != HOURS && value.minutes() != WEEK && (normal || i == slot)) {
                return value;
            }
        }

        return new AccountQuota.Window(minutes, -1, 0);
    }

    static void allowance(GuiGraphicsExtractor g, List<AccountQuota.Window> windows, int cx, int cy, float opacity) {
        for (int i = 0; i < 2; i++) {
            int remaining = period(windows, i).remaining();
            int fill = Panel.alpha(COLORS[i], opacity);
            int empty = Panel.alpha(remaining < 0 ? 0xff2c3a43 : 0xff425c69, opacity);
            for (var pixel : ARCS.get(i)) {
                int x = cx + pixel.dx();
                int y = cy + pixel.dy();
                g.fill(x, y, x + 1, y + 1, pixel.threshold() < remaining ? fill : empty);
            }
        }

        int color = Panel.alpha(0xffc3d1d6, opacity);
        g.fill(cx - 1, cy - 1, cx + 1, cy + 1, color);
    }

    static Component remaining(List<AccountQuota.Window> windows, int slot) {
        var window = period(windows, slot);
        int minutes = window.minutes();
        var period = minutes == WEEK
                ? Component.translatable("atelier.quota.week")
                : minutes % 1440 == 0
                        ? Component.translatable("atelier.quota.days", minutes / 1440)
                        : minutes % 60 == 0
                                ? Component.translatable("atelier.quota.hours", minutes / 60)
                                : Component.translatable("atelier.quota.minutes", minutes);
        return window.remaining() < 0
                ? Component.translatable("atelier.quota.unknown", period)
                : Component.translatable("atelier.quota.remaining", period, window.remaining());
    }

    static void allowanceTooltip(GuiGraphicsExtractor g, Font font, List<AccountQuota.Window> windows,
            int cx, int cy, int mx, int my) {
        if (Math.abs(mx - cx) > 10 || Math.abs(my - cy) > 11) {
            return;
        }

        var lines = List.of(remaining(windows, 0), remaining(windows, 1));
        int w = Math.max(font.width(lines.get(0)), font.width(lines.get(1))) + 27;
        int x = Math.clamp(cx - w / 2, 3, Math.max(3, g.guiWidth() - w - 3));
        int y = cy >= 54 ? cy - 51 : cy + 15;
        g.nextStratum();
        round(g, x, y, w, 36, 0xff56585c);
        round(g, x + 1, y + 1, w - 2, 34, 0xff282a2d);

        for (int i = 0; i < 2; i++) {
            int row = y + 7 + i * 14;
            g.fill(x + 9, row + 2, x + 13, row + 6, COLORS[i]);
            g.text(font, lines.get(i), x + 18, row, 0xfff8f8f8, false);
        }
    }

    private static void round(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x + 5, y, x + w - 5, y + h, color);
        g.fill(x + 3, y + 1, x + w - 3, y + h - 1, color);
        g.fill(x + 2, y + 2, x + w - 2, y + h - 2, color);
        g.fill(x + 1, y + 3, x + w - 1, y + h - 3, color);
        g.fill(x, y + 5, x + w, y + h - 5, color);
    }
}
