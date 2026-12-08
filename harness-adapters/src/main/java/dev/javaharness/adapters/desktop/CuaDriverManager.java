package dev.javaharness.adapters.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 管理 MIT 许可的 {@code cua-driver} 独立二进制：
 * 1. 按 CUSTOM_PATH → 托管目录（&lt;dataDir&gt;/drivers/cua-driver/&lt;version&gt;/）→ 系统 PATH →
 *    官方安装器默认路径（{@code %LOCALAPPDATA%\Programs\Cua\cua-driver\bin}、{@code ~/.cua-driver/packages/current}、
 *    {@code ~/.local/bin}）顺序解析可执行文件；
 * 2. 强制 HTTP/1.1 直连 GitHub Release CDN（{@code SHA256SUMS}），支持 HTTP Range 断点续传与最多 8 次自动重试、
 *    完整文件 SHA-256 校验、非阻塞后台下载、镜像覆盖（{@code HARNESS_CUA_DRIVER_DOWNLOAD_BASE_URL} /
 *    {@code CUA_DRIVER_RS_DOWNLOAD_BASE_URL}）与 {@code HTTPS_PROXY}/{@code HTTP_PROXY} 代理；
 * 3. 永不拉取或捆绑 AGPL-3.0 扩展（如 OmniParser）、skills 包或 Hyprland 插件；离线或下载失败时优雅降级不崩溃。
 */
public final class CuaDriverManager {
    private static final Logger log = LoggerFactory.getLogger(CuaDriverManager.class);
    public static final String DEFAULT_EXPECTED_VERSION = "0.73.3";
    public static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/trycua/cua/releases/download";
    /** 保留给显式指定 GitHub API 端点或旧配置的兼容常量。 */
    public static final String DEFAULT_RELEASE_API_BASE = "https://api.github.com/repos/trycua/cua";

    public static final String ENV_HARNESS_DOWNLOAD_BASE = "HARNESS_CUA_DRIVER_DOWNLOAD_BASE_URL";
    public static final String ENV_CUA_DOWNLOAD_BASE = "CUA_DRIVER_RS_DOWNLOAD_BASE_URL";

    static final int DEFAULT_MAX_DOWNLOAD_RETRIES = 8;
    static final Duration DEFAULT_ATTEMPT_TIMEOUT = Duration.ofSeconds(90);
    static final Duration DEFAULT_STALL_TIMEOUT = Duration.ofSeconds(30);
    static final long DEFAULT_RETRY_BACKOFF_MS = 1500L;

    private static final long MAX_ARCHIVE_BYTES = 200L * 1024 * 1024;
    private static final long MAX_BINARY_BYTES = 200L * 1024 * 1024;
    private static final Pattern VERSION_PATTERN = Pattern.compile("(\\d+\\.\\d+\\.\\d+(?:[-+][A-Za-z0-9._-]+)?)");
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$");
    private static final Pattern CONTENT_RANGE_UNSATISFIABLE = Pattern.compile("(?i)^bytes\\s+\\*/(\\d+)$");
    private static final ObjectMapper JSON = new ObjectMapper();

    public record DriverStatus(
            boolean installed,
            String version,
            String executablePath,
            String source,
            String expectedVersion,
            boolean downloadSupported,
            boolean downloading,
            int downloadProgress,
            String downloadError) {}

    public record ResolvedDriver(Path executable, String source) {}

    private record CachedVersion(String path, long lastModifiedMillis, long size, String version) {}

    private record PlatformSpec(String osKey, String archKey, String binaryName, boolean supported) {}

    private record DownloadPlan(String resolvedVersion, String assetName, String assetUrl, String expectedSha256) {}

    private final Path driversRoot;
    private final String expectedVersion;
    private final String downloadBaseUrl;
    private final String osName;
    private final String osArch;
    private final Map<String, String> env;
    private final HttpClient http;
    private final int maxDownloadRetries;
    private final Duration attemptTimeout;
    private final Duration stallTimeout;
    private final long retryBackoffMs;

    private final Object installLock = new Object();
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private volatile boolean downloading;
    private volatile int downloadProgress;
    private volatile String downloadError = "";
    private volatile CachedVersion cachedVersion;

    public CuaDriverManager(Path driversRoot, String expectedVersion, String downloadBaseUrl) {
        this(
                driversRoot,
                expectedVersion,
                downloadBaseUrl,
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", ""),
                System.getenv());
    }

    public CuaDriverManager(
            Path driversRoot, String expectedVersion, String downloadBaseUrl, String osName, String osArch) {
        this(driversRoot, expectedVersion, downloadBaseUrl, osName, osArch, System.getenv());
    }

    public CuaDriverManager(
            Path driversRoot,
            String expectedVersion,
            String downloadBaseUrl,
            String osName,
            String osArch,
            Map<String, String> env) {
        this(
                driversRoot,
                expectedVersion,
                downloadBaseUrl,
                osName,
                osArch,
                env,
                DEFAULT_MAX_DOWNLOAD_RETRIES,
                DEFAULT_ATTEMPT_TIMEOUT,
                DEFAULT_STALL_TIMEOUT,
                DEFAULT_RETRY_BACKOFF_MS);
    }

    CuaDriverManager(
            Path driversRoot,
            String expectedVersion,
            String downloadBaseUrl,
            String osName,
            String osArch,
            Map<String, String> env,
            int maxDownloadRetries,
            Duration attemptTimeout,
            Duration stallTimeout,
            long retryBackoffMs) {
        this.driversRoot = driversRoot.toAbsolutePath().normalize();
        this.expectedVersion = expectedVersion == null || expectedVersion.isBlank()
                ? DEFAULT_EXPECTED_VERSION
                : expectedVersion.strip();
        this.osName = osName == null ? "" : osName;
        this.osArch = osArch == null ? "" : osArch;
        this.env = env == null ? Map.of() : Map.copyOf(env);
        this.downloadBaseUrl = resolveDownloadBaseUrl(downloadBaseUrl, this.env);
        this.maxDownloadRetries = Math.max(0, maxDownloadRetries);
        this.attemptTimeout = attemptTimeout == null ? DEFAULT_ATTEMPT_TIMEOUT : attemptTimeout;
        this.stallTimeout = stallTimeout == null ? DEFAULT_STALL_TIMEOUT : stallTimeout;
        this.retryBackoffMs = Math.max(0L, retryBackoffMs);
        // Force HTTP/1.1 to avoid JDK HttpClient HTTP/2 GOAWAY/RST_STREAM "closed" errors on large CDN streams.
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .proxy(buildProxySelector(this.env))
                .build();
    }

