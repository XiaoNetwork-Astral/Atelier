package me.bluefunny.atelier.client.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;

/** Move the surface around the controls. Keep the font and the input coordinates on the pixel grid. */
final class Motion {
    static final long OPEN = 245_000_000L;
    static final long CLOSE = 145_000_000L;
    static final long CHANGE = 155_000_000L;
    static final long STATE = 95_000_000L;
    static final long MENU = 180_000_000L;

    private Motion() {
    }

    static float progress(long elapsed, long duration) {
        return Math.clamp(elapsed / (float) duration, 0f, 1f);
    }

    // The surface travels slightly past its destination and returns with zero velocity.
    static float spring(float t) {
        if (t <= 0 || t >= 1) {
            return Math.clamp(t, 0f, 1f);
        }
        float u = t - 1;
        return 1 + u * u * (2.55f * u + 1.55f);
    }

    static float fade(float t) {
        t = Math.clamp(t, 0f, 1f);
        return t * t * (3 - 2 * t);
    }

    static int sidebar(int from, int to, float t) {
        if (to <= from) {
            return Math.round(from + (to - from) * fade(t));
        }
        return Math.min(to + 4, Math.round(from + (to - from) * spring(t)));
    }

    record Origin(int x, int y) {
        static final Origin CENTER = new Origin(-1, -1);

        ScreenRectangle bounds(int left, int top, int w, int h, float extent) {
            int dx = Math.round(Math.min(52, w * .2f) * (1 - extent));
            int dy = Math.round(Math.min(36, h * .2f) * (1 - extent));
            float px = x < 0 ? .5f : Math.clamp((x - left) / (float) w, .16f, .84f);
            float py = y < 0 ? .5f : Math.clamp((y - top) / (float) h, .16f, .84f);
            return new ScreenRectangle(left + Math.round(dx * px), top + Math.round(dy * py), w - dx, h - dy);
        }

        void panel(GuiGraphicsExtractor g, int x, int y, int w, int h, float extent, float alpha, Runnable content) {
            panel(g, x, y, w, h, extent, alpha, Panel.CANVAS, content);
        }

        private void panel(GuiGraphicsExtractor g, int x, int y, int w, int h, float extent, float alpha, int tone,
                Runnable content) {
            var box = bounds(x, y, w, h, extent);
            // Establish a solid surface before the foreground becomes readable.
            float background = content == null ? alpha : Math.min(1, alpha * 3);
            Panel.frame(g, box.left(), box.top(), box.width(), box.height(), background, tone);
            if (content == null || alpha < .02f) {
                return;
            }

            boolean clip = extent < 1;
            if (clip) {
                g.enableScissor(box.left() + 2, box.top() + 2, box.right() - 2, box.bottom() - 2);
            }
            try {
                content.run();
            } finally {
                if (clip) {
                    g.disableScissor();
                }
            }
        }

        void dialog(GuiGraphicsExtractor g, int width, int height, int x, int y, int w, int h, long opened,
                Runnable content) {
            float t = progress(System.nanoTime() - opened, OPEN);
            float alpha = fade(t * 2);
            g.nextStratum();
            g.fill(0, 0, width, height, Panel.alpha(0xa0040c15, alpha));
            panel(g, x, y, w, h, spring(t), alpha, Panel.SURFACE, () -> {
                content.run();
                veil(g, x + 3, y + 3, w - 6, h - 6, 1 - alpha);
            });
        }
    }

    static void veil(GuiGraphicsExtractor g, int x, int y, int w, int h, float strength) {
        if (strength <= 0) {
            return;
        }
        g.nextStratum();
        Panel.surface(g, x, y, w, h, Panel.alpha(Panel.CANVAS, strength));
    }
}
