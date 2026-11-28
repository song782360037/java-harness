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
            "spring.datasource.url=jdbc:h2:mem:git-changes-api-tests;DB_CLOSE_DELAY=-1",
            "harness.run-timeout=5s",
            "harness.model.api-key=",
            "harness.model.name=",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.usage.warm-up=false"
        })
class GitChangesApiIntegrationTest {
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
    void fullWorktreeDiffCommitMergeAndCleanupFlow(@TempDir Path temp) throws Exception {
        Path repo = initRepo(temp.resolve("repo-flow"));

        JsonNode session = postJson("/api/sessions", Map.of(
                "title", "Git 闭环会话",
                "workspace", repo.toString(),
                "useWorktree", true,
                "branchName", "harness/wt-merge"));
        String sessionId = session.get("id").asText();
        Path wtPath = Path.of(session.get("workspace").asText());

        // 在 Worktree 中修改文件并新增文件
        Files.writeString(wtPath.resolve("README.md"), "updated from worktree\n", StandardCharsets.UTF_8);
        Files.writeString(wtPath.resolve("notes.md"), "hello notes\n", StandardCharsets.UTF_8);

        JsonNode status = getJson("/api/sessions/" + sessionId + "/git/status");
        assertThat(status.get("isRepo").asBoolean()).isTrue();
        assertThat(status.get("files").size()).isEqualTo(2);

        JsonNode diff = getJson("/api/sessions/" + sessionId + "/git/diff?path=README.md&staged=false");
        assertThat(diff.get("patch").asText()).contains("+updated from worktree");

        // 存在未提交改动时禁止直接合并
        HttpResponse<String> dirtyMerge = postRaw(
                "/api/sessions/" + sessionId + "/worktree/merge",
                Map.of("removeWorktree", true, "deleteBranch", true));
        assertThat(dirtyMerge.statusCode()).isEqualTo(409);

        // 通过接口暂存并提交
        postJson("/api/sessions/" + sessionId + "/git/stage", Map.of("paths", List.of("README.md", "notes.md"), "all", false));
        JsonNode committed = postJson(
                "/api/sessions/" + sessionId + "/git/commit",
                Map.of("message", "feat: complete worktree task", "stageAll", false));
        assertThat(committed.get("commit").get("summary").asText()).isEqualTo("feat: complete worktree task");
        assertThat(committed.get("status").get("files").size()).isEqualTo(0);
        assertThat(committed.get("status").get("aheadCount").asInt()).isEqualTo(1);

        // 一键合并回主分支、移除 Worktree 并删除本地分支
        JsonNode merged = postJson(
                "/api/sessions/" + sessionId + "/worktree/merge",
                Map.of("removeWorktree", true, "deleteBranch", true));
        assertThat(merged.get("merge").get("merged").asBoolean()).isTrue();
        assertThat(merged.get("worktree").get("enabled").asBoolean()).isFalse();
        assertThat(Path.of(merged.get("session").get("workspace").asText()).toRealPath())
                .isEqualTo(repo.toRealPath());
        assertThat(Files.exists(wtPath)).isFalse();
        assertThat(Files.readString(repo.resolve("README.md"), StandardCharsets.UTF_8))
                .isEqualTo("updated from worktree\n");
        assertThat(Files.readString(repo.resolve("notes.md"), StandardCharsets.UTF_8)).isEqualTo("hello notes\n");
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
        assertThat(gitExit(dir, "config", "core.autocrlf", "false")).isZero();
        Files.writeString(dir.resolve("README.md"), "initial\n", StandardCharsets.UTF_8);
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