    static String resolveDownloadBaseUrl(String configured, Map<String, String> env) {
        String raw = configured == null ? "" : configured.strip();
        if (raw.isEmpty() || raw.equals(DEFAULT_DOWNLOAD_BASE_URL)) {
            String mirror = envValue(env, ENV_HARNESS_DOWNLOAD_BASE);
            if (mirror == null) mirror = envValue(env, ENV_CUA_DOWNLOAD_BASE);
            raw = mirror != null ? mirror : DEFAULT_DOWNLOAD_BASE_URL;
        }
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    /** 按优先级解析当前生效的 cua-driver 可执行文件（CUSTOM_PATH → 托管目录 → 系统 PATH → 官方安装器默认位置）。 */
    public ResolvedDriver resolve(DesktopControlSettings settings) {
        PlatformSpec spec = platform();
        if (settings != null
                && DesktopControlSettings.DRIVER_CUSTOM_PATH.equals(settings.driverMode())
                && settings.customDriverPath() != null
                && !settings.customDriverPath().isBlank()) {
            Path custom = safePath(settings.customDriverPath());
            if (isUsableExecutable(custom, spec)) {
                return new ResolvedDriver(custom, "CUSTOM");
            }
            return new ResolvedDriver(null, "CUSTOM");
        }
        Path managed = findManagedExecutable(spec);
        if (managed != null) {
            return new ResolvedDriver(managed, "MANAGED");
        }
        Path onPath = findOnSystemPath(spec);
        if (onPath != null) {
            return new ResolvedDriver(onPath, "PATH");
        }
        Path official = findOfficialInstallExecutable(spec);
        if (official != null) {
            return new ResolvedDriver(official, "PATH");
        }
        return new ResolvedDriver(null, "NONE");
    }

    /** 查询驱动状态（带文件 mtime 缓存的版本探测，供高频状态轮询安全调用）。 */
    public DriverStatus status(DesktopControlSettings settings) {
        PlatformSpec spec = platform();
        ResolvedDriver resolved = resolve(settings);
        boolean installed = resolved.executable() != null;
        String pathStr = installed ? resolved.executable().toString() : "";
        String version = installed ? probeVersionCached(resolved.executable()) : "";
        return new DriverStatus(
                installed,
                version,
                pathStr,
                resolved.source(),
                expectedVersion,
                spec.supported(),
                downloading,
                downloadProgress,
                downloadError);
    }

    /** 请求取消进行中的下载。 */
    public void cancelDownload() {
        cancelRequested.set(true);
    }

    /**
     * 非阻塞触发后台驱动安装：若当前未在下载，先同步将 {@code downloading=true, downloadProgress=1}
     * 置位后立即返回状态，后台守护线程负责断点续传下载、SHA-256 校验与解压；前端通过轮询状态获取实时进度。
     */
    public DriverStatus startInstall(DesktopControlSettings settings) {
        return startInstall(settings, null);
    }

    public DriverStatus startInstall(DesktopControlSettings settings, Runnable onCompleted) {
        PlatformSpec spec = platform();
        if (!spec.supported()) {
            downloadError = "当前操作系统或 CPU 架构暂不支持一键下载，请使用自定义路径或从源码构建 cua-driver";
            return status(settings);
        }
        synchronized (installLock) {
            if (downloading) {
                return status(settings);
            }
            downloading = true;
            downloadProgress = 1;
            downloadError = "";
            cancelRequested.set(false);
        }
        DriverStatus initial = status(settings);
        Thread worker = new Thread(
                () -> {
                    try {
                        performInstall(spec);
                    } finally {
                        if (onCompleted != null) {
                            try {
                                onCompleted.run();
                            } catch (RuntimeException error) {
                                log.debug("Post-install callback failed", error);
                            }
                        }
                    }
                },
                "harness-cua-driver-install");
        worker.setDaemon(true);
        worker.start();
        return initial;
    }

    /**
     * 同步从官方 trycua/cua GitHub Release CDN（或镜像）下载并验证安装 cua-driver 二进制（供测试与同步调用）。
     * 离线、校验失败或取消时不会抛出未捕获异常，而是写入 {@code downloadError} 并返回最新状态。
     */
    public DriverStatus install(DesktopControlSettings settings) {
        PlatformSpec spec = platform();
        if (!spec.supported()) {
            downloadError = "当前操作系统或 CPU 架构暂不支持一键下载，请使用自定义路径或从源码构建 cua-driver";
            return status(settings);
        }
        synchronized (installLock) {
            if (downloading) {
                return status(settings);
            }
            downloading = true;
            downloadProgress = 1;
            downloadError = "";
            cancelRequested.set(false);
        }
        performInstall(spec);
        return status(settings);
    }

    private void performInstall(PlatformSpec spec) {
        Path tempArchive = null;
        var tempFiles = new ArrayList<Path>();
        try {
            DownloadPlan plan = resolveDownloadPlan(spec);
            validateDownloadUri(plan.assetUrl());
            if (plan.expectedSha256() == null || plan.expectedSha256().length() != 64) {
                throw new IOException("发布包缺少对应的 SHA-256 校验值，已拒绝安装未校验二进制");
            }

            downloadProgress = 10;
            Path versionDir = driversRoot.resolve("cua-driver").resolve(plan.resolvedVersion());
            Files.createDirectories(versionDir);
            tempArchive = Files.createTempFile(versionDir, "cua-driver-download-", ".tmp");
            String actualSha256 = downloadAndHash(URI.create(plan.assetUrl()), tempArchive);
            if (!MessageDigest.isEqual(
                    plan.expectedSha256().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                    actualSha256.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
                throw new IOException(
                        "驱动安装包 SHA-256 校验失败（期望 " + plan.expectedSha256() + "，实际 " + actualSha256 + "），已中止安装");
            }

            downloadProgress = 92;
            Map<String, Path> extracted =
                    extractDriverBinaries(tempArchive, plan.assetName(), spec, versionDir, tempFiles);
            Path primaryTmp = extracted.get(spec.binaryName().toLowerCase(Locale.ROOT));
            if (primaryTmp == null) {
                throw new IOException("安装包内未找到 " + spec.binaryName() + " 可执行文件");
            }
            for (var entry : extracted.entrySet()) {
                Path src = entry.getValue();
                if (!spec.osKey().equals("windows")) {
                    setExecutablePosix(src);
                }
                Path dst = versionDir.resolve(entry.getKey());
                atomicMove(src, dst);
                tempFiles.remove(src);
            }
            cachedVersion = null;
            downloadProgress = 100;
            downloadError = "";
            log.info("Installed cua-driver {} at {}", plan.resolvedVersion(), versionDir.resolve(spec.binaryName()));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            downloadError = "驱动安装已被中断";
        } catch (Exception error) {
            downloadError = formatUserError(error, -1L, -1L);
            log.warn("cua-driver install failed: {}", downloadError, error);
        } finally {
            deleteQuietly(tempArchive);
            for (Path leftover : tempFiles) deleteQuietly(leftover);
            downloading = false;
        }
    }

    private DownloadPlan resolveDownloadPlan(PlatformSpec spec) throws IOException, InterruptedException {
        if (isGitHubApiBase(downloadBaseUrl)) {
            return resolveViaGitHubApi(spec);
        }
        String tag = "cua-driver-rs-v" + expectedVersion;
        String sumsBody = fetchDirectChecksums(tag);
        if (sumsBody != null) {
            Map<String, String> entries = parseSha256Map(sumsBody);
            String selectedAsset = selectPlatformAssetName(List.copyOf(entries.keySet()), spec);
            if (selectedAsset == null) {
                throw new IOException("SHA256SUMS 中未找到适配 " + spec.osKey() + "/" + spec.archKey() + " 的 cua-driver 安装包");
            }
            String sha = entries.get(selectedAsset);
            String assetUrl = downloadBaseUrl + "/" + tag + "/" + selectedAsset;
            return new DownloadPlan(expectedVersion, selectedAsset, assetUrl, sha);
        }
        return resolveViaGitHubApi(spec);
    }

    private String fetchDirectChecksums(String tag) throws IOException, InterruptedException {
        int lastStatus = 0;
        for (String checksumFile : List.of("SHA256SUMS", "checksums.txt")) {
            URI uri = URI.create(downloadBaseUrl + "/" + tag + "/" + checksumFile);
            validateDownloadUri(uri.toString());
            HttpResponse<String> response = sendTextWithRetry(uri, Duration.ofSeconds(25));
            lastStatus = response.statusCode();
            if (lastStatus == 200 && response.body() != null && !response.body().isBlank()) {
                return response.body();
            }
            if (lastStatus != 404) {
                throw new IOException("无法下载 cua-driver 校验清单（HTTP " + lastStatus + "），请检查网络连接、设置 HTTPS_PROXY 或配置本地驱动路径");
            }
        }
        if (lastStatus == 404 && !downloadBaseUrl.contains("github.com/trycua/cua/releases/download")) {
            return null;
        }
        throw new IOException("未找到 cua-driver " + tag + " 的 SHA256SUMS 校验文件（HTTP 404），请确认版本号或镜像地址");
    }

    private HttpResponse<String> sendTextWithRetry(URI uri, Duration timeout) throws IOException, InterruptedException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return http.send(
                        HttpRequest.newBuilder(uri)
                                .timeout(timeout)
                                .header("User-Agent", "java-harness-desktop-control")
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException error) {
                lastError = error;
                if (attempt == 2 || cancelRequested.get()) throw error;
                Thread.sleep(Math.min(1000L, Math.max(50L, retryBackoffMs)));
            }
        }
        throw lastError;
    }

