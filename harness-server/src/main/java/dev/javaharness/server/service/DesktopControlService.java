package dev.javaharness.server.service;

import dev.javaharness.adapters.desktop.ActiveControlTracker;
import dev.javaharness.adapters.desktop.ActiveControlTracker.ActiveControlState;
import dev.javaharness.adapters.desktop.CuaDriverBackend;
import dev.javaharness.adapters.desktop.CuaDriverManager;
import dev.javaharness.adapters.desktop.CuaDriverManager.DriverStatus;
import dev.javaharness.adapters.desktop.DesktopApprovalService;
import dev.javaharness.adapters.desktop.DesktopControlSettings;
import dev.javaharness.adapters.desktop.DesktopControlStore;
import dev.javaharness.adapters.desktop.DesktopControlStore.DesktopApproval;
import dev.javaharness.adapters.desktop.DesktopControlStore.DesktopToolImage;
import dev.javaharness.adapters.desktop.DesktopWorkspaceTools;
import dev.javaharness.spi.desktop.ComputerUseBackend;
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
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 本机跨平台桌面控制协调服务：
 * - 管理单例配置（乐观锁）、驱动安装/自检、活动状态跟踪与紧急停止；
 * - 为开启桌面控制的会话装配 7 工具门面与无人值守/局域网写操作隔离；
 * - 容器关闭时通过 {@link PreDestroy} 优雅回收 {@code cua-driver} 托管进程，杜绝僵尸进程。
 */
