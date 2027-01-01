package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

import org.joml.Quaternionf;

import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.bluefunny.atelier.client.Anchors;
import me.bluefunny.atelier.client.AtelierClient;
import me.bluefunny.atelier.client.AtelierSession;
import me.bluefunny.atelier.client.BlockNames;
import me.bluefunny.atelier.client.BlockTint;
import me.bluefunny.atelier.client.Design;
import me.bluefunny.atelier.client.Team;
import me.bluefunny.atelier.client.Team.AdjustmentState;
import me.bluefunny.atelier.client.ui.Panel;
import me.bluefunny.atelier.client.ui.RegionCoordinates;
import me.bluefunny.atelier.client.ui.SelectionTool;
import me.bluefunny.atelier.client.ui.Workspace;
import me.bluefunny.atelier.network.ProjectionRange;
import me.bluefunny.atelier.server.ScratchSpace;

public final class PreviewRenderer {
    private static final Identifier HOVER_HUD = Identifier.fromNamespaceAndPath(
            "atelier", "preview_hover");
    private static final int MAX_TRANSIENT_ACTIONS = 32;
    private static final int FRAME_CELLS = 4096;
    private static final int ACTION_HOVER_DISTANCE = 24;
    private double rangeSquared;
    private final LinkedHashSet<BlockPos> conflicts = new LinkedHashSet<>();
    private BlockPos hoverPoint;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final DepthStencilState DEPTH = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false);
    private static final Identifier PREVIEW_MODEL = Identifier.fromNamespaceAndPath("atelier", "core/preview_model");
    private static final RenderPipeline MODEL_PIPELINE = PreviewFrame.pipeline(RenderPipeline.builder(
            RenderPipelines.ENTITY_SNIPPET).withLocation(Identifier.fromNamespaceAndPath("atelier", "preview_model"))
            .withFragmentShader(PREVIEW_MODEL)
            .withShaderDefine("NO_OVERLAY")
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT)).withCull(true)
            .withDepthStencilState(DEPTH).build());
    private static final RenderPipeline COLOR_PIPELINE = PreviewFrame.pipeline(RenderPipeline.builder(
            RenderPipelines.DEBUG_FILLED_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("atelier", "preview_color"))
            .withDepthStencilState(DEPTH).build());
    private static final OitPipelineSet OIT_MODEL = RenderPipelines.register(OitPipelineSet
            .builder("atelier_preview_model", RenderPipeline.builder(RenderPipelines.OIT_ENTITY_SNIPPET)
                    .withFragmentShader(PREVIEW_MODEL).withShaderDefine("NO_OVERLAY").withCull(true))
            .withAccumulateModifier(pass -> pass.withBindGroupLayout(BindGroupLayouts.SAMPLER2))
            .build());
    private static final RenderType MODEL_TYPE = RenderType.create("atelier_preview_model",
            RenderSetup.builder(MODEL_PIPELINE).setOitPipelines(OIT_MODEL)
                    .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS)
                    .useLightmap().sortOnUpload().createRenderSetup());
    static final RenderType COLOR_TYPE = RenderType.create("atelier_preview_color",
            RenderSetup.builder(COLOR_PIPELINE).setOitPipelines(RenderPipelines.OIT_DEBUG_FILLED_BOX)
                    .sortOnUpload().createRenderSetup());
    private static final Identifier MATERIALIZE = Identifier.fromNamespaceAndPath("atelier", "core/materialize");
    private static final RenderPipeline DISSOLVE = PreviewFrame
            .pipeline(materialize(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath("atelier", "materialize"))
                    .withDepthStencilState(DEPTH).build());
    private static final OitPipelineSet OIT_DISSOLVE = RenderPipelines.register(OitPipelineSet
            .builder("atelier_materialize", materialize(RenderPipelines.OIT_DEBUG_FILLED_SNIPPET)).build());
    private static final RenderType DISSOLVE_TYPE = RenderType.create("atelier_materialize",
            RenderSetup.builder(DISSOLVE).setOitPipelines(OIT_DISSOLVE)
                    .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS)
                    .sortOnUpload().createRenderSetup());

    private static RenderPipeline.Builder materialize(RenderPipeline.Snippet base) {
        return RenderPipeline.builder(base)
                .withVertexShader(MATERIALIZE).withFragmentShader(MATERIALIZE)
                .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
                .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
                .withCull(true);
    }

    private final Anchors anchors;
    private final RegionOverlay overlay;

    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private final Map<BlockState, ModelParts> models = new HashMap<>();
    private final ConstructionEffects effects = new ConstructionEffects();
    private final RegionCallout projectionCard = new RegionCallout();
    private final Map<Integer, AdjustmentMotion> adjustments = new LinkedHashMap<>();
    private AtelierSession adjustmentSession;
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

    public void layer(int direction) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }

        layers.update(anchors.entries(), previews.values(), System.nanoTime());
        layers.step(AtelierClient.session().conversations().active().design(), direction, player.getEyePosition());
        clearHover();
    }

    public void scratch(JsonObject layout) {
        overlay.scratch(layout);
        clearHover();
    }

    public void register() {
        if (registered) {
            return;
        }
        registered = true;
        PreviewFrame.register(frame -> {
            renderWorld(frame);
            renderRegions(frame);
        });

        Workspace.hud(VanillaHudElements.SUBTITLES, HOVER_HUD,
                (graphics, tick) -> {
                    var client = Minecraft.getInstance();
                    if (adjustmentsVisible(client)) {
                        overlay.adjustmentHud(graphics);
                    }
                    if (client.gui.screen() != null || !workspace.showCards()) {
                        return;
                    }

                    var level = client.level;
                    if (level != null && ScratchSpace.isScratch(level.dimension())) {
                        overlay.hud(graphics, 0, 0);
                        return;
                    }
                    if (projectionHovered()) {
                        overlay.projection(graphics, projectionCard, renderedAt);
                        return;
                    }
                    if (hoverTitle == null || !hoverSource.projectionVisible()) {
                        overlay.hud(graphics, 0, 0);
                        return;
                    }

                    float opacity = (float) Math.max(0, 1 - (System.nanoTime() - hoverTime) / 500_000_000.0);
                    if (opacity <= 0.02f) {
                        overlay.hud(graphics, 0, 0);
                        return;
                    }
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
                    if (!hoverSource.projection && overlay.hud(graphics, width, height)) {
                        x = (graphics.guiWidth() - width) / 2;
                        y = 8;
                    }

                    int accent = Panel.alpha(hoverRemoval ? 0xffff9097 : hoverRetained ? 0xff78e7b0 : Panel.AQUA,
                            opacity);
                    int detailColor = Panel.alpha(Panel.MUTED, opacity);
                    Panel.callout(graphics, x, y, width, height, accent, left, opacity);
                    graphics.enableScissor(x + 6, y, x + width - 6, y + height);
                    graphics.text(client.font, Panel.fit(client.font, hoverTitle, width - 16), x + 8,
                            y + 6, Panel.alpha(Panel.AQUA, opacity), false);
                    graphics.text(client.font, Panel.fit(client.font, hoverDetail, width - 16), x + 8, y + 18,
                            detailColor, false);
                    if (hoverPart != null) {
                        graphics.text(client.font, Panel.fit(client.font, hoverPart, width - 16), x + 8, y + 30,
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
            models.clear();
            clearHover();
            selectionAdjustments(null);
            overlay.clear();
        });
    }

    public void selectionAdjustments(AtelierSession active) {
        if (active != adjustmentSession) {
            adjustments.clear();
            overlay.clearAdjustments();
            adjustmentSession = active;
        }
        if (active == null) {
            return;
        }

        var head = active.team().question();
        List<Team.Question> batch = head == null ? List.of() : head.batch();
        long now = System.nanoTime();
        boolean hidden = !workspace.showRegions() || Minecraft.getInstance().gui.hud.isHidden();
        adjustments.values().removeIf(motion -> !motion.update(anchors, batch, now)
                || hidden && motion.finished(now));
        for (var question : batch) {
            if (question.proposedBounds() != null && !adjustments.containsKey(question.region())
                    && question.adjustmentState() == AdjustmentState.PENDING) {
                adjustments.put(question.region(), new AdjustmentMotion(question));
            }
        }
    }

    private boolean adjustmentsVisible(Minecraft client) {
        return !adjustments.isEmpty() && !client.gui.hud.isHidden() && workspace.showRegions()
                && adjustmentSession == AtelierClient.session().conversations().active();
    }

    private List<RegionOverlay.BoundsPreview> adjustmentFrames(Minecraft client, long now) {
        if (!adjustmentsVisible(client)) {
            return List.of();
        }

        var frames = new ArrayList<RegionOverlay.BoundsPreview>(adjustments.size());
        var iterator = adjustments.values().iterator();
        while (iterator.hasNext()) {
            var motion = iterator.next();
            frames.add(motion.frame(now));
            if (motion.finished(now)) {
                iterator.remove();
            }
        }
        return frames;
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
                clearHover();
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
                event.addProperty("phase", "preview");
                section.apply(event, System.nanoTime());
                if (event.has("coverage")) {
                    section.coverage = new ProjectionCoverage(event);
                    section.distant = event.has("distant") && event.get("distant").getAsBoolean();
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
        if (hoverSource == preview) {
            if (!preview.showsSelection()) {
                clearHover();
            } else if (hoverTitle != null) {
                hoverDetail = progress(preview);
                if (event.has("cells")) {
                    hoverPart = null;
                }
            }
        }
    }

    private void clearHover() {
        focus = null;
        hoverTitle = null;
        hoverSource = null;
        hoverPoint = null;
    }

    private boolean projectionHovered() {
        return focus != null && hoverSource.projectionVisible() && !projectionCard.expired(renderedAt);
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

    private void renderWorld(PreviewFrame context) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null
                || ScratchSpace.isScratch(client.level.dimension())) {
            return;
        }

        long now = System.nanoTime();
        layers.dirty |= previews.values().removeIf(preview -> preview.expired(now));
        var foreground = AtelierClient.session().conversations().active();
        layers.update(anchors.entries(), previews.values(), now);
        Vec3 camera = context.camera.pos;
        Vec3 eye = client.player.getEyePosition();
        Vec3 aim = client.player.getViewVector(1);
        Vec3 end = eye.add(aim.scale(ACTION_HOVER_DISTANCE));
        Hover precise = new Hover(eye, end, foreground.design());
        Hover estimate = new Hover(eye, end, foreground.design());
        Hover coarse = null;

        PoseStack poses = context.poses;
        poses.pushPose();
        poses.translate(-camera.x, -camera.y, -camera.z);
        if (!client.gui.hud.isHidden()) {
            foreground.editorOverlays().render(context, now);
        }

        VertexConsumer lines = context.buffer(RenderTypes.linesTranslucentNoDepthWrite());
        int range = ProjectionRange.blocks(client.options.renderDistance().get());
        int overview = DistantView.overview();
        range = Math.max(range, overview);
        rangeSquared = (double) range * range;
        int visible = 0;
        for (Preview preview : previews.values()) {
            preview.collectNearby(camera, rangeSquared);
            if (!preview.projection && !preview.nearby.isEmpty()) {
                visible++;
            }
        }

        int allowance = FRAME_CELLS / Math.max(1, visible);
        for (Preview preview : previews.values()) {
            if (!preview.showsSelection() || !preview.projectionVisible()) {
                continue;
            }
            if (preview.coverage != null) {
                var bounds = preview.coverage.bounds;
                if (workspace.showCards() && ProjectionRange.horizontalSquared(bounds, camera) <= rangeSquared) {
                    if (coarse == null) {
                        coarse = new Hover(eye, eye.add(aim.scale(Math.max(range, 512))), foreground.design());
                    }
                    coarse.overview(preview);
                }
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
        var selected = precise.preview == null ? estimate : precise;
        if (coarse != null && coarse.preview != null
                && (selected.preview == null || coarse.distance < selected.distance)) {
            selected = coarse;
        }
        showHover(context, client, selected, now);

        VertexConsumer tint = context.buffer(MODEL_TYPE);
        for (Preview preview : previews.values()) {
            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                float height = thickness(preview, cell);
                if (!cell.biomeOnly() && !cell.removal()
                        && cell.distance + 1 <= reveal) {
                    int hidden = preview.projection ? layers.hiddenFaces(cell) : cell.hiddenFaces;
                    if (hidden != 63) {
                        drawModel(client, poses, tint, cell, height, hidden);
                    }
                }
            }
        }

        effects.advance(now, camera, cell -> inView(context, cell, camera),
                cell -> client.level.hasChunkAt(cell.pos) && client.level.getBlockState(cell.pos) == cell.state);
        float strength = (float) Math.clamp(Math.sqrt(16d / Math.max(1, effects.size())), .46, 1);
        VertexConsumer color = context.buffer(COLOR_TYPE);
        for (Preview preview : previews.values()) {
            if (preview.coverage != null && preview.projectionVisible()) {
                drawCoverage(context, poses, color, preview.coverage, camera);
            }

            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                double fraction = reveal - cell.distance;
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
                drawShell(poses, color, cell, time, strength, context.camera.orientation);
            }
        });
        VertexConsumer veil = context.buffer(DISSOLVE_TYPE);
        effects.visit((cell, time) -> {
            if (!shell(cell) && inView(context, cell, camera)) {
                drawDissolve(client, poses, veil, cell, time, strength);
            }
        });

        poses.popPose();
    }

    private void drawCoverage(PreviewFrame context, PoseStack poses, VertexConsumer out,
            ProjectionCoverage coverage, Vec3 camera) {
        if (ProjectionRange.horizontalSquared(coverage.bounds, camera) > rangeSquared
                || context.camera.cullFrustum != null && !context.camera.cullFrustum.isVisible(coverage.bounds)) {
            return;
        }

        coverage.draw(poses, out, camera);
    }

    private boolean drawSelection(PreviewFrame context, PoseStack poses, VertexConsumer lines,
            Preview preview, Vec3 camera, double reveal, int allowance, Hover hover) {
        boolean limited = false;
        for (Preview.Section section : preview.nearby) {
            if (context.camera.cullFrustum != null && !context.camera.cullFrustum.isVisible(section.bounds)) {
                continue;
            }

            boolean tryHover = hover.near(section.bounds);
            for (Preview.Cell cell : layers.selection(section, tryHover || preview.revealing(reveal))) {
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
                if (fraction >= 1 && height >= 1) {
                    if (cell.edges != 0) {
                        drawEdges(poses, lines, cell);
                    }
                    if (preview.projection && (cell.removal() || cell.biomeOnly())) {
                        continue;
                    }
                    preview.drawn.add(cell);
                } else {
                    preview.drawn.add(cell);
                    float r = cell.biomeOnly() ? .32f : cell.removal() ? .97f : 0.46f;
                    float g = cell.biomeOnly() ? .93f : cell.removal() ? .51f : 0.76f;
                    float b = cell.biomeOnly() ? .68f : cell.removal() ? .44f : 0.96f;
                    PreviewGeometry.lineBox(poses, lines, first, r, g, b, 0.74f);
                    if (second != null) {
                        PreviewGeometry.lineBox(poses, lines, second, r, g, b, 0.74f);
                    }
                }
            }
        }

        for (AABB box : preview.retained) {
            if (ProjectionRange.horizontalSquared(box, camera) <= rangeSquared) {
                PreviewGeometry.lineBox(poses, lines, box, 0.52f, 0.9f, 0.62f, 0.88f);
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
                    PreviewGeometry.lineBox(poses, lines, region.box().inflate(0.023),
                            region.removal() ? 1f : 0.53f,
                            region.removal() ? 0.46f : 0.78f, region.removal() ? 0.46f : 0.95f, 0.15f);
                }

                hover.test(preview, region.box(), null, false, region.removal());
            }
        }
    }

    // Extract overlays last so they can be submitted after the model batches.
    private void renderRegions(PreviewFrame context) {
        var client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            overlay.clear();
            return;
        }
        if (ScratchSpace.isScratch(client.level.dimension())) {
            overlay.renderScratch(context, COLOR_TYPE);
            return;
        }

        long now = System.nanoTime();
        var pointed = SelectionTool.pointed(client);
        overlay.prepare(context, anchors.entries(), pointed, adjustmentFrames(client, now), now);
        overlay.render(context, COLOR_TYPE);
        if (!client.gui.hud.isHidden()) {
            Vec3 eye = client.player.getEyePosition();
            var frustum = context.camera.cullFrustum;
            int radius = ProjectionRange.blocks(client.options.renderDistance().get());
            for (var session : AtelierClient.session().conversations().all()) {
                for (var pos : session.results().residuals()) {
                    var box = new AABB(pos);
                    if (ProjectionRange.horizontalSquared(box, eye) <= (double) radius * radius
                            && (frustum == null || frustum.isVisible(box))) {
                        conflicts.add(pos);
                    }
                }
            }
            if (!conflicts.isEmpty()) {
                overlay.conflicts(context, conflicts);
                conflicts.clear();
            }
        }

        if (!client.gui.hud.isHidden() && projectionHovered()) {
            overlay.focus(context, focus, context.camera.pos);
        }
    }

    private void showHover(PreviewFrame context, Minecraft client, Hover hit, long now) {
        if (hit.preview == null) {
            return;
        }
        Preview preview = hit.preview;
        if (hit.overviewPoint != null && hoverSource == preview && hit.overviewPoint.equals(hoverPoint)) {
            hoverTime = now;
            return;
        }
        hoverSource = preview;
        hoverPoint = hit.overviewPoint;
        if (preview.projection && hit.cell != null && hit.cell.before != null) {
            hoverTitle = null;
            focus = hit.cell.box.setMaxY(hit.cell.box.minY + thickness(preview, hit.cell));
            projectionCard.projection(context, hit.cell, now);
            return;
        }

        focus = null;
        hoverRemoval = hit.removal;
        hoverRetained = hit.retained;
        if (hoverPoint != null) {
            hoverTitle = I18n.get(hit.biomeOnly
                    ? "atelier.preview.overview_biome"
                    : hit.removal ? "atelier.preview.overview_remove" : "atelier.preview.overview_build");
            hoverDetail = I18n
                    .get(preview.distant ? "atelier.preview.overview_distant" : "atelier.preview.overview_budget");
            hoverPart = I18n.get("atelier.preview.coords") + RegionCoordinates.point(hoverPoint).getString();
            hoverTime = now;
            return;
        }
        String title = hit.retained
                ? "atelier.preview.retained"
                : hit.cell == null
                        ? "atelier.preview.estimate"
                        : hit.removal ? "atelier.preview.remove" : "atelier.preview.build";
        hoverTitle = I18n.get(title, preview.label);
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

        hoverTime = now;
    }

    private void drawModel(Minecraft client, PoseStack poses, VertexConsumer tint, Preview.Cell cell, float height,
            int hidden) {
        BlockStateModel model = client.getModelManager().getBlockStateModelSet().get(cell.state);
        ModelParts cached = models.get(cell.state);
        if (cached == null || cached.model != model) {
            cached = new ModelParts(model, parts(model, 42));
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
        for (BlockStateModelPart part : cached.parts) {
            for (Direction direction : DIRECTIONS) {
                if ((hidden & (1 << direction.ordinal())) == 0) {
                    putQuads(cell, poses, tint, part.getQuads(direction));
                }
            }

            putQuads(cell, poses, tint, part.getQuads(null));
        }
        poses.popPose();
    }

    private static void drawFill(PoseStack poses, VertexConsumer buffer, Preview.Cell cell, double fraction) {
        boolean turn = cell.enter != cell.exit;
        AABB first = PreviewGeometry.slice(cell.box, cell.enter, 0, turn ? Math.min(0.5, fraction) : fraction);
        PreviewGeometry.boxFaces(poses, buffer, first, 0.46f, 0.76f, 0.96f, 0.13f);
        if (turn && fraction > 0.5) {
            AABB second = PreviewGeometry.slice(cell.box, cell.exit, 0.5, fraction);
            PreviewGeometry.boxFaces(poses, buffer, second, 0.46f, 0.76f, 0.96f, 0.13f);
        }
    }

    private boolean inView(PreviewFrame context, Preview.Cell cell, Vec3 camera) {
        return ProjectionRange.horizontalSquared(cell.box, camera) <= rangeSquared
                && (context.camera.cullFrustum == null || context.camera.cullFrustum.isVisible(cell.box));
    }

    private static boolean shell(Preview.Cell cell) {
        return cell.removal() || cell.state.getRenderShape() != RenderShape.MODEL;
    }

    private static void drawShell(PoseStack poses, VertexConsumer buffer, Preview.Cell cell, double time,
            float strength, Quaternionf orientation) {
        double progress = cell.removal() ? 1 - time : time;
        float alpha = (float) (Math.sin(time * Math.PI) * strength);
        float radius = (float) (.045 + .46 * progress);
        poses.pushPose();
        poses.translate(cell.pos.getX() + .5, cell.pos.getY() + .5, cell.pos.getZ() + .5);
        // Face the viewer so an eye-level removal never collapses to an edge-on line.
        poses.rotate(orientation);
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
        var parts = parts(client.getModelManager().getBlockStateModelSet().get(block), block.getSeed(cell.pos));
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
        if (quads.isEmpty()) {
            return;
        }
        var client = Minecraft.getInstance();
        var instance = new QuadInstance();
        instance.setLightCoords(LightCoordsUtil.FULL_BRIGHT);
        instance.setOverlayCoords(OverlayTexture.NO_OVERLAY);

        for (BakedQuad quad : quads) {
            var material = quad.materialInfo();
            int tint = material.isTinted()
                    ? BlockTint.color(client.getBlockColors(), cell.state, material.tintIndex(), client.level, cell.pos)
                    : -1;
            instance.setColor((tint & 0xffffff) | 171 << 24);
            buffer.putBakedQuad(poses.last(), quad, instance);
        }
    }

    private static List<BlockStateModelPart> parts(BlockStateModel model, long seed) {
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(seed), parts);
        return parts;
    }

    private static final class AdjustmentMotion {
        private static final long OPEN = 420_000_000L;
        private static final long SETTLE = 340_000_000L;
        private final Team.Question question;
        private final AABB original;
        private final AABB proposed;
        private long shownAt;
        private long settledAt;
        private float revealAtDecision;
        private boolean accepted;

        private AdjustmentMotion(Team.Question question) {
            this.question = question;
            original = question.originalBounds().aabb();
            proposed = question.proposedBounds().aabb();
        }

        private boolean update(Anchors anchors, List<Team.Question> batch, long now) {
            var state = question.adjustmentState();
            if (state == AdjustmentState.PENDING) {
                return batch.contains(question);
            }
            if (state == AdjustmentState.APPLYING) {
                return true;
            }
            if (shownAt == 0 || state == AdjustmentState.INVALID) {
                return false;
            }

            boolean confirmed = state == AdjustmentState.ACCEPTED;
            var expected = confirmed ? question.proposedBounds() : question.originalBounds();
            var anchor = anchors.find(question.region());
            if (anchor == null || !anchors.here(anchor) || !expected.equals(anchor.bounds())
                    || anchors.hidden(question.originalBounds()) || anchors.hidden(question.proposedBounds())) {
                return false;
            }
            if (settledAt == 0) {
                revealAtDecision = smooth(now - shownAt, OPEN);
                settledAt = now;
                accepted = confirmed;
            }
            return true;
        }

        private RegionOverlay.BoundsPreview frame(long now) {
            if (shownAt == 0) {
                shownAt = now;
            }
            if (settledAt == 0) {
                return new RegionOverlay.BoundsPreview(question.region(), original, proposed,
                        smooth(now - shownAt, OPEN), 0);
            }

            float progress = smooth(now - settledAt, SETTLE);
            float reveal = accepted
                    ? revealAtDecision + (1 - revealAtDecision) * progress
                    : revealAtDecision * (1 - progress);
            return new RegionOverlay.BoundsPreview(question.region(), original, proposed, reveal,
                    accepted ? progress : 0);
        }

        private boolean finished(long now) {
            return settledAt != 0 && now - settledAt >= SETTLE;
        }

        private static float smooth(long elapsed, long duration) {
            float t = Math.clamp((float) elapsed / duration, 0f, 1f);
            return t * t * (3 - 2 * t);
        }
    }

    private static final class Hover {
        private final Vec3 origin;
        private final Vec3 end;
        private final Design active;
        private double distance;
        private Preview preview;
        private Preview.Cell cell;
        private boolean retained;
        private boolean removal;
        private boolean biomeOnly;
        private BlockPos overviewPoint;

        private Hover(Vec3 origin, Vec3 end, Design active) {
            this.origin = origin;
            this.end = end;
            this.active = active;
            distance = origin.distanceToSqr(end);
        }

        private boolean near(AABB box) {
            return box.distanceToSqr(origin) <= distance && (box.contains(origin) || box.clip(origin, end).isPresent());
        }

        private Vec3 test(Preview action, AABB box, Preview.Cell candidate, boolean keep, boolean remove) {
            if (box.distanceToSqr(origin) > distance) {
                return null;
            }
            Vec3 hit = box.contains(origin) ? origin : box.clip(origin, end).orElse(null);
            if (hit == null) {
                return null;
            }
            double next = origin.distanceToSqr(hit);
            if (next > distance || next == distance && preview != null
                    && (action.design != active || preview.design == active)) {
                return null;
            }
            distance = next;
            preview = action;
            cell = candidate;
            retained = keep;
            removal = remove;
            return hit;
        }

        private void overview(Preview action) {
            if (!near(action.coverage.bounds)) {
                return;
            }
            for (var part : action.coverage.parts) {
                double ceiling = part.layer.ceiling;
                if (ceiling <= part.minY) {
                    continue;
                }
                for (var box : part.boxes()) {
                    if (ceiling <= box.minY) {
                        continue;
                    }
                    var shown = ceiling < box.maxY ? box.setMaxY(ceiling) : box;
                    var hit = test(action, shown, null, false, part.removal);
                    if (hit != null) {
                        // A ray entering a maximum face still points at the cell inside this box.
                        overviewPoint = BlockPos.containing(
                                Math.clamp(hit.x, shown.minX, Math.nextDown(shown.maxX)),
                                Math.clamp(hit.y, shown.minY, Math.nextDown(shown.maxY)),
                                Math.clamp(hit.z, shown.minZ, Math.nextDown(shown.maxZ)));
                        biomeOnly = part.biomeOnly;
                    }
                }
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
        int color = ARGB.colorFromFloat(cell.removal() ? .54f : .72f, r, g, blue);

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
                    buffer.addVertex(poses.last(), px, py, pz).setColor(color).setNormal(poses.last(), nx, ny, nz);
                    buffer.addVertex(poses.last(), px + nx, py + ny, pz + nz).setColor(color)
                            .setNormal(poses.last(), nx, ny, nz);
                }
            }
        }
    }

    private record ModelParts(BlockStateModel model, List<BlockStateModelPart> parts) {
    }
}
