package dev.javaharness.adapters.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.browser.BrowserBackend;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 基于 JDK 21 HttpClient 的 Electron 内置浏览器后端实现：
 * 通过本机回环 HTTP JSON-RPC（带一次性 Bearer 令牌）直接驱动 Electron 主进程中的 WebContentsView + CDP。
 */
public final class ElectronBrowserBackend implements BrowserBackend {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private record Endpoint(String baseUrl, String token) {
        boolean configured() {
            return baseUrl != null && !baseUrl.isBlank() && token != null && !token.isBlank();
        }
    }

    private final HttpClient http;
    private volatile Endpoint endpoint;

    public ElectronBrowserBackend(String bridgeUrl, String bridgeToken) {
        this.http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        this.endpoint = new Endpoint(normalizeBaseUrl(bridgeUrl), bridgeToken == null ? "" : bridgeToken.strip());
    }

    /** 开发模式下允许 Electron 桌面壳在后端启动后再动态注册回环桥接地址与令牌。 */
    public void registerHost(String bridgeUrl, String bridgeToken) {
        String normalized = normalizeBaseUrl(bridgeUrl);
        if (!normalized.isBlank()) {
            URI uri = URI.create(normalized);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            if (!"127.0.0.1".equals(host) && !"localhost".equals(host) && !"::1".equals(host)) {
                throw new HarnessException("INVALID", "浏览器桥接地址必须指向本机回环地址");
            }
        }
        this.endpoint = new Endpoint(normalized, bridgeToken == null ? "" : bridgeToken.strip());
    }

    public boolean isHostConfigured() {
        return endpoint.configured();
    }

    @Override
    public Health checkHealth(ModelProvider.Cancellation cancellation) {
        Endpoint current = endpoint;
        if (!current.configured()) {
            return new Health(false, "STANDALONE", "当前未连接桌面端内置浏览器；请通过 Java Harness 桌面客户端启动。");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(current.baseUrl() + "/health"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer " + current.token())
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return new Health(true, "ELECTRON_EMBEDDED", "已连接桌面客户端内置浏览器（Electron Chromium + 原生 CDP）");
            }
            return new Health(false, "ELECTRON_EMBEDDED", "内置浏览器桥接探活失败（HTTP " + response.statusCode() + "）");
        } catch (Exception error) {
            return new Health(false, "ELECTRON_EMBEDDED", "无法连接桌面客户端内置浏览器：" + safeMessage(error));
        }
    }

    @Override
    public TabsView listTabs(ModelProvider.Cancellation cancellation) throws Exception {
        JsonNode data = rpc("tabs.list", Map.of(), DEFAULT_REQUEST_TIMEOUT, cancellation);
        var tabs = new ArrayList<TabInfo>();
        for (JsonNode item : data.path("tabs")) {
            tabs.add(parseTab(item));
        }
        return new TabsView(data.path("activeTabId").asText(""), tabs);
    }

    @Override
    public TabInfo openTab(String url, String sessionId, boolean activate, ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        params.put("url", url == null ? "" : url);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("activate", activate);
        params.put("actor", "ai");
        return parseTab(rpc("tabs.open", params, DEFAULT_REQUEST_TIMEOUT, cancellation));
    }

    @Override
    public TabInfo focusTab(String tabId, boolean openPanel, ModelProvider.Cancellation cancellation) throws Exception {
        var params = new LinkedHashMap<String, Object>();
        params.put("tabId", tabId);
        params.put("openPanel", openPanel);
        return parseTab(rpc("tabs.focus", params, DEFAULT_REQUEST_TIMEOUT, cancellation));
    }

    @Override
    public String closeTab(String tabId, ModelProvider.Cancellation cancellation) throws Exception {
        var params = new LinkedHashMap<String, Object>();
        params.put("tabId", tabId);
        params.put("actor", "ai");
        JsonNode data = rpc("tabs.close", params, DEFAULT_REQUEST_TIMEOUT, cancellation);
        return data.path("closed").asText(tabId);
    }

