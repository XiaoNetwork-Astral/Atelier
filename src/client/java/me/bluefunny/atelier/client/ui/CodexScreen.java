package me.bluefunny.atelier.client.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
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

    static void warning(GuiGraphics g, Font font, String hint, int x, int y, int width, float opacity) {
        if (hint.isEmpty() || width <= 0)
            return;
        var text = Component.translatable(hint);
        float scale = Math.min(.86f, width / (float) Math.max(1, font.width(text)));
        g.pose().pushMatrix();
        g.pose().translate(x, y).scale(scale);
        g.drawString(font, text, 0, 0, Panel.alpha(0xffffb866, opacity), false);
        g.pose().popMatrix();
    }

    static void allowance(GuiGraphics g, Font font, List<AccountQuota.Window> windows, int cx, int cy,
            int mx, int my, float opacity, boolean interactive) {
        if (windows.isEmpty())
            return;
        var tooltip = Component.empty();
        for (int i = 0; i < windows.size(); i++) {
            var window = windows.get(i);
            int radius = i == 0 ? 6 : 3;
            double threshold = window.remaining() * Math.PI / 50;
            int fill = Panel.alpha(i == 0 ? Panel.AQUA : Panel.GREEN, opacity);
            int empty = Panel.alpha(0xff38505d, opacity);
            for (int dx = -radius; dx <= radius; dx++)
                for (int dy = -radius; dy <= radius; dy++) {
                    int square = dx * dx + dy * dy;
                    if (square > radius * radius + radius || square < (radius - 1) * (radius - 1))
                        continue;
                    double angle = Math.atan2(dx, -dy);
                    if (angle < 0)
                        angle += 2 * Math.PI;
                    g.fill(cx + dx, cy + dy, cx + dx + 1, cy + dy + 1, angle < threshold ? fill : empty);
                }
            int minutes = window.minutes();
            var period = minutes == 10080
                    ? Component.translatable("atelier.quota.week")
                    : minutes % 1440 == 0
                            ? Component.translatable("atelier.quota.days", minutes / 1440)
                            : minutes % 60 == 0
                                    ? Component.translatable("atelier.quota.hours", minutes / 60)
                                    : Component.translatable("atelier.quota.minutes", minutes);
            if (i > 0)
                tooltip.append("\n");
            tooltip.append(Component.translatable("atelier.quota.remaining", period, window.remaining()));
        }
        if (interactive && Math.abs(mx - cx) <= 7 && Math.abs(my - cy) <= 7)
            g.setTooltipForNextFrame(font, tooltip, mx, my);
    }
}
