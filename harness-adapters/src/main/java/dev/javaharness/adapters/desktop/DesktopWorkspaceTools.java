package dev.javaharness.adapters.desktop;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.desktop.DesktopRiskClassifier.Classification;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.desktop.ComputerUseBackend;
import dev.javaharness.spi.desktop.ComputerUseBackend.DeliveryMode;
import dev.javaharness.spi.desktop.ComputerUseBackend.Observation;
import dev.javaharness.spi.desktop.ComputerUseBackend.WindowInfo;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 本机桌面控制 7 工具门面（Facade）与安全护栏：
 * 1. 仅暴露 7 个原子桌面工具：desktop_windows / desktop_observe / desktop_click / desktop_type /
 *    desktop_key / desktop_scroll / desktop_app；
 * 2. 缓存 snapshotId → (windowId, appName, windowTitle, scaleX, scaleY)，自动将模型在降采样截图上的坐标
 *    还原为操作系统逻辑坐标；
 * 3. 在观测与交互两侧强制执行敏感应用黑名单、无人值守/LAN 写隔离、无障碍树截断、截图落库（带
 *    {@code [desktop_image:<imageId>]} 标记）以及分级持久化审批。
 */
public final class DesktopWorkspaceTools implements WorkspaceTools {
    public static final String TOOL_WINDOWS = "desktop_windows";
    public static final String TOOL_OBSERVE = "desktop_observe";
    public static final String TOOL_CLICK = "desktop_click";
    public static final String TOOL_TYPE = "desktop_type";
    public static final String TOOL_KEY = "desktop_key";
    public static final String TOOL_SCROLL = "desktop_scroll";
    public static final String TOOL_APP = "desktop_app";

    public static final Set<String> READ_TOOLS = Set.of(TOOL_WINDOWS, TOOL_OBSERVE);
    public static final Set<String> WRITE_TOOLS = Set.of(TOOL_CLICK, TOOL_TYPE, TOOL_KEY, TOOL_SCROLL, TOOL_APP);
    public static final Set<String> ALL_TOOLS =
            Set.of(TOOL_WINDOWS, TOOL_OBSERVE, TOOL_CLICK, TOOL_TYPE, TOOL_KEY, TOOL_SCROLL, TOOL_APP);

    public static final int MAX_TREE_CHARS = 16_000;
    private static final int MAX_SNAPSHOT_CACHE = 64;
    private static final int MAX_TYPE_CHARS = 4000;
    private static final Set<String> VALID_BUTTONS = Set.of("left", "right", "middle");
    private static final Set<String> VALID_APP_ACTIONS = Set.of("launch", "focus", "close", "kill");

    private record SnapshotContext(
            String snapshotId,
            String windowId,
            String appName,
            String windowTitle,
            int logicalWidth,
            int logicalHeight,
            int imageWidth,
            int imageHeight,
            double scaleX,
            double scaleY) {}

