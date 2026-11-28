package dev.javaharness.adapters.workspace;

import dev.javaharness.spi.HarnessException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 面向工作区/Worktree 的安全 Git 变更审阅与回并执行器：
 * 支持状态枚举、单文件统一差异、暂存/取消暂存、丢弃改动、本地提交以及安全合并 Worktree 分支回主分支。
 */
public final class GitChangesManager {
    private static final int PARSE_LIMIT = 256_000;
    private static final int UNTRACKED_PREVIEW_BYTES = 128 * 1024;

    public record ChangedFile(
            String path,
            String originalPath,
            String status,
            boolean staged,
            boolean unstaged,
            boolean untracked) {}

    public record RecentCommit(String sha, String summary, String relativeTime) {}

    public record RepoChanges(
            boolean isRepo,
            String reason,
            String repoRoot,
            String branch,
            String headCommit,
            List<ChangedFile> files,
            List<RecentCommit> recentCommits) {}

    public record FileDiffView(
            String path, boolean staged, boolean untracked, boolean binary, boolean truncated, String patch) {}

    public record CommitResult(String sha, String summary, String branch) {}

    public record MergeResult(boolean merged, boolean alreadyUpToDate, String headCommit, String message) {}

    private record Execution(int exitCode, String stdout, String stderr, boolean truncated) {}

    private final long timeoutNanos;

    public GitChangesManager() {
        this(Duration.ofSeconds(30));
    }

    public GitChangesManager(Duration timeout) {
        this.timeoutNanos = Objects.requireNonNull(timeout, "timeout").toNanos();
    }