public final class DesktopControlService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DesktopControlService.class);

    public record HealthView(
            boolean available,
            String os,
            String sessionType,
            boolean accessibilityGranted,
            boolean screenCaptureGranted,
            String message,
            List<String> hints) {
        static HealthView from(ComputerUseBackend.Health health) {
            return new HealthView(
                    health.available(),
                    health.os(),
                    health.sessionType(),
                    health.accessibilityGranted(),
                    health.screenCaptureGranted(),
                    health.message(),
                    health.hints());
        }
    }

    public record StatusView(
            DesktopControlSettings settings,
            DriverStatus driver,
            HealthView health,
            ActiveControlState activeControl) {}

    public record EmergencyStopResult(List<String> stoppedRunIds, boolean driverInterrupted) {}

    private static final String DESKTOP_INSTRUCTIONS_FULL = """
            本机桌面控制已启用，提供 7 个桌面原子工具（desktop_windows / desktop_observe / desktop_click / desktop_type / desktop_key / desktop_scroll / desktop_app）：
            - 能用 CLI、代码工具或 API 完成的任务优先使用原工具，仅在必须操作本机图形界面应用时使用桌面工具；
            - 操作原生应用前先调用 desktop_windows 与 desktop_observe 获取控件树与截图；优先使用 element_token 而非像素坐标，必须使用坐标时务必携带 snapshot_id 以便按缩放比例还原；
            - 默认优先使用 BACKGROUND 后台投递避免抢占用户焦点；遇到 stale_element_token 时重新调用 desktop_observe 刷新；
            - 严禁尝试绕过敏感应用黑名单或被用户拒绝的审批；多步骤桌面操作可委派给内置 desktop 子智能体。
            """;

    private static final String DESKTOP_INSTRUCTIONS_READONLY = """
            本机桌面控制当前处于只读隔离模式（无人值守或局域网触发且未开启写权限）：仅提供 desktop_windows 与 desktop_observe 观测工具，禁止执行任何键鼠写操作或应用控制。
            """;

    private final DesktopControlStore store;
    private final DesktopApprovalService approvals;
    private final CuaDriverManager driverManager;
    private final ComputerUseBackend backend;
    private final ActiveControlTracker activeTracker;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final AgentEngine engine;
    private final UnattendedSubmissions unattended;

    private volatile ComputerUseBackend.Health cachedHealth;
    private volatile Runnable emergencyStopHook;

    public void onEmergencyStop(Runnable hook) {
        this.emergencyStopHook = hook;
    }

    public DesktopControlService(
            DesktopControlStore store,
            DesktopApprovalService approvals,
            CuaDriverManager driverManager,
            ComputerUseBackend backend,
            ActiveControlTracker activeTracker,
            SessionStore sessions,
            TransactionTemplate tx,
            AgentEngine engine,
            UnattendedSubmissions unattended) {
        this.store = store;
        this.approvals = approvals;
        this.driverManager = driverManager;
        this.backend = backend;
        this.activeTracker = activeTracker;
        this.sessions = sessions;
        this.tx = tx;
        this.engine = engine;
        this.unattended = unattended;
        synchronized (sessions) {
            tx.executeWithoutResult(ignored -> store.ensureSettings());
        }
    }

    public DesktopControlSettings currentSettings() {
        return store.ensureSettings();
    }

    public int keepRecentScreenshots() {
        return currentSettings().keepRecentScreenshots();
    }

    /** 轻量状态查询（不触发外部驱动子进程探活，适合高频轮询）。 */
    public StatusView status() {
        DesktopControlSettings settings = store.ensureSettings();
        DriverStatus driver = driverManager.status(settings);
        ComputerUseBackend.Health health = cachedHealth;
        if (health == null) {
            health = CuaDriverBackend.passiveHealth(driver.installed(), driver.version());
        }
        return new StatusView(settings, driver, HealthView.from(health), activeTracker.current());
    }

    public StatusView updateSettings(DesktopControlSettings requested) {
        DesktopControlSettings previous = store.ensureSettings();
        DesktopControlSettings saved;
        synchronized (sessions) {
            saved = tx.execute(ignored -> store.saveSettings(requested));
        }
        boolean driverChanged = !Objects.equals(previous.driverMode(), saved.driverMode())
                || !Objects.equals(previous.customDriverPath(), saved.customDriverPath());
        if (driverChanged || !saved.enabled()) {
            cachedHealth = null;
            if (!saved.enabled() || driverChanged) {
                try {
                    backend.interruptActive();
                } catch (RuntimeException error) {
                    log.debug("Failed to reset desktop driver after settings change", error);
                }
            }
        }
        return status();
    }

    /** 非阻塞触发后台驱动安装，立即返回 downloading=true 的最新状态供前端轮询进度。 */
    public StatusView installDriver() {
        DesktopControlSettings settings = store.ensureSettings();
        cachedHealth = null;
        DriverStatus driver = driverManager.startInstall(settings, this::onDriverInstallCompleted);
        ComputerUseBackend.Health health = cachedHealth;
        if (health == null) {
            health = CuaDriverBackend.passiveHealth(driver.installed(), driver.version());
        }
        return new StatusView(settings, driver, HealthView.from(health), activeTracker.current());
    }

    private void onDriverInstallCompleted() {
        cachedHealth = null;
        DesktopControlSettings settings = store.ensureSettings();
        DriverStatus after = driverManager.status(settings);
        if (after.installed() && after.downloadError().isEmpty()) {
            try {
                cachedHealth = backend.checkHealth(ModelProvider.Cancellation.NONE);
            } catch (Exception error) {
                log.debug("Post-install health check failed: {}", error.getMessage());
            }
        }
    }

    public StatusView checkHealth() {
        try {
            cachedHealth = backend.checkHealth(ModelProvider.Cancellation.NONE);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            DesktopControlSettings settings = store.ensureSettings();
            DriverStatus driver = driverManager.status(settings);
            cachedHealth = new ComputerUseBackend.Health(
                    false,
                    CuaDriverBackend.passiveHealth(driver.installed(), driver.version())
                            .os(),
                    CuaDriverBackend.passiveHealth(driver.installed(), driver.version())
                            .sessionType(),
                    driver.version(),
                    false,
                    false,
                    "驱动自检被中断",
                    CuaDriverBackend.passiveHealth(driver.installed(), driver.version())
                            .hints());
        } catch (Exception error) {
            DesktopControlSettings settings = store.ensureSettings();
            DriverStatus driver = driverManager.status(settings);
            ComputerUseBackend.Health passive = CuaDriverBackend.passiveHealth(driver.installed(), driver.version());
            cachedHealth = new ComputerUseBackend.Health(
                    false,
                    passive.os(),
                    passive.sessionType(),
                    driver.version(),
                    false,
                    false,
                    error.getMessage() == null || error.getMessage().isBlank() ? "驱动自检失败" : error.getMessage(),
                    passive.hints());
        }
        return status();
    }

    /** 紧急停止：立即中断底层驱动进程、取消所有等待中的桌面审批，并向所有受影响运行发出 cancel。 */
    public EmergencyStopResult emergencyStop() {
        var affected = new LinkedHashSet<String>();
        affected.addAll(activeTracker.activeRunIds());
        affected.addAll(approvals.cancelAllActiveForEmergencyStop());
        boolean interrupted = false;
        try {
            backend.interruptActive();
            interrupted = true;
        } catch (RuntimeException error) {
            log.warn("Desktop backend interruptActive failed during emergency stop", error);
        }
        Runnable hook = emergencyStopHook;
        if (hook != null) {
            try {
                hook.run();
            } catch (RuntimeException error) {
                log.warn("Secondary emergency stop hook failed", error);
            }
        }
        var stopped = new ArrayList<String>();
        for (String runId : affected) {
            if (runId == null || runId.isBlank()) continue;
            try {
                engine.cancel(runId);
                stopped.add(runId);
            } catch (RuntimeException error) {
                log.debug("Could not cancel run {} during desktop emergency stop: {}", runId, error.getMessage());
                stopped.add(runId);
            }
        }
        return new EmergencyStopResult(List.copyOf(stopped), interrupted);
    }

    public List<DesktopApproval> listApprovals(String runId) {
        return approvals.list(runId);
    }

    public DesktopApproval decideApproval(String id, boolean approved, String scope) {
        return approvals.decide(id, approved, scope);
    }

    public DesktopToolImage getToolImage(String runId, String imageId) {
        synchronized (sessions) {
            return store.findToolImageForRun(runId, imageId);
        }
    }

    /**
     * SettingsService 扩展装饰器：桌面控制未启用时原样返回，零额外开销与 Schema 变化；
     * 启用时捕获无人值守/局域网来源标记并挂载 7 工具门面。
     */
    public RunExtension decorateRun(Session session, RunExtension existing) {
        DesktopControlSettings captured = store.ensureSettings();
        if (!captured.enabled()) {
            return existing;
        }
        boolean isUnattended = unattended != null && unattended.unattended(session.id());
        boolean isLan = unattended != null && unattended.lanCompanion(session.id());
        boolean allowWrites = true;
        String disabledReason = "";
        if (isUnattended && !captured.allowUnattendedWrite()) {
            allowWrites = false;
            disabledReason = "定时自动化/无人值守运行已默认禁用桌面写操作；如需开启请在「本机桌面控制」设置中显式启用 allowUnattendedWrite。";
        } else if (isLan && !captured.allowLanCompanionWrite()) {
            allowWrites = false;
            disabledReason = "局域网手机伴侣触发的任务已默认禁用桌面写操作；如需开启请在「本机桌面控制」设置中显式启用 allowLanCompanionWrite。";
        }
        boolean writesAllowed = allowWrites;
        String finalDisabledReason = disabledReason;
        String extraGuidance = writesAllowed ? DESKTOP_INSTRUCTIONS_FULL : DESKTOP_INSTRUCTIONS_READONLY;

        return new RunExtension() {
            @Override
            public String snapshot() {
                return existing.snapshot();
            }

            @Override
            public String instructions() {
                String base = existing.instructions();
                return base == null || base.isBlank() ? extraGuidance : base + "\n\n" + extraGuidance;
            }

            @Override
            public void submitted(String runId) {
                existing.submitted(runId);
            }

            @Override
            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools baseTools = existing.open(runId, local, cancellation);
                return new DesktopWorkspaceTools(
                        baseTools,
                        backend,
                        approvals,
                        store,
                        activeTracker,
                        store::ensureSettings,
                        session.id(),
                        writesAllowed,
                        finalDisabledReason);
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
                int desktopKeep = captured.keepRecentScreenshots();
                return base >= 0 ? Math.max(base, desktopKeep) : desktopKeep;
            }

            @Override
            public void close() {
                existing.close();
            }
        };
    }

    @PreDestroy
    @Override
    public void close() {
        driverManager.cancelDownload();
        try {
            backend.close();
        } catch (RuntimeException error) {
            log.warn("Error closing desktop control backend", error);
        }
    }
}
