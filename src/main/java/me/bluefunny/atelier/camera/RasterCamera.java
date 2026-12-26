package me.bluefunny.atelier.camera;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Arrays;

import net.minecraft.world.phys.Vec3;

public final class RasterCamera {
    private static final long MAX_IMAGE_PIXELS = 4_194_304;
    private static final long MAX_DOWNSAMPLE_SOURCE_PIXELS = MAX_IMAGE_PIXELS * 4;
    private static final int MAX_TRANSPARENT_FRAGMENTS = 2_000_000;
    private static final double[] SRGB_TO_LINEAR = createLinearLookup();
    private static final byte[] LINEAR_TO_SRGB = createSrgbLookup();

    static final double NEAR = 0.05;

    public record View(Vec3 eye, Orientation orientation, double fov, double orthoWidth, int width, int height) {
        public View(double x, double y, double z, double targetX, double targetY, double targetZ, double fov,
                double orthoWidth, int width, int height) {
            this(new Vec3(x, y, z), Orientation.look(new Vec3(targetX - x, targetY - y, targetZ - z)),
                    fov, orthoWidth, width, height);
        }

        public View resize(int width, int height) {
            return new View(eye, orientation, fov, orthoWidth, width, height);
        }

        public double scale() {
            return orthoWidth > 0 ? width / orthoWidth : height / (2 * Math.tan(Math.toRadians(fov) / 2));
        }
    }

    public record Vertex(double x, double y, double z, float u, float v, int color) {
    }

    public record Texture(int width, int height, int[] argb) {
        public Texture {
            if (width <= 0 || height <= 0 || argb == null || (long) width * height != argb.length) {
                throw new IllegalArgumentException("Invalid texture");
            }
        }
    }

    private final View view;
    private final double scale;
    private final double fx;
    private final double fy;
    private final double fz;
    private final double rx;
    private final double ry;
    private final double rz;
    private final double ux;
    private final double uy;
    private final double uz;
    private final int[] opaque;
    private final int[] heads;
    private final double[] depth;
    private int[] next = new int[1024];
    private int[] colors = new int[1024];
    private double[] depths = new double[1024];
    private int fragments;

    public RasterCamera(View view) {
        validate(view);
        this.view = view;
        scale = view.scale();
        var axes = view.orientation;
        fx = axes.forward().x;
        fy = axes.forward().y;
        fz = axes.forward().z;
        rx = axes.right().x;
        ry = axes.right().y;
        rz = axes.right().z;
        ux = axes.up().x;
        uy = axes.up().y;
        uz = axes.up().z;
        int size = view.width * view.height;
        opaque = new int[size];
        heads = new int[size];
        depth = new double[size];
        Arrays.fill(heads, -1);
        Arrays.fill(depth, Double.POSITIVE_INFINITY);

        for (int y = 0; y < view.height; y++) {
            double t = (double) y / Math.max(1, view.height - 1);
            int red = (int) (153 + 45 * t);
            int green = (int) (190 + 33 * t);
            int blue = (int) (225 + 19 * t);
            Arrays.fill(opaque, y * view.width, (y + 1) * view.width,
                    0xff000000 | red << 16 | green << 8 | blue);
        }
    }

    public static void validate(View view) {
        if (view == null || view.width <= 0 || view.height <= 0) {
            throw new IllegalArgumentException("Invalid view dimensions");
        }
        if ((long) view.width * view.height > MAX_IMAGE_PIXELS) {
            throw new IllegalArgumentException("View exceeds the 4,194,304 pixel limit");
        }
        if (view.eye == null || view.orientation == null || !Double.isFinite(view.eye.lengthSqr())
                || !(view.fov > 0 && view.fov < 180) || view.orthoWidth < 0 || !Double.isFinite(view.orthoWidth)
                || !Double.isFinite(view.scale()) || view.scale() <= 0) {
            throw new IllegalArgumentException("Invalid view");
        }
    }

