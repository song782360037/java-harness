package dev.javaharness.server.service;

import dev.javaharness.adapters.browser.ActiveBrowserTracker;
import dev.javaharness.adapters.browser.ActiveBrowserTracker.ActiveBrowserState;
import dev.javaharness.adapters.browser.BrowserApprovalService;
import dev.javaharness.adapters.browser.BrowserControlSettings;
import dev.javaharness.adapters.browser.BrowserControlStore;
import dev.javaharness.adapters.browser.BrowserControlStore.BrowserApproval;
import dev.javaharness.adapters.browser.BrowserControlStore.BrowserToolImage;
import dev.javaharness.adapters.browser.BrowserWorkspaceTools;
import dev.javaharness.adapters.browser.ElectronBrowserBackend;
import dev.javaharness.spi.browser.BrowserBackend;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.workspace.WorkspaceTools;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 内置浏览器协调服务：
 * - 管理单例设置、健康状态、活动追踪、人工接管恢复与急停中断；
 * - 为所有场景（主工作台、Bot、流水线、自动化）按宽松策略装配 8 个内置浏览器工具；
 * - 仅当桌面端内置浏览器桥接已连接（或注入了自定义 BrowserBackend）且配置启用时挂载工具，
 *   纯 JAR 无桌面壳模式下零上下文开销并优雅降级。
 */
