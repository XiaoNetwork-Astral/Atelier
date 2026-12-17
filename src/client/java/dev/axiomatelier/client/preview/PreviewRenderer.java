package dev.axiomatelier.client.preview;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockBox;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import dev.axiomatelier.client.Anchors;

public final class PreviewRenderer {
    private static final ResourceLocation HOVER_HUD = ResourceLocation.fromNamespaceAndPath(
            "axiom_atelier", "preview_hover");
    private static final double HOVER_DISTANCE = 24;
    private static final int MAX_ACTIONS = 32;
    private static final int FRAME_CELLS = 4096;
    private static final double MAX_DISTANCE_SQUARED = 128 * 128;
    private static final double MODEL_DISTANCE_SQUARED = 48 * 48;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final RenderPipeline MODEL_PIPELINE = RenderPipelines.register(RenderPipeline.builder(
            RenderPipelines.ENTITY_SNIPPET).withLocation("axiom_atelier/preview_model")
            .withShaderDefine("ALPHA_CUTOUT", 0.1f).withSampler("Sampler1")
            .withBlend(BlendFunction.TRANSLUCENT).withCull(false).withDepthWrite(false).build());
    private static final RenderPipeline COLOR_PIPELINE = RenderPipelines.register(RenderPipeline.builder(
            RenderPipelines.DEBUG_FILLED_SNIPPET).withLocation("axiom_atelier/preview_color")
            .withVertexFormat(DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS)
            .withCull(false).withDepthWrite(false).build());
    private static final RenderType MODEL_TYPE = RenderType.create("axiom_atelier_preview_model", 1536, false, true,
            MODEL_PIPELINE, RenderType.CompositeState.builder().setTextureState(RenderStateShard.BLOCK_SHEET)
                    .setLightmapState(RenderStateShard.LIGHTMAP).setOverlayState(RenderStateShard.OVERLAY)
                    .createCompositeState(false));
    private static final RenderType COLOR_TYPE = RenderType.create("axiom_atelier_preview_color", 1536, false, true,
            COLOR_PIPELINE, RenderType.CompositeState.builder().createCompositeState(false));
    private final Anchors anchors;
    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private final Map<BlockState, ModelParts> models = new HashMap<>();
    private String hoverTitle;
    private Preview hoverSource;
    private String hoverDetail;
    private String hoverPart;
    private long hoverTime;
    private boolean hoverRemoval;
    private boolean hoverRetained;
    private boolean registered;

    public PreviewRenderer(Anchors anchors) {
        this.anchors = anchors;
    }

    public void register() {
        if (registered) {
            return;
        }
        registered = true;
        WorldRenderEvents.AFTER_ENTITIES.register(this::renderWorld);
        HudElementRegistry.attachElementAfter(VanillaHudElements.SUBTITLES, HOVER_HUD, (graphics, tick) -> {
            if (hoverTitle == null || Minecraft.getInstance().screen != null) {
                return;
            }
            float opacity = (float) Math.max(0, 1 - (System.nanoTime() - hoverTime) / 500_000_000.0);
            if (opacity <= 0.02f) {
                return;
            }
            Minecraft client = Minecraft.getInstance();
            int textWidth = Math.max(client.font.width(hoverTitle), client.font.width(hoverDetail));
            if (hoverPart != null) {
                textWidth = Math.max(textWidth, client.font.width(hoverPart));
            }
            int width = Math.min(graphics.guiWidth() - 12, textWidth + 20);
            int height = hoverPart == null ? 31 : 43;
            int x = Math.max(4, Math.min(graphics.guiWidth() - width - 4, graphics.guiWidth() / 2 + 14));
            int y = Math.max(4, graphics.guiHeight() / 2 - height - 14);
            int background = ((int) (205 * opacity) << 24) | 0x101d29;
            int accent = ((int) (220 * opacity) << 24)
                    | (hoverRemoval ? 0xff6569 : hoverRetained ? 0x85e69d : 0x86c8e1);
            int detailColor = ((int) (220 * opacity) << 24) | 0xaac8d5;
            graphics.fill(x, y, x + width, y + height, background);
            graphics.fill(x, y, x + 2, y + height, accent);
            graphics.enableScissor(x + 6, y, x + width - 3, y + height);
            graphics.drawString(client.font, hoverTitle, x + 8, y + 5, ((int) (255 * opacity) << 24) | 0xf0f8fc, false);
            graphics.drawString(client.font, hoverDetail, x + 8, y + 17, detailColor, false);
            if (hoverPart != null) {
                graphics.drawString(client.font, hoverPart, x + 8, y + 29, detailColor, false);
            }
            graphics.disableScissor();
        });
    }

