package me.bluefunny.atelier.camera;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;

import org.junit.jupiter.api.Test;

import me.bluefunny.atelier.camera.RasterCamera.Texture;
import me.bluefunny.atelier.camera.RasterCamera.Vertex;
import me.bluefunny.atelier.camera.RasterCamera.View;

class RasterCameraTest {
    private static final Texture WHITE = new Texture(1, 1, new int[]{0xffffffff});

    private static Vertex v(double x, double y, double z, int color) {
        return new Vertex(x, y, z, 0, 0, color);
    }

    private static void square(RasterCamera camera, double z, double size, int color) {
        camera.quad(v(-size, -size, z, color), v(size, -size, z, color), v(size, size, z, color),
                v(-size, size, z, color), WHITE);
    }

    private static RasterCamera camera(double ortho) {
        return new RasterCamera(new View(0, 0, 0, 0, 0, -1, 90, ortho, 64, 64));
    }

    @Test
    void opaqueDepthIsIndependentOfSubmissionOrder() {
        for (boolean nearFirst : new boolean[]{false, true}) {
            RasterCamera camera = camera(0);
            if (nearFirst) {
                square(camera, -2, 1, 0xffff0000);
                square(camera, -4, 2, 0xff0000ff);
            } else {
                square(camera, -4, 2, 0xff0000ff);
                square(camera, -2, 1, 0xffff0000);
            }

            assertEquals(0xffff0000, camera.image().getRGB(32, 32));
        }
    }

    @Test
    void clipsGeometryCrossingNearPlane() {
        RasterCamera camera = camera(0);
        camera.quad(v(-0.3, -0.1, 0.1, 0xffff0000), v(1, -1, -1, 0xffff0000),
                v(1, 1, -1, 0xffff0000), v(-0.3, 0.1, 0.1, 0xffff0000), WHITE);
        assertEquals(0xffff0000, camera.image().getRGB(40, 32));
    }

    @Test
    void perspectiveChangesSizeButOrthographicDoesNot() {
        RasterCamera perspective = camera(0);
        square(perspective, -4, 1, 0xffff0000);
        RasterCamera orthographic = camera(4);
        square(orthographic, -4, 1, 0xffff0000);
        assertNotEquals(0xffff0000, perspective.image().getRGB(45, 32));
        assertEquals(0xffff0000, orthographic.image().getRGB(45, 32));
    }

    @Test
    void verticalDownLooksNorthAtTop() {
        RasterCamera camera = new RasterCamera(new View(0, 2, 0, 0, 0, 0, 90, 4, 64, 64));
        camera.quad(v(-1, 0, -1, 0xffff0000), v(1, 0, -1, 0xffff0000),
                v(1, 0, -0.2, 0xffff0000), v(-1, 0, -0.2, 0xffff0000), WHITE);
        BufferedImage image = camera.image();
        assertEquals(0xffff0000, image.getRGB(32, 24));
        assertNotEquals(0xffff0000, image.getRGB(32, 40));
    }

    @Test
    void transparentLayersAreSortedAndCutoutsDoNotWriteDepth() {
        for (boolean nearFirst : new boolean[]{false, true}) {
            RasterCamera camera = camera(0);
            square(camera, -6, 3, 0xff0000ff);
            if (nearFirst) {
                square(camera, -2, 1, 0x80ff0000);
                square(camera, -4, 2, 0x8000ff00);
            } else {
                square(camera, -4, 2, 0x8000ff00);
                square(camera, -2, 1, 0x80ff0000);
            }

            square(camera, -1, 1, 0x00ffffff);
            int color = camera.image().getRGB(32, 32);
            assertEquals(128, (color >>> 16) & 255);
            assertEquals(64, (color >>> 8) & 255);
            assertEquals(63, color & 255);
        }
    }

    @Test
    void renderedImageRemainsIndependentOfLaterDrawing() {
        RasterCamera camera = camera(0);
        BufferedImage before = camera.image();
        int background = before.getRGB(32, 32);
        square(camera, -2, 1, 0xffff0000);
        BufferedImage after = camera.image();

        assertEquals(background, before.getRGB(32, 32));
        assertEquals(0xffff0000, after.getRGB(32, 32));
        after.setRGB(32, 32, 0);
        assertEquals(0xffff0000, camera.image().getRGB(32, 32));
    }

