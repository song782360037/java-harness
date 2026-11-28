package dev.javaharness.adapters.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.javaharness.spi.HarnessException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitWorktreeManagerTest {
    private static boolean gitAvailable;

    @BeforeAll
    static void detectGit() {
        try {
            Process process = new ProcessBuilder("git", "--version").start();
            gitAvailable = process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception error) {
            gitAvailable = false;
        }
    }

    @Test
    void rejectsInvalidBranchNamesAndUnmanagedPaths(@TempDir Path temp) {
        var manager = new GitWorktreeManager(temp.resolve("worktrees"));
        assertEquals("feature/wt-1", GitWorktreeManager.validateBranchName("feature/wt-1"));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName(""));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName("-bad"));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName("a..b"));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName("feat.lock"));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName("a//b"));
        assertThrows(HarnessException.class, () -> GitWorktreeManager.validateBranchName("bad name"));

        // 拒绝移除托管目录之外的任意路径
        Path outside = temp.resolve("outside");
        HarnessException error = assertThrows(
                HarnessException.class,
                () -> manager.removeWorktree(temp, outside, "b", "HEAD", true, false));
        assertEquals("INVALID", error.code());
    }

    @Test
    void inspectsNonRepoEmptyRepoAndValidRepo(@TempDir Path temp) throws Exception {
        assumeTrue(gitAvailable, "git not available");
        var manager = new GitWorktreeManager(temp.resolve("worktrees"));

        Path plain = Files.createDirectory(temp.resolve("plain"));
        assertFalse(manager.inspectRepo(plain).eligible());

        Path emptyRepo = Files.createDirectory(temp.resolve("empty-repo"));
        runGit(emptyRepo, "init");
        var emptyInspection = manager.inspectRepo(emptyRepo);
        assertFalse(emptyInspection.eligible());
        assertTrue(emptyInspection.reason().contains("提交"));

        Path repo = initRepoWithCommit(temp.resolve("repo"));
        var valid = manager.inspectRepo(repo);
        assertTrue(valid.eligible());
        assertFalse(valid.currentRef().isEmpty());
        assertFalse(valid.headCommit().isEmpty());

        Path nested = Files.createDirectory(repo.resolve("subdir"));
        var nestedInspection = manager.inspectRepo(nested);
        assertFalse(nestedInspection.eligible());
        assertTrue(nestedInspection.reason().contains("根目录"));
    }

    @Test
    void createsIsolatedWorktreeDetectsDirtyAndAheadAndCleansUpSafely(@TempDir Path temp) throws Exception {
        assumeTrue(gitAvailable, "git not available");
        Path repo = initRepoWithCommit(temp.resolve("repo"));
        Path managed = temp.resolve("managed-worktrees");
        var manager = new GitWorktreeManager(managed);

        var created = manager.createWorktree(repo, "session-1", "harness/wt-test", null);
        Path wtPath = Path.of(created.worktreePath());
        assertTrue(Files.isDirectory(wtPath));
        assertEquals("harness/wt-test", created.branchName());

        // 在 worktree 中修改文件不应污染主仓库
        Files.writeString(wtPath.resolve("README.md"), "modified in worktree\n", StandardCharsets.UTF_8);
        assertEquals("hello\n", Files.readString(repo.resolve("README.md"), StandardCharsets.UTF_8));

        var dirtyStatus = manager.inspectWorktree(wtPath, created.baseRef());
        assertTrue(dirtyStatus.exists());
        assertEquals("harness/wt-test", dirtyStatus.branch());
        assertEquals(1, dirtyStatus.dirtyCount());
        assertEquals(0, dirtyStatus.aheadCount());

        // 非强制移除脏 worktree 应被拒绝
        HarnessException dirtyError = assertThrows(
                HarnessException.class,
                () -> manager.removeWorktree(repo, wtPath, created.branchName(), created.baseRef(), false, false));
        assertEquals("CONFLICT", dirtyError.code());
        assertTrue(Files.isDirectory(wtPath));

        // 提交后再检查状态：干净且领先 1 个提交
        runGit(wtPath, "add", "README.md");
        runGit(wtPath, "commit", "-m", "worktree edit");
        var committedStatus = manager.inspectWorktree(wtPath, created.baseRef());
        assertEquals(0, committedStatus.dirtyCount());
        assertEquals(1, committedStatus.aheadCount());

        // 勾选删除未合并分支但未强制移除时，应在删除 worktree 前原子拒绝
        HarnessException unmergedError = assertThrows(
                HarnessException.class,
                () -> manager.removeWorktree(repo, wtPath, created.branchName(), created.baseRef(), false, true));
        assertEquals("CONFLICT", unmergedError.code());
        assertTrue(Files.isDirectory(wtPath));

        // 仅移除 worktree 并保留本地分支应成功
        manager.removeWorktree(repo, wtPath, created.branchName(), created.baseRef(), false, false);
        assertFalse(Files.exists(wtPath));
        // 本地分支仍保留
        assertEquals(0, runGitExit(repo, "show-ref", "--verify", "--quiet", "refs/heads/harness/wt-test"));

        // 再次创建同名分支应冲突
        HarnessException duplicate = assertThrows(
                HarnessException.class,
                () -> manager.createWorktree(repo, "session-2", "harness/wt-test", null));
        assertEquals("CONFLICT", duplicate.code());

        // 强制创建并强制移除 + 删除分支
        var second = manager.createWorktree(repo, "session-2", "harness/wt-force", null);
        Path secondPath = Path.of(second.worktreePath());
        Files.writeString(secondPath.resolve("scratch.txt"), "dirty", StandardCharsets.UTF_8);
        manager.removeWorktree(repo, secondPath, second.branchName(), second.baseRef(), true, true);
        assertFalse(Files.exists(secondPath));
        assertTrue(runGitExit(repo, "show-ref", "--verify", "--quiet", "refs/heads/harness/wt-force") != 0);
    }

    @Test
    void countsPorcelainEntriesIncludingRenames() {
        assertEquals(0, GitWorktreeManager.countPorcelainEntries(""));
        assertEquals(2, GitWorktreeManager.countPorcelainEntries(" M a.txt\0?? b.txt\0"));
        assertEquals(2, GitWorktreeManager.countPorcelainEntries("R  new.txt\0old.txt\0 M c.txt\0"));
    }

    private static Path initRepoWithCommit(Path repo) throws Exception {
        Files.createDirectories(repo);
        runGit(repo, "init");
        runGit(repo, "config", "user.name", "Harness Test");
        runGit(repo, "config", "user.email", "test@example.com");
        Files.writeString(repo.resolve("README.md"), "hello\n", StandardCharsets.UTF_8);
        runGit(repo, "add", "README.md");
        runGit(repo, "commit", "-m", "initial");
        return repo;
    }

    private static void runGit(Path dir, String... args) throws Exception {
        int code = runGitExit(dir, args);
        assertEquals(0, code, "git command failed: " + List.of(args));
    }

    private static int runGitExit(Path dir, String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<String>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment()
                .keySet()
                .removeIf(k -> k.equals("GIT_DIR")
                        || k.equals("GIT_WORK_TREE")
                        || k.equals("GIT_INDEX_FILE")
                        || k.equals("GIT_COMMON_DIR"));
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(15, TimeUnit.SECONDS));
        return p.exitValue();
    }
}
