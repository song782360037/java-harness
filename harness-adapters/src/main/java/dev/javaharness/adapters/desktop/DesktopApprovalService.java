package dev.javaharness.adapters.desktop;

import dev.javaharness.adapters.approval.ApprovalPolicy;
import dev.javaharness.adapters.desktop.DesktopControlStore.DesktopApproval;
import dev.javaharness.adapters.desktop.DesktopRiskClassifier.Category;
import dev.javaharness.adapters.desktop.DesktopRiskClassifier.Classification;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 桌面操作分级持久化审批服务：
 * - 自动放行的操作（无论只读还是常规写操作）直接静默执行，不插入审批记录、不产生审批卡片；
 * - {@link ApprovalMode#FULL_ACCESS}：所有未命中敏感应用黑名单的操作均静默放行；
 * - {@link ApprovalMode#MANUAL}：所有读写与高危操作均需人工确认；
 * - {@link ApprovalMode#SMART}（默认）：只读静默放行；常规写操作遵循 {@code settings.approvalPolicy}
 *   （{@code AUTONOMOUS} 自主静默执行 / {@code PER_APP} 按应用与会话授权静默执行 / {@code MANUAL} 逐次确认）；
 *   高危红线操作始终暂停等待单次人工确认（不可通过 {@code SESSION_APP}/{@code SESSION_ALL} 跳过）。
 */
public final class DesktopApprovalService {
    @FunctionalInterface
    public interface Operation {
        WorkspaceTools.Result execute() throws Exception;
    }

    public static final String SCOPE_ONCE = "ONCE";
    public static final String SCOPE_SESSION_APP = "SESSION_APP";
    public static final String SCOPE_SESSION_ALL = "SESSION_ALL";
    private static final int MAX_APPROVALS_PER_RUN = 256;

    private final DesktopControlStore store;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final ApprovalPolicy policy;

    public DesktopApprovalService(
            DesktopControlStore store, SessionStore sessions, TransactionTemplate tx, ApprovalPolicy policy) {
        this.store = store;
        this.sessions = sessions;
        this.tx = tx;
        this.policy = policy;
        recoverInterrupted();
    }

    private void recoverInterrupted() {
        synchronized (sessions) {
            for (DesktopApproval approval : store.listActiveApprovals()) {
                settleLocked(
                        approval, "INTERRUPTED", approval.grantScope(), "服务重启，桌面操作已中断，不会自动重放", approval.decidedBy());
            }
        }
    }

    public List<DesktopApproval> list(String runId) {
        synchronized (sessions) {
            sessions.run(runId);
            return store.listApprovalsForRun(runId);
        }
    }

    public DesktopApproval decide(String id, boolean approved, String rawScope) {
        synchronized (sessions) {
            DesktopApproval current = store.getApproval(id);
            String scope = normalizeScope(approved, rawScope, current);
            if (approved && current.status().equals("APPROVED")) return current;
            if (!approved && current.status().equals("REJECTED")) return current;
            if (!current.status().equals("PENDING")) {
                throw new HarnessException("CONFLICT", "该桌面审批已处理，不能重复修改");
            }
            Run run = requireRunningLocked(current.runId());
            return tx.execute(ignored -> {
                if (approved) {
                    if (SCOPE_SESSION_APP.equals(scope)) {
                        store.addSessionAppGrant(run.sessionId(), current.targetApp());
                    } else if (SCOPE_SESSION_ALL.equals(scope)) {
                        store.addSessionAllGrant(run.sessionId());
                    }
                    String detail = SCOPE_SESSION_ALL.equals(scope)
                            ? "用户已批准（本会话常规桌面操作将自主执行）"
                            : SCOPE_SESSION_APP.equals(scope)
                                    ? "用户已批准（本会话允许操作应用「" + current.targetApp() + "」）"
                                    : "用户已批准本次桌面操作";
                    DesktopApproval updated = store.updateApproval(current.id(), "APPROVED", scope, detail, "USER");
                    sessions.pluginsUpdated(current.runId());
                    return updated;
                }
                DesktopApproval updated =
                        store.updateApproval(current.id(), "REJECTED", null, "用户拒绝，桌面操作未执行；不要换一种写法重试", "USER");
                sessions.pluginsUpdated(current.runId());
                return updated;
            });
        }
    }

    /** 急停时在存储锁内原子取消所有未完成桌面审批，返回需要调用 engine.cancel 的 runId 集合。 */
    public List<String> cancelAllActiveForEmergencyStop() {
        synchronized (sessions) {
            var active = store.listActiveApprovals();
            var runIds = new LinkedHashSet<String>();
            if (active.isEmpty()) return List.of();
            tx.executeWithoutResult(ignored -> {
                for (DesktopApproval approval : active) {
                    runIds.add(approval.runId());
                    store.updateApproval(
                            approval.id(), "CANCELLED", approval.grantScope(), "已触发紧急停止，桌面操作已中止", approval.decidedBy());
                    sessions.pluginsUpdated(approval.runId());
                }
            });
            return new ArrayList<>(runIds);
        }
    }

    /**
     * 按分级策略校验并等待审批，批准后在锁外执行实际驱动操作并记录终态。
     */
    public WorkspaceTools.Result authorizeAndExecute(
            String runId,
            String callId,
            String toolName,
            String targetApp,
            String windowTitle,
            String actionSummary,
            String deliveryMode,
            Classification classification,
            DesktopControlSettings settings,
            ModelProvider.Cancellation cancellation,
            Operation operation)
            throws Exception {
        cancellation.check();
        DesktopApproval proposal;
        synchronized (sessions) {
            Run run = requireRunningLocked(runId);
            ApprovalMode mode = policy.mode(runId);
            DecisionPlan plan = evaluate(mode, classification, run.sessionId(), targetApp, settings);
            // Auto-approved operations run silently without inserting approval rows/cards;
            // tool steps remain visible in RunTimeline and live activity in ActiveControlTracker.
            if ("APPROVED".equals(plan.status())) {
                proposal = null;
            } else {
                DesktopApproval existing = store.findApprovalByCall(runId, callId);
                if (existing != null) {
                    throw new HarnessException("CONFLICT", "同一桌面工具调用不能重放");
                }
                if (store.countApprovalsForRun(runId) >= MAX_APPROVALS_PER_RUN) {
                    throw new HarnessException("INVALID", "单任务桌面操作审批次数已达上限（" + MAX_APPROVALS_PER_RUN + "）");
                }
                proposal = tx.execute(ignored -> {
                    DesktopApproval created = store.insertApproval(
                            runId,
                            callId,
                            toolName,
                            targetApp == null ? "" : targetApp,
                            windowTitle == null ? "" : windowTitle,
                            actionSummary == null ? "" : actionSummary,
                            deliveryMode == null ? DesktopControlSettings.DELIVERY_BACKGROUND : deliveryMode,
                            classification.highRisk(),
                            plan.status(),
                            plan.grantScope(),
                            plan.detail(),
                            plan.decidedBy());
                    sessions.pluginsUpdated(runId);
                    return created;
                });
            }
        }

        if (proposal == null) {
            return operation.execute();
        }

        try {
            while (true) {
                cancellation.check();
                synchronized (sessions) {
                    DesktopApproval current = store.getApproval(proposal.id());
                    if (current.status().equals("APPROVED")) {
                        requireRunningLocked(runId);
                        settleLocked(current, "RUNNING", current.grantScope(), "正在执行桌面操作", current.decidedBy());
                        break;
                    }
                    if (!current.status().equals("PENDING")) {
                        return new WorkspaceTools.Result(false, current.detail());
                    }
                }
                Thread.sleep(100);
            }
            cancellation.check();
            WorkspaceTools.Result result = operation.execute();
            cancellation.check();
            synchronized (sessions) {
                DesktopApproval current = store.getApproval(proposal.id());
                if (current.status().equals("RUNNING")) {
                    settleLocked(
                            current,
                            result.success() ? "COMPLETED" : "FAILED",
                            current.grantScope(),
                            result.success() ? "桌面操作已执行完成" : "桌面操作执行失败",
                            current.decidedBy());
                }
            }
            return result;
        } catch (InterruptedException error) {
            Thread.interrupted();
            synchronized (sessions) {
                DesktopApproval current = store.getApproval(proposal.id());
                if (Set.of("PENDING", "APPROVED", "RUNNING").contains(current.status())) {
                    settleLocked(current, "CANCELLED", current.grantScope(), "任务已取消，桌面操作中止", current.decidedBy());
                }
            }
            throw error;
        } catch (Exception error) {
            synchronized (sessions) {
                DesktopApproval current = store.getApproval(proposal.id());
                if (Set.of("PENDING", "APPROVED", "RUNNING").contains(current.status())) {
                    String msg =
                            error.getMessage() == null || error.getMessage().isBlank()
                                    ? "桌面操作执行失败"
                                    : error.getMessage();
                    settleLocked(current, "FAILED", current.grantScope(), msg, current.decidedBy());
                }
            }
            throw error;
        }
    }

    private record DecisionPlan(String status, String grantScope, String detail, String decidedBy) {}

    private DecisionPlan evaluate(
            ApprovalMode mode,
            Classification classification,
            String sessionId,
            String targetApp,
            DesktopControlSettings settings) {
        if (mode == ApprovalMode.FULL_ACCESS) {
            return new DecisionPlan("APPROVED", SCOPE_ONCE, "完全访问模式自动批准", "FULL_ACCESS");
        }
        if (mode == ApprovalMode.MANUAL) {
            if (classification.highRisk()) {
                return new DecisionPlan("PENDING", null, "高危桌面操作（" + classification.reason() + "），必须人工单次确认", null);
            }
            if (classification.category() == Category.READ_ONLY) {
                return new DecisionPlan("PENDING", null, "手动审批模式下观测桌面需要人工确认", null);
            }
            return new DecisionPlan("PENDING", null, "手动审批模式下执行桌面操作需要人工确认", null);
        }
        if (classification.category() == Category.READ_ONLY) {
            return new DecisionPlan("APPROVED", SCOPE_ONCE, "只读观测自动批准", "RULE");
        }
        if (classification.highRisk()) {
            return new DecisionPlan("PENDING", null, "高危桌面操作（" + classification.reason() + "），必须人工单次确认", null);
        }
        String approvalPolicy = settings == null
                        || settings.approvalPolicy() == null
                        || settings.approvalPolicy().isBlank()
                ? DesktopControlSettings.APPROVAL_AUTONOMOUS
                : settings.approvalPolicy().strip().toUpperCase(Locale.ROOT);
        if (DesktopControlSettings.APPROVAL_AUTONOMOUS.equals(approvalPolicy)) {
            return new DecisionPlan("APPROVED", SCOPE_ONCE, "自主执行策略自动批准", "RULE");
        }
        if (DesktopControlSettings.APPROVAL_MANUAL.equals(approvalPolicy)) {
            return new DecisionPlan("PENDING", null, "逐次确认策略下需要人工确认", null);
        }
        // PER_APP
        if (settings != null && settings.isAllowedApp(targetApp)) {
            return new DecisionPlan("APPROVED", SCOPE_ONCE, "目标应用在允许列表中，已自动批准", "RULE");
        }
        if (store.hasSessionAllGrant(sessionId)) {
            return new DecisionPlan("APPROVED", SCOPE_SESSION_ALL, "已使用本会话自主执行授权自动批准", "SESSION_ALL");
        }
        if (store.hasSessionAppGrant(sessionId, targetApp)) {
            return new DecisionPlan("APPROVED", SCOPE_SESSION_APP, "已使用本会话应用授权自动批准", "SESSION_APP");
        }
        return new DecisionPlan("PENDING", null, "按应用确认策略下需要人工确认", null);
    }

    private static String normalizeScope(boolean approved, String rawScope, DesktopApproval approval) {
        if (!approved) return null;
        String scope = rawScope == null || rawScope.isBlank()
                ? SCOPE_ONCE
                : rawScope.strip().toUpperCase(Locale.ROOT);
        if (!SCOPE_ONCE.equals(scope) && !SCOPE_SESSION_APP.equals(scope) && !SCOPE_SESSION_ALL.equals(scope)) {
            throw new HarnessException("INVALID", "不支持的授权范围，仅支持 ONCE、SESSION_APP 或 SESSION_ALL");
        }
        if (SCOPE_SESSION_APP.equals(scope)) {
            if (approval.highRisk()) {
                throw new HarnessException("INVALID", "高危桌面操作仅支持单次批准，不允许会话级批量授权");
            }
            if (approval.targetApp() == null || approval.targetApp().isBlank()) {
                throw new HarnessException("INVALID", "当前操作未识别出具体应用，仅支持单次批准或本会话自主执行");
            }
        } else if (SCOPE_SESSION_ALL.equals(scope)) {
            if (approval.highRisk()) {
                throw new HarnessException("INVALID", "高危桌面操作仅支持单次批准，不允许会话级批量授权");
            }
        }
        return scope;
    }

    private Run requireRunningLocked(String runId) {
        Run run = sessions.run(runId);
        if (run.status() != RunStatus.RUNNING) {
            throw new HarnessException("CONFLICT", "任务已停止，无法执行桌面操作");
        }
        return run;
    }

    private DesktopApproval settleLocked(
            DesktopApproval value, String status, String grantScope, String detail, String decidedBy) {
        return tx.execute(ignored -> {
            DesktopApproval updated = store.updateApproval(value.id(), status, grantScope, detail, decidedBy);
            sessions.pluginsUpdated(value.runId());
            return updated;
        });
    }
}
