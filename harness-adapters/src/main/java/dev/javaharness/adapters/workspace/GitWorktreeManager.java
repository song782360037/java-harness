package dev.javaharness.adapters.workspace;

import dev.javaharness.spi.HarnessException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 安全的 Git Worktree 本地执行器：统一清理继承的 Git 环境变量、禁用外部钩子/分页器与目录逃逸，
 * 仅允许在受控的托管根目录下创建或移除 Worktree。
 */
public final class GitWorktreeManager {
    private static final Pattern SAFE_BRANCH = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}$");
    private static final Pattern SAFE_REF = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}$");
    private static final Pattern SAFE_DIR_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");
    private static final int PARSE_LIMIT = 256_000;

    public record RepoInspection(
            boolean eligible, String repoRoot, String currentRef, String headCommit, String reason) {}

    public record WorktreeCreated(
            String repoRoot, String worktreePath, String branchName, String baseRef, String headCommit) {}

    public record WorktreeStatus(
            boolean exists, String branch, String headCommit, int dirtyCount, int aheadCount, int behindCount) {}

    private record Execution(int exitCode, String stdout, String stderr, boolean truncated) {}

    private final Path managedRoot;
    private final long timeoutNanos;

    public GitWorktreeManager(Path managedRoot) {
        this(managedRoot, Duration.ofSeconds(30));
    }

    public GitWorktreeManager(Path managedRoot, Duration timeout) {
        this.managedRoot = Objects.requireNonNull(managedRoot, "managedRoot")
                .toAbsolutePath()
                .normalize();
        this.timeoutNanos = Objects.requireNonNull(timeout, "timeout").toNanos();
    }

    public Path managedRoot() {
        return managedRoot;
    }

    /** 检查目录是否是具备至少一次提交的 Git 仓库根目录。 */
    public RepoInspection inspectRepo(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return new RepoInspection(false, "", "", "", "工作区目录不存在或不可访问");
        }
        Path realDir;
        try {
            realDir = directory.toRealPath();
        } catch (IOException error) {
            return new RepoInspection(false, "", "", "", "无法解析工作区目录路径");
        }
        Execution top = runGit(realDir, List.of("rev-parse", "--show-toplevel"));
        if (top.exitCode() != 0) {
            return new RepoInspection(false, "", "", "", "当前工作区目录不是 Git 仓库");
        }
        String topLine = firstLine(top.stdout());
        if (topLine.isEmpty()) {
            return new RepoInspection(false, "", "", "", "无法识别 Git 仓库根目录");
        }
        try {
            Path repoRoot = Path.of(topLine).toRealPath();
            if (!Files.isSameFile(realDir, repoRoot)) {
                return new RepoInspection(
                        false, repoRoot.toString(), "", "", "请将工作区指向 Git 仓库根目录后再开启 Worktree 隔离");
            }
            Execution head = runGit(repoRoot, List.of("rev-parse", "--verify", "--short", "HEAD"));
            if (head.exitCode() != 0 || firstLine(head.stdout()).isEmpty()) {
                return new RepoInspection(
                        false, repoRoot.toString(), "", "", "Git 仓库尚未产生任何提交，请先提交一次后再开启 Worktree 隔离");
            }
            String headCommit = firstLine(head.stdout());
            Execution branch = runGit(repoRoot, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
            String currentRef =
                    branch.exitCode() == 0 && !firstLine(branch.stdout()).isEmpty()
                            ? firstLine(branch.stdout())
                            : headCommit;
            return new RepoInspection(true, repoRoot.toString(), currentRef, headCommit, "");
        } catch (IOException error) {
            return new RepoInspection(false, "", "", "", "无法解析 Git 仓库路径");
        }
    }

    /** 在受控托管目录下为指定 Git 仓库创建新的独立 Worktree 与本地分支。 */
    public WorktreeCreated createWorktree(
            Path repoDirectory, String directoryName, String branchName, String baseRef) {
        RepoInspection inspection = inspectRepo(repoDirectory);
        if (!inspection.eligible()) {
            throw new HarnessException("INVALID", inspection.reason());
        }
        Path repoRoot = Path.of(inspection.repoRoot());
        String validBranch = validateBranchName(branchName);
        String resolvedBase =
                baseRef == null || baseRef.isBlank() ? inspection.currentRef() : validateBaseRef(baseRef);
        Path targetDir = resolveManagedTarget(directoryName);
        if (Files.exists(targetDir)) {
            throw new HarnessException("CONFLICT", "目标 Worktree 目录已存在，请先清理后再试");
        }
        Execution baseCheck = runGit(repoRoot, List.of("rev-parse", "--verify", "--quiet", resolvedBase + "^{commit}"));
        if (baseCheck.exitCode() != 0) {
            throw new HarnessException("INVALID", "基准分支或提交「" + resolvedBase + "」不存在");
        }
        if (branchExists(repoRoot, validBranch)) {
            throw new HarnessException("CONFLICT", "本地分支「" + validBranch + "」已存在，请更换分支名");
        }
        try {
            Files.createDirectories(targetDir.getParent());
        } catch (IOException error) {
            throw new HarnessException("INVALID", "无法创建 Worktree 托管目录");
        }
        Execution add = runGit(repoRoot, List.of("worktree", "add", "-b", validBranch, targetDir.toString(), resolvedBase));
        if (add.exitCode() != 0) {
            deleteQuietly(targetDir);
            runGit(repoRoot, List.of("worktree", "prune"));
            throw new HarnessException("CONFLICT", "创建 Git Worktree 失败：" + shortError(add.stderr()));
        }
        Path realTarget;
        try {
            realTarget = targetDir.toRealPath();
        } catch (IOException error) {
            realTarget = targetDir;
        }
        String headCommit = firstLine(runGit(realTarget, List.of("rev-parse", "--short", "HEAD")).stdout());
        return new WorktreeCreated(
                repoRoot.toString(), realTarget.toString(), validBranch, resolvedBase, headCommit);
    }

    /** 读取指定 Worktree 的实时 Git 状态（分支、HEAD、未提交改动数、领先/落后提交数）。 */
    public WorktreeStatus inspectWorktree(Path worktreePath, String baseRef) {
        if (worktreePath == null || !Files.isDirectory(worktreePath)) {
            return new WorktreeStatus(false, "", "", 0, 0, 0);
        }
        Execution status = runGit(worktreePath, List.of("status", "--porcelain=v1", "-z"));
        int dirty = status.exitCode() == 0 ? countPorcelainEntries(status.stdout()) : 0;
        Execution head = runGit(worktreePath, List.of("rev-parse", "--short", "HEAD"));
        String headCommit = head.exitCode() == 0 ? firstLine(head.stdout()) : "";
        Execution sym = runGit(worktreePath, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
        String branch = sym.exitCode() == 0 && !firstLine(sym.stdout()).isEmpty()
                ? firstLine(sym.stdout())
                : (headCommit.isEmpty() ? "" : "HEAD@" + headCommit);
        int ahead = 0;
        int behind = 0;
        if (baseRef != null && !baseRef.isBlank() && isValidRefSyntax(baseRef.strip())) {
            Execution counts = runGit(worktreePath, List.of("rev-list", "--left-right", "--count", baseRef.strip() + "...HEAD"));
            if (counts.exitCode() == 0) {
                String line = firstLine(counts.stdout());
                String[] parts = line.split("\\s+");
                if (parts.length == 2) {
                    try {
                        behind = Integer.parseInt(parts[0]);
                        ahead = Integer.parseInt(parts[1]);
                    } catch (NumberFormatException ignored) {
                        /* 保持默认 0。 */
                    }
                }
            }
        }
        return new WorktreeStatus(true, branch, headCommit, dirty, ahead, behind);
    }

    /** 安全移除受控目录下的 Worktree，并按选项清理本地分支。 */
    public void removeWorktree(
            Path repoRoot, Path worktreePath, String branchName, String baseRef, boolean force, boolean deleteBranch) {
        Path target = requireManagedPath(worktreePath);
        boolean repoExists = repoRoot != null && Files.isDirectory(repoRoot);
        if (!force) {
            if (Files.isDirectory(target)) {
                WorktreeStatus current = inspectWorktree(target, baseRef);
                if (current.dirtyCount() > 0) {
                    throw new HarnessException(
                            "CONFLICT", "Worktree 中仍有 " + current.dirtyCount() + " 处未提交改动，请先提交或选择强制移除");
                }
            }
            if (deleteBranch
                    && repoExists
                    && branchName != null
                    && !branchName.isBlank()
                    && branchExists(repoRoot, branchName)) {
                String compareRef = resolveCompareRef(repoRoot, baseRef);
                Execution merged =
                        runGit(repoRoot, List.of("merge-base", "--is-ancestor", "refs/heads/" + branchName, compareRef));
                if (merged.exitCode() != 0) {
                    throw new HarnessException(
                            "CONFLICT",
                            "分支「" + branchName + "」包含尚未合并到 " + compareRef + " 的提交，请先合并或选择强制移除");
                }
            }
        }
        if (repoExists && Files.exists(target)) {
            var args = new ArrayList<String>(List.of("worktree", "remove"));
            if (force) args.add("--force");
            args.add(target.toString());
            Execution removed = runGit(repoRoot, args);
            if (removed.exitCode() != 0) {
                if (!force) {
                    throw new HarnessException("CONFLICT", "移除 Git Worktree 失败：" + shortError(removed.stderr()));
                }
                // 某些平台在 locked 或只读文件场景下需要第二次 --force 或直接清理托管目录后 prune。
                runGit(repoRoot, List.of("worktree", "remove", "--force", "--force", target.toString()));
                if (Files.exists(target)) deleteQuietly(target);
            }
        } else if (Files.exists(target)) {
            deleteQuietly(target);
        }
        if (repoExists) {
            runGit(repoRoot, List.of("worktree", "prune"));
        }
        if (deleteBranch
                && repoExists
                && branchName != null
                && !branchName.isBlank()
                && branchExists(repoRoot, branchName)) {
            Execution deleted = runGit(repoRoot, List.of("branch", force ? "-D" : "-d", branchName));
            if (deleted.exitCode() != 0) {
                throw new HarnessException("CONFLICT", "Worktree 已移除，但删除本地分支失败：" + shortError(deleted.stderr()));
            }
        }
    }

    public static String validateBranchName(String branchName) {
        String normalized = branchName == null ? "" : branchName.strip();
        if (normalized.isEmpty() || !isValidRefSyntax(normalized) || !SAFE_BRANCH.matcher(normalized).matches()) {
            throw new HarnessException("INVALID", "分支名格式无效，仅支持字母、数字及 . _ / -，且不能包含 .. 或以 . / 结尾");
        }
        return normalized;
    }

    public static String validateBaseRef(String baseRef) {
        String normalized = baseRef == null ? "" : baseRef.strip();
        if (normalized.isEmpty() || !isValidRefSyntax(normalized) || !SAFE_REF.matcher(normalized).matches()) {
            throw new HarnessException("INVALID", "基准分支或提交引用格式无效");
        }
        return normalized;
    }

    static boolean isValidRefSyntax(String value) {
        if (value == null || value.isEmpty() || value.length() > 120) return false;
        if (value.startsWith("-") || value.startsWith(".") || value.startsWith("/")) return false;
        if (value.endsWith(".") || value.endsWith("/") || value.endsWith(".lock")) return false;
        if (value.contains("..") || value.contains("//") || value.contains("@{") || value.contains("\\")) return false;
        for (String segment : value.split("/")) {
            if (segment.isEmpty() || segment.startsWith(".") || segment.endsWith(".") || segment.endsWith(".lock")) {
                return false;
            }
        }
        return true;
    }

    /** 解析 git status --porcelain=v1 -z 的真实改动条目数，正确跳过重命名/复制的源路径字段。 */
    static int countPorcelainEntries(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        var fields = new ArrayList<String>();
        int start = 0;
        for (int index = 0; index < raw.length(); index++) {
            if (raw.charAt(index) != '\0') continue;
            fields.add(raw.substring(start, index));
            start = index + 1;
        }
        if (start < raw.length()) fields.add(raw.substring(start));
        int count = 0;
        for (int index = 0; index < fields.size(); index++) {
            String entry = fields.get(index);
            if (entry.length() < 3) continue;
            count++;
            char x = entry.charAt(0);
            char y = entry.charAt(1);
            if (x == 'R' || x == 'C' || y == 'R' || y == 'C') index++;
        }
        return count;
    }

    private Path resolveManagedTarget(String directoryName) {
        String normalized = directoryName == null ? "" : directoryName.strip();
        if (!SAFE_DIR_NAME.matcher(normalized).matches() || normalized.equals(".") || normalized.equals("..")) {
            throw new HarnessException("INVALID", "无效的 Worktree 目录名");
        }
        Path candidate = managedRoot.resolve(normalized).normalize();
        if (!candidate.startsWith(managedRoot) || candidate.equals(managedRoot)) {
            throw new HarnessException("INVALID", "Worktree 路径超出受控目录范围");
        }
        return candidate;
    }

    private Path requireManagedPath(Path path) {
        if (path == null) throw new HarnessException("INVALID", "缺少 Worktree 路径");
        Path normalized = path.toAbsolutePath().normalize();
        Path rootCompare = managedRoot;
        try {
            if (Files.exists(managedRoot)) rootCompare = managedRoot.toRealPath();
        } catch (IOException ignored) {
            /* 使用已规范化的 managedRoot 兜底比较。 */
        }
        Path candidateCompare = normalized;
        try {
            if (Files.exists(normalized)) candidateCompare = normalized.toRealPath();
        } catch (IOException ignored) {
            /* 目录可能已被外部删除，保留规范化路径继续校验。 */
        }
        boolean underNormalized = normalized.startsWith(managedRoot) && !normalized.equals(managedRoot);
        boolean underReal = candidateCompare.startsWith(rootCompare) && !candidateCompare.equals(rootCompare);
        if (!underNormalized && !underReal) {
            throw new HarnessException("INVALID", "拒绝操作受控 Worktree 目录之外的路径");
        }
        return normalized;
    }

    private boolean branchExists(Path repoRoot, String branchName) {
        return runGit(repoRoot, List.of("show-ref", "--verify", "--quiet", "refs/heads/" + branchName)).exitCode()
                == 0;
    }

    private String resolveCompareRef(Path repoRoot, String baseRef) {
        if (baseRef != null && !baseRef.isBlank() && isValidRefSyntax(baseRef.strip())) {
            if (runGit(repoRoot, List.of("rev-parse", "--verify", "--quiet", baseRef.strip() + "^{commit}")).exitCode()
                    == 0) {
                return baseRef.strip();
            }
        }
        return "HEAD";
    }

    private Execution runGit(Path workingDir, List<String> arguments) {
        var command = new ArrayList<String>(List.of(
                "git",
                "--no-pager",
                "--no-optional-locks",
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
            return new Execution(-1, "", "无法启动 git，请确认本机已安装 Git 并在 PATH 中可用", false);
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

    private static void deleteQuietly(Path target) {
        if (target == null || !Files.exists(target)) return;
        try {
            Files.walkFileTree(target, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try {
                        file.toFile().setWritable(true);
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                        /* 尽最大努力清理残留文件。 */
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    try {
                        dir.toFile().setWritable(true);
                        Files.deleteIfExists(dir);
                    } catch (IOException ignored) {
                        /* 尽最大努力清理残留目录。 */
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            /* 忽略清理异常。 */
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
