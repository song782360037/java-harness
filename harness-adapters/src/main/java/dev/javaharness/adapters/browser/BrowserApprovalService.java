package dev.javaharness.adapters.browser;

import dev.javaharness.adapters.approval.ApprovalPolicy;
import dev.javaharness.adapters.browser.BrowserControlStore.BrowserApproval;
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
import java.util.Set;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 内置浏览器精准审批服务：
 * - 常规浏览与页面交互完全静默放行，不产生审批卡片；
 * - 仅对「敏感域名 / 文件上传 / browser_eval」三类操作按配置触发人工审批（FULL_ACCESS 模式下静默放行）；
 * - 敏感域名支持单次批准或本会话内信任该域名（SESSION_DOMAIN）。
 */
public final class BrowserApprovalService {
    @FunctionalInterface
    public interface Operation {
        WorkspaceTools.Result execute() throws Exception;
    }

    public static final String TRIGGER_SENSITIVE_DOMAIN = "SENSITIVE_DOMAIN";
    public static final String TRIGGER_UPLOAD = "FILE_UPLOAD";
    public static final String TRIGGER_EVAL = "PAGE_EVAL";

    public static final String SCOPE_ONCE = "ONCE";
    public static final String SCOPE_SESSION_DOMAIN = "SESSION_DOMAIN";
    private static final int MAX_APPROVALS_PER_RUN = 128;

    private final BrowserControlStore store;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final ApprovalPolicy policy;

    public BrowserApprovalService(
            BrowserControlStore store, SessionStore sessions, TransactionTemplate tx, ApprovalPolicy policy) {
        this.store = store;
        this.sessions = sessions;
        this.tx = tx;
        this.policy = policy;
        recoverInterrupted();
    }

    private void recoverInterrupted() {
        synchronized (sessions) {
            for (BrowserApproval approval : store.listActiveApprovals()) {
                settleLocked(
                        approval, "INTERRUPTED", approval.grantScope(), "服务重启，浏览器审批操作已中断，不会自动重放", approval.decidedBy());
            }
        }
    }

    public List<BrowserApproval> list(String runId) {
        synchronized (sessions) {
            sessions.run(runId);
            return store.listApprovalsForRun(runId);
        }
    }

    public BrowserApproval decide(String id, boolean approved, String rawScope) {
        synchronized (sessions) {
            BrowserApproval current = store.getApproval(id);
            if (approved && current.status().equals("APPROVED")) return current;
            if (!approved && current.status().equals("REJECTED")) return current;
            if (!current.status().equals("PENDING")) {
                throw new HarnessException("CONFLICT", "该浏览器审批已处理，不能重复修改");
            }
            Run run = requireRunningLocked(current.runId());
            String scope = normalizeScope(approved, rawScope, current);
            return tx.execute(ignored -> {
                if (approved) {
                    if (SCOPE_SESSION_DOMAIN.equals(scope)
                            && !current.targetDomain().isBlank()) {
                        store.addSessionDomainGrant(run.sessionId(), current.targetDomain());
                    }
                    String detail = SCOPE_SESSION_DOMAIN.equals(scope)
                            ? "用户已批准（本会话允许访问域名「" + current.targetDomain() + "」）"
                            : "用户已批准本次浏览器操作";
                    BrowserApproval updated = store.updateApproval(current.id(), "APPROVED", scope, detail, "USER");
                    sessions.pluginsUpdated(current.runId());
                    return updated;
                }
                BrowserApproval updated =
                        store.updateApproval(current.id(), "REJECTED", null, "用户拒绝，浏览器操作未执行；不要换一种写法重试", "USER");
                sessions.pluginsUpdated(current.runId());
                return updated;
            });
        }
    }

    public List<String> cancelAllActiveForEmergencyStop() {
        synchronized (sessions) {
            var active = store.listActiveApprovals();
            var runIds = new LinkedHashSet<String>();
            if (active.isEmpty()) return List.of();
            tx.executeWithoutResult(ignored -> {
                for (BrowserApproval approval : active) {
                    runIds.add(approval.runId());
                    store.updateApproval(
                            approval.id(),
                            "CANCELLED",
                            approval.grantScope(),
                            "已触发停止，浏览器审批操作已中止",
                            approval.decidedBy());
                    sessions.pluginsUpdated(approval.runId());
                }
            });
            return new ArrayList<>(runIds);
        }
    }