    public void receive(JsonObject event) {
        JsonObject copy = event.deepCopy();
        Minecraft.getInstance().execute(() -> apply(copy));
    }

    public void clear() {
        Minecraft.getInstance().execute(() -> {
            previews.clear();
            models.clear();
            hoverTitle = null;
            hoverSource = null;
        });
    }

    private void apply(JsonObject event) {
        if (event.has("dismiss")) {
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
        if (preview == null) {
            if (Preview.terminal(event.get("phase").getAsString())) {
                return;
            }
            if (previews.size() >= MAX_ACTIONS) {
                previews.remove(previews.keySet().iterator().next());
            }
            preview = new Preview();
            previews.put(id, preview);
        }
        preview.apply(event, System.nanoTime());
        if (hoverSource == preview) {
            hoverDetail = progress(preview);
            if (event.has("cells")) {
                hoverPart = null;
            }
        }
    }

    private static String progress(Preview preview) {
        return I18n.get("atelier.preview." + preview.phase) + "  ·  " + preview.changed + " / " + preview.planned;
    }

    private void renderWorld(WorldRenderContext context) {
        if (context.matrixStack() == null || context.consumers() == null || context.camera() == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        long now = System.nanoTime();
        previews.values().removeIf(preview -> preview.expired(now));
        Vec3 camera = context.camera().getPosition();
        Vec3 eye = client.player.getEyePosition();
        Vec3 end = eye.add(client.player.getViewVector(1).scale(HOVER_DISTANCE));
        Hover precise = new Hover(eye, end);
        Hover estimate = new Hover(eye, end);

        PoseStack poses = context.matrixStack();
        poses.pushPose();
        poses.translate(-camera.x, -camera.y, -camera.z);
        List<BlockBox> selected = anchors.all();
        VertexConsumer lines = context.consumers().getBuffer(RenderType.secondaryBlockOutline());
        for (BlockBox anchor : selected) {
            AABB box = anchor.aabb().inflate(0.015);
            if (box.distanceToSqr(camera) < MAX_DISTANCE_SQUARED) {
                ShapeRenderer.renderLineBox(poses, lines, box, 1f, 0.8f, 0.25f, 0.95f);
            }
        }
        int visible = 0;
        for (Preview preview : previews.values()) {
            preview.collectNearby(camera, MAX_DISTANCE_SQUARED);
            if (!preview.nearby.isEmpty()) {
                visible++;
            }
        }
        int allowance = FRAME_CELLS / Math.max(1, visible);
        for (Preview preview : previews.values()) {
            if (!preview.showsSelection()) {
                continue;
            }
            double reveal = preview.reveal(now);
            boolean limited = drawSelection(context, poses, lines, preview, camera, reveal, allowance, precise);
            if (preview.approximate() || limited) {
                drawEstimate(poses, lines, preview, camera, estimate);
            }
        }
        showHover(client, precise.preview == null ? estimate : precise, now);

        TintConsumer tint = new TintConsumer(context.consumers().getBuffer(MODEL_TYPE));
        for (Preview preview : previews.values()) {
            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                if (!cell.removal() && cell.distance + 1 <= reveal
                        && cell.box.distanceToSqr(camera) <= MODEL_DISTANCE_SQUARED) {
                    drawModel(client, poses, tint, cell);
                }
            }
        }

        VertexConsumer color = context.consumers().getBuffer(COLOR_TYPE);
        for (Preview preview : previews.values()) {
            double reveal = preview.reveal(now);
            for (Preview.Cell cell : preview.drawn) {
                double fraction = Math.min(1, reveal - cell.distance);
                if (cell.removal() || fraction < 1) {
                    drawFill(poses, color, cell, fraction);
                }
            }
            preview.advanceTrail(now);
            preview.visitBand((cell, front) -> drawBand(client, poses, color, camera, cell, front));
            Vec3 pointer = preview.pointer(reveal, now);
            if (pointer != null && pointer.distanceToSqr(camera) < MAX_DISTANCE_SQUARED) {
                float opacity = preview.ended == 0
                        ? 1
                        : (float) Math.max(0, 1 - (now - preview.ended) / (double) Preview.END_NANOS);
                poses.pushPose();
                poses.translate(pointer.x, pointer.y + 0.75, pointer.z);
                poses.mulPose(context.camera().rotation());
                drawPointer(poses, color, opacity);
                poses.popPose();
            }
        }
        drawAnchorLabels(client, context, poses, selected, camera);
        poses.popPose();
    }

    private static boolean drawSelection(WorldRenderContext context, PoseStack poses, VertexConsumer lines,
            Preview preview, Vec3 camera, double reveal, int allowance, Hover hover) {
        boolean limited = false;
        for (Preview.Section section : preview.nearby) {
            if (context.frustum() != null && !context.frustum().isVisible(section.bounds)) {
                continue;
            }
            boolean tryHover = hover.near(section.bounds);
            for (Preview.Cell cell : section.cells) {
                double fraction = reveal - cell.distance;
                if (fraction <= 0 || !preview.pending(cell) || cell.box.distanceToSqr(camera) > MAX_DISTANCE_SQUARED) {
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
                if (fraction >= 1) {
                    drawEdges(poses, lines, cell);
                } else {
                    float r = cell.removal() ? 1f : 0.46f;
                    float g = cell.removal() ? 0.27f : 0.76f;
                    float b = cell.removal() ? 0.29f : 0.96f;
                    ShapeRenderer.renderLineBox(poses, lines, first, r, g, b, 0.74f);
                    if (second != null) {
                        ShapeRenderer.renderLineBox(poses, lines, second, r, g, b, 0.74f);
                    }
                }
            }
        }
        for (AABB box : preview.retained) {
            if (box.distanceToSqr(camera) <= MAX_DISTANCE_SQUARED) {
                ShapeRenderer.renderLineBox(poses, lines, box, 0.52f, 0.9f, 0.62f, 0.88f);
                hover.test(preview, box, null, true, false);
            }
        }
        return limited;
    }

    private static void drawEstimate(PoseStack poses, VertexConsumer lines, Preview preview, Vec3 camera, Hover hover) {
        if (preview.bounds == null || preview.bounds.distanceToSqr(camera) > MAX_DISTANCE_SQUARED) {
            return;
        }
        boolean removal = preview.removal && !preview.placement;
        if (preview.regions.isEmpty()) {
            hover.test(preview, preview.bounds, null, false, removal);
        }
        PreviewGeometry.dashedBox(poses, lines, preview.bounds.inflate(0.023), removal ? 1f : 0.53f,
                removal ? 0.46f : 0.78f, removal ? 0.46f : 0.95f, 0.61f);
        for (Preview.Region region : preview.regions) {
            if (region.box().distanceToSqr(camera) <= MAX_DISTANCE_SQUARED) {
                if (!region.box().equals(preview.bounds)) {
                    ShapeRenderer.renderLineBox(poses, lines, region.box().inflate(0.023),
                            region.removal() ? 1f : 0.53f,
                            region.removal() ? 0.46f : 0.78f, region.removal() ? 0.46f : 0.95f, 0.15f);
                }
                hover.test(preview, region.box(), null, false, region.removal());
            }
        }
    }

    private void showHover(Minecraft client, Hover hit, long now) {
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
            String name = material.getBlock().getName().getString();
            if (preview.approximate()) {
                hoverPart = I18n.get("atelier.preview.local", name);
            } else {
                hoverPart = preview.parts > 1 ? I18n.get("atelier.preview.part", hit.cell.part, name) : name;
            }
        }
        hoverTime = now;
    }

    private void drawModel(Minecraft client, PoseStack poses, TintConsumer tint, Preview.Cell cell) {
        BlockStateModel model = client.getBlockRenderer().getBlockModel(cell.state);
        ModelParts cached = models.get(cell.state);
        if (cached == null || cached.model != model) {
            cached = new ModelParts(model, model.collectParts(RandomSource.create(42)));
            models.put(cell.state, cached);
        }
        poses.pushPose();
        poses.translate(cell.pos.getX(), cell.pos.getY(), cell.pos.getZ());
        for (BlockModelPart part : cached.parts) {
            for (Direction direction : DIRECTIONS) {
                putQuads(poses, tint, part.getQuads(direction));
            }
            putQuads(poses, tint, part.getQuads(null));
        }
        poses.popPose();
    }

    private static void drawFill(PoseStack poses, VertexConsumer buffer, Preview.Cell cell, double fraction) {
        float r = cell.removal() ? 1f : 0.46f;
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

    private static void drawBand(Minecraft client, PoseStack poses, VertexConsumer buffer, Vec3 camera,
            Preview.Cell cell, double front) {
        if (cell.box.distanceToSqr(camera) > MODEL_DISTANCE_SQUARED) {
            return;
        }
        BlockState block = client.level.getBlockState(cell.pos);
        if (!block.is(cell.state.getBlock())) {
            return;
        }
        poses.pushPose();
        poses.translate(cell.pos.getX(), cell.pos.getY(), cell.pos.getZ());
        for (AABB shape : block.getShape(client.level, cell.pos).toAabbs()) {
            if (cell.enter == cell.exit) {
                PreviewGeometry.band(poses, buffer, shape, cell.enter, 0, 1, front);
            } else {
                PreviewGeometry.band(poses, buffer, shape, cell.enter, 0, 0.5, front);
                PreviewGeometry.band(poses, buffer, shape, cell.exit, 0.5, 1, front);
            }
        }
        poses.popPose();
    }

    private static void drawAnchorLabels(Minecraft client, WorldRenderContext context, PoseStack poses,
            List<BlockBox> anchors, Vec3 camera) {
        for (int i = 0; i < anchors.size(); i++) {
            AABB box = anchors.get(i).aabb();
            if (box.distanceToSqr(camera) > MODEL_DISTANCE_SQUARED) {
                continue;
            }
            Vec3 center = box.getCenter();
            String label = I18n.get("atelier.preview.anchor", i + 1);
            poses.pushPose();
            poses.translate(center.x, box.maxY + 0.18, center.z);
            poses.mulPose(context.camera().rotation());
            poses.scale(0.022f, -0.022f, 0.022f);
            client.font.drawInBatch(label, -client.font.width(label) / 2f, -5f, 0xffffda73, false,
                    poses.last().pose(), context.consumers(), Font.DisplayMode.NORMAL, 0x800f1a22,
                    LightTexture.FULL_BRIGHT);
            poses.popPose();
        }
    }

    private static void putQuads(PoseStack poses, VertexConsumer buffer, List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            buffer.putBulkData(poses.last(), quad, 1f, 1f, 1f, 1f, LightTexture.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY);
        }
    }

    private static final class Hover {
        private final Vec3 origin;
        private final Vec3 end;
        private double distance = HOVER_DISTANCE * HOVER_DISTANCE;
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
        float r = cell.removal() ? 1f : 0.46f;
        float g = cell.removal() ? 0.27f : 0.76f;
        float blue = cell.removal() ? 0.29f : 0.96f;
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
                    buffer.addVertex(poses.last(), px, py, pz).setColor(r, g, blue, 0.72f)
                            .setNormal(poses.last(), nx, ny, nz);
                    buffer.addVertex(poses.last(), px + nx, py + ny, pz + nz).setColor(r, g, blue, 0.72f)
                            .setNormal(poses.last(), nx, ny, nz);
                }
            }
        }
    }

    private static void drawPointer(PoseStack p, VertexConsumer b, float alpha) {
        pointerShape(p, b, 1.15f, 0, 0.05f, 0.10f, 0.14f, alpha);
        pointerShape(p, b, 0.91f, 0.006f, 0.94f, 0.97f, 1f, alpha);
        PreviewGeometry.face(p, b, 0.075f, 0.11f, 0.012f, 0.12f, 0.11f, 0.012f, 0.12f, -0.05f, 0.012f,
                0.075f, -0.05f, 0.012f, 0.28f, 0.67f, 0.91f, alpha);
    }

    private static void pointerShape(PoseStack p, VertexConsumer b, float s, float z, float r, float g, float blue,
            float alpha) {
        PreviewGeometry.face(p, b, 0, 0.27f * s, z, 0, -0.24f * s, z, 0.12f * s, -0.12f * s, z,
                0.27f * s, -0.09f * s, z, r, g, blue, alpha);
        PreviewGeometry.face(p, b, 0.12f * s, -0.10f * s, z, 0.20f * s, -0.30f * s, z, 0.29f * s, -0.26f * s, z,
                0.21f * s, -0.07f * s, z, r, g, blue, alpha);
    }

    private record ModelParts(BlockStateModel model, List<BlockModelPart> parts) {
    }

    private static final class TintConsumer implements VertexConsumer {
        private static final int OPACITY = 105;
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
            delegate.setColor(r * 180 / 255, g * 220 / 255, b, a * OPACITY / 255);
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
