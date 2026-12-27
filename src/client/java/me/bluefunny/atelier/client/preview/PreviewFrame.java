package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.api.v0.IrisProgram;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;

/** Extract on the client thread. Only camera-relative vertex data crosses into the draw phase. */
public final class PreviewFrame {
    private static final boolean IRIS = FabricLoader.getInstance().isModLoaded("iris");
    private static final RenderStateDataKey<Geometry> KEY = RenderStateDataKey.create(() -> "atelier:preview");
    public final CameraRenderState camera;
    public final PoseStack poses = new PoseStack();
    private final Geometry geometry;

    private PreviewFrame(LevelRenderState level, Geometry geometry) {
        this.camera = level.cameraRenderState;
        this.geometry = geometry;
    }

    static RenderPipeline pipeline(RenderPipeline pipeline) {
        RenderPipelines.register(pipeline);
        if (IRIS) {
            Iris.assign(pipeline);
        }

        return pipeline;
    }

    private static final class Iris {
        static boolean active() {
            return IrisApi.getInstance().isShaderPackInUse();
        }

        static void assign(RenderPipeline pipeline) {
            var format = pipeline.getVertexFormatBinding(0);
            var program = format == DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH
                    ? IrisProgram.LINES
                    : format == DefaultVertexFormat.POSITION_COLOR
                            ? IrisProgram.BASIC
                            : format == DefaultVertexFormat.POSITION_TEX_COLOR
                                    ? IrisProgram.TEXTURED
                                    : IrisProgram.ENTITIES_TRANSLUCENT;
            IrisApi.getInstance().assignPipeline(pipeline, program);
        }
    }

    static void register(Consumer<PreviewFrame> extract) {
        // Reuse arrays only when Minecraft hands the same state back for extraction.
        Map<LevelRenderState, Geometry> frames = new WeakHashMap<>();
        LevelExtractionEvents.END_EXTRACTION.register(context -> {
            var state = context.levelState();
            var geometry = frames.computeIfAbsent(state, ignored -> new Geometry());
            geometry.count = 0;
            extract.accept(new PreviewFrame(state, geometry));
            geometry.finish();
            if (geometry.count != 0) {
                state.setData(KEY, geometry);
            }
        });

        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            var geometry = context.levelState().getData(KEY);
            if (geometry == null) {
                return;
            }

            for (int i = 0; i < geometry.count; i++) {
                var batch = geometry.batches.get(i);
                if (batch.empty()) {
                    continue;
                }

                var group = context.submitNodeCollector().order(i + 1);
                // Iris inserts the hand and may replace the sky between these passes.
                // Only draw hidden fragments early, then the exposed ones with normal depth.
                var type = batch.type;
                if (type.pipeline().getDepthStencilState() == null && IRIS && Iris.active()
                        && group instanceof SubmitNodeCollection nodes) {
                    nodes.solid.submit(new CustomFeatureRenderer.Submit(
                            context.poseStack().last().copy(), RegionOverlay.hidden(type), batch::draw));
                    type = RegionOverlay.visible(type);
                }

                group.submitCustomGeometry(context.poseStack(), type, batch::draw);
            }
        });
    }

    public VertexConsumer buffer(RenderType type) {
        return buffer(type, 2f);
    }

    VertexConsumer buffer(RenderType type, float width) {
        if (geometry.count == geometry.batches.size()) {
            geometry.batches.add(new PreviewBatch());
        }
        var batch = geometry.batches.get(geometry.count++);
        batch.type = type;
        batch.reset(type.format(), width);
        return batch;
    }

    private static final class Geometry {
        final ArrayList<PreviewBatch> batches = new ArrayList<>();
        int count;

        void finish() {
            if (count < batches.size()) {
                batches.subList(count, batches.size()).clear();
            }
            for (var batch : batches) {
                batch.trim();
            }
        }
    }
}