    private DownloadPlan resolveViaGitHubApi(PlatformSpec spec) throws IOException, InterruptedException {
        JsonNode release = fetchReleaseMetadata();
        String tag = release.path("tag_name").asText("");
        String resolvedVersion = extractVersionFromTag(tag, expectedVersion);
        JsonNode assets = release.path("assets");
        if (!assets.isArray() || assets.isEmpty()) {
            throw new IOException("Release 未包含可下载资产");
        }
        var assetByName = new LinkedHashMap<String, JsonNode>();
        for (JsonNode asset : assets) {
            String name = asset.path("name").asText("");
            if (!name.isBlank()) assetByName.put(name, asset);
        }
        String selectedName = selectPlatformAssetName(List.copyOf(assetByName.keySet()), spec);
        if (selectedName == null) {
            throw new IOException("未在 Release 中找到适配 " + spec.osKey() + "/" + spec.archKey() + " 的 cua-driver 安装包");
        }
        JsonNode binaryAsset = assetByName.get(selectedName);
        String assetUrl = binaryAsset.path("browser_download_url").asText("");
        String expectedSha256 = resolveExpectedSha256(assets, selectedName);
        return new DownloadPlan(resolvedVersion, selectedName, assetUrl, expectedSha256);
    }

    private JsonNode fetchReleaseMetadata() throws IOException, InterruptedException {
        URI tagUri = URI.create(downloadBaseUrl + "/releases/tags/cua-driver-rs-v" + expectedVersion);
        validateDownloadUri(tagUri.toString());
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(tagUri)
                        .timeout(Duration.ofSeconds(25))
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "java-harness-desktop-control")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 200) {
            return JSON.readTree(response.body());
        }
        if (response.statusCode() == 404) {
            URI listUri = URI.create(downloadBaseUrl + "/releases?per_page=30");
            HttpResponse<String> listResp = http.send(
                    HttpRequest.newBuilder(listUri)
                            .timeout(Duration.ofSeconds(25))
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", "java-harness-desktop-control")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (listResp.statusCode() == 200) {
                JsonNode array = JSON.readTree(listResp.body());
                if (array.isArray()) {
                    for (JsonNode item : array) {
                        String tag = item.path("tag_name").asText("");
                        if (tag.startsWith("cua-driver-rs-v")
                                && !item.path("draft").asBoolean(false)) {
                            return item;
                        }
                    }
                }
            }
        }
        throw new IOException("无法获取 cua-driver 发布信息（HTTP " + response.statusCode() + "），请确认网络畅通或配置本地路径");
    }

    /**
     * 从 SHA256SUMS 或 Release 资产名中选出最佳平台归档：
     * 1. 严格排除 omniparser / agpl / skills / hyprland 及脚本/签名文件；
     * 2. 同平台同架构优先选择轻量 {@code -binary} 包，再回退到标准包，macOS 最后回退 universal 包。
     */
    static String selectPlatformAssetName(List<String> assetNames, PlatformSpec spec) {
        String bestExactBinary = null;
        String bestExact = null;
        String bestUniversalBinary = null;
        String bestUniversal = null;
        for (String name : assetNames) {
            if (name == null || name.isBlank()) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("omniparser")
                    || lower.contains("agpl")
                    || lower.contains("skills")
                    || lower.contains("hyprland")
                    || lower.endsWith(".sigstore.json")
                    || lower.endsWith(".sha256")
                    || lower.endsWith(".txt")
                    || lower.endsWith(".sh")
                    || lower.endsWith(".ps1")) {
                continue;
            }
            if (!lower.contains("cua-driver")) continue;
            boolean archiveMatch = spec.osKey().equals("windows")
                    ? lower.endsWith(".zip")
                    : (lower.endsWith(".tar.gz") || lower.endsWith(".tgz"));
            if (!archiveMatch) continue;
            boolean osMatch =
                    lower.contains(spec.osKey()) || (spec.osKey().equals("darwin") && lower.contains("macos"));
            if (!osMatch) continue;
            boolean isBinaryVariant = lower.contains("-binary.");
            boolean exactArch = lower.contains(spec.archKey())
                    || (spec.archKey().equals("x86_64") && lower.contains("amd64"))
                    || (spec.archKey().equals("arm64") && lower.contains("aarch64"));
            if (exactArch) {
                if (isBinaryVariant && bestExactBinary == null) bestExactBinary = name;
                else if (!isBinaryVariant && bestExact == null) bestExact = name;
            } else if (spec.osKey().equals("darwin") && lower.contains("universal")) {
                if (isBinaryVariant && bestUniversalBinary == null) bestUniversalBinary = name;
                else if (!isBinaryVariant && bestUniversal == null) bestUniversal = name;
            }
        }
        if (bestExactBinary != null) return bestExactBinary;
        if (bestExact != null) return bestExact;
        if (bestUniversalBinary != null) return bestUniversalBinary;
        return bestUniversal;
    }

    private String resolveExpectedSha256(JsonNode assets, String targetAssetName)
            throws IOException, InterruptedException {
        JsonNode checksumAsset = null;
        for (JsonNode asset : assets) {
            String name = asset.path("name").asText("");
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("sha256sums")
                    || lower.equals("sha256sums.txt")
                    || lower.equals("checksums.txt")
                    || lower.equals(targetAssetName.toLowerCase(Locale.ROOT) + ".sha256")) {
                checksumAsset = asset;
                break;
            }
        }
        if (checksumAsset == null) return null;
        String url = checksumAsset.path("browser_download_url").asText("");
        validateDownloadUri(url);
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(25))
                        .header("User-Agent", "java-harness-desktop-control")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IOException("无法下载 SHA-256 校验文件（HTTP " + response.statusCode() + "）");
        }
        return parseSha256ForAsset(response.body(), targetAssetName);
    }

    static Map<String, String> parseSha256Map(String content) {
        var map = new LinkedHashMap<String, String>();
        if (content == null) return map;
        for (String line : content.split("\\r?\\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("```")) continue;
            String[] parts = trimmed.split("\\s+");
            if (parts.length >= 2 && parts[0].matches("[0-9a-fA-F]{64}")) {
                String filename = parts[1].replaceFirst("^\\*", "").replaceFirst("^\\./", "");
                if (!filename.isBlank()) {
                    map.put(filename, parts[0].toLowerCase(Locale.ROOT));
                }
            }
        }
        return map;
    }

    static String parseSha256ForAsset(String content, String assetName) {
        if (content == null || assetName == null) return null;
        String wanted = assetName.strip();
        for (String line : content.split("\\r?\\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("```")) continue;
            String[] parts = trimmed.split("\\s+");
            if (parts.length == 1 && parts[0].matches("[0-9a-fA-F]{64}")) {
                return parts[0].toLowerCase(Locale.ROOT);
            }
            if (parts.length >= 2 && parts[0].matches("[0-9a-fA-F]{64}")) {
                String filename = parts[1].replaceFirst("^\\*", "").replaceFirst("^\\./", "");
                if (filename.equals(wanted) || filename.endsWith("/" + wanted)) {
                    return parts[0].toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }

    private static final class NonRetryableDownloadException extends IOException {
        NonRetryableDownloadException(String message) {
            super(message);
        }
    }

    /**
     * 支持 HTTP Range 断点续传的归档下载：
     * 每次重试重新请求原始 tag URL（确保重定向签名新鲜），若已写入部分字节则发送 {@code Range: bytes=<offset>-}；
     * 断流/截断/读停滞时保留已完成字节并自动续传（最多 8 次重试），完成后对完整文件计算 SHA-256。
     */
    private String downloadAndHash(URI uri, Path destination) throws IOException, InterruptedException {
        long downloaded = 0L;
        long expectedTotal = -1L;

        for (int attempt = 0; attempt <= maxDownloadRetries; attempt++) {
            if (cancelRequested.get() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Download cancelled");
            }
            try {
                var reqBuilder = HttpRequest.newBuilder(uri)
                        .timeout(attemptTimeout)
                        .header("User-Agent", "java-harness-desktop-control")
                        .GET();
                if (downloaded > 0L) {
                    reqBuilder.header("Range", "bytes=" + downloaded + "-");
                }
                HttpResponse<InputStream> response =
                        http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();

                if (status == 416) {
                    closeQuietly(response.body());
                    long rangeTotal = parseUnsatisfiableTotal(
                            response.headers().firstValue("Content-Range").orElse(""));
                    if (rangeTotal > 0L) expectedTotal = rangeTotal;
                    if (expectedTotal > 0L && downloaded == expectedTotal) {
                        break;
                    }
                    truncateFile(destination);
                    downloaded = 0L;
                    throw new IOException("断点范围失效，将从头重新下载");
                }

                if (status == 408 || status == 429 || (status >= 500 && status <= 599)) {
                    closeQuietly(response.body());
                    throw new IOException("下载服务器暂不可用（HTTP " + status + "）");
                }

                if (status != 200 && status != 206) {
                    closeQuietly(response.body());
                    throw new NonRetryableDownloadException("下载 cua-driver 失败（HTTP " + status + "）");
                }

                boolean append;
                long expectedAttemptBytes =
                        response.headers().firstValueAsLong("Content-Length").orElse(-1L);
                if (status == 206) {
                    String contentRange =
                            response.headers().firstValue("Content-Range").orElse("");
                    Matcher m = CONTENT_RANGE_PATTERN.matcher(contentRange.strip());
                    if (!m.matches()) {
                        closeQuietly(response.body());
                        truncateFile(destination);
                        downloaded = 0L;
                        throw new IOException("服务器返回的 Content-Range 格式无效，将重新下载");
                    }
                    long rangeStart = Long.parseLong(m.group(1));
                    long rangeEnd = Long.parseLong(m.group(2));
                    String totalGroup = m.group(3);
                    if (rangeStart != downloaded) {
                        closeQuietly(response.body());
                        truncateFile(destination);
                        downloaded = 0L;
                        throw new IOException("服务器返回的断点偏移不匹配，将重新下载");
                    }
                    if (!"*".equals(totalGroup)) {
                        long parsedTotal = Long.parseLong(totalGroup);
                        if (parsedTotal > MAX_ARCHIVE_BYTES) {
                            closeQuietly(response.body());
                            throw new NonRetryableDownloadException("驱动安装包大小超过安全上限（200 MB）");
                        }
                        expectedTotal = parsedTotal;
                    } else if (expectedTotal < 0L && expectedAttemptBytes > 0L) {
                        expectedTotal = downloaded + expectedAttemptBytes;
                    }
                    if (expectedAttemptBytes < 0L && rangeEnd >= rangeStart) {
                        expectedAttemptBytes = (rangeEnd - rangeStart) + 1L;
                    }
                    append = true;
                } else {
                    // 200 OK: full representation from offset 0 (initial request or mirror ignoring Range).
                    if (expectedAttemptBytes > MAX_ARCHIVE_BYTES) {
                        closeQuietly(response.body());
                        throw new NonRetryableDownloadException("驱动安装包大小超过安全上限（200 MB）");
                    }
                    downloaded = 0L;
                    if (expectedAttemptBytes > 0L) expectedTotal = expectedAttemptBytes;
                    append = false;
                }

                long receivedInAttempt =
                        streamWithStallGuard(response.body(), destination, append, downloaded, expectedTotal);
                downloaded = Files.exists(destination) ? Files.size(destination) : downloaded + receivedInAttempt;

                if (expectedTotal > 0L && downloaded < expectedTotal) {
                    throw new IOException("premature EOF: received " + downloaded + " / " + expectedTotal);
                }
                if (expectedAttemptBytes > 0L && receivedInAttempt < expectedAttemptBytes) {
                    throw new IOException(
                            "premature EOF in attempt: " + receivedInAttempt + " / " + expectedAttemptBytes);
                }
                // Full archive downloaded!
                break;
            } catch (NonRetryableDownloadException error) {
                throw error;
            } catch (IOException error) {
                if (cancelRequested.get() || Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Download cancelled");
                }
                downloaded = safeFileSize(destination);
                if (expectedTotal > 0L && downloaded == expectedTotal) {
                    break;
                }
                if (expectedTotal > 0L && downloaded > expectedTotal) {
                    truncateFile(destination);
                    downloaded = 0L;
                }
                if (attempt >= maxDownloadRetries) {
                    throw new IOException(formatUserError(error, downloaded, expectedTotal), error);
                }
                long delayMs = Math.min(3000L, retryBackoffMs + (attempt * 500L));
                log.info(
                        "cua-driver download interrupted at {}/{} bytes (attempt {}/{}), resuming in {} ms: {}",
                        downloaded,
                        expectedTotal,
                        attempt + 1,
                        maxDownloadRetries + 1,
                        delayMs,
                        error.getMessage());
                if (delayMs > 0L) {
                    Thread.sleep(delayMs);
                }
            }
        }

        downloadProgress = 90;
        return sha256File(destination);
    }

    private long streamWithStallGuard(
            InputStream rawBody, Path destination, boolean append, long initialOffset, long expectedTotal)
            throws IOException, InterruptedException {
        StandardOpenOption[] options = append
                ? new StandardOpenOption[] {
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND
                }
                : new StandardOpenOption[] {
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING
                };
        var lastReadNanos = new AtomicLong(System.nanoTime());
        var done = new AtomicBoolean(false);
        var stalled = new AtomicBoolean(false);
        long stallNanos = stallTimeout.toNanos();
        long pollMs = stallNanos > 0L ? Math.max(50L, Math.min(500L, stallTimeout.toMillis() / 2L)) : 500L;
        Thread watchdog = Thread.ofVirtual().start(() -> {
            try {
                while (!done.get()) {
                    Thread.sleep(pollMs);
                    if (done.get()) return;
                    if (cancelRequested.get()
                            || (stallNanos > 0 && System.nanoTime() - lastReadNanos.get() > stallNanos)) {
                        if (!cancelRequested.get()) stalled.set(true);
                        closeQuietly(rawBody);
                        return;
                    }
                }
            } catch (InterruptedException ignored) {
                // Stream completed normally.
            }
        });

        long writtenInAttempt = 0L;
        try (InputStream in = new BufferedInputStream(rawBody);
                OutputStream out = Files.newOutputStream(destination, options)) {
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                lastReadNanos.set(System.nanoTime());
                if (cancelRequested.get() || Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Download cancelled");
                }
                writtenInAttempt += read;
                long totalNow = initialOffset + writtenInAttempt;
                if (totalNow > MAX_ARCHIVE_BYTES) {
                    throw new NonRetryableDownloadException("驱动安装包大小超过安全上限（200 MB）");
                }
                out.write(buffer, 0, read);
                if (expectedTotal > 0L) {
                    int pct = 10 + (int) Math.min(80L, (totalNow * 80L) / expectedTotal);
                    downloadProgress = pct;
                }
            }
            out.flush();
            return writtenInAttempt;
        } catch (IOException error) {
            if (stalled.get()) {
                throw new IOException(
                        "download stalled (no data received for " + stallTimeout.toSeconds() + "s)", error);
            }
            throw error;
        } finally {
            done.set(true);
            watchdog.interrupt();
        }
    }

    private static String sha256File(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String formatUserError(Throwable error, long downloaded, long expectedTotal) {
        String raw = error == null || error.getMessage() == null
                ? ""
                : error.getMessage().strip();
        if (raw.isEmpty()
                && error != null
                && error.getCause() != null
                && error.getCause().getMessage() != null) {
            raw = error.getCause().getMessage().strip();
        }
        // Keep domain messages that are already localized Chinese.
        if (!raw.isEmpty() && raw.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF)) {
            return raw;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        String progress = formatProgressSuffix(downloaded, expectedTotal);
        if (hasCause(error, HttpTimeoutException.class)
                || hasCause(error, SocketTimeoutException.class)
                || lower.contains("timed out")
                || lower.contains("timeout")
                || lower.contains("stalled")) {
            return "下载连接超时" + progress + "，请检查网络、配置 HTTPS_PROXY 或镜像地址后重试";
        }
        if (lower.contains("closed")
                || lower.contains("eof")
                || lower.contains("reset")
                || lower.contains("broken pipe")
                || lower.contains("aborted")
                || lower.contains("goaway")) {
            return "下载连接中途断开" + progress + "（自动续传重试仍失败），请检查网络、配置 HTTPS_PROXY 或点击重试";
        }
        if (hasCause(error, ConnectException.class)
                || hasCause(error, UnknownHostException.class)
                || lower.contains("refused")
                || lower.contains("unresolved")
                || lower.contains("unknownhost")) {
            return "无法连接到驱动下载服务器，请检查网络连接、代理（HTTPS_PROXY）或镜像配置";
        }
        if (raw.isEmpty()) {
            return "驱动下载或安装失败" + progress + "，请检查网络连接或改用自定义路径";
        }
        return "驱动下载或安装失败" + progress + "：" + raw;
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (type.isInstance(cursor)) return true;
            cursor = cursor.getCause();
        }
        return false;
    }

    private static String formatProgressSuffix(long downloaded, long expectedTotal) {
        if (downloaded <= 0L) return "";
        double dlMb = downloaded / (1024.0 * 1024.0);
        if (expectedTotal > 0L) {
            double totalMb = expectedTotal / (1024.0 * 1024.0);
            return String.format(Locale.ROOT, "（已下载 %.1f / %.1f MB）", dlMb, totalMb);
        }
        return String.format(Locale.ROOT, "（已下载 %.1f MB）", dlMb);
    }

    private static long parseUnsatisfiableTotal(String contentRange) {
        Matcher m = CONTENT_RANGE_UNSATISFIABLE.matcher(contentRange == null ? "" : contentRange.strip());
        return m.matches() ? Long.parseLong(m.group(1)) : -1L;
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.exists(path) ? Files.size(path) : 0L;
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static void truncateFile(Path path) {
        try {
            if (Files.exists(path)) {
                Files.write(path, new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
            }
        } catch (IOException ignored) {
            // Best effort reset.
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
            // Ignore close failure.
        }
    }

    private static Set<String> wantedBinaries(PlatformSpec spec) {
        if (spec.osKey().equals("windows")) {
            return Set.of("cua-driver.exe", "cua-driver-uia.exe", "cua-cursor-theme.exe");
        }
        return Set.of("cua-driver", "cua-driver-uia", "cua-cursor-theme");
    }

    private Map<String, Path> extractDriverBinaries(
            Path archive, String assetName, PlatformSpec spec, Path versionDir, List<Path> tempFiles)
            throws IOException {
        Set<String> wanted = wantedBinaries(spec);
        String lower = assetName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".zip")) {
            return extractFromZip(archive, wanted, versionDir, tempFiles);
        } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            return extractFromTarGz(archive, wanted, versionDir, tempFiles);
        } else {
            throw new IOException("不支持的压缩格式：" + assetName);
        }
    }

    private static Map<String, Path> extractFromZip(
            Path archive, Set<String> wantedNames, Path versionDir, List<Path> tempFiles) throws IOException {
        var extracted = new LinkedHashMap<String, Path>();
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String base = safeEntryBasename(entry.getName());
                if (base == null) continue;
                String key = base.toLowerCase(Locale.ROOT);
                if (wantedNames.contains(key) && !extracted.containsKey(key)) {
                    Path tmp = Files.createTempFile(versionDir, "cua-bin-", ".tmp");
                    tempFiles.add(tmp);
                    copyBounded(zip, tmp, MAX_BINARY_BYTES);
                    extracted.put(key, tmp);
                }
            }
        }
        return extracted;
    }

    /** 最小 POSIX ustar tar.gz 提取器，零额外第三方依赖。 */
    private static Map<String, Path> extractFromTarGz(
            Path archive, Set<String> wantedNames, Path versionDir, List<Path> tempFiles) throws IOException {
        var extracted = new LinkedHashMap<String, Path>();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            byte[] header = new byte[512];
            while (true) {
                int read = readFully(in, header);
                if (read < 512 || isAllZero(header)) break;
                String name = parseTarString(header, 0, 100);
                String prefix = parseTarString(header, 345, 155);
                String fullName = prefix.isEmpty() ? name : prefix + "/" + name;
                long size = parseTarOctal(header, 124, 12);
                byte typeFlag = header[156];
                if (size < 0 || size > MAX_BINARY_BYTES) {
                    throw new IOException("tar 条目大小异常");
                }
                boolean regularFile = typeFlag == 0 || typeFlag == '0';
                String base = safeEntryBasename(fullName);
                String key = base == null ? "" : base.toLowerCase(Locale.ROOT);
                if (regularFile && wantedNames.contains(key) && !extracted.containsKey(key)) {
                    Path tmp = Files.createTempFile(versionDir, "cua-bin-", ".tmp");
                    tempFiles.add(tmp);
                    copyExact(in, tmp, size);
                    extracted.put(key, tmp);
                    long remPad = (512L - (size % 512L)) % 512L;
                    if (remPad > 0) skipExact(in, remPad);
                } else {
                    long padded = ((size + 511L) / 512L) * 512L;
                    skipExact(in, padded);
                }
            }
        }
        return extracted;
    }

    private static String safeEntryBasename(String entryName) {
        if (entryName == null || entryName.isBlank()) return null;
        String normalized = entryName.replace('\\', '/');
        if (normalized.contains("..") || normalized.startsWith("/")) return null;
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static void copyBounded(InputStream in, Path destination, long maxBytes) throws IOException {
        try (OutputStream out = Files.newOutputStream(destination)) {
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) throw new IOException("解压文件超过安全大小上限");
                out.write(buf, 0, n);
            }
        }
    }

    private static void copyExact(InputStream in, Path destination, long size) throws IOException {
        try (OutputStream out = Files.newOutputStream(destination)) {
            byte[] buf = new byte[16384];
            long remaining = size;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n == -1) throw new IOException("tar 归档提前结束");
                out.write(buf, 0, n);
                remaining -= n;
            }
        }
    }

    private static void skipExact(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        byte[] buf = new byte[4096];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n == -1) break;
            remaining -= n;
        }
    }

    private static int readFully(InputStream in, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int n = in.read(target, offset, target.length - offset);
            if (n == -1) return offset;
            offset += n;
        }
        return offset;
    }

    private static boolean isAllZero(byte[] block) {
        for (byte b : block) {
            if (b != 0) return false;
        }
        return true;
    }

    private static String parseTarString(byte[] header, int offset, int length) {
        int end = offset;
        int limit = offset + length;
        while (end < limit && header[end] != 0) end++;
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).strip();
    }

    private static long parseTarOctal(byte[] header, int offset, int length) {
        String raw = parseTarString(header, offset, length);
        if (raw.isEmpty()) return 0;
        return Long.parseLong(raw, 8);
    }

    private static void setExecutablePosix(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            file.toFile().setExecutable(true, false);
        }
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void validateDownloadUri(String rawUrl) throws IOException {
        if (rawUrl == null || rawUrl.isBlank()) throw new IOException("下载地址为空");
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException error) {
            throw new IOException("下载地址格式无效");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean localhost = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("::1");
        if (!"https".equals(scheme) && !(localhost && "http".equals(scheme))) {
            throw new IOException("仅允许通过 HTTPS 下载驱动包");
        }
    }

    private static boolean isGitHubApiBase(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null && host.equalsIgnoreCase("api.github.com");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private Path findManagedExecutable(PlatformSpec spec) {
        Path preferred =
                driversRoot.resolve("cua-driver").resolve(expectedVersion).resolve(spec.binaryName());
        if (isUsableExecutable(preferred, spec)) return preferred;
        Path base = driversRoot.resolve("cua-driver");
        if (!Files.isDirectory(base)) return null;
        try (var stream = Files.list(base)) {
            List<Path> dirs = stream.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString())
                            .reversed())
                    .toList();
            for (Path dir : dirs) {
                Path candidate = dir.resolve(spec.binaryName());
                if (isUsableExecutable(candidate, spec)) return candidate;
            }
        } catch (IOException ignored) {
            // Fall through to PATH lookup.
        }
        return null;
    }

    private Path findOnSystemPath(PlatformSpec spec) {
        String pathEnv = envValue(env, "PATH");
        if (pathEnv == null) pathEnv = env.get("Path");
        if (pathEnv == null || pathEnv.isBlank()) return null;
        for (String segment : pathEnv.split(Pattern.quote(File.pathSeparator))) {
            if (segment == null || segment.isBlank()) continue;
            Path dir = safePath(segment);
            if (dir == null) continue;
            Path candidate = dir.resolve(spec.binaryName());
            if (isUsableExecutable(candidate, spec)) return candidate;
        }
        return null;
    }

    /** 探测官方安装脚本（install.ps1 / install.sh）的默认安装目录，方便用户直接复用本机已装驱动。 */
    private Path findOfficialInstallExecutable(PlatformSpec spec) {
        var candidates = new ArrayList<Path>();
        if (spec.osKey().equals("windows")) {
            String localAppData = envValue(env, "LOCALAPPDATA");
            if (localAppData != null) {
                Path p = safePath(localAppData);
                if (p != null) {
                    candidates.add(p.resolve("Programs")
                            .resolve("Cua")
                            .resolve("cua-driver")
                            .resolve("bin")
                            .resolve(spec.binaryName()));
                }
            }
            String userProfile = envValue(env, "USERPROFILE");
            if (userProfile == null) userProfile = System.getProperty("user.home", "");
            if (userProfile != null && !userProfile.isBlank()) {
                Path home = safePath(userProfile);
                if (home != null) {
                    candidates.add(home.resolve(".cua-driver")
                            .resolve("packages")
                            .resolve("current")
                            .resolve(spec.binaryName()));
                }
            }
        } else {
            String homeStr = envValue(env, "HOME");
            if (homeStr == null) homeStr = System.getProperty("user.home", "");
            if (homeStr != null && !homeStr.isBlank()) {
                Path home = safePath(homeStr);
                if (home != null) {
                    candidates.add(home.resolve(".local").resolve("bin").resolve(spec.binaryName()));
                    candidates.add(home.resolve(".cua-driver")
                            .resolve("packages")
                            .resolve("current")
                            .resolve(spec.binaryName()));
                }
            }
        }
        for (Path candidate : candidates) {
            if (isUsableExecutable(candidate, spec)) return candidate;
        }
        return null;
    }

    private String probeVersionCached(Path executable) {
        try {
            long mtime = Files.getLastModifiedTime(executable).toMillis();
            long size = Files.size(executable);
            String key = executable.toString();
            CachedVersion cached = this.cachedVersion;
            if (cached != null
                    && cached.path().equals(key)
                    && cached.lastModifiedMillis() == mtime
                    && cached.size() == size) {
                return cached.version();
            }
            String detected = probeVersion(executable);
            this.cachedVersion = new CachedVersion(key, mtime, size, detected);
            return detected;
        } catch (IOException error) {
            return "";
        }
    }

    private static String probeVersion(Path executable) {
        Process process = null;
        try {
            process = new ProcessBuilder(executable.toString(), "--version")
                    .redirectErrorStream(true)
                    .start();
            var output = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1 && output.size() < 4096) {
                    output.write(buf, 0, n);
                }
            }
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            String text = output.toString(StandardCharsets.UTF_8).strip();
            Matcher matcher = VERSION_PATTERN.matcher(text);
            return matcher.find() ? matcher.group(1) : (text.length() <= 40 ? text : "");
        } catch (Exception error) {
            if (process != null && process.isAlive()) process.destroyForcibly();
            return "";
        }
    }

    private PlatformSpec platform() {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        String osKey;
        String binary;
        if (os.contains("win")) {
            osKey = "windows";
            binary = "cua-driver.exe";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osKey = "darwin";
            binary = "cua-driver";
        } else if (os.contains("nux") || os.contains("linux")) {
            osKey = "linux";
            binary = "cua-driver";
        } else {
            return new PlatformSpec("unknown", arch, "cua-driver", false);
        }
        String archKey;
        if (arch.equals("amd64") || arch.equals("x86_64") || arch.equals("x64")) {
            archKey = "x86_64";
        } else if (arch.equals("aarch64") || arch.equals("arm64")) {
            archKey = "arm64";
        } else {
            return new PlatformSpec(osKey, arch, binary, false);
        }
        return new PlatformSpec(osKey, archKey, binary, true);
    }

    static ProxySelector buildProxySelector(Map<String, String> environment) {
        Proxy https = parseProxy(envValue(environment, "HTTPS_PROXY"));
        Proxy http = parseProxy(envValue(environment, "HTTP_PROXY"));
        ProxySelector fallback = ProxySelector.getDefault();
        if (https == null && http == null) {
            return fallback == null ? ProxySelector.of(null) : fallback;
        }
        String noProxy = envValue(environment, "NO_PROXY");
        List<String> bypass = noProxy == null
                ? List.of()
                : Arrays.stream(noProxy.split(","))
                        .map(entry -> entry.strip().toLowerCase(Locale.ROOT))
                        .filter(entry -> !entry.isEmpty())
                        .toList();
        Proxy resolvedHttps = https == null ? http : https;
        Proxy resolvedHttp = http == null ? https : http;
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                String host = uri.getHost() == null
                        ? ""
                        : uri.getHost().toLowerCase(Locale.ROOT).replaceAll("^\\[|]$", "");
                if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")) {
                    return List.of(Proxy.NO_PROXY);
                }
                for (String entry : bypass) {
                    String domain = entry.replaceFirst("^\\*?\\.", "");
                    if (entry.equals("*") || host.equals(domain) || host.endsWith("." + domain)) {
                        return List.of(Proxy.NO_PROXY);
                    }
                }
                return List.of("https".equalsIgnoreCase(uri.getScheme()) ? resolvedHttps : resolvedHttp);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException error) {
                if (fallback != null) fallback.connectFailed(uri, address, error);
            }
        };
    }

    private static Proxy parseProxy(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            URI uri = URI.create(value.contains("://") ? value : "http://" + value);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                return null;
            }
            int port = uri.getPort() < 0 ? 80 : uri.getPort();
            return new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(uri.getHost(), port));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String envValue(Map<String, String> environment, String name) {
        if (environment == null || environment.isEmpty()) return null;
        String value = environment.get(name);
        if (value == null || value.isBlank()) value = environment.get(name.toLowerCase(Locale.ROOT));
        if (value == null || value.isBlank()) {
            for (var entry : environment.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                    value = entry.getValue();
                    break;
                }
            }
        }
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static boolean isUsableExecutable(Path path, PlatformSpec spec) {
        if (path == null || !Files.isRegularFile(path)) return false;
        if (spec.osKey().equals("windows")) return true;
        return Files.isExecutable(path);
    }

    private static Path safePath(String raw) {
        try {
            return Path.of(raw.strip()).toAbsolutePath().normalize();
        } catch (Exception error) {
            return null;
        }
    }

    private static String extractVersionFromTag(String tag, String fallback) {
        if (tag == null || tag.isBlank()) return fallback;
        Matcher matcher = VERSION_PATTERN.matcher(tag);
        return matcher.find() ? matcher.group(1) : fallback;
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort temp cleanup.
        }
    }
}
