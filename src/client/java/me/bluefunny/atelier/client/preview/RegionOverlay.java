package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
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
import net.minecraft.core.BlockPos;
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
    private static final double FOCUS_MARGIN = .017;

    void focus(PreviewFrame context, AABB cell, Vec3 camera) {
        var box = cell.inflate(FOCUS_MARGIN).move(-camera.x, -camera.y, -camera.z);
        var poses = new PoseStack();
        PreviewGeometry.lineBox(poses, context.buffer(CONTRAST, 7f), box, .09f, .06f, .01f, 1);
        PreviewGeometry.lineBox(poses, context.buffer(THROUGH_FOCUS, 3.5f), box, 1, .85f, .2f, 1);
    }

    void conflicts(PreviewFrame context, Collection<BlockPos> positions) {
        var camera = context.camera.pos;
        var poses = new PoseStack();
        var contrast = context.buffer(CONTRAST, 7f);
        var lines = context.buffer(THROUGH_FOCUS, 3.5f);
        for (var pos : positions) {
            double x = pos.getX() - camera.x;
            double y = pos.getY() - camera.y;
            double z = pos.getZ() - camera.z;
            var box = new AABB(x - FOCUS_MARGIN, y - FOCUS_MARGIN, z - FOCUS_MARGIN,
                    x + 1 + FOCUS_MARGIN, y + 1 + FOCUS_MARGIN, z + 1 + FOCUS_MARGIN);
            PreviewGeometry.lineBox(poses, contrast, box, .09f, .06f, .01f, 1);
            PreviewGeometry.lineBox(poses, lines, box, 1, .85f, .2f, 1);
        }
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

    private record Outline(AABB box, int color, boolean active, float grid) {
    }

    record BoundsPreview(int region, AABB original, AABB proposed, float reveal, float actual) {
    }

    private record Adjustment(AABB current, AABB proposed, float opacity) {
    }

    private static final float PREVIEW_RED = .50f;
    private static final float PREVIEW_GREEN = .95f;
    private static final float PREVIEW_BLUE = .89f;

    private final List<Outline> visible = new ArrayList<>();
    private final List<AABB> visiblePeers = new ArrayList<>();
    private final Map<Integer, BoundsPreview> pending = new HashMap<>();
    private final List<Adjustment> adjustments = new ArrayList<>();
    private final List<PreviewGeometry.Guide> guides = new ArrayList<>();
    private final List<RegionCallout.Dimension> dimensions = new ArrayList<>();
    private final Map<Integer, AABB> previous = new LinkedHashMap<>();
    private final Map<Integer, RegionCallout> cards = new LinkedHashMap<>();
    private final List<RegionCallout> order = new ArrayList<>();
    private final Anchors anchors;
    private long frame;
    private float fraction;
    private int gridRange;
    private double adjustmentRange;
    private boolean through;

    RegionOverlay(Anchors anchors) {
        this.anchors = anchors;
    }

    void clear() {
        visible.clear();
        visiblePeers.clear();
        clearAdjustments();
        previous.clear();
        cards.clear();
        order.clear();
        frame = 0;
    }

    void clearAdjustments() {
        pending.clear();
        adjustments.clear();
        guides.clear();
        dimensions.clear();
    }

    private record Draft(int number, AABB box, String player, String title, String state) {
    }

    private Draft draft;
    private final List<AABB> passengers = new ArrayList<>();

    void scratch(JsonObject layout) {
        passengers.clear();
        if (layout == null) {
            draft = null;
            clear();
            return;
        }

        var item = layout.getAsJsonObject("draft");
        String player = Values.required(layout, "player");
        int number = item.get("number").getAsInt();
        var box = Values.box(item).aabb();
        if (draft == null || draft.number != number || !draft.player.equals(player) || !draft.box.equals(box)) {
            clear();
        }
        draft = new Draft(number, box, player, DraftLabel.fit(item, Minecraft.getInstance().font, 148),
                Values.required(item, "state"));

        if (item.has("probes")) {
            for (var route : item.getAsJsonArray("probes")) {
                var feet = route.getAsJsonArray();
                double x = box.minX + feet.get(0).getAsDouble();
                double y = box.minY + feet.get(1).getAsDouble();
                double z = box.minZ + feet.get(2).getAsDouble();
                passengers.add(new AABB(x - .3, y, z - .3, x + .3, y + 1.8, z + .3));
            }
        }
    }

    void renderScratch(PreviewFrame context, RenderType depthTestedFill) {
        frame = System.nanoTime();
        visible.clear();
        visiblePeers.clear();
        clearAdjustments();
        order.clear();
        var client = Minecraft.getInstance();
        if (draft == null || client.gui.hud.isHidden()) {
            return;
        }

        var workspace = AtelierClient.session().workspace();
        var camera = context.camera.pos;
        if (workspace.showRegions() && PreviewGeometry.nearScratchBoundary(draft.box, camera)) {
            PreviewGeometry.scratchBoundary(new PoseStack(), context.buffer(depthTestedFill), draft.box, camera);
        }

        if (!passengers.isEmpty()) {
            through = workspace.throughBlocks();
            for (var probe : passengers) {
                visible.add(new Outline(probe.move(-camera.x, -camera.y, -camera.z), 0xffffd869, true, 0));
            }
            render(context, depthTestedFill);
        }

        if (workspace.showCards() && client.gui.screen() == null) {
            var card = cards.computeIfAbsent(draft.number, unused -> new RegionCallout());
            card.scratch(I18n.get("atelier.scratch.name", draft.number), I18n.get("atelier.owner", draft.player),
                    I18n.get("atelier.scratch." + draft.state),
                    draft.title.isEmpty() ? "" : I18n.get("atelier.conversation.linked", draft.title), frame);
            order.add(card);
        }
    }

    private AABB follow(int id, AABB target) {
        var from = previous.get(id);
        if (from != null) {
            target = interpolate(from, target, fraction);
        }

        previous.put(id, target);
        return target;
    }

    private static AABB interpolate(AABB from, AABB to, double f) {
        if (f == 0) {
            return from;
        }
        if (f == 1) {
            return to;
        }

        return new AABB(from.minX + (to.minX - from.minX) * f, from.minY + (to.minY - from.minY) * f,
                from.minZ + (to.minZ - from.minZ) * f, from.maxX + (to.maxX - from.maxX) * f,
                from.maxY + (to.maxY - from.maxY) * f, from.maxZ + (to.maxZ - from.maxZ) * f);
    }

    void prepare(PreviewFrame context, List<Anchors.Anchor> entries, Anchors.Anchor pointed,
            List<BoundsPreview> previews, long now) {
        var client = Minecraft.getInstance();
        var workspace = AtelierClient.session().workspace();
        through = workspace.throughBlocks();
        visible.clear();
        visiblePeers.clear();
        clearAdjustments();
        // Close half the remaining gap every 50 ms, independent of frame rate.
        fraction = (float) (1 - Math.pow(.5, Math.max(0, now - frame) / 50_000_000d));
        frame = now;
        if (!workspace.showRegions()) {
            clear();
            return;
        }
        for (var preview : previews) {
            if (!preview.original.equals(preview.proposed)) {
                pending.put(preview.region, preview);
            }
        }

        var camera = context.camera.pos;
        int overview = DistantView.overview();
        gridRange = Math.max(ProjectionRange.blocks(client.options.renderDistance().get()), overview);
        adjustmentRange = Math.max(context.camera.depthFar, overview);
        double farSquared = adjustmentRange * adjustmentRange;
        var peers = AtelierClient.outlines();
        var frustum = context.camera.cullFrustum;
        for (var outline : peers.entries()) {
            if (!peers.shown(outline)) {
                continue;
            }
            var box = outline.bounds().aabb().inflate(.035);
            if (box.distanceToSqr(camera) <= farSquared && (frustum == null || frustum.isVisible(box))) {
                visiblePeers.add(box.move(-camera.x, -camera.y, -camera.z));
            }
        }

        var sight = overview > 0 ? camera.add(client.player.getViewVector(1).scale(gridRange)) : null;
        var live = new HashSet<Integer>();

        for (var a : entries) {
            if (!anchors.shown(a)) {
                continue;
            }
            var preview = pending.get(a.id());
            if (preview != null) {
                // The live anchor, not the displayed proposal, supplies the first ordinary frame afterward.
                previous.remove(a.id());
                previous.remove(-a.id());
                prepareAdjustment(preview, camera, farSquared);
            }

            boolean dragging = anchors.dragging(a);
            boolean invalid = dragging && anchors.rejectedDrag() != null;
            var geometry = invalid ? anchors.rejectedDrag() : a;
            var target = geometry.bounds().aabb().inflate(.014);
            if (target.distanceToSqr(camera) > farSquared) {
                continue;
            }

            live.add(a.id());
            var box = target;
            boolean hover = a.equals(pointed);
            String activity = anchors.activity(a);
            int color = invalid ? 0xffff4357 : anchors.color(a, activity);
            if (preview == null) {
                live.add(-a.id());
                var from = follow(a.id(), new AABB(geometry.from()));
                var to = follow(-a.id(), new AABB(geometry.to()));
                box = from.minmax(to).inflate(.014);
                boolean inside = target.contains(camera) || box.contains(camera);
                float grid = hover || dragging || sight != null && target.clip(camera, sight).isPresent()
                        ? 1
                        : inside
                                ? Math.max(PreviewGeometry.gridInterior(target, camera),
                                        PreviewGeometry.gridInterior(box, camera))
                                : 0;
                visible.add(new Outline(box.move(-camera.x, -camera.y, -camera.z), color,
                        hover || (!inside && dragging), grid));
                if (!invalid && anchors.editable(a) && SelectionTool.active(client)) {
                    visible.add(new Outline(from.inflate(.032).move(-camera.x, -camera.y, -camera.z),
                            anchors.movingCorner(a, true) ? 0xffffd760 : 0xffff5362, true, 0));
                    visible.add(new Outline(to.inflate(.032).move(-camera.x, -camera.y, -camera.z),
                            anchors.movingCorner(a, false) ? 0xffffd760 : 0xff428aff, true, 0));
                }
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

        for (var guide : guides) {
            var label = RegionCallout.dimension(context, guide, through);
            if (label != null) {
                dimensions.add(label);
            }
        }

        var air = SelectionTool.cursorPreview(client);
        if (air != null && !anchors.dragging()
                && (pointed == null || !pointed.isPoint() || !pointed.from().equals(air))) {
            live.add(0);
            var cursor = follow(0, new AABB(air).inflate(.014));
            boolean valid = Anchors.selectable(air);
            visible.add(new Outline(cursor.move(-camera.x, -camera.y, -camera.z),
                    valid ? Anchors.IDLE_COLOR : 0xffff4357, !valid, 0));
        }

        previous.keySet().retainAll(live);
        cards.entrySet().removeIf(e -> !live.contains(e.getKey()) || e.getValue().expired(now));
        order.clear();
        // Ray hit order can reverse every frame for nested or intersecting selections.
        order.addAll(cards.values());
    }

    private void prepareAdjustment(BoundsPreview preview, Vec3 camera, double farSquared) {
        var current = interpolate(preview.original, preview.proposed, preview.actual);
        var proposed = interpolate(preview.original, preview.proposed, preview.reveal);
        if (current.distanceToSqr(camera) > farSquared && proposed.distanceToSqr(camera) > farSquared) {
            return;
        }

        var local = current.move(-camera.x, -camera.y, -camera.z);
        if (current.equals(proposed)) {
            adjustments.add(new Adjustment(local, null, 0));
            return;
        }

        var ghost = proposed.move(-camera.x, -camera.y, -camera.z);
        float delta = preview.reveal - preview.actual;
        adjustments.add(new Adjustment(local, ghost, Math.min(1, delta * 3)));
        if (delta > .51f) {
            PreviewGeometry.adjustmentGuides(local, ghost, preview.original, preview.proposed,
                    (delta - .5f) * 2, guides);
        }
    }

    private static RegionCallout.Rect reserve(List<RegionCallout.Rect> placed, ScreenRectangle area) {
        if (area == null) {
            return null;
        }
        var reserved = new RegionCallout.Rect(area.left(), area.top(), area.width(), area.height());
        placed.add(reserved);
        return reserved;
    }

    void adjustmentHud(GuiGraphicsExtractor g) {
        if (dimensions.isEmpty()) {
            return;
        }

        var workspace = AtelierClient.session().workspace();
        var placed = new ArrayList<RegionCallout.Rect>();
        int w = g.guiWidth();
        int h = g.guiHeight();
        reserve(placed, workspace.chatBounds(w, h));
        reserve(placed, workspace.notices().hudBounds(w));
        reserve(placed, SelectionTool.hintBounds());
        placed.add(new RegionCallout.Rect(w / 2 - 112, h - 44, 224, 44));
        placed.add(new RegionCallout.Rect(w / 2 - 12, h / 2 - 12, 24, 24));
        for (var label : dimensions) {
            label.draw(g, placed);
        }
    }

    boolean hud(GuiGraphicsExtractor g, int tipWidth, int tipHeight) {
        return hud(g, tipWidth, tipHeight, null, frame);
    }

    void projection(GuiGraphicsExtractor g, RegionCallout card, long now) {
        hud(g, 0, 0, card, now);
    }

    private boolean hud(GuiGraphicsExtractor g, int tipWidth, int tipHeight, RegionCallout projection, long now) {
        if (projection == null && order.isEmpty()) {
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
        var notices = reserve(placed, session.workspace().notices().hudBounds(w));
        reserve(placed, SelectionTool.hintBounds());
        placed.add(new RegionCallout.Rect(w / 2 - 112, h - 44, 224, 44));
        if (tipWidth > 0) {
            placed.add(new RegionCallout.Rect((w - tipWidth) / 2, 8, tipWidth, tipHeight));
        }

        float[] bounds = {.5f, .5f, .5f, .5f};
        if (projection != null && projection.fresh(now)) {
            projection.include(bounds);
        }
        for (var card : order) {
            if (card.fresh(now)) {
                card.include(bounds);
            }
        }

        var focus = projection == null ? null : projection.draw(g, placed, passive, notices, null, bounds, now);
        int visible = focus == null ? 0 : 1;
        if (focus != null && !focus.equals(placed.getLast())) {
            placed.add(focus);
        }
        int limit = Math.max(2, h / 58 * 2);
        for (var card : order) {
            if (card.draw(g, placed, passive, notices, focus, bounds, now) != null && ++visible >= limit) {
                break;
            }
        }

        return visible > 0;
    }

    void render(PreviewFrame context, RenderType depthTestedFill) {
        if (visible.isEmpty() && adjustments.isEmpty() && visiblePeers.isEmpty()) {
            return;
        }

        var poses = new PoseStack();
        if (!visiblePeers.isEmpty()) {
            var peerLines = context.buffer(through ? THROUGH_EDGE : EDGE, 1.5f);
            for (var box : visiblePeers) {
                PreviewGeometry.lineBox(poses, peerLines, box, 243 / 255f, 130 / 255f, 73 / 255f, .78f);
            }
        }
        if (visible.isEmpty() && adjustments.isEmpty()) {
            return;
        }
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
        for (var adjustment : adjustments) {
            if (adjustment.proposed != null) {
                PreviewGeometry.adjustmentFaces(poses, out, adjustment.current, adjustment.proposed,
                        PREVIEW_RED, PREVIEW_GREEN, PREVIEW_BLUE, .14f * adjustment.opacity);
            }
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
                if (item.grid > 0) {
                    PreviewGeometry.grid(poses, out, item.box, gridRange, .35f + .65f * ((tint >> 16) & 255) / 255f,
                            .35f + .65f * ((tint >> 8) & 255) / 255f, .35f + .65f * (tint & 255) / 255f,
                            alpha * item.grid);
                }
                continue;
            }
            if (item.active != (type == FOCUS || type == THROUGH_FOCUS)) {
                continue;
            }

            PreviewGeometry.lineBox(poses, out, item.box, (tint >> 16 & 255) / 255f, ((tint >> 8) & 255) / 255f,
                    (tint & 255) / 255f, alpha);
        }
        if (type == EDGE || type == THROUGH_EDGE) {
            for (var adjustment : adjustments) {
                PreviewGeometry.lineBox(poses, out, adjustment.current, .52f, .73f, 1, 1);
                if (adjustment.proposed != null) {
                    PreviewGeometry.adjustmentEdges(poses, out, adjustment.current, adjustment.proposed,
                            adjustmentRange, PREVIEW_RED, PREVIEW_GREEN, PREVIEW_BLUE, adjustment.opacity);
                }
            }
            for (var guide : guides) {
                PreviewGeometry.adjustmentArrow(poses, out, guide, PREVIEW_RED, PREVIEW_GREEN, PREVIEW_BLUE);
            }
        }
    }
}
