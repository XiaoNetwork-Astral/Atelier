package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;

import org.joml.Matrix4f;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.PerspectiveProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.DraftLabel;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.protocol.Values;

final class RegionOverlay {
    private static final boolean IRIS = FabricLoader.getInstance().isModLoaded("iris");
    private static final DepthTestFunction THROUGH_DEPTH = IRIS
            ? DepthTestFunction.LEQUAL_DEPTH_TEST
            : DepthTestFunction.NO_DEPTH_TEST;
    private static final RenderType CONTRAST = outline("projection_contrast", 7, true);

    private PerspectiveProjectionMatrixBuffer xray;

    void close() {
        if (xray != null) {
            xray.close();
            xray = null;
        }
    }

    private void project(WorldRenderContext context, boolean through, Runnable draw) {
        if (!IRIS || !through) {
            draw.run();
            return;
        }

        // Iris has already drawn the hand at the middle of clip depth. Keep the overlay behind it,
        // but in front of terrain, without modifying the game's own projection buffer.
        if (xray == null) {
            xray = new PerspectiveProjectionMatrixBuffer("Atelier region projection");
        }
        var previous = RenderSystem.getProjectionMatrixBuffer();
        var type = RenderSystem.getProjectionType();
        var matrix = new Matrix4f().translation(0, 0, .32f).scale(1, 1, .12f).mul(context.projectionMatrix());
        RenderSystem.setProjectionMatrix(xray.getBuffer(matrix), type);
        try {
            draw.run();
        } finally {
            RenderSystem.setProjectionMatrix(previous, type);
        }
    }

    void focus(WorldRenderContext context, AABB cell) {
        project(context, true, () -> focus(cell, context.camera().getPosition()));
    }

    private void focus(AABB cell, Vec3 camera) {
        var buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        var box = cell.inflate(.017).move(-camera.x, -camera.y, -camera.z);
        var poses = new PoseStack();
        ShapeRenderer.renderLineBox(poses, buffers.getBuffer(CONTRAST), box, .09f, .06f, .01f, 1);
        buffers.endBatch(CONTRAST);
        ShapeRenderer.renderLineBox(poses, buffers.getBuffer(THROUGH_FOCUS), box, 1, .85f, .2f, 1);
        buffers.endBatch(THROUGH_FOCUS);
    }

    private static final RenderType EDGE = outline("region", 2.0, false);
    private static final RenderType GRID = outline("grid", 1.4, false);
    private static final RenderType FOCUS = outline("focus", 3.5, false);
    private static final RenderType THROUGH_EDGE = outline("through_edge", 2, true);
    private static final RenderType THROUGH_FOCUS = outline("through_focus", 3.5, true);
    private static final RenderType THROUGH_GRID = outline("through_grid", 1.4, true);
    private static final RenderType THROUGH_FILL = RenderType.create("atelier_region_through", 1536, false, true,
            RenderPipelines.register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(ResourceLocation.fromNamespaceAndPath("atelier", "region_through"))
                    .withVertexFormat(DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS)
                    .withDepthTestFunction(THROUGH_DEPTH)
                    .withCull(false).withDepthWrite(false).build()),
            RenderType.CompositeState.builder().createCompositeState(false));

    private static RenderType outline(String name, double thickness, boolean through) {
        var pipeline = RenderPipelines.register(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
                .withLocation(ResourceLocation.fromNamespaceAndPath("atelier", name))
                // Environmental fog can erase lines even after a successful depth test.
                .withFragmentShader(ResourceLocation.withDefaultNamespace("core/position_color"))
                .withDepthTestFunction(through ? THROUGH_DEPTH : DepthTestFunction.LEQUAL_DEPTH_TEST)
                .withDepthWrite(false).build());
        return RenderType.create("atelier_" + name, 1536, false, false, pipeline,
                RenderType.CompositeState.builder()
                        .setLineState(new RenderStateShard.LineStateShard(OptionalDouble.of(thickness)))
                        .createCompositeState(false));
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
                    DRAFT_COLORS[(drafts.size() - 1) % DRAFT_COLORS.length]));
        }

        cards.keySet().removeIf(id -> drafts.stream().noneMatch(d -> d.number == id));
    }

    void prepareScratch(WorldRenderContext context, long now) {
        frame = now;
        through = AtelierClient.session().workspace().throughBlocks();
        visible.clear();
        order.clear();
        var client = Minecraft.getInstance();
        if (client.options.hideGui) {
            return;
        }

        var camera = context.camera().getPosition();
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
            boolean outer = d.number == 0;
            boolean hover = d == target || outer && target == null && d.box.clip(camera, end).isPresent();
            var local = d.box.move(-camera.x, -camera.y, -camera.z);
            visible.add(new Outline(local, d.color, hover && !outer, hover && !outer ? local : null));
            if (hover && client.screen == null && !d.box.contains(camera)) {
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

    void prepare(WorldRenderContext context, List<Anchors.Anchor> entries, List<Anchors.Anchor> hits, long now) {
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

        var camera = context.camera().getPosition();
        double far = client.gameRenderer.getDepthFar();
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

            if (hover && client.screen == null && !anchors.dragging()) {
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

    boolean hud(GuiGraphics g, int tipWidth, int tipHeight) {
        return hud(g, tipWidth, tipHeight, order, frame);
    }

    void projection(GuiGraphics g, RegionCallout card, long now) {
        var all = new ArrayList<RegionCallout>();
        all.add(card);
        all.addAll(order);
        hud(g, 0, 0, all, now);
    }

    private boolean hud(GuiGraphics g, int tipWidth, int tipHeight, List<RegionCallout> visibleCards, long now) {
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

    void render(WorldRenderContext context, RenderType depthTestedFill) {
        if (!visible.isEmpty()) {
            project(context, through, () -> drawRegions(depthTestedFill));
        }
    }

    private void drawRegions(RenderType depthTestedFill) {
        var poses = new PoseStack();
        var renderer = Minecraft.getInstance();
        var buffers = renderer.renderBuffers().bufferSource();
        // Choose one pass so exposed and buried parts receive exactly the same tint.
        var fill = through ? THROUGH_FILL : depthTestedFill;
        var out = buffers.getBuffer(fill);
        for (var item : visible) {
            if (!item.active) {
                continue;
            }

            int color = item.color;
            PreviewGeometry.regionFaces(poses, out, item.box,
                    (color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, .16f);
        }
        buffers.endBatch(fill);
        lines(poses, through ? THROUGH_GRID : GRID, .55f);
        lines(poses, through ? THROUGH_EDGE : EDGE, 1f);
        lines(poses, through ? THROUGH_FOCUS : FOCUS, 1f);
    }

    private void lines(PoseStack poses, RenderType type, float alpha) {
        var buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        var out = buffers.getBuffer(type);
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

            ShapeRenderer.renderLineBox(poses, out, item.box, (tint >> 16 & 255) / 255f, ((tint >> 8) & 255) / 255f,
                    (tint & 255) / 255f, alpha);
        }
        buffers.endBatch(type);
    }
}
