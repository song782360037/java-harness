package dev.javaharness.adapters.media;

import dev.javaharness.spi.model.ModelImage;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * 纯 JDK 图像规范化工具：校验允许的 MIME 类型、限制原始载荷与像素尺寸、按最大边等比缩放，
 * 并输出适合模型视觉输入与持久化的紧凑 {@link ModelImage}。
 */
public final class ImageNormalizer {
    public static final int DEFAULT_MAX_EDGE = 1280;
    public static final int MIN_MAX_EDGE = 16;
    public static final int MAX_MAX_EDGE = 4096;
    public static final int MAX_RAW_BYTES = 20 * 1024 * 1024;
    static final int MAX_DIMENSION = 16_384;
    static final long MAX_PIXELS = 64_000_000L;
    private static final int PASSTHROUGH_MAX_BYTES = 1_500_000;
    private static final int COMPACT_PNG_THRESHOLD = 512 * 1024;
    private static final float JPEG_QUALITY = 0.85f;
    private static final long MAX_BASE64_LENGTH = ((long) MAX_RAW_BYTES * 4L) / 3L + 4096L;

    public record NormalizedImage(
            ModelImage image, int originalWidth, int originalHeight, int scaledWidth, int scaledHeight) {
        public byte[] decodedBytes() {
            return Base64.getDecoder().decode(image.data());
        }
    }

    private ImageNormalizer() {}

    public static NormalizedImage normalizeBytes(String name, String mimeType, byte[] rawBytes) {
        return normalizeBytes(name, mimeType, rawBytes, DEFAULT_MAX_EDGE);
    }

