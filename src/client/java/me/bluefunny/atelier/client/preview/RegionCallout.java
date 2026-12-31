package me.bluefunny.atelier.client.preview;

import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.List;

import com.mojang.math.Axis;

import org.joml.Vector4f;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.ui.Panel;
import me.bluefunny.atelier.client.ui.RegionCoordinates;

/** A card is kept on its side while the projected silhouette moves underneath it. */
final class RegionCallout {
    private static final int GAP = 6;
    private static final long PAGE_TIME = 4_000_000_000L;
    String conversation = "";
    private List<Component> lines;
    private Component coordinates;
    private Preview.Cell selected;
    private ProjectionLayout projectionLayout;
    private long pageSince;

    void projection(WorldRenderContext context, Preview.Cell cell, long now) {
        boolean removal = !cell.biomeOnly() && cell.removal();
        if (selected != cell) {
            selected = cell;
            coordinates = RegionCoordinates.point(cell.pos);
            lines = projectionLines(cell, removal, coordinates);
            projectionLayout = null;
        }
        var material = removal ? cell.before : cell.state;
        String name = cell.biomeOnly()
                ? I18n.get("atelier.preview.biome")
                : BlockNames.display(material.getBlock()).getString();
        title = removal ? I18n.get("atelier.preview.remove", name) : name;
        update(context, cell.box, removal ? 0xffff6569 : 0xffffd449, true, now);
    }

    private static List<Component> projectionLines(Preview.Cell cell, boolean removal, Component coordinates) {
        var lines = new ArrayList<Component>();
        lines.add(Component.translatable("atelier.preview.coords").append(coordinates));
        if (cell.biome != null) {
            var key = ResourceLocation.parse(cell.biome).toLanguageKey("biome");
            lines.add(Component.translatableWithFallback(key, cell.biome).withColor(0x86edae));
        }

        var state = removal ? cell.before : cell.state;
        if (cell.biomeOnly() || state.isAir()) {
            return lines;
        }
        var baseline = !removal && cell.before.is(state.getBlock())
                ? cell.before
                : state.getBlock().defaultBlockState();
        boolean heading = false;
        for (var property : state.getProperties()) {
            if (state.getValue(property).equals(baseline.getValue(property))) {
                continue;
            }

            if (!heading) {
                lines.add(Component.translatable("atelier.preview.states"));
                heading = true;
            }
            var line = Component.translatable("atelier.preview.field", property.getName());
            line.append(Component.literal(serialized(property, state)).withColor(0x86edae));
            lines.add(line);
        }

        return lines;
    }