    @Test
    void textureAndVertexColorAreMultiplied() {
        RasterCamera camera = camera(4);
        Texture texture = new Texture(2, 1, new int[]{0xffff0000, 0xff00ff00});
        camera.quad(new Vertex(-1, -1, -2, 0, 1, 0xff80ffff),
                new Vertex(1, -1, -2, 1, 1, 0xff80ffff), new Vertex(1, 1, -2, 1, 0, 0xff80ffff),
                new Vertex(-1, 1, -2, 0, 0, 0xff80ffff), texture);
        BufferedImage image = camera.image();
        assertEquals(0xff800000, image.getRGB(24, 32));
        assertEquals(0xff00ff00, image.getRGB(40, 32));
    }

    @Test
    void invalidViewIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RasterCamera(new View(0, 0, 0, 0, 0, 0, 90, 0, 1, 1)));
        assertThrows(IllegalArgumentException.class, () -> new RasterCamera(new View(0, 0, 0, 0, 0, -1, 180, 0, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                () -> new RasterCamera(new View(Double.NaN, 0, 0, 0, 0, -1, 90, 0, 1, 1)));
        assertTrue(camera(0).image().getRGB(0, 0) != 0);
    }

    @Test
    void downsampleBlendsInLinearLight() {
        BufferedImage source = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        source.setRGB(0, 0, 0xff000000);
        source.setRGB(1, 0, 0xffffffff);
        source.setRGB(0, 1, 0xffffffff);
        source.setRGB(1, 1, 0xff000000);

        BufferedImage result = RasterCamera.downsample2x(source);

        assertEquals(1, result.getWidth());
        assertEquals(1, result.getHeight());
        assertEquals(0xffbcbcbc, result.getRGB(0, 0));
    }

    @Test
    void downsamplePreservesSharpSolidColorsAndAvoidsTransparentColorFringes() {
        BufferedImage solid = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2; x++) {
                solid.setRGB(x, y, 0xff35a7e2);
            }
        }

        assertEquals(0xff35a7e2, RasterCamera.downsample2x(solid).getRGB(0, 0));

        BufferedImage blocks = new BufferedImage(4, 2, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2; x++) {
                blocks.setRGB(x, y, 0xff00ff00);
                blocks.setRGB(x + 2, y, 0xffff0000);
            }
        }

        BufferedImage crisp = RasterCamera.downsample2x(blocks);
        assertEquals(0xff00ff00, crisp.getRGB(0, 0));
        assertEquals(0xffff0000, crisp.getRGB(1, 0));

        BufferedImage edge = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        edge.setRGB(0, 0, 0xffff0000);
        edge.setRGB(1, 0, 0xffff0000);
        edge.setRGB(0, 1, 0x000000ff);
        edge.setRGB(1, 1, 0x000000ff);

        assertEquals(0x80ff0000, RasterCamera.downsample2x(edge).getRGB(0, 0));
    }

    @Test
    void downsampleReadsOffsetRastersAndConvertsPremultipliedPixels() {
        for (int type : new int[]{BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_INT_ARGB_PRE}) {
            var backing = new BufferedImage(8, 6, type);
            var source = backing.getSubimage(3, 3, 4, 2);
            for (int y = 0; y < source.getHeight(); y++) {
                source.setRGB(0, y, 0xff000000);
                source.setRGB(1, y, 0xffffffff);
                source.setRGB(2, y, 0x80ff0000);
                source.setRGB(3, y, 0);
            }

            BufferedImage result = RasterCamera.downsample2x(source);

            assertEquals(0xffbcbcbc, result.getRGB(0, 0));
            assertEquals(0x40ff0000, result.getRGB(1, 0));
        }
    }

    @Test
    void downsampleRequiresEvenDimensions() {
        assertThrows(IllegalArgumentException.class,
                () -> RasterCamera.downsample2x(new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)));
        assertThrows(IllegalArgumentException.class, () -> RasterCamera.downsample2x(null));
    }

    @Test
    void validateChecksProjectionWithoutRasterAllocation() {
        RasterCamera.validate(new View(0, 0, 0, 0, 0, -1, 90, 0, 2_000_000, 1));
        assertThrows(IllegalArgumentException.class,
                () -> RasterCamera.validate(new View(0, 0, 0, 0, 0, -1, 180, 4, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                () -> RasterCamera.validate(new View(0, 0, 0, 0, 0, 0, 90, 4, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                () -> RasterCamera.validate(new View(0, 0, 0, 0, 0, -1, 90, 0, 4096, 2048)));
    }
}
