package me.bluefunny.atelier.client.ui;

import java.util.List;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockBox;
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

    record Adjustment(Component before, Component after, int span) {

        static final int HEIGHT = 28;

        Adjustment(Font font, BlockBox before, BlockBox after) {
            this(font, label("atelier.team.resize.before", before), label("atelier.team.resize.after", after));
        }

        private Adjustment(Font font, Component before, Component after) {
            this(before, after, Math.max(font.width(before), font.width(after)));
        }

        private static Component label(String key, BlockBox bounds) {
            return Component.translatable(key, point(bounds.min()), point(bounds.max()));
        }

        void draw(GuiGraphics g, Font font, int x, int y, int width, float opacity) {
            if (width <= 0) {
                return;
            }
            float scale = Math.min(1f, width / (float) span);
            int color = Panel.alpha(Panel.MUTED, opacity);
            g.pose().pushPose();
            g.pose().translate(x, y, 0);
            g.pose().scale(scale, scale, 1);
            g.drawString(font, before, 0, 0, color, false);
            g.drawString(font, after, 0, 13, color, false);
            g.pose().popPose();
        }
    }

    private static final int GAP = 5;
    private final int[] columns = new int[6];
    private int digits;

    int span(Font font) {
        return span(font.width("→") + 2 * GAP);
    }

    private int span(int arrow) {
        return digits + GAP * 4 + arrow;
    }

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
            int width = font.width(values[i]);
            if (width > columns[i]) {
                digits += width - columns[i];
                columns[i] = width;
            }
        }
    }

    private static String[] coordinates(BlockPos p, BlockPos q) {
        return new String[]{"" + p.getX(), "" + p.getY(), "" + p.getZ(), "" + q.getX(), "" + q.getY(), "" + q.getZ()};
    }

    void draw(GuiGraphics g, Font font, Anchors.Anchor a, int left, int top, int width, float opacity) {
        draw(g, font, a.from(), a.to(), left, top, width, opacity);
    }

    void draw(GuiGraphics g, Font font, BlockPos p, BlockPos q, int left, int top, int width, float opacity) {
        int arrow = font.width("→") + 2 * GAP;
        float scale = Math.min(1f, width / (float) span(arrow));
        g.pose().pushPose();
        g.pose().translate(left, top, 0);
        g.pose().scale(scale, scale, 1);
        var values = coordinates(p, q);
        int pos = 0;

        for (int i = 0; i < 6; i++) {
            if (i == 3) {
                g.drawString(font, "→", pos + GAP, 0, Panel.alpha(Panel.MUTED, opacity), false);
                pos += arrow;
            } else if (i != 0) {
                pos += GAP;
            }

            pos += columns[i];
            g.drawString(font, values[i], pos - font.width(values[i]), 0, Panel.alpha(COLORS[i % 3], opacity), false);
        }
        g.pose().popPose();
    }
}
