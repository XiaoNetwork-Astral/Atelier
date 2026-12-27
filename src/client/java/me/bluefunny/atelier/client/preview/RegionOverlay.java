package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.DraftLabel;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.protocol.Values;

final class RegionOverlay {
    private static final Identifier LINE_SHADER = Identifier.fromNamespaceAndPath("atelier", "core/preview_lines");
    private static final OitPipelineSet OIT_LINES = RenderPipelines.register(oitLines("atelier_lines").build());
    private static final OitPipelineSet OIT_THROUGH_LINES = RenderPipelines.register(oitLines("atelier_through_lines")
            .withoutDepthTest().build());
    private static final OitPipelineSet OIT_THROUGH_FILL = RenderPipelines.register(OitPipelineSet
            .builder("atelier_through_fill", RenderPipeline.builder(RenderPipelines.OIT_DEBUG_FILLED_SNIPPET))
            .withoutDepthTest().build());

    private static final RenderType CONTRAST = outline("projection_contrast", true);

    void focus(PreviewFrame context, AABB cell, Vec3 camera) {
        var box = cell.inflate(.017).move(-camera.x, -camera.y, -camera.z);
        var poses = new PoseStack();
        PreviewGeometry.lineBox(poses, context.buffer(CONTRAST, 7f), box, .09f, .06f, .01f, 1);
        PreviewGeometry.lineBox(poses, context.buffer(THROUGH_FOCUS, 3.5f), box, 1, .85f, .2f, 1);
    }

