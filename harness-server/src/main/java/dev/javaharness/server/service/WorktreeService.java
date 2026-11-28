package dev.javaharness.server.service;

import dev.javaharness.adapters.workspace.GitWorktreeManager;
import dev.javaharness.adapters.workspace.GitWorktreeManager.RepoInspection;
import dev.javaharness.adapters.workspace.GitWorktreeManager.WorktreeCreated;
import dev.javaharness.adapters.workspace.GitWorktreeManager.WorktreeStatus;
import dev.javaharness.adapters.workspace.GitWorktreeStore;
import dev.javaharness.adapters.workspace.GitWorktreeStore.SessionWorktree;
import dev.javaharness.adapters.workspace.WorkspaceRoots;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 会话级 Git Worktree 隔离服务：协调 Git Worktree 创建、状态探测、移除清理，
 * 以及会话工作目录与工作区绑定的一致性。
 */
public final class WorktreeService {
    public record WorktreeView(
            boolean enabled,
            boolean eligible,
            String reason,
            String repoRoot,
            String currentBranch,
            String suggestedBranch,
            SessionWorktree worktree,
            WorktreeStatus status) {}

    public record WorktreeMutation(Session session, WorktreeView worktree) {}

    private final GitWorktreeStore store;
    private final GitWorktreeManager manager;
    private final SessionStore sessions;
    private final TransactionTemplate tx;

    public WorktreeService(
            GitWorktreeStore store,
            GitWorktreeManager manager,
            SessionStore sessions,
            TransactionTemplate tx) {
        this.store = store;
        this.manager = manager;
        this.sessions = sessions;
        this.tx = tx;
    }

    public List<SessionWorktree> list() {
        return store.list();
    }

    /** 检查会话当前的 Worktree 隔离状态；未开启时返回所属工作区是否具备开启条件。 */
    public WorktreeView inspect(String sessionId) {
        Session session = sessions.snapshot(sessionId).session();
        var existing = store.find(sessionId);
        if (existing.isPresent()) {
            SessionWorktree wt = existing.get();
            WorktreeStatus status = manager.inspectWorktree(Path.of(wt.worktreePath()), wt.baseRef());
            return new WorktreeView(
                    true,
                    false,
                    "",
                    wt.repoRoot(),
                    status.branch().isEmpty() ? wt.branchName() : status.branch(),
                    wt.branchName(),
                    wt,
                    status);
        }
        String suggested = suggestedBranch(sessionId);
        List<String> directories = WorkspaceRoots.directories(session.workspace());
        if (directories.isEmpty()) {
            return new WorktreeView(false, false, "请先为会话绑定工作区", "", "", suggested, null, null);
        }
        if (directories.size() > 1) {
            return new WorktreeView(false, false, "多目录工作区暂不支持 Git Worktree 隔离", "", "", suggested, null, null);
        }
        RepoInspection repo = manager.inspectRepo(Path.of(directories.getFirst()));
        return new WorktreeView(
                false,
                repo.eligible(),
                repo.reason(),
                repo.repoRoot(),
                repo.currentRef(),
                suggested,
                null,
                null);
    }

    /** 为空闲且绑定单目录 Git 仓库的会话创建独立 Worktree 与本地分支，并将工作目录切换到该 Worktree。 */
    public synchronized WorktreeMutation enable(String sessionId, String branchName, String baseRef) {
        Session session = sessions.snapshot(sessionId).session();
        if (store.find(sessionId).isPresent()) {
            throw new HarnessException("CONFLICT", "当前会话已开启 Git Worktree 隔离");
        }
        if (store.hasActiveRun(sessionId)) {
            throw new HarnessException("BUSY", "请先停止当前任务，再开启 Git Worktree 隔离");
        }
        if (store.hasPendingFileChanges(sessionId)) {
            throw new HarnessException("BUSY", "当前会话有待审核的文件修改，请处理完成后再开启 Git Worktree 隔离");
        }
        List<String> directories = WorkspaceRoots.directories(session.workspace());
        if (directories.isEmpty()) {
            throw new HarnessException("INVALID", "请先为会话绑定 Git 仓库工作区");
        }
        if (directories.size() > 1) {
            throw new HarnessException("INVALID", "多目录工作区暂不支持 Git Worktree 隔离");
        }
        String resolvedBranch =
                branchName == null || branchName.isBlank() ? suggestedBranch(sessionId) : branchName.strip();
        WorktreeCreated created =
                manager.createWorktree(Path.of(directories.getFirst()), sessionId, resolvedBranch, baseRef);
        SessionWorktree record = new SessionWorktree(
                sessionId,
                session.workspaceId(),
                created.repoRoot(),
                created.worktreePath(),
                created.branchName(),
                created.baseRef(),
                Instant.now());
        try {
            Session updated = persistEnable(record);
            return new WorktreeMutation(updated, inspect(sessionId));
        } catch (RuntimeException error) {
            try {
                manager.removeWorktree(
                        Path.of(created.repoRoot()),
                        Path.of(created.worktreePath()),
                        created.branchName(),
                        created.baseRef(),
                        true,
                        true);
            } catch (RuntimeException ignored) {
                /* 尽力回滚刚创建的 Worktree，保留原始异常。 */
            }
            throw error;
        }
    }

