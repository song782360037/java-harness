package dev.javaharness.server.service;

import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.adapters.workspace.GitWorktreeStore;
import dev.javaharness.adapters.workspace.WorkspaceRoots;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionSnapshot;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.workspace.FileChange;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 会话分叉（Fork）与检查点回退（Rewind）服务：
 * 支持从任意历史轮次派生独立新会话，或在当前会话中回退对话与已应用的文件修改。
 */
public final class SessionCheckpointService {
    public record ForkResult(Session session, int copiedRuns) {}

    public record RewindResult(
            SessionSnapshot snapshot, int removedRuns, int revertedFiles, String restoredPrompt) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SessionStore sessions;
    private final FileChangeService fileChanges;
    private final GitWorktreeStore worktrees;

    public SessionCheckpointService(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            SessionStore sessions,
            FileChangeService fileChanges,
            GitWorktreeStore worktrees) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sessions = sessions;
        this.fileChanges = fileChanges;
        this.worktrees = worktrees;
    }

    /** 从指定轮次（默认最后一轮）分叉出新会话，复制截止该轮的完整对话上下文，不共享源会话的 Worktree 目录。 */
    public ForkResult fork(String sessionId, String throughRunId, String customTitle) {
        synchronized (sessions) {
            return tx.execute(status -> {
                SessionSnapshot source = sessions.snapshot(sessionId);
                Session origin = source.session();
                if (hasActiveRun(sessionId)) {
                    throw new HarnessException("BUSY", "请先停止当前任务，再分叉会话");
                }
                List<Run> topRuns = source.runs();
                int endExclusive;
                if (throughRunId == null || throughRunId.isBlank()) {
                    endExclusive = topRuns.size();
                } else {
                    int idx = indexOfRun(topRuns, throughRunId);
                    if (idx < 0) throw new HarnessException("NOT_FOUND", "指定的分叉检查点轮次不存在");
                    endExclusive = idx + 1;
                }
                List<Run> toCopy = topRuns.subList(0, endExclusive);
                for (Run run : toCopy) {
                    if (run.status().active()) {
                        throw new HarnessException("BUSY", "请等待目标轮次完成后再分叉会话");
                    }
                }
                String title = resolveForkTitle(origin.title(), customTitle);
                String forkWorkspace = resolveForkWorkspace(origin);
                String newSessionId = UUID.randomUUID().toString();
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                String workspaceId = origin.workspaceId().isEmpty() ? null : origin.workspaceId();
                jdbc.update(
                        """
                        INSERT INTO harness_session(id,title,created_at,workspace,workspace_id,model_profile_id,reasoning_effort,approval_mode,last_seq)
                        VALUES (?,?,?,?,?,?,?,?,0)
                        """,
                        newSessionId,
                        title,
                        now,
                        forkWorkspace,
                        workspaceId,
                        origin.modelProfileId(),
                        origin.reasoningEffort(),
                        origin.approvalMode());

                long seq = 0;
                for (Run run : toCopy) {
                    String newRunId = UUID.randomUUID().toString();
                    String newRequestId = UUID.randomUUID().toString();
                    OffsetDateTime runCreated = OffsetDateTime.ofInstant(run.createdAt(), ZoneOffset.UTC);
                    jdbc.update(
                            """
                            INSERT INTO harness_run(
                                id,session_id,request_id,prompt,scenario,status,output,detail,created_at,
                                provider,model,context_summary,workspace,model_profile_id,reasoning_effort,
                                requested_selection,plugin_snapshot,approval_mode,memory_workspace_id,state_updated_at)
                            SELECT ?,?,?,prompt,scenario,status,output,detail,created_at,
                                   provider,model,context_summary,?,model_profile_id,reasoning_effort,
                                   requested_selection,plugin_snapshot,approval_mode,memory_workspace_id,state_updated_at
                            FROM harness_run WHERE id=?
                            """,
                            newRunId,
                            newSessionId,
                            newRequestId,
                            forkWorkspace,
                            run.id());
                    jdbc.update(
                            """
                            INSERT INTO harness_conversation(run_id,messages_json)
                            SELECT ?,messages_json FROM harness_conversation WHERE run_id=?
                            """,
                            newRunId,
                            run.id());
                    jdbc.update(
                            """
                            INSERT INTO harness_event(session_id,seq,run_id,event_type,status,event_text,created_at)
                            VALUES (?,?,?,'STATE','QUEUED','',?)
                            """,
                            newSessionId,
                            ++seq,
                            newRunId,
                            runCreated);
                    jdbc.update(
                            """
                            INSERT INTO harness_event(session_id,seq,run_id,event_type,status,event_text,created_at)
                            VALUES (?,?,?,'STATE',?,?,?)
                            """,
                            newSessionId,
                            ++seq,
                            newRunId,
                            run.status().name(),
                            run.detail(),
                            runCreated);
                }
                jdbc.update("UPDATE harness_session SET last_seq=? WHERE id=?", seq, newSessionId);
                Session created = sessions.snapshot(newSessionId).session();
                return new ForkResult(created, toCopy.size());
            });
        }
    }

    /**
     * 将会话回退到指定检查点：
     * - inclusive=true：移除 targetRunId 及之后全部轮次，并返回该轮提问便于编辑重发；
     * - inclusive=false：保留 targetRunId，仅移除其后的轮次；
     * - revertFiles=true：按逆序撤销被移除轮次中已写入工作区的文件修改（发生冲突时原子中止，不删除记录）。
     */
    public RewindResult rewind(String sessionId, String targetRunId, boolean inclusive, boolean revertFiles) {
        synchronized (sessions) {
            SessionSnapshot snapshot = sessions.snapshot(sessionId);
            if (hasActiveRun(sessionId)) {
                throw new HarnessException("BUSY", "请先停止当前任务，再回退会话");
            }
            List<Run> topRuns = snapshot.runs();
            int idx = indexOfRun(topRuns, targetRunId);
            if (idx < 0) throw new HarnessException("NOT_FOUND", "指定的检查点轮次不存在");
            int startRemove = inclusive ? idx : idx + 1;
            if (startRemove >= topRuns.size()) {
                return new RewindResult(snapshot, 0, 0, "");
            }
            List<Run> removingTop = topRuns.subList(startRemove, topRuns.size());
            String restoredPrompt = inclusive ? topRuns.get(idx).prompt() : "";

            List<String> removingRunIds = new ArrayList<>();
            for (Run r : removingTop) removingRunIds.add(r.id());
            for (var sub : snapshot.subagents()) {
                if (removingRunIds.contains(sub.parentRunId())) removingRunIds.add(sub.run().id());
            }

            // 第一阶段：按时间逆序撤销已应用的文件改动；若某文件已被外部改写则提前抛 409，不破坏对话记录。
            int revertedCount = 0;
            if (revertFiles) {
                List<FileChange> appliedToRevert = new ArrayList<>();
                for (int i = removingTop.size() - 1; i >= 0; i--) {
                    List<FileChange> changes = fileChanges.list(removingTop.get(i).id());
                    for (int j = changes.size() - 1; j >= 0; j--) {
                        FileChange fc = changes.get(j);
                        if ("APPLIED".equals(fc.status())) {
                            appliedToRevert.add(fc);
                        }
                    }
                }
                for (FileChange fc : appliedToRevert) {
                    fileChanges.revert(fc.id());
                    revertedCount++;
                }
            }

            // 第二阶段：在单事务中清理被回退轮次及其依赖明细，清除过期的压缩摘要，并发出 REWIND 事件。
            tx.executeWithoutResult(status -> {
                for (String runId : removingRunIds) {
                    jdbc.update("DELETE FROM harness_file_change WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_command WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_tool WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_step WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_model_request WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_model_step WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_conversation WHERE run_id=?", runId);
                    jdbc.update("DELETE FROM harness_event WHERE session_id=? AND run_id=?", sessionId, runId);
                }
                // 先删子智能体再删父运行
                for (var sub : snapshot.subagents()) {
                    if (removingRunIds.contains(sub.parentRunId())) {
                        jdbc.update("DELETE FROM harness_run WHERE id=?", sub.run().id());
                    }
                }
                for (Run r : removingTop) {
                    jdbc.update("DELETE FROM harness_run WHERE id=?", r.id());
                }
                jdbc.update("DELETE FROM harness_context_summary WHERE session_id=?", sessionId);
                jdbc.update("UPDATE harness_session SET last_seq=last_seq+1 WHERE id=?", sessionId);
                long seq = jdbc.queryForObject(
                        "SELECT last_seq FROM harness_session WHERE id=?", Long.class, sessionId);
                jdbc.update(
                        """
                        INSERT INTO harness_event(session_id,seq,run_id,event_type,status,event_text,created_at)
                        VALUES (?,?,NULL,'REWIND',NULL,?,?)
                        """,
                        sessionId,
                        seq,
                        "已回退 " + removingTop.size() + " 轮对话",
                        OffsetDateTime.now(ZoneOffset.UTC));
            });

            return new RewindResult(sessions.snapshot(sessionId), removingTop.size(), revertedCount, restoredPrompt);
        }
    }

    private boolean hasActiveRun(String sessionId) {
        return jdbc.queryForObject("SELECT active_run_id FROM harness_session WHERE id=?", String.class, sessionId)
                != null;
    }

    private String resolveForkWorkspace(Session origin) {
        var wt = worktrees.find(origin.id());
        if (wt.isEmpty()) return origin.workspace();
        if (!origin.workspaceId().isEmpty()) {
            try {
                var ws = sessions.workspace(origin.workspaceId());
                if (!ws.directories().isEmpty()) return WorkspaceRoots.encode(ws.directories());
            } catch (HarnessException ignored) {
                /* 工作区记录不存在时回退到 repoRoot。 */
            }
        }
        return wt.get().repoRoot();
    }

    private static int indexOfRun(List<Run> runs, String runId) {
        if (runId == null || runId.isBlank()) return -1;
        for (int i = 0; i < runs.size(); i++) {
            if (runs.get(i).id().equals(runId)) return i;
        }
        return -1;
    }

    static String resolveForkTitle(String originTitle, String customTitle) {
        String custom = customTitle == null ? "" : customTitle.strip();
        if (!custom.isEmpty()) {
            if (custom.length() > 100) throw new HarnessException("INVALID", "会话名称需为 1–100 个字符");
            return custom;
        }
        String suffix = "（分支）";
        String base = originTitle == null || originTitle.isBlank() ? "新会话" : originTitle.strip();
        int maxBase = 100 - suffix.length();
        if (base.length() > maxBase) base = base.substring(0, maxBase);
        return base + suffix;
    }
}