    private static final RenderType EDGE = outline("region", false);
    private static final RenderType GRID = outline("grid", false);
    private static final RenderType FOCUS = outline("focus", false);
    private static final RenderType THROUGH_EDGE = outline("through_edge", true);
    private static final RenderType THROUGH_FOCUS = outline("through_focus", true);
    private static final RenderType THROUGH_GRID = outline("through_grid", true);
    private static final RenderType THROUGH_FILL = RenderType.create("atelier_region_through",
            RenderSetup.builder(PreviewFrame.pipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath("atelier", "region_through"))
                    .withDepthStencilState(Optional.empty()).build()))
                    .setOitPipelines(OIT_THROUGH_FILL).sortOnUpload().createRenderSetup());

    static final RenderType HIDDEN_LINES = outline("occluded_lines", CompareOp.LESS_THAN);
    static final RenderType HIDDEN_FILL = RenderType.create("atelier_region_behind",
            RenderSetup.builder(PreviewFrame.pipeline(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath("atelier", "region_behind"))
                    .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN, false))
                    .build())).sortOnUpload().createRenderSetup());

    static RenderType visible(RenderType type) {
        return type == THROUGH_FILL ? PreviewRenderer.COLOR_TYPE : EDGE;
    }

    static RenderType hidden(RenderType type) {
        return type == THROUGH_FILL ? HIDDEN_FILL : HIDDEN_LINES;
    }

    private static OitPipelineSet.Builder oitLines(String name) {
        return OitPipelineSet.builder(name, RenderPipeline.builder(RenderPipelines.OIT_LINES_SNIPPET)
                .withFragmentShader(LINE_SHADER));
    }

    private static RenderType outline(String name, boolean through) {
        return outline(name, through ? null : CompareOp.GREATER_THAN_OR_EQUAL);
    }

    private static RenderType outline(String name, CompareOp depth) {
        var pipeline = PreviewFrame.pipeline(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
                .withLocation(Identifier.fromNamespaceAndPath("atelier", name))
                .withFragmentShader(LINE_SHADER)
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(Optional.ofNullable(depth).map(op -> new DepthStencilState(op, false)))
                .build());
        var setup = RenderSetup.builder(pipeline);
        // The occluded Iris pass is submitted as solid geometry and never enters the transparency passes.
        if (depth != CompareOp.LESS_THAN) {
            setup.setOitPipelines(depth == null ? OIT_THROUGH_LINES : OIT_LINES);
        }

        return RenderType.create("atelier_" + name, setup.createRenderSetup());
    }

    private record Outline(AABB box, int color, boolean active, AABB grid) {
    }

    private final List<Outline> visible = new ArrayList<>();
    private final Map<Integer, AABB> previous = new LinkedHashMap<>();
    private final Map<Integer, RegionCallout> cards = new LinkedHashMap<>();
    private final List<RegionCallout> order = new ArrayList<>();
    private final Anchors anchors;
    private long frame;
    private float fraction;
    private int gridRange;
    private boolean through;

    RegionOverlay(Anchors anchors) {
        this.anchors = anchors;
    }

    void clear() {
        visible.clear();
        previous.clear();
        cards.clear();
        order.clear();
        frame = 0;
    }

    private record Draft(int number, AABB box, String player, String title, String size, String state, int color) {
    }

    private static final int[] DRAFT_COLORS = {0xff80beff, 0xffffbb75, 0xffdb9fff, 0xfff78da9, 0xffb6ed82, 0xff79e4fc,
            0xfffee78f, 0xffae9eff};
    private final List<Draft> drafts = new ArrayList<>();
    private final List<AABB> passengers = new ArrayList<>();

    void scratch(JsonObject layout) {
        passengers.clear();
        drafts.clear();
        if (layout == null) {
            clear();
            return;
        }

        var origin = Vec3.atLowerCornerOf(Values.point(layout, "scratchPlot"));
        String player = Values.required(layout, "player");
        drafts.add(new Draft(0, Values.box(layout).aabb().move(origin).inflate(.035), player, "", "", "", 0xff60e7cb));
        DraftLabel.disambiguate(layout.getAsJsonArray("drafts"));
        for (var value : layout.getAsJsonArray("drafts")) {
            var item = value.getAsJsonObject();
            int n = item.get("number").getAsInt();
            if (item.has("probes")) {
                var base = Values.box(item).min();

                for (var route : item.getAsJsonArray("probes")) {
                    var feet = route.getAsJsonArray();
                    double x = feet.get(0).getAsDouble();
                    double y = feet.get(1).getAsDouble();
                    double z = feet.get(2).getAsDouble();
                    passengers.add(new AABB(x - .3, y, z - .3, x + .3, y + 1.8, z + .3)
                            .move(base.getX(), base.getY(), base.getZ()).move(origin));
                }
            }

            drafts.add(new Draft(n, Values.box(item).aabb().move(origin).inflate(.01), player,
                    DraftLabel.fit(item, Minecraft.getInstance().font,
                            148),
                    Values.required(item, "size"), Values.required(item, "state"),
                    DRAFT_COLORS[Math.floorMod(n - 1, DRAFT_COLORS.length)]));
        }

        cards.keySet().removeIf(id -> drafts.stream().noneMatch(d -> d.number == id));
    }

    void prepareScratch(PreviewFrame context, long now) {
        frame = now;
        through = AtelierClient.session().workspace().throughBlocks();
        visible.clear();
        order.clear();
        var client = Minecraft.getInstance();
        if (client.gui.hud.isHidden()) {
            return;
        }

        var camera = context.camera.pos;
        var end = camera.add(client.player.getViewVector(1).scale(64));
        for (var probe : passengers) {
            visible.add(new Outline(probe.move(-camera.x, -camera.y, -camera.z), 0xffffd869, true, null));
        }

        Draft target = null;
        double nearest = Double.POSITIVE_INFINITY;
        for (var d : drafts) {
            if (d.number == 0 || d.box.contains(camera)) {
                continue;
            }

            var hit = d.box.clip(camera, end);
            double dist = hit.isPresent() ? hit.get().distanceToSqr(camera) : Double.POSITIVE_INFINITY;
            if (dist < nearest) {
                nearest = dist;
                target = d;
            }
        }

        for (var d : drafts) {
            if (d.box.distanceToSqr(camera) > 256 * 256) {
                continue;
            }
            boolean outer = d.number == 0;
            boolean hover = d == target || outer && target == null && d.box.clip(camera, end).isPresent();
            var local = d.box.move(-camera.x, -camera.y, -camera.z);
            visible.add(new Outline(local, d.color, hover && !outer, hover && !outer ? local : null));
            if (hover && client.gui.screen() == null && !d.box.contains(camera)) {
                var card = cards.computeIfAbsent(d.number, unused -> new RegionCallout());
                card.conversation = d.title.isEmpty() ? "" : I18n.get("atelier.conversation.linked", d.title);
                var name = outer
                        ? I18n.get("atelier.scratch.plot", d.player)
                        : I18n.get("atelier.scratch.name", d.number);
                var size = outer ? I18n.get("atelier.scratch.count", drafts.size() - 1) : d.size;
                var state = outer ? I18n.get("atelier.scratch.viewing") : I18n.get("atelier.scratch." + d.state);
                card.update(context, d.box, name, I18n.get("atelier.owner", d.player), size, state, d.color, through,
                        now);
            }
        }

        cards.values().removeIf(card -> card.expired(now));
        order.addAll(cards.values());
    }

    private AABB follow(int id, AABB target) {
        var from = previous.get(id);
        if (from != null) {
            double f = fraction;
            target = new AABB(from.minX + (target.minX - from.minX) * f, from.minY + (target.minY - from.minY) * f,
                    from.minZ + (target.minZ - from.minZ) * f, from.maxX + (target.maxX - from.maxX) * f,
                    from.maxY + (target.maxY - from.maxY) * f, from.maxZ + (target.maxZ - from.maxZ) * f);
        }

        previous.put(id, target);
        return target;
    }

    void prepare(PreviewFrame context, List<Anchors.Anchor> entries, List<Anchors.Anchor> hits, long now) {
        var client = Minecraft.getInstance();
        var workspace = AtelierClient.session().workspace();
        through = workspace.throughBlocks();
        visible.clear();
        // Close half the remaining gap every 50 ms, independent of frame rate.
        fraction = (float) (1 - Math.pow(.5, Math.max(0, now - frame) / 50_000_000d));
        frame = now;
        if (!workspace.showRegions()) {
            clear();
            return;
        }
        if (entries.isEmpty() && !previous.isEmpty()) {
            previous.clear();
        }

        var camera = context.camera.pos;
        double far = context.camera.depthFar;
        gridRange = ProjectionRange.blocks(client.options.renderDistance().get());
        int overview = DistantView.overview();
        gridRange = Math.max(gridRange, overview);
        far = Math.max(far, overview);
        var sight = camera.add(client.player.getViewVector(1).scale(gridRange));
        var live = new HashSet<Integer>();
        var pointed = new HashSet<>(hits);

        for (var a : entries) {
            boolean invalid = anchors.dragging(a) && anchors.rejectedDrag() != null;
            var geometry = invalid ? anchors.rejectedDrag() : a;
            var target = geometry.bounds().aabb().inflate(.014);
            if (target.distanceToSqr(camera) > far * far) {
                continue;
            }

            live.add(a.id());
            var from = follow(a.id(), new AABB(geometry.from()));
            var to = follow(-a.id(), new AABB(geometry.to()));
            live.add(-a.id());
            var box = from.minmax(to).inflate(.014);
            // From inside there is no exterior silhouette to point at. Keep the outline and manual details.
            boolean inside = target.contains(camera) || box.contains(camera);
            boolean hover = !inside && pointed.contains(a);
            String activity = anchors.activity(a, now);
            int color = invalid ? 0xffff4357 : anchors.color(a, activity);
            visible.add(new Outline(box.move(-camera.x, -camera.y, -camera.z), color,
                    hover || (!inside && anchors.dragging(a)),
                    (hover || inside || anchors.dragging(a)
                            || (SelectionTool.active(client) || overview > 0) && target.clip(camera, sight).isPresent())
                                    ? box.move(-camera.x, -camera.y, -camera.z)
                                    : null));
            if (!invalid && anchors.editable(a) && SelectionTool.active(client)) {
                visible.add(new Outline(from.inflate(.032).move(-camera.x, -camera.y, -camera.z),
                        anchors.movingCorner(a, true) ? 0xffffd760 : 0xffff5362, true, null));
                visible.add(new Outline(to.inflate(.032).move(-camera.x, -camera.y, -camera.z),
                        anchors.movingCorner(a, false) ? 0xffffd760 : 0xff428aff, true, null));
            }

            if (hover && client.gui.screen() == null && !anchors.dragging()) {
                String detail = I18n.get(a.ai() ? "atelier.ai.creator" : "atelier.owner",
                        client.player.getName().getString());
                String permission = I18n.get("atelier.permission", I18n.get(anchors.permission(a).key));
                var linked = AtelierClient.session().conversations().linked(a.id());
                var card = cards.computeIfAbsent(a.id(), k -> new RegionCallout());
                card.conversation = linked == null ? "" : I18n.get("atelier.conversation.linked", linked.title());
                card.update(context, box, a.title(), detail,
                        permission, Anchors.state(activity),
                        color, through, now);
            }
        }

        var air = SelectionTool.cursorPreview(client);
        if (air != null && !anchors.dragging() && hits.stream().noneMatch(a -> a.isPoint() && a.from().equals(air))) {
            live.add(0);
            var cursor = follow(0, new AABB(air).inflate(.014));
            boolean valid = Anchors.selectable(air);
            visible.add(new Outline(cursor.move(-camera.x, -camera.y, -camera.z),
                    valid ? Anchors.IDLE_COLOR : 0xffff4357, !valid, null));
        }

        previous.keySet().retainAll(live);
        cards.entrySet().removeIf(e -> !live.contains(e.getKey()) || e.getValue().expired(now));
        order.clear();
        // Ray hit order can reverse every frame for nested or intersecting selections.
        order.addAll(cards.values());
    }

    private static void reserve(List<RegionCallout.Rect> placed,
            ScreenRectangle area) {
        if (area != null) {
            placed.add(new RegionCallout.Rect(area.left(), area.top(), area.width(), area.height()));
        }
    }

    boolean hud(GuiGraphicsExtractor g, int tipWidth, int tipHeight) {
        return hud(g, tipWidth, tipHeight, order, frame);
    }

    void projection(GuiGraphicsExtractor g, RegionCallout card, long now) {
        var all = new ArrayList<RegionCallout>();
        all.add(card);
        all.addAll(order);
        hud(g, 0, 0, all, now);
    }

    private boolean hud(GuiGraphicsExtractor g, int tipWidth, int tipHeight, List<RegionCallout> visibleCards,
            long now) {
        if (visibleCards.isEmpty()) {
            return false;
        }

        var placed = new ArrayList<RegionCallout.Rect>();
        var session = AtelierClient.session();
        int w = g.guiWidth();
        int h = g.guiHeight();
        var chat = session.workspace().chatBounds(w, h);
        var passive = chat == null
                ? null
                : new RegionCallout.Rect(chat.left(), chat.top(), chat.width(), chat.height());
        reserve(placed, session.workspace().notices().bounds(w));
        reserve(placed, SelectionTool.hintBounds());
        placed.add(new RegionCallout.Rect(w / 2 - 112, h - 44, 224, 44));
        if (tipWidth > 0) {
            placed.add(new RegionCallout.Rect((w - tipWidth) / 2, 8, tipWidth, tipHeight));
        }

        int occupied = placed.size();
        float[] bounds = {.5f, .5f, .5f, .5f};
        for (var card : visibleCards) {
            if (card.fresh(now)) {
                card.include(bounds);
            }
        }

        for (var card : visibleCards) {
            card.draw(g, placed, passive, bounds, now);
            if (placed.size() - occupied >= Math.max(2, h / 58 * 2)) {
                break;
            }
        }

        return placed.size() > occupied;
    }

    void render(PreviewFrame context, RenderType depthTestedFill) {
        if (visible.isEmpty()) {
            return;
        }
        var poses = new PoseStack();
        // Choose one pass so exposed and buried parts receive exactly the same tint.
        var fill = through ? THROUGH_FILL : depthTestedFill;
        var out = context.buffer(fill);
        for (var item : visible) {
            if (!item.active) {
                continue;
            }

            int color = item.color;
            PreviewGeometry.regionFaces(poses, out, item.box,
                    (color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, .16f);
        }
        lines(context, poses, through ? THROUGH_GRID : GRID, .55f);
        lines(context, poses, through ? THROUGH_EDGE : EDGE, 1f);
        lines(context, poses, through ? THROUGH_FOCUS : FOCUS, 1f);
    }

    private void lines(PreviewFrame context, PoseStack poses, RenderType type, float alpha) {
        float width = type == GRID || type == THROUGH_GRID ? 1.4f : type == FOCUS || type == THROUGH_FOCUS ? 3.5f : 2f;
        var out = context.buffer(type, width);
        for (var item : visible) {
            int tint = item.color;
            if (type == GRID || type == THROUGH_GRID) {
                if (item.grid != null) {
                    PreviewGeometry.grid(poses, out, item.grid, gridRange, .35f + .65f * ((tint >> 16) & 255) / 255f,
                            .35f + .65f * ((tint >> 8) & 255) / 255f, .35f + .65f * (tint & 255) / 255f, alpha);
                }

                continue;
            }
            if (item.active != (type == FOCUS || type == THROUGH_FOCUS)) {
                continue;
            }

            PreviewGeometry.lineBox(poses, out, item.box, (tint >> 16 & 255) / 255f, ((tint >> 8) & 255) / 255f,
                    (tint & 255) / 255f, alpha);
        }
    }
}
