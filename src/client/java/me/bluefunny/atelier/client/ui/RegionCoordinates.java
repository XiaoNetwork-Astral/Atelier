package me.bluefunny.atelier.client.ui;

import java.util.Arrays;
import java.util.List;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;

public final class RegionCoordinates {
    private static final String[] LABELS = {"X:", "Y:", "Z:"};
    private static final int[] COLORS = {0xffff9292, 0xff86edae, 0xff82c5ff};
    public static Component point(BlockPos pos) {
        return Component.empty().append(Component.literal(LABELS[0] + pos.getX()).withColor(COLORS[0] & 0xffffff))
                .append(Component.literal("  " + LABELS[1] + pos.getY()).withColor(COLORS[1] & 0xffffff))
                .append(Component.literal("  " + LABELS[2] + pos.getZ()).withColor(COLORS[2] & 0xffffff));
    }

    private final int[] columns = new int[6];

    RegionCoordinates(Font font, List<Anchors.Anchor> entries) {
        for (var a : entries) {
            var values = coordinates(a);
            for (int i = 0; i < 6; i++)
                columns[i] = Math.max(columns[i], font.width(values[i]));
        }
    }

    private static String[] coordinates(Anchors.Anchor a) {
        var p = a.from();
        var q = a.to();
        return new String[]{"" + p.getX(), "" + p.getY(), "" + p.getZ(), "" + q.getX(), "" + q.getY(), "" + q.getZ()};
    }

    void draw(GuiGraphics g, Font font, Anchors.Anchor a, int left, int top, int width, float opacity) {
        int gap = 5, arrow = font.width("→") + 10;
        int label = Arrays.stream(LABELS).mapToInt(font::width).max().orElseThrow() + 2;
        int size = Arrays.stream(columns).sum() + gap * 4 + arrow + 6 * label;
        float scale = Math.min(1f, width / (float) size);
        g.pose().pushMatrix();
        g.pose().translate(left, top).scale(scale);
        var values = coordinates(a);
        int pos = 0;
        for (int i = 0; i < 6; i++) {
            if (i == 3) {
                g.drawString(font, "→", pos + 5, 0, Panel.alpha(Panel.MUTED, opacity), false);
                pos += arrow;
            } else if (i != 0)
                pos += gap;
            g.drawString(font, LABELS[i % 3], pos, 0, Panel.alpha(COLORS[i % 3], opacity), false);
            pos += label + columns[i];
            g.drawString(font, values[i], pos - font.width(values[i]), 0, Panel.alpha(COLORS[i % 3], opacity), false);
        }
        g.pose().popMatrix();
    }
}
