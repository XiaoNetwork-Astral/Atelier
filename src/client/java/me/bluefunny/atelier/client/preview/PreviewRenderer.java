package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.BedGeometry;
import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.Design;
import me.bluefunny.atelier.client.ui.Panel;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.server.ScratchSpace;

public final class PreviewRenderer {
    private static final ResourceLocation HOVER_HUD = ResourceLocation.fromNamespaceAndPath(
            "atelier", "preview_hover");
    private static final int MAX_TRANSIENT_ACTIONS = 32;
    private static final int FRAME_CELLS = 4096;
    private double rangeSquared;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final RenderPipeline MODEL_PIPELINE = RenderPipelines.register(RenderPipeline.builder(
            RenderPipelines.ENTITY_SNIPPET).withLocation("atelier/preview_model")
            .withFragmentShader(ResourceLocation.fromNamespaceAndPath("atelier", "core/preview_model"))
            .withSampler("Sampler1")
            .withBlend(BlendFunction.TRANSLUCENT).withCull(true).withDepthWrite(false).build());
    private static final RenderPipeline COLOR_PIPELINE = RenderPipelines.register(RenderPipeline.builder(
            RenderPipelines.DEBUG_FILLED_SNIPPET).withLocation("atelier/preview_color")
            .withVertexFormat(DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS)
            .withCull(false).withDepthWrite(false).build());
    private static final RenderType MODEL_TYPE = RenderType.create("atelier_preview_model", 1536, false, true,
            MODEL_PIPELINE, RenderType.CompositeState.builder().setTextureState(RenderStateShard.BLOCK_SHEET)
                    .setLightmapState(RenderStateShard.LIGHTMAP).setOverlayState(RenderStateShard.OVERLAY)
                    .createCompositeState(false));
    private static final RenderType COLOR_TYPE = RenderType.create("atelier_preview_color", 1536, false, true,
            COLOR_PIPELINE, RenderType.CompositeState.builder().createCompositeState(false));
    private static final ResourceLocation MATERIALIZE = ResourceLocation.fromNamespaceAndPath("atelier",
            "core/materialize");
    private static final RenderPipeline DISSOLVE = RenderPipelines
            .register(RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(ResourceLocation.fromNamespaceAndPath("atelier", "materialize"))
                    .withVertexShader(MATERIALIZE).withFragmentShader(MATERIALIZE).withSampler("Sampler0")
                    .withVertexFormat(DefaultVertexFormat.POSITION_TEX_COLOR, VertexFormat.Mode.QUADS)
                    .withBlend(BlendFunction.TRANSLUCENT).withCull(true).withDepthWrite(false).build());
    private static final RenderType DISSOLVE_TYPE = RenderType.create("atelier_materialize", 1536, false, true,
            DISSOLVE,
            RenderType.CompositeState.builder().setTextureState(RenderStateShard.BLOCK_SHEET)
                    .createCompositeState(false));

    private final Anchors anchors;
    private final RegionOverlay overlay;

    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private final Map<BlockState, ModelParts> models = new HashMap<>();
    private final ConstructionEffects effects = new ConstructionEffects();
    private final RegionCallout projectionCard = new RegionCallout();
    private boolean projectedCell;
    private long renderedAt;
    private String hoverTitle;
    private Preview hoverSource;
    private String hoverDetail;
    private String hoverPart;
    private long hoverTime;
    private boolean hoverRemoval;
    private boolean hoverRetained;
    private boolean registered;

    private final Workspace workspace;

    public PreviewRenderer(Anchors anchors, Workspace workspace) {
        this.workspace = workspace;
        this.anchors = anchors;
        this.overlay = new RegionOverlay(anchors);
    }

    private final ProjectionLayers layers = new ProjectionLayers();
    private AABB focus;

    private float thickness(Preview p, Preview.Cell c) {
        return p.projection ? (float) Math.clamp(c.layer.ceiling - c.pos.getY(), 0d, 1d) : 1f;
    }