    public static BufferedImage downsample2x(BufferedImage original) {
        if (original == null) {
            throw new IllegalArgumentException("Image is required");
        }
        int width = original.getWidth();
        int height = original.getHeight();
        if ((width & 1) != 0 || (height & 1) != 0
                || (long) width * height > MAX_DOWNSAMPLE_SOURCE_PIXELS) {
            throw new IllegalArgumentException("Image must be even-sized and within the 16,777,216 pixel limit");
        }

        BufferedImage result = new BufferedImage(width / 2, height / 2, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) result.getRaster().getDataBuffer()).getData();
        int[] rows = new int[width * 2];
        var raster = original.getRaster();
        boolean packedArgb = original.getType() == BufferedImage.TYPE_INT_ARGB;
        int output = 0;
        for (int y = 0; y < height; y += 2) {
            if (packedArgb) {
                raster.getDataElements(0, y, width, 2, rows);
            } else {
                original.getRGB(0, y, width, 2, rows, 0, width);
            }

            for (int x = 0; x < width; x += 2) {
                int topLeft = rows[x];
                int topRight = rows[x + 1];
                int bottomLeft = rows[width + x];
                int bottomRight = rows[width + x + 1];
                pixels[output++] = topLeft == topRight && topLeft == bottomLeft && topLeft == bottomRight
                        ? topLeft
                        : averageLinearPremultiplied(topLeft, topRight, bottomLeft, bottomRight);
            }
        }