    public WorkspaceTools.Result authorizeAndExecute(
            String runId,
            String callId,
            String toolName,
            String targetUrl,
            String targetDomain,
            String triggerKind,
            String actionSummary,
            String reasonDetail,
            ModelProvider.Cancellation cancellation,
            Operation operation)
            throws Exception {
        cancellation.check();
        BrowserApproval proposal;
        synchronized (sessions) {
            Run run = requireRunningLocked(runId);
            ApprovalMode mode = policy.mode(runId);
            boolean autoAllow = mode == ApprovalMode.FULL_ACCESS
                    || (TRIGGER_SENSITIVE_DOMAIN.equals(triggerKind)
                            && !targetDomain.isBlank()
                            && store.hasSessionDomainGrant(run.sessionId(), targetDomain));
            if (autoAllow) {
                proposal = null;
            } else {
                BrowserApproval existing = store.findApprovalByCall(runId, callId);
                if (existing != null) {
                    throw new HarnessException("CONFLICT", "同一浏览器工具调用不能重放");
                }
                if (store.countApprovalsForRun(runId) >= MAX_APPROVALS_PER_RUN) {
                    throw new HarnessException("INVALID", "单任务浏览器操作审批次数已达上限（" + MAX_APPROVALS_PER_RUN + "）");
                }
                proposal = tx.execute(ignored -> {
                    BrowserApproval created = store.insertApproval(
                            runId,
                            callId,
                            toolName,
                            targetUrl,
                            targetDomain,
                            triggerKind,
                            actionSummary,
                            "PENDING",
                            null,
                            reasonDetail,
                            null);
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
                    BrowserApproval current = store.getApproval(proposal.id());
                    if (current.status().equals("APPROVED")) {
                        requireRunningLocked(runId);
                        settleLocked(current, "RUNNING", current.grantScope(), "正在执行浏览器操作", current.decidedBy());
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
                BrowserApproval current = store.getApproval(proposal.id());
                if (current.status().equals("RUNNING")) {
                    settleLocked(
                            current,
                            result.success() ? "COMPLETED" : "FAILED",
                            current.grantScope(),
                            result.success() ? "浏览器操作已执行完成" : "浏览器操作执行失败",
                            current.decidedBy());
                }
            }
            return result;
        } catch (InterruptedException error) {
            Thread.interrupted();
            synchronized (sessions) {
                BrowserApproval current = store.getApproval(proposal.id());
                if (Set.of("PENDING", "APPROVED", "RUNNING").contains(current.status())) {
                    settleLocked(current, "CANCELLED", current.grantScope(), "任务已取消，浏览器操作中止", current.decidedBy());
                }
            }
            throw error;
        } catch (Exception error) {
            synchronized (sessions) {
                BrowserApproval current = store.getApproval(proposal.id());
                if (Set.of("PENDING", "APPROVED", "RUNNING").contains(current.status())) {
                    String msg =
                            error.getMessage() == null || error.getMessage().isBlank()
                                    ? "浏览器操作执行失败"
                                    : error.getMessage();
                    settleLocked(current, "FAILED", current.grantScope(), msg, current.decidedBy());
                }
            }
            throw error;
        }
    }

    private String normalizeScope(boolean approved, String rawScope, BrowserApproval current) {
        if (!approved) return null;
        if (SCOPE_SESSION_DOMAIN.equalsIgnoreCase(rawScope)
                && TRIGGER_SENSITIVE_DOMAIN.equals(current.triggerKind())
                && !current.targetDomain().isBlank()) {
            return SCOPE_SESSION_DOMAIN;
        }
        return SCOPE_ONCE;
    }

    private Run requireRunningLocked(String runId) {
        Run run = sessions.run(runId);
        if (run.status() != RunStatus.RUNNING) {
            throw new HarnessException("CONFLICT", "当前任务不在运行中，无法处理浏览器审批");
        }
        return run;
    }

    private void settleLocked(
            BrowserApproval current, String status, String grantScope, String detail, String decidedBy) {
        tx.executeWithoutResult(ignored -> {
            store.updateApproval(current.id(), status, grantScope, detail, decidedBy);
            sessions.pluginsUpdated(current.runId());
        });
    }
}
