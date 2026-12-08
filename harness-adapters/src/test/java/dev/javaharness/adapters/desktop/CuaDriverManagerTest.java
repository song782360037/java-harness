package dev.javaharness.adapters.desktop;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CuaDriverManagerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void installsWindowsBinaryZipDirectlyFromSha256SumsWithoutGitHubApi() throws Exception {
        byte[] binaryContent = "fake-cua-driver-exe-payload".getBytes(StandardCharsets.UTF_8);
        byte[] uiaHelperContent = "fake-cua-driver-uia-helper".getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = buildZip(Map.of(
                "cua-driver.exe", binaryContent,
                "cua-driver-uia.exe", uiaHelperContent,
                "cua_driver_abi.h", "header".getBytes(StandardCharsets.UTF_8)));
        String sha256 = sha256(zipBytes);
        String binaryAsset = "cua-driver-rs-0.73.3-windows-x86_64-binary.zip";
        String fullAsset = "cua-driver-rs-0.73.3-windows-x86_64.zip";

        String sha256Sums = String.join(
                "\n",
                "a".repeat(64) + "  cua-driver-rs-0.73.3-omniparser-agpl-windows-x86_64-binary.zip",
                "b".repeat(64) + "  cua-driver-rs-v0.73.3-skills.tar.gz",
                "c".repeat(64) + "  cua-hyprland-plugin-0.73.3.tar.gz",
                "d".repeat(64) + "  " + fullAsset,
                sha256 + "  " + binaryAsset,
                "e".repeat(64) + "  install.ps1");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            server.createContext("/cua-driver-rs-v0.73.3/SHA256SUMS", ex -> respond(ex, 200, sha256Sums));
            server.createContext("/cua-driver-rs-v0.73.3/" + binaryAsset, ex -> respondBytes(ex, 200, zipBytes));
            server.start();

            var manager =
                    new CuaDriverManager(tempDir.resolve("drivers"), "0.73.3", base, "Windows 11", "amd64", Map.of());
            var status = manager.install(DesktopControlSettings.defaults());

            assertTrue(status.installed(), status.downloadError());
            assertEquals("MANAGED", status.source());
            assertEquals("0.73.3", status.expectedVersion());
            assertEquals("", status.downloadError());
            assertEquals(100, status.downloadProgress());
            Path installed = Path.of(status.executablePath());
            assertTrue(Files.exists(installed));
            assertArrayEquals(binaryContent, Files.readAllBytes(installed));
            Path uiaSibling = installed.getParent().resolve("cua-driver-uia.exe");
            assertTrue(Files.exists(uiaSibling));
            assertArrayEquals(uiaHelperContent, Files.readAllBytes(uiaSibling));
            assertFalse(Files.exists(installed.getParent().resolve("cua_driver_abi.h")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void installsLinuxBinaryTarGzAndMacOsNativeArm64FromSha256Sums() throws Exception {
        byte[] linuxBin = "#!/bin/sh\necho cua-driver 0.73.3\n".getBytes(StandardCharsets.UTF_8);
        byte[] linuxTarGz = buildTarGz("cua-driver-rs/cua-driver", linuxBin);
        String linuxSha = sha256(linuxTarGz);
        String linuxBinaryAsset = "cua-driver-rs-0.73.3-linux-x86_64-binary.tar.gz";

        byte[] macBin = "#!/bin/sh\necho cua-driver 0.73.3\n".getBytes(StandardCharsets.UTF_8);
        byte[] macTarGz = buildTarGz("cua-driver", macBin);
        String macSha = sha256(macTarGz);
        String macAsset = "cua-driver-rs-0.73.3-darwin-arm64.tar.gz";

        String sums = String.join(
                "\n",
                macSha + "  " + macAsset,
                "1".repeat(64) + "  cua-driver-rs-0.73.3-darwin-universal-binary.tar.gz",
                linuxSha + " *" + linuxBinaryAsset,
                "2".repeat(64) + "  cua-driver-rs-0.73.3-linux-x86_64.tar.gz");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            server.createContext("/cua-driver-rs-v0.73.3/SHA256SUMS", ex -> respond(ex, 200, sums));
            server.createContext("/cua-driver-rs-v0.73.3/" + linuxBinaryAsset, ex -> respondBytes(ex, 200, linuxTarGz));
            server.createContext("/cua-driver-rs-v0.73.3/" + macAsset, ex -> respondBytes(ex, 200, macTarGz));
            server.start();

            var linuxMgr = new CuaDriverManager(tempDir.resolve("linux"), "0.73.3", base, "Linux", "amd64", Map.of());
            var linuxStatus = linuxMgr.install(DesktopControlSettings.defaults());
            assertTrue(linuxStatus.installed(), linuxStatus.downloadError());
            assertArrayEquals(linuxBin, Files.readAllBytes(Path.of(linuxStatus.executablePath())));

            var macMgr = new CuaDriverManager(
                    tempDir.resolve("mac"),
                    "0.73.3",
                    CuaDriverManager.DEFAULT_DOWNLOAD_BASE_URL,
                    "Mac OS X",
                    "aarch64",
                    Map.of(CuaDriverManager.ENV_HARNESS_DOWNLOAD_BASE, base));
            var macStatus = macMgr.install(DesktopControlSettings.defaults());
            assertTrue(macStatus.installed(), macStatus.downloadError());
            assertArrayEquals(macBin, Files.readAllBytes(Path.of(macStatus.executablePath())));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void supportsLegacyGitHubApiFallbackWhenDirectSha256SumsReturns404() throws Exception {
        byte[] binaryContent = "api-fallback-cua-driver".getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = buildZip("bin/cua-driver.exe", binaryContent);
        String sha256 = sha256(zipBytes);
        String assetName = "cua-driver-rs-0.73.3-windows-x86_64-binary.zip";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            String releaseJson = JSON.writeValueAsString(Map.of(
                    "tag_name",
                    "cua-driver-rs-v0.73.3",
                    "assets",
                    List.of(
                            Map.of(
                                    "name",
                                    "cua-driver-rs-0.73.3-omniparser-agpl-windows-x86_64.zip",
                                    "browser_download_url",
                                    base + "/agpl.zip"),
                            Map.of("name", assetName, "browser_download_url", base + "/download/" + assetName),
                            Map.of("name", "SHA256SUMS", "browser_download_url", base + "/download/SHA256SUMS"))));
            server.createContext("/releases/tags/cua-driver-rs-v0.73.3", ex -> respond(ex, 200, releaseJson));
            server.createContext("/download/" + assetName, ex -> respondBytes(ex, 200, zipBytes));
            server.createContext("/download/SHA256SUMS", ex -> respond(ex, 200, sha256 + "  " + assetName + "\n"));
            server.start();

            var manager = new CuaDriverManager(tempDir.resolve("api"), "0.73.3", base, "Windows 11", "amd64", Map.of());
            var status = manager.install(DesktopControlSettings.defaults());
            assertTrue(status.installed(), status.downloadError());
            assertArrayEquals(binaryContent, Files.readAllBytes(Path.of(status.executablePath())));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsTamperedSha256AndHandlesOfflineGracefully() throws Exception {
        byte[] zipBytes = buildZip("cua-driver.exe", "tampered".getBytes(StandardCharsets.UTF_8));
        String assetName = "cua-driver-rs-0.73.3-windows-x86_64-binary.zip";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            server.createContext(
                    "/cua-driver-rs-v0.73.3/SHA256SUMS",
                    ex -> respond(ex, 200, "0".repeat(64) + "  " + assetName + "\n"));
            server.createContext("/cua-driver-rs-v0.73.3/" + assetName, ex -> respondBytes(ex, 200, zipBytes));
            server.start();

            var manager =
                    new CuaDriverManager(tempDir.resolve("drivers"), "0.73.3", base, "Windows 11", "amd64", Map.of());
            var status = manager.install(DesktopControlSettings.defaults());
            assertFalse(status.installed());
            assertFalse(status.downloading());
            assertTrue(status.downloadError().contains("SHA-256"), status.downloadError());
        } finally {
            server.stop(0);
        }

        var offlineManager = new CuaDriverManager(
                tempDir.resolve("offline"), "0.73.3", "http://127.0.0.1:1", "Windows 11", "amd64", Map.of());
        var offlineStatus = offlineManager.install(DesktopControlSettings.defaults());
        assertFalse(offlineStatus.installed());
        assertFalse(offlineStatus.downloading());
        assertFalse(offlineStatus.downloadError().isBlank());
    }

    @Test
    void honorsMirrorEnvVarsProxyEnvVarsAndOfficialInstallLocations() throws Exception {
        assertEquals(
                "https://mirror.example.com/cua",
                CuaDriverManager.resolveDownloadBaseUrl(
                        CuaDriverManager.DEFAULT_DOWNLOAD_BASE_URL,
                        Map.of(CuaDriverManager.ENV_CUA_DOWNLOAD_BASE, "https://mirror.example.com/cua/")));
        assertEquals(
                "https://harness-mirror.example.com",
                CuaDriverManager.resolveDownloadBaseUrl(
                        "",
                        Map.of(
                                CuaDriverManager.ENV_HARNESS_DOWNLOAD_BASE,
                                "https://harness-mirror.example.com/",
                                CuaDriverManager.ENV_CUA_DOWNLOAD_BASE,
                                "https://other.example.com")));

        ProxySelector selector = CuaDriverManager.buildProxySelector(Map.of(
                "HTTPS_PROXY", "http://127.0.0.1:7890",
                "NO_PROXY", "internal.local,.corp.example"));
        assertEquals(
                Proxy.NO_PROXY,
                selector.select(URI.create("http://127.0.0.1:8080/test")).getFirst());
        assertEquals(
                Proxy.NO_PROXY,
                selector.select(URI.create("https://api.corp.example/x")).getFirst());
        Proxy githubProxy =
                selector.select(URI.create("https://github.com/trycua/cua")).getFirst();
        assertEquals(Proxy.Type.HTTP, githubProxy.type());
        assertEquals(InetSocketAddress.createUnresolved("127.0.0.1", 7890), githubProxy.address());

        // Official Windows installer default location: %LOCALAPPDATA%\Programs\Cua\cua-driver\bin\cua-driver.exe
        Path localAppData = tempDir.resolve("localappdata");
        Path officialExe = localAppData.resolve("Programs/Cua/cua-driver/bin/cua-driver.exe");
        Files.createDirectories(officialExe.getParent());
        Files.writeString(officialExe, "official-win-exe");
        var winMgr = new CuaDriverManager(
                tempDir.resolve("empty-drivers"),
                "0.73.3",
                "http://127.0.0.1:1",
                "Windows 11",
                "amd64",
                Map.of("LOCALAPPDATA", localAppData.toString(), "PATH", ""));
        var resolvedWin = winMgr.resolve(DesktopControlSettings.defaults());
        assertEquals("PATH", resolvedWin.source());
        assertEquals(officialExe.toAbsolutePath().normalize(), resolvedWin.executable());

        // Fallback to %USERPROFILE%\.cua-driver\packages\current\cua-driver.exe
        Path userHome = tempDir.resolve("home");
        Path pkgExe = userHome.resolve(".cua-driver/packages/current/cua-driver.exe");
        Files.createDirectories(pkgExe.getParent());
        Files.writeString(pkgExe, "official-pkg-exe");
        var pkgMgr = new CuaDriverManager(
                tempDir.resolve("empty-drivers"),
                "0.73.3",
                "http://127.0.0.1:1",
                "Windows 11",
                "amd64",
                Map.of("USERPROFILE", userHome.toString(), "PATH", ""));
        var resolvedPkg = pkgMgr.resolve(DesktopControlSettings.defaults());
        assertEquals("PATH", resolvedPkg.source());
        assertEquals(pkgExe.toAbsolutePath().normalize(), resolvedPkg.executable());
    }

    @Test
    void customPathTakesPrecedenceOverManagedDriver() throws Exception {
        Path customBin = tempDir.resolve("custom-driver.exe");
        Files.writeString(customBin, "custom");
        Path managedDir = tempDir.resolve("drivers/cua-driver/0.73.3");
        Files.createDirectories(managedDir);
        Files.writeString(managedDir.resolve("cua-driver.exe"), "managed");

        var manager = new CuaDriverManager(
                tempDir.resolve("drivers"), "0.73.3", "http://127.0.0.1:1", "Windows 11", "amd64", Map.of());
        var customSettings = new DesktopControlSettings(
                1,
                true,
                DesktopControlSettings.DRIVER_CUSTOM_PATH,
                customBin.toString(),
                DesktopControlSettings.DELIVERY_BACKGROUND,
                DesktopControlSettings.APPROVAL_AUTONOMOUS,
                false,
                false,
                1280,
                2,
                DesktopControlSettings.DEFAULT_SENSITIVE_BLOCKLIST,
                List.of());
        var resolved = manager.resolve(customSettings);
        assertEquals("CUSTOM", resolved.source());
        assertEquals(customBin.toAbsolutePath().normalize(), resolved.executable());
    }

    @Test
    void resumesInterruptedDownloadAcrossTwoMidBodyDropsUsingHttpRangeAndRedirect() throws Exception {
        byte[] binaryContent = new byte[128 * 1024];
        new Random(42L).nextBytes(binaryContent);
        byte[] uiaHelperContent = "fake-uia-helper-for-range-test".getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = buildZip(Map.of(
                "cua-driver.exe", binaryContent,
                "cua-driver-uia.exe", uiaHelperContent));
        String sha256 = sha256(zipBytes);
        String assetName = "cua-driver-rs-0.73.3-windows-x86_64-binary.zip";

        int total = zipBytes.length;
        int cut1 = total / 3;
        int cut2 = (total * 2) / 3;
        var tagHits = new AtomicInteger(0);
        var cdnAttempts = new AtomicInteger(0);
        var observedRanges = new CopyOnWriteArrayList<String>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            server.createContext(
                    "/cua-driver-rs-v0.73.3/SHA256SUMS", ex -> respond(ex, 200, sha256 + "  " + assetName + "\n"));
            // Simulate GitHub tag URL redirecting (302) to a fresh signed CDN URL on each attempt.
            server.createContext("/cua-driver-rs-v0.73.3/" + assetName, ex -> {
                int hop = tagHits.incrementAndGet();
                ex.getResponseHeaders().set("Location", base + "/cdn/token-" + hop + "/" + assetName);
                try (ex) {
                    ex.sendResponseHeaders(302, -1);
                }
            });
            server.createContext("/cdn/", ex -> {
                int attempt = cdnAttempts.incrementAndGet();
                String range = ex.getRequestHeaders().getFirst("Range");
                observedRanges.add(range == null ? "" : range);
                if (attempt == 1) {
                    // Attempt 1: 200 OK claiming full Content-Length, drop mid-body after cut1 bytes.
                    ex.getResponseHeaders().set("Connection", "close");
                    ex.sendResponseHeaders(200, total);
                    OutputStream out = ex.getResponseBody();
                    out.write(zipBytes, 0, cut1);
                    out.flush();
                    throw new IOException("simulated mid-body drop #1");
                }
                long start = parseRangeStart(range);
                if (attempt == 2) {
                    // Attempt 2: 206 Partial Content from cut1, drop mid-body at cut2.
                    ex.getResponseHeaders().set("Connection", "close");
                    ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (total - 1) + "/" + total);
                    ex.sendResponseHeaders(206, total - start);
                    OutputStream out = ex.getResponseBody();
                    out.write(zipBytes, (int) start, cut2 - (int) start);
                    out.flush();
                    throw new IOException("simulated mid-body drop #2");
                }
                // Attempt 3: 206 Partial Content from cut2 to EOF, complete cleanly.
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (total - 1) + "/" + total);
                try (ex) {
                    ex.sendResponseHeaders(206, total - start);
                    ex.getResponseBody().write(zipBytes, (int) start, total - (int) start);
                }
            });
            server.start();

            var manager = new CuaDriverManager(
                    tempDir.resolve("range-drivers"),
                    "0.73.3",
                    base,
                    "Windows 11",
                    "amd64",
                    Map.of(),
                    4,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(5),
                    20L);
            var status = manager.install(DesktopControlSettings.defaults());

            assertTrue(status.installed(), status.downloadError());
            assertEquals("", status.downloadError());
            assertFalse(status.downloading());
            assertEquals(100, status.downloadProgress());
            assertEquals(3, tagHits.get(), "Each retry should hit original tag URL for fresh redirect");
            assertEquals(3, cdnAttempts.get());
            assertEquals(List.of("", "bytes=" + cut1 + "-", "bytes=" + cut2 + "-"), observedRanges);

            Path installed = Path.of(status.executablePath());
            assertArrayEquals(binaryContent, Files.readAllBytes(installed));
            assertArrayEquals(
                    uiaHelperContent, Files.readAllBytes(installed.getParent().resolve("cua-driver-uia.exe")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void startInstallReturnsImmediatelyAndCompletesInBackground() throws Exception {
        byte[] binaryContent = "async-cua-driver-payload".getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = buildZip("cua-driver.exe", binaryContent);
        String sha256 = sha256(zipBytes);
        String assetName = "cua-driver-rs-0.73.3-windows-x86_64-binary.zip";

        var downloadStarted = new CountDownLatch(1);
        var releaseDownload = new CountDownLatch(1);
        var completedCallback = new CountDownLatch(1);
        var archiveHits = new AtomicInteger(0);

        ExecutorService pool = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        try {
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            server.createContext(
                    "/cua-driver-rs-v0.73.3/SHA256SUMS", ex -> respond(ex, 200, sha256 + "  " + assetName + "\n"));
            server.createContext("/cua-driver-rs-v0.73.3/" + assetName, ex -> {
                archiveHits.incrementAndGet();
                downloadStarted.countDown();
                try {
                    releaseDownload.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                respondBytes(ex, 200, zipBytes);
            });
            server.start();

            var manager = new CuaDriverManager(
                    tempDir.resolve("async-drivers"),
                    "0.73.3",
                    base,
                    "Windows 11",
                    "amd64",
                    Map.of(),
                    2,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(5),
                    20L);
            DesktopControlSettings settings = DesktopControlSettings.defaults();

            var started = manager.startInstall(settings, completedCallback::countDown);
            assertTrue(started.downloading(), "startInstall should immediately return downloading=true");
            assertTrue(started.downloadProgress() >= 1);
            assertEquals("", started.downloadError());

            assertTrue(downloadStarted.await(5, TimeUnit.SECONDS), "Background download should begin");
            // Concurrent startInstall while downloading must be idempotent.
            var duplicate = manager.startInstall(settings, () -> {});
            assertTrue(duplicate.downloading());

            releaseDownload.countDown();
            assertTrue(completedCallback.await(5, TimeUnit.SECONDS), "Completion callback should run");

            var done = manager.status(settings);
            assertTrue(done.installed(), done.downloadError());
            assertFalse(done.downloading());
            assertEquals(100, done.downloadProgress());
            assertEquals("", done.downloadError());
            assertEquals(1, archiveHits.get());
            assertArrayEquals(binaryContent, Files.readAllBytes(Path.of(done.executablePath())));
        } finally {
            releaseDownload.countDown();
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void translatesRawTransportErrorsIntoHelpfulChineseMessages() {
        String closedWithProgress =
                CuaDriverManager.formatUserError(new IOException("closed"), 12L * 1024 * 1024, 33_119_428L);
        assertTrue(closedWithProgress.contains("下载连接中途断开"), closedWithProgress);
        assertTrue(closedWithProgress.contains("12.0 / 31.6 MB"), closedWithProgress);
        assertTrue(closedWithProgress.contains("HTTPS_PROXY"), closedWithProgress);

        String resetNoProgress = CuaDriverManager.formatUserError(new IOException("Connection reset"), 0L, -1L);
        assertTrue(resetNoProgress.contains("下载连接中途断开"), resetNoProgress);
        assertFalse(resetNoProgress.contains("已下载"), resetNoProgress);

        String stalled = CuaDriverManager.formatUserError(
                new IOException("download stalled (no data received for 30s)"), 5L * 1024 * 1024, 33_119_428L);
        assertTrue(stalled.contains("下载连接超时"), stalled);
        assertTrue(stalled.contains("5.0 / 31.6 MB"), stalled);

        String connectNullMsg = CuaDriverManager.formatUserError(new ConnectException(), 0L, -1L);
        assertTrue(connectNullMsg.contains("无法连接到驱动下载服务器"), connectNullMsg);

        String localized = CuaDriverManager.formatUserError(new IOException("驱动安装包 SHA-256 校验失败"), 0L, -1L);
        assertEquals("驱动安装包 SHA-256 校验失败", localized);
    }

    private static long parseRangeStart(String rangeHeader) {
        assertNotNull(rangeHeader, "Expected Range header on resumed attempt");
        assertTrue(rangeHeader.startsWith("bytes=") && rangeHeader.endsWith("-"), "Unexpected Range: " + rangeHeader);
        return Long.parseLong(rangeHeader.substring("bytes=".length(), rangeHeader.length() - 1));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body)
            throws java.io.IOException {
        respondBytes(exchange, code, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void respondBytes(com.sun.net.httpserver.HttpExchange exchange, int code, byte[] bytes)
            throws java.io.IOException {
        try (exchange) {
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static byte[] buildZip(String entryName, byte[] content) throws Exception {
        return buildZip(Map.of(entryName, content));
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] buildTarGz(String entryName, byte[] content) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) {
            byte[] header = new byte[512];
            byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
            writeOctal(header, 100, 8, 0755);
            writeOctal(header, 108, 8, 0);
            writeOctal(header, 116, 8, 0);
            writeOctal(header, 124, 12, content.length);
            writeOctal(header, 136, 12, 0);
            header[156] = '0';
            System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
            header[263] = '0';
            header[264] = '0';
            for (int i = 148; i < 156; i++) header[i] = ' ';
            int sum = 0;
            for (byte b : header) sum += (b & 0xFF);
            writeOctal(header, 148, 8, sum);
            gz.write(header);
            gz.write(content);
            int pad = (512 - (content.length % 512)) % 512;
            if (pad > 0) gz.write(new byte[pad]);
            gz.write(new byte[1024]);
        }
        return out.toByteArray();
    }

    private static void writeOctal(byte[] buf, int offset, int length, long value) {
        String oct = Long.toOctalString(value);
        int digits = length - 1;
        String padded = "0".repeat(Math.max(0, digits - oct.length())) + oct;
        byte[] bytes = padded.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, buf, offset, Math.min(bytes.length, digits));
        buf[offset + digits] = 0;
    }
}
