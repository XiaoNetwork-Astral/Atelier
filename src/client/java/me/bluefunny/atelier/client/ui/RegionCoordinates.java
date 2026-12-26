package me.bluefunny.atelier.client.ui;

import java.util.Arrays;
import java.util.List;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import me.bluefunny.atelier.client.Anchors;

public final class RegionCoordinates {
    private static final int[] COLORS = {0xffff9292, 0xff86edae, 0xff82c5ff};

    public static Component point(BlockPos pos) {
        return Component.empty().append(Component.literal("" + pos.getX()).withColor(COLORS[0] & 0xffffff))
                .append(Component.literal(" " + pos.getY()).withColor(COLORS[1] & 0xffffff))
                .append(Component.literal(" " + pos.getZ()).withColor(COLORS[2] & 0xffffff));
    }

    private final int[] columns = new int[6];

    RegionCoordinates(Font font, List<Anchors.Anchor> entries) {
        for (var a : entries) {
            measure(font, a.from(), a.to());
        }
    }

    RegionCoordinates() {
    }

    void measure(Font font, BlockPos p, BlockPos q) {
        var values = coordinates(p, q);
        for (int i = 0; i < 6; i++) {
            columns[i] = Math.max(columns[i], font.width(values[i]));
        }
    }

    private static String[] coordinates(BlockPos p, BlockPos q) {
        return new String[]{"" + p.getX(), "" + p.getY(), "" + p.getZ(), "" + q.getX(), "" + q.getY(), "" + q.getZ()};
    }

    void draw(GuiGraphics g, Font font, Anchors.Anchor a, int left, int top, int width, float opacity) {
        draw(g, font, a.from(), a.to(), left, top, width, opacity);
    }

    void draw(GuiGraphics g, Font font, BlockPos p, BlockPos q, int left, int top, int width, float opacity) {
        int gap = 5;
        int arrow = font.width("→") + 10;
        int size = Arrays.stream(columns).sum() + gap * 4 + arrow;
        float scale = Math.min(1f, width / (float) size);
        g.pose().pushPose();
        g.pose().translate(left, top, 0);
        g.pose().scale(scale, scale, 1);
        var values = coordinates(p, q);
        int pos = 0;

        for (int i = 0; i < 6; i++) {
            if (i == 3) {
                g.drawString(font, "→", pos + 5, 0, Panel.alpha(Panel.MUTED, opacity), false);
                pos += arrow;
            } else if (i != 0) {
                pos += gap;
            }

            pos += columns[i];
            g.drawString(font, values[i], pos - font.width(values[i]), 0, Panel.alpha(COLORS[i % 3], opacity), false);
        }
        g.pose().popPose();
    }
}