    private final WorkspaceTools delegate;
    private final ComputerUseBackend backend;
    private final DesktopApprovalService approvals;
    private final DesktopControlStore store;
    private final ActiveControlTracker activeTracker;
    private final Supplier<DesktopControlSettings> settingsSupplier;
    private final String sessionId;
    private final boolean writesAllowed;
    private final String writeDisabledReason;
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Map<String, SnapshotContext> snapshots =
            Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SnapshotContext> eldest) {
                    return size() > MAX_SNAPSHOT_CACHE;
                }
            });
    private final Map<String, SnapshotContext> latestByWindow = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, WindowInfo> knownWindows = Collections.synchronizedMap(new LinkedHashMap<>());
    private volatile SnapshotContext latestSnapshot;

    public DesktopWorkspaceTools(
            WorkspaceTools delegate,
            ComputerUseBackend backend,
            DesktopApprovalService approvals,
            DesktopControlStore store,
            ActiveControlTracker activeTracker,
            Supplier<DesktopControlSettings> settingsSupplier,
            String sessionId,
            boolean writesAllowed,
            String writeDisabledReason) {
        this.delegate = delegate;
        this.backend = backend;
        this.approvals = approvals;
        this.store = store;
        this.activeTracker = activeTracker;
        this.settingsSupplier = settingsSupplier;
        this.sessionId = sessionId == null ? "" : sessionId;
        this.writesAllowed = writesAllowed;
        this.writeDisabledReason = writeDisabledReason == null ? "" : writeDisabledReason;
    }

    @Override
    public String workspace() {
        return delegate.workspace();
    }

    @Override
    public List<ToolDefinition> definitions() {
        var existing = new ArrayList<>(delegate.definitions());
        var existingNames = new java.util.HashSet<String>();
        for (ToolDefinition def : existing) existingNames.add(def.name());
        List<ToolDefinition> desktopDefs = desktopDefinitions(writesAllowed);
        for (ToolDefinition def : desktopDefs) {
            if (ToolDefinition.visibleCount(existing) >= 128) break;
            if (!existingNames.contains(def.name())) {
                existing.add(def);
                existingNames.add(def.name());
            }
        }
        return List.copyOf(existing);
    }

    @Override
    public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        return execute("", call, cancellation);
    }

    @Override
    public Result execute(String runId, ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        if (call == null || !ALL_TOOLS.contains(call.name())) {
            return delegate.execute(runId, call, cancellation);
        }
        cancellation.check();
        if (WRITE_TOOLS.contains(call.name()) && !writesAllowed) {
            String msg = writeDisabledReason.isBlank()
                    ? "当前运行环境已禁用桌面写操作，仅允许只读观测（desktop_windows / desktop_observe）。"
                    : writeDisabledReason;
            return new Result(false, msg);
        }
        DesktopControlSettings settings = settingsSupplier.get();
        if (settings == null || !settings.enabled()) {
            return new Result(false, "本机桌面控制已关闭，请在设置中启用后重试。");
        }
        JsonNode args;
        try {
            String raw = call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments();
            args = json.readTree(raw);
            if (args == null || !args.isObject()) {
                return new Result(false, "桌面工具参数必须是 JSON 对象。");
            }
        } catch (Exception error) {
            return new Result(false, "桌面工具参数不是有效 JSON 对象。");
        }
        try {
            return switch (call.name()) {
                case TOOL_WINDOWS -> handleWindows(runId, call, args, settings, cancellation);
                case TOOL_OBSERVE -> handleObserve(runId, call, args, settings, cancellation);
                case TOOL_CLICK -> handleClick(runId, call, args, settings, cancellation);
                case TOOL_TYPE -> handleType(runId, call, args, settings, cancellation);
                case TOOL_KEY -> handleKey(runId, call, args, settings, cancellation);
                case TOOL_SCROLL -> handleScroll(runId, call, args, settings, cancellation);
                case TOOL_APP -> handleApp(runId, call, args, settings, cancellation);
                default -> delegate.execute(runId, call, cancellation);
            };
        } catch (InterruptedException error) {
            throw error;
        } catch (HarnessException error) {
            return new Result(false, error.getMessage());
        } catch (Exception error) {
            String msg = error.getMessage();
            return new Result(false, msg == null || msg.isBlank() ? "桌面操作执行失败。" : msg);
        }
    }

    private Result handleWindows(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!args.isEmpty()) {
            return new Result(false, "desktop_windows 不接受额外参数。");
        }
        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_WINDOWS,
                "",
                "",
                "列出当前打开的桌面窗口",
                DesktopControlSettings.DELIVERY_BACKGROUND,
                Classification.readOnly(),
                settings,
                cancellation,
                () -> {
                    List<WindowInfo> windows;
                    try (var ignored = activeTracker.begin(runId, sessionId, "桌面窗口列表", "", "list_windows")) {
                        windows = backend.listWindows(cancellation);
                    }
                    int hiddenSensitive = 0;
                    var visible = new ArrayList<WindowInfo>();
                    for (WindowInfo win : windows) {
                        if (!win.windowId().isEmpty()) {
                            knownWindows.put(win.windowId(), win);
                        }
                        if (settings.isBlockedSensitiveApp(win.appName(), win.processName(), win.title())) {
                            hiddenSensitive++;
                            continue;
                        }
                        visible.add(win);
                    }
                    var out = new StringBuilder();
                    if (visible.isEmpty()) {
                        out.append("当前未发现可访问的桌面窗口。");
                    } else {
                        out.append("当前桌面窗口（共 ").append(visible.size()).append(" 个）：\n");
                        for (WindowInfo win : visible) {
                            out.append("- window_id=")
                                    .append(win.windowId())
                                    .append(" | app=")
                                    .append(win.appName())
                                    .append(" | title=")
                                    .append(win.title())
                                    .append(" | rect=(")
                                    .append(win.x())
                                    .append(',')
                                    .append(win.y())
                                    .append(',')
                                    .append(win.width())
                                    .append('x')
                                    .append(win.height())
                                    .append(')');
                            if (win.focused()) out.append(" [focused]");
                            if (win.minimized()) out.append(" [minimized]");
                            out.append('\n');
                        }
                    }
                    if (hiddenSensitive > 0) {
                        out.append("\n（已按敏感应用黑名单自动隐藏 ").append(hiddenSensitive).append(" 个受保护窗口）");
                    }
                    return new Result(true, out.toString().strip());
                });
    }

    private Result handleObserve(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("window_id", "include_tree", "include_screenshot").containsAll(fieldNames(args))) {
            return new Result(false, "desktop_observe 仅支持 window_id、include_tree、include_screenshot 参数。");
        }
        String windowId = textOrEmpty(args, "window_id");
        boolean includeTree = boolOrDefault(args, "include_tree", true);
        boolean includeScreenshot = boolOrDefault(args, "include_screenshot", true);

        WindowInfo known = windowId.isEmpty() ? null : knownWindows.get(windowId);
        if (known != null && settings.isBlockedSensitiveApp(known.appName(), known.processName(), known.title())) {
            return new Result(false, "安全策略已拦截：目标应用属于受保护的敏感应用黑名单，禁止观测与截图。");
        }
        String targetApp = known == null ? "" : known.appName();
        String targetTitle = known == null ? "" : known.title();
        String summary = windowId.isEmpty()
                ? "观测当前桌面画面与无障碍树"
                : "观测窗口 " + (targetApp.isEmpty() ? windowId : targetApp + " (" + targetTitle + ")");

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_OBSERVE,
                targetApp,
                targetTitle,
                summary,
                DesktopControlSettings.DELIVERY_BACKGROUND,
                Classification.readOnly(),
                settings,
                cancellation,
                () -> {
                    Observation obs;
                    try (var ignored = activeTracker.begin(
                            runId, sessionId, targetApp.isEmpty() ? "本机桌面" : targetApp, targetTitle, "observe")) {
                        obs = backend.observe(
                                windowId.isEmpty() ? null : windowId,
                                includeTree,
                                includeScreenshot,
                                settings.maxImageEdge(),
                                cancellation);
                    }
                    if (settings.isBlockedSensitiveApp(obs.appName(), "", obs.windowTitle())) {
                        return new Result(false, "安全策略已拦截：观测到的目标窗口属于受保护的敏感应用黑名单，已丢弃截图与控件树。");
                    }
                    double scaleX = obs.imageWidth() > 0 && obs.logicalWidth() > 0
                            ? (double) obs.logicalWidth() / obs.imageWidth()
                            : 1.0;
                    double scaleY = obs.imageHeight() > 0 && obs.logicalHeight() > 0
                            ? (double) obs.logicalHeight() / obs.imageHeight()
                            : 1.0;
                    String effectiveWinId = obs.targetWindowId().isEmpty() ? windowId : obs.targetWindowId();
                    var ctx = new SnapshotContext(
                            obs.snapshotId(),
                            effectiveWinId,
                            obs.appName(),
                            obs.windowTitle(),
                            obs.logicalWidth(),
                            obs.logicalHeight(),
                            obs.imageWidth(),
                            obs.imageHeight(),
                            scaleX,
                            scaleY);
                    if (!ctx.snapshotId().isEmpty()) {
                        snapshots.put(ctx.snapshotId(), ctx);
                    }
                    if (!effectiveWinId.isEmpty()) {
                        latestByWindow.put(effectiveWinId, ctx);
                    }
                    latestSnapshot = ctx;

                    var out = new StringBuilder();
                    out.append("snapshot_id=").append(ctx.snapshotId());
                    if (!effectiveWinId.isEmpty()) out.append(" | window_id=").append(effectiveWinId);
                    if (!obs.appName().isEmpty()) out.append(" | app=").append(obs.appName());
                    if (!obs.windowTitle().isEmpty()) out.append(" | title=").append(obs.windowTitle());
                    if (obs.logicalWidth() > 0 && obs.logicalHeight() > 0) {
                        out.append("\nlogical_size=")
                                .append(obs.logicalWidth())
                                .append('x')
                                .append(obs.logicalHeight());
                    }
                    if (obs.imageWidth() > 0 && obs.imageHeight() > 0) {
                        out.append(" | image_size=")
                                .append(obs.imageWidth())
                                .append('x')
                                .append(obs.imageHeight());
                    }

                    List<ModelImage> images = List.of();
                    if (obs.screenshot() != null && !obs.screenshot().data().isEmpty()) {
                        images = List.of(obs.screenshot());
                        if (store != null && runId != null && !runId.isBlank()) {
                            try {
                                byte[] decoded = Base64.getDecoder()
                                        .decode(obs.screenshot().data());
                                var saved = store.saveToolImage(
                                        runId,
                                        call.id(),
                                        obs.screenshot().mediaType(),
                                        obs.imageWidth(),
                                        obs.imageHeight(),
                                        decoded);
                                out.append("\n[desktop_image:")
                                        .append(saved.id())
                                        .append(']');
                            } catch (IllegalArgumentException ignored) {
                                // Skip persisting malformed base64 while still returning image object.
                            }
                        }
                    }

                    if (includeTree && !obs.accessibilityTree().isBlank()) {
                        String tree = obs.accessibilityTree();
                        out.append("\n\n--- Accessibility Tree ---\n");
                        if (tree.length() > MAX_TREE_CHARS) {
                            out.append(tree, 0, MAX_TREE_CHARS)
                                    .append("\n...[无障碍树过长，已截断，仅保留前 ")
                                    .append(MAX_TREE_CHARS)
                                    .append(" 字符]");
                        } else {
                            out.append(tree);
                        }
                    }
                    return new Result(true, out.toString(), images);
                });
    }

    private Result handleClick(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("window_id", "snapshot_id", "element_token", "x", "y", "button", "clicks", "delivery_mode")
                .containsAll(fieldNames(args))) {
            return new Result(
                    false, "desktop_click 仅支持 window_id、snapshot_id、element_token、x、y、button、clicks、delivery_mode 参数。");
        }
        String windowId = textOrEmpty(args, "window_id");
        String snapshotId = textOrEmpty(args, "snapshot_id");
        String elementToken = textOrEmpty(args, "element_token");
        Integer imgX = optionalInt(args, "x");
        Integer imgY = optionalInt(args, "y");
        if (elementToken.isEmpty() && (imgX == null || imgY == null)) {
            return new Result(false, "desktop_click 必须提供 element_token 或同时提供 (x, y) 坐标。");
        }
        String button = textOrDefault(args, "button", "left").toLowerCase(Locale.ROOT);
        if (!VALID_BUTTONS.contains(button)) {
            return new Result(false, "button 仅支持 left、right、middle。");
        }
        int clicks = intOrDefault(args, "clicks", 1);
        if (clicks < 1 || clicks > 3) {
            return new Result(false, "clicks 需在 1–3 之间。");
        }
        DeliveryMode delivery = parseDeliveryMode(args, settings);
        TargetInfo target = resolveTarget(snapshotId, windowId);
        if (settings.isBlockedSensitiveApp(target.appName(), target.processName(), target.windowTitle())) {
            return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止点击交互。");
        }

        Integer logicalX = imgX == null ? null : scaleCoord(imgX, target.scaleX());
        Integer logicalY = imgY == null ? null : scaleCoord(imgY, target.scaleY());
        Classification risk = DesktopRiskClassifier.classifyClickOrTypeOrScroll(
                delivery.name(), target.appName(), target.windowTitle(), elementToken);
        String summary = !elementToken.isEmpty()
                ? String.format("点击元素 %s（%s x%d）", clip(elementToken, 60), button, clicks)
                : String.format("点击坐标 (%d, %d)（%s x%d）", logicalX, logicalY, button, clicks);

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_CLICK,
                target.appName(),
                target.windowTitle(),
                summary,
                delivery.name(),
                risk,
                settings,
                cancellation,
                () -> {
                    try (var ignored =
                            activeTracker.begin(runId, sessionId, target.appName(), target.windowTitle(), "click")) {
                        String response = backend.click(
                                target.windowId().isEmpty() ? null : target.windowId(),
                                elementToken.isEmpty() ? null : elementToken,
                                logicalX,
                                logicalY,
                                button,
                                clicks,
                                delivery,
                                cancellation);
                        return new Result(true, response == null || response.isBlank() ? "点击已执行。" : response);
                    }
                });
    }

    private Result handleType(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("window_id", "snapshot_id", "element_token", "text", "clear_first", "delivery_mode")
                .containsAll(fieldNames(args))) {
            return new Result(
                    false, "desktop_type 仅支持 window_id、snapshot_id、element_token、text、clear_first、delivery_mode 参数。");
        }
        if (!args.path("text").isTextual()) {
            return new Result(false, "desktop_type 必须提供字符串参数 text。");
        }
        String text = args.get("text").asText();
        if (text.length() > MAX_TYPE_CHARS) {
            return new Result(false, "desktop_type 单次输入不能超过 " + MAX_TYPE_CHARS + " 个字符。");
        }
        String windowId = textOrEmpty(args, "window_id");
        String snapshotId = textOrEmpty(args, "snapshot_id");
        String elementToken = textOrEmpty(args, "element_token");
        boolean clearFirst = boolOrDefault(args, "clear_first", false);
        DeliveryMode delivery = parseDeliveryMode(args, settings);
        TargetInfo target = resolveTarget(snapshotId, windowId);
        if (settings.isBlockedSensitiveApp(target.appName(), target.processName(), target.windowTitle())) {
            return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止文本输入。");
        }
        Classification risk = DesktopRiskClassifier.classifyClickOrTypeOrScroll(
                delivery.name(), target.appName(), target.windowTitle(), elementToken);
        String preview = risk.highRisk() ? "（高风险上下文已隐藏文本内容，长度 " + text.length() + "）" : "「" + clip(text, 80) + "」";
        String summary = (clearFirst ? "清空并输入文本 " : "输入文本 ") + preview;

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_TYPE,
                target.appName(),
                target.windowTitle(),
                summary,
                delivery.name(),
                risk,
                settings,
                cancellation,
                () -> {
                    try (var ignored =
                            activeTracker.begin(runId, sessionId, target.appName(), target.windowTitle(), "type")) {
                        String response = backend.typeText(
                                target.windowId().isEmpty() ? null : target.windowId(),
                                elementToken.isEmpty() ? null : elementToken,
                                text,
                                clearFirst,
                                delivery,
                                cancellation);
                        return new Result(true, response == null || response.isBlank() ? "文本输入已执行。" : response);
                    }
                });
    }

    private Result handleKey(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("window_id", "snapshot_id", "keys", "delivery_mode").containsAll(fieldNames(args))) {
            return new Result(false, "desktop_key 仅支持 window_id、snapshot_id、keys、delivery_mode 参数。");
        }
        JsonNode keysNode = args.path("keys");
        if (!keysNode.isArray() || keysNode.isEmpty() || keysNode.size() > 6) {
            return new Result(false, "keys 必须为包含 1–6 个键名的字符串数组。");
        }
        var keys = new ArrayList<String>();
        for (JsonNode item : keysNode) {
            if (!item.isTextual() || item.asText().isBlank() || item.asText().length() > 32) {
                return new Result(false, "keys 中每个按键必须为 1–32 字符的非空字符串。");
            }
            keys.add(item.asText().strip());
        }
        String windowId = textOrEmpty(args, "window_id");
        String snapshotId = textOrEmpty(args, "snapshot_id");
        DeliveryMode delivery = parseDeliveryMode(args, settings);
        TargetInfo target = resolveTarget(snapshotId, windowId);
        if (settings.isBlockedSensitiveApp(target.appName(), target.processName(), target.windowTitle())) {
            return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止发送按键。");
        }
        Classification risk =
                DesktopRiskClassifier.classifyKey(keys, delivery.name(), target.appName(), target.windowTitle());
        String summary = "按下按键 " + String.join("+", keys);

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_KEY,
                target.appName(),
                target.windowTitle(),
                summary,
                delivery.name(),
                risk,
                settings,
                cancellation,
                () -> {
                    try (var ignored =
                            activeTracker.begin(runId, sessionId, target.appName(), target.windowTitle(), "key")) {
                        String response = backend.pressKey(
                                target.windowId().isEmpty() ? null : target.windowId(),
                                List.copyOf(keys),
                                delivery,
                                cancellation);
                        return new Result(true, response == null || response.isBlank() ? "按键已发送。" : response);
                    }
                });
    }

    private Result handleScroll(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("window_id", "snapshot_id", "x", "y", "delta_x", "delta_y", "drag", "delivery_mode")
                .containsAll(fieldNames(args))) {
            return new Result(
                    false, "desktop_scroll 仅支持 window_id、snapshot_id、x、y、delta_x、delta_y、drag、delivery_mode 参数。");
        }
        Integer imgX = optionalInt(args, "x");
        Integer imgY = optionalInt(args, "y");
        if (imgX == null || imgY == null) {
            return new Result(false, "desktop_scroll 必须提供整数坐标 x 和 y。");
        }
        int dx = intOrDefault(args, "delta_x", 0);
        int dy = intOrDefault(args, "delta_y", 0);
        boolean drag = boolOrDefault(args, "drag", false);
        String windowId = textOrEmpty(args, "window_id");
        String snapshotId = textOrEmpty(args, "snapshot_id");
        DeliveryMode delivery = parseDeliveryMode(args, settings);
        TargetInfo target = resolveTarget(snapshotId, windowId);
        if (settings.isBlockedSensitiveApp(target.appName(), target.processName(), target.windowTitle())) {
            return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止滚动或拖拽。");
        }
        int startX = scaleCoord(imgX, target.scaleX());
        int startY = scaleCoord(imgY, target.scaleY());
        int scaledDx = scaleCoord(dx, target.scaleX());
        int scaledDy = scaleCoord(dy, target.scaleY());
        Classification risk = DesktopRiskClassifier.classifyClickOrTypeOrScroll(
                delivery.name(), target.appName(), target.windowTitle(), "");
        String summary = drag
                ? String.format("从 (%d, %d) 拖拽偏移 (%d, %d)", startX, startY, scaledDx, scaledDy)
                : String.format("在 (%d, %d) 滚动偏移 (%d, %d)", startX, startY, scaledDx, scaledDy);

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_SCROLL,
                target.appName(),
                target.windowTitle(),
                summary,
                delivery.name(),
                risk,
                settings,
                cancellation,
                () -> {
                    try (var ignored = activeTracker.begin(
                            runId, sessionId, target.appName(), target.windowTitle(), drag ? "drag" : "scroll")) {
                        String response = backend.scrollOrDrag(
                                target.windowId().isEmpty() ? null : target.windowId(),
                                startX,
                                startY,
                                scaledDx,
                                scaledDy,
                                drag,
                                delivery,
                                cancellation);
                        return new Result(true, response == null || response.isBlank() ? "滚动/拖拽已执行。" : response);
                    }
                });
    }

    private Result handleApp(
            String runId,
            ToolCall call,
            JsonNode args,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        if (!Set.of("action", "target", "force_new").containsAll(fieldNames(args))) {
            return new Result(false, "desktop_app 仅支持 action、target、force_new 参数。");
        }
        String action = textOrEmpty(args, "action").toLowerCase(Locale.ROOT);
        String target = textOrEmpty(args, "target");
        boolean forceNew = boolOrDefault(args, "force_new", false);
        if (!VALID_APP_ACTIONS.contains(action)) {
            return new Result(false, "action 仅支持 launch、focus、close、kill。");
        }
        if (target.isEmpty() || target.length() > 256) {
            return new Result(false, "target 必须为 1–256 字符的应用名或窗口 ID。");
        }
        WindowInfo known = knownWindows.get(target);
        if (known == null) {
            known = DesktopAppMatcher.findBestWindow(knownWindows.values(), target);
        }
        String appName = known != null && !known.appName().isEmpty() ? known.appName() : target;
        String processName = known != null ? known.processName() : "";
        String windowTitle = known != null ? known.title() : "";
        if (settings.isBlockedSensitiveApp(appName, processName, windowTitle)
                || settings.isBlockedSensitiveApp(target, target, target)) {
            return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止启动、聚焦或关闭。");
        }
        Classification risk = DesktopRiskClassifier.classifyAppAction(action, appName, windowTitle);
        String actionLabel = switch (action) {
            case "launch" -> forceNew ? "新开应用实例" : "打开或激活应用";
            case "focus" -> "聚焦窗口";
            case "close" -> "关闭窗口";
            case "kill" -> "强制终止应用";
            default -> action;
        };
        String summary = actionLabel + "：" + appName;

        return approvals.authorizeAndExecute(
                runId,
                call.id(),
                TOOL_APP,
                appName,
                windowTitle,
                summary,
                DesktopControlSettings.DELIVERY_FOREGROUND,
                risk,
                settings,
                cancellation,
                () -> {
                    try (var ignored = activeTracker.begin(runId, sessionId, appName, windowTitle, "app:" + action)) {
                        if ("launch".equals(action) && !forceNew) {
                            List<WindowInfo> liveWindows = backend.listWindows(cancellation);
                            for (WindowInfo win : liveWindows) {
                                if (!win.windowId().isEmpty()) knownWindows.put(win.windowId(), win);
                            }
                            WindowInfo existing = DesktopAppMatcher.findBestWindow(liveWindows, target);
                            if (existing != null) {
                                if (settings.isBlockedSensitiveApp(
                                        existing.appName(), existing.processName(), existing.title())) {
                                    return new Result(false, "安全策略已拦截：目标应用属于敏感应用黑名单，禁止启动、聚焦或关闭。");
                                }
                                String focusResp = backend.manageApp("focus", existing.windowId(), cancellation);
                                String display = existing.appName().isBlank() ? target : existing.appName();
                                String reused = "已复用并激活正在运行的应用「"
                                        + display
                                        + "」(window_id="
                                        + existing.windowId()
                                        + ")，未重复启动新实例";
                                return new Result(
                                        true,
                                        focusResp == null || focusResp.isBlank() ? reused : reused + "\n" + focusResp);
                            }
                        }
                        String backendAction = ("launch".equals(action) && forceNew) ? "launch_new" : action;
                        String response = backend.manageApp(backendAction, target, cancellation);
                        return new Result(
                                true, response == null || response.isBlank() ? actionLabel + "已执行。" : response);
                    }
                });
    }

    private record TargetInfo(
            String windowId, String appName, String processName, String windowTitle, double scaleX, double scaleY) {}

    private TargetInfo resolveTarget(String snapshotId, String windowId) {
        SnapshotContext ctx = null;
        if (snapshotId != null && !snapshotId.isEmpty()) {
            ctx = snapshots.get(snapshotId);
        }
        if (ctx == null && windowId != null && !windowId.isEmpty()) {
            ctx = latestByWindow.get(windowId);
        }
        if (ctx == null && (windowId == null || windowId.isEmpty())) {
            ctx = latestSnapshot;
        }
        String effectiveWinId =
                (windowId != null && !windowId.isEmpty()) ? windowId : (ctx != null ? ctx.windowId() : "");
        WindowInfo known = effectiveWinId.isEmpty() ? null : knownWindows.get(effectiveWinId);
        String appName =
                ctx != null && !ctx.appName().isEmpty() ? ctx.appName() : (known != null ? known.appName() : "");
        String processName = known != null ? known.processName() : "";
        String windowTitle =
                ctx != null && !ctx.windowTitle().isEmpty() ? ctx.windowTitle() : (known != null ? known.title() : "");
        double scaleX = ctx != null ? ctx.scaleX() : 1.0;
        double scaleY = ctx != null ? ctx.scaleY() : 1.0;
        return new TargetInfo(effectiveWinId, appName, processName, windowTitle, scaleX, scaleY);
    }

    private static DeliveryMode parseDeliveryMode(JsonNode args, DesktopControlSettings settings) {
        String raw = textOrEmpty(args, "delivery_mode");
        if (raw.isEmpty()) {
            raw = settings != null ? settings.defaultDeliveryMode() : DesktopControlSettings.DELIVERY_BACKGROUND;
        }
        if ("FOREGROUND".equalsIgnoreCase(raw)) return DeliveryMode.FOREGROUND;
        if ("BACKGROUND".equalsIgnoreCase(raw)) return DeliveryMode.BACKGROUND;
        throw new HarnessException("INVALID", "delivery_mode 仅支持 BACKGROUND 或 FOREGROUND");
    }

    private static int scaleCoord(int value, double scale) {
        return (int) Math.round(value * scale);
    }

    private static List<ToolDefinition> desktopDefinitions(boolean includeWrites) {
        var list = new ArrayList<ToolDefinition>(7);
        list.add(new ToolDefinition(
                TOOL_WINDOWS,
                "List open top-level desktop windows with window_id, app name, title, and bounds. "
                        + "Sensitive password managers are automatically hidden.",
                Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));
        list.add(new ToolDefinition(
                TOOL_OBSERVE,
                "Observe a desktop window (or the active desktop) by capturing its accessibility tree (with "
                        + "element_token values) and optional screenshot. Returns snapshot_id for coordinate scaling.",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "window_id",
                                Map.of("type", "string", "description", "Target window_id from desktop_windows"),
                                "include_tree",
                                Map.of("type", "boolean", "description", "Include accessibility tree (default true)"),
                                "include_screenshot",
                                Map.of("type", "boolean", "description", "Include screenshot image (default true)")),
                        "additionalProperties",
                        false)));
        if (!includeWrites) {
            return List.copyOf(list);
        }
        list.add(new ToolDefinition(
                TOOL_CLICK,
                "Click a UI element on the desktop. Prefer element_token from desktop_observe over raw (x, y) "
                        + "screenshot coordinates. Defaults to non-intrusive BACKGROUND delivery.",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "window_id",
                                Map.of("type", "string"),
                                "snapshot_id",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "snapshot_id from desktop_observe for (x, y) scaling"),
                                "element_token",
                                Map.of("type", "string", "description", "Preferred accessibility element token"),
                                "x",
                                Map.of("type", "integer", "description", "X coordinate on the observed screenshot"),
                                "y",
                                Map.of("type", "integer", "description", "Y coordinate on the observed screenshot"),
                                "button",
                                Map.of("type", "string", "enum", List.of("left", "right", "middle")),
                                "clicks",
                                Map.of("type", "integer", "minimum", 1, "maximum", 3),
                                "delivery_mode",
                                Map.of("type", "string", "enum", List.of("BACKGROUND", "FOREGROUND"))),
                        "additionalProperties",
                        false)));
        list.add(new ToolDefinition(
                TOOL_TYPE,
                "Type text into a targeted UI element or desktop window. Prefer specifying element_token.",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "window_id",
                                Map.of("type", "string"),
                                "snapshot_id",
                                Map.of("type", "string"),
                                "element_token",
                                Map.of("type", "string"),
                                "text",
                                Map.of("type", "string", "maxLength", MAX_TYPE_CHARS),
                                "clear_first",
                                Map.of("type", "boolean"),
                                "delivery_mode",
                                Map.of("type", "string", "enum", List.of("BACKGROUND", "FOREGROUND"))),
                        "required",
                        List.of("text"),
                        "additionalProperties",
                        false)));
        list.add(new ToolDefinition(
                TOOL_KEY,
                "Press a key or keyboard shortcut combination (e.g. [\"Enter\"] or [\"Ctrl\", \"C\"]) on a window.",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "window_id",
                                Map.of("type", "string"),
                                "snapshot_id",
                                Map.of("type", "string"),
                                "keys",
                                Map.of(
                                        "type",
                                        "array",
                                        "minItems",
                                        1,
                                        "maxItems",
                                        6,
                                        "items",
                                        Map.of("type", "string", "maxLength", 32)),
                                "delivery_mode",
                                Map.of("type", "string", "enum", List.of("BACKGROUND", "FOREGROUND"))),
                        "required",
                        List.of("keys"),
                        "additionalProperties",
                        false)));
        list.add(new ToolDefinition(
                TOOL_SCROLL,
                "Scroll or drag starting at screenshot coordinates (x, y) by (delta_x, delta_y).",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "window_id",
                                Map.of("type", "string"),
                                "snapshot_id",
                                Map.of("type", "string"),
                                "x",
                                Map.of("type", "integer"),
                                "y",
                                Map.of("type", "integer"),
                                "delta_x",
                                Map.of("type", "integer"),
                                "delta_y",
                                Map.of("type", "integer"),
                                "drag",
                                Map.of("type", "boolean"),
                                "delivery_mode",
                                Map.of("type", "string", "enum", List.of("BACKGROUND", "FOREGROUND"))),
                        "required",
                        List.of("x", "y"),
                        "additionalProperties",
                        false)));
        list.add(new ToolDefinition(
                TOOL_APP,
                "Launch, focus, close, or kill a desktop application or window. ALWAYS call desktop_windows first "
                        + "and prefer action=\"focus\" to reuse an already-running app (e.g. WeChat/微信, QQ, Feishu, "
                        + "DingTalk, Chrome). action=\"launch\" automatically reuses and focuses an already-running "
                        + "instance unless force_new=true is explicitly passed.",
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "action",
                                Map.of("type", "string", "enum", List.of("launch", "focus", "close", "kill")),
                                "target",
                                Map.of(
                                        "type",
                                        "string",
                                        "maxLength",
                                        256,
                                        "description",
                                        "Window ID from desktop_windows or application name (e.g. WeChat, 微信, Chrome)"),
                                "force_new",
                                Map.of(
                                        "type",
                                        "boolean",
                                        "description",
                                        "Only for action=\"launch\": set true to start a new instance even if already running (default false).")),
                        "required",
                        List.of("action", "target"),
                        "additionalProperties",
                        false)));
        return List.copyOf(list);
    }

    private static List<String> fieldNames(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String textOrEmpty(JsonNode args, String field) {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) return "";
        if (!node.isTextual()) throw new HarnessException("INVALID", field + " 必须为字符串");
        return node.asText().strip();
    }

    private static String textOrDefault(JsonNode args, String field, String fallback) {
        String value = textOrEmpty(args, field);
        return value.isEmpty() ? fallback : value;
    }

    private static boolean boolOrDefault(JsonNode args, String field, boolean fallback) {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) return fallback;
        if (!node.isBoolean()) throw new HarnessException("INVALID", field + " 必须为布尔值");
        return node.asBoolean();
    }

    private static Integer optionalInt(JsonNode args, String field) {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isIntegralNumber()) throw new HarnessException("INVALID", field + " 必须为整数");
        return node.asInt();
    }

    private static int intOrDefault(JsonNode args, String field, int fallback) {
        Integer value = optionalInt(args, field);
        return value == null ? fallback : value;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