    public void layer(int direction, Design design) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }

        layers.update(anchors, previews.values(), System.nanoTime());
        layers.step(direction, player.getEyePosition());
        focus = null;
        hoverTitle = null;
    }

    public void scratch(JsonObject layout) {
        overlay.scratch(layout);
        focus = null;
        hoverTitle = null;
        projectedCell = false;
    }

    public void register() {
        if (registered) {
            return;
        }
        registered = true;
        WorldRenderEvents.AFTER_ENTITIES.register(this::renderWorld);
        // LAST is still inside the main pass on 1.21.8. Clouds run after it.
        WorldRenderEvents.END.register(context -> {
            var stack = RenderSystem.getModelViewStack();
            stack.pushMatrix();
            try {
                stack.mul(context.positionMatrix());
                renderRegions(context);
            } finally {
                stack.popMatrix();
            }
        });

        Workspace.hud(VanillaHudElements.SUBTITLES, HOVER_HUD,
                (graphics, tick) -> {
                    if (Minecraft.getInstance().screen != null || !workspace.showCards()) {
                        return;
                    }

                    var level = Minecraft.getInstance().level;
                    if (level != null && ScratchSpace.isScratch(level.dimension())) {
                        overlay.hud(graphics, 0, 0);
                        return;
                    }
                    if (projectedCell && hoverSource != null && hoverTitle != null && hoverSource.projectionVisible()
                            && !projectionCard.expired(renderedAt)) {
                        overlay.projection(graphics, projectionCard, renderedAt);
                        return;
                    }

                    float opacity = (float) Math.max(0, 1 - (System.nanoTime() - hoverTime) / 500_000_000.0);
                    if (projectedCell || hoverTitle == null || opacity <= 0.02f
                            || hoverSource != null && !hoverSource.projectionVisible()) {
                        if (workspace.showCards()) {
                            overlay.hud(graphics, 0, 0);
                        }

                        return;
                    }
                    Minecraft client = Minecraft.getInstance();
                    int textWidth = Math.max(client.font.width(hoverTitle), client.font.width(hoverDetail));
                    if (hoverPart != null) {
                        textWidth = Math.max(textWidth, client.font.width(hoverPart));
                    }

                    int width = Math.min(Math.min(248, graphics.guiWidth() - 12), textWidth + 20);
                    int height = hoverPart == null ? 31 : 43;
                    int cx = graphics.guiWidth() / 2;
                    int cy = graphics.guiHeight() / 2;
                    var chat = workspace.chatBounds(graphics.guiWidth(),
                            graphics.guiHeight());
                    boolean left = chat != null && chat.left() < cx + width + 44 && chat.left() + chat.width() > cx;
                    int x = Math.clamp(left ? cx - width - 44 : cx + 44, 4, graphics.guiWidth() - width - 4);
                    int y = Math.max(4, cy - height - 22);
                    if (workspace.showCards() && (hoverSource == null || !hoverSource.projection)
                            && overlay.hud(graphics, width, height)) {
                        x = (graphics.guiWidth() - width) / 2;
                        y = 8;
                    }

                    int accent = Panel.alpha(hoverRemoval ? 0xffff9097 : hoverRetained ? 0xff78e7b0 : Panel.AQUA,
                            opacity);
                    int detailColor = Panel.alpha(Panel.MUTED, opacity);
                    Panel.callout(graphics, x, y, width, height, accent, left, opacity);
                    graphics.enableScissor(x + 6, y, x + width - 6, y + height);
                    graphics.drawString(client.font, Panel.fit(client.font, hoverTitle, width - 16), x + 8,
                            y + 6, Panel.alpha(Panel.AQUA, opacity), false);
                    graphics.drawString(client.font, Panel.fit(client.font, hoverDetail, width - 16), x + 8, y + 18,
                            detailColor, false);
                    if (hoverPart != null) {
                        graphics.drawString(client.font, Panel.fit(client.font, hoverPart, width - 16), x + 8, y + 30,
                                detailColor, false);
                    }

                    graphics.disableScissor();
                });
    }

    public void receive(JsonObject event) {
        receive(event, null);
    }

    public void receive(JsonObject event, Design design) {
        JsonObject copy = event.deepCopy();
        Minecraft.getInstance().execute(() -> apply(copy, design));
    }

    public void clear() {
        Minecraft.getInstance().execute(() -> {
            effects.clear();
            previews.clear();
            layers.clear();
            focus = null;
            models.clear();
            hoverTitle = null;
            hoverSource = null;
            overlay.clear();

        });
    }

    private void apply(JsonObject event, Design design) {
        if (event.has("effects")) {
            effects.receive(event.getAsJsonArray("effects"), System.nanoTime());
        }
        if (event.has("dismissWindow")) {
            String root = event.get("dismissWindow").getAsString();
            removeWindow(root);
            return;
        }
        if (event.has("dismiss")) {
            removeWindow(event.get("dismiss").getAsString());
            layers.dirty = true;
            var removed = previews.remove(event.get("dismiss").getAsString());
            if (removed != null && hoverSource == removed) {
                hoverTitle = null;
                hoverSource = null;
            }

            return;
        }
        if (!event.has("action")) {
            return;
        }

        String id = event.get("action").getAsString();
        Preview preview = previews.get(id);
        if (event.has("stream") && design == null) {
            return;
        }
        if (event.has("stream") && event.has("section")) {
            long revision = event.get("stream").getAsLong();
            if (preview == null || preview.revision != revision || design != preview.design) {
                return;
            }

            String key = id + "/" + event.get("section").getAsLong();
            layers.dirty = true;
            var old = previews.remove(key);
            if (old != null && old == hoverSource) {
                clearHover();
            }

            if (event.has("runs") || event.has("coverage")) {
                var section = new Preview();
                section.streamRoot = id;
                section.design = design;
                section.revision = revision;
                section.label = preview.label;
                section.bounds = preview.bounds;
                event.addProperty("phase", "preview");
                section.apply(event, System.nanoTime());
                if (event.has("coverage")) {
                    section.coverage = new ProjectionCoverage(event);
                }

                previews.put(key, section);
            }
            return;
        }
        if (preview != null && (preview.heights != null || event.has("stream"))
                && (!event.has("stream") || preview.revision != event.get("stream").getAsLong())) {
            removeWindow(id);
            previews.remove(id);
            preview = null;
        }

        if (preview == null) {
            if (event.has("personal") && !event.has("cells") && !event.has("stream")) {
                return;
            }
            if (Preview.terminal(event.get("phase").getAsString())) {
                return;
            }
            if (!event.has("design") && previews.size() >= MAX_TRANSIENT_ACTIONS
                    && previews.values().stream().filter(p -> !p.projection).count() >= MAX_TRANSIENT_ACTIONS) {
                var victim = previews.entrySet().stream().filter(e -> !e.getValue().projection).findFirst();
                if (victim.isEmpty()) {
                    return;
                }

                previews.remove(victim.get().getKey());
            }
            preview = new Preview();
            previews.put(id, preview);
        }

        if (design != null) {
            preview.design = design;
        }
        layers.dirty |= preview.projection || event.has("design");
        preview.apply(event, System.nanoTime());
        if (hoverSource == preview && !preview.showsSelection()) {
            hoverTitle = null;
            hoverSource = null;
        }

        if (hoverSource == preview) {
            hoverDetail = progress(preview);
            if (event.has("cells")) {
                hoverPart = null;
            }
        }
    }

    private void clearHover() {
        hoverTitle = null;
        hoverSource = null;
    }

    private void removeWindow(String root) {
        layers.dirty |= previews.values().removeIf(p -> {
            if (!root.equals(p.streamRoot)) {
                return false;
            }
            if (p == hoverSource) {
                clearHover();
            }

            return true;
        });
    }

    private static String progress(Preview preview) {
        return I18n.get("atelier.preview." + preview.phase) + "  " + preview.changed + " / " + preview.planned;
    }

    private void renderWorld(WorldRenderContext context) {
        if (context.matrixStack() == null || context.consumers() == null || context.camera() == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null
                || ScratchSpace.isScratch(client.level.dimension())) {
            return;
        }

        long now = System.nanoTime();
        layers.dirty |= previews.values().removeIf(preview -> preview.expired(now));
        layers.update(anchors, previews.values(), now);
        Vec3 camera = context.camera().getPosition();
        Vec3 eye = client.player.getEyePosition();
        Vec3 end = eye.add(client.player.getViewVector(1).scale(Anchors.HOVER_DISTANCE));
        Hover precise = new Hover(eye, end);
        Hover estimate = new Hover(eye, end);

        PoseStack poses = context.matrixStack();
        poses.pushPose();
        poses.translate(-camera.x, -camera.y, -camera.z);
        if (!client.options.hideGui) {
            AtelierClient.session().conversations().active().editorOverlays()
                    .render(context, now);
        }

        VertexConsumer lines = context.consumers().getBuffer(RenderType.secondaryBlockOutline());
        int range = ProjectionRange.blocks(client.options.renderDistance().get());
        rangeSquared = range * range;
        int visible = 0;
        for (Preview preview : previews.values()) {
            preview.collectNearby(camera, rangeSquared);
            if (!preview.nearby.isEmpty()) {
                visible++;
            }
        }

        int allowance = FRAME_CELLS / Math.max(1, visible);
        for (Preview preview : previews.values()) {
            if (preview.coverage != null || !preview.showsSelection() || !preview.projectionVisible()) {
                continue;
            }

            double reveal = preview.reveal(now);
            boolean limited = drawSelection(context, poses, lines, preview, camera, reveal,
                    preview.projection ? Integer.MAX_VALUE : allowance, precise);
            if (preview.approximate() || limited) {
                drawEstimate(poses, lines, preview, camera, estimate);
            }
        }

        renderedAt = now;
        showHover(context, client, precise.preview == null ? estimate : precise, now);

        TintConsumer tint = new TintConsumer(context.consumers().getBuffer(MODEL_TYPE));
        for (Preview preview : previews.values()) {
            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                float height = thickness(preview, cell);
                boolean cut = preview.projection && cell.pos.getY() + 1 >= cell.layer.ceiling;
                if (!cell.biomeOnly() && !cell.removal() && (cell.hiddenFaces != 63 || cut)
                        && cell.distance + 1 <= reveal) {
                    if (cell.state.getBlock() instanceof BedBlock) {
                        poses.pushPose();
                        poses.translate(cell.pos.getX(), cell.pos.getY(), cell.pos.getZ());
                        poses.scale(1, height, 1);
                        BedGeometry.draw(cell.state, cell.pos, poses,
                                new TintConsumer(context.consumers().getBuffer(
                                        RenderType.entityTranslucent(Sheets.BED_SHEET))));
                        poses.popPose();
                        tint = new TintConsumer(context.consumers().getBuffer(MODEL_TYPE));
                    } else {
                        drawModel(client, poses, tint, cell, height, cut);
                    }
                }
            }
        }

        effects.advance(now, camera, cell -> inView(context, cell, camera),
                cell -> client.level.hasChunkAt(cell.pos) && client.level.getBlockState(cell.pos) == cell.state);
        float strength = (float) Math.clamp(Math.sqrt(16d / Math.max(1, effects.size())), .46, 1);
        VertexConsumer color = context.consumers().getBuffer(COLOR_TYPE);
        for (Preview preview : previews.values()) {
            if (preview.coverage != null && preview.projectionVisible()) {
                drawCoverage(context, poses, color, preview.coverage, camera);
            }

            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                double fraction = Math.min(1, reveal - cell.distance);
                if (!cell.biomeOnly() && !cell.removal() && fraction < 1) {
                    float height = thickness(preview, cell);
                    if (height < 1) {
                        poses.pushPose();
                        poses.translate(0, cell.pos.getY() * (1 - height), 0);
                        poses.scale(1, height, 1);
                    }

                    drawFill(poses, color, cell, fraction);
                    if (height < 1) {
                        poses.popPose();
                    }
                }
            }
        }

        effects.visit((cell, time) -> {
            if (shell(cell) && inView(context, cell, camera) && client.level.getBlockState(cell.pos) == cell.state) {
                drawShell(poses, color, cell, time, strength, context.camera());
            }
        });
        VertexConsumer veil = context.consumers().getBuffer(DISSOLVE_TYPE);
        effects.visit((cell, time) -> {
            if (!shell(cell) && inView(context, cell, camera)) {
                drawDissolve(client, poses, veil, cell, time, strength);
            }
        });

        poses.popPose();
    }

    private void drawCoverage(WorldRenderContext context, PoseStack poses, VertexConsumer out,
            ProjectionCoverage coverage, Vec3 camera) {
        if (ProjectionRange.horizontalSquared(coverage.bounds, camera) > rangeSquared
                || context.frustum() != null && !context.frustum().isVisible(coverage.bounds)) {
            return;
        }

        for (var span : coverage.spans) {
            var box = span.box;
            if (span.layer != null && span.layer.ceiling < box.maxY) {
                if (span.layer.ceiling <= box.minY) {
                    continue;
                }

                box = box.setMaxY(span.layer.ceiling);
            }
            if (ProjectionRange.horizontalSquared(box, camera) <= rangeSquared) {
                PreviewGeometry.boxFaces(poses, out, box, span.removal ? 1 : .46f, span.removal ? .36f : .76f,
                        span.removal ? .31f : .96f, .25f);
            }
        }
    }

    private boolean drawSelection(WorldRenderContext context, PoseStack poses, VertexConsumer lines,
            Preview preview, Vec3 camera, double reveal, int allowance, Hover hover) {
        boolean limited = false;
        for (Preview.Section section : preview.nearby) {
            if (context.frustum() != null && !context.frustum().isVisible(section.bounds)) {
                continue;
            }

            boolean tryHover = hover.near(section.bounds);
            for (Preview.Cell cell : section.cells) {
                float height = thickness(preview, cell);
                if (height <= 0) {
                    continue;
                }

                double fraction = reveal - cell.distance;
                if (fraction <= 0 || !preview.pending(cell)
                        || ProjectionRange.horizontalSquared(cell.box, camera) > rangeSquared) {
                    continue;
                }

                AABB first = cell.box;
                AABB second = null;
                if (fraction < 1) {
                    boolean turn = cell.enter != cell.exit;
                    first = PreviewGeometry.slice(cell.box, cell.enter, 0, turn ? Math.min(0.5, fraction) : fraction);
                    if (turn && fraction > 0.5) {
                        second = PreviewGeometry.slice(cell.box, cell.exit, 0.5, fraction);
                    }
                }

                if (height < 1) {
                    first = first.setMaxY(first.minY + height);
                }
                if (tryHover) {
                    hover.test(preview, first, cell, false, cell.removal());
                    if (second != null) {
                        hover.test(preview, second, cell, false, cell.removal());
                    }
                }

                if (preview.drawn.size() >= allowance) {
                    limited = true;
                    continue;
                }
                preview.drawn.add(cell);
                if (fraction >= 1 && height >= 1) {
                    drawEdges(poses, lines, cell);
                } else {
                    float r = cell.biomeOnly() ? .32f : cell.removal() ? .97f : 0.46f;
                    float g = cell.biomeOnly() ? .93f : cell.removal() ? .51f : 0.76f;
                    float b = cell.biomeOnly() ? .68f : cell.removal() ? .44f : 0.96f;
                    ShapeRenderer.renderLineBox(poses, lines, first, r, g, b, 0.74f);
                    if (second != null) {
                        ShapeRenderer.renderLineBox(poses, lines, second, r, g, b, 0.74f);
                    }
                }
            }
        }

        if (preview.projection && !preview.retained.isEmpty()
                && preview.cells.stream().anyMatch(cell -> cell.layer.partial())) {
            return limited;
        }
        for (AABB box : preview.retained) {
            if (ProjectionRange.horizontalSquared(box, camera) <= rangeSquared) {
                ShapeRenderer.renderLineBox(poses, lines, box, 0.52f, 0.9f, 0.62f, 0.88f);
                hover.test(preview, box, null, true, false);
            }
        }

        return limited;
    }

    private void drawEstimate(PoseStack poses, VertexConsumer lines, Preview preview, Vec3 camera, Hover hover) {
        if (preview.bounds == null || ProjectionRange.horizontalSquared(preview.bounds, camera) > rangeSquared) {
            return;
        }
        boolean removal = preview.removal && !preview.placement;
        if (preview.regions.isEmpty()) {
            hover.test(preview, preview.bounds, null, false, removal);
        }

        PreviewGeometry.dashedBox(poses, lines, preview.bounds.inflate(0.023), removal ? 1f : 0.53f,
                removal ? 0.46f : 0.78f, removal ? 0.46f : 0.95f, 0.61f);
        for (Preview.Region region : preview.regions) {
            if (ProjectionRange.horizontalSquared(region.box(), camera) <= rangeSquared) {
                if (!region.box().equals(preview.bounds)) {
                    ShapeRenderer.renderLineBox(poses, lines, region.box().inflate(0.023),
                            region.removal() ? 1f : 0.53f,
                            region.removal() ? 0.46f : 0.78f, region.removal() ? 0.46f : 0.95f, 0.15f);
                }

                hover.test(preview, region.box(), null, false, region.removal());
            }
        }
    }

    // Draw overlays after translucent terrain has been composited.
    private void renderRegions(WorldRenderContext context) {
        var client = Minecraft.getInstance();
        if (client.player == null || client.level == null || context.camera() == null) {
            overlay.clear();
            return;
        }
        if (ScratchSpace.isScratch(client.level.dimension())) {
            overlay.prepareScratch(context, System.nanoTime());
            overlay.render(context, COLOR_TYPE);
            return;
        }

        var entries = anchors.entries();
        Vec3 eye = client.player.getEyePosition();
        var hits = anchors.pointedRegions(eye, eye.add(client.player.getViewVector(1).scale(Anchors.HOVER_DISTANCE)));
        overlay.prepare(context, entries, hits, System.nanoTime());
        overlay.render(context, COLOR_TYPE);
        if (!client.options.hideGui) {
            for (var session : AtelierClient.session().conversations().all()) {
                for (var pos : session.results().residuals()) {
                    var box = new AABB(pos);
                    if (box.distanceToSqr(eye) < 4096) {
                        overlay.focus(box, context.camera().getPosition());
                    }
                }
            }
        }

        if (focus != null && projectedCell && hoverSource != null && hoverTitle != null
                && hoverSource.projectionVisible() && !projectionCard.expired(renderedAt) && !client.options.hideGui) {
            overlay.focus(focus, context.camera().getPosition());
        }
    }

    private void showHover(WorldRenderContext context, Minecraft client, Hover hit, long now) {
        if (hit.preview == null) {
            return;
        }
        Preview preview = hit.preview;
        hoverRemoval = hit.removal;
        hoverRetained = hit.retained;
        String title = hit.retained
                ? "atelier.preview.retained"
                : hit.cell == null
                        ? "atelier.preview.estimate"
                        : hit.removal ? "atelier.preview.remove" : "atelier.preview.build";
        hoverTitle = I18n.get(title, preview.label);
        hoverSource = preview;
        hoverDetail = progress(preview);
        hoverPart = null;
        if (hit.cell != null) {
            BlockState material = hit.removal ? client.level.getBlockState(hit.cell.pos) : hit.cell.state;

            String name = BlockNames.display(material.getBlock()).getString();
            if (preview.approximate()) {
                hoverPart = I18n.get("atelier.preview.local", name);
            } else {
                hoverPart = preview.parts > 1 ? I18n.get("atelier.preview.part", hit.cell.part, name) : name;
            }
        }

        projectedCell = preview.projection && hit.cell != null && hit.cell.before != null;
        if (projectedCell) {
            focus = hit.cell.box.setMaxY(hit.cell.box.minY + thickness(preview, hit.cell));
            projectionCard.projection(context, hit.cell, now);
        }

        hoverTime = now;
    }

    private static <T extends Comparable<T>> String serialized(
            Property<T> property,
            BlockState state) {
        return property.getName(state.getValue(property));
    }

    static List<Component> projectionLines(Preview.Cell cell) {
        var lines = new ArrayList<Component>();
        lines.add(Component.translatable("atelier.preview.coords").append(RegionCoordinates.point(cell.pos)));
        if (cell.biome != null) {
            var id = ResourceLocation.parse(cell.biome);
            var key = id.toLanguageKey("biome");
            lines.add(Component.translatableWithFallback(key, cell.biome).withColor(0x86edae));
        }

        var state = cell.state;
        if (state.isAir()) {
            return lines;
        }
        var baseline = cell.before.is(state.getBlock()) ? cell.before : state.getBlock().defaultBlockState();
        for (var entry : state.getValues().entrySet()) {
            var property = entry.getKey();
            if (entry.getValue().equals(baseline.getValue(property))) {
                continue;
            }

            String key = property.getName();
            if (lines.size() == 1) {
                lines.add(Component.translatable("atelier.preview.states"));
            }
            var line = Component.translatable("atelier.preview.field", key);
            line.append(Component.literal(serialized(property, state)).withColor(0x86edae));
            lines.add(line);
        }

        return List.copyOf(lines);
    }

    private void drawModel(Minecraft client, PoseStack poses, TintConsumer tint, Preview.Cell cell, float height,
            boolean cut) {
        BlockStateModel model = client.getBlockRenderer().getBlockModel(cell.state);
        ModelParts cached = models.get(cell.state);
        if (cached == null || cached.model != model) {
            cached = new ModelParts(model, model.collectParts(RandomSource.create(42)));
            models.put(cell.state, cached);
        }

        poses.pushPose();
        poses.translate(cell.pos.getX(), cell.pos.getY(), cell.pos.getZ());
        if (height < 1) {
            poses.scale(1, height, 1);
        }

        if (cell.before != null && !cell.before.isAir()) {
            poses.translate(-.005, -.005, -.005);
            poses.scale(1.01f, 1.01f, 1.01f);
        }
        for (BlockModelPart part : cached.parts) {
            for (Direction direction : DIRECTIONS) {
                if ((cell.hiddenFaces & (1 << direction.ordinal())) == 0
                        || direction == Direction.UP && cut) {
                    putQuads(cell, poses, tint, part.getQuads(direction));
                }
            }

            putQuads(cell, poses, tint, part.getQuads(null));
        }
        poses.popPose();
    }

    private static void drawFill(PoseStack poses, VertexConsumer buffer, Preview.Cell cell, double fraction) {
        float r = cell.biomeOnly() ? .32f : cell.removal() ? .97f : 0.46f;
        float g = cell.removal() ? 0.25f : 0.76f;
        float b = cell.removal() ? 0.27f : 0.96f;
        if (fraction >= 1) {
            PreviewGeometry.boxFaces(poses, buffer, cell.box, r, g, b, 0.13f);
        } else {
            double firstFraction = cell.enter == cell.exit ? fraction : Math.min(0.5, fraction);
            AABB box = PreviewGeometry.slice(cell.box, cell.enter, 0, firstFraction);
            PreviewGeometry.boxFaces(poses, buffer, box, r, g, b, 0.13f);
            if (cell.enter != cell.exit && fraction > 0.5) {
                AABB second = PreviewGeometry.slice(cell.box, cell.exit, 0.5, fraction);
                PreviewGeometry.boxFaces(poses, buffer, second, r, g, b, 0.13f);
            }
        }
    }

    private boolean inView(WorldRenderContext context, Preview.Cell cell, Vec3 camera) {
        return ProjectionRange.horizontalSquared(cell.box, camera) <= rangeSquared
                && (context.frustum() == null || context.frustum().isVisible(cell.box));
    }

    private static boolean shell(Preview.Cell cell) {
        return cell.removal() || cell.state.getRenderShape() != RenderShape.MODEL;
    }

    private static void drawShell(PoseStack poses, VertexConsumer buffer, Preview.Cell cell, double time,
            float strength, Camera camera) {
        double progress = cell.removal() ? 1 - time : time;
        float alpha = (float) (Math.sin(time * Math.PI) * strength);
        float radius = (float) (.045 + .46 * progress);
        poses.pushPose();
        poses.translate(cell.pos.getX() + .5, cell.pos.getY() + .5, cell.pos.getZ() + .5);
        // Face the viewer so an eye-level removal never collapses to an edge-on line.
        poses.mulPose(camera.rotation());
        ring(poses, buffer, radius + .019f, .016f, .28f, .72f, 1, alpha * .56f);
        ring(poses, buffer, radius, .034f, 1, .985f, .91f, alpha * .96f);
        poses.popPose();
    }

    private static void ring(PoseStack poses, VertexConsumer out, float r, float width,
            float red, float green, float blue, float alpha) {
        float inner = r - width;
        for (int sign = -1; sign <= 1; sign += 2) {
            float a = sign * inner;
            float b = sign * r;
            PreviewGeometry.face(poses, out, -r, a, 0, r, a, 0, r, b, 0, -r, b, 0, red, green, blue, alpha);
            PreviewGeometry.face(poses, out, a, -inner, 0, b, -inner, 0, b, inner, 0, a, inner, 0, red, green, blue,
                    alpha);
        }
    }

    private static void drawDissolve(Minecraft client, PoseStack poses, VertexConsumer buffer, Preview.Cell cell,
            double time, float strength) {
        var level = client.level;
        BlockState block = level.getBlockState(cell.pos);
        if (block != cell.state) {
            return;
        }

        var offset = block.getOffset(cell.pos);
        poses.pushPose();
        poses.translate(cell.pos.getX() + offset.x, cell.pos.getY() + offset.y, cell.pos.getZ() + offset.z);
        var parts = client.getBlockRenderer().getBlockModel(block)
                .collectParts(RandomSource.create(block.getSeed(cell.pos)));
        for (var part : parts) {
            for (var dir : DIRECTIONS) {
                if (Block.shouldRenderFace(block,
                        level.getBlockState(cell.pos.relative(dir)), dir)) {
                    for (var q : part.getQuads(dir)) {
                        cell.wave.emit(poses, buffer, cell.pos, q, time, strength);
                    }
                }
            }

            for (var q : part.getQuads(null)) {
                cell.wave.emit(poses, buffer, cell.pos, q, time, strength);
            }
        }
        poses.popPose();
    }

    private static void putQuads(Preview.Cell cell, PoseStack poses, VertexConsumer buffer, List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            var client = Minecraft.getInstance();
            int tint = quad.tintIndex() < 0
                    ? -1
                    : client.getBlockColors().getColor(cell.state, client.level, cell.pos, quad.tintIndex());
            buffer.putBulkData(poses.last(), quad, (tint >>> 16 & 255) / 255f, (tint >>> 8 & 255) / 255f,
                    (tint & 255) / 255f, 1f, LightTexture.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY);
        }
    }

    private static final class Hover {
        private final Vec3 origin;
        private final Vec3 end;
        private double distance = Anchors.HOVER_DISTANCE * Anchors.HOVER_DISTANCE;
        private Preview preview;
        private Preview.Cell cell;
        private boolean retained;
        private boolean removal;

        private Hover(Vec3 origin, Vec3 end) {
            this.origin = origin;
            this.end = end;
        }

        private boolean near(AABB box) {
            return box.distanceToSqr(origin) <= distance && (box.contains(origin) || box.clip(origin, end).isPresent());
        }

        private void test(Preview action, AABB box, Preview.Cell candidate, boolean keep, boolean remove) {
            if (box.distanceToSqr(origin) > distance) {
                return;
            }
            Vec3 hit = box.contains(origin) ? origin : box.clip(origin, end).orElse(null);
            if (hit != null && origin.distanceToSqr(hit) < distance) {
                distance = origin.distanceToSqr(hit);
                preview = action;
                cell = candidate;
                retained = keep;
                removal = remove;
            }
        }
    }

    private static void drawEdges(PoseStack poses, VertexConsumer buffer, Preview.Cell cell) {
        float x = cell.pos.getX();
        float y = cell.pos.getY();
        float z = cell.pos.getZ();
        float r = cell.biomeOnly() ? .32f : cell.removal() ? .97f : 0.46f;
        float g = cell.biomeOnly() ? .93f : cell.removal() ? .51f : 0.76f;
        float blue = cell.biomeOnly() ? .68f : cell.removal() ? .44f : 0.96f;

        for (int axis = 0; axis < 3; axis++) {
            for (int sideA = 0; sideA < 2; sideA++) {
                for (int sideB = 0; sideB < 2; sideB++) {
                    if ((cell.edges & (1 << (axis * 4 + sideA * 2 + sideB))) == 0) {
                        continue;
                    }

                    float px = x + (axis == 1 ? sideB : axis == 2 ? sideA : 0);
                    float py = y + (axis == 0 ? sideA : axis == 2 ? sideB : 0);
                    float pz = z + (axis == 0 ? sideB : axis == 1 ? sideA : 0);
                    float nx = axis == 0 ? 1 : 0;
                    float ny = axis == 1 ? 1 : 0;
                    float nz = axis == 2 ? 1 : 0;
                    buffer.addVertex(poses.last(), px, py, pz).setColor(r, g, blue, cell.removal() ? .54f : .72f)
                            .setNormal(poses.last(), nx, ny, nz);
                    buffer.addVertex(poses.last(), px + nx, py + ny, pz + nz)
                            .setColor(r, g, blue, cell.removal() ? .54f : .72f)
                            .setNormal(poses.last(), nx, ny, nz);
                }
            }
        }
    }

    private record ModelParts(BlockStateModel model, List<BlockModelPart> parts) {
    }

    private static final class TintConsumer implements VertexConsumer {
        private static final int OPACITY = 171;
        private final VertexConsumer delegate;

        private TintConsumer(VertexConsumer delegate) {
            this.delegate = delegate;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            delegate.addVertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            delegate.setColor(r, g, b, a * OPACITY / 255);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            delegate.setUv(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            delegate.setUv1(u, v);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            delegate.setUv2(u, v);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            delegate.setNormal(x, y, z);
            return this;
        }
    }
}
