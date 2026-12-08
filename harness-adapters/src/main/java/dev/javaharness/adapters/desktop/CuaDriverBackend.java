package dev.javaharness.adapters.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.media.ImageNormalizer;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.desktop.ComputerUseBackend;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * 基于独立 MIT Rust 二进制 {@code cua-driver mcp} 的 {@link ComputerUseBackend} 实现：
 * - 长驻 stdio MCP 进程：初始化时仅发现一次工具列表与 Schema，绝不每次调用重复 {@code listTools}；
 * - 硬性 15 秒单次调用超时：遇到 Windows UIA 卡死或超时自动终止并销毁旧进程，下次调用自动拉起新进程；
 * - 适配上游工具命名与参数细节微调，并通过 {@link ImageNormalizer} 缩放截图，准确回报逻辑/图像双尺寸；
 * - 提供 Windows / macOS / Linux（X11 vs Wayland + AT-SPI2）跨平台健康自检与错误文案翻译；
 * - {@link #interruptActive()} 与 {@link #close()} 立即清理托管进程树，不残留僵尸进程。
 */
public final class CuaDriverBackend implements ComputerUseBackend {
    private static final Logger log = LoggerFactory.getLogger(CuaDriverBackend.class);
    public static final Duration DEFAULT_CALL_TIMEOUT = Duration.ofSeconds(15);
    private static final ObjectMapper JSON = new ObjectMapper();

    private record ManagedSession(
            List<String> command,
            CuaDriverTransport transport,
            McpAsyncClient client,
            Map<String, McpSchema.Tool> tools,
            Map<String, JsonNode> schemas)
            implements AutoCloseable {
        boolean alive() {
            return transport.isAlive();
        }

        @Override
        public void close() {
            try {
                client.close();
            } catch (Exception ignored) {
                // Best effort SDK close.
            } finally {
                transport.close();
            }
        }
    }

    private record WindowMeta(
            Integer pid, String windowId, String appName, String processName, String title, WindowInfo info) {}

    private record AppEntry(
            Integer pid,
            String name,
            String bundleId,
            String kind,
            String launchPath,
            boolean running,
            boolean active) {}

    private final Supplier<List<String>> commandSupplier;
    private final Supplier<String> versionSupplier;
    private final Duration callTimeout;
    private final String osName;
    private final Map<String, String> env;
    private final Object callLock = new Object();
    private final Object lifecycleLock = new Object();
    private final AtomicReference<CompletableFuture<?>> inFlight = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, WindowMeta> windowMetaById = new ConcurrentHashMap<>();

    private volatile ManagedSession session;

    public CuaDriverBackend(CuaDriverManager driverManager, Supplier<DesktopControlSettings> settingsSupplier) {
        this(
                () -> {
                    var resolved = driverManager.resolve(settingsSupplier.get());
                    if (resolved.executable() == null) return List.of();
                    return List.of(resolved.executable().toString(), "mcp");
                },
                () -> driverManager.status(settingsSupplier.get()).version(),
                DEFAULT_CALL_TIMEOUT,
                System.getProperty("os.name", ""),
                System.getenv());
    }

    /** 支持在测试中注入自定义 stdio MCP 启动命令、超时时间与平台环境变量。 */
    public CuaDriverBackend(
            Supplier<List<String>> commandSupplier,
            Supplier<String> versionSupplier,
            Duration callTimeout,
            String osName,
            Map<String, String> env) {
        this.commandSupplier = commandSupplier;
        this.versionSupplier = versionSupplier == null ? () -> "" : versionSupplier;
        this.callTimeout = callTimeout == null || callTimeout.isZero() || callTimeout.isNegative()
                ? DEFAULT_CALL_TIMEOUT
                : callTimeout;
        this.osName = osName == null ? "" : osName;
        this.env = env == null ? Map.of() : Map.copyOf(env);
    }

    @Override
    public Health checkHealth(ModelProvider.Cancellation cancellation) throws Exception {
        cancellation.check();
        String os = detectOs(osName);
        String sessionType = detectSessionType(os, env);
        List<String> command = resolveCommand();
        List<String> hints = new ArrayList<>(platformHints(os, sessionType, env));
        if (command.isEmpty()) {
            return new Health(
                    false, os, sessionType, "", false, false, "未检测到可用的 cua-driver 驱动，请点击「一键安装驱动」或在设置中指定本地路径。", hints);
        }
        Path binPath = safePath(command.getFirst());
        if (binPath != null && !Files.exists(binPath)) {
            return new Health(false, os, sessionType, "", false, false, "驱动路径不存在：" + command.getFirst(), hints);
        }
        String version = "";
        try {
            version = versionSupplier.get();
        } catch (Exception ignored) {
            // Optional version probe.
        }
        try {
            ManagedSession active = ensureSession(cancellation);
            String healthTool = pickTool(
                    active.tools(), "check_permissions", "get_permissions", "health_check", "check_health", "status");
            if (healthTool != null) {
                McpSchema.CallToolResult result = invokeTool(active, healthTool, Map.of(), cancellation);
                Health parsed = parseExplicitHealth(result, os, sessionType, version, hints);
                if (parsed != null) return parsed;
            }
            // Live functional probe via list_windows verifies driver startup + accessibility connectivity.
            String listTool = pickTool(active.tools(), "list_windows", "windows_list", "get_windows");
            if (listTool != null) {
                McpSchema.CallToolResult result = invokeTool(active, listTool, Map.of(), cancellation);
                String text = extractText(result);
                if (Boolean.TRUE.equals(result.isError())) {
                    return interpretHealthFailure(text, os, sessionType, version, hints);
                }
            }
            boolean accessibilityOk = true;
            boolean screenCaptureOk = true;
            if (os.equals("linux")
                    && sessionType.equals("unknown")
                    && env.getOrDefault("DISPLAY", "").isBlank()) {
                screenCaptureOk = false;
                hints.add("未检测到 DISPLAY / WAYLAND_DISPLAY 环境变量，当前可能处于无图形界面会话。");
            }
            String okMsg = os.equals("linux") && sessionType.equals("wayland")
                    ? "驱动已就绪（Wayland 会话：部分全局输入/截图可能需要系统桌面门户授权，建议优先测试目标窗口）。"
                    : "驱动已连接并通过本机自检。";
            return new Health(true, os, sessionType, version, accessibilityOk, screenCaptureOk, okMsg, hints);
        } catch (InterruptedException error) {
            throw error;
        } catch (Exception error) {
            String raw = error.getMessage() == null ? error.toString() : error.getMessage();
            return interpretHealthFailure(raw, os, sessionType, version, hints);
        }
    }

    @Override
    public List<WindowInfo> listWindows(ModelProvider.Cancellation cancellation) throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            return listWindowsInternal(active, cancellation);
        }
    }

    private List<WindowInfo> listWindowsInternal(ManagedSession active, ModelProvider.Cancellation cancellation)
            throws Exception {
        String tool = requireTool(active.tools(), "list_windows", "windows_list", "get_windows");
        McpSchema.CallToolResult result = invokeTool(active, tool, Map.of(), cancellation);
        checkToolError(result, active.transport());
        JsonNode root = extractJsonPayload(result);
        List<WindowMeta> metas = parseWindowMetas(root);
        windowMetaById.clear();
        var windows = new ArrayList<WindowInfo>(metas.size());
        for (WindowMeta meta : metas) {
            if (!meta.windowId().isEmpty()) {
                windowMetaById.put(meta.windowId(), meta);
            }
            windows.add(meta.info());
        }
        return List.copyOf(windows);
    }

    private List<AppEntry> listAppsInternal(ManagedSession active, ModelProvider.Cancellation cancellation)
            throws Exception {
        String tool = pickTool(active.tools(), "list_apps", "apps_list", "get_apps");
        if (tool == null) return List.of();
        try {
            McpSchema.CallToolResult result = invokeTool(active, tool, Map.of(), cancellation);
            if (result == null || Boolean.TRUE.equals(result.isError())) {
                return List.of();
            }
            JsonNode root = extractJsonPayload(result);
            return parseApps(root);
        } catch (InterruptedException error) {
            throw error;
        } catch (Exception error) {
            log.debug("Optional list_apps probe failed: {}", error.getMessage());
            return List.of();
        }
    }

    @Override
    public Observation observe(
            String windowId,
            boolean includeTree,
            boolean includeScreenshot,
            int maxImageEdge,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            String tool;
            if (windowId != null && !windowId.isBlank()) {
                tool = pickTool(
                        active.tools(),
                        "get_window_state",
                        "observe_window",
                        "inspect_window",
                        "window_state",
                        "capture_window",
                        "get_desktop_state",
                        "capture_screenshot",
                        "screenshot");
            } else {
                tool = pickTool(
                        active.tools(),
                        "get_desktop_state",
                        "desktop_state",
                        "get_window_state",
                        "capture_screenshot",
                        "screenshot",
                        "take_screenshot");
            }
            if (tool == null) {
                throw new HarnessException("UNAVAILABLE", "cua-driver 未暴露可用的窗口/桌面观测工具");
            }
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            WindowMeta resolvedMeta = null;
            if (windowId != null && !windowId.isBlank()) {
                resolvedMeta = resolveWindowMeta(active, windowId, cancellation);
                putWindowTarget(args, schema, windowId, resolvedMeta == null ? null : resolvedMeta.pid());
            }
            int clampedEdge = Math.max(
                    ImageNormalizer.MIN_MAX_EDGE,
                    Math.min(
                            ImageNormalizer.MAX_MAX_EDGE,
                            maxImageEdge <= 0 ? ImageNormalizer.DEFAULT_MAX_EDGE : maxImageEdge));
            putIfSchemaSupports(
                    args, schema, includeScreenshot, "include_screenshot", "includeScreenshot", "screenshot");
            putIfSchemaSupports(
                    args,
                    schema,
                    includeTree,
                    "include_accessibility_tree",
                    "include_tree",
                    "includeTree",
                    "accessibility_tree");
            if (includeScreenshot && hasProp(schema, "max_image_dimension")) {
                args.put("max_image_dimension", clampedEdge);
            }
            if (hasProp(schema, "max_elements")) args.put("max_elements", 200);
            if (hasProp(schema, "max_depth")) args.put("max_depth", 12);

            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());

            JsonNode payload = extractJsonPayload(result);
            String rawText = extractText(result);
            String snapshotId = firstText(payload, "snapshot_id", "snapshotId", "id");
            if (snapshotId.isEmpty()) snapshotId = UUID.randomUUID().toString();

            String targetWinId = firstIdText(payload, "window_id", "windowId", "target_window_id");
            if (targetWinId.isEmpty() && windowId != null) targetWinId = windowId;
            WindowMeta cachedMeta = targetWinId.isEmpty() ? resolvedMeta : windowMetaById.get(targetWinId);
            WindowInfo cached = cachedMeta == null ? null : cachedMeta.info();

            String appName = firstText(payload, "app_name", "appName", "app", "application", "owner_name");
            if (appName.isEmpty() && cached != null) appName = cached.appName();
            String windowTitle = firstText(payload, "window_title", "windowTitle", "title", "name");
            if (windowTitle.isEmpty() && cached != null) windowTitle = cached.title();
            if (!targetWinId.isEmpty() && payload != null && payload.path("pid").isIntegralNumber()) {
                int pid = payload.path("pid").asInt();
                if (pid > 0) {
                    WindowInfo info = cached != null
                            ? cached
                            : new WindowInfo(targetWinId, appName, "", windowTitle, 0, 0, 0, 0, false, false);
                    windowMetaById.put(
                            targetWinId,
                            new WindowMeta(pid, targetWinId, appName, info.processName(), windowTitle, info));
                }
            }

            String treeText = extractAccessibilityTree(payload, rawText);

            ModelImage screenshot = null;
            int imageW = 0;
            int imageH = 0;
            int logicalW = extractDimension(payload, "logical_width", "logicalWidth", "screenshot_width", "width");
            int logicalH = extractDimension(payload, "logical_height", "logicalHeight", "screenshot_height", "height");
            if (logicalW <= 0 && cached != null) logicalW = cached.width();
            if (logicalH <= 0 && cached != null) logicalH = cached.height();

            if (includeScreenshot) {
                RawImage rawImage = extractImage(result, payload);
                if (rawImage != null) {
                    String ext = ImageNormalizer.extensionFor(rawImage.mimeType());
                    ImageNormalizer.NormalizedImage normalized = ImageNormalizer.normalizeBase64(
                            "desktop-" + snapshotId.substring(0, Math.min(8, snapshotId.length())) + ext,
                            rawImage.mimeType(),
                            rawImage.base64(),
                            clampedEdge);
                    screenshot = normalized.image();
                    imageW = normalized.scaledWidth();
                    imageH = normalized.scaledHeight();
                    if (logicalW <= 0 || logicalH <= 0) {
                        double dpr = extractDouble(payload, "scale_factor", "dpr", "device_pixel_ratio");
                        if (dpr > 1.0 && dpr <= 4.0) {
                            logicalW = (int) Math.round(normalized.originalWidth() / dpr);
                            logicalH = (int) Math.round(normalized.originalHeight() / dpr);
                        } else {
                            logicalW = normalized.originalWidth();
                            logicalH = normalized.originalHeight();
                        }
                    }
                }
            }

            return new Observation(
                    snapshotId,
                    targetWinId,
                    appName,
                    windowTitle,
                    Math.max(0, logicalW),
                    Math.max(0, logicalH),
                    Math.max(0, imageW),
                    Math.max(0, imageH),
                    includeTree ? treeText : "",
                    screenshot);
        }
    }

    @Override
    public String click(
            String windowId,
            String elementToken,
            Integer logicalX,
            Integer logicalY,
            String button,
            int clicks,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            String btn =
                    button == null || button.isBlank() ? "left" : button.strip().toLowerCase(Locale.ROOT);
            boolean hasToken = elementToken != null && !elementToken.isBlank();
            String tool;
            if ("right".equals(btn) && active.tools().containsKey("right_click")) {
                tool = "right_click";
            } else if (clicks == 2 && "left".equals(btn) && active.tools().containsKey("double_click")) {
                tool = "double_click";
            } else {
                tool = hasToken
                        ? pickTool(active.tools(), "click", "click_element", "click_at", "mouse_click")
                        : pickTool(active.tools(), "click", "click_at", "mouse_click", "click_element");
            }
            if (tool == null) {
                throw new HarnessException("UNAVAILABLE", "cua-driver 未暴露可用的点击工具");
            }
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            if (windowId != null && !windowId.isBlank()) {
                WindowMeta meta = resolveWindowMeta(active, windowId, cancellation);
                putWindowTarget(args, schema, windowId, meta == null ? null : meta.pid());
            } else if (!hasToken && logicalX != null && logicalY != null && hasProp(schema, "scope")) {
                args.put("scope", "desktop");
            }
            if (hasToken) {
                putIfSchemaSupports(args, schema, elementToken, "element_token", "elementToken", "element_id", "token");
            } else if (logicalX != null && logicalY != null) {
                args.put("x", logicalX);
                args.put("y", logicalY);
            }
            if (!"right_click".equals(tool) && !"double_click".equals(tool)) {
                putIfSchemaSupports(args, schema, btn, "button", "mouse_button");
                if (clicks > 1
                        && hasProp(schema, "double_click")
                        && clicks == 2
                        && !hasProp(schema, "clicks")
                        && !hasProp(schema, "count")) {
                    args.put("double_click", true);
                } else {
                    putIfSchemaSupports(args, schema, clicks, "clicks", "count", "click_count");
                }
            }
            putDeliveryMode(args, schema, mode);
            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());
            return formatActionResponse(result, "点击已完成");
        }
    }

    @Override
    public String typeText(
            String windowId,
            String elementToken,
            String text,
            boolean clearFirst,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            String tool = requireTool(active.tools(), "type_text", "type", "input_text", "set_text");
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            if (windowId != null && !windowId.isBlank()) {
                WindowMeta meta = resolveWindowMeta(active, windowId, cancellation);
                putWindowTarget(args, schema, windowId, meta == null ? null : meta.pid());
            } else if ((elementToken == null || elementToken.isBlank()) && hasProp(schema, "scope")) {
                args.put("scope", "desktop");
            }
            if (elementToken != null && !elementToken.isBlank()) {
                putIfSchemaSupports(args, schema, elementToken, "element_token", "elementToken", "element_id", "token");
            }
            args.put("text", text == null ? "" : text);
            if (clearFirst || hasProp(schema, "clear_first") || hasProp(schema, "clearFirst")) {
                putIfSchemaSupports(args, schema, clearFirst, "clear_first", "clearFirst", "clear", "replace");
            }
            putDeliveryMode(args, schema, mode);
            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());
            return formatActionResponse(result, "文本输入已完成");
        }
    }

    @Override
    public String pressKey(
            String windowId, List<String> keys, DeliveryMode mode, ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            List<String> cleanKeys = keys == null ? List.of() : keys;
            String tool;
            if (cleanKeys.size() > 1 && active.tools().containsKey("hotkey")) {
                tool = "hotkey";
            } else if (cleanKeys.size() <= 1 && active.tools().containsKey("press_key")) {
                tool = "press_key";
            } else {
                tool = requireTool(active.tools(), "press_key", "hotkey", "key_press", "send_keys", "press_keys");
            }
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            if (windowId != null && !windowId.isBlank()) {
                WindowMeta meta = resolveWindowMeta(active, windowId, cancellation);
                putWindowTarget(args, schema, windowId, meta == null ? null : meta.pid());
            } else if (hasProp(schema, "scope")) {
                args.put("scope", "desktop");
            }
            if (hasProp(schema, "keys")) {
                args.put("keys", cleanKeys);
            } else if (hasProp(schema, "key") && hasProp(schema, "modifiers") && cleanKeys.size() > 1) {
                args.put("modifiers", cleanKeys.subList(0, cleanKeys.size() - 1));
                args.put("key", cleanKeys.getLast());
            } else if (hasProp(schema, "key")) {
                args.put("key", String.join("+", cleanKeys));
            } else {
                args.put("keys", cleanKeys);
            }
            putDeliveryMode(args, schema, mode);
            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());
            return formatActionResponse(result, "按键已发送");
        }
    }

    @Override
    public String scrollOrDrag(
            String windowId,
            int startX,
            int startY,
            int deltaX,
            int deltaY,
            boolean drag,
            DeliveryMode mode,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            String tool = drag
                    ? requireTool(active.tools(), "drag", "mouse_drag", "drag_and_drop")
                    : requireTool(active.tools(), "scroll", "mouse_scroll", "wheel");
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            if (windowId != null && !windowId.isBlank()) {
                WindowMeta meta = resolveWindowMeta(active, windowId, cancellation);
                putWindowTarget(args, schema, windowId, meta == null ? null : meta.pid());
            } else if (hasProp(schema, "scope")) {
                args.put("scope", "desktop");
            }
            if (drag) {
                putIfSchemaSupports(args, schema, startX, "start_x", "from_x", "x");
                putIfSchemaSupports(args, schema, startY, "start_y", "from_y", "y");
                if (hasProp(schema, "end_x") || hasProp(schema, "to_x") || !hasProp(schema, "delta_x")) {
                    putIfSchemaSupports(args, schema, startX + deltaX, "end_x", "to_x");
                    putIfSchemaSupports(args, schema, startY + deltaY, "end_y", "to_y");
                } else {
                    putIfSchemaSupports(args, schema, deltaX, "delta_x", "dx");
                    putIfSchemaSupports(args, schema, deltaY, "delta_y", "dy");
                }
            } else {
                putIfSchemaSupports(args, schema, startX, "x");
                putIfSchemaSupports(args, schema, startY, "y");
                if (hasProp(schema, "direction")) {
                    String direction = Math.abs(deltaY) >= Math.abs(deltaX)
                            ? (deltaY > 0 ? "up" : "down")
                            : (deltaX > 0 ? "right" : "left");
                    args.put("direction", direction);
                    int mag = Math.max(Math.abs(deltaX), Math.abs(deltaY));
                    int amount =
                            mag <= 0 ? 3 : (mag <= 20 ? mag : Math.min(20, Math.max(1, (int) Math.round(mag / 40.0))));
                    putIfSchemaSupports(args, schema, amount, "amount");
                } else {
                    putIfSchemaSupports(args, schema, deltaX, "delta_x", "dx", "scroll_x");
                    putIfSchemaSupports(args, schema, deltaY, "delta_y", "dy", "scroll_y");
                }
            }
            putDeliveryMode(args, schema, mode);
            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());
            return formatActionResponse(result, drag ? "拖拽已完成" : "滚动已完成");
        }
    }

    @Override
    public String manageApp(String action, String appOrWindowId, ModelProvider.Cancellation cancellation)
            throws Exception {
        synchronized (callLock) {
            ManagedSession active = ensureSession(cancellation);
            String act = action == null ? "" : action.strip().toLowerCase(Locale.ROOT);
            return switch (act) {
                case "launch" -> handleLaunchOrReuse(active, appOrWindowId, false, cancellation);
                case "launch_new" -> handleLaunchOrReuse(active, appOrWindowId, true, cancellation);
                case "focus" -> handleFocusAppOrWindow(active, appOrWindowId, cancellation);
                case "close" -> handleCloseAppOrWindow(active, appOrWindowId, cancellation);
                case "kill" -> handleKillApp(active, appOrWindowId, cancellation);
                default -> throw new HarnessException("INVALID", "不支持的应用操作：" + action);
            };
        }
    }

    private String handleLaunchOrReuse(
            ManagedSession active, String target, boolean forceNew, ModelProvider.Cancellation cancellation)
            throws Exception {
        List<AppEntry> discoveredApps = null;
        if (!forceNew) {
            String focusTool = pickFocusTool(active);
            if (focusTool != null) {
                // 1. Reuse already-open window from list_windows instead of spawning a duplicate instance.
                if (pickTool(active.tools(), "list_windows", "windows_list", "get_windows") != null) {
                    List<WindowInfo> windows = listWindowsInternal(active, cancellation);
                    WindowInfo matchedWin = DesktopAppMatcher.findBestWindow(windows, target);
                    if (matchedWin != null) {
                        WindowMeta meta = windowMetaById.get(matchedWin.windowId());
                        Integer pid = meta == null ? null : meta.pid();
                        invokeFocusTool(active, focusTool, pid, matchedWin.windowId(), target, cancellation);
                        String label = displayLabel(matchedWin, target);
                        return "已复用并激活正在运行的应用「"
                                + label
                                + "」(window_id="
                                + matchedWin.windowId()
                                + (pid != null ? ", pid=" + pid : "")
                                + ")，未重复启动新实例";
                    }
                }
                // 2. If not in list_windows (e.g. minimized to Windows system tray), check list_apps for a running PID.
                discoveredApps = listAppsInternal(active, cancellation);
                AppEntry runningApp = findBestApp(discoveredApps, target, true);
                if (runningApp != null && runningApp.pid() != null && runningApp.pid() > 0) {
                    invokeFocusTool(active, focusTool, runningApp.pid(), null, runningApp.name(), cancellation);
                    return "已复用并激活正在运行的应用「" + runningApp.name() + "」(pid=" + runningApp.pid() + ")，未重复启动新实例";
                }
            }
        }

        // 3. Genuinely not running (or force_new=true): invoke launch_app.
        String tool = pickTool(active.tools(), "launch_app", "open_app", "start_app", "manage_app");
        if (tool == null) {
            throw new HarnessException("UNAVAILABLE", "当前 cua-driver 版本未暴露 launch 应用控制工具");
        }
        JsonNode schema = active.schemas().get(tool);
        var args = new LinkedHashMap<String, Object>();
        if (tool.equals("manage_app") || hasProp(schema, "action")) {
            args.put("action", "launch");
        }
        AppEntry installedMatch = null;
        if (!forceNew && discoveredApps != null && !discoveredApps.isEmpty()) {
            installedMatch = findBestApp(discoveredApps, target, false);
        }
        if (installedMatch != null && !installedMatch.launchPath().isBlank() && hasProp(schema, "launch_path")) {
            args.put("launch_path", installedMatch.launchPath());
        } else if (installedMatch != null && !installedMatch.name().isBlank() && hasProp(schema, "name")) {
            args.put("name", installedMatch.name());
        } else if (hasProp(schema, "name")) {
            args.put("name", target);
        } else if (hasProp(schema, "app")) {
            args.put("app", target);
        } else if (hasProp(schema, "app_name")) {
            args.put("app_name", target);
        } else if (hasProp(schema, "path")) {
            args.put("path", target);
        } else if (hasProp(schema, "target")) {
            args.put("target", target);
        } else {
            args.put("app", target);
        }
        McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
        checkToolError(result, active.transport());
        cacheWindowsFromLaunchResult(extractJsonPayload(result));
        return formatActionResponse(result, "应用已启动");
    }

    private String handleFocusAppOrWindow(ManagedSession active, String target, ModelProvider.Cancellation cancellation)
            throws Exception {
        String focusTool = pickFocusTool(active);
        if (focusTool == null) {
            throw new HarnessException("UNAVAILABLE", "当前 cua-driver 版本未暴露 focus 应用控制工具");
        }
        WindowMeta meta = resolveTargetWindowMeta(active, target, cancellation);
        if (meta != null) {
            McpSchema.CallToolResult result =
                    invokeFocusTool(active, focusTool, meta.pid(), meta.windowId(), target, cancellation);
            String detail = formatActionResponse(result, "");
            String summary = "已激活窗口「"
                    + displayLabel(meta.info(), target)
                    + "」(window_id="
                    + meta.windowId()
                    + (meta.pid() != null ? ", pid=" + meta.pid() : "")
                    + ")";
            return detail.isBlank() ? summary : summary + "\n" + detail;
        }
        List<AppEntry> apps = listAppsInternal(active, cancellation);
        AppEntry runningApp = findBestApp(apps, target, true);
        if (runningApp != null && runningApp.pid() != null && runningApp.pid() > 0) {
            McpSchema.CallToolResult result =
                    invokeFocusTool(active, focusTool, runningApp.pid(), null, runningApp.name(), cancellation);
            String detail = formatActionResponse(result, "");
            String summary = "已激活应用「" + runningApp.name() + "」(pid=" + runningApp.pid() + ")";
            return detail.isBlank() ? summary : summary + "\n" + detail;
        }
        JsonNode schema = active.schemas().get(focusTool);
        if ("bring_to_front".equals(focusTool) || (hasProp(schema, "pid") && isRequired(schema, "pid"))) {
            throw new HarnessException(
                    "INVALID", "未找到正在运行的目标应用或窗口「" + target + "」，请先调用 desktop_windows 确认窗口列表或使用 launch 启动。");
        }
        McpSchema.CallToolResult result = invokeFocusTool(active, focusTool, null, target, target, cancellation);
        return formatActionResponse(result, "窗口已聚焦");
    }

    private String handleCloseAppOrWindow(ManagedSession active, String target, ModelProvider.Cancellation cancellation)
            throws Exception {
        WindowMeta meta = resolveTargetWindowMeta(active, target, cancellation);
        String tool = pickTool(active.tools(), "close_window", "close_app", "manage_app");
        if (tool != null) {
            JsonNode schema = active.schemas().get(tool);
            var args = new LinkedHashMap<String, Object>();
            if (tool.equals("manage_app") || hasProp(schema, "action")) {
                args.put("action", "close");
            }
            if (meta != null) {
                putWindowTarget(args, schema, meta.windowId(), meta.pid());
                if (args.isEmpty() || (args.size() == 1 && args.containsKey("action"))) {
                    putAppIdentifier(args, schema, meta.appName().isEmpty() ? target : meta.appName(), true);
                }
            } else {
                putAppIdentifier(args, schema, target, true);
            }
            McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
            checkToolError(result, active.transport());
            return formatActionResponse(result, "窗口已关闭");
        }
        // Real cua-driver 0.73.3 closes politely via Alt+F4 (Windows/Linux) or Cmd+W (macOS).
        if (active.tools().containsKey("hotkey") && meta != null) {
            List<String> closeChord = detectOs(osName).equals("macos") ? List.of("cmd", "w") : List.of("alt", "f4");
            return pressKey(meta.windowId(), closeChord, DeliveryMode.FOREGROUND, cancellation);
        }
        throw new HarnessException("UNAVAILABLE", "当前 cua-driver 版本未暴露 close 应用控制工具");
    }

    private String handleKillApp(ManagedSession active, String target, ModelProvider.Cancellation cancellation)
            throws Exception {
        String tool = pickTool(active.tools(), "kill_app", "quit_app", "terminate_app", "close_app", "manage_app");
        if (tool == null) {
            throw new HarnessException("UNAVAILABLE", "当前 cua-driver 版本未暴露 kill 应用控制工具");
        }
        JsonNode schema = active.schemas().get(tool);
        var args = new LinkedHashMap<String, Object>();
        if (tool.equals("manage_app") || hasProp(schema, "action")) {
            args.put("action", "kill");
        }
        if (hasProp(schema, "pid")) {
            Integer pid = resolveTargetPid(active, target, cancellation);
            if (pid != null && pid > 0) {
                args.put("pid", pid);
            } else if (isRequired(schema, "pid")) {
                throw new HarnessException("INVALID", "未找到正在运行的目标进程「" + target + "」，无法终止。");
            } else {
                putAppIdentifier(args, schema, target, false);
            }
        } else {
            putAppIdentifier(args, schema, target, false);
        }
        McpSchema.CallToolResult result = invokeTool(active, tool, args, cancellation);
        checkToolError(result, active.transport());
        return formatActionResponse(result, "应用已终止");
    }

    private String pickFocusTool(ManagedSession active) {
        return pickTool(
                active.tools(),
                "bring_to_front",
                "focus_window",
                "focus_app",
                "activate_window",
                "activate_app",
                "manage_app");
    }

    private McpSchema.CallToolResult invokeFocusTool(
            ManagedSession active,
            String focusTool,
            Integer pid,
            String windowId,
            String rawTarget,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        JsonNode schema = active.schemas().get(focusTool);
        var args = new LinkedHashMap<String, Object>();
        if (focusTool.equals("manage_app") || hasProp(schema, "action")) {
            args.put("action", "focus");
        }
        if (pid != null && pid > 0 && hasProp(schema, "pid")) {
            args.put("pid", pid);
        }
        if (windowId != null && !windowId.isBlank() && hasProp(schema, "window_id")) {
            args.put(
                    "window_id",
                    parseWindowIdValue(windowId, schema.path("properties").path("window_id")));
        } else if (windowId != null && !windowId.isBlank() && hasProp(schema, "windowId")) {
            args.put(
                    "windowId",
                    parseWindowIdValue(windowId, schema.path("properties").path("windowId")));
        }
        if (args.isEmpty() || (args.size() == 1 && args.containsKey("action"))) {
            putAppIdentifier(args, schema, windowId != null && !windowId.isBlank() ? windowId : rawTarget, true);
        }
        McpSchema.CallToolResult result = invokeTool(active, focusTool, args, cancellation);
        checkToolError(result, active.transport());
        return result;
    }

    private void putAppIdentifier(Map<String, Object> args, JsonNode schema, String value, boolean preferWindowId) {
        if (preferWindowId && hasProp(schema, "window_id")) {
            args.put(
                    "window_id",
                    parseWindowIdValue(value, schema.path("properties").path("window_id")));
        } else if (hasProp(schema, "app")) {
            args.put("app", value);
        } else if (hasProp(schema, "app_name")) {
            args.put("app_name", value);
        } else if (hasProp(schema, "name")) {
            args.put("name", value);
        } else if (hasProp(schema, "target")) {
            args.put("target", value);
        } else {
            args.put(preferWindowId ? "window_id" : "app", value);
        }
    }

    private WindowMeta resolveWindowMeta(
            ManagedSession active, String windowId, ModelProvider.Cancellation cancellation) throws Exception {
        if (windowId == null || windowId.isBlank()) return null;
        WindowMeta cached = windowMetaById.get(windowId);
        if (cached != null && cached.pid() != null && cached.pid() > 0) {
            return cached;
        }
        if (pickTool(active.tools(), "list_windows", "windows_list", "get_windows") != null) {
            listWindowsInternal(active, cancellation);
            cached = windowMetaById.get(windowId);
        }
        return cached;
    }

    private WindowMeta resolveTargetWindowMeta(
            ManagedSession active, String target, ModelProvider.Cancellation cancellation) throws Exception {
        if (target == null || target.isBlank()) return null;
        WindowMeta exact = windowMetaById.get(target.strip());
        if (exact != null && exact.pid() != null && exact.pid() > 0) {
            return exact;
        }
        if (pickTool(active.tools(), "list_windows", "windows_list", "get_windows") != null) {
            List<WindowInfo> windows = listWindowsInternal(active, cancellation);
            WindowInfo matched = DesktopAppMatcher.findBestWindow(windows, target);
            if (matched != null) {
                WindowMeta meta = windowMetaById.get(matched.windowId());
                if (meta != null) return meta;
                return new WindowMeta(
                        null, matched.windowId(), matched.appName(), matched.processName(), matched.title(), matched);
            }
        } else {
            var cachedWindows =
                    windowMetaById.values().stream().map(WindowMeta::info).toList();
            WindowInfo matched = DesktopAppMatcher.findBestWindow(cachedWindows, target);
            if (matched != null) return windowMetaById.get(matched.windowId());
        }
        return null;
    }

    private Integer resolveTargetPid(ManagedSession active, String target, ModelProvider.Cancellation cancellation)
            throws Exception {
        WindowMeta meta = resolveTargetWindowMeta(active, target, cancellation);
        if (meta != null && meta.pid() != null && meta.pid() > 0) {
            return meta.pid();
        }
        List<AppEntry> apps = listAppsInternal(active, cancellation);
        AppEntry running = findBestApp(apps, target, true);
        if (running != null && running.pid() != null && running.pid() > 0) {
            return running.pid();
        }
        try {
            int parsed = Integer.parseInt(target.strip());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void cacheWindowsFromLaunchResult(JsonNode payload) {
        if (payload == null || !payload.isObject()) return;
        List<WindowMeta> metas = parseWindowMetas(payload);
        Integer topPid =
                payload.path("pid").isIntegralNumber() ? payload.path("pid").asInt() : null;
        for (WindowMeta meta : metas) {
            if (meta.windowId().isEmpty()) continue;
            Integer pid = meta.pid() != null ? meta.pid() : topPid;
            windowMetaById.put(
                    meta.windowId(),
                    new WindowMeta(
                            pid, meta.windowId(), meta.appName(), meta.processName(), meta.title(), meta.info()));
        }
    }

    private static AppEntry findBestApp(List<AppEntry> apps, String target, boolean runningOnly) {
        if (apps == null || apps.isEmpty() || target == null || target.isBlank()) return null;
        List<String> terms = DesktopAppMatcher.expandQuery(target);
        AppEntry best = null;
        int bestScore = 0;
        for (AppEntry app : apps) {
            if (app == null) continue;
            if (runningOnly && (!app.running() || app.pid() == null || app.pid() <= 0)) continue;
            int score = DesktopAppMatcher.scoreCandidate(
                    target, terms, "", app.name(), app.bundleId(), "", app.launchPath());
            if (score <= 0) continue;
            if (best == null
                    || score > bestScore
                    || (score == bestScore && app.running() && !best.running())
                    || (score == bestScore && app.active() && !best.active())) {
                best = app;
                bestScore = score;
            }
        }
        return best;
    }

    private static String displayLabel(WindowInfo win, String fallback) {
        if (win != null && !win.appName().isBlank()) return win.appName();
        if (win != null && !win.title().isBlank()) return win.title();
        return fallback == null ? "" : fallback;
    }

    @Override
    public void interruptActive() {
        CompletableFuture<?> currentFuture = inFlight.getAndSet(null);
        if (currentFuture != null) {
            currentFuture.cancel(true);
        }
        resetSession("emergency stop / interrupt");
    }

    @Override
    public void close() {
        closed.set(true);
        interruptActive();
    }

    private ManagedSession ensureSession(ModelProvider.Cancellation cancellation) throws Exception {
        if (closed.get()) throw new HarnessException("UNAVAILABLE", "桌面控制后端已关闭");
        List<String> command = resolveCommand();
        if (command.isEmpty()) {
            throw new HarnessException("UNAVAILABLE", "未找到 cua-driver 驱动，请先在「设置 → 桌面控制」安装或配置驱动路径。");
        }
        synchronized (lifecycleLock) {
            ManagedSession current = this.session;
            if (current != null && current.alive() && current.command().equals(command)) {
                return current;
            }
            if (current != null) {
                this.session = null;
                current.close();
            }
            Duration initTimeout = callTimeout.compareTo(DEFAULT_CALL_TIMEOUT) > 0 ? callTimeout : DEFAULT_CALL_TIMEOUT;
            CuaDriverTransport transport = new CuaDriverTransport(command, null, Map.of());
            McpAsyncClient client = McpClient.async(transport)
                    .requestTimeout(initTimeout)
                    .initializationTimeout(initTimeout)
                    .clientInfo(new McpSchema.Implementation("java-harness-desktop", "0.6.0"))
                    .capabilities(McpSchema.ClientCapabilities.builder().build())
                    .loggingConsumer(ignored -> Mono.empty())
                    .enableCallToolSchemaCaching(false)
                    .build();
            try {
                awaitMono(client.initialize(), initTimeout, cancellation);
                Map<String, McpSchema.Tool> discovered = discoverOnce(client, initTimeout, cancellation);
                Map<String, JsonNode> schemas = new LinkedHashMap<>();
                for (String name : discovered.keySet()) {
                    JsonNode raw = transport.schemaFor(name);
                    if (raw != null) schemas.put(name, raw);
                }
                ManagedSession created = new ManagedSession(
                        List.copyOf(command), transport, client, Map.copyOf(discovered), Map.copyOf(schemas));
                this.session = created;
                return created;
            } catch (Exception error) {
                try {
                    client.close();
                } catch (Exception ignored) {
                    // Best effort cleanup.
                }
                transport.close();
                if (error instanceof InterruptedException interrupted) throw interrupted;
                throw new HarnessException(
                        "UNAVAILABLE", translateDriverError(error.getMessage(), transport.recentStderr()));
            }
        }
    }

    private Map<String, McpSchema.Tool> discoverOnce(
            McpAsyncClient client, Duration timeout, ModelProvider.Cancellation cancellation) throws Exception {
        var discovered = new LinkedHashMap<String, McpSchema.Tool>();
        String cursor = null;
        int pages = 0;
        do {
            McpSchema.ListToolsResult page = awaitMono(client.listTools(cursor), timeout, cancellation);
            if (page != null && page.tools() != null) {
                for (McpSchema.Tool tool : page.tools()) {
                    if (tool != null && tool.name() != null && !tool.name().isBlank()) {
                        discovered.putIfAbsent(tool.name(), tool);
                    }
                }
            }
            cursor = page == null ? null : page.nextCursor();
        } while (cursor != null && !cursor.isBlank() && ++pages < 16);
        return discovered;
    }

    private McpSchema.CallToolResult invokeTool(
            ManagedSession active, String tool, Map<String, Object> args, ModelProvider.Cancellation cancellation)
            throws Exception {
        try {
            return awaitMono(
                    active.client().callTool(new McpSchema.CallToolRequest(tool, args)), callTimeout, cancellation);
        } catch (TimeoutException error) {
            log.warn("cua-driver tool '{}' timed out after {}s; restarting process", tool, callTimeout.toSeconds());
            resetSession("timeout on " + tool);
            throw new HarnessException(
                    "UNAVAILABLE",
                    "桌面驱动调用超时（" + callTimeout.toSeconds() + " 秒），已自动重启 cua-driver 进程防止卡死；请重新调用 desktop_observe 后重试。");
        } catch (InterruptedException error) {
            resetSession("interrupted on " + tool);
            throw error;
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            String stderr = active.transport().recentStderr();
            if (!active.alive()) {
                resetSession("process died on " + tool);
            }
            throw new HarnessException("UNAVAILABLE", translateDriverError(cause.getMessage(), stderr));
        }
    }

    private <T> T awaitMono(Mono<T> operation, Duration timeout, ModelProvider.Cancellation cancellation)
            throws Exception {
        cancellation.check();
        CompletableFuture<T> future = operation.toFuture();
        inFlight.set(future);
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                cancellation.check();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    future.cancel(true);
                    throw new TimeoutException("cua-driver call timed out");
                }
                long sliceMs = Math.min(100L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                try {
                    return future.get(sliceMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waiting) {
                    // Keep polling cancellation until overall hard deadline.
                }
            }
        } finally {
            inFlight.compareAndSet(future, null);
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private void resetSession(String reason) {
        ManagedSession old;
        synchronized (lifecycleLock) {
            old = this.session;
            this.session = null;
        }
        if (old != null) {
            log.debug("Resetting cua-driver MCP session ({})", reason);
            old.close();
        }
    }

    private List<String> resolveCommand() {
        List<String> cmd = commandSupplier.get();
        return cmd == null ? List.of() : cmd;
    }

    private void checkToolError(McpSchema.CallToolResult result, CuaDriverTransport transport) {
        if (result == null) {
            throw new HarnessException("UNAVAILABLE", "cua-driver 返回空结果");
        }
        if (Boolean.TRUE.equals(result.isError())) {
            throw new HarnessException("INVALID", translateDriverError(extractText(result), transport.recentStderr()));
        }
    }

    /** 将常见底层驱动错误翻译为对模型与用户均清晰的中文提示。 */
    static String translateDriverError(String rawError, String stderr) {
        String combined = ((rawError == null ? "" : rawError) + " " + (stderr == null ? "" : stderr)).strip();
        String lower = combined.toLowerCase(Locale.ROOT);
        if (lower.contains("stale_element_token") || lower.contains("stale element")) {
            return "元素令牌已过期（stale_element_token）：界面已发生变化，请重新调用 desktop_observe 获取最新控件树后再操作。";
        }
        if (lower.contains("ax_window_unresolved") || lower.contains("window_unresolved")) {
            return "无法解析目标窗口的无障碍树（ax_window_unresolved）：窗口可能已关闭、最小化，或尚未授予辅助功能权限。";
        }
        if (lower.contains("accessdenied")
                || lower.contains("access is denied")
                || lower.contains("access_denied")
                || lower.contains("uipi")
                || lower.contains("elevated")) {
            return "Windows 权限不足（AccessDenied / UAC UIPI 保护）：当前进程无法操控以管理员权限运行的窗口，请改用普通权限窗口或人工操作。";
        }
        if (lower.contains("screen locked")
                || lower.contains("workstation locked")
                || lower.contains("session locked")
                || lower.contains("cgsession")
                || lower.contains("desktop is locked")) {
            return "本机屏幕当前处于锁屏或无活动图形会话状态，无法截图或发送输入，请先解锁桌面。";
        }
        if (lower.contains("accessibility") || lower.contains("axisprocesstrusted") || lower.contains("assistive")) {
            return "缺少系统辅助功能（Accessibility）权限：请在系统设置 → 隐私与安全性 → 辅助功能 中授权后重试。";
        }
        if (lower.contains("screen recording")
                || lower.contains("screencapture")
                || lower.contains("cgpreflightscreencaptureaccess")) {
            return "缺少系统屏幕录制（Screen Recording）权限：请在系统设置 → 隐私与安全性 → 屏幕录制 中授权后重试。";
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "桌面驱动响应超时，请稍后重试或重新调用 desktop_observe。";
        }
        if (combined.isEmpty()) {
            return "桌面驱动调用失败，请检查 cua-driver 是否正常运行。";
        }
        return combined.length() > 500 ? combined.substring(0, 500) + "…" : combined;
    }

    private Health interpretHealthFailure(
            String rawError, String os, String sessionType, String version, List<String> hints) {
        String lower = rawError == null ? "" : rawError.toLowerCase(Locale.ROOT);
        boolean accessOk = !(lower.contains("accessibility")
                || lower.contains("axisprocesstrusted")
                || lower.contains("at-spi")
                || lower.contains("ax_window_unresolved"));
        boolean screenOk = !(lower.contains("screen recording")
                || lower.contains("screencapture")
                || lower.contains("locked")
                || lower.contains("display"));
        String message = translateDriverError(rawError, "");
        return new Health(false, os, sessionType, version, accessOk, screenOk, message, hints);
    }

    private Health parseExplicitHealth(
            McpSchema.CallToolResult result, String os, String sessionType, String version, List<String> hints) {
        JsonNode node = extractJsonPayload(result);
        if (node == null || !node.isObject()) return null;
        if (!node.has("accessibility") && !node.has("accessibility_granted") && !node.has("screen_recording")) {
            return null;
        }
        boolean accessibility = node.path("accessibility_granted")
                .asBoolean(node.path("accessibility").asBoolean(true));
        boolean screen = node.path("screen_capture_granted")
                .asBoolean(node.path("screen_recording").asBoolean(true));
        boolean available = node.path("available").asBoolean(accessibility && screen);
        String msg = node.path("message").asText(available ? "驱动已连接并通过权限检查。" : "部分系统权限未授予，请按下方指引完成授权。");
        return new Health(available, os, sessionType, version, accessibility, screen, msg, hints);
    }

    private List<WindowMeta> parseWindowMetas(JsonNode root) {
        var result = new ArrayList<WindowMeta>();
        if (root == null || root.isMissingNode() || root.isNull()) return result;
        JsonNode list = root.isArray()
                ? root
                : root.path("windows").isArray()
                        ? root.path("windows")
                        : root.path("items").isArray() ? root.path("items") : root.path("data");
        if (!list.isArray()) return result;
        for (JsonNode item : list) {
            if (!item.isObject()) continue;
            String id = firstIdText(item, "window_id", "windowId", "id", "handle");
            String app = firstText(item, "app_name", "appName", "app", "application", "owner_name");
            String proc = firstText(item, "process_name", "processName", "process", "executable");
            String title = firstText(item, "title", "window_title", "name");
            JsonNode bounds = item.has("bounds")
                    ? item.get("bounds")
                    : item.has("rect") ? item.get("rect") : item.has("frame") ? item.get("frame") : item;
            int x = bounds.path("x").asInt(item.path("x").asInt(0));
            int y = bounds.path("y").asInt(item.path("y").asInt(0));
            int w = bounds.path("width").asInt(item.path("width").asInt(0));
            int h = bounds.path("height").asInt(item.path("height").asInt(0));
            boolean focused = item.path("focused")
                    .asBoolean(item.path("is_focused")
                            .asBoolean(item.path("active").asBoolean(false)));
            boolean minimized =
                    item.path("minimized").asBoolean(item.path("is_minimized").asBoolean(false));
            Integer pid = (item.has("pid")
                            && item.get("pid").isIntegralNumber()
                            && item.get("pid").asInt() > 0)
                    ? item.get("pid").asInt()
                    : null;
            var info = new WindowInfo(id, app, proc, title, x, y, w, h, focused, minimized);
            result.add(new WindowMeta(pid, id, app, proc, title, info));
        }
        return result;
    }

    private List<AppEntry> parseApps(JsonNode root) {
        var result = new ArrayList<AppEntry>();
        if (root == null || root.isMissingNode() || root.isNull()) return result;
        JsonNode list = root.isArray()
                ? root
                : root.path("apps").isArray()
                        ? root.path("apps")
                        : root.path("items").isArray() ? root.path("items") : root.path("data");
        if (!list.isArray()) return result;
        for (JsonNode item : list) {
            if (!item.isObject()) continue;
            Integer pid = (item.has("pid")
                            && item.get("pid").isIntegralNumber()
                            && item.get("pid").asInt() > 0)
                    ? item.get("pid").asInt()
                    : null;
            String name = firstText(item, "name", "app_name", "appName", "title");
            String bundleId = firstText(item, "bundle_id", "bundleId", "process_name", "processName");
            String kind = firstText(item, "kind");
            String launchPath = firstText(item, "launch_path", "launchPath", "path", "executable");
            boolean running = item.path("running").asBoolean(pid != null && pid > 0);
            boolean active = item.path("active").asBoolean(false);
            result.add(new AppEntry(pid, name, bundleId, kind, launchPath, running, active));
        }
        return result;
    }

    private void putWindowTarget(Map<String, Object> args, JsonNode schema, String windowId, Integer pid) {
        boolean hasTopLevelWindowOrPid =
                hasProp(schema, "window_id") || hasProp(schema, "windowId") || hasProp(schema, "pid");
        if (!hasTopLevelWindowOrPid
                && hasProp(schema, "target")
                && schema.path("properties")
                        .path("target")
                        .path("type")
                        .asText()
                        .equals("object")) {
            var target = new LinkedHashMap<String, Object>();
            target.put("kind", "window");
            if (windowId != null && !windowId.isBlank()) {
                target.put(
                        "window_id",
                        parseWindowIdValue(
                                windowId,
                                schema.path("properties")
                                        .path("target")
                                        .path("properties")
                                        .path("window_id")));
            }
            if (pid != null && pid > 0) target.put("pid", pid);
            args.put("target", target);
            return;
        }
        if (windowId != null && !windowId.isBlank()) {
            String key = hasProp(schema, "window_id")
                    ? "window_id"
                    : hasProp(schema, "windowId")
                            ? "windowId"
                            : hasProp(schema, "id") ? "id" : (!hasDeclaredProperties(schema) ? "window_id" : null);
            if (key != null) {
                args.put(
                        key,
                        parseWindowIdValue(
                                windowId,
                                schema == null
                                        ? null
                                        : schema.path("properties").path(key)));
            }
        }
        if (pid != null && pid > 0 && hasProp(schema, "pid")) {
            args.put("pid", pid);
        }
    }

    private static Object parseWindowIdValue(String windowId, JsonNode propSchema) {
        if (isIntegerSchema(propSchema)) {
            try {
                return Long.parseLong(windowId.strip());
            } catch (NumberFormatException ignored) {
                return windowId;
            }
        }
        return windowId;
    }

    private static boolean isIntegerSchema(JsonNode propSchema) {
        if (propSchema == null || propSchema.isMissingNode() || propSchema.isNull()) return false;
        JsonNode type = propSchema.path("type");
        if (type.isTextual()) return "integer".equals(type.asText());
        if (type.isArray()) {
            for (JsonNode item : type) {
                if ("integer".equals(item.asText())) return true;
            }
        }
        return false;
    }

    private static void putDeliveryMode(Map<String, Object> args, JsonNode schema, DeliveryMode mode) {
        String value = (mode == DeliveryMode.FOREGROUND) ? "foreground" : "background";
        putIfSchemaSupports(args, schema, value, "delivery_mode", "deliveryMode");
    }

    /** 仅当 schema 声明了对应字段（或 schema 未声明 properties）时写入参数，避免触发 additionalProperties:false 校验失败。 */
    private static void putIfSchemaSupports(Map<String, Object> args, JsonNode schema, Object value, String... names) {
        if (names.length == 0) return;
        for (String name : names) {
            if (hasProp(schema, name)) {
                args.put(name, value);
                return;
            }
        }
        if (!hasDeclaredProperties(schema)) {
            args.put(names[0], value);
        }
    }

    private static boolean hasDeclaredProperties(JsonNode schema) {
        return schema != null
                && schema.path("properties").isObject()
                && !schema.path("properties").isEmpty();
    }

    private static boolean isRequired(JsonNode schema, String propName) {
        if (schema == null || !schema.path("required").isArray()) return false;
        for (JsonNode item : schema.path("required")) {
            if (propName.equals(item.asText())) return true;
        }
        return false;
    }

    private static boolean hasProp(JsonNode schema, String propName) {
        return schema != null && schema.path("properties").has(propName);
    }

    private static String pickTool(Map<String, McpSchema.Tool> tools, String... candidates) {
        for (String candidate : candidates) {
            if (tools.containsKey(candidate)) return candidate;
        }
        return null;
    }

    private static String requireTool(Map<String, McpSchema.Tool> tools, String... candidates) {
        String picked = pickTool(tools, candidates);
        if (picked == null) {
            throw new HarnessException("UNAVAILABLE", "cua-driver 未提供匹配工具（期望：" + String.join("/", candidates) + "）");
        }
        return picked;
    }

    private record RawImage(String mimeType, String base64) {}

    private static RawImage extractImage(McpSchema.CallToolResult result, JsonNode payload) {
        if (result.content() != null) {
            for (McpSchema.Content item : result.content()) {
                if (item instanceof McpSchema.ImageContent image
                        && image.data() != null
                        && !image.data().isBlank()) {
                    String mime =
                            image.mimeType() == null || image.mimeType().isBlank() ? "image/png" : image.mimeType();
                    return new RawImage(mime, stripDataUri(image.data()));
                }
            }
        }
        if (payload != null && payload.isObject()) {
            for (String field : List.of("screenshot", "image", "image_base64", "screenshot_base64", "png_base64")) {
                JsonNode node = payload.get(field);
                if (node == null || node.isNull()) continue;
                if (node.isTextual() && !node.asText().isBlank()) {
                    return parseDataOrRawBase64(
                            node.asText(), payload.path("mime_type").asText("image/png"));
                }
                if (node.isObject()
                        && node.path("data").isTextual()
                        && !node.path("data").asText().isBlank()) {
                    String mime =
                            node.path("mime_type").asText(node.path("mimeType").asText("image/png"));
                    return new RawImage(mime, stripDataUri(node.path("data").asText()));
                }
            }
        }
        return null;
    }

    private static RawImage parseDataOrRawBase64(String raw, String defaultMime) {
        String trimmed = raw.strip();
        if (trimmed.startsWith("data:") && trimmed.contains(";base64,")) {
            int semi = trimmed.indexOf(';');
            int comma = trimmed.indexOf(',');
            String mime = trimmed.substring(5, semi);
            return new RawImage(mime, trimmed.substring(comma + 1));
        }
        return new RawImage(defaultMime, trimmed);
    }

    private static String stripDataUri(String data) {
        String trimmed = data.strip();
        int marker = trimmed.indexOf(";base64,");
        return trimmed.startsWith("data:") && marker > 0 ? trimmed.substring(marker + 8) : trimmed;
    }

    private static JsonNode extractJsonPayload(McpSchema.CallToolResult result) {
        if (result == null) return null;
        if (result.structuredContent() != null) {
            try {
                return JSON.valueToTree(result.structuredContent());
            } catch (IllegalArgumentException ignored) {
                // Fall back to parsing text content.
            }
        }
        String text = extractText(result);
        if (text.isBlank()) return null;
        try {
            return JSON.readTree(text);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String extractText(McpSchema.CallToolResult result) {
        if (result == null) return "";
        var sb = new StringBuilder();
        if (result.content() != null) {
            for (McpSchema.Content item : result.content()) {
                if (item instanceof McpSchema.TextContent text && text.text() != null) {
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(text.text());
                }
            }
        }
        if (sb.isEmpty() && result.structuredContent() != null) {
            try {
                sb.append(JSON.writeValueAsString(result.structuredContent()));
            } catch (Exception ignored) {
                // Ignore formatting issue.
            }
        }
        return sb.toString().strip();
    }

    private static String extractAccessibilityTree(JsonNode payload, String rawText) {
        if (payload != null && payload.isObject()) {
            for (String key : List.of(
                    "tree_markdown", "accessibility_tree", "accessibilityTree", "ax_tree", "tree", "elements")) {
                JsonNode node = payload.get(key);
                if (node == null || node.isNull()) continue;
                if (node.isTextual()) return node.asText();
                try {
                    return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
                } catch (Exception ignored) {
                    return node.toString();
                }
            }
        }
        return rawText;
    }

    private static String formatActionResponse(McpSchema.CallToolResult result, String fallback) {
        String text = extractText(result);
        return text.isBlank() ? fallback : text;
    }

    private static String firstIdText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return "";
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) continue;
            if (val.isTextual() && !val.asText().isBlank()) return val.asText().strip();
            if (val.isIntegralNumber()) return val.asText();
        }
        return "";
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return "";
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && val.isTextual() && !val.asText().isBlank())
                return val.asText().strip();
        }
        return "";
    }

    private static int extractDimension(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return 0;
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && val.isIntegralNumber() && val.asInt() > 0) return val.asInt();
        }
        JsonNode bounds = node.has("window_bounds")
                ? node.get("window_bounds")
                : node.has("bounds") ? node.get("bounds") : node.path("window").path("bounds");
        if (bounds.isObject()) {
            for (String key : keys) {
                String shortKey = key.toLowerCase(Locale.ROOT).contains("width") ? "width" : "height";
                if (bounds.path(shortKey).isIntegralNumber()
                        && bounds.path(shortKey).asInt() > 0) {
                    return bounds.path(shortKey).asInt();
                }
            }
        }
        return 0;
    }

    private static double extractDouble(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return 0;
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && val.isNumber() && val.asDouble() > 0) return val.asDouble();
        }
        return 0;
    }

    public static Health passiveHealth(boolean driverInstalled, String driverVersion) {
        String os = detectOs(System.getProperty("os.name", ""));
        String sessionType = detectSessionType(os, System.getenv());
        List<String> hints = platformHints(os, sessionType, System.getenv());
        if (!driverInstalled) {
            return new Health(
                    false, os, sessionType, "", false, false, "未检测到可用的 cua-driver 驱动，请点击「一键安装驱动」或在设置中指定本地路径。", hints);
        }
        return new Health(
                false,
                os,
                sessionType,
                driverVersion == null ? "" : driverVersion,
                false,
                false,
                "已检测到 cua-driver，点击「立即自检」验证系统辅助功能与屏幕录制权限。",
                hints);
    }

    static String detectOs(String rawOsName) {
        String lower = rawOsName == null ? "" : rawOsName.toLowerCase(Locale.ROOT);
        if (lower.contains("win")) return "windows";
        if (lower.contains("mac") || lower.contains("darwin")) return "macos";
        if (lower.contains("nux") || lower.contains("linux")) return "linux";
        return lower.isBlank() ? "unknown" : lower;
    }

    static String detectSessionType(String os, Map<String, String> env) {
        if (os.equals("windows")) return "desktop";
        if (os.equals("macos")) return "aqua";
        if (os.equals("linux")) {
            String xdg = env.getOrDefault("XDG_SESSION_TYPE", "").strip().toLowerCase(Locale.ROOT);
            if (xdg.equals("wayland") || xdg.equals("x11")) return xdg;
            if (!env.getOrDefault("WAYLAND_DISPLAY", "").isBlank()) return "wayland";
            if (!env.getOrDefault("DISPLAY", "").isBlank()) return "x11";
            return "unknown";
        }
        return "unknown";
    }

    static List<String> platformHints(String os, String sessionType, Map<String, String> env) {
        return switch (os) {
            case "windows" ->
                List.of(
                        "Windows 通常无需额外系统隐私弹窗；若目标窗口以管理员权限运行（UAC/UIPI），非提权进程无法操控，请人工处理或改用普通权限窗口。",
                        "多显示器或高 DPI 缩放下，桌面控制会自动按观测截图比例还原逻辑坐标，优先推荐控件令牌（element_token）交互。");
            case "macos" ->
                List.of(
                        "macOS 需在「系统设置 → 隐私与安全性 → 辅助功能」中授予当前应用权限，以便读取控件树与发送键鼠事件。",
                        "macOS 需在「系统设置 → 隐私与安全性 → 屏幕录制」中授予权限，以便捕获窗口截图；授权后通常需重启应用生效。");
            case "linux" -> {
                var list = new ArrayList<String>();
                if ("wayland".equals(sessionType)) {
                    list.add("当前为 Wayland 会话：部分无障碍/后台输入受合成器隔离限制，请在弹窗中授权 XDG Desktop Portal 或切换 X11/XWayland 会话。");
                } else if ("x11".equals(sessionType)) {
                    list.add("当前为 X11 会话，支持标准窗口观测与键鼠控制。");
                } else {
                    list.add("未识别到图形会话类型（XDG_SESSION_TYPE），请确认运行在桌面环境且 DISPLAY / WAYLAND_DISPLAY 已设置。");
                }
                list.add("请确认已安装并启用 AT-SPI2 无障碍总线（at-spi2-core）以获取桌面应用控件树。");
                if (env.getOrDefault("DBUS_SESSION_BUS_ADDRESS", "").isBlank()) {
                    list.add("未检测到 DBUS_SESSION_BUS_ADDRESS，AT-SPI2 控件树可能受限。");
                }
                yield List.copyOf(list);
            }
            default -> List.of("当前操作系统未经过完整桌面驱动验证，请检查 cua-driver 可执行文件是否可用。");
        };
    }

    private static Path safePath(String raw) {
        try {
            return Path.of(raw);
        } catch (Exception ignored) {
            return null;
        }
    }
}
