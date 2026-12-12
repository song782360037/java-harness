package dev.javaharness.adapters.browser;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.browser.BrowserBackend;
import dev.javaharness.spi.browser.BrowserBackend.ActionResult;
import dev.javaharness.spi.browser.BrowserBackend.ConsoleNetworkResult;
import dev.javaharness.spi.browser.BrowserBackend.EvalResult;
import dev.javaharness.spi.browser.BrowserBackend.HandoffResult;
import dev.javaharness.spi.browser.BrowserBackend.ScreenshotResult;
import dev.javaharness.spi.browser.BrowserBackend.SnapshotResult;
import dev.javaharness.spi.browser.BrowserBackend.StepOutcome;
import dev.javaharness.spi.browser.BrowserBackend.TabInfo;
import dev.javaharness.spi.browser.BrowserBackend.TabsView;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 内置浏览器 8 工具门面（Facade）：
 * - 暴露 browser_tabs / browser_navigate / browser_snapshot / browser_screenshot /
 *   browser_act / browser_eval / browser_console_network / browser_handoff；
 * - 放行 http / https / file 协议（含本地 HTML 预览与 localhost 调试），仅拦截内部危险协议；
 * - 常规操作宽松放行，仅对「敏感域名 / 文件上传 / browser_eval」按设置触发精准审批；
 * - 截图自动落库并附带 {@code [browser_image:<imageId>]} 标记，复用多模态工具截图通路。
 */
public final class BrowserWorkspaceTools implements WorkspaceTools {
    public static final String TOOL_TABS = "browser_tabs";
    public static final String TOOL_NAVIGATE = "browser_navigate";
    public static final String TOOL_SNAPSHOT = "browser_snapshot";
    public static final String TOOL_SCREENSHOT = "browser_screenshot";
    public static final String TOOL_ACT = "browser_act";
    public static final String TOOL_EVAL = "browser_eval";
    public static final String TOOL_CONSOLE_NETWORK = "browser_console_network";
    public static final String TOOL_HANDOFF = "browser_handoff";

    public static final Set<String> ALL_TOOLS = Set.of(
            TOOL_TABS,
            TOOL_NAVIGATE,
            TOOL_SNAPSHOT,
            TOOL_SCREENSHOT,
            TOOL_ACT,
            TOOL_EVAL,
            TOOL_CONSOLE_NETWORK,
            TOOL_HANDOFF);

    private static final Set<String> BLOCKED_SCHEMES =
            Set.of("chrome", "chrome-extension", "devtools", "javascript", "view-source", "vbscript");
    private static final TypeReference<List<Map<String, Object>>> MAP_LIST = new TypeReference<>() {};
    private static final int DEFAULT_SNAPSHOT_MAX_CHARS = 16_000;

    private final WorkspaceTools delegate;
    private final BrowserBackend backend;
    private final BrowserApprovalService approvals;
    private final BrowserControlStore store;
    private final ActiveBrowserTracker activeTracker;
    private final Supplier<BrowserControlSettings> settingsSupplier;
    private final String sessionId;
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public BrowserWorkspaceTools(
            WorkspaceTools delegate,
            BrowserBackend backend,
            BrowserApprovalService approvals,
            BrowserControlStore store,
            ActiveBrowserTracker activeTracker,
            Supplier<BrowserControlSettings> settingsSupplier,
            String sessionId) {
        this.delegate = delegate;
        this.backend = backend;
        this.approvals = approvals;
        this.store = store;
        this.activeTracker = activeTracker;
        this.settingsSupplier = settingsSupplier;
        this.sessionId = sessionId == null ? "" : sessionId;
    }

    @Override
    public String workspace() {
        return delegate.workspace();
    }

    @Override
    public List<ToolDefinition> definitions() {
        var existing = new ArrayList<>(delegate.definitions());
        var existingNames = new HashSet<String>();
        for (ToolDefinition def : existing) existingNames.add(def.name());
        for (ToolDefinition def : browserToolDefinitions()) {
            if (ToolDefinition.visibleCount(existing) >= 128) break;
            if (existingNames.add(def.name())) existing.add(def);
        }
        return List.copyOf(existing);
    }

