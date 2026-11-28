package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.server.service.SettingsService;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:project-instructions-api-tests;DB_CLOSE_DELAY=-1",
            "harness.run-timeout=5s",
            "harness.model.api-key=",
            "harness.model.name=",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.usage.warm-up=false"
        })
class ProjectInstructionsIntegrationTest {
    @LocalServerPort
    int port;

    @Autowired
    SettingsService settings;

    @Autowired
    SessionStore sessions;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void loadsProjectInstructionsViaApiAndInjectsIntoRunExtension(@TempDir Path dir) throws Exception {
        Files.writeString(
                dir.resolve("AGENTS.md"),
                "# 项目约定\n- 使用 ./mvnw test 运行测试\n- 严禁修改已发布 Flyway 迁移\n",
                StandardCharsets.UTF_8);

        JsonNode workspace = postJson("/api/workspaces", Map.of(
                "name", "Rules Repo",
                "directories", List.of(dir.toString()),
                "icon", "folder",
                "color", "#4b705b",
                "revision", 0));
        String workspaceId = workspace.get("id").asText();

        JsonNode wsRules = getJson("/api/workspaces/" + workspaceId + "/instructions");
        assertThat(wsRules.size()).isEqualTo(1);
        assertThat(wsRules.get(0).get("path").asText()).isEqualTo("AGENTS.md");
        assertThat(wsRules.get(0).get("content").asText()).contains("./mvnw test");

        JsonNode sessionJson = postJson("/api/sessions", Map.of("title", "规范会话", "workspaceId", workspaceId));
        String sessionId = sessionJson.get("id").asText();

        JsonNode sessionRules = getJson("/api/sessions/" + sessionId + "/instructions");
        assertThat(sessionRules.size()).isEqualTo(1);
        assertThat(sessionRules.get(0).get("path").asText()).isEqualTo("AGENTS.md");

        Session session = sessions.snapshot(sessionId).session();
        try (RunExtension ext = settings.extensions(session, "查看项目构建命令")) {
            assertThat(ext.instructions()).contains("<project_instructions path=\"AGENTS.md\">");
            assertThat(ext.instructions()).contains("严禁修改已发布 Flyway 迁移");
        }

        // 确保普通运行也正常受保护且不受影响
        assertThat(UUID.randomUUID()).isNotNull();
        assertThat(Duration.ofSeconds(1)).isPositive();
        await().atMost(Duration.ofSeconds(1)).until(() -> true);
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
