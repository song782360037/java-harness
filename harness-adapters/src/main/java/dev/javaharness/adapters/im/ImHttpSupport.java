package dev.javaharness.adapters.im;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** IM 适配器共用的 HTTP 客户端构建、Multipart 拼装、长文本分片与附件下载辅助工具。 */
public final class ImHttpSupport {
    public static final ObjectMapper JSON = new ObjectMapper();
    public static final int MAX_DOWNLOAD_BYTES = 16 * 1024 * 1024;

    private ImHttpSupport() {}

    public static HttpClient buildClient(String proxyUrl, Duration connectTimeout) {
        var builder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout == null ? Duration.ofSeconds(15) : connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL);
        if (proxyUrl != null && !proxyUrl.isBlank()) {
            try {
                URI uri = URI.create(proxyUrl.strip());
                String host = uri.getHost();
                int port = uri.getPort();
                if (host != null && !host.isBlank() && port > 0) {
                    builder.proxy(ProxySelector.of(new InetSocketAddress(host, port)));
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid proxy URL falls back to direct connection.
            }
        }
        return builder.build();
    }

    public static String trimTrailingSlash(String url, String fallback) {
        String value = url == null || url.isBlank() ? fallback : url.strip();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    public static List<String> splitChunks(String text, int maxChars) {
        if (text == null || text.isEmpty()) return List.of("");
        if (text.length() <= maxChars) return List.of(text);
        var chunks = new ArrayList<String>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + maxChars);
            if (end < text.length()) {
                int nl = text.lastIndexOf('\n', end);
                if (nl > start + maxChars / 2) end = nl + 1;
            }
            chunks.add(text.substring(start, end));
            start = end;
        }
        return chunks;
    }

    public static byte[] downloadBytes(HttpClient http, String url, Map<String, String> headers) {
        if (url == null || url.isBlank()) return null;
        try {
            var req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(25))
                    .GET();
            if (headers != null) headers.forEach(req::header);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                if (resp.body().length > MAX_DOWNLOAD_BYTES) return null;
                return resp.body();
            }
        } catch (Exception ignored) {
            // Attachment download is best-effort.
        }
        return null;
    }

    public record MultipartBody(String contentType, byte[] bytes) {}

    public static MultipartBody buildMultipart(
            Map<String, String> fields, String fileField, String filename, String mediaType, byte[] fileBytes) {
        String boundary = "----JavaHarnessIm" + UUID.randomUUID().toString().replace("-", "");
        var out = new ByteArrayOutputStream();
        try {
            if (fields != null) {
                for (var entry : fields.entrySet()) {
                    out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(("Content-Disposition: form-data; name=\"" + escapeQuotes(entry.getKey()) + "\"\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.write((entry.getValue() == null ? "" : entry.getValue()).getBytes(StandardCharsets.UTF_8));
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                }
            }
            if (fileField != null && fileBytes != null) {
                String safeName = filename == null || filename.isBlank() ? "file.bin" : escapeQuotes(filename);
                String ct = mediaType == null || mediaType.isBlank() ? "application/octet-stream" : mediaType;
                out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Disposition: form-data; name=\"" + escapeQuotes(fileField) + "\"; filename=\""
                                + safeName + "\"\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Type: " + ct + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(fileBytes);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException never) {
            throw new IllegalStateException(never);
        }
        return new MultipartBody("multipart/form-data; boundary=" + boundary, out.toByteArray());
    }

    public static JsonNode readJson(String raw) {
        if (raw == null || raw.isBlank()) return JSON.createObjectNode();
        try {
            return JSON.readTree(raw);
        } catch (Exception error) {
            return JSON.createObjectNode();
        }
    }

    public static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception error) {
            throw new IllegalStateException("JSON serialization failed", error);
        }
    }

    public static String encodeCallbackData(String action, String targetId, String value) {
        String a = action == null ? "" : action;
        String t = targetId == null ? "" : targetId;
        String v = value == null ? "" : value;
        String raw = a + "|" + t + (v.isEmpty() ? "" : "|" + v);
        // Telegram callback_data is strictly limited to 64 bytes.
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 64) return raw;
        return a + "|" + t;
    }

    public static String[] decodeCallbackData(String data) {
        if (data == null || data.isBlank()) return new String[] {"", "", ""};
        String[] parts = data.split("\\|", 3);
        return new String[] {
            parts.length > 0 ? parts[0] : "", parts.length > 1 ? parts[1] : "", parts.length > 2 ? parts[2] : ""
        };
    }

    public static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public static String stripMentionPrefix(String text) {
        if (text == null) return "";
        return text.replaceAll("^\\s*(?:@[\\p{L}\\p{N}_.-]+\\s+)+", "").strip();
    }

    private static String escapeQuotes(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
