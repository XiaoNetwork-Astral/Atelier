package me.bluefunny.atelier.camera;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

public final class PngImage {
    private PngImage() {
    }

    public static byte[] encode(BufferedImage image) {
        var bytes = new ByteArrayOutputStream();
        // An explicit stream keeps ImageIO's default PNG compression and avoids a temporary file.
        try (var stream = new MemoryCacheImageOutputStream(bytes)) {
            if (!ImageIO.write(image, "png", stream)) {
                throw new IllegalStateException("PNG encoder is unavailable");
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not encode PNG", e);
        }

        return bytes.toByteArray();
    }
}
