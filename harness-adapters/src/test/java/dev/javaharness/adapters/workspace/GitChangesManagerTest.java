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

class GitChangesManagerTest {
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
    void inspectsDiffStagesUnstagesDiscardsAndCommits(@TempDir Path temp) throws Exception {
        assumeTrue(gitAvailable, "git not available");
        Path repo = initRepo(temp.resolve("repo"));
        var manager = new GitChangesManager();

        Files.writeString(repo.resolve("README.md"), "updated\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("new-file.txt"), "brand new\n", StandardCharsets.UTF_8);

        var changes = manager.inspectChanges(repo);
        assertTrue(changes.isRepo());
        assertEquals(2, changes.files().size());

        // 未跟踪文件 Diff 与已跟踪文件 Diff
        var untrackedDiff = manager.fileDiff(repo, "new-file.txt", false);
        assertTrue(untrackedDiff.untracked());
        assertTrue(untrackedDiff.patch().contains("+brand new"));

        var trackedDiff = manager.fileDiff(repo, "README.md", false);
        assertFalse(trackedDiff.untracked());
        assertTrue(trackedDiff.patch().contains("+updated"));

        // 暂存、取消暂存、丢弃
        manager.stage(repo, List.of("README.md"), false);
        var stagedDiff = manager.fileDiff(repo, "README.md", true);
        assertTrue(stagedDiff.patch().contains("+updated"));

        manager.unstage(repo, List.of("README.md"), false);
        manager.discard(repo, "new-file.txt");
        assertFalse(Files.exists(repo.resolve("new-file.txt")));

        // 提交全部
        var commit = manager.commit(repo, "update readme", true);
        assertFalse(commit.sha().isEmpty());
        assertEquals("update readme", commit.summary());
        assertEquals(0, manager.inspectChanges(repo).files().size());
    }

    @Test
    void mergesWorktreeBranchAndAbortsOnConflict(@TempDir Path temp) throws Exception {
        assumeTrue(gitAvailable, "git not available");
        Path repo = initRepo(temp.resolve("repo"));
        var wtManager = new GitWorktreeManager(temp.resolve("worktrees"));
        var changes = new GitChangesManager();

        // 1. 干净合并场景
        var wt = wtManager.createWorktree(repo, "wt-clean", "harness/wt-clean", null);
        Path wtPath = Path.of(wt.worktreePath());
        Files.writeString(wtPath.resolve("feature.txt"), "feature ok\n", StandardCharsets.UTF_8);
        changes.commit(wtPath, "add feature", true);

        var merged = changes.mergeBranchIntoMainRepo(repo, wt.branchName(), wt.baseRef());
        assertTrue(merged.merged());
        assertTrue(Files.exists(repo.resolve("feature.txt")));
        wtManager.removeWorktree(repo, wtPath, wt.branchName(), wt.baseRef(), false, true);

        // 2. 冲突场景：自动中止并保护主工作区干净
        var wtConflict = wtManager.createWorktree(repo, "wt-conflict", "harness/wt-conflict", null);
        Path wtConflictPath = Path.of(wtConflict.worktreePath());
        Files.writeString(wtConflictPath.resolve("README.md"), "branch version\n", StandardCharsets.UTF_8);
        changes.commit(wtConflictPath, "branch change", true);

        Files.writeString(repo.resolve("README.md"), "main version\n", StandardCharsets.UTF_8);
        changes.commit(repo, "main change", true);

        HarnessException conflict = assertThrows(
                HarnessException.class,
                () -> changes.mergeBranchIntoMainRepo(repo, wtConflict.branchName(), wtConflict.baseRef()));
        assertEquals("CONFLICT", conflict.code());
        assertEquals(0, changes.inspectChanges(repo).files().size());
        assertEquals("main version\n", Files.readString(repo.resolve("README.md"), StandardCharsets.UTF_8));
    }

    @Test
    void rejectsPathEscape(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        assertThrows(HarnessException.class, () -> GitChangesManager.sanitizeRelativePath(root, "../outside.txt"));
        assertThrows(HarnessException.class, () -> GitChangesManager.sanitizeRelativePath(root, "/abs/path"));
        assertEquals("src/Main.java", GitChangesManager.sanitizeRelativePath(root, "src\\Main.java"));
    }

    private static Path initRepo(Path dir) throws Exception {
        Files.createDirectories(dir);
        assertEquals(0, runGitExit(dir, "init"));
        assertEquals(0, runGitExit(dir, "config", "user.name", "Harness Test"));
        assertEquals(0, runGitExit(dir, "config", "user.email", "test@example.com"));
        assertEquals(0, runGitExit(dir, "config", "core.autocrlf", "false"));
        Files.writeString(dir.resolve("README.md"), "hello\n", StandardCharsets.UTF_8);
        assertEquals(0, runGitExit(dir, "add", "README.md"));
        assertEquals(0, runGitExit(dir, "commit", "-m", "initial"));
        return dir;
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
