package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:worktree-api-tests;DB_CLOSE_DELAY=-1",
            "harness.run-timeout=5s",
            "harness.model.api-key=",
            "harness.model.name=",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.usage.warm-up=false"
        })
class WorktreeApiIntegrationTest {
    @TempDir
    static Path managedWorktrees;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("harness.worktrees.directory", () -> managedWorktrees.toAbsolutePath().toString());
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void checkGit() throws Exception {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) abort("git unavailable");
        } catch (IOException error) {
            abort("git unavailable: " + error.getMessage());
        }
    }

    @Test
    void fullWorktreeLifecycleAndWorkspaceGuards(@TempDir Path temp) throws Exception {
        Path repo = initRepo(temp.resolve("project-a"));
        Path otherDir = Files.createDirectory(temp.resolve("project-b"));

        // 1. 创建工作区和会话
        JsonNode workspace = postJson("/api/workspaces", Map.of(
                "name", "Project A",
                "directories", List.of(repo.toString()),
                "icon", "folder",
                "color", "#4b705b",
                "revision", 0));
        String workspaceId = workspace.get("id").asText();
        long revision = workspace.get("revision").asLong();

        JsonNode session = postJson("/api/sessions", Map.of("title", "Worktree 会话", "workspaceId", workspaceId));
        String sessionId = session.get("id").asText();

        // 2. 检查可开启状态
        JsonNode initial = getJson("/api/sessions/" + sessionId + "/worktree");
        assertThat(initial.get("enabled").asBoolean()).isFalse();
        assertThat(initial.get("eligible").asBoolean()).isTrue();
        assertThat(initial.get("suggestedBranch").asText()).startsWith("harness/wt-");

        // 3. 开启 Worktree 隔离
        JsonNode enabled = postJson("/api/sessions/" + sessionId + "/worktree", Map.of("branchName", "harness/wt-feat"));
        String wtPath = enabled.get("session").get("workspace").asText();
        assertThat(enabled.get("session").get("workspaceId").asText()).isEqualTo(workspaceId);
        assertThat(Path.of(wtPath).toRealPath().startsWith(managedWorktrees.toRealPath())).isTrue();
        assertThat(enabled.get("worktree").get("enabled").asBoolean()).isTrue();
        assertThat(enabled.get("worktree").get("worktree").get("branchName").asText()).isEqualTo("harness/wt-feat");

        // 4. 列表接口可见
        JsonNode list = getJson("/api/worktrees");
        assertThat(list.toString()).contains(sessionId);

        // 5. 隔离期间禁止切换工作区
        HttpResponse<String> switchRes =
                postRaw("/api/sessions/" + sessionId + "/workspace", Map.of("workspaceId", ""));
        assertThat(switchRes.statusCode()).isEqualTo(409);

        // 6. 重命名共享工作区不会覆盖 worktree 会话目录；修改工作区目录则被拒绝
        JsonNode renamedWs = postJson("/api/workspaces/" + workspaceId, Map.of(
                "name", "Project A Renamed",
                "directories", List.of(repo.toString()),
                "icon", "folder",
                "color", "#4b705b",
                "revision", revision));
        JsonNode afterRename = getJson("/api/sessions/" + sessionId);
        assertThat(afterRename.get("session").get("workspace").asText()).isEqualTo(wtPath);

        HttpResponse<String> dirChangeRes = postRaw("/api/workspaces/" + workspaceId, Map.of(
                "name", "Project A Renamed",
                "directories", List.of(otherDir.toString()),
                "icon", "folder",
                "color", "#4b705b",
                "revision", renamedWs.get("revision").asLong()));
        assertThat(dirChangeRes.statusCode()).isEqualTo(409);

        // 7. 修改 worktree 中文件，主仓库保持不变且会话文件预览读取 worktree 内容
        Files.writeString(Path.of(wtPath).resolve("README.md"), "worktree-only content\n", StandardCharsets.UTF_8);
        assertThat(Files.readString(repo.resolve("README.md"), StandardCharsets.UTF_8)).isEqualTo("main content\n");

        JsonNode preview = getJson("/api/sessions/" + sessionId + "/file?root=1&path=README.md");
        assertThat(preview.get("content").asText()).isEqualTo("worktree-only content\n");

        JsonNode dirtyView = getJson("/api/sessions/" + sessionId + "/worktree");
        assertThat(dirtyView.get("status").get("dirtyCount").asInt()).isEqualTo(1);

        // 8. 有未提交改动时非强制移除被拒绝；强制移除并删分支成功且恢复主目录
        HttpResponse<String> failRemove = postRaw(
                "/api/sessions/" + sessionId + "/worktree/remove",
                Map.of("force", false, "deleteBranch", false));
        assertThat(failRemove.statusCode()).isEqualTo(409);

        JsonNode removed = postJson(
                "/api/sessions/" + sessionId + "/worktree/remove",
                Map.of("force", true, "deleteBranch", true));
        assertThat(removed.get("worktree").get("enabled").asBoolean()).isFalse();
        assertThat(Path.of(removed.get("session").get("workspace").asText()).toRealPath())
                .isEqualTo(repo.toRealPath());
        assertThat(Files.exists(Path.of(wtPath))).isFalse();
    }

    @Test
    void createSessionWithWorktreeAndCleanupOnSessionDelete(@TempDir Path temp) throws Exception {
        Path repo = initRepo(temp.resolve("repo-delete"));
        JsonNode created = postJson("/api/sessions", Map.of(
                "title", "一键隔离会话",
                "workspace", repo.toString(),
                "useWorktree", true,
                "branchName", "harness/wt-del"));
        String sessionId = created.get("id").asText();
        Path wtPath = Path.of(created.get("workspace").asText());
        assertThat(Files.isDirectory(wtPath)).isTrue();

        // 制造未提交改动：普通删除应被 409 拦住且保留会话
        Files.writeString(wtPath.resolve("draft.txt"), "unsaved", StandardCharsets.UTF_8);
        HttpResponse<String> blockedDelete = postRaw("/api/sessions/" + sessionId + "/delete", Map.of());
        assertThat(blockedDelete.statusCode()).isEqualTo(409);
        assertThat(Files.isDirectory(wtPath)).isTrue();

        // 强制清理并删分支后，会话与 worktree 目录都应被移除
        HttpResponse<String> forcedDelete = postRaw(
                "/api/sessions/" + sessionId + "/delete",
                Map.of("forceWorktree", true, "deleteBranch", true));
        assertThat(forcedDelete.statusCode()).isEqualTo(204);
        assertThat(Files.exists(wtPath)).isFalse();
        assertThat(gitExit(repo, "show-ref", "--verify", "--quiet", "refs/heads/harness/wt-del"))
                .isNotZero();
    }

    private JsonNode getJson(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET()
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isBetween(200, 299);
        return json.readTree(res.body());
    }

    private JsonNode postJson(String path, Object body) throws Exception {
        HttpResponse<String> res = postRaw(path, body);
        assertThat(res.statusCode()).as(res.body()).isBetween(200, 299);
        return json.readTree(res.body());
    }

    private HttpResponse<String> postRaw(String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static Path initRepo(Path dir) throws Exception {
        Files.createDirectories(dir);
        assertThat(gitExit(dir, "init")).isZero();
        assertThat(gitExit(dir, "config", "user.name", "Harness Test")).isZero();
        assertThat(gitExit(dir, "config", "user.email", "test@example.com")).isZero();
        Files.writeString(dir.resolve("README.md"), "main content\n", StandardCharsets.UTF_8);
        assertThat(gitExit(dir, "add", "README.md")).isZero();
        assertThat(gitExit(dir, "commit", "-m", "initial")).isZero();
        return dir;
    }

    private static int gitExit(Path dir, String... args) throws Exception {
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
        assertThat(p.waitFor(15, TimeUnit.SECONDS)).isTrue();
        return p.exitValue();
    }
}
