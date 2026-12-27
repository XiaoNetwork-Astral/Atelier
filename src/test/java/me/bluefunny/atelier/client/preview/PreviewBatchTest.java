package me.bluefunny.atelier.client.preview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import org.junit.jupiter.api.Test;

final class PreviewBatchTest {
    private static final int COUNT = 8193;
    private static final int ARGB = 0xff812345;

    @Test
    void reusesPagesAcrossFormatsWithoutStaleVertices() {
        var batch = new PreviewBatch();
        for (var format : new VertexFormat[]{DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH,
                DefaultVertexFormat.ENTITY, DefaultVertexFormat.POSITION_TEX_COLOR,
                DefaultVertexFormat.POSITION_COLOR}) {
            batch.reset(format, 2.5f);
            assertTrue(batch.empty());

            for (int i = 0; i < COUNT; i++) {
                batch.addVertex(i, -i, 1.25f).setColor(ARGB);
                if (format == DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH) {
                    batch.setNormal(0, 1, 0);
                    if (i % 2 != 0) {
                        batch.setLineWidth(7);
                    }
                } else if (format == DefaultVertexFormat.ENTITY) {
                    batch.setUv(.25f, .5f).setUv1(123, 456).setUv2(777, 888).setNormal(0, 1, 0);
                } else if (format == DefaultVertexFormat.POSITION_TEX_COLOR) {
                    batch.setUv(.25f, .5f);
                }
            }

            var output = new Check();
            batch.draw(null, output);
            assertEquals(COUNT, output.vertices);
            assertEquals(COUNT, output.colors);
            assertEquals(format == DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH ? COUNT : 0, output.widths);
            assertEquals(format == DefaultVertexFormat.ENTITY ? COUNT : 0, output.lights);
            assertEquals(format == DefaultVertexFormat.ENTITY || format == DefaultVertexFormat.POSITION_TEX_COLOR
                    ? COUNT
                    : 0, output.uvs);
            batch.reset(format, 1);
            batch.draw(null, output);
            assertEquals(COUNT, output.vertices);
        }
    }

    private static final class Check implements VertexConsumer {
        int vertices;
        int colors;
        int widths;
        int lights;
        int uvs;

        public VertexConsumer addVertex(float x, float y, float z) {
            assertEquals((float) vertices, x);
            assertEquals((float) -vertices, y);
            assertEquals(1.25f, z);
            vertices++;
            return this;
        }

        public VertexConsumer setColor(int r, int g, int b, int a) {
            return setColor(a << 24 | r << 16 | g << 8 | b);
        }

        public VertexConsumer setColor(int color) {
            assertEquals(ARGB, color);
            colors++;
            return this;
        }

        public VertexConsumer setUv(float u, float v) {
            assertEquals(.25f, u);
            assertEquals(.5f, v);
            uvs++;
            return this;
        }

        public VertexConsumer setUv1(int u, int v) {
            assertEquals(123, u);
            assertEquals(456, v);
            return this;
        }

        public VertexConsumer setUv2(int u, int v) {
            assertEquals(777, u);
            assertEquals(888, v);
            lights++;
            return this;
        }

        public VertexConsumer setUv3(float u, float v) {
            throw new AssertionError("Unexpected glint coordinates in preview");
        }

        public VertexConsumer setNormal(float x, float y, float z) {
            assertEquals(0f, x);
            assertEquals(1f, y);
            assertEquals(0f, z);
            return this;
        }

        public VertexConsumer setLineWidth(float width) {
            assertEquals(widths++ % 2 == 0 ? 2.5f : 7f, width);
            return this;
        }
    }
}
