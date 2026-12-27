package me.bluefunny.atelier.client.preview;

import java.util.ArrayList;
import java.util.Arrays;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.util.ARGB;

// Page large previews to avoid copying a multi-megabyte array on growth. Keep packed
// color and light values as integers: some bit patterns would be NaNs in a float[].
final class PreviewBatch implements VertexConsumer {
    private static final int PAGE = 16384;
    private final ArrayList<int[]> pages = new ArrayList<>();
    private int[] data = new int[256];
    private int page;
    private int used;
    private int stride;
    private int defaultWidth;
    private int quiet;
    RenderType type;

    boolean empty() {
        return used == 0;
    }

    PreviewBatch() {
        pages.add(data);
    }

    void reset(VertexFormat format, float width) {
        if (format == DefaultVertexFormat.POSITION_COLOR) {
            stride = 4;
        } else if (format == DefaultVertexFormat.POSITION_TEX_COLOR) {
            stride = 6;
        } else if (format == DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH) {
            stride = 8;
        } else if (format == DefaultVertexFormat.ENTITY) {
            stride = 11;
        } else {
            throw new IllegalArgumentException("Unsupported preview format " + format);
        }

        page = used = 0;
        data = pages.getFirst();
        defaultWidth = Float.floatToRawIntBits(width);
    }

    void trim() {
        if (pages.size() > page + 1 && ++quiet >= 60) {
            pages.subList(page + 1, pages.size()).clear();
            quiet = 0;
        } else if (pages.size() == page + 1) {
            quiet = 0;
        }
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        if (used + stride > data.length) {
            if (data.length < PAGE) {
                data = Arrays.copyOf(data, data.length * 2);
                pages.set(page, data);
            } else {
                if (++page == pages.size()) {
                    pages.add(new int[PAGE]);
                }

                data = pages.get(page);
                used = 0;
            }
        }
        data[used] = Float.floatToRawIntBits(x);
        data[used + 1] = Float.floatToRawIntBits(y);
        data[used + 2] = Float.floatToRawIntBits(z);
        if (stride == 8) {
            data[used + 7] = defaultWidth;
        }

        used += stride;
        return this;
    }

    @Override
    public VertexConsumer setColor(int red, int green, int blue, int alpha) {
        return setColor(ARGB.color(alpha, red, green, blue));
    }

    @Override
    public VertexConsumer setColor(int argb) {
        data[used - stride + 3] = argb;
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        data[used - stride + 4] = Float.floatToRawIntBits(u);
        data[used - stride + 5] = Float.floatToRawIntBits(v);
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        data[used - 5] = (u & 65535) | v << 16;
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        data[used - 4] = (u & 65535) | v << 16;
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        // Only the special glint format uses UV3. None of the preview pipelines have that attribute.
        return this;
    }

    @Override
    public VertexConsumer setNormal(float x, float y, float z) {
        int offset = used - (stride == 8 ? 4 : 3);
        data[offset] = Float.floatToRawIntBits(x);
        data[offset + 1] = Float.floatToRawIntBits(y);
        data[offset + 2] = Float.floatToRawIntBits(z);
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float value) {
        data[used - 1] = Float.floatToRawIntBits(value);
        return this;
    }

    void draw(PoseStack.Pose ignored, VertexConsumer out) {
        for (int p = 0; p <= page; p++) {
            int[] values = pages.get(p);
            int end = p == page ? used : values.length;
            for (int i = 0; i + stride <= end; i += stride) {
                float x = number(values[i]);
                float y = number(values[i + 1]);
                float z = number(values[i + 2]);
                int color = values[i + 3];
                if (stride == 11) {
                    out.addVertex(x, y, z, color, number(values[i + 4]), number(values[i + 5]),
                            values[i + 6], values[i + 7], number(values[i + 8]), number(values[i + 9]),
                            number(values[i + 10]));
                } else {
                    out.addVertex(x, y, z).setColor(color);
                    if (stride == 6) {
                        out.setUv(number(values[i + 4]), number(values[i + 5]));
                    } else if (stride == 8) {
                        out.setNormal(number(values[i + 4]), number(values[i + 5]), number(values[i + 6]))
                                .setLineWidth(number(values[i + 7]));
                    }
                }
            }
        }
    }

    private static float number(int value) {
        return Float.intBitsToFloat(value);
    }
}