    /** 移除会话的 Worktree 隔离并将工作目录恢复为所属工作区主目录。 */
    public synchronized WorktreeMutation remove(String sessionId, boolean force, boolean deleteBranch) {
        sessions.snapshot(sessionId);
        SessionWorktree existing = store.find(sessionId)
                .orElseThrow(() -> new HarnessException("NOT_FOUND", "当前会话未开启 Git Worktree 隔离"));
        if (store.hasActiveRun(sessionId)) {
            throw new HarnessException("BUSY", "请先停止当前任务，再移除 Git Worktree 隔离");
        }
        if (!force && store.hasPendingFileChanges(sessionId)) {
            throw new HarnessException("BUSY", "当前会话有待审核的文件修改，请处理完成后再移除隔离");
        }
        manager.removeWorktree(
                Path.of(existing.repoRoot()),
                Path.of(existing.worktreePath()),
                existing.branchName(),
                existing.baseRef(),
                force,
                deleteBranch);
        Session updated = persistRemove(existing);
        return new WorktreeMutation(updated, inspect(sessionId));
    }

    /** 删除会话前清理关联的 Worktree；存在未提交改动时默认拒绝，除非显式强制清理。 */
    public synchronized void cleanupBeforeDeleteSession(String sessionId, boolean force, boolean deleteBranch) {
        var existing = store.find(sessionId);
        if (existing.isEmpty()) return;
        if (store.hasActiveRun(sessionId)) {
            throw new HarnessException("BUSY", "请先停止当前任务，再删除会话");
        }
        SessionWorktree wt = existing.get();
        manager.removeWorktree(
                Path.of(wt.repoRoot()),
                Path.of(wt.worktreePath()),
                wt.branchName(),
                wt.baseRef(),
                force,
                deleteBranch);
        store.delete(sessionId);
    }

    private Session persistEnable(SessionWorktree record) {
        synchronized (sessions) {
            return tx.execute(status -> {
                if (store.find(record.sessionId()).isPresent()) {
                    throw new HarnessException("CONFLICT", "当前会话已开启 Git Worktree 隔离");
                }
                if (store.hasActiveRun(record.sessionId())) {
                    throw new HarnessException("BUSY", "请先停止当前任务，再开启 Git Worktree 隔离");
                }
                if (store.hasPendingFileChanges(record.sessionId())) {
                    throw new HarnessException("BUSY", "当前会话有待审核的文件修改，请处理完成后再开启 Git Worktree 隔离");
                }
                store.insert(record);
                return sessions.replaceWorkspacePath(record.sessionId(), record.worktreePath());
            });
        }
    }

    private Session persistRemove(SessionWorktree existing) {
        synchronized (sessions) {
            return tx.execute(status -> {
                store.delete(existing.sessionId());
                String restored = resolveRestoredWorkspace(existing);
                return sessions.replaceWorkspacePath(existing.sessionId(), restored);
            });
        }
    }

    private String resolveRestoredWorkspace(SessionWorktree existing) {
        if (existing.workspaceId() != null && !existing.workspaceId().isBlank()) {
            try {
                var workspace = sessions.workspace(existing.workspaceId());
                if (!workspace.directories().isEmpty()) {
                    return WorkspaceRoots.encode(workspace.directories());
                }
            } catch (HarnessException ignored) {
                /* 若工作区记录已不存在，回退到记录的仓库根目录。 */
            }
        }
        return existing.repoRoot();
    }

    public static String suggestedBranch(String sessionId) {
        String compact = sessionId == null ? "" : sessionId.replaceAll("[^a-zA-Z0-9]", "");
        String suffix = compact.length() >= 8 ? compact.substring(0, 8) : (compact.isEmpty() ? "session" : compact);
        return "harness/wt-" + suffix.toLowerCase();
    }
}