    private static <T extends Comparable<T>> String serialized(Property<T> property, BlockState state) {
        return property.getName(state.getValue(property));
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
    private boolean inside;

    record Rect(int x, int y, int w, int h) {
        boolean crosses(float x1, float y1, float x2, float y2) {
            return new Rectangle2D.Float(x, y, w, h).intersectsLine(x1, y1, x2, y2);
        }

        boolean overlaps(Rect other) {
            return x < other.x + other.w + GAP && other.x < x + w + GAP && y < other.y + other.h + GAP
                    && other.y < y + h + GAP;
        }
    }

    record Dimension(float u, float v, long blocks, float opacity) {
        void draw(GuiGraphics g, List<Rect> placed) {
            var font = Minecraft.getInstance().font;
            var amount = blocks > 0 ? "+" + blocks : "−" + -blocks;
            var label = Component.translatable("atelier.team.resize.blocks", amount);
            int width = font.width(label) + 12;
            int w = g.guiWidth();
            int h = g.guiHeight();
            if (width > w - 8 || h < 24) {
                return;
            }

            int x = Math.clamp(Math.round(u * w) - width / 2, 4, w - 4 - width);
            for (int offset : DIMENSION_OFFSETS) {
                int y = Math.clamp(Math.round(v * h) + offset, 4, h - 20);
                var rect = new Rect(x, y, width, 16);
                if (!collides(rect, placed)) {
                    int ink = Panel.alpha(Panel.AQUA, opacity);
                    Panel.callout(g, x, y, width, 16, ink, false, opacity);
                    g.drawString(font, label, x + 6, y + 4, ink, false);
                    placed.add(rect);
                    return;
                }
            }
        }
    }

    private static final int[] DIMENSION_OFFSETS = {-22, 6, -42, 26};

    static Dimension dimension(WorldRenderContext context, PreviewGeometry.Guide guide, boolean through) {
        var a = project(context, guide.from(), new Vector4f());
        var b = project(context, guide.to(), new Vector4f());
        var visible = clip(0, 1, a, b);
        if (visible == null) {
            return null;
        }

        if (!through) {
            var camera = context.camera().getPosition();
            double t = visible.lo + (visible.hi - visible.lo) * visible.a.w / (visible.a.w + visible.b.w);
            if (occluded(camera, guide.from().lerp(guide.to(), t).add(camera))) {
                return null;
            }
        }

        return new Dimension((visible.a.x + visible.b.x) * .5f, (visible.a.y + visible.b.y) * .5f,
                guide.blocks(), guide.opacity());
    }

    private static Vector4f project(WorldRenderContext context, Vec3 local, Vector4f out) {
        return out.set((float) local.x, (float) local.y, (float) local.z, 1)
                .mul(context.positionMatrix()).mul(context.projectionMatrix());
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

    void scratch(String title, String owner, String status, String conversation, long now) {
        this.title = title;
        this.owner = owner;
        this.status = status;
        this.permission = "";
        this.conversation = conversation;
        this.color = 0xff80beff;
        this.lastSeen = now;
        // The visit card has no world-space leader, even above or below the buildable height.
        this.inside = true;
        edges.clear();
    }

    void update(WorldRenderContext context, AABB bounds, String title, String owner, String permission, String status,
            int color, boolean through, long now) {
        this.title = title;
        this.owner = owner;
        this.permission = permission;
        this.status = status;
        update(context, bounds, color, through, now);
    }

    private void update(WorldRenderContext context, AABB bounds, int color, boolean through, long now) {
        this.box = bounds;
        this.camera = context.camera().getPosition();
        this.color = color;
        this.through = through;
        this.lastSeen = now;
        this.inside = bounds.contains(camera);

        edges.clear();
        if (inside) {
            return;
        }

        for (int i = 0; i < 8; i++) {
            project(context, vertex(i).subtract(camera), corners[i]);
        }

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

        normalizeScreen(from);
        normalizeScreen(to);
        return new Edge(index * 8 + bit, from, to, lo, hi);
    }

    private static void normalizeScreen(Vector4f v) {
        v.x = .5f + .5f * v.x / v.w;
        v.y = .5f - .5f * v.y / v.w;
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

    Rect draw(GuiGraphics g, List<Rect> placed, Rect passive, Rect notices, Rect focus, float[] bounds, long now) {
        if (expired(now) || (!inside && edges.isEmpty() && destination == null)) {
            return null;
        }
        var font = Minecraft.getInstance().font;
        int w = g.guiWidth();
        int h = g.guiHeight();
        boolean live = now == lastSeen && (inside || !edges.isEmpty());
        // Reserve the crosshair for aiming, but let the leader reach small targets inside it.
        var crosshair = new Rect(w / 2 - 20, h / 2 - 18, 40, 36);
        boolean projected = lines != null;
        int width;
        int height;
        boolean showPermission = !projected && !permission.isEmpty();
        boolean showConversation = !projected && !conversation.isBlank();
        String label = null;
        Rect best;
        if (projected) {
            if (live) {
                best = placeProjection(font, w, h, crosshair, placed, passive, notices, bounds, now);
            } else {
                best = projectionLayout == null
                        ? null
                        : retained(w, h, projectionLayout.width, projectionLayout.height);
            }
            if (best == null) {
                return null;
            }
            width = best.w;
            height = best.h;
        } else {
            label = I18n.get("atelier.state");
            height = 43 + (showPermission ? 11 : 0) + (showConversation ? 11 : 0);
            width = Math.min(Math.min(226, w - 12),
                    Math.max(Math.max(font.width(title), font.width(conversation)),
                            Math.max(font.width(owner), Math.max(font.width(permission), font.width(label + status))))
                            + 16);
            if (width < 35 || h < height + 12) {
                return null;
            }
            best = live
                    ? place(w, h, width, height, crosshair, placed, passive, bounds, now)
                    : retained(w, h, width, height);
            if (best == null) {
                return null;
            }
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
        if (!projected && (overlaps(best, notices) || overlaps(best, focus))) {
            return null;
        }
        // Do not slide through a panel when the destination can keep the content clear.
        if (avoided(best, rect, notices) || avoided(best, rect, focus)
                || projected && (avoided(best, rect, passive) || avoided(best, rect, crosshair))) {
            rect = best;
            left = best.x;
            top = best.y;
            x = left;
            y = top;
        }
        float targetVisibility = !projected && (rect.overlaps(crosshair) || collides(rect, placed)) ? .45f : 1f;
        visibility += (targetVisibility - visibility) * (1 - (float) Math.exp(-14 * dt));
        float opacity = alpha * (1 - age) * visibility;
        if (opacity < .02f) {
            return null;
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
        if (projected) {
            drawProjection(g, font, start, top, muted, Panel.alpha(Panel.AQUA, opacity), now);
            return rect;
        }
        g.drawString(font, Panel.fit(font, title, width - 16), start, top + 6, Panel.alpha(Panel.AQUA, opacity), false);

        g.drawString(font, Panel.fit(font, owner, width - 16), start, top + 19, muted, false);
        int statusY = top + 30;
        if (showPermission) {
            g.drawString(font, Panel.fit(font, permission, width - 16), start, statusY, muted, false);
            statusY += 11;
        }
        g.drawString(font, label, start, statusY, muted, false);
        g.drawString(font, Panel.fit(font, status, width - 16 - font.width(label)),
                start + font.width(label), statusY, ink, false);
        if (showConversation) {
            g.drawString(font, Panel.fit(font, conversation, width - 16), start, statusY + 11, muted, false);
        }
        return rect;
    }

    private record ProjectionLayout(int width, int height, List<FormattedCharSequence> details, int rows) {
        int pages() {
            return details == null || rows == 0 ? 1 : Math.ceilDiv(details.size(), rows);
        }

        int page(long elapsed) {
            return (int) (elapsed / PAGE_TIME % pages());
        }
    }

    private int projectionWidth(Font font) {
        int width = font.width(title);
        for (var line : lines) {
            width = Math.max(width, font.width(line));
        }
        return Math.max(35, width + 16);
    }

    private ProjectionLayout fitProjection(Font font, int natural, int widthLimit, int heightLimit) {
        int width = Math.min(natural, widthLimit);
        int compactHeight = 22 + 11 * lines.size();
        if (width < 35 || heightLimit < 33) {
            return null;
        }
        if (width == natural && compactHeight <= heightLimit) {
            return new ProjectionLayout(width, compactHeight, null, 0);
        }

        int textWidth = width - 16;
        var details = new ArrayList<FormattedCharSequence>();
        if (font.width(coordinates) > textWidth * 4 / 3) {
            details.addAll(font.split(coordinates, textWidth));
        }
        for (int i = 1; i < lines.size(); i++) {
            details.addAll(font.split(lines.get(i), textWidth));
        }
        if (font.width(title) > textWidth) {
            details.addAll(font.split(Component.literal(title).withColor(Panel.AQUA & 0xffffff), textWidth));
        }

        int available = (heightLimit - 33) / 11;
        if (details.size() <= available) {
            return new ProjectionLayout(width, 33 + 11 * details.size(), details, details.size());
        }
        // One row is reserved for the automatic page indicator whenever details cannot all fit.
        if (available < 2) {
            return null;
        }
        return new ProjectionLayout(width, 33 + 11 * available, details, available - 1);
    }

    private Rect placeProjection(Font font, int w, int h, Rect crosshair, List<Rect> placed, Rect passive,
            Rect notices, float[] bounds, long now) {
        int natural = projectionWidth(font);
        int height = 22 + 11 * lines.size();
        if (natural <= w - 12 && height <= h - 12) {
            var best = place(w, h, natural, height, crosshair, placed, passive, bounds, now, true);
            if (best != null) {
                if (projectionLayout == null || projectionLayout.details != null
                        || projectionLayout.width != natural || projectionLayout.height != height) {
                    useProjectionLayout(new ProjectionLayout(natural, height, null, 0), now);
                }
                return best;
            }
        }
        if (w < 47 || h < 45) {
            return null;
        }

        var screen = new Rect(6, 6, w - 12, h - 12);
        var clear = without(List.of(screen), crosshair);
        var quiet = without(clear, notices);
        var noChat = without(quiet, passive);
        var full = noChat;
        for (var obstacle : placed) {
            if (obstacle != notices) {
                full = without(full, obstacle);
            }
        }

        // Only relax a reservation if no usable card fits; the target still belongs to the crosshair.
        for (var areas : List.of(full, noChat, quiet, clear, List.of(screen))) {
            Rect best = null;
            ProjectionLayout layout = null;
            double bestRank = Double.MAX_VALUE;
            int bestSide = -1;
            for (var area : areas) {
                var fit = fitProjection(font, natural, area.w, area.h);
                if (fit == null) {
                    continue;
                }
                boolean left = area.x + area.w <= w / 2 || area.x < w / 2
                        && side == 1 && area.x + fit.width <= w / 2;
                int px = Math.clamp(left ? Math.round(bounds[0] * w) - fit.width - 25 : Math.round(bounds[1] * w) + 25,
                        area.x, area.x + area.w - fit.width);
                int py = Math.clamp(h / 2 - fit.height - 14, area.y, area.y + area.h - fit.height);
                int dir = px + fit.width <= w / 2 ? 1 : px >= w / 2 ? 0 : py < h / 2 ? 2 : 3;
                double distance = Math.hypot(px + fit.width * .5 - w * .5, py + fit.height * .5 - h * .5);
                double rank = (fit.pages() - 1) * 45.0 + (natural - fit.width) * .75
                        + distance * .36 + (side == dir ? 0 : 35);
                if (rank < bestRank) {
                    best = new Rect(px, py, fit.width, fit.height);
                    layout = fit;
                    bestSide = dir;
                    bestRank = rank;
                }
            }
            if (best != null) {
                destination = best;
                slot = bestSide;
                useProjectionLayout(layout, now);
                return best;
            }
        }
        return null;
    }

    private void useProjectionLayout(ProjectionLayout layout, long now) {
        if (projectionLayout == null || projectionLayout.width != layout.width
                || projectionLayout.rows != layout.rows || projectionLayout.pages() != layout.pages()) {
            pageSince = now;
        }
        projectionLayout = layout;
    }

    private static List<Rect> without(List<Rect> areas, Rect obstacle) {
        if (obstacle == null || areas.isEmpty()) {
            return areas;
        }
        var free = new ArrayList<Rect>();
        for (var area : areas) {
            if (!area.overlaps(obstacle)) {
                addArea(free, area);
                continue;
            }
            int right = area.x + area.w;
            int bottom = area.y + area.h;
            int x = Math.min(right, obstacle.x - GAP);
            int y = Math.min(bottom, obstacle.y - GAP);
            addArea(free, new Rect(area.x, area.y, x - area.x, area.h));
            addArea(free, new Rect(area.x, area.y, area.w, y - area.y));
            x = Math.max(area.x, obstacle.x + obstacle.w + GAP);
            y = Math.max(area.y, obstacle.y + obstacle.h + GAP);
            addArea(free, new Rect(x, area.y, right - x, area.h));
            addArea(free, new Rect(area.x, y, area.w, bottom - y));
        }
        return free;
    }

    private static void addArea(List<Rect> areas, Rect area) {
        if (area.w < 35 || area.h < 33) {
            return;
        }
        for (var other : areas) {
            if (contains(other, area)) {
                return;
            }
        }
        areas.removeIf(other -> contains(area, other));
        areas.add(area);
    }

    private static boolean contains(Rect outer, Rect inner) {
        return outer.x <= inner.x && outer.y <= inner.y && outer.x + outer.w >= inner.x + inner.w
                && outer.y + outer.h >= inner.y + inner.h;
    }

    private void drawProjection(GuiGraphics g, Font font, int x, int y, int muted, int heading, long now) {
        var layout = projectionLayout;
        int width = layout.width - 16;
        String fitted = font.width(title) <= width
                ? title
                : font.plainSubstrByWidth(title, width - font.width("…")) + "…";
        g.drawString(font, fitted, x, y + 6, heading, false);
        if (layout.details == null) {
            for (int i = 0; i < lines.size(); i++) {
                g.drawString(font, lines.get(i), x, y + 19 + i * 11, muted, false);
            }
            return;
        }

        var position = lines.getFirst();
        if (font.width(position) > width) {
            position = coordinates;
        }
        drawFitted(g, font, position, x, y + 19, width, muted);
        int page = layout.page(now - pageSince);
        int start = page * layout.rows;
        int end = Math.min(start + layout.rows, layout.details.size());
        for (int i = start; i < end; i++) {
            g.drawString(font, layout.details.get(i), x, y + 30 + (i - start) * 11, muted, false);
        }
        if (layout.pages() > 1) {
            var indicator = Component.translatable("atelier.preview.pages", page + 1, layout.pages());
            drawFitted(g, font, indicator, x, y + layout.height - 14, width, heading);
        }
    }

    private static void drawFitted(GuiGraphics g, Font font, Component text, int x, int y, int width, int tint) {
        int measured = font.width(text);
        if (measured <= width) {
            g.drawString(font, text, x, y, tint, false);
            return;
        }
        float scale = (float) width / measured;
        g.pose().pushPose();
        g.pose().translate(x, y + (1 - scale) * 4, 0);
        g.pose().scale(scale, scale, 1);
        g.drawString(font, text, 0, 0, tint, false);
        g.pose().popPose();
    }

    private static boolean avoided(Rect destination, Rect current, Rect obstacle) {
        return overlaps(current, obstacle) && !overlaps(destination, obstacle);
    }

    private static boolean overlaps(Rect rect, Rect obstacle) {
        return obstacle != null && rect.overlaps(obstacle);
    }

    Rect place(int w, int h, int width, int height, Rect crosshair, List<Rect> placed, Rect passive, float[] bounds,
            long now) {
        return place(w, h, width, height, crosshair, placed, passive, bounds, now, false);
    }

    private Rect place(int w, int h, int width, int height, Rect crosshair, List<Rect> placed, Rect passive,
            float[] bounds, long now, boolean projection) {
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
                if (rect.overlaps(crosshair) || collides(rect, placed) || projection && overlaps(rect, passive)) {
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
        var previous = retained(w, h, width, height);
        if (projection && previous != null
                && (previous.overlaps(crosshair) || collides(previous, placed) || overlaps(previous, passive))) {
            previous = null;
        }
        if (previous != null && (best == null || chosen != slot && now - candidateSince < 150_000_000L)) {
            best = current != null ? current : previous;
            chosen = slot;
        }

        if (best == null) {
            return null;
        }
        destination = best;
        slot = chosen;
        return best;
    }

    private Rect retained(int w, int h, int width, int height) {
        // A renamed card or a resized viewport can invalidate the last collision check.
        return destination != null && destination.w == width && destination.h == height
                && destination.x + width <= w - 6 && destination.y + height <= h - 6 ? destination : null;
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
                    if (occluded(camera, end)) {
                        continue;
                    }
                }

                best = score;
                target = new Target(u, v, e.index);
            }
        }
        return target;
    }

    private static boolean occluded(Vec3 camera, Vec3 point) {
        var client = Minecraft.getInstance();
        var hit = client.level.clip(new ClipContext(camera, point, ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, client.player));
        return hit.getType() == HitResult.Type.BLOCK && hit.getLocation().distanceToSqr(point) > .0025;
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
