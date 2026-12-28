package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.SimulatedModelProvider;
import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.spi.model.ModelInfo;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunConfigurationSource;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.workspace.FileChange;
import dev.javaharness.spi.workspace.WorkspaceTools;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:checkpoint-api-tests;DB_CLOSE_DELAY=-1",
            "harness.run-timeout=5s",
            "harness.model.api-key=",
            "harness.model.name=",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.usage.warm-up=false"
        })
@Import(SessionCheckpointApiIntegrationTest.FixtureConfiguration.class)
class SessionCheckpointApiIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureConfiguration {
        @Bean
        @Primary
        RunConfigurationSource testConfiguration() {
            ModelProvider provider = new ModelProvider() {
                @Override
                public ModelInfo info() {
                    return new ModelInfo("test-provider", "test-model", true);
                }

                @Override
                public void stream(
                        ModelRequest request, Cancellation cancellation, java.util.function.Consumer<String> onText) {
                    onText.accept("reply:" + request.messages().getLast().content());
                }
            };
            return () -> new RunConfiguration(
                    provider.info(),
                    Duration.ofSeconds(5),
                    32000,
                    32,
                    workspace -> new RunConfiguration.Resources(provider, WorkspaceTools.disabled(), () -> {}));
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    SessionStore store;

    @Autowired
    FileChangeService fileChanges;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void forksAtCheckpointAndContinuesConversationHistory() throws Exception {
        JsonNode created = postJson("/api/sessions", Map.of("title", "架构讨论", "workspace", ""));
        String sessionId = created.get("id").asText();

        String run1 = submitAndWait(sessionId, "第一轮问题");
        submitAndWait(sessionId, "第二轮问题");

        // 从第一轮分叉出新会话
        JsonNode forked =
                postJson("/api/sessions/" + sessionId + "/fork", Map.of("throughRunId", run1, "title", "方案 B 分支"));
        assertThat(forked.get("copiedRuns").asInt()).isEqualTo(1);
        String forkedId = forked.get("session").get("id").asText();
        assertThat(forked.get("session").get("title").asText()).isEqualTo("方案 B 分支");

        JsonNode forkedSnap = getJson("/api/sessions/" + forkedId);
        assertThat(forkedSnap.get("runs").size()).isEqualTo(1);
        assertThat(forkedSnap.get("runs").get(0).get("prompt").asText()).isEqualTo("第一轮问题");

        // 在分叉会话继续提问，验证历史上下文连续
        String nextRunId = submitAndWait(forkedId, "沿着方案 B 继续");
        JsonNode modelReq = getJson("/api/runs/" + nextRunId + "/model-request");
        assertThat(modelReq.get("messages").toString()).contains("第一轮问题");
        assertThat(modelReq.get("messages").toString()).doesNotContain("第二轮问题");

        // 原会话未受影响
        JsonNode originSnap = getJson("/api/sessions/" + sessionId);
        assertThat(originSnap.get("runs").size()).isEqualTo(2);
    }

    @Test
    void rewindChecksEveryFileBeforeRevertingAny(@TempDir Path workspace) throws Exception {
        Session session = store.createSession("回退预检", workspace.toRealPath().toString());
        Run run = store.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "生成两个文件",
                        "NORMAL",
                        new SimulatedModelProvider(1).info())
                .run();
        store.transition(run.id(), RunStatus.RUNNING, "");
        for (String path : List.of("first.txt", "second.txt")) {
            fileChanges.propose(run.id(), path, session.workspace(), path, "create", "", "generated");
        }
        store.completeRun(run.id(), List.of(new ModelMessage("user", "生成两个文件"), new ModelMessage("assistant", "ok")));
        var changes = fileChanges.list(run.id());
        for (FileChange change : changes) fileChanges.apply(change.id());
        Files.writeString(workspace.resolve(changes.getFirst().path()), "IDE edit");
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/sessions/" + session.id() + "/rewind"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                        Map.of("targetRunId", run.id(), "inclusive", true, "revertFiles", true))))
                .build();
        HttpResponse<String> result = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as(result.body()).isEqualTo(409);
        assertThat(Files.readString(workspace.resolve(changes.getFirst().path())))
                .isEqualTo("IDE edit");
        assertThat(Files.readString(workspace.resolve(changes.getLast().path())))
                .isEqualTo("generated");
        assertThat(fileChanges.list(run.id())).extracting(FileChange::status).containsExactly("APPLIED", "APPLIED");
        assertThat(store.snapshot(session.id()).runs()).hasSize(1);
    }