    @Override
    public SnapshotResult navigate(
            String tabId,
            String sessionId,
            String runId,
            String action,
            String url,
            boolean includeSnapshot,
            boolean interactiveOnly,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("runId", runId == null ? "" : runId);
        params.put("action", action == null || action.isBlank() ? "goto" : action);
        if (url != null && !url.isBlank()) params.put("url", url);
        params.put("includeSnapshot", includeSnapshot);
        params.put("interactiveOnly", interactiveOnly);
        JsonNode data = rpc("navigate", params, Duration.ofSeconds(35), cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        JsonNode snap = data.path("snapshot");
        return snap.isObject() ? parseSnapshot(tab, snap) : emptySnapshot(tab);
    }

    @Override
    public SnapshotResult snapshot(
            String tabId,
            String sessionId,
            boolean interactiveOnly,
            String rootRef,
            int maxChars,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("interactiveOnly", interactiveOnly);
        if (rootRef != null && !rootRef.isBlank()) params.put("rootRef", rootRef);
        params.put("maxChars", maxChars);
        JsonNode data = rpc("snapshot", params, DEFAULT_REQUEST_TIMEOUT, cancellation);
        return parseSnapshot(parseTab(data.path("tab")), data);
    }

    @Override
    public ScreenshotResult screenshot(
            String tabId,
            String sessionId,
            String ref,
            String selector,
            int maxEdge,
            boolean fullPage,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        if (ref != null && !ref.isBlank()) params.put("ref", ref);
        if (selector != null && !selector.isBlank()) params.put("selector", selector);
        params.put("maxEdge", maxEdge);
        params.put("fullPage", fullPage);
        JsonNode data = rpc("screenshot", params, DEFAULT_REQUEST_TIMEOUT, cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        String base64 = data.path("base64").asText("");
        String mediaType = data.path("mediaType").asText("image/png");
        ModelImage image = base64.isEmpty() ? null : new ModelImage("browser-screenshot.png", mediaType, base64);
        return new ScreenshotResult(
                tab,
                data.path("url").asText(tab.url()),
                data.path("title").asText(tab.title()),
                data.path("width").asInt(0),
                data.path("height").asInt(0),
                image);
    }

    @Override
    public ActionResult act(
            String tabId,
            String sessionId,
            String runId,
            List<Map<String, Object>> steps,
            boolean includeSnapshot,
            boolean interactiveOnly,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("runId", runId == null ? "" : runId);
        params.put("steps", steps);
        params.put("includeSnapshot", includeSnapshot);
        params.put("interactiveOnly", interactiveOnly);
        JsonNode data = rpc("act", params, Duration.ofSeconds(45), cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        var outcomes = new ArrayList<StepOutcome>();
        for (JsonNode item : data.path("results")) {
            outcomes.add(new StepOutcome(
                    item.path("index").asInt(0),
                    item.path("action").asText(""),
                    item.path("ok").asBoolean(false),
                    item.path("code").asText(""),
                    item.path("ok").asBoolean(false)
                            ? item.path("detail").asText("")
                            : item.path("error").asText("")));
        }
        SnapshotResult snap = data.path("snapshot").isObject() ? parseSnapshot(tab, data.path("snapshot")) : null;
        return new ActionResult(
                tab,
                data.path("ok").asBoolean(false),
                data.path("completedSteps").asInt(0),
                data.path("totalSteps").asInt(steps.size()),
                outcomes,
                data.path("url").asText(tab.url()),
                data.path("title").asText(tab.title()),
                snap);
    }

    @Override
    public EvalResult evalScript(
            String tabId, String sessionId, String expression, int timeoutMs, ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("expression", expression);
        params.put("timeoutMs", timeoutMs);
        JsonNode data = rpc("eval", params, Duration.ofSeconds(20), cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        return new EvalResult(
                tab,
                data.path("url").asText(tab.url()),
                data.path("output").asText(""),
                data.path("truncated").asBoolean(false));
    }

    @Override
    public ConsoleNetworkResult consoleNetwork(
            String tabId,
            String sessionId,
            int limit,
            boolean onlyErrors,
            boolean clear,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("limit", limit);
        params.put("onlyErrors", onlyErrors);
        params.put("clear", clear);
        JsonNode data = rpc("consoleNetwork", params, DEFAULT_REQUEST_TIMEOUT, cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        var consoleLines = new ArrayList<String>();
        for (JsonNode entry : data.path("console")) {
            String level = entry.path("level").asText("log").toUpperCase();
            String text = entry.path("text").asText("");
            String url = entry.path("url").asText("");
            consoleLines.add("[" + level + "] " + text + (url.isBlank() ? "" : " (" + url + ")"));
        }
        var networkLines = new ArrayList<String>();
        for (JsonNode entry : data.path("network")) {
            String method = entry.path("method").asText("GET");
            String url = entry.path("url").asText("");
            int status = entry.path("status").asInt(0);
            String err = entry.path("errorText").asText("");
            long ms = entry.path("durationMs").asLong(0);
            networkLines.add(method + " " + (status > 0 ? status : "ERR") + " " + url + " (" + ms + "ms"
                    + (err.isBlank() ? "" : ", " + err) + ")");
        }
        return new ConsoleNetworkResult(
                tab,
                data.path("url").asText(tab.url()),
                data.path("title").asText(tab.title()),
                data.path("pendingRequests").asInt(0),
                formatDialog(data.path("pendingDialog")),
                consoleLines,
                networkLines);
    }

    @Override
    public HandoffResult requestHandoff(
            String tabId,
            String sessionId,
            String runId,
            String reason,
            int timeoutMs,
            ModelProvider.Cancellation cancellation)
            throws Exception {
        var params = new LinkedHashMap<String, Object>();
        if (tabId != null && !tabId.isBlank()) params.put("tabId", tabId);
        params.put("sessionId", sessionId == null ? "" : sessionId);
        params.put("runId", runId == null ? "" : runId);
        params.put("reason", reason);
        params.put("timeoutMs", timeoutMs);
        Duration httpTimeout = Duration.ofMillis(Math.max(15_000L, Math.min(610_000L, timeoutMs + 5_000L)));
        JsonNode data = rpc("handoff.request", params, httpTimeout, cancellation);
        TabInfo tab = parseTab(data.path("tab"));
        SnapshotResult snap = data.path("snapshot").isObject() ? parseSnapshot(tab, data.path("snapshot")) : null;
        return new HandoffResult(
                tab,
                data.path("handoffId").asText(""),
                data.path("resumed").asBoolean(false),
                data.path("reason").asText(""),
                data.path("note").asText(""),
                snap);
    }

    @Override
    public boolean resolveHandoff(String handoffId, boolean resumed, String note) {
        if (!endpoint.configured()) return false;
        try {
            var params = new LinkedHashMap<String, Object>();
            params.put("handoffId", handoffId == null ? "" : handoffId);
            params.put("resumed", resumed);
            params.put("note", note == null ? "" : note);
            JsonNode data = rpc("handoff.resolve", params, Duration.ofSeconds(5), ModelProvider.Cancellation.NONE);
            return data.path("ok").asBoolean(false);
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public int interruptActive(String runId) {
        if (!endpoint.configured()) return 0;
        try {
            var params = new LinkedHashMap<String, Object>();
            if (runId != null && !runId.isBlank()) params.put("runId", runId);
            JsonNode data = rpc("interrupt", params, Duration.ofSeconds(5), ModelProvider.Cancellation.NONE);
            return data.path("interrupted").asInt(0);
        } catch (Exception ignored) {
            return 0;
        }
    }

    @Override
    public void clearBrowsingData() throws Exception {
        rpc("clearData", Map.of(), Duration.ofSeconds(10), ModelProvider.Cancellation.NONE);
    }

    @Override
    public void close() {
        // JDK HttpClient without custom executor needs no explicit shutdown on Java 21.
    }

    private JsonNode rpc(
            String method, Map<String, Object> params, Duration timeout, ModelProvider.Cancellation cancellation)
            throws Exception {
        Endpoint current = endpoint;
        if (!current.configured()) {
            throw new HarnessException("UNAVAILABLE", "当前未连接桌面端内置浏览器，请通过 Java Harness 桌面客户端使用内置浏览器功能。");
        }
        cancellation.check();
        String body = JSON.writeValueAsString(Map.of("method", method, "params", params));
        HttpRequest request = HttpRequest.newBuilder(URI.create(current.baseUrl() + "/rpc"))
                .timeout(timeout)
                .header("Authorization", "Bearer " + current.token())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            while (true) {
                cancellation.check();
                try {
                    response = future.get(150, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException ignored) {
                    // Continue polling cancellation until HTTP completes.
                }
            }
        } catch (InterruptedException error) {
            future.cancel(true);
            throw error;
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception ex)
                throw new HarnessException("BROWSER_ERROR", "内置浏览器通信失败：" + safeMessage(ex));
            throw new HarnessException("BROWSER_ERROR", "内置浏览器通信失败");
        }
        JsonNode parsed;
        try {
            parsed = JSON.readTree(response.body());
        } catch (Exception error) {
            throw new HarnessException("BROWSER_ERROR", "内置浏览器返回了无效响应（HTTP " + response.statusCode() + "）");
        }
        if (response.statusCode() >= 400 || !parsed.path("ok").asBoolean(false)) {
            String code = parsed.path("code").asText("BROWSER_ERROR");
            String message = parsed.path("error").asText("内置浏览器调用失败（HTTP " + response.statusCode() + "）");
            throw new HarnessException(code, message);
        }
        return parsed.path("data");
    }

    private static TabInfo parseTab(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new TabInfo("", "", "", false, false, false, "ai", "", "IDLE", "", "", "", "");
        }
        return new TabInfo(
                node.path("id").asText(""),
                node.path("title").asText(""),
                node.path("url").asText(""),
                node.path("loading").asBoolean(false),
                node.path("canGoBack").asBoolean(false),
                node.path("canGoForward").asBoolean(false),
                node.path("openedBy").asText("ai"),
                node.path("sessionId").asText(""),
                node.path("controlState").asText("IDLE"),
                node.path("activeRunId").asText(""),
                node.path("activeAction").asText(""),
                node.path("handoffId").asText(""),
                node.path("handoffReason").asText(""));
    }

    private static SnapshotResult parseSnapshot(TabInfo tab, JsonNode node) {
        JsonNode viewport = node.path("viewport");
        return new SnapshotResult(
                tab,
                node.path("snapshotId").asText(""),
                node.path("url").asText(tab.url()),
                node.path("title").asText(tab.title()),
                viewport.path("width").asInt(0),
                viewport.path("height").asInt(0),
                node.path("interactiveCount").asInt(0),
                node.path("truncated").asBoolean(false),
                node.path("tree").asText(""),
                formatDialog(node.path("pendingDialog")));
    }

    private static SnapshotResult emptySnapshot(TabInfo tab) {
        return new SnapshotResult(tab, "", tab.url(), tab.title(), 0, 0, 0, false, "", "");
    }

    private static String formatDialog(JsonNode dialog) {
        if (dialog == null || !dialog.isObject() || dialog.isEmpty()) return "";
        return dialog.path("type").asText("alert") + ": "
                + dialog.path("message").asText("");
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        return raw.strip().replaceAll("/+$", "");
    }

    private static String safeMessage(Throwable error) {
        return error == null || error.getMessage() == null || error.getMessage().isBlank()
                ? error == null ? "未知错误" : error.getClass().getSimpleName()
                : error.getMessage();
    }
}