public final class BrowserControlService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(BrowserControlService.class);

    public record HealthView(boolean available, String mode, String message) {
        static HealthView from(BrowserBackend.Health health) {
            return new HealthView(health.available(), health.mode(), health.message());
        }
    }

    public record StatusView(BrowserControlSettings settings, HealthView health, ActiveBrowserState activeControl) {}

    public record InterruptResult(List<String> stoppedRunIds, int interruptedTabs) {}

    private static final String BROWSER_INSTRUCTIONS = """
            工作台右侧内置浏览器已启用，提供 8 个浏览器工具（browser_tabs / browser_navigate / browser_snapshot / browser_screenshot / browser_act / browser_eval / browser_console_network / browser_handoff）：
            - 需要查看网页、在线检索交互、预览本地 HTML（支持 file:// 与 localhost 开发服务）或验证前端页面时，直接使用内置浏览器工具，无需拉起外部桌面浏览器；
            - 优先用 browser_snapshot 获取低 Token 的结构化页面树与 @eN 短引用，连续填表/点击/等待尽量合并到一次 browser_act 的 steps 数组中，仅在需要查看视觉布局时调用 browser_screenshot；
            - 遇到需要登录、扫码、验证码、支付或人工确认的步骤时，调用 browser_handoff 请用户在右侧分屏协助；若用户已接管标签页（USER_TOOK_OVER）或拒绝审批，立即停止重试并如实汇报；
            - 多步骤复杂网页任务可委派给内置 browser 子智能体（agent=browser）隔离上下文。
            """;

    private final BrowserControlStore store;
    private final BrowserApprovalService approvals;
    private final BrowserBackend backend;
    private final ActiveBrowserTracker activeTracker;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final AgentEngine engine;

    public BrowserControlService(
            BrowserControlStore store,
            BrowserApprovalService approvals,
            BrowserBackend backend,
            ActiveBrowserTracker activeTracker,
            SessionStore sessions,
            TransactionTemplate tx,
            AgentEngine engine) {
        this.store = store;
        this.approvals = approvals;
        this.backend = backend;
        this.activeTracker = activeTracker;
        this.sessions = sessions;
        this.tx = tx;
        this.engine = engine;
        synchronized (sessions) {
            tx.executeWithoutResult(ignored -> store.ensureSettings());
        }
    }

    public BrowserControlSettings currentSettings() {
        return store.ensureSettings();
    }

    public int keepRecentScreenshots() {
        return currentSettings().keepRecentScreenshots();
    }

    public StatusView status() {
        BrowserControlSettings settings = store.ensureSettings();
        BrowserBackend.Health health;
        try {
            health = backend.checkHealth(ModelProvider.Cancellation.NONE);
        } catch (Exception error) {
            health = new BrowserBackend.Health(false, "ERROR", "内置浏览器状态检查失败");
        }
        return new StatusView(settings, HealthView.from(health), activeTracker.current());
    }

    public StatusView updateSettings(BrowserControlSettings requested) {
        BrowserControlSettings saved;
        synchronized (sessions) {
            saved = tx.execute(ignored -> store.saveSettings(requested));
        }
        if (!saved.enabled()) {
            try {
                backend.interruptActive("");
            } catch (RuntimeException error) {
                log.debug("Failed to interrupt embedded browser after disabling", error);
            }
        }
        return status();
    }

    /** 开发模式下允许 Electron 主进程启动后注册回环桥接地址。 */
    public StatusView registerHost(String bridgeUrl, String bridgeToken) {
        if (backend instanceof ElectronBrowserBackend electronBackend) {
            electronBackend.registerHost(bridgeUrl, bridgeToken);
        }
        return status();
    }

    public boolean resolveHandoff(String handoffId, boolean resumed, String note) {
        return backend.resolveHandoff(handoffId, resumed, note);
    }

    public void clearBrowsingData() throws Exception {
        backend.clearBrowsingData();
    }

    public InterruptResult interruptAll() {
        var affected = new LinkedHashSet<String>();
        affected.addAll(activeTracker.activeRunIds());
        affected.addAll(approvals.cancelAllActiveForEmergencyStop());
        int tabs = 0;
        try {
            tabs = backend.interruptActive("");
        } catch (RuntimeException error) {
            log.warn("Browser backend interruptActive failed", error);
        }
        var stopped = new ArrayList<String>();
        for (String runId : affected) {
            if (runId == null || runId.isBlank()) continue;
            try {
                engine.cancel(runId);
                stopped.add(runId);
            } catch (RuntimeException error) {
                log.debug("Could not cancel run {} during browser interrupt: {}", runId, error.getMessage());
                stopped.add(runId);
            }
        }
        return new InterruptResult(List.copyOf(stopped), tabs);
    }

    public List<BrowserApproval> listApprovals(String runId) {
        return approvals.list(runId);
    }

    public BrowserApproval decideApproval(String id, boolean approved, String scope) {
        return approvals.decide(id, approved, scope);
    }

    public BrowserToolImage getToolImage(String runId, String imageId) {
        synchronized (sessions) {
            return store.findToolImageForRun(runId, imageId);
        }
    }

    public RunExtension decorateRun(Session session, RunExtension existing) {
        BrowserControlSettings captured = store.ensureSettings();
        if (!captured.enabled() || !isBackendAttached()) {
            return existing;
        }
        return new RunExtension() {
            @Override
            public String snapshot() {
                return existing.snapshot();
            }

            @Override
            public String instructions() {
                String base = existing.instructions();
                return base == null || base.isBlank() ? BROWSER_INSTRUCTIONS : base + "\n\n" + BROWSER_INSTRUCTIONS;
            }

            @Override
            public void submitted(String runId) {
                existing.submitted(runId);
            }

            @Override
            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools baseTools = existing.open(runId, local, cancellation);
                return new BrowserWorkspaceTools(
                        baseTools, backend, approvals, store, activeTracker, store::ensureSettings, session.id());
            }

            @Override
            public String context(TokenCounter counter, int maxTokens) {
                return existing.context(counter, maxTokens);
            }

            @Override
            public void settled(Run run) {
                existing.settled(run);
            }

            @Override
            public boolean allowSubagents() {
                return existing.allowSubagents();
            }

            @Override
            public boolean useDefaultGuidance() {
                return existing.useDefaultGuidance();
            }

            @Override
            public int keepRecentToolImageSteps() {
                int base = existing.keepRecentToolImageSteps();
                int browserKeep = captured.keepRecentScreenshots();
                return base >= 0 ? Math.max(base, browserKeep) : browserKeep;
            }

            @Override
            public void close() {
                existing.close();
            }
        };
    }

    private boolean isBackendAttached() {
        if (backend instanceof ElectronBrowserBackend electronBackend) {
            return electronBackend.isHostConfigured();
        }
        return true;
    }

    @PreDestroy
    @Override
    public void close() {
        try {
            backend.close();
        } catch (RuntimeException error) {
            log.warn("Error closing embedded browser backend", error);
        }
    }
}
