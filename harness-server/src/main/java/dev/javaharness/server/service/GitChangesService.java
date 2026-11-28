package dev.javaharness.server.service;

import dev.javaharness.adapters.workspace.GitChangesManager;
import dev.javaharness.adapters.workspace.GitChangesManager.ChangedFile;
import dev.javaharness.adapters.workspace.GitChangesManager.CommitResult;
import dev.javaharness.adapters.workspace.GitChangesManager.FileDiffView;
import dev.javaharness.adapters.workspace.GitChangesManager.MergeResult;
import dev.javaharness.adapters.workspace.GitChangesManager.RecentCommit;
import dev.javaharness.adapters.workspace.GitChangesManager.RepoChanges;
import dev.javaharness.adapters.workspace.GitWorktreeStore;
import dev.javaharness.adapters.workspace.GitWorktreeStore.SessionWorktree;
import dev.javaharness.adapters.workspace.WorkspaceRoots;
import dev.javaharness.server.service.WorktreeService.WorktreeView;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import java.nio.file.Path;
import java.util.List;

/** 会话级 Git 变更审阅、暂存、提交与 Worktree 回并服务。 */
public final class GitChangesService {
    public record SessionGitStatus(
            boolean isRepo,
            String reason,
            String repoRoot,
            String branch,
            String headCommit,
            List<ChangedFile> files,
            List<RecentCommit> recentCommits,
            SessionWorktree worktree,
            int aheadCount,
            int behindCount) {}

    public record CommitResponse(CommitResult commit, SessionGitStatus status) {}

    public record MergeWorktreeResponse(MergeResult merge, Session session, WorktreeView worktree) {}

    private final GitChangesManager manager;
    private final GitWorktreeStore worktreeStore;
    private final WorktreeService worktrees;
    private final SessionStore sessions;

    public GitChangesService(
            GitChangesManager manager,
            GitWorktreeStore worktreeStore,
            WorktreeService worktrees,
            SessionStore sessions) {
        this.manager = manager;
        this.worktreeStore = worktreeStore;
        this.worktrees = worktrees;
        this.sessions = sessions;
    }

    public SessionGitStatus status(String sessionId) {
        Session session = sessions.snapshot(sessionId).session();
        List<String> directories = WorkspaceRoots.directories(session.workspace());
        if (directories.isEmpty()) {
            return new SessionGitStatus(false, "当前会话未绑定工作区", "", "", "", List.of(), List.of(), null, 0, 0);
        }
        if (directories.size() > 1) {
            return new SessionGitStatus(
                    false, "多目录工作区暂不支持统一 Git 变更面板", "", "", "", List.of(), List.of(), null, 0, 0);
        }
        RepoChanges changes = manager.inspectChanges(Path.of(directories.getFirst()));
        var wtOpt = worktreeStore.find(sessionId);
        int ahead = 0;
        int behind = 0;
        if (wtOpt.isPresent()) {
            WorktreeView view = worktrees.inspect(sessionId);
            if (view.status() != null) {
                ahead = view.status().aheadCount();
                behind = view.status().behindCount();
            }
        }
        return new SessionGitStatus(
                changes.isRepo(),
                changes.reason(),
                changes.repoRoot(),
                changes.branch(),
                changes.headCommit(),
                changes.files(),
                changes.recentCommits(),
                wtOpt.orElse(null),
                ahead,
                behind);
    }

    public FileDiffView diff(String sessionId, String path, boolean staged) {
        Path root = requireSingleDirectory(sessionId);
        return manager.fileDiff(root, path, staged);
    }

    public synchronized SessionGitStatus stage(String sessionId, List<String> paths, boolean all) {
        requireIdle(sessionId);
        manager.stage(requireSingleDirectory(sessionId), paths, all);
        return status(sessionId);
    }

    public synchronized SessionGitStatus unstage(String sessionId, List<String> paths, boolean all) {
        requireIdle(sessionId);
        manager.unstage(requireSingleDirectory(sessionId), paths, all);
        return status(sessionId);
    }

    public synchronized SessionGitStatus discard(String sessionId, String path) {
        requireIdle(sessionId);
        manager.discard(requireSingleDirectory(sessionId), path);
        return status(sessionId);
    }

    public synchronized CommitResponse commit(String sessionId, String message, boolean stageAll) {
        requireIdle(sessionId);
        CommitResult result = manager.commit(requireSingleDirectory(sessionId), message, stageAll);
        return new CommitResponse(result, status(sessionId));
    }

    /** 将当前会话的 Worktree 分支安全合并回主仓库基准分支，并按选项清理 Worktree 与分支。 */
    public synchronized MergeWorktreeResponse mergeWorktree(
            String sessionId, boolean removeWorktreeAfterMerge, boolean deleteBranchAfterMerge) {
        requireIdle(sessionId);
        SessionWorktree wt = worktreeStore
                .find(sessionId)
                .orElseThrow(() -> new HarnessException("NOT_FOUND", "当前会话未开启 Git Worktree 隔离"));
        WorktreeView before = worktrees.inspect(sessionId);
        if (before.status() == null || !before.status().exists()) {
            throw new HarnessException("CONFLICT", "Worktree 目录已缺失，无法执行合并");
        }
        if (before.status().dirtyCount() > 0) {
            throw new HarnessException(
                    "CONFLICT", "Worktree 中还有 " + before.status().dirtyCount() + " 处未提交改动，请先提交后再合并");
        }
        MergeResult merge =
                manager.mergeBranchIntoMainRepo(Path.of(wt.repoRoot()), wt.branchName(), wt.baseRef());
        if (removeWorktreeAfterMerge) {
            var removed = worktrees.remove(sessionId, false, deleteBranchAfterMerge);
            return new MergeWorktreeResponse(merge, removed.session(), removed.worktree());
        }
        Session current = sessions.snapshot(sessionId).session();
        return new MergeWorktreeResponse(merge, current, worktrees.inspect(sessionId));
    }

    private void requireIdle(String sessionId) {
        sessions.snapshot(sessionId);
        if (worktreeStore.hasActiveRun(sessionId)) {
            throw new HarnessException("BUSY", "任务执行中，请等待任务完成后再执行 Git 变更操作");
        }
    }

    private Path requireSingleDirectory(String sessionId) {
        Session session = sessions.snapshot(sessionId).session();
        List<String> directories = WorkspaceRoots.directories(session.workspace());
        if (directories.isEmpty()) throw new HarnessException("INVALID", "当前会话未绑定工作区");
        if (directories.size() > 1) throw new HarnessException("INVALID", "多目录工作区暂不支持统一 Git 变更操作");
        return Path.of(directories.getFirst());
    }
}
