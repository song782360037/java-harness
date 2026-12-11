package dev.javaharness.spi.browser;

import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import java.util.List;
import java.util.Map;

/**
 * 纯 JDK 的内置浏览器后端契约。
 * 桌面端通过 Electron WebContentsView + 原生 CDP 实现；纯 JAR 模式下优雅降级为不可用状态或外部 CDP 扩展。
 */
public interface BrowserBackend extends AutoCloseable {
    record Health(boolean available, String mode, String message) {
        public Health {
            mode = mode == null ? "" : mode;
            message = message == null ? "" : message;
        }
    }

    record TabInfo(
            String id,
            String title,
            String url,
            boolean loading,
            boolean canGoBack,
            boolean canGoForward,
            String openedBy,
            String sessionId,
            String controlState,
            String activeRunId,
            String activeAction,
            String handoffId,
            String handoffReason) {
        public TabInfo {
            id = id == null ? "" : id;
            title = title == null ? "" : title;
            url = url == null ? "" : url;
            openedBy = openedBy == null ? "ai" : openedBy;
            sessionId = sessionId == null ? "" : sessionId;
            controlState = controlState == null ? "IDLE" : controlState;
            activeRunId = activeRunId == null ? "" : activeRunId;
            activeAction = activeAction == null ? "" : activeAction;
            handoffId = handoffId == null ? "" : handoffId;
            handoffReason = handoffReason == null ? "" : handoffReason;
        }
    }

    record TabsView(String activeTabId, List<TabInfo> tabs) {
        public TabsView {
            activeTabId = activeTabId == null ? "" : activeTabId;
            tabs = tabs == null ? List.of() : List.copyOf(tabs);
        }
    }

    record SnapshotResult(
            TabInfo tab,
            String snapshotId,
            String url,
            String title,
            int viewportWidth,
            int viewportHeight,
            int interactiveCount,
            boolean truncated,
            String tree,
            String pendingDialog) {
        public SnapshotResult {
            snapshotId = snapshotId == null ? "" : snapshotId;
            url = url == null ? "" : url;
            title = title == null ? "" : title;
            tree = tree == null ? "" : tree;
            pendingDialog = pendingDialog == null ? "" : pendingDialog;
        }
    }

    record ScreenshotResult(TabInfo tab, String url, String title, int width, int height, ModelImage image) {
        public ScreenshotResult {
            url = url == null ? "" : url;
            title = title == null ? "" : title;
        }
    }

    record StepOutcome(int index, String action, boolean ok, String code, String detail) {
        public StepOutcome {
            action = action == null ? "" : action;
            code = code == null ? "" : code;
            detail = detail == null ? "" : detail;
        }
    }

    record ActionResult(
            TabInfo tab,
            boolean ok,
            int completedSteps,
            int totalSteps,
            List<StepOutcome> steps,
            String url,
            String title,
            SnapshotResult snapshot) {
        public ActionResult {
            steps = steps == null ? List.of() : List.copyOf(steps);
            url = url == null ? "" : url;
            title = title == null ? "" : title;
        }
    }

    record EvalResult(TabInfo tab, String url, String output, boolean truncated) {
        public EvalResult {
            url = url == null ? "" : url;
            output = output == null ? "" : output;
        }
    }

    record ConsoleNetworkResult(
            TabInfo tab,
            String url,
            String title,
            int pendingRequests,
            String pendingDialog,
            List<String> consoleLines,
            List<String> networkLines) {
        public ConsoleNetworkResult {
            url = url == null ? "" : url;
            title = title == null ? "" : title;
            pendingDialog = pendingDialog == null ? "" : pendingDialog;
            consoleLines = consoleLines == null ? List.of() : List.copyOf(consoleLines);
            networkLines = networkLines == null ? List.of() : List.copyOf(networkLines);
        }
    }

    record HandoffResult(
            TabInfo tab, String handoffId, boolean resumed, String reason, String note, SnapshotResult snapshot) {
        public HandoffResult {
            handoffId = handoffId == null ? "" : handoffId;
            reason = reason == null ? "" : reason;
            note = note == null ? "" : note;
        }
    }

    Health checkHealth(ModelProvider.Cancellation cancellation) throws Exception;

    TabsView listTabs(ModelProvider.Cancellation cancellation) throws Exception;

    TabInfo openTab(String url, String sessionId, boolean activate, ModelProvider.Cancellation cancellation)
            throws Exception;

    TabInfo focusTab(String tabId, boolean openPanel, ModelProvider.Cancellation cancellation) throws Exception;

    String closeTab(String tabId, ModelProvider.Cancellation cancellation) throws Exception;

    SnapshotResult navigate(
            String tabId,
            String sessionId,
            String runId,
            String action,
            String url,
            boolean includeSnapshot,
            boolean interactiveOnly,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    SnapshotResult snapshot(
            String tabId,
            String sessionId,
            boolean interactiveOnly,
            String rootRef,
            int maxChars,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    ScreenshotResult screenshot(
            String tabId,
            String sessionId,
            String ref,
            String selector,
            int maxEdge,
            boolean fullPage,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    ActionResult act(
            String tabId,
            String sessionId,
            String runId,
            List<Map<String, Object>> steps,
            boolean includeSnapshot,
            boolean interactiveOnly,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    EvalResult evalScript(
            String tabId, String sessionId, String expression, int timeoutMs, ModelProvider.Cancellation cancellation)
            throws Exception;

    ConsoleNetworkResult consoleNetwork(
            String tabId,
            String sessionId,
            int limit,
            boolean onlyErrors,
            boolean clear,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    HandoffResult requestHandoff(
            String tabId,
            String sessionId,
            String runId,
            String reason,
            int timeoutMs,
            ModelProvider.Cancellation cancellation)
            throws Exception;

    boolean resolveHandoff(String handoffId, boolean resumed, String note);

    int interruptActive(String runId);

    void clearBrowsingData() throws Exception;

    @Override
    void close();
}