    @Override
    public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        return execute("", call, cancellation);
    }

    @Override
    public Result execute(String runId, ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
        if (!ALL_TOOLS.contains(call.name())) {
            return delegate.execute(runId, call, cancellation);
        }
        BrowserControlSettings settings = settingsSupplier.get();
        if (!settings.enabled()) {
            return new Result(false, "内置浏览器当前已在设置中关闭，请先在「设置 → 内置浏览器」中启用。");
        }
        try {
            JsonNode args = parseArgs(call.arguments());
            if (args == null || !args.isObject()) return new Result(false, "工具参数必须是有效的 JSON 对象");
            return switch (call.name()) {
                case TOOL_TABS -> handleTabs(runId, call, args, settings, cancellation);
                case TOOL_NAVIGATE -> handleNavigate(runId, call, args, settings, cancellation);
                case TOOL_SNAPSHOT -> handleSnapshot(runId, call, args, settings, cancellation);
                case TOOL_SCREENSHOT -> handleScreenshot(runId, call, args, settings, cancellation);
                case TOOL_ACT -> handleAct(runId, call, args, settings, cancellation);
                case TOOL_EVAL -> handleEval(runId, call, args, settings, cancellation);
                case TOOL_CONSOLE_NETWORK -> handleConsoleNetwork(runId, call, args, settings, cancellation);
                case TOOL_HANDOFF -> handleHandoff(runId, call, args, cancellation);
                default -> new Result(false, "未知的内置浏览器工具：" + call.name());
            };
        } catch (HarnessException error) {
            return new Result(false, "[" + error.code() + "] " + error.getMessage());
        }
    }

    private Result handleTabs(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String action = text(args, "action", "list").toLowerCase(Locale.ROOT);
        if ("list".equals(action)) {
            TabsView view = backend.listTabs(cancellation);
            return new Result(true, formatTabs(view));
        }
        if ("open".equals(action)) {
            String url = text(args, "url", "about:blank");
            validateUrl(url);
            boolean activate = args.path("activate").asBoolean(true);
            String sensitiveDomain = matchSensitiveDomain(url, settings);
            if (sensitiveDomain != null && settings.requireApprovalForSensitiveDomains() && !runId.isBlank()) {
                return approvals.authorizeAndExecute(
                        runId,
                        call.id(),
                        TOOL_TABS,
                        url,
                        sensitiveDomain,
                        BrowserApprovalService.TRIGGER_SENSITIVE_DOMAIN,
                        "打开敏感域名标签页：" + url,
                        "目标网址命中敏感域名（" + sensitiveDomain + "），需人工确认后打开",
                        cancellation,
                        () -> formatOpenedTab(backend.openTab(url, sessionId, activate, cancellation)));
            }
            return formatOpenedTab(backend.openTab(url, sessionId, activate, cancellation));
        }
        if ("focus".equals(action)) {
            String tabId = requireText(args, "tab_id");
            boolean openPanel = args.path("open_panel").asBoolean(true);
            TabInfo tab = backend.focusTab(tabId, openPanel, cancellation);
            return new Result(true, "已切换到标签页 " + tab.id() + " · " + tab.title() + " (" + tab.url() + ")");
        }
        if ("close".equals(action)) {
            String tabId = requireText(args, "tab_id");
            String closed = backend.closeTab(tabId, cancellation);
            return new Result(true, "已关闭 AI 打开的标签页：" + closed);
        }
        return new Result(false, "browser_tabs 的 action 仅支持 list / open / focus / close");
    }

    private Result handleNavigate(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        String action = text(args, "action", "goto").toLowerCase(Locale.ROOT);
        String url = text(args, "url", "");
        boolean includeSnapshot = args.path("include_snapshot").asBoolean(true);
        boolean interactiveOnly = args.path("interactive_only").asBoolean(false);
        if ("goto".equals(action)) {
            if (url.isBlank()) return new Result(false, "action=goto 时必须提供 url 参数");
            validateUrl(url);
        }
        String sensitiveDomain = "goto".equals(action) ? matchSensitiveDomain(url, settings) : null;
        BrowserApprovalService.Operation op = () -> {
            try (AutoCloseable ignored = activeTracker.begin(
                    runId, sessionId, tabId, url, "导航：" + (url.isBlank() ? action : url), "AI_DRIVING")) {
                SnapshotResult snap = backend.navigate(
                        tabId, sessionId, runId, action, url, includeSnapshot, interactiveOnly, cancellation);
                return new Result(true, formatSnapshot("导航完成", snap));
            }
        };
        if (sensitiveDomain != null && settings.requireApprovalForSensitiveDomains() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_NAVIGATE,
                    url,
                    sensitiveDomain,
                    BrowserApprovalService.TRIGGER_SENSITIVE_DOMAIN,
                    "导航至敏感域名：" + url,
                    "目标网址命中敏感域名（" + sensitiveDomain + "），需人工确认后继续",
                    cancellation,
                    op);
        }
        return op.execute();
    }

    private Result handleSnapshot(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        boolean interactiveOnly = args.path("interactive_only").asBoolean(false);
        String rootRef = text(args, "root_ref", "");
        int maxChars = args.path("max_chars").asInt(DEFAULT_SNAPSHOT_MAX_CHARS);
        String currentUrl = currentTabUrlQuietly(tabId, cancellation);
        String sensitiveDomain = matchSensitiveDomain(currentUrl, settings);
        BrowserApprovalService.Operation op = () -> {
            SnapshotResult snap = backend.snapshot(tabId, sessionId, interactiveOnly, rootRef, maxChars, cancellation);
            return new Result(true, formatSnapshot("页面快照", snap));
        };
        if (sensitiveDomain != null && settings.requireApprovalForSensitiveDomains() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_SNAPSHOT,
                    currentUrl,
                    sensitiveDomain,
                    BrowserApprovalService.TRIGGER_SENSITIVE_DOMAIN,
                    "读取敏感域名页面快照：" + currentUrl,
                    "当前页面命中敏感域名（" + sensitiveDomain + "），需人工确认后读取",
                    cancellation,
                    op);
        }
        return op.execute();
    }

    private Result handleScreenshot(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        String ref = text(args, "ref", "");
        String selector = text(args, "selector", "");
        boolean fullPage = args.path("full_page").asBoolean(false);
        int maxEdge = settings.maxImageEdge();
        String currentUrl = currentTabUrlQuietly(tabId, cancellation);
        String sensitiveDomain = matchSensitiveDomain(currentUrl, settings);
        BrowserApprovalService.Operation op = () -> {
            ScreenshotResult shot =
                    backend.screenshot(tabId, sessionId, ref, selector, maxEdge, fullPage, cancellation);
            String marker = "";
            if (shot.image() != null && !shot.image().data().isEmpty() && !runId.isBlank()) {
                byte[] decoded = Base64.getDecoder().decode(shot.image().data());
                String imageId = store.saveToolImage(
                        runId, call.id(), shot.image().mediaType(), shot.width(), shot.height(), decoded);
                marker = "\n[browser_image:" + imageId + "]";
            }
            String text = "已截取内置浏览器画面\n"
                    + "tab_id: " + shot.tab().id() + "\n"
                    + "title: " + shot.title() + "\n"
                    + "url: " + shot.url() + "\n"
                    + "size: " + shot.width() + "x" + shot.height()
                    + marker;
            return shot.image() == null ? new Result(true, text) : new Result(true, text, List.of(shot.image()));
        };
        if (sensitiveDomain != null && settings.requireApprovalForSensitiveDomains() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_SCREENSHOT,
                    currentUrl,
                    sensitiveDomain,
                    BrowserApprovalService.TRIGGER_SENSITIVE_DOMAIN,
                    "截取敏感域名页面画面：" + currentUrl,
                    "当前页面命中敏感域名（" + sensitiveDomain + "），需人工确认后截图",
                    cancellation,
                    op);
        }
        return op.execute();
    }

    private Result handleAct(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        boolean includeSnapshot = args.path("include_snapshot").asBoolean(true);
        boolean interactiveOnly = args.path("interactive_only").asBoolean(false);
        List<Map<String, Object>> steps = parseSteps(args);
        if (steps.isEmpty()) return new Result(false, "browser_act 需要提供 action 或非空 steps 数组");
        boolean hasUpload =
                steps.stream().anyMatch(s -> "upload".equalsIgnoreCase(String.valueOf(s.getOrDefault("action", ""))));
        String currentUrl = currentTabUrlQuietly(tabId, cancellation);
        String sensitiveDomain = matchSensitiveDomain(currentUrl, settings);
        String summary = summarizeSteps(steps);

        BrowserApprovalService.Operation op = () -> {
            try (AutoCloseable ignored =
                    activeTracker.begin(runId, sessionId, tabId, currentUrl, summary, "AI_DRIVING")) {
                ActionResult res =
                        backend.act(tabId, sessionId, runId, steps, includeSnapshot, interactiveOnly, cancellation);
                return new Result(res.ok(), formatActionResult(res));
            }
        };

        if (hasUpload && settings.requireApprovalForUpload() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_ACT,
                    currentUrl,
                    extractHost(currentUrl),
                    BrowserApprovalService.TRIGGER_UPLOAD,
                    "在网页上传本地文件（" + summary + "）",
                    "包含本地文件上传动作，需人工确认后执行",
                    cancellation,
                    op);
        }
        if (sensitiveDomain != null && settings.requireApprovalForSensitiveDomains() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_ACT,
                    currentUrl,
                    sensitiveDomain,
                    BrowserApprovalService.TRIGGER_SENSITIVE_DOMAIN,
                    "在敏感域名执行交互（" + summary + "）",
                    "当前页面命中敏感域名（" + sensitiveDomain + "），需人工确认后交互",
                    cancellation,
                    op);
        }
        return op.execute();
    }

    private Result handleEval(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        String expression = requireText(args, "expression");
        int timeoutMs = args.path("timeout_ms").asInt(5000);
        String currentUrl = currentTabUrlQuietly(tabId, cancellation);
        String preview = expression.length() > 140 ? expression.substring(0, 140) + "…" : expression;
        BrowserApprovalService.Operation op = () -> {
            try (AutoCloseable ignored =
                    activeTracker.begin(runId, sessionId, tabId, currentUrl, "执行页面脚本", "AI_DRIVING")) {
                EvalResult res = backend.evalScript(tabId, sessionId, expression, timeoutMs, cancellation);
                return new Result(true, "tab_id: " + res.tab().id() + "\nurl: " + res.url() + "\n\n" + res.output());
            }
        };
        if (settings.requireApprovalForEval() && !runId.isBlank()) {
            return approvals.authorizeAndExecute(
                    runId,
                    call.id(),
                    TOOL_EVAL,
                    currentUrl,
                    extractHost(currentUrl),
                    BrowserApprovalService.TRIGGER_EVAL,
                    "执行页面 JS：" + preview,
                    "页面脚本执行（browser_eval）需人工确认后运行",
                    cancellation,
                    op);
        }
        return op.execute();
    }

    private Result handleConsoleNetwork(
            String runId,
            ToolCall call,
            JsonNode args,
            BrowserControlSettings settings,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        int limit = args.path("limit").asInt(40);
        boolean onlyErrors = args.path("only_errors").asBoolean(false);
        boolean clear = args.path("clear").asBoolean(false);
        ConsoleNetworkResult res = backend.consoleNetwork(tabId, sessionId, limit, onlyErrors, clear, cancellation);
        var out = new StringBuilder();
        out.append("tab_id: ")
                .append(res.tab().id())
                .append("\ntitle: ")
                .append(res.title())
                .append("\nurl: ")
                .append(res.url())
                .append("\npending_requests: ")
                .append(res.pendingRequests());
        if (!res.pendingDialog().isBlank()) {
            out.append("\npending_dialog: ").append(res.pendingDialog());
        }
        out.append("\n\n[Console (").append(res.consoleLines().size()).append(")]");
        if (res.consoleLines().isEmpty()) {
            out.append("\n(无)");
        } else {
            for (String line : res.consoleLines()) out.append("\n").append(line);
        }
        out.append("\n\n[Network (").append(res.networkLines().size()).append(")]");
        if (res.networkLines().isEmpty()) {
            out.append("\n(无)");
        } else {
            for (String line : res.networkLines()) out.append("\n").append(line);
        }
        return new Result(true, out.toString());
    }

    private Result handleHandoff(String runId, ToolCall call, JsonNode args, ModelProvider.Cancellation cancellation)
            throws Exception {
        String tabId = text(args, "tab_id", "");
        String reason = text(args, "reason", "请在右侧内置浏览器中完成所需操作（如登录、验证码或确认），完成后点击「我已完成，交还 AI」。");
        int timeoutMs = args.path("timeout_ms").asInt(300_000);
        String currentUrl = currentTabUrlQuietly(tabId, cancellation);
        try (AutoCloseable ignored =
                activeTracker.begin(runId, sessionId, tabId, currentUrl, "等待人工协助：" + reason, "WAITING_USER")) {
            HandoffResult res = backend.requestHandoff(tabId, sessionId, runId, reason, timeoutMs, cancellation);
            if (!res.resumed()) {
                return new Result(
                        false, "人工协助未继续（" + (res.reason().isBlank() ? "用户取消或超时" : res.reason()) + "）。请停止该步骤并向用户汇报。");
            }
            var out = new StringBuilder("用户已完成人工操作并交还浏览器控制权。");
            if (!res.note().isBlank()) out.append("\n用户备注：").append(res.note());
            if (res.snapshot() != null) {
                out.append("\n\n").append(formatSnapshot("交还后最新页面快照", res.snapshot()));
            }
            return new Result(true, out.toString());
        }
    }

    private String currentTabUrlQuietly(String tabId, ModelProvider.Cancellation cancellation) {
        try {
            TabsView view = backend.listTabs(cancellation);
            String target = (tabId == null || tabId.isBlank()) ? view.activeTabId() : tabId;
            for (TabInfo tab : view.tabs()) {
                if (tab.id().equals(target)) return tab.url();
            }
        } catch (Exception ignored) {
            // Best-effort URL lookup for approval/tracker metadata.
        }
        return "";
    }

    static void validateUrl(String rawUrl) {
        String trimmed = rawUrl == null ? "" : rawUrl.strip();
        if (trimmed.isEmpty() || "about:blank".equalsIgnoreCase(trimmed)) return;
        // 允许 Windows 绝对路径（将由 Electron 侧规范化为 file:///）以及无协议的域名/localhost。
        if (trimmed.matches("^[a-zA-Z]:[\\\\/].*")) return;
        if (trimmed.matches("^(localhost|127\\.0\\.0\\.1|\\[::1\\]|[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)*):\\d+(/.*)?$")) {
            return;
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String scheme = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
            if (BLOCKED_SCHEMES.contains(scheme)) {
                throw new HarnessException("BLOCKED_SCHEME", "不允许在内置浏览器中访问协议 " + scheme + ":");
            }
            if (!Set.of("http", "https", "file").contains(scheme)) {
                throw new HarnessException("BLOCKED_SCHEME", "仅允许访问 http / https / file 协议，拒绝：" + scheme + ":");
            }
        }
    }

    static String matchSensitiveDomain(String rawUrl, BrowserControlSettings settings) {
        if (rawUrl == null || rawUrl.isBlank() || settings == null) return null;
        String host = extractHost(rawUrl);
        if (host.isEmpty()) return null;
        for (String rule : settings.sensitiveDomains()) {
            if (rule == null || rule.isBlank()) continue;
            String normalizedRule = rule.strip().toLowerCase(Locale.ROOT);
            if (host.equals(normalizedRule) || host.endsWith("." + normalizedRule)) {
                return normalizedRule;
            }
        }
        return null;
    }

    static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        String candidate = rawUrl.strip();
        if (candidate.startsWith("file:") || candidate.equalsIgnoreCase("about:blank")) return "";
        if (!candidate.contains("://")) candidate = "https://" + candidate;
        try {
            String host = URI.create(candidate).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return "";
        }
    }

    private List<Map<String, Object>> parseSteps(JsonNode args) {
        if (args.has("steps") && args.get("steps").isArray()) {
            return json.convertValue(args.get("steps"), MAP_LIST);
        }
        if (args.has("action") && !args.get("action").asText("").isBlank()) {
            Map<String, Object> single = new LinkedHashMap<>();
            var fields = args.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (Set.of("tab_id", "include_snapshot", "interactive_only").contains(entry.getKey())) continue;
                single.put(entry.getKey(), json.convertValue(entry.getValue(), Object.class));
            }
            return List.of(single);
        }
        return List.of();
    }

    private static String summarizeSteps(List<Map<String, Object>> steps) {
        var parts = new ArrayList<String>();
        for (Map<String, Object> step : steps) {
            String action = String.valueOf(step.getOrDefault("action", "")).strip();
            Object ref = step.get("ref");
            parts.add(ref != null && !String.valueOf(ref).isBlank() ? action + "(" + ref + ")" : action);
        }
        return String.join(" → ", parts);
    }

    private static Result formatOpenedTab(TabInfo tab) {
        return new Result(true, "已打开新标签页 " + tab.id() + "\ntitle: " + tab.title() + "\nurl: " + tab.url());
    }

    private static String formatTabs(TabsView view) {
        if (view.tabs().isEmpty()) return "当前没有打开的内置浏览器标签页。";
        var out = new StringBuilder("active_tab_id: " + view.activeTabId() + "\n");
        for (TabInfo tab : view.tabs()) {
            out.append("- ")
                    .append(tab.id())
                    .append(tab.id().equals(view.activeTabId()) ? " [ACTIVE]" : "")
                    .append(" [")
                    .append(tab.openedBy())
                    .append("]")
                    .append(" [")
                    .append(tab.controlState())
                    .append("] ")
                    .append(tab.title())
                    .append(" | ")
                    .append(tab.url())
                    .append("\n");
        }
        return out.toString().stripTrailing();
    }

    private static String formatSnapshot(String heading, SnapshotResult snap) {
        var out = new StringBuilder(heading)
                .append("\ntab_id: ")
                .append(snap.tab() == null ? "" : snap.tab().id())
                .append("\nsnapshot_id: ")
                .append(snap.snapshotId())
                .append("\ntitle: ")
                .append(snap.title())
                .append("\nurl: ")
                .append(snap.url())
                .append("\nviewport: ")
                .append(snap.viewportWidth())
                .append("x")
                .append(snap.viewportHeight())
                .append(" | interactive: ")
                .append(snap.interactiveCount());
        if (snap.truncated()) out.append(" (已截断，可传 interactive_only=true 或 root_ref 聚焦)");
        if (!snap.pendingDialog().isBlank()) out.append("\npending_dialog: ").append(snap.pendingDialog());
        if (!snap.tree().isBlank()) out.append("\n\n").append(snap.tree());
        return out.toString();
    }

    private static String formatActionResult(ActionResult res) {
        var out = new StringBuilder();
        out.append(res.ok() ? "批量交互执行成功" : "交互提前中止")
                .append("（")
                .append(res.completedSteps())
                .append("/")
                .append(res.totalSteps())
                .append(" 步）")
                .append("\ntab_id: ")
                .append(res.tab() == null ? "" : res.tab().id())
                .append("\ntitle: ")
                .append(res.title())
                .append("\nurl: ")
                .append(res.url());
        for (StepOutcome step : res.steps()) {
            out.append("\n  #")
                    .append(step.index() + 1)
                    .append(" ")
                    .append(step.action())
                    .append(": ")
                    .append(step.ok() ? "OK - " + step.detail() : "FAIL [" + step.code() + "] " + step.detail());
        }
        if (res.snapshot() != null) {
            out.append("\n\n").append(formatSnapshot("操作后最新页面快照", res.snapshot()));
        }
        return out.toString();
    }

    private JsonNode parseArgs(String raw) {
        if (raw == null || raw.isBlank()) throw new HarnessException("INVALID", "工具参数不能为空");
        try {
            return json.readTree(raw);
        } catch (Exception error) {
            throw new HarnessException("INVALID", "工具参数必须是有效的 JSON 对象");
        }
    }

    private static String text(JsonNode args, String field, String fallback) {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) return fallback;
        String value = node.asText("");
        return value.isBlank() ? fallback : value.strip();
    }

    private static String requireText(JsonNode args, String field) {
        String value = text(args, field, "");
        if (value.isEmpty()) throw new HarnessException("INVALID", "缺少必填参数：" + field);
        return value;
    }

    public static List<ToolDefinition> browserToolDefinitions() {
        return List.of(
                new ToolDefinition(
                        TOOL_TABS,
                        "管理工作台右侧内置浏览器的标签页（列出 list、新建 open、切换 focus、关闭 AI 打开的标签页 close）。允许 http/https/file 地址。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "action",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("list", "open", "focus", "close"),
                                                        "description",
                                                        "标签页动作"),
                                        "tab_id", Map.of("type", "string", "description", "目标标签页 ID（focus/close 必填）"),
                                        "url",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "open 时要打开的地址，支持 http/https/localhost/file"),
                                        "activate",
                                                Map.of("type", "boolean", "description", "open 时是否切换激活该标签页，默认 true"),
                                        "open_panel",
                                                Map.of("type", "boolean", "description", "focus 时是否展开右侧浏览器分屏，默认 true")),
                                "required",
                                List.of("action"),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_NAVIGATE,
                        "在内置浏览器中导航（goto/back/forward/reload），自动等待加载完成并默认附带结构化页面快照（带 @eN 元素引用）。支持 http/https/localhost 与本地 file:// HTML 预览。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID，默认复用当前/会话标签页"),
                                        "action",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "enum",
                                                        List.of("goto", "back", "forward", "reload"),
                                                        "description",
                                                        "导航动作，默认 goto"),
                                        "url",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "action=goto 时的目标 URL 或本地 HTML 文件路径"),
                                        "include_snapshot",
                                                Map.of("type", "boolean", "description", "导航后是否附带页面快照，默认 true"),
                                        "interactive_only",
                                                Map.of("type", "boolean", "description", "快照是否仅输出交互控件，默认 false")),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_SNAPSHOT,
                        "获取当前内置浏览器页面的低 Token 结构化页面树，为每个交互控件分配稳定短引用（@e1、@e2...）。优先使用本工具观测页面，仅在需要看视觉细节时再截图。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID"),
                                        "interactive_only",
                                                Map.of("type", "boolean", "description", "仅列出可交互控件与标题，默认 false"),
                                        "root_ref",
                                                Map.of("type", "string", "description", "可选子树根节点引用（如 @e5），用于局部放大查看"),
                                        "max_chars", Map.of("type", "integer", "description", "最大字符预算，默认 16000")),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_SCREENSHOT,
                        "截取内置浏览器当前视口或指定元素的 PNG 画面（支持多模态视觉理解并在时间线保留缩略图）。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID"),
                                        "ref", Map.of("type", "string", "description", "可选元素引用（如 @e3），仅截取该元素区域"),
                                        "selector", Map.of("type", "string", "description", "可选 CSS 选择器"),
                                        "full_page", Map.of("type", "boolean", "description", "是否截取超出视口的整页，默认 false")),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_ACT,
                        "在内置浏览器中执行单步或有序多步批量交互（最多 10 步），如填表→点击→等待→自动返回最新快照。支持的 action：click / hover / fill / type / press / select / scroll / wait / upload / dialog。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID"),
                                        "include_snapshot",
                                                Map.of("type", "boolean", "description", "执行完毕后是否自动附带最新页面快照，默认 true"),
                                        "interactive_only",
                                                Map.of("type", "boolean", "description", "附带快照是否仅保留交互控件，默认 false"),
                                        "steps",
                                                Map.of(
                                                        "type", "array",
                                                        "description", "有序交互步骤数组（最多 10 步），推荐把连续动作合并到一次调用",
                                                        "items",
                                                                Map.of(
                                                                        "type", "object",
                                                                        "properties",
                                                                                Map.ofEntries(
                                                                                        Map.entry(
                                                                                                "action",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "enum",
                                                                                                        List.of(
                                                                                                                "click",
                                                                                                                "hover",
                                                                                                                "fill",
                                                                                                                "type",
                                                                                                                "press",
                                                                                                                "select",
                                                                                                                "scroll",
                                                                                                                "wait",
                                                                                                                "upload",
                                                                                                                "dialog"))),
                                                                                        Map.entry(
                                                                                                "ref",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "description",
                                                                                                        "来自 browser_snapshot 的短引用（如 @e12）")),
                                                                                        Map.entry(
                                                                                                "selector",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "description",
                                                                                                        "备选 CSS 选择器")),
                                                                                        Map.entry(
                                                                                                "text",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "description",
                                                                                                        "fill/type 的文本、wait 等待出现的文字、或 dialog prompt 文本")),
                                                                                        Map.entry(
                                                                                                "value",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "description",
                                                                                                        "select 下拉选项的 value 或可见文本")),
                                                                                        Map.entry(
                                                                                                "key",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "description",
                                                                                                        "press 按键，如 Enter、Tab、Escape、Control+a")),
                                                                                        Map.entry(
                                                                                                "submit",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "boolean",
                                                                                                        "description",
                                                                                                        "fill/type 后是否追加按 Enter")),
                                                                                        Map.entry(
                                                                                                "direction",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "enum",
                                                                                                        List.of(
                                                                                                                "up",
                                                                                                                "down",
                                                                                                                "top",
                                                                                                                "bottom"))),
                                                                                        Map.entry(
                                                                                                "amount",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "integer",
                                                                                                        "description",
                                                                                                        "scroll 像素距离")),
                                                                                        Map.entry(
                                                                                                "ms",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "integer",
                                                                                                        "description",
                                                                                                        "wait 毫秒数（上限 10000）")),
                                                                                        Map.entry(
                                                                                                "state",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "enum",
                                                                                                        List.of(
                                                                                                                "visible",
                                                                                                                "hidden"))),
                                                                                        Map.entry(
                                                                                                "networkIdle",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "boolean")),
                                                                                        Map.entry(
                                                                                                "files",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "array",
                                                                                                        "items",
                                                                                                        Map.of(
                                                                                                                "type",
                                                                                                                "string"),
                                                                                                        "description",
                                                                                                        "upload 动作的本地绝对文件路径列表（会触发审批）")),
                                                                                        Map.entry(
                                                                                                "accept",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "boolean",
                                                                                                        "description",
                                                                                                        "dialog 动作是否确认，默认 true")),
                                                                                        Map.entry(
                                                                                                "button",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "string",
                                                                                                        "enum",
                                                                                                        List.of(
                                                                                                                "left",
                                                                                                                "right",
                                                                                                                "middle"))),
                                                                                        Map.entry(
                                                                                                "clickCount",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "integer")),
                                                                                        Map.entry(
                                                                                                "x",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "number")),
                                                                                        Map.entry(
                                                                                                "y",
                                                                                                Map.of(
                                                                                                        "type",
                                                                                                        "number"))),
                                                                        "required", List.of("action")))),
                                "required",
                                List.of("steps"),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_EVAL,
                        "在内置浏览器页面上下文执行受控 JavaScript 表达式以提取结构化数据（如表格/状态对象）。默认触发人工审批，单次超时 5 秒。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID"),
                                        "expression", Map.of("type", "string", "description", "要执行的 JS 表达式或语句体"),
                                        "timeout_ms", Map.of("type", "integer", "description", "执行超时毫秒数，默认 5000")),
                                "required",
                                List.of("expression"),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_CONSOLE_NETWORK,
                        "读取内置浏览器指定标签页最近的 Console 日志与 Network 请求记录，适合 Web 开发调试与前端报错排查。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "可选标签页 ID"),
                                        "limit", Map.of("type", "integer", "description", "每类最多返回条数，默认 40"),
                                        "only_errors",
                                                Map.of("type", "boolean", "description", "是否仅返回告警/报错及失败网络请求，默认 false"),
                                        "clear", Map.of("type", "boolean", "description", "读取后是否清空缓存日志，默认 false")),
                                "additionalProperties",
                                false)),
                new ToolDefinition(
                        TOOL_HANDOFF,
                        "当页面需要用户手动登录、扫码、处理验证码、支付或人工确认时调用。会自动展开右侧内置浏览器分屏并挂起等待用户点击「我已完成，交还 AI」。",
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of(
                                        "tab_id", Map.of("type", "string", "description", "需要人工协助的标签页 ID"),
                                        "reason", Map.of("type", "string", "description", "向用户清晰说明需要协助的具体操作"),
                                        "timeout_ms",
                                                Map.of("type", "integer", "description", "最长等待毫秒数，默认 300000（5 分钟）")),
                                "required",
                                List.of("reason"),
                                "additionalProperties",
                                false)));
    }
}
