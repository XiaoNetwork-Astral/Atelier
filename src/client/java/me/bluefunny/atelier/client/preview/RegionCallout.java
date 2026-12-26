package me.bluefunny.atelier.client.preview;

import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.List;

import com.mojang.math.Axis;

import org.joml.Vector4f;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.ui.Panel;

/** A card is kept on its side while the projected silhouette moves underneath it. */
final class RegionCallout {
    private static final int GAP = 6;
    String conversation = "";
    private List<Component> lines;
    private Preview.Cell selected;

    void projection(WorldRenderContext context, Preview.Cell cell, long now) {
        if (selected != cell) {
            selected = cell;
            lines = PreviewRenderer.projectionLines(cell);
        }

        var material = cell.removal() ? cell.before : cell.state;
        String name = cell.biomeOnly()
                ? I18n.get("atelier.preview.biome")
                : BlockNames.display(material.getBlock()).getString();
        update(context, cell.box, cell.removal() ? I18n.get("atelier.preview.remove", name) : name,
                "", "", "", cell.removal() ? 0xffff6569 : 0xffffd449, true, now);
    }

    private final Vector4f[] corners = new Vector4f[8];
    private AABB box;
    private Vec3 camera;
    private String title;
    private String owner;
    private String permission;
    private String status;
    private int color;
    private int side = -1;
    private int previousEdge = -1;
    private float x;
    private float y;
    private float alpha;
    private long updated;
    private long lastSeen;
    private long candidateSince;
    private int slot = -1;
    private int candidate = -1;
    private Rect destination;
    private float visibility = 1;
    private boolean through;

    record Rect(int x, int y, int w, int h) {
        boolean crosses(float x1, float y1, float x2, float y2) {
            return new Rectangle2D.Float(x, y, w, h).intersectsLine(x1, y1, x2, y2);
        }

        boolean overlaps(Rect other) {
            return x < other.x + other.w + GAP && other.x < x + w + GAP && y < other.y + other.h + GAP
                    && other.y < y + h + GAP;
        }
    }

    RegionCallout() {
        for (int i = 0; i < 8; i++) {
            corners[i] = new Vector4f();
        }
    }

    private Vec3 vertex(int i) {
        return new Vec3((i & 1) == 0 ? box.minX : box.maxX, (i & 2) == 0 ? box.minY : box.maxY,
                (i & 4) == 0 ? box.minZ : box.maxZ);
    }

    void update(WorldRenderContext context, AABB bounds, String title, String owner, String permission, String status,
            int color,
            boolean through, long now) {
        this.box = bounds;
        this.camera = context.camera().getPosition();
        this.title = title;
        this.owner = owner;
        this.permission = permission;
        this.status = status;
        this.color = color;
        this.through = through;
        this.lastSeen = now;

        for (int i = 0; i < 8; i++) {
            var p = vertex(i).subtract(camera);
            var v = corners[i].set((float) p.x, (float) p.y, (float) p.z, 1);
            v.mul(context.positionMatrix()).mul(context.projectionMatrix());
        }

        edges.clear();
        // Only one of the two incident faces is front-facing at an exterior edge.
        for (int i = 0; i < 8; i++) {
            for (int bit = 1; bit <= 4; bit *= 2) {
                if ((i & bit) != 0) {
                    continue;
                }

                int front = 0;
                if (bit != 1 && ((i & 1) == 0 ? camera.x < box.minX : camera.x > box.maxX)) {
                    front++;
                }
                if (bit != 2 && ((i & 2) == 0 ? camera.y < box.minY : camera.y > box.maxY)) {
                    front++;
                }

                if (bit != 4 && ((i & 4) == 0 ? camera.z < box.minZ : camera.z > box.maxZ)) {
                    front++;
                }
                if (front != 1) {
                    continue;
                }

                var edge = clip(i, bit, corners[i], corners[i | bit]);
                if (edge != null) {
                    edges.add(edge);
                }
            }
        }
    }

    private final List<Edge> edges = new ArrayList<>(6);