        return result;
    }

    public void quad(Vertex a, Vertex b, Vertex c, Vertex d, Texture texture) {
        if (texture == null) {
            throw new IllegalArgumentException("Texture is required");
        }
        var first = convert(a);
        var third = convert(c);
        triangle(first, convert(b), third, texture);
        triangle(first, third, convert(d), texture);
    }

    private double[] convert(Vertex v) {
        if (v == null || !Double.isFinite(v.x) || !Double.isFinite(v.y) || !Double.isFinite(v.z)
                || !Float.isFinite(v.u) || !Float.isFinite(v.v)) {
            throw new IllegalArgumentException("Invalid vertex");
        }

        double x = v.x - view.eye.x;
        double y = v.y - view.eye.y;
        double z = v.z - view.eye.z;
        return new double[]{x * rx + y * ry + z * rz, x * ux + y * uy + z * uz,
                x * fx + y * fy + z * fz, v.u, v.v, (v.color >>> 24) & 255, (v.color >>> 16) & 255,
                (v.color >>> 8) & 255, v.color & 255};
    }

    private void triangle(double[] a, double[] b, double[] c, Texture texture) {
        boolean aVisible = a[2] >= NEAR;
        boolean bVisible = b[2] >= NEAR;
        boolean cVisible = c[2] >= NEAR;
        if (aVisible && bVisible && cVisible) {
            raster(a, b, c, texture);
            return;
        }
        if (!aVisible && !bVisible && !cVisible) {
            return;
        }

        double[][] input = {a, b, c};
        double[][] clipped = new double[4][];
        int count = 0;
        for (int i = 0; i < 3; i++) {
            double[] p = input[i];
            double[] q = input[(i + 1) % 3];
            boolean pin = p[2] >= NEAR;
            boolean qin = q[2] >= NEAR;
            if (pin) {
                clipped[count++] = p;
            }

            if (pin != qin) {
                double t = (NEAR - p[2]) / (q[2] - p[2]);
                double[] intersection = new double[9];
                for (int j = 0; j < intersection.length; j++) {
                    intersection[j] = p[j] + t * (q[j] - p[j]);
                }

                intersection[2] = NEAR;
                clipped[count++] = intersection;
            }
        }
        for (int i = 1; i + 1 < count; i++) {
            raster(clipped[0], clipped[i], clipped[i + 1], texture);
        }
    }

    private void raster(double[] a, double[] b, double[] c, Texture texture) {
        double[] p = project(a);
        double[] q = project(b);
        double[] r = project(c);
        double area = edge(p, q, r[0], r[1]);
        if (!Double.isFinite(area) || Math.abs(area) < 1e-12) {
            return;
        }
        if (area < 0) {
            double[] swap = q;
            q = r;
            r = swap;
            area = -area;
        }

        int minX = (int) Math.max(0, Math.ceil(Math.min(p[0], Math.min(q[0], r[0])) - 0.5));
        int maxX = (int) Math.min(view.width - 1, Math.floor(Math.max(p[0], Math.max(q[0], r[0])) - 0.5));
        int minY = (int) Math.max(0, Math.ceil(Math.min(p[1], Math.min(q[1], r[1])) - 0.5));
        int maxY = (int) Math.min(view.height - 1, Math.floor(Math.max(p[1], Math.max(q[1], r[1])) - 0.5));
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                double w0 = edge(q, r, x + 0.5, y + 0.5);
                double w1 = edge(r, p, x + 0.5, y + 0.5);
                double w2 = edge(p, q, x + 0.5, y + 0.5);
                if (!inside(w0, q, r) || !inside(w1, r, p) || !inside(w2, p, q)) {
                    continue;
                }

                w0 /= area;
                w1 /= area;
                w2 /= area;
                double inverse = w0 * p[2] + w1 * q[2] + w2 * r[2];
                double z = view.orthoWidth > 0 ? inverse : 1 / inverse;
                int index = y * view.width + x;
                if (!(z < depth[index])) {
                    continue;
                }

                double factor = view.orthoWidth > 0 ? 1 : z;
                double u = (w0 * p[3] + w1 * q[3] + w2 * r[3]) * factor;
                double v = (w0 * p[4] + w1 * q[4] + w2 * r[4]) * factor;
                int tx = (int) Math.min(texture.width - 1, Math.max(0, Math.floor(u * texture.width)));
                int ty = (int) Math.min(texture.height - 1, Math.max(0, Math.floor(v * texture.height)));
                int texel = texture.argb[ty * texture.width + tx];
                int color = 0;

                for (int channel = 0; channel < 4; channel++) {
                    int shift = channel * 8;
                    int multiplier = (int) Math.round((w0 * p[8 - channel] + w1 * q[8 - channel]
                            + w2 * r[8 - channel]) * factor);
                    color |= Math.max(0, Math.min(255, ((texel >>> shift) & 255) * multiplier / 255)) << shift;
                }

                int alpha = color >>> 24;
                if (alpha == 255) {
                    opaque[index] = color;
                    depth[index] = z;
                } else if (alpha != 0) {
                    addFragment(index, z, color);
                }
            }
        }
    }

    private double[] project(double[] v) {
        double divisor = view.orthoWidth > 0 ? 1 : v[2];
        double[] p = new double[9];
        p[0] = view.width * 0.5 + v[0] * scale / divisor;
        p[1] = view.height * 0.5 - v[1] * scale / divisor;
        p[2] = view.orthoWidth > 0 ? v[2] : 1 / v[2];
        for (int i = 3; i < p.length; i++) {
            p[i] = v[i] / divisor;
        }

        return p;
    }

    private static double edge(double[] a, double[] b, double x, double y) {
        return (b[0] - a[0]) * (y - a[1]) - (b[1] - a[1]) * (x - a[0]);
    }

    private static boolean inside(double edge, double[] a, double[] b) {
        return edge > 0 || (edge == 0 && (b[1] < a[1] || (b[1] == a[1] && b[0] > a[0])));
    }

    private void addFragment(int pixel, double z, int color) {
        if (fragments >= MAX_TRANSPARENT_FRAGMENTS) {
            throw new IllegalStateException("Transparent fragment limit exceeded");
        }
        if (fragments == next.length) {
            int size = Math.min(MAX_TRANSPARENT_FRAGMENTS, Math.multiplyExact(next.length, 2));
            next = Arrays.copyOf(next, size);
            colors = Arrays.copyOf(colors, size);
            depths = Arrays.copyOf(depths, size);
        }

        next[fragments] = heads[pixel];
        colors[fragments] = color;
        depths[fragments] = z;
        heads[pixel] = fragments++;
    }

    private static int averageLinearPremultiplied(int first, int second, int third, int fourth) {
        int alphaSum = (first >>> 24) + (second >>> 24) + (third >>> 24) + (fourth >>> 24);
        double red = toLinear((first >>> 16) & 255) * (first >>> 24)
                + toLinear((second >>> 16) & 255) * (second >>> 24)
                + toLinear((third >>> 16) & 255) * (third >>> 24)
                + toLinear((fourth >>> 16) & 255) * (fourth >>> 24);
        double green = toLinear((first >>> 8) & 255) * (first >>> 24)
                + toLinear((second >>> 8) & 255) * (second >>> 24)
                + toLinear((third >>> 8) & 255) * (third >>> 24)
                + toLinear((fourth >>> 8) & 255) * (fourth >>> 24);
        double blue = toLinear(first & 255) * (first >>> 24)
                + toLinear(second & 255) * (second >>> 24)
                + toLinear(third & 255) * (third >>> 24)
                + toLinear(fourth & 255) * (fourth >>> 24);
        int alpha = (alphaSum + 2) / 4;
        if (alphaSum == 0) {
            return 0;
        }

        return alpha << 24 | toSrgb(red / alphaSum) << 16 | toSrgb(green / alphaSum) << 8
                | toSrgb(blue / alphaSum);
    }

    private static double toLinear(int channel) {
        return SRGB_TO_LINEAR[channel];
    }

    private static int toSrgb(double linear) {
        int index = Math.max(0, Math.min(65_535, (int) Math.round(linear * 65_535)));
        return LINEAR_TO_SRGB[index] & 255;
    }

    private static double[] createLinearLookup() {
        double[] lookup = new double[256];
        for (int channel = 0; channel < lookup.length; channel++) {
            double srgb = channel / 255.0;
            lookup[channel] = srgb <= 0.04045 ? srgb / 12.92 : Math.pow((srgb + 0.055) / 1.055, 2.4);
        }

        return lookup;
    }

    private static byte[] createSrgbLookup() {
        byte[] lookup = new byte[65_536];
        for (int index = 0; index < lookup.length; index++) {
            double linear = index / 65_535.0;
            double srgb = linear <= 0.0031308 ? 12.92 * linear : 1.055 * Math.pow(linear, 1 / 2.4) - 0.055;
            lookup[index] = (byte) Math.max(0, Math.min(255, (int) Math.round(srgb * 255)));
        }

        return lookup;
    }

    public BufferedImage image() {
        BufferedImage result = new BufferedImage(view.width, view.height, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) result.getRaster().getDataBuffer()).getData();
        System.arraycopy(opaque, 0, pixels, 0, opaque.length);
        if (fragments == 0) {
            return result;
        }

        int[] order = new int[16];
        for (int pixel = 0; pixel < pixels.length; pixel++) {
            if (heads[pixel] < 0) {
                continue;
            }

            int count = 0;
            for (int i = heads[pixel]; i >= 0; i = next[i]) {
                if (depths[i] >= depth[pixel]) {
                    continue;
                }
                if (count == order.length) {
                    order = Arrays.copyOf(order, Math.min(MAX_TRANSPARENT_FRAGMENTS, order.length * 2));
                }

                order[count++] = i;
            }
            sortFragments(order, count);
            int color = pixels[pixel];
            for (int n = 0; n < count; n++) {
                int source = colors[order[n]];
                int alpha = source >>> 24;
                int blended = 0xff000000;

                for (int shift = 0; shift <= 16; shift += 8) {
                    int value = (((source >>> shift) & 255) * alpha + ((color >>> shift) & 255) * (255 - alpha)
                            + 127) / 255;
                    blended |= value << shift;
                }

                color = blended;
            }
            pixels[pixel] = color;
        }
        return result;
    }

    private void sortFragments(int[] order, int count) {
        for (int start = count / 2 - 1; start >= 0; start--) {
            siftDown(order, start, count);
        }
        for (int end = count - 1; end > 0; end--) {
            int first = order[0];
            order[0] = order[end];
            order[end] = first;
            siftDown(order, 0, end);
        }
    }

    private void siftDown(int[] order, int root, int size) {
        while (root * 2 + 1 < size) {
            int child = root * 2 + 1;
            if (child + 1 < size && fragmentBefore(order[child + 1], order[child])) {
                child++;
            }

            if (!fragmentBefore(order[child], order[root])) {
                return;
            }
            int value = order[root];
            order[root] = order[child];
            order[child] = value;
            root = child;
        }
    }

    private boolean fragmentBefore(int first, int second) {
        int depthOrder = Double.compare(depths[first], depths[second]);
        return depthOrder < 0 || (depthOrder == 0 && first < second);
    }
}
