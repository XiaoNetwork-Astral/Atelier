package me.bluefunny.atelier.camera;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.junit.jupiter.api.Test;

class PngImageTest {
    @Test
    void preservesEveryColorAndAlphaValue() throws IOException {
        var source = new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = {0xff99bee1, 0x80ff0000, 0x000000ff, 0x400000ff, 0xffffffff, 0xff000000};
        source.setRGB(0, 0, 3, 2, pixels, 0, 3);

        byte[] encoded = PngImage.encode(source);
        try (var png = new MemoryCacheImageInputStream(new ByteArrayInputStream(encoded))) {
            var reader = ImageIO.getImageReadersByFormatName("png").next();
            try {
                reader.setInput(png);
                BufferedImage restored = reader.read(0);
                assertEquals(3, restored.getWidth());
                assertEquals(2, restored.getHeight());
                assertArrayEquals(pixels, restored.getRGB(0, 0, 3, 2, null, 0, 3));
            } finally {
                reader.dispose();
            }
        }
    }
}
