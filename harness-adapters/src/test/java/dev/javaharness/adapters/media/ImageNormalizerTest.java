package dev.javaharness.adapters.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class ImageNormalizerTest {
    private static byte[] createImage(int width, int height, String format, boolean alpha) throws Exception {
        var image = new BufferedImage(width, height, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(alpha ? new Color(20, 100, 220, 180) : new Color(30, 80, 160));
            g.fillRect(0, 0, width, height);
            g.setColor(Color.WHITE);
            g.drawLine(0, 0, width - 1, height - 1);
        } finally {
            g.dispose();
        }
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out));
        return out.toByteArray();
    }

    @Test
    void passesThroughSmallPngAndReportsExactDimensions() throws Exception {
        byte[] png = createImage(320, 180, "png", false);
        var result = ImageNormalizer.normalizeBytes("screen.png", "image/png", png, 1280);

        assertEquals("screen.png", result.image().name());
        assertEquals("image/png", result.image().mediaType());
        assertEquals(320, result.originalWidth());
        assertEquals(180, result.originalHeight());
        assertEquals(320, result.scaledWidth());
        assertEquals(180, result.scaledHeight());
        assertFalse(result.image().data().isEmpty());
        assertEquals(png.length, result.decodedBytes().length);
    }

    @Test
    void downscalesOversizedImagesProportionallyAndDecodesCleanly() throws Exception {
        byte[] png = createImage(400, 200, "png", false);
        var result = ImageNormalizer.normalizeBase64(
                "wide.png", "image/png; charset=binary", Base64.getEncoder().encodeToString(png), 100);

        assertEquals(400, result.originalWidth());
        assertEquals(200, result.originalHeight());
        assertEquals(100, result.scaledWidth());
        assertEquals(50, result.scaledHeight());
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(result.decodedBytes()));
        assertEquals(100, decoded.getWidth());
        assertEquals(50, decoded.getHeight());
    }

    @Test
    void normalizesJpgAliasAndDownscalesJpeg() throws Exception {
        byte[] jpg = createImage(200, 400, "jpeg", false);
        var result = ImageNormalizer.normalizeBytes("", "image/jpg", jpg, 100);

        assertEquals("image.jpg", result.image().name());
        assertEquals("image/jpeg", result.image().mediaType());
        assertEquals(200, result.originalWidth());
        assertEquals(400, result.originalHeight());
        assertEquals(50, result.scaledWidth());
        assertEquals(100, result.scaledHeight());
    }

    @Test
    void validatesWebpHeaderAndExtractsDimensions() {
        // Minimal valid RIFF/WEBP VP8L header encoding 640x480:
        // bits = (640 - 1) | ((480 - 1) << 14) = 639 | (479 << 14)
        int bits = (640 - 1) | ((480 - 1) << 14);
        byte[] webp = new byte[26];
        System.arraycopy("RIFF".getBytes(), 0, webp, 0, 4);
        System.arraycopy("WEBP".getBytes(), 0, webp, 8, 4);
        System.arraycopy("VP8L".getBytes(), 0, webp, 12, 4);
        webp[20] = 0x2F;
        webp[21] = (byte) (bits & 0xFF);
        webp[22] = (byte) ((bits >>> 8) & 0xFF);
        webp[23] = (byte) ((bits >>> 16) & 0xFF);
        webp[24] = (byte) ((bits >>> 24) & 0xFF);

        var result = ImageNormalizer.normalizeBytes("clip.webp", "image/webp", webp, 1280);
        assertEquals("image/webp", result.image().mediaType());
        assertEquals(640, result.originalWidth());
        assertEquals(480, result.originalHeight());
        assertEquals(640, result.scaledWidth());
        assertEquals(480, result.scaledHeight());
    }

    @Test
    void rejectsUnsupportedMimeTypesCorruptDataAndOversizedPayloads() throws Exception {
        byte[] png = createImage(32, 32, "png", false);
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBytes("x.svg", "image/svg+xml", "<svg/>".getBytes()));
        assertThrows(IllegalArgumentException.class, () -> ImageNormalizer.normalizeBytes("x.png", "", png));
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBytes("x.png", "image/png", new byte[0]));
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBytes("x.png", "image/png", "not-an-image".getBytes()));
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBytes("x.webp", "image/webp", "not-a-webp".getBytes()));
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBase64("x.png", "image/png", "!!!invalid-base64!!!"));
        assertThrows(
                IllegalArgumentException.class,
                () -> ImageNormalizer.normalizeBytes(
                        "huge.png", "image/png", new byte[ImageNormalizer.MAX_RAW_BYTES + 1]));
        assertThrows(
                IllegalArgumentException.class, () -> ImageNormalizer.normalizeBytes("x.png", "image/png", png, 4));
    }
}