    /** 读取目录的 Git 状态、变更文件列表与最近提交记录。 */
    public RepoChanges inspectChanges(Path directory) {
        Path repoRoot = resolveRepoRootOrNull(directory);
        if (repoRoot == null) {
            return new RepoChanges(false, "当前工作区目录不是 Git 仓库根目录", "", "", "", List.of(), List.of());
        }
        Execution head = runGit(repoRoot, List.of("rev-parse", "--verify", "--short", "HEAD"));
        String headCommit = head.exitCode() == 0 ? firstLine(head.stdout()) : "";
        Execution sym = runGit(repoRoot, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
        String branch = sym.exitCode() == 0 && !firstLine(sym.stdout()).isEmpty()
                ? firstLine(sym.stdout())
                : (headCommit.isEmpty() ? "(unborn)" : "HEAD@" + headCommit);

        Execution status = runGit(repoRoot, List.of("status", "--porcelain=v1", "-z", "-uall"));
        if (status.exitCode() != 0) {
            return new RepoChanges(
                    false, "无法读取 Git 状态：" + shortError(status.stderr()), repoRoot.toString(), branch, headCommit, List.of(), List.of());
        }
        List<ChangedFile> files = parsePorcelain(status.stdout());
        List<RecentCommit> commits = readRecentCommits(repoRoot);
        return new RepoChanges(true, "", repoRoot.toString(), branch, headCommit, files, commits);
    }

    /** 读取单个变更文件的统一 Diff（支持暂存区、工作区与未跟踪新文件）。 */
    public FileDiffView fileDiff(Path directory, String relativePath, boolean staged) {
        Path repoRoot = requireRepoRoot(directory);
        String safePath = sanitizeRelativePath(repoRoot, relativePath);
        boolean tracked = runGit(repoRoot, List.of("ls-files", "--error-unmatch", "--", safePath)).exitCode() == 0;
        if (!tracked && !staged) {
            return untrackedDiff(repoRoot, safePath);
        }
        var args = new ArrayList<String>(List.of("diff"));
        if (staged) args.add("--staged");
        args.addAll(List.of("--no-color", "--no-textconv", "--no-ext-diff", "--", safePath));
        Execution diff = runGit(repoRoot, args);
        if (diff.exitCode() != 0) {
            throw new HarnessException("INVALID", "无法读取文件差异：" + shortError(diff.stderr()));
        }
        String patch = diff.stdout();
        boolean binary = patch.contains("Binary files ") && patch.contains(" differ");
        return new FileDiffView(safePath, staged, false, binary, diff.truncated(), patch);
    }

    /** 暂存指定文件或全部改动。 */
    public void stage(Path directory, List<String> paths, boolean all) {
        Path repoRoot = requireRepoRoot(directory);
        Execution exec;
        if (all || paths == null || paths.isEmpty()) {
            exec = runGit(repoRoot, List.of("add", "-A"));
        } else {
            var args = new ArrayList<String>(List.of("add", "--"));
            for (String p : paths) args.add(sanitizeRelativePath(repoRoot, p));
            exec = runGit(repoRoot, args);
        }
        if (exec.exitCode() != 0) {
            throw new HarnessException("CONFLICT", "暂存改动失败：" + shortError(exec.stderr()));
        }
    }

    /** 取消暂存指定文件或全部已暂存改动。 */
    public void unstage(Path directory, List<String> paths, boolean all) {
        Path repoRoot = requireRepoRoot(directory);
        boolean hasHead = runGit(repoRoot, List.of("rev-parse", "--verify", "--quiet", "HEAD")).exitCode() == 0;
        Execution exec;
        if (all || paths == null || paths.isEmpty()) {
            exec = hasHead
                    ? runGit(repoRoot, List.of("reset", "HEAD"))
                    : runGit(repoRoot, List.of("rm", "-r", "--cached", "--quiet", "."));
        } else {
            var args = new ArrayList<String>(hasHead ? List.of("reset", "HEAD", "--") : List.of("rm", "--cached", "--"));
            for (String p : paths) args.add(sanitizeRelativePath(repoRoot, p));
            exec = runGit(repoRoot, args);
        }
        if (exec.exitCode() != 0) {
            throw new HarnessException("CONFLICT", "取消暂存失败：" + shortError(exec.stderr()));
        }
    }

    /** 丢弃单个文件的未暂存工作区改动（未跟踪文件将被删除）。 */
    public void discard(Path directory, String relativePath) {
        Path repoRoot = requireRepoRoot(directory);
        String safePath = sanitizeRelativePath(repoRoot, relativePath);
        boolean tracked = runGit(repoRoot, List.of("ls-files", "--error-unmatch", "--", safePath)).exitCode() == 0;
        if (!tracked) {
            Path target = repoRoot.resolve(safePath).normalize();
            if (!target.startsWith(repoRoot) || target.equals(repoRoot)) {
                throw new HarnessException("INVALID", "无效的文件路径");
            }
            try {
                Files.deleteIfExists(target);
            } catch (IOException error) {
                throw new HarnessException("CONFLICT", "无法删除未跟踪文件：" + error.getMessage());
            }
            return;
        }
        Execution exec = runGit(repoRoot, List.of("checkout", "--", safePath));
        if (exec.exitCode() != 0) {
            throw new HarnessException("CONFLICT", "丢弃文件改动失败：" + shortError(exec.stderr()));
        }
    }

    /** 提交当前暂存区改动（可选先自动暂存全部改动）。 */
    public CommitResult commit(Path directory, String message, boolean stageAll) {
        Path repoRoot = requireRepoRoot(directory);
        String normalized = message == null ? "" : message.strip();
        if (normalized.isEmpty() || normalized.length() > 4000) {
            throw new HarnessException("INVALID", "提交说明不能为空，且不超过 4000 个字符");
        }
        if (stageAll) {
            stage(repoRoot, List.of(), true);
        }
        Execution stagedCheck = runGit(repoRoot, List.of("diff", "--cached", "--quiet"));
        if (stagedCheck.exitCode() == 0) {
            throw new HarnessException("CONFLICT", "没有已暂存的改动可供提交");
        }
        Execution commit = runGit(repoRoot, List.of("commit", "-m", normalized));
        if (commit.exitCode() != 0) {
            throw new HarnessException("CONFLICT", "Git 提交失败：" + shortError(commit.stderr().isEmpty() ? commit.stdout() : commit.stderr()));
        }
        String sha = firstLine(runGit(repoRoot, List.of("rev-parse", "--short", "HEAD")).stdout());
        String summary = firstLine(runGit(repoRoot, List.of("log", "-1", "--format=%s")).stdout());
        String branch = firstLine(runGit(repoRoot, List.of("symbolic-ref", "--quiet", "--short", "HEAD")).stdout());
        return new CommitResult(sha, summary, branch);
    }

    /**
     * 安全地将 Worktree 分支合并回主仓库的目标基准分支：
     * 要求主仓库工作树干净且当前正好位于目标基准分支；发生冲突时自动执行 merge --abort 保护现场。
     */
    public MergeResult mergeBranchIntoMainRepo(Path repoRoot, String sourceBranch, String expectedBaseBranch) {
        Path realRepo = requireRepoRoot(repoRoot);
        String validSource = GitWorktreeManager.validateBranchName(sourceBranch);
        String validTarget = GitWorktreeManager.validateBaseRef(expectedBaseBranch);
        if (runGit(realRepo, List.of("show-ref", "--verify", "--quiet", "refs/heads/" + validSource)).exitCode() != 0) {
            throw new HarnessException("NOT_FOUND", "源分支「" + validSource + "」不存在");
        }
        Execution status = runGit(realRepo, List.of("status", "--porcelain=v1", "-z"));
        if (status.exitCode() != 0 || GitWorktreeManager.countPorcelainEntries(status.stdout()) > 0) {
            throw new HarnessException("CONFLICT", "主工作区存在未提交改动，请先提交或清理主工作区后再合并");
        }
        Execution currentSym = runGit(realRepo, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
        String currentBranch = currentSym.exitCode() == 0 ? firstLine(currentSym.stdout()) : "";
        if (currentBranch.isEmpty()) {
            throw new HarnessException("CONFLICT", "主工作区当前处于游离 HEAD 状态，请先切换到目标分支后再合并");
        }
        if (!currentBranch.equals(validTarget)) {
            throw new HarnessException(
                    "CONFLICT",
                    "主工作区当前位于分支「" + currentBranch + "」，与目标基准分支「" + validTarget + "」不一致，请先切换后再合并");
        }
        Execution ancestor =
                runGit(realRepo, List.of("merge-base", "--is-ancestor", "refs/heads/" + validSource, "HEAD"));
        if (ancestor.exitCode() == 0) {
            String sha = firstLine(runGit(realRepo, List.of("rev-parse", "--short", "HEAD")).stdout());
            return new MergeResult(false, true, sha, "分支「" + validSource + "」的改动已全部包含在「" + currentBranch + "」中");
        }
        Execution merge = runGit(realRepo, List.of("merge", "--no-edit", validSource));
        if (merge.exitCode() != 0) {
            runGit(realRepo, List.of("merge", "--abort"));
            String detail = shortError(merge.stderr().isEmpty() ? merge.stdout() : merge.stderr());
            throw new HarnessException("CONFLICT", "合并存在冲突，已自动中止以保护主工作区：" + detail);
        }
        String sha = firstLine(runGit(realRepo, List.of("rev-parse", "--short", "HEAD")).stdout());
        return new MergeResult(true, false, sha, "已成功将分支「" + validSource + "」合并到「" + currentBranch + "」");
    }

    /** 解析 git status --porcelain=v1 -z -uall 为结构化变更文件列表。 */
    static List<ChangedFile> parsePorcelain(String raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        var fields = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) != '\0') continue;
            fields.add(raw.substring(start, i));
            start = i + 1;
        }
        if (start < raw.length()) fields.add(raw.substring(start));
        var files = new ArrayList<ChangedFile>();
        for (int i = 0; i < fields.size(); i++) {
            String entry = fields.get(i);
            if (entry.length() < 4 || entry.charAt(2) != ' ') continue;
            char x = entry.charAt(0);
            char y = entry.charAt(1);
            String path = entry.substring(3);
            String originalPath = "";
            if ((x == 'R' || x == 'C' || y == 'R' || y == 'C') && i + 1 < fields.size()) {
                originalPath = fields.get(++i);
            }
            boolean untracked = x == '?' && y == '?';
            boolean staged = !untracked && x != ' ' && x != '!';
            boolean unstaged = !untracked && y != ' ' && y != '!';
            String status = untracked ? "?" : (x != ' ' ? String.valueOf(x) : String.valueOf(y));
            files.add(new ChangedFile(path, originalPath, status, staged, unstaged, untracked));
        }
        return files;
    }

    private FileDiffView untrackedDiff(Path repoRoot, String safePath) {
        Path file = repoRoot.resolve(safePath).normalize();
        if (!file.startsWith(repoRoot) || !Files.isRegularFile(file)) {
            throw new HarnessException("NOT_FOUND", "未找到目标文件");
        }
        try {
            long size = Files.size(file);
            boolean truncated = size > UNTRACKED_PREVIEW_BYTES;
            byte[] bytes;
            try (InputStream in = Files.newInputStream(file)) {
                bytes = in.readNBytes(UNTRACKED_PREVIEW_BYTES);
            }
            for (byte b : bytes) {
                if (b == 0) {
                    return new FileDiffView(safePath, false, true, true, truncated, "");
                }
            }
            String content = new String(bytes, StandardCharsets.UTF_8);
            String[] lines = content.split("\r?\n", -1);
            var sb = new StringBuilder();
            sb.append("--- /dev/null\n+++ b/").append(safePath).append('\n');
            sb.append("@@ -0,0 +1,").append(lines.length).append(" @@\n");
            for (String line : lines) {
                sb.append('+').append(line).append('\n');
            }
            return new FileDiffView(safePath, false, true, false, truncated, sb.toString());
        } catch (IOException error) {
            throw new HarnessException("INVALID", "无法读取未跟踪文件内容");
        }
    }

    private List<RecentCommit> readRecentCommits(Path repoRoot) {
        Execution log = runGit(repoRoot, List.of("log", "-n", "6", "--format=%h%x1f%s%x1f%cr"));
        if (log.exitCode() != 0 || log.stdout().isBlank()) return List.of();
        var commits = new ArrayList<RecentCommit>();
        for (String line : log.stdout().lines().toList()) {
            String[] parts = line.split("\u001f", -1);
            if (parts.length == 3) {
                commits.add(new RecentCommit(parts[0].strip(), parts[1].strip(), parts[2].strip()));
            }
        }
        return commits;
    }

    private Path requireRepoRoot(Path directory) {
        Path root = resolveRepoRootOrNull(directory);
        if (root == null) throw new HarnessException("INVALID", "当前工作区目录不是 Git 仓库根目录");
        return root;
    }

    private Path resolveRepoRootOrNull(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return null;
        try {
            Path realDir = directory.toRealPath();
            Execution top = runGit(realDir, List.of("rev-parse", "--show-toplevel"));
            if (top.exitCode() != 0) return null;
            String line = firstLine(top.stdout());
            if (line.isEmpty()) return null;
            Path repoRoot = Path.of(line).toRealPath();
            return Files.isSameFile(realDir, repoRoot) ? repoRoot : null;
        } catch (IOException error) {
            return null;
        }
    }

    static String sanitizeRelativePath(Path repoRoot, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new HarnessException("INVALID", "文件路径不能为空");
        }
        if (relativePath.indexOf('\0') >= 0) {
            throw new HarnessException("INVALID", "文件路径包含非法字符");
        }
        String normalized = relativePath.replace('\\', '/').strip();
        if (normalized.startsWith("/") || normalized.startsWith("-")) {
            throw new HarnessException("INVALID", "仅支持仓库内相对路径");
        }
        Path candidate = repoRoot.resolve(normalized).normalize();
        if (!candidate.startsWith(repoRoot) || candidate.equals(repoRoot)) {
            throw new HarnessException("INVALID", "路径超出当前 Git 仓库范围");
        }
        return repoRoot.relativize(candidate).toString().replace('\\', '/');
    }

    private Execution runGit(Path workingDir, List<String> arguments) {
        var command = new ArrayList<String>(List.of(
                "git",
                "--no-pager",
                "--no-optional-locks",
                "--literal-pathspecs",
                "-c",
                "core.quotepath=false",
                "-c",
                "core.fsmonitor=false"));
        command.addAll(arguments);
        var builder = new ProcessBuilder(command).directory(workingDir.toFile());
        var env = builder.environment();
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        env.keySet()
                .removeIf(key -> key.equalsIgnoreCase("HARNESS_MODEL_API_KEY")
                        || key.equals("GIT_DIR")
                        || key.equals("GIT_WORK_TREE")
                        || key.equals("GIT_INDEX_FILE")
                        || key.equals("GIT_COMMON_DIR")
                        || key.equals("GIT_OBJECT_DIRECTORY")
                        || key.equals("GIT_ALTERNATE_OBJECT_DIRECTORIES"));
        try {
            Process process = builder.start();
            var out = new BoundedOutput(PARSE_LIMIT);
            var err = new BoundedOutput(8192);
            Thread outThread = Thread.ofVirtual().start(() -> read(process.getInputStream(), out));
            Thread errThread = Thread.ofVirtual().start(() -> read(process.getErrorStream(), err));
            process.getOutputStream().close();
            boolean finished = process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS);
            if (!finished) {
                terminate(process);
                return new Execution(-1, out.raw(), "git 命令执行超时", out.truncated);
            }
            outThread.join(2000);
            errThread.join(2000);
            return new Execution(process.exitValue(), out.raw(), err.raw(), out.truncated);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Execution(-1, "", "git 命令被中断", false);
        } catch (IOException error) {
            return new Execution(-1, "", "无法启动 git，请确认本机已安装 Git", false);
        }
    }

    private static void read(InputStream input, BoundedOutput sink) {
        try (var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            char[] buffer = new char[2048];
            int count;
            while ((count = reader.read(buffer)) != -1) sink.add(new String(buffer, 0, count));
        } catch (IOException ignored) {
            /* 保留已读取的有界输出。 */
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) process.destroyForcibly();
        try {
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String firstLine(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.lines().findFirst().orElse("").strip();
    }

    private static String shortError(String stderr) {
        String cleaned = stderr == null ? "" : stderr.strip();
        if (cleaned.isEmpty()) return "未知错误";
        return cleaned.length() > 300 ? cleaned.substring(0, 300) + "…" : cleaned;
    }
}
