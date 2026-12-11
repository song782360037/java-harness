package dev.javaharness.server;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.server.service.BrowserControlService;
import dev.javaharness.spi.browser.BrowserBackend;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:browser-control-api-tests;DB_CLOSE_DELAY=-1",
            "harness.im.enabled=false",
            "harness.automations.enabled=false"
        })
@Import(BrowserControlApiIntegrationTest.FakeBrowserConfig.class)
class BrowserControlApiIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    BrowserControlService browserControl;

    @Autowired
    SessionStore sessions;

    @Autowired
    FakeBrowserBackend fakeBackend;

    @TestConfiguration
    static class FakeBrowserConfig {
        @Bean
        FakeBrowserBackend fakeBrowserBackend() {
            return new FakeBrowserBackend();
        }
    }

    static final class FakeBrowserBackend implements BrowserBackend {
        final AtomicInteger navigateCount = new AtomicInteger();
        final AtomicInteger evalCount = new AtomicInteger();
        private final TabInfo defaultTab = new TabInfo(
                "tab_1",
                "Preview",
                "file:///E:/demo/index.html",
                false,
                false,
                false,
                "ai",
                "",
                "IDLE",
                "",
                "",
                "",
                "");

        @Override
        public Health checkHealth(ModelProvider.Cancellation cancellation) {
            return new Health(true, "TEST_FAKE", "测试内置浏览器已就绪");
        }

        @Override
        public TabsView listTabs(ModelProvider.Cancellation cancellation) {
            return new TabsView(defaultTab.id(), List.of(defaultTab));
        }

        @Override
        public TabInfo openTab(
                String url, String sessionId, boolean activate, ModelProvider.Cancellation cancellation) {
            return new TabInfo("tab_2", url, url, false, false, false, "ai", sessionId, "IDLE", "", "", "", "");
        }

        @Override
        public TabInfo focusTab(String tabId, boolean openPanel, ModelProvider.Cancellation cancellation) {
            return defaultTab;
        }

        @Override
        public String closeTab(String tabId, ModelProvider.Cancellation cancellation) {
            return tabId;
        }

        @Override
        public SnapshotResult navigate(
                String tabId,
                String sessionId,
                String runId,
                String action,
                String url,
                boolean includeSnapshot,
                boolean interactiveOnly,
                ModelProvider.Cancellation cancellation) {
            navigateCount.incrementAndGet();
            TabInfo tab =
                    new TabInfo("tab_1", "Page", url, false, false, false, "ai", sessionId, "IDLE", "", "", "", "");
            return new SnapshotResult(tab, "snap_1", url, "Page", 1024, 768, 1, false, "@e1 [button] \"OK\"", "");
        }

        @Override
        public SnapshotResult snapshot(
                String tabId,
                String sessionId,
                boolean interactiveOnly,
                String rootRef,
                int maxChars,
                ModelProvider.Cancellation cancellation) {
            return new SnapshotResult(
                    defaultTab,
                    "snap_2",
                    defaultTab.url(),
                    defaultTab.title(),
                    1024,
                    768,
                    1,
                    false,
                    "@e1 [button] \"OK\"",
                    "");
        }

        @Override
        public ScreenshotResult screenshot(
                String tabId,
                String sessionId,
                String ref,
                String selector,
                int maxEdge,
                boolean fullPage,
                ModelProvider.Cancellation cancellation) {
            return new ScreenshotResult(
                    defaultTab,
                    defaultTab.url(),
                    defaultTab.title(),
                    640,
                    480,
                    new ModelImage(
                            "browser-screenshot.png",
                            "image/png",
                            java.util.Base64.getEncoder()
                                    .encodeToString("png-bytes".getBytes(StandardCharsets.UTF_8))));
        }

        @Override
        public ActionResult act(
                String tabId,
                String sessionId,
                String runId,
                List<Map<String, Object>> steps,
                boolean includeSnapshot,
                boolean interactiveOnly,
                ModelProvider.Cancellation cancellation) {
            return new ActionResult(
                    defaultTab,
                    true,
                    steps.size(),
                    steps.size(),
                    List.of(new StepOutcome(0, "click", true, "", "ok")),
                    defaultTab.url(),
                    defaultTab.title(),
                    null);
        }

        @Override
        public EvalResult evalScript(
                String tabId,
                String sessionId,
                String expression,
                int timeoutMs,
                ModelProvider.Cancellation cancellation) {
            evalCount.incrementAndGet();
            return new EvalResult(defaultTab, defaultTab.url(), "42", false);
        }

        @Override
        public ConsoleNetworkResult consoleNetwork(
                String tabId,
                String sessionId,
                int limit,
                boolean onlyErrors,
                boolean clear,
                ModelProvider.Cancellation cancellation) {
            return new ConsoleNetworkResult(
                    defaultTab,
                    defaultTab.url(),
                    defaultTab.title(),
                    0,
                    "",
                    List.of("[ERROR] TypeError: boom"),
                    List.of("GET 500 http://localhost:5173/api (12ms)"));
        }

        @Override
        public HandoffResult requestHandoff(
                String tabId,
                String sessionId,
                String runId,
                String reason,
                int timeoutMs,
                ModelProvider.Cancellation cancellation) {
            return new HandoffResult(defaultTab, "ho_1", true, reason, "done", null);
        }

        @Override
        public boolean resolveHandoff(String handoffId, boolean resumed, String note) {
            return true;
        }

        @Override
        public int interruptActive(String runId) {
            return 0;
        }

        @Override
        public void clearBrowsingData() {}

        @Override
        public void close() {}
    }

    @Test
    void statusDefaultsToEnabledAndSupportsUpdatingSettingsAndRunningTools() throws Exception {
        HttpResponse<String> statusRes = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/browser-control/status"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(statusRes.statusCode()).isEqualTo(200);
        JsonNode status = JSON.readTree(statusRes.body());
        assertThat(status.path("settings").path("enabled").asBoolean()).isTrue();
        assertThat(status.path("settings").path("requireApprovalForEval").asBoolean())
                .isTrue();
        assertThat(status.path("settings").path("requireApprovalForUpload").asBoolean())
                .isTrue();
        assertThat(status.path("settings")
                        .path("requireApprovalForSensitiveDomains")
                        .asBoolean())
                .isTrue();
        assertThat(status.path("health").path("available").asBoolean()).isTrue();

        Session session = sessions.createSession("browser-test", "");
        RunExtension ext = browserControl.decorateRun(session, RunExtension.none());
        WorkspaceTools tools = ext.open("", WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
        assertThat(tools.definitions()).hasSize(8);

        // 常规 file:// 预览导航直接静默放行，不拦截也不触发审批。
        WorkspaceTools.Result nav = tools.execute(
                "",
                new ToolCall("c1", "browser_navigate", "{\"action\":\"goto\",\"url\":\"file:///E:/demo/index.html\"}"),
                ModelProvider.Cancellation.NONE);
        assertThat(nav.success()).isTrue();
        assertThat(nav.output()).contains("file:///E:/demo/index.html");
        assertThat(fakeBackend.navigateCount.get()).isGreaterThanOrEqualTo(1);

        // Console / Network 调试工具可读。
        WorkspaceTools.Result logs = tools.execute(
                "",
                new ToolCall("c2", "browser_console_network", "{\"only_errors\":true}"),
                ModelProvider.Cancellation.NONE);
        assertThat(logs.success()).isTrue();
        assertThat(logs.output()).contains("TypeError: boom").contains("GET 500");
    }
}