    record Edge(int index, Vector4f a, Vector4f b, float lo, float hi) {
    }

    static Edge clip(int index, int bit, Vector4f a, Vector4f b) {
        float lo = 0;
        float hi = 1;
        for (int axis = 0; axis < 3; axis++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                float p = a.w + sign * a.get(axis);
                float q = b.w + sign * b.get(axis);
                if (p < 0 && q < 0) {
                    return null;
                }

                if (p < 0) {
                    lo = Math.max(lo, p / (p - q));
                }
                if (q < 0) {
                    hi = Math.min(hi, p / (p - q));
                }
            }
        }

        if (lo >= hi) {
            return null;
        }
        var from = new Vector4f(a).lerp(b, lo);
        var to = new Vector4f(a).lerp(b, hi);
        if (from.w <= 0 || to.w <= 0) {
            return null;
        }

        for (var v : new Vector4f[]{from, to}) {
            v.x = .5f + .5f * v.x / v.w;
            v.y = .5f - .5f * v.y / v.w;
        }
        return new Edge(index * 8 + bit, from, to, lo, hi);
    }

    boolean expired(long now) {
        return now - lastSeen > 320_000_000L;
    }

    boolean fresh(long now) {
        return now == lastSeen;
    }

    void include(float[] bounds) {
        for (var e : edges) {
            for (var v : new Vector4f[]{e.a, e.b}) {
                bounds[0] = Math.min(bounds[0], v.x);
                bounds[1] = Math.max(bounds[1], v.x);
                bounds[2] = Math.min(bounds[2], v.y);
                bounds[3] = Math.max(bounds[3], v.y);
            }
        }
    }

    void draw(GuiGraphics g, List<Rect> placed, Rect passive, float[] bounds, long now) {
        if (expired(now) || (edges.isEmpty() && destination == null)) {
            return;
        }
        var font = Minecraft.getInstance().font;
        String label = I18n.get("atelier.state");
        int height = conversation.isBlank() ? 54 : 65;
        int w = g.guiWidth();
        int h = g.guiHeight();
        // Reserve the crosshair for aiming, but let the leader reach small targets inside it.
        var crosshair = new Rect(w / 2 - 20, h / 2 - 18, 40, 36);
        int width = Math.min(Math.min(226, w - 12),
                Math.max(Math.max(font.width(title), font.width(conversation)),
                        Math.max(font.width(owner), Math.max(font.width(permission), font.width(label + status))))
                        + 16);
        if (lines != null) {
            height = 22 + lines.size() * 11;
            width = font.width(title);

            for (var line : lines) {
                width = Math.max(width, font.width(line));
            }
            width = Math.min(w - 12, width + 16);
        }

        if (width < 35 || h < height + 12) {
            return;
        }
        var best = now == lastSeen && !edges.isEmpty()
                ? place(w, h, width, height, crosshair, placed, passive, bounds, now)
                : destination;
        if (best == null) {
            return;
        }

        float dt = updated == 0 ? .016f : Math.clamp((now - updated) * 1e-9f, 0f, .12f);
        if (side < 0 || updated == 0 || now - updated > 600_000_000L) {
            x = best.x;
            y = best.y;
            alpha = 0;
            previousEdge = -1;
        } else {
            float step = 1 - (float) Math.exp(-16 * dt);
            if (Math.abs(x - best.x) > .25) {
                x += (best.x - x) * step;
            }

            if (Math.abs(y - best.y) > .25) {
                y += (best.y - y) * step;
            }
        }
        updated = now;
        side = direction(slot % 8);
        alpha = Math.min(1, alpha + dt * 10);
        float age = Math.clamp((now - lastSeen - 100_000_000L) / 220_000_000f, 0f, 1f);
        int left = Math.clamp(Math.round(x), 6, w - width - 6);
        int top = Math.clamp(Math.round(y), 6, h - height - 6);
        var rect = new Rect(left, top, width, height);
        float targetVisibility = rect.overlaps(crosshair) || collides(rect, placed) ? .45f : 1f;
        visibility += (targetVisibility - visibility) * (1 - (float) Math.exp(-14 * dt));
        float opacity = alpha * (1 - age) * visibility;
        if (opacity < .02f) {
            return;
        }

        int ink = Panel.alpha(color, opacity);
        if (now == lastSeen) {
            var target = leader(rect, w, h);
            if (target != null) {
                drawLeader(g, rect, target, ink, placed);
            }
        }
        // Reserve the destination while sliding so adjacent cards do not chase each other.
        placed.add(best);
        Panel.callout(g, left, top, width, height, ink, side == 1, opacity);
        int start = left + 8;
        int muted = Panel.alpha(Panel.MUTED, opacity);
        g.drawString(font, Panel.fit(font, title, width - 16), start, top + 6, Panel.alpha(Panel.AQUA, opacity), false);
        if (lines != null) {
            g.enableScissor(start, top, left + width - 6, top + height);

            for (int i = 0; i < lines.size(); i++) {
                g.drawString(font, lines.get(i), start, top + 19 + i * 11, muted, false);
            }
            g.disableScissor();
            return;
        }

        g.drawString(font, Panel.fit(font, owner, width - 16), start, top + 19, muted, false);
        g.drawString(font, Panel.fit(font, permission, width - 16), start, top + 30, muted, false);
        g.drawString(font, label, start, top + 41, muted, false);
        g.drawString(font, Panel.fit(font, status, width - 16 - font.width(label)),
                start + font.width(label), top + 41, ink, false);
        if (!conversation.isBlank()) {
            g.drawString(font, Panel.fit(font, conversation, width - 16), start, top + 52, muted, false);
        }
    }

    Rect place(int w, int h, int width, int height, Rect crosshair, List<Rect> placed, Rect passive, float[] bounds,
            long now) {
        float minX = bounds[0] * w;
        float maxX = bounds[1] * w;
        float minY = bounds[2] * h;
        float maxY = bounds[3] * h;
        int l = Math.round(minX) - width - 25;
        int r = Math.round(maxX) + 25;
        int cy = Math.max(6, h / 2 - height - 14);
        int cx = w / 2 + 28;
        Rect best = null;
        Rect current = null;
        double cost = Double.MAX_VALUE;
        int chosen = -1;

        for (int dir = 0; dir < 8; dir++) {
            // Screen margins are fallback positions when the chat covers the nearby candidates.
            int direction = direction(dir);
            int left = switch (dir) {
                case 0 -> r;
                case 1 -> l;
                case 6 -> w / 2 + 38;
                case 7 -> w / 2 - width - 38;
                case 4 -> w - width - 6;
                case 5 -> 6;
                default -> cx;
            };
            int top = direction < 2 ? cy : dir == 2 ? Math.round(minY) - height - 22 : Math.round(maxY) + 22;

            for (int i = 0; i <= 2 * placed.size() + 2; i++) {
                int n = ((i + 1) / 2) * (i % 2 == 0 ? -1 : 1);
                int px = Math.clamp(left + (direction < 2 ? 0 : n * (width + GAP)), 6, w - width - 6);
                int py = Math.clamp(top + (direction < 2 ? n * (height + GAP) : 0), 6, h - height - 6);
                var rect = new Rect(px, py, width, height);
                if (rect.overlaps(crosshair) || collides(rect, placed)) {
                    continue;
                }

                boolean outside = px >= maxX + 5 || px + width <= minX - 5 || py >= maxY + 5 || py + height <= minY - 5;
                double distance = Math.hypot(px + width * .5 - w * .5, py + height * .5 - h * .5);
                int margin = Math.min(py, h - py - height);
                double rank = (outside ? 0 : 65) + (direction == side ? 0 : 35) + Math.abs(n) * 6
                        + distance * .36 + Math.max(0, 28 - margin) * 3 + (dir < 2 ? 0 : 10);
                if (passive != null && rect.overlaps(passive)) {
                    rank += 88;
                }

                int position = i * 8 + dir;
                if (position == slot) {
                    current = rect;
                    rank -= 18;
                }

                if (rank < cost) {
                    best = rect;
                    cost = rank;
                    chosen = position;
                }
            }
        }
        // Wait for a better slot to remain usable across a boundary before changing sides.
        if (chosen != candidate) {
            candidate = chosen;
            candidateSince = now;
        }
        if (destination != null && (best == null
                || chosen != slot && now - candidateSince < 150_000_000L)) {
            best = current != null ? current : destination;
            chosen = slot;
        }

        if (best == null) {
            return null;
        }
        destination = best;
        slot = chosen;
        return best;
    }

    private static int direction(int dir) {
        return dir >= 6 ? dir - 6 : dir % 4;
    }

    private static boolean collides(Rect rect, List<Rect> placed) {
        for (var o : placed) {
            if (rect.overlaps(o)) {
                return true;
            }
        }

        return false;
    }

    private record Target(float u, float v, int edge) {
    }

    private Target leader(Rect rect, int w, int h) {
        int x = side == 1 ? rect.x + rect.w : rect.x;
        int y = side == 3 ? rect.y : rect.y + rect.h - 1;
        double best = Double.MAX_VALUE;
        Target target = null;
        for (var e : edges) {
            var a = e.a;
            var b = e.b;
            float ax = a.x * w;
            float ay = a.y * h;
            float vx = b.x * w - ax;
            float vy = b.y * h - ay;
            float length = vx * vx + vy * vy;
            if (length < 1) {
                continue;
            }

            float nearest = Math.clamp(((x - ax) * vx + (y - ay) * vy) / length, 0f, 1f);
            for (int sample = 0; sample <= 9; sample++) {
                float t = sample == 0 ? nearest : (sample - 1) * .125f;
                float u = ax + t * vx;
                float v = ay + t * vy;
                if (u < 1 || v < 1 || u > w - 1 || v > h - 1) {
                    continue;
                }
                if (u >= rect.x - 2 && u <= rect.x + rect.w + 2 && v >= rect.y - 2 && v <= rect.y + rect.h + 2) {
                    continue;
                }

                double score = Math.hypot(u - x, v - y) - (previousEdge == e.index ? 8 : 0);
                if ((side == 0 && u > x) || (side == 1 && u < x) || (side == 2 && v < y) || (side == 3 && v > y)) {
                    score += w;
                }
                if (score >= best) {
                    continue;
                }
                if (!through) {
                    double k = e.lo + (e.hi - e.lo) * t * a.w / ((1 - t) * b.w + t * a.w);
                    int i = e.index / 8;
                    Vec3 end = vertex(i).lerp(vertex(i | (e.index % 8)), k);
                    var client = Minecraft.getInstance();
                    var hit = client.level.clip(new ClipContext(camera, end, ClipContext.Block.COLLIDER,
                            ClipContext.Fluid.NONE, client.player));
                    if (hit.getType() == HitResult.Type.BLOCK && hit.getLocation().distanceToSqr(end) > .0025) {
                        continue;
                    }
                }

                best = score;
                target = new Target(u, v, e.index);
            }
        }
        return target;
    }

    private void drawLeader(GuiGraphics g, Rect rect, Target target, int ink, List<Rect> placed) {
        int x = side == 1 ? rect.x + rect.w - 1 : rect.x + 1;
        int y = target.v < rect.y ? rect.y : rect.y + rect.h - 1;
        for (var other : placed) {
            if (other.crosses(x, y, target.u, target.v)) {
                return;
            }
        }

        previousEdge = target.edge;
        float dx = target.u - x;
        float dy = target.v - y;
        g.pose().pushPose();
        g.pose().translate(x, y, 0);
        g.pose().mulPose(Axis.ZP.rotation((float) Math.atan2(dy, dx)));
        g.fill(0, 0, Math.round((float) Math.hypot(dx, dy)), 1, ink);
        g.pose().popPose();
    }
}
