package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:prompt-templates-api-tests;DB_CLOSE_DELAY=-1",
            "harness.run-timeout=5s",
            "harness.model.api-key=",
            "harness.model.name=",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.usage.warm-up=false"
        })
class PromptTemplateApiIntegrationTest {
    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void servesPromptTemplatesForSessionAndWorkspace(@TempDir Path dir) throws Exception {
        Path promptsDir = Files.createDirectories(dir.resolve(".harness/prompts"));
        Files.writeString(
                promptsDir.resolve("pr-review.md"),
                """
                ---
                title: PR 审阅
                description: 审阅当前改动并检查风险
                ---
                请逐文件检查 git diff，列出潜在 Bug 与测试缺口。
                """,
                StandardCharsets.UTF_8);

        JsonNode workspace = postJson("/api/workspaces", Map.of(
                "name", "Template Repo",
                "directories", List.of(dir.toString()),
                "icon", "folder",
                "color", "#4b705b",
                "revision", 0));
        String workspaceId = workspace.get("id").asText();

        JsonNode wsTemplates = getJson("/api/workspaces/" + workspaceId + "/prompt-templates");
        assertThat(wsTemplates.size()).isEqualTo(1);
        assertThat(wsTemplates.get(0).get("id").asText()).isEqualTo("pr-review");
        assertThat(wsTemplates.get(0).get("title").asText()).isEqualTo("PR 审阅");

        JsonNode session = postJson("/api/sessions", Map.of("title", "模板会话", "workspaceId", workspaceId));
        JsonNode sessionTemplates = getJson("/api/sessions/" + session.get("id").asText() + "/prompt-templates");
        assertThat(sessionTemplates.size()).isEqualTo(1);
        assertThat(sessionTemplates.get(0).get("content").asText()).contains("git diff");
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
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isBetween(200, 299);
        return json.readTree(res.body());
    }
}