    public static NormalizedImage normalizeBytes(String name, String mimeType, byte[] rawBytes, int maxEdge) {
        String normalizedMime = normalizeMimeType(mimeType);
        validateMaxEdge(maxEdge);
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IllegalArgumentException("Image payload is empty");
        }
        if (rawBytes.length > MAX_RAW_BYTES) {
            throw new IllegalArgumentException("Image payload exceeds 20MB limit");
        }
        String safeName = sanitizeName(name, normalizedMime);
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(rawBytes))) {
            Iterator<ImageReader> readers =
                    input == null ? java.util.Collections.emptyIterator() : ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                if (normalizedMime.equals("image/webp")) {
                    return normalizeWebpPassthrough(safeName, rawBytes);
                }
                throw new IllegalArgumentException("Invalid or unsupported image data");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String detectedMime = detectedMime(reader.getFormatName());
                if (detectedMime == null) {
                    throw new IllegalArgumentException("Unsupported decoded image format");
                }
                int origW = reader.getWidth(0);
                int origH = reader.getHeight(0);
                validateDimensions(origW, origH);
                boolean needsScale = Math.max(origW, origH) > maxEdge;
                if (!needsScale && rawBytes.length <= PASSTHROUGH_MAX_BYTES && detectedMime.equals(normalizedMime)) {
                    String encoded = Base64.getEncoder().encodeToString(rawBytes);
                    return new NormalizedImage(
                            new ModelImage(safeName, normalizedMime, encoded), origW, origH, origW, origH);
                }
                BufferedImage source = reader.read(0);
                if (source == null) {
                    throw new IllegalArgumentException("Failed to decode image");
                }
                int scaledW = origW;
                int scaledH = origH;
                BufferedImage working = source;
                if (needsScale) {
                    double scale = (double) maxEdge / Math.max(origW, origH);
                    scaledW = Math.max(1, (int) Math.round(origW * scale));
                    scaledH = Math.max(1, (int) Math.round(origH * scale));
                    working = resize(source, scaledW, scaledH);
                }
                Encoded encoded = encodeCompact(working, normalizedMime);
                ModelImage modelImage = new ModelImage(
                        safeName, encoded.mediaType(), Base64.getEncoder().encodeToString(encoded.bytes()));
                return new NormalizedImage(modelImage, origW, origH, scaledW, scaledH);
            } finally {
                reader.dispose();
            }
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw new IllegalArgumentException("Failed to process image: " + error.getMessage(), error);
        }
    }

    public static NormalizedImage normalizeBase64(String name, String mimeType, String base64Data) {
        return normalizeBase64(name, mimeType, base64Data, DEFAULT_MAX_EDGE);
    }

    public static NormalizedImage normalizeBase64(String name, String mimeType, String base64Data, int maxEdge) {
        normalizeMimeType(mimeType);
        validateMaxEdge(maxEdge);
        if (base64Data == null || base64Data.isBlank()) {
            throw new IllegalArgumentException("Image base64 payload is empty");
        }
        if (base64Data.length() > MAX_BASE64_LENGTH) {
            throw new IllegalArgumentException("Image payload exceeds 20MB limit");
        }
        byte[] raw;
        try {
            raw = Base64.getMimeDecoder().decode(base64Data);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid base64 image payload", error);
        }
        return normalizeBytes(name, mimeType, raw, maxEdge);
    }

    public static String normalizeMimeType(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            throw new IllegalArgumentException("Missing image MIME type");
        }
        String normalized = mimeType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (normalized.equals("image/jpg")) {
            normalized = "image/jpeg";
        }
        if (!ModelImage.MEDIA_TYPES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported image MIME type: " + normalized);
        }
        return normalized;
    }

    private static void validateMaxEdge(int maxEdge) {
        if (maxEdge < MIN_MAX_EDGE || maxEdge > MAX_MAX_EDGE) {
            throw new IllegalArgumentException("maxEdge must be between " + MIN_MAX_EDGE + " and " + MAX_MAX_EDGE);
        }
    }

    private static void validateDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException("Image dimensions out of bounds: " + width + "x" + height);
        }
        if ((long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException("Image pixel count exceeds limit: " + width + "x" + height);
        }
    }

    private static String sanitizeName(String name, String mediaType) {
        String cleaned = name == null ? "" : name.strip();
        if (!cleaned.isEmpty()) return cleaned;
        return "image" + extensionFor(mediaType);
    }

    public static String extensionFor(String mediaType) {
        if (mediaType == null) return ".png";
        return switch (mediaType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT)) {
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            default -> ".png";
        };
    }

    private static String detectedMime(String formatName) {
        if (formatName == null) return null;
        return switch (formatName.strip().toLowerCase(Locale.ROOT)) {
            case "png" -> "image/png";
            case "jpeg", "jpg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> null;
        };
    }

    private static BufferedImage resize(BufferedImage source, int width, int height) {
        int type = source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage scaled = new BufferedImage(width, height, type);
        Graphics2D graphics = scaled.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return scaled;
    }

    private record Encoded(String mediaType, byte[] bytes) {}

    private static Encoded encodeCompact(BufferedImage image, String preferredMime) throws IOException {
        if (preferredMime.equals("image/jpeg")) {
            return new Encoded("image/jpeg", writeJpeg(image));
        }
        byte[] png = writePng(image);
        if (png.length > COMPACT_PNG_THRESHOLD && !hasTransparentPixel(image)) {
            byte[] jpeg = writeJpeg(image);
            if (jpeg.length < png.length) {
                return new Encoded("image/jpeg", jpeg);
            }
        }
        return new Encoded("image/png", png);
    }

    private static boolean hasTransparentPixel(BufferedImage image) {
        if (!image.getColorModel().hasAlpha()) return false;
        int w = image.getWidth();
        int h = image.getHeight();
        int stepX = Math.max(1, w / 64);
        int stepY = Math.max(1, h / 64);
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                if ((image.getRGB(x, y) >>> 24) < 0xFF) return true;
            }
        }
        return false;
    }

    private static byte[] writePng(BufferedImage image) throws IOException {
        var out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new IOException("No PNG writer available");
        }
        return out.toByteArray();
    }

    private static byte[] writeJpeg(BufferedImage image) throws IOException {
        BufferedImage rgb = image;
        if (image.getType() != BufferedImage.TYPE_INT_RGB) {
            rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = rgb.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
                graphics.drawImage(image, 0, 0, null);
            } finally {
                graphics.dispose();
            }
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new IOException("No JPEG writer available");
        }
        ImageWriter writer = writers.next();
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(JPEG_QUALITY);
            }
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    /** Standard JDK ImageIO lacks a built-in WebP decoder; validate magic bytes and parse header dimensions. */
    private static NormalizedImage normalizeWebpPassthrough(String name, byte[] rawBytes) {
        if (rawBytes.length < 16
                || rawBytes[0] != 'R'
                || rawBytes[1] != 'I'
                || rawBytes[2] != 'F'
                || rawBytes[3] != 'F'
                || rawBytes[8] != 'W'
                || rawBytes[9] != 'E'
                || rawBytes[10] != 'B'
                || rawBytes[11] != 'P') {
            throw new IllegalArgumentException("Invalid WebP image header");
        }
        int[] dims = parseWebpDimensions(rawBytes);
        int width = dims[0];
        int height = dims[1];
        if (width > 0 || height > 0) {
            validateDimensions(width, height);
        }
        String encoded = Base64.getEncoder().encodeToString(rawBytes);
        return new NormalizedImage(new ModelImage(name, "image/webp", encoded), width, height, width, height);
    }

    private static int[] parseWebpDimensions(byte[] data) {
        if (data.length < 24) return new int[] {0, 0};
        String chunk = new String(data, 12, 4, java.nio.charset.StandardCharsets.US_ASCII);
        if (chunk.equals("VP8 ") && data.length >= 30) {
            if ((data[23] & 0xFF) == 0x9D && (data[24] & 0xFF) == 0x01 && (data[25] & 0xFF) == 0x2A) {
                int w = ((data[26] & 0xFF) | ((data[27] & 0xFF) << 8)) & 0x3FFF;
                int h = ((data[28] & 0xFF) | ((data[29] & 0xFF) << 8)) & 0x3FFF;
                return new int[] {w, h};
            }
        } else if (chunk.equals("VP8L") && data.length >= 25 && (data[20] & 0xFF) == 0x2F) {
            int bits = (data[21] & 0xFF)
                    | ((data[22] & 0xFF) << 8)
                    | ((data[23] & 0xFF) << 16)
                    | ((data[24] & 0xFF) << 24);
            int w = (bits & 0x3FFF) + 1;
            int h = ((bits >>> 14) & 0x3FFF) + 1;
            return new int[] {w, h};
        } else if (chunk.equals("VP8X") && data.length >= 30) {
            int w = ((data[24] & 0xFF) | ((data[25] & 0xFF) << 8) | ((data[26] & 0xFF) << 16)) + 1;
            int h = ((data[27] & 0xFF) | ((data[28] & 0xFF) << 8) | ((data[29] & 0xFF) << 16)) + 1;
            return new int[] {w, h};
        }
        return new int[] {0, 0};
    }
}