    @Test
    void rewindsConversationAndRevertsAppliedFilesSafely(@TempDir Path workspace) throws Exception {
        Path file = workspace.resolve("app.txt");
        Files.writeString(file, "v0\n", StandardCharsets.UTF_8);

        Session session = store.createSession("回退测试", workspace.toRealPath().toString());
        var model = new SimulatedModelProvider(1).info();

        // 第 1 轮：无文件改动
        Run r1 = store.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "第一轮",
                        "NORMAL",
                        model,
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""))
                .run();
        store.transition(r1.id(), RunStatus.RUNNING, "");
        store.completeRun(r1.id(), List.of(new ModelMessage("user", "第一轮"), new ModelMessage("assistant", "ok1")));

        // 第 2 轮：修改 app.txt v0 -> v1 并应用
        Run r2 = store.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "把内容改成 v1",
                        "NORMAL",
                        model,
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""))
                .run();
        store.transition(r2.id(), RunStatus.RUNNING, "");
        FileChange c2 = fileChanges.propose(r2.id(), "c2", session.workspace(), "app.txt", "replace", "v0", "v1");
        store.completeRun(r2.id(), List.of(new ModelMessage("user", "把内容改成 v1"), new ModelMessage("assistant", "ok2")));
        fileChanges.apply(c2.id());
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("v1\n");

        // 第 3 轮：修改 app.txt v1 -> v2 并应用
        Run r3 = store.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "再改成 v2",
                        "NORMAL",
                        model,
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""))
                .run();
        store.transition(r3.id(), RunStatus.RUNNING, "");
        FileChange c3 = fileChanges.propose(r3.id(), "c3", session.workspace(), "app.txt", "replace", "v1", "v2");
        store.completeRun(r3.id(), List.of(new ModelMessage("user", "再改成 v2"), new ModelMessage("assistant", "ok3")));
        fileChanges.apply(c3.id());
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("v2\n");

        // 撤销第 2 轮及之后（inclusive=true, revertFiles=true）：应逆序先撤 v2->v1 再撤 v1->v0，并回填第 2 轮提问
        JsonNode rewound = postJson(
                "/api/sessions/" + session.id() + "/rewind",
                Map.of("targetRunId", r2.id(), "inclusive", true, "revertFiles", true));
        assertThat(rewound.get("removedRuns").asInt()).isEqualTo(2);
        assertThat(rewound.get("revertedFiles").asInt()).isEqualTo(2);
        assertThat(rewound.get("restoredPrompt").asText()).isEqualTo("把内容改成 v1");
        assertThat(rewound.get("snapshot").get("runs").size()).isEqualTo(1);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("v0\n");
    }

    private String submitAndWait(String sessionId, String prompt) throws Exception {
        JsonNode run = postJson(
                "/api/sessions/" + sessionId + "/runs",
                Map.of("requestId", UUID.randomUUID().toString(), "prompt", prompt, "scenario", "NORMAL"));
        String runId = run.get("id").asText();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            JsonNode snap = getJson("/api/sessions/" + sessionId);
            boolean done = false;
            for (JsonNode item : snap.get("runs")) {
                if (item.get("id").asText().equals(runId)
                        && "COMPLETED".equals(item.get("status").asText())) {
                    done = true;
                }
            }
            assertThat(done).isTrue();
        });
        return runId;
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
