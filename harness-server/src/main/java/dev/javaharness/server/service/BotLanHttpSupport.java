package dev.javaharness.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import dev.javaharness.spi.HarnessException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 局域网移动伴侣服务的静态资源解析、Multipart 解析、SSE 输出与 HTTP/网络工具函数。 */
final class BotLanHttpSupport {
    private static final Pattern SAFE_ASSET_NAME = Pattern.compile("^[a-zA-Z0-9._-]+$");
    private static final Pattern MULTIPART_BOUNDARY =
            Pattern.compile("boundary=(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_STAR =
            Pattern.compile("filename\\*=UTF-8''([^;\\r\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_QUOTED =
            Pattern.compile("filename=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PLAIN =
            Pattern.compile("filename=([^;\\s\\r\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final List<Path> DEV_DIST_CANDIDATES =
            List.of(Path.of("harness-web/dist"), Path.of("../harness-web/dist"));
    private static final List<Path> DEV_PUBLIC_CANDIDATES =
            List.of(Path.of("harness-web/public"), Path.of("../harness-web/public"));

    record MultipartFilePart(String filename, byte[] bytes) {}

    private BotLanHttpSupport() {}

    static byte[] loadFallbackPhoneHtml() {
        try (InputStream in = BotLanServer.class.getResourceAsStream("/bot-lan/phone.html")) {
            if (in != null) return in.readAllBytes();
        } catch (IOException ignored) {
            // Fallback below.
        }
        return "<!doctype html><html><body><h1>Java Harness Bot</h1></body></html>".getBytes(StandardCharsets.UTF_8);
    }

    static boolean hasPathTraversal(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return false;
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return lower.contains("..")
                || lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("%5c")
                || lower.contains("\\");
    }

    static boolean isSafeAssetName(String filename) {
        return filename != null
                && !filename.isEmpty()
                && !filename.contains("..")
                && SAFE_ASSET_NAME.matcher(filename).matches();
    }

    static String staticAssetContentType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".woff2")) return "font/woff2";
        return null;
    }

    static byte[] resolveStaticAsset(String relativePath, boolean allowPublicFallback) {
        try (InputStream in = BotLanServer.class.getResourceAsStream("/static/" + relativePath)) {
            if (in != null) return in.readAllBytes();
        } catch (IOException ignored) {
            // Fall through to dev dist directory.
        }
        byte[] fromDist = readFromDirectoryCandidates(DEV_DIST_CANDIDATES, relativePath);
        if (fromDist != null) return fromDist;
        if (allowPublicFallback) {
            return readFromDirectoryCandidates(DEV_PUBLIC_CANDIDATES, relativePath);
        }
        return null;
    }

    private static byte[] readFromDirectoryCandidates(List<Path> roots, String relativePath) {
        for (Path root : roots) {
            try {
                if (!Files.isDirectory(root)) continue;
                Path canonicalRoot = root.toAbsolutePath().normalize();
                Path target = canonicalRoot.resolve(relativePath).normalize();
                if (!target.startsWith(canonicalRoot) || !Files.isRegularFile(target)) continue;
                return Files.readAllBytes(target);
            } catch (IOException ignored) {
                // Try next candidate.
            }
        }
        return null;
    }

    static void writeSseEvent(OutputStream out, String eventName, String data) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("event: ").append(eventName).append('\n');
        for (String line : data.split("\n", -1)) {
            sb.append("data: ").append(line).append('\n');
        }
        sb.append('\n');
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static byte[] readLimitedBytes(InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new HarnessException("INVALID", "上传文件超过大小限制");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    static MultipartFilePart parseFirstMultipartFile(String contentType, byte[] body) {
        Matcher matcher = MULTIPART_BOUNDARY.matcher(contentType);
        if (!matcher.find()) throw new HarnessException("INVALID", "缺少 multipart boundary");
        String boundary = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] headerEnd = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

        int pos = indexOf(body, delimiter, 0);
        while (pos >= 0) {
            int partStart = pos + delimiter.length;
            if (partStart + 1 < body.length && body[partStart] == '-' && body[partStart + 1] == '-') {
                break;
            }
            if (partStart + 1 < body.length && body[partStart] == '\r' && body[partStart + 1] == '\n') {
                partStart += 2;
            }
            int headersStop = indexOf(body, headerEnd, partStart);
            if (headersStop < 0) break;
            String headers = new String(body, partStart, headersStop - partStart, StandardCharsets.UTF_8);
            int contentStart = headersStop + headerEnd.length;
            int nextDelimiter = indexOf(body, delimiter, contentStart);
            if (nextDelimiter < 0) break;
            int contentEnd = nextDelimiter;
            if (contentEnd >= 2 && body[contentEnd - 2] == '\r' && body[contentEnd - 1] == '\n') {
                contentEnd -= 2;
            }
            String filename = extractDispositionFilename(headers);
            if (filename != null) {
                return new MultipartFilePart(filename, Arrays.copyOfRange(body, contentStart, contentEnd));
            }
            pos = nextDelimiter;
        }
        return null;
    }

    private static String extractDispositionFilename(String headers) {
        Matcher star = FILENAME_STAR.matcher(headers);
        if (star.find()) {
            return URLDecoder.decode(star.group(1).strip(), StandardCharsets.UTF_8);
        }
        Matcher quoted = FILENAME_QUOTED.matcher(headers);
        if (quoted.find()) {
            return quoted.group(1).strip();
        }
        Matcher plain = FILENAME_PLAIN.matcher(headers);
        if (plain.find()) {
            return plain.group(1).strip();
        }
        return null;
    }

    private static int indexOf(byte[] haystack, byte[] needle, int fromIndex) {
        if (needle.length == 0 || fromIndex < 0) return -1;
        int limit = haystack.length - needle.length;
        outer:
        for (int i = fromIndex; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isTextual() && !item.asText().isBlank()) list.add(item.asText());
        }
        return list;
    }

    static int parsePositiveInt(String raw, String message) {
        try {
            int v = Integer.parseInt(raw);
            if (v <= 0) throw new HarnessException("INVALID", message);
            return v;
        } catch (NumberFormatException error) {
            throw new HarnessException("INVALID", message);
        }
    }

    static List<String> lanUrls(int port) {
        var urls = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        urls.add("http://" + addr.getHostAddress() + ":" + port + "/");
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to loopback below.
        }
        if (urls.isEmpty()) urls.add("http://127.0.0.1:" + port + "/");
        return urls;
    }

    static String extractCookie(List<String> headers, String name) {
        if (headers == null) return null;
        for (String header : headers) {
            for (String part : header.split(";")) {
                int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).strip().equals(name)) {
                    return part.substring(eq + 1).strip();
                }
            }
        }
        return null;
    }

    static String queryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isBlank()) return "";
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    static String guessDeviceName(String ua) {
        if (ua == null) return "移动设备";
        String lower = ua.toLowerCase(Locale.ROOT);
        if (lower.contains("iphone")) return "iPhone";
        if (lower.contains("ipad")) return "iPad";
        if (lower.contains("android")) return "Android 手机";
        if (lower.contains("macintosh")) return "Mac 浏览器";
        if (lower.contains("windows")) return "Windows 浏览器";
        return "移动设备";
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static JsonNode readJson(HttpExchange exchange, ObjectMapper json) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) return json.createObjectNode();
        return json.readTree(raw);
    }

    static void sendJson(HttpExchange exchange, ObjectMapper json, int status, Object body) throws IOException {
        sendBytes(exchange, status, "application/json; charset=utf-8", json.writeValueAsBytes(body));
    }

    static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
