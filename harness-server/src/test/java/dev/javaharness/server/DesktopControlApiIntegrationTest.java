package dev.javaharness.server;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.javaharness.adapters.desktop.DesktopControlSettings;
import dev.javaharness.adapters.desktop.DesktopWorkspaceTools;
import dev.javaharness.adapters.settings.HarnessSettings;
import dev.javaharness.server.service.DesktopControlService;
import dev.javaharness.server.service.SettingsService;
import dev.javaharness.server.service.UnattendedSubmissions;
import dev.javaharness.spi.desktop.ComputerUseBackend;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:desktop-control-api-tests;DB_CLOSE_DELAY=-1",
            "harness.desktop.drivers-directory=./target/desktop-control-api-tests/drivers",
            "harness.plugins.directory=./target/desktop-control-api-tests/plugins",
            "harness.settings.key-file=./target/desktop-control-api-tests/settings.key",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.im.enabled=false",
            "harness.usage.warm-up=false",
            "harness.run-timeout=15s"
        })
@Import(DesktopControlApiIntegrationTest.StubDesktopConfiguration.class)
class DesktopControlApiIntegrationTest {
    private static final Pattern IMAGE_MARKER = Pattern.compile("\\[desktop_image:([A-Za-z0-9._-]+)\\]");

    @TestConfiguration(proxyBeanMethods = false)
    static class StubDesktopConfiguration {
        @Bean
        StubComputerUseBackend stubComputerUseBackend() throws Exception {
            return new StubComputerUseBackend();
        }
    }

    static final class StubComputerUseBackend implements ComputerUseBackend {
        final List<String> actions = new CopyOnWriteArrayList<>();
        final AtomicBoolean interrupted = new AtomicBoolean(false);
        final AtomicReference<CountDownLatch> enteredLatch = new AtomicReference<>();
        final AtomicReference<CountDownLatch> releaseLatch = new AtomicReference<>();
        final AtomicReference<String> observeAppOverride = new AtomicReference<>();
        final AtomicReference<String> observeTreeOverride = new AtomicReference<>();
        final byte[] pngBytes;
        final String pngBase64;

        StubComputerUseBackend() throws Exception {
            BufferedImage img = new BufferedImage(960, 540, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            try {
                g.setColor(new Color(28, 92, 160));
                g.fillRect(0, 0, 960, 540);
            } finally {
                g.dispose();
            }
            var out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            this.pngBytes = out.toByteArray();
            this.pngBase64 = Base64.getEncoder().encodeToString(this.pngBytes);
        }

        void reset() {
            actions.clear();
            interrupted.set(false);
            enteredLatch.set(null);
            releaseLatch.set(null);
            observeAppOverride.set(null);
            observeTreeOverride.set(null);
        }

        @Override
        public Health checkHealth(ModelProvider.Cancellation cancellation) {
            return new Health(
                    true,
                    "windows",
                    "desktop",
                    "0.27.0-stub",
                    true,
                    true,
                    "stub driver healthy",
                    List.of("Windows UAC hint"));
        }

        @Override
        public List<WindowInfo> listWindows(ModelProvider.Cancellation cancellation) {
            actions.add("listWindows");
            return List.of(
                    new WindowInfo(
                            "win-notepad",
                            "Notepad",
                            "notepad.exe",
                            "draft.txt - Notepad",
                            0,
                            0,
                            1920,
                            1080,
                            true,
                            false),
                    new WindowInfo(
                            "win-1p",
                            "1Password",
                            "1password.exe",
                            "Vault - 1Password",
                            100,
                            100,
                            800,
                            600,
                            false,
                            false),
                    new WindowInfo(
                            "win-ps",
                            "PowerShell",
                            "pwsh.exe",
                            "Windows PowerShell",
                            200,
                            200,
                            1000,
                            700,
                            false,
                            false));
        }

        @Override
        public Observation observe(
                String windowId,
                boolean includeTree,
                boolean includeScreenshot,
                int maxImageEdge,
                ModelProvider.Cancellation cancellation) {
            actions.add("observe:" + windowId);
            String app = observeAppOverride.get();
            String title = "draft.txt - Notepad";
            if (app == null) {
                if ("win-ps".equals(windowId)) {
                    app = "PowerShell";
                    title = "Windows PowerShell";
                } else {
                    app = "Notepad";
                }
            }
            String tree = observeTreeOverride.get();
            if (tree == null) tree = "[button token=btn_save name=\"Save\"]";
            return new Observation(
                    "snap-" + UUID.randomUUID().toString().substring(0, 8),
                    windowId == null ? "win-notepad" : windowId,
                    app,
                    title,
                    1920,
                    1080,
                    960,
                    540,
                    includeTree ? tree : "",
                    includeScreenshot ? new ModelImage("obs.png", "image/png", pngBase64) : null);
        }

        @Override
        public String click(
                String windowId,
                String elementToken,
                Integer logicalX,
                Integer logicalY,
                String button,
                int clicks,
                DeliveryMode mode,
                ModelProvider.Cancellation cancellation)
                throws Exception {
            actions.add("click:" + windowId + ":" + elementToken + ":" + logicalX + "," + logicalY + ":" + mode);
            awaitGate(cancellation);
            return "clicked ok";
        }

        @Override
        public String typeText(
                String windowId,
                String elementToken,
                String text,
                boolean clearFirst,
                DeliveryMode mode,
                ModelProvider.Cancellation cancellation) {
            actions.add("type:" + windowId + ":" + text + ":" + mode);
            return "typed ok";
        }

        @Override
        public String pressKey(
                String windowId, List<String> keys, DeliveryMode mode, ModelProvider.Cancellation cancellation) {
            actions.add("key:" + String.join("+", keys) + ":" + mode);
            return "key ok";
        }

        @Override
        public String scrollOrDrag(
                String windowId,
                int startX,
                int startY,
                int deltaX,
                int deltaY,
                boolean drag,
                DeliveryMode mode,
                ModelProvider.Cancellation cancellation) {
            actions.add("scroll:" + startX + "," + startY + ":" + deltaX + "," + deltaY + ":drag=" + drag);
            return "scroll ok";
        }

        @Override
        public String manageApp(String action, String appOrWindowId, ModelProvider.Cancellation cancellation) {
            actions.add("app:" + action + ":" + appOrWindowId);
            return "app ok";
        }

        @Override
        public void interruptActive() {
            interrupted.set(true);
            CountDownLatch gate = releaseLatch.get();
            if (gate != null) gate.countDown();
        }

        @Override
        public void close() {}

        private void awaitGate(ModelProvider.Cancellation cancellation) throws InterruptedException {
            CountDownLatch entered = enteredLatch.get();
            CountDownLatch release = releaseLatch.get();
            if (entered != null) entered.countDown();
            if (release != null) {
                while (!release.await(50, TimeUnit.MILLISECONDS)) {
                    cancellation.check();
                }
            }
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper json;

    @Autowired
    StubComputerUseBackend stubBackend;

    @Autowired
    DesktopControlService desktopControl;

    @Autowired
    SettingsService settingsService;

    @Autowired
    SessionStore sessions;

    @Autowired
    AgentEngine engine;

    @Autowired
    UnattendedSubmissions unattended;

    @Autowired
    JdbcTemplate jdbc;

    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @BeforeEach
    void resetDesktopState() {
        stubBackend.reset();
        DesktopControlSettings current = desktopControl.currentSettings();
        desktopControl.updateSettings(new DesktopControlSettings(
                current.revision(),
                false,
                DesktopControlSettings.DRIVER_AUTO_MANAGED,
                "",
                DesktopControlSettings.DELIVERY_BACKGROUND,
                DesktopControlSettings.APPROVAL_AUTONOMOUS,
                false,
                false,
                1280,
                2,
                DesktopControlSettings.DEFAULT_SENSITIVE_BLOCKLIST,
                List.of()));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + "/api" + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> put(String path, Object body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Object body) throws Exception {
        var req = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5));
        if (body == null) {
            req.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            req.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        }
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void enableDesktopControl(boolean allowUnattended, boolean allowLan, List<String> allowedApps)
            throws Exception {
        enableDesktopControl(DesktopControlSettings.APPROVAL_AUTONOMOUS, allowUnattended, allowLan, allowedApps);
    }

    private void enableDesktopControl(
            String approvalPolicy, boolean allowUnattended, boolean allowLan, List<String> allowedApps)
            throws Exception {
        DesktopControlSettings current = desktopControl.currentSettings();
        var payload = new LinkedHashMap<String, Object>();
        payload.put("revision", current.revision());
        payload.put("enabled", true);
        payload.put("driverMode", "AUTO_MANAGED");
        payload.put("customDriverPath", "");
        payload.put("defaultDeliveryMode", "BACKGROUND");
        payload.put("approvalPolicy", approvalPolicy);
        payload.put("allowUnattendedWrite", allowUnattended);
        payload.put("allowLanCompanionWrite", allowLan);
        payload.put("maxImageEdge", 1280);
        payload.put("keepRecentScreenshots", 2);
        payload.put("sensitiveAppBlocklist", DesktopControlSettings.DEFAULT_SENSITIVE_BLOCKLIST);
        payload.put("allowedApps", allowedApps);
        var resp = put("/desktop-control/settings", payload);
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
    }

    private Run startDirectRun(Session session, ApprovalMode mode) {
        Run run = sessions.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "desktop test",
                        "NORMAL",
                        new dev.javaharness.spi.model.ModelInfo("test", "test", true),
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""),
                        "{}",
                        mode)
                .run();
        return sessions.transition(run.id(), RunStatus.RUNNING, "");
    }

    @Test
    void settingsApiEnforcesOptimisticLock409ValidationAndLiveHealthCheck() throws Exception {
        var initial = get("/desktop-control/status");
        assertThat(initial.statusCode()).isEqualTo(200);
        JsonNode root = json.readTree(initial.body());
        assertThat(root.path("settings").path("enabled").asBoolean()).isFalse();
        assertThat(root.path("settings").path("approvalPolicy").asText()).isEqualTo("AUTONOMOUS");
        assertThat(root.path("settings").path("allowUnattendedWrite").asBoolean())
                .isFalse();
        assertThat(root.path("settings").path("allowLanCompanionWrite").asBoolean())
                .isFalse();
        assertThat(root.path("activeControl").path("active").asBoolean()).isFalse();
        long rev = root.path("settings").path("revision").asLong();

        // Update succeeds, persists approvalPolicy, and bumps revision.
        var updateBody = new LinkedHashMap<String, Object>();
        updateBody.put("revision", rev);
        updateBody.put("enabled", true);
        updateBody.put("driverMode", "AUTO_MANAGED");
        updateBody.put("customDriverPath", "");
        updateBody.put("defaultDeliveryMode", "BACKGROUND");
        updateBody.put("approvalPolicy", "PER_APP");
        updateBody.put("allowUnattendedWrite", false);
        updateBody.put("allowLanCompanionWrite", false);
        updateBody.put("maxImageEdge", 1024);
        updateBody.put("keepRecentScreenshots", 3);
        updateBody.put("sensitiveAppBlocklist", List.of("1Password", "Bitwarden"));
        updateBody.put("allowedApps", List.of("Notepad"));
        var saved = put("/desktop-control/settings", updateBody);
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(json.readTree(saved.body()).path("settings").path("revision").asLong())
                .isEqualTo(rev + 1);
        assertThat(json.readTree(saved.body()).path("settings").path("enabled").asBoolean())
                .isTrue();
        assertThat(json.readTree(saved.body())
                        .path("settings")
                        .path("approvalPolicy")
                        .asText())
                .isEqualTo("PER_APP");

        // Backward compatibility: omitting approvalPolicy preserves current setting.
        var omitPolicy = new LinkedHashMap<>(updateBody);
        omitPolicy.put("revision", rev + 1);
        omitPolicy.remove("approvalPolicy");
        var kept = put("/desktop-control/settings", omitPolicy);
        assertThat(kept.statusCode()).as(kept.body()).isEqualTo(200);
        assertThat(json.readTree(kept.body())
                        .path("settings")
                        .path("approvalPolicy")
                        .asText())
                .isEqualTo("PER_APP");

        // Stale revision returns 409 CONFLICT.
        var stale = put("/desktop-control/settings", updateBody);
        assertThat(stale.statusCode()).isEqualTo(409);

        // Invalid maxImageEdge or approvalPolicy returns 400.
        var invalid = new LinkedHashMap<>(updateBody);
        invalid.put("revision", rev + 2);
        invalid.put("maxImageEdge", 50);
        assertThat(put("/desktop-control/settings", invalid).statusCode()).isEqualTo(400);

        var invalidPolicy = new LinkedHashMap<>(updateBody);
        invalidPolicy.put("revision", rev + 2);
        invalidPolicy.put("approvalPolicy", "UNKNOWN");
        assertThat(put("/desktop-control/settings", invalidPolicy).statusCode()).isEqualTo(400);

        // Live health check delegates to backend and updates status.
        var checked = post("/desktop-control/driver/check", null);
        assertThat(checked.statusCode()).isEqualTo(200);
        JsonNode health = json.readTree(checked.body()).path("health");
        assertThat(health.path("available").asBoolean()).isTrue();
        assertThat(health.path("accessibilityGranted").asBoolean()).isTrue();
        assertThat(health.path("screenCaptureGranted").asBoolean()).isTrue();
    }

    @Test
    void coordinateScalingImageServingTreeTruncationAndBlocklistWorkEndToEnd() throws Exception {
        enableDesktopControl(false, false, List.of("Notepad"));
        Session session = sessions.createSession("缩放与黑名单测试");
        Run run = startDirectRun(session, ApprovalMode.SMART);
        Run otherRun = startDirectRun(sessions.createSession("其他会话"), ApprovalMode.SMART);

        try (var ext = desktopControl.decorateRun(session, dev.javaharness.spi.run.RunExtension.none())) {
            WorkspaceTools tools = ext.open(run.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            assertThat(tools.definitions())
                    .extracting(ToolDefinition::name)
                    .containsExactlyInAnyOrder(
                            "desktop_windows",
                            "desktop_observe",
                            "desktop_click",
                            "desktop_type",
                            "desktop_key",
                            "desktop_scroll",
                            "desktop_app");

            // 1. desktop_windows hides 1Password from blocklist.
            var winRes = tools.execute(
                    run.id(), new ToolCall("c-win", "desktop_windows", "{}"), ModelProvider.Cancellation.NONE);
            assertThat(winRes.success()).isTrue();
            assertThat(winRes.output())
                    .contains("Notepad")
                    .doesNotContain("1Password")
                    .contains("隐藏 1 个");

            // 2. Observing a blocked sensitive window fails immediately before backend call.
            var blockedObs = tools.execute(
                    run.id(),
                    new ToolCall("c-blk-obs", "desktop_observe", "{\"window_id\":\"win-1p\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(blockedObs.success()).isFalse();
            assertThat(blockedObs.output()).contains("敏感应用黑名单");
            assertThat(blockedObs.images()).isEmpty();

            // 3. Post-observation blocklist also drops screenshots when backend returns a blocked app.
            stubBackend.observeAppOverride.set("Keychain Access");
            var postBlocked = tools.execute(
                    run.id(), new ToolCall("c-blk-post", "desktop_observe", "{}"), ModelProvider.Cancellation.NONE);
            assertThat(postBlocked.success()).isFalse();
            assertThat(postBlocked.images()).isEmpty();
            assertThat(postBlocked.output()).doesNotContain("[desktop_image:");
            stubBackend.observeAppOverride.set(null);

            // 4. Interacting with blocked app via desktop_app is refused.
            var blockedApp = tools.execute(
                    run.id(),
                    new ToolCall("c-blk-app", "desktop_app", "{\"action\":\"focus\",\"target\":\"Bitwarden\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(blockedApp.success()).isFalse();
            assertThat(blockedApp.output()).contains("敏感应用黑名单");

            // 5. Observe Notepad with oversized tree -> truncated safely, image persisted, marker emitted.
            stubBackend.observeTreeOverride.set("X".repeat(DesktopWorkspaceTools.MAX_TREE_CHARS + 500));
            var obsRes = tools.execute(
                    run.id(),
                    new ToolCall("c-obs", "desktop_observe", "{\"window_id\":\"win-notepad\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(obsRes.success()).isTrue();
            assertThat(obsRes.images()).hasSize(1);
            assertThat(obsRes.output()).contains("已截断");
            Matcher m = IMAGE_MARKER.matcher(obsRes.output());
            assertThat(m.find()).isTrue();
            String imageId = m.group(1);

            // Extract snapshot_id for coordinate scaling check.
            String snapshotId = obsRes.output()
                    .lines()
                    .findFirst()
                    .orElseThrow()
                    .split("\\|")[0]
                    .replace("snapshot_id=", "")
                    .strip();

            // Serving image on matching run returns 200 + exact PNG bytes; wrong run returns 404.
            var imgResp = getBytes("/runs/" + run.id() + "/tool-images/" + imageId);
            assertThat(imgResp.statusCode()).isEqualTo(200);
            assertThat(imgResp.headers().firstValue("Content-Type")).contains("image/png");
            assertThat(imgResp.body()).isEqualTo(stubBackend.pngBytes);
            assertThat(getBytes("/runs/" + otherRun.id() + "/tool-images/" + imageId)
                            .statusCode())
                    .isEqualTo(404);
            assertThat(getBytes("/runs/" + run.id() + "/tool-images/nonexistent")
                            .statusCode())
                    .isEqualTo(404);

            // 6. Coordinate scaling: logical 1920x1080 / image 960x540 => 2x scale.
            var clickRes = tools.execute(
                    run.id(),
                    new ToolCall(
                            "c-clk", "desktop_click", "{\"snapshot_id\":\"" + snapshotId + "\",\"x\":150,\"y\":220}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(clickRes.success()).isTrue();
            assertThat(stubBackend.actions).anyMatch(a -> a.contains("click:win-notepad:null:300,440:BACKGROUND"));

            var scrollRes = tools.execute(
                    run.id(),
                    new ToolCall(
                            "c-scr",
                            "desktop_scroll",
                            "{\"snapshot_id\":\"" + snapshotId
                                    + "\",\"x\":50,\"y\":60,\"delta_x\":10,\"delta_y\":-30}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(scrollRes.success()).isTrue();
            assertThat(stubBackend.actions).anyMatch(a -> a.contains("scroll:100,120:20,-60:drag=false"));

            // 7. desktop_app launch reuses already-open app via bilingual alias ("记事本" -> Notepad) instead of launching
            // duplicate.
            stubBackend.actions.clear();
            var reuseRes = tools.execute(
                    run.id(),
                    new ToolCall("c-app-reuse", "desktop_app", "{\"action\":\"launch\",\"target\":\"记事本\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(reuseRes.success()).isTrue();
            assertThat(reuseRes.output()).contains("已复用并激活").contains("win-notepad");
            assertThat(stubBackend.actions).contains("app:focus:win-notepad");
            assertThat(stubBackend.actions).noneMatch(a -> a.startsWith("app:launch"));

            // 8. desktop_app launch with force_new=true explicitly spawns a new instance.
            stubBackend.actions.clear();
            var forceNewRes = tools.execute(
                    run.id(),
                    new ToolCall(
                            "c-app-force",
                            "desktop_app",
                            "{\"action\":\"launch\",\"target\":\"记事本\",\"force_new\":true}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(forceNewRes.success()).isTrue();
            assertThat(stubBackend.actions).contains("app:launch_new:记事本");

            // 9. desktop_app launch on non-running app calls normal launch.
            stubBackend.actions.clear();
            var coldLaunchRes = tools.execute(
                    run.id(),
                    new ToolCall("c-app-cold", "desktop_app", "{\"action\":\"launch\",\"target\":\"Calculator\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(coldLaunchRes.success()).isTrue();
            assertThat(stubBackend.actions).contains("app:launch:Calculator");
        } finally {
            sessions.transition(run.id(), RunStatus.COMPLETED, "");
            sessions.transition(otherRun.id(), RunStatus.COMPLETED, "");
        }

        // Session deletion cascades cleanly across V42 tables.
        sessions.deleteSession(session.id());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM harness_desktop_tool_image WHERE run_id=?", Integer.class, run.id()))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM harness_desktop_approval WHERE run_id=?", Integer.class, run.id()))
                .isZero();
    }

    @Test
    void autonomousPolicyRunsNormalWritesSilentlyWhileHighRiskPromptsAndFullAccessBypassesRedlines() throws Exception {
        enableDesktopControl(DesktopControlSettings.APPROVAL_AUTONOMOUS, false, false, List.of());
        Session session = sessions.createSession("自主执行模式测试");
        Run run = startDirectRun(session, ApprovalMode.SMART);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (var ext = desktopControl.decorateRun(session, dev.javaharness.spi.run.RunExtension.none())) {
            WorkspaceTools tools = ext.open(run.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);

            // Standard read/writes — including FOREGROUND delivery, terminal, close, Alt+F4 — run silently with 0
            // cards!
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall("c-obs", "desktop_observe", "{\"window_id\":\"win-notepad\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall(
                                            "c-clk-bg",
                                            "desktop_click",
                                            "{\"window_id\":\"win-notepad\",\"element_token\":\"btn_save\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall(
                                            "c-clk-fg",
                                            "desktop_click",
                                            "{\"window_id\":\"win-notepad\",\"element_token\":\"btn_save\",\"delivery_mode\":\"FOREGROUND\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall(
                                            "c-type",
                                            "desktop_type",
                                            "{\"window_id\":\"win-ps\",\"text\":\"echo ok\",\"delivery_mode\":\"FOREGROUND\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall(
                                            "c-altf4",
                                            "desktop_key",
                                            "{\"window_id\":\"win-notepad\",\"keys\":[\"Alt\",\"F4\"]}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    run.id(),
                                    new ToolCall(
                                            "c-close", "desktop_app", "{\"action\":\"close\",\"target\":\"Notepad\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();

            assertThat(json.readTree(
                            get("/runs/" + run.id() + "/desktop-approvals").body()))
                    .isEmpty();

            // Genuine high-risk redline (desktop_app kill) still prompts PENDING and blocks SESSION_ALL/SESSION_APP.
            Future<WorkspaceTools.Result> killFuture = executor.submit(() -> tools.execute(
                    run.id(),
                    new ToolCall("c-kill", "desktop_app", "{\"action\":\"kill\",\"target\":\"Notepad\"}"),
                    ModelProvider.Cancellation.NONE));

            AtomicReference<String> highRiskId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + run.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(1);
                assertThat(list.get(0).path("status").asText()).isEqualTo("PENDING");
                assertThat(list.get(0).path("highRisk").asBoolean()).isTrue();
                highRiskId.set(list.get(0).path("id").asText());
            });

            assertThat(post(
                                    "/desktop-approvals/" + highRiskId.get() + "/decision",
                                    Map.of("approved", true, "scope", "SESSION_APP"))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(post(
                                    "/desktop-approvals/" + highRiskId.get() + "/decision",
                                    Map.of("approved", true, "scope", "SESSION_ALL"))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(post(
                                    "/desktop-approvals/" + highRiskId.get() + "/decision",
                                    Map.of("approved", true, "scope", "ONCE"))
                            .statusCode())
                    .isEqualTo(200);
            assertThat(killFuture.get(5, TimeUnit.SECONDS).success()).isTrue();
        } finally {
            executor.shutdownNow();
            sessions.transition(run.id(), RunStatus.COMPLETED, "");
        }

        // FULL_ACCESS executes even highRisk silently with 0 approval rows, while sensitiveAppBlocklist still
        // hard-blocks.
        Run fullRun = startDirectRun(session, ApprovalMode.FULL_ACCESS);
        try (var ext = desktopControl.decorateRun(session, dev.javaharness.spi.run.RunExtension.none())) {
            WorkspaceTools tools = ext.open(fullRun.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            assertThat(tools.execute(
                                    fullRun.id(),
                                    new ToolCall(
                                            "c-full-kill",
                                            "desktop_app",
                                            "{\"action\":\"kill\",\"target\":\"Notepad\"}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(tools.execute(
                                    fullRun.id(),
                                    new ToolCall(
                                            "c-full-cad",
                                            "desktop_key",
                                            "{\"window_id\":\"win-notepad\",\"keys\":[\"Ctrl\",\"Alt\",\"Del\"]}"),
                                    ModelProvider.Cancellation.NONE)
                            .success())
                    .isTrue();
            assertThat(json.readTree(
                            get("/runs/" + fullRun.id() + "/desktop-approvals").body()))
                    .isEmpty();

            var blocked = tools.execute(
                    fullRun.id(),
                    new ToolCall("c-full-blk", "desktop_app", "{\"action\":\"focus\",\"target\":\"1Password\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(blocked.success()).isFalse();
            assertThat(blocked.output()).contains("敏感应用黑名单");
        } finally {
            sessions.transition(fullRun.id(), RunStatus.COMPLETED, "");
        }
    }

    @Test
    void layeredApprovalsSupportOnceSessionAppSessionAllAndManualModes() throws Exception {
        enableDesktopControl(DesktopControlSettings.APPROVAL_PER_APP, false, false, List.of());
        Session session = sessions.createSession("分级审批测试");
        Run run = startDirectRun(session, ApprovalMode.SMART);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (var ext = desktopControl.decorateRun(session, dev.javaharness.spi.run.RunExtension.none())) {
            WorkspaceTools tools = ext.open(run.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            // Observe auto-approves silently in SMART mode.
            var obsRes = tools.execute(
                    run.id(),
                    new ToolCall("c-obs", "desktop_observe", "{\"window_id\":\"win-notepad\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(obsRes.success()).isTrue();
            assertThat(json.readTree(
                            get("/runs/" + run.id() + "/desktop-approvals").body()))
                    .isEmpty();

            // Under PER_APP, first write to Notepad pauses PENDING and shows up in approvals + task-activity.
            Future<WorkspaceTools.Result> clickFuture = executor.submit(() -> tools.execute(
                    run.id(),
                    new ToolCall(
                            "c-click",
                            "desktop_click",
                            "{\"window_id\":\"win-notepad\",\"element_token\":\"btn_save\"}"),
                    ModelProvider.Cancellation.NONE));

            AtomicReference<String> approvalId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + run.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(1);
                assertThat(list.get(0).path("status").asText()).isEqualTo("PENDING");
                assertThat(list.get(0).path("highRisk").asBoolean()).isFalse();
                assertThat(list.get(0).path("targetApp").asText()).isEqualTo("Notepad");
                approvalId.set(list.get(0).path("id").asText());
            });

            // TaskActivityService reports WAITING_APPROVAL for pending desktop approval.
            JsonNode activity = json.readTree(get("/runs/activity").body());
            assertThat(activity.path("active").toString()).contains("WAITING_APPROVAL");

            // Approve with SESSION_APP -> completes click and grants session-level approval for Notepad.
            var decideResp = post(
                    "/desktop-approvals/" + approvalId.get() + "/decision",
                    Map.of("approved", true, "scope", "SESSION_APP"));
            assertThat(decideResp.statusCode()).isEqualTo(200);
            assertThat(json.readTree(decideResp.body()).path("grantScope").asText())
                    .isEqualTo("SESSION_APP");
            assertThat(clickFuture.get(5, TimeUnit.SECONDS).success()).isTrue();

            // Next standard write to Notepad auto-approves SILENTLY via SESSION_APP (no new approval card!).
            var typeRes = tools.execute(
                    run.id(),
                    new ToolCall("c-type", "desktop_type", "{\"window_id\":\"win-notepad\",\"text\":\"hello\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(typeRes.success()).isTrue();
            assertThat(json.readTree(
                            get("/runs/" + run.id() + "/desktop-approvals").body()))
                    .hasSize(1);

            // Different app (PowerShell) still prompts in PER_APP; approving with SESSION_ALL unlocks all non-high-risk
            // apps!
            Future<WorkspaceTools.Result> psFuture = executor.submit(() -> tools.execute(
                    run.id(),
                    new ToolCall("c-ps-type", "desktop_type", "{\"window_id\":\"win-ps\",\"text\":\"dir\"}"),
                    ModelProvider.Cancellation.NONE));

            AtomicReference<String> psApprovalId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + run.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(2);
                assertThat(list.get(1).path("status").asText()).isEqualTo("PENDING");
                assertThat(list.get(1).path("highRisk").asBoolean()).isFalse();
                psApprovalId.set(list.get(1).path("id").asText());
            });

            var sessionAllResp = post(
                    "/desktop-approvals/" + psApprovalId.get() + "/decision",
                    Map.of("approved", true, "scope", "SESSION_ALL"));
            assertThat(sessionAllResp.statusCode()).isEqualTo(200);
            assertThat(json.readTree(sessionAllResp.body()).path("grantScope").asText())
                    .isEqualTo("SESSION_ALL");
            assertThat(psFuture.get(5, TimeUnit.SECONDS).success()).isTrue();

            // Any other regular app now runs silently via SESSION_ALL without adding an approval row!
            var chromeFocus = tools.execute(
                    run.id(),
                    new ToolCall("c-chrome", "desktop_app", "{\"action\":\"focus\",\"target\":\"Chrome\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(chromeFocus.success()).isTrue();
            assertThat(json.readTree(
                            get("/runs/" + run.id() + "/desktop-approvals").body()))
                    .hasSize(2);

            // High-risk action (Ctrl+Alt+Del) STILL requires explicit ONCE approval even after SESSION_ALL!
            Future<WorkspaceTools.Result> hotkeyFuture = executor.submit(() -> tools.execute(
                    run.id(),
                    new ToolCall(
                            "c-cad",
                            "desktop_key",
                            "{\"window_id\":\"win-notepad\",\"keys\":[\"Ctrl\",\"Alt\",\"Del\"]}"),
                    ModelProvider.Cancellation.NONE));

            AtomicReference<String> highRiskId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + run.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(3);
                assertThat(list.get(2).path("status").asText()).isEqualTo("PENDING");
                assertThat(list.get(2).path("highRisk").asBoolean()).isTrue();
                highRiskId.set(list.get(2).path("id").asText());
            });

            // Both SESSION_APP and SESSION_ALL must be rejected (400) for high-risk actions!
            assertThat(post(
                                    "/desktop-approvals/" + highRiskId.get() + "/decision",
                                    Map.of("approved", true, "scope", "SESSION_APP"))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(post(
                                    "/desktop-approvals/" + highRiskId.get() + "/decision",
                                    Map.of("approved", true, "scope", "SESSION_ALL"))
                            .statusCode())
                    .isEqualTo(400);

            // ONCE approval succeeds.
            var onceResp = post(
                    "/desktop-approvals/" + highRiskId.get() + "/decision", Map.of("approved", true, "scope", "ONCE"));
            assertThat(onceResp.statusCode()).isEqualTo(200);
            assertThat(hotkeyFuture.get(5, TimeUnit.SECONDS).success()).isTrue();

            // Verify SSE event was persisted for the session so clients auto-refresh approvals.
            var events = sessions.events(session.id(), 0, 128);
            assertThat(events)
                    .anyMatch(ev -> "PLUGIN".equals(ev.type()) && run.id().equals(ev.runId()));

            // Switching settings approvalPolicy to MANUAL requires confirmation for every write even with SESSION_ALL!
            enableDesktopControl(DesktopControlSettings.APPROVAL_MANUAL, false, false, List.of("Notepad"));
            Future<WorkspaceTools.Result> manualPolicyWrite = executor.submit(() -> tools.execute(
                    run.id(),
                    new ToolCall("c-manual-policy", "desktop_type", "{\"window_id\":\"win-notepad\",\"text\":\"x\"}"),
                    ModelProvider.Cancellation.NONE));
            AtomicReference<String> manualPolicyId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + run.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(4);
                assertThat(list.get(3).path("status").asText()).isEqualTo("PENDING");
                manualPolicyId.set(list.get(3).path("id").asText());
            });
            assertThat(post(
                                    "/desktop-approvals/" + manualPolicyId.get() + "/decision",
                                    Map.of("approved", true, "scope", "ONCE"))
                            .statusCode())
                    .isEqualTo(200);
            assertThat(manualPolicyWrite.get(5, TimeUnit.SECONDS).success()).isTrue();
        } finally {
            executor.shutdownNow();
            sessions.transition(run.id(), RunStatus.COMPLETED, "");
        }

        // Verify ApprovalMode.MANUAL pauses even on read-only desktop_observe.
        enableDesktopControl(DesktopControlSettings.APPROVAL_AUTONOMOUS, false, false, List.of());
        Run manualRun = startDirectRun(session, ApprovalMode.MANUAL);
        var manualExec = Executors.newVirtualThreadPerTaskExecutor();
        try (var ext = desktopControl.decorateRun(session, dev.javaharness.spi.run.RunExtension.none())) {
            WorkspaceTools tools = ext.open(manualRun.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            Future<WorkspaceTools.Result> manualObs = manualExec.submit(() -> tools.execute(
                    manualRun.id(), new ToolCall("c-m-obs", "desktop_observe", "{}"), ModelProvider.Cancellation.NONE));
            AtomicReference<String> manualId = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                JsonNode list = json.readTree(
                        get("/runs/" + manualRun.id() + "/desktop-approvals").body());
                assertThat(list).hasSize(1);
                assertThat(list.get(0).path("status").asText()).isEqualTo("PENDING");
                manualId.set(list.get(0).path("id").asText());
            });
            assertThat(post("/desktop-approvals/" + manualId.get() + "/decision", Map.of("approved", false))
                            .statusCode())
                    .isEqualTo(200);
            var rejected = manualObs.get(5, TimeUnit.SECONDS);
            assertThat(rejected.success()).isFalse();
            assertThat(rejected.output()).contains("拒绝");
        } finally {
            manualExec.shutdownNow();
            sessions.transition(manualRun.id(), RunStatus.COMPLETED, "");
        }
    }

    @Test
    void unattendedAndLanCompanionWriteGuardsDisableWriteToolsByDefault() throws Exception {
        enableDesktopControl(false, false, List.of());
        Session autoSession = sessions.createSession("无人值守测试");
        Run autoRun = startDirectRun(autoSession, ApprovalMode.FULL_ACCESS);
        try (var ext = unattended.submit(
                autoSession.id(),
                false,
                () -> desktopControl.decorateRun(autoSession, dev.javaharness.spi.run.RunExtension.none()))) {
            WorkspaceTools tools = ext.open(autoRun.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            assertThat(tools.definitions())
                    .extracting(ToolDefinition::name)
                    .containsExactlyInAnyOrder("desktop_windows", "desktop_observe");
            var writeAttempt = tools.execute(
                    autoRun.id(),
                    new ToolCall("c-w", "desktop_click", "{\"x\":10,\"y\":10}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(writeAttempt.success()).isFalse();
            assertThat(writeAttempt.output()).contains("allowUnattendedWrite");
        } finally {
            sessions.transition(autoRun.id(), RunStatus.COMPLETED, "");
        }

        // LAN companion write guard.
        Session lanSession = sessions.createSession("手机伴侣测试");
        Run lanRun = startDirectRun(lanSession, ApprovalMode.FULL_ACCESS);
        try (var ext = unattended.runAsLanCompanion(
                () -> desktopControl.decorateRun(lanSession, dev.javaharness.spi.run.RunExtension.none()))) {
            WorkspaceTools tools = ext.open(lanRun.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            assertThat(tools.definitions())
                    .extracting(ToolDefinition::name)
                    .containsExactlyInAnyOrder("desktop_windows", "desktop_observe");
            var writeAttempt = tools.execute(
                    lanRun.id(),
                    new ToolCall("c-lan", "desktop_type", "{\"text\":\"hi\"}"),
                    ModelProvider.Cancellation.NONE);
            assertThat(writeAttempt.success()).isFalse();
            assertThat(writeAttempt.output()).contains("allowLanCompanionWrite");
        } finally {
            sessions.transition(lanRun.id(), RunStatus.COMPLETED, "");
        }

        // Explicitly enabling allowUnattendedWrite exposes all 7 tools.
        enableDesktopControl(true, false, List.of());
        Run allowedAutoRun = startDirectRun(autoSession, ApprovalMode.FULL_ACCESS);
        try (var ext = unattended.submit(
                autoSession.id(),
                true,
                () -> desktopControl.decorateRun(autoSession, dev.javaharness.spi.run.RunExtension.none()))) {
            WorkspaceTools tools =
                    ext.open(allowedAutoRun.id(), WorkspaceTools.disabled(), ModelProvider.Cancellation.NONE);
            assertThat(tools.definitions()).hasSize(7);
        } finally {
            sessions.transition(allowedAutoRun.id(), RunStatus.COMPLETED, "");
        }
    }

    @Test
    void emergencyStopTracksActiveControlCancelsRunsAndInterruptsDriver() throws Exception {
        enableDesktopControl(false, false, List.of("Notepad"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        stubBackend.enteredLatch.set(entered);
        stubBackend.releaseLatch.set(release);

        try (var modelServer = new MockOpenAiServer()) {
            modelServer.start(req -> {
                JsonNode messages = req.path("messages");
                if (!hasRole(messages, "tool")) {
                    return MockOpenAiServer.toolCallTurn(
                            "call-obs-1",
                            "desktop_observe",
                            "{\"window_id\":\"win-notepad\",\"include_screenshot\":false}");
                }
                if (messages.size() <= 4) {
                    return MockOpenAiServer.toolCallTurn(
                            "call-click-1",
                            "desktop_click",
                            "{\"window_id\":\"win-notepad\",\"element_token\":\"btn_save\"}");
                }
                return MockOpenAiServer.textTurn("completed");
            });
            configureModelEndpoint(modelServer.baseUrl());

            Session session = sessions.createSession("急停测试");
            Run run = engine.submit(
                            session.id(),
                            UUID.randomUUID().toString(),
                            "点击保存按钮",
                            "NORMAL",
                            ModelSelection.DEFAULT,
                            ApprovalMode.SMART)
                    .run();

            assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();

            // Active control status shows live operation.
            JsonNode liveStatus = json.readTree(get("/desktop-control/status").body());
            assertThat(liveStatus.path("activeControl").path("active").asBoolean())
                    .isTrue();
            assertThat(liveStatus.path("activeControl").path("runId").asText()).isEqualTo(run.id());
            assertThat(liveStatus.path("activeControl").path("targetApp").asText())
                    .isEqualTo("Notepad");
            assertThat(liveStatus.path("activeControl").path("action").asText()).isEqualTo("click");
            assertThat(liveStatus.path("activeControl").path("startedAt").asText())
                    .isNotBlank();

            // Trigger emergency stop via REST endpoint.
            var stopResp = post("/desktop-control/emergency-stop", null);
            assertThat(stopResp.statusCode()).isEqualTo(200);
            JsonNode stopBody = json.readTree(stopResp.body());
            assertThat(stopBody.path("driverInterrupted").asBoolean()).isTrue();
            assertThat(stopBody.path("stoppedRunIds").toString()).contains(run.id());
            assertThat(stubBackend.interrupted.get()).isTrue();

            await().atMost(Duration.ofSeconds(8))
                    .until(() -> !sessions.run(run.id()).status().active());
            assertThat(sessions.run(run.id()).status()).isEqualTo(RunStatus.CANCELLED);

            JsonNode idleStatus = json.readTree(get("/desktop-control/status").body());
            assertThat(idleStatus.path("activeControl").path("active").asBoolean())
                    .isFalse();
        }
    }

    @Test
    void desktopSubagentRunsEndToEndAndServesCapturedToolImage() throws Exception {
        enableDesktopControl(false, false, List.of("Notepad"));
        var capturedSubagentTools = new CopyOnWriteArrayList<String>();
        var capturedParentTools = new CopyOnWriteArrayList<String>();

        try (var modelServer = new MockOpenAiServer()) {
            modelServer.start(req -> {
                String system = req.path("messages").get(0).path("content").asText("");
                boolean isSubagent = system.contains("委派的子智能体");
                var toolNames = new java.util.ArrayList<String>();
                for (JsonNode t : req.path("tools")) {
                    toolNames.add(t.path("function").path("name").asText());
                }
                if (!isSubagent) {
                    capturedParentTools.addAll(toolNames);
                    boolean hasToolResult = hasRole(req.path("messages"), "tool");
                    if (!hasToolResult) {
                        return MockOpenAiServer.toolCallTurn(
                                "call-del-1",
                                "delegate_task",
                                "{\"agent\":\"desktop\",\"description\":\"观察记事本\",\"prompt\":\"请观测 Notepad 窗口\"}");
                    }
                    return MockOpenAiServer.textTurn("桌面子智能体已完成观测");
                }
                if (capturedSubagentTools.isEmpty()) capturedSubagentTools.addAll(toolNames);
                boolean hasToolResult = hasRole(req.path("messages"), "tool");
                if (!hasToolResult) {
                    return MockOpenAiServer.toolCallTurn(
                            "call-sub-obs", "desktop_observe", "{\"window_id\":\"win-notepad\"}");
                }
                // Verify synthetic user message carried multimodal image_url for the desktop_observe screenshot!
                assertThat(req.toString()).contains("data:image/png;base64,");
                return MockOpenAiServer.textTurn("已观测到 Notepad 界面，包含 Save 按钮");
            });
            configureModelEndpoint(modelServer.baseUrl());

            Session session = sessions.createSession("桌面子智能体测试");
            Run run = engine.submit(
                            session.id(),
                            UUID.randomUUID().toString(),
                            "帮我用桌面子智能体看一下 Notepad",
                            "NORMAL",
                            ModelSelection.DEFAULT,
                            ApprovalMode.SMART)
                    .run();

            await().atMost(Duration.ofSeconds(10))
                    .until(() -> !sessions.run(run.id()).status().active());
            Run settled = sessions.run(run.id());
            assertThat(settled.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(settled.output()).contains("桌面子智能体已完成观测");
            assertThat(capturedParentTools).contains("delegate_task", "desktop_observe");
            assertThat(capturedSubagentTools)
                    .contains("desktop_windows", "desktop_observe", "desktop_click")
                    .doesNotContain("delegate_task", "propose_command");

            // Subagent's screenshot image is stored and accessible via parent run's tool-images URL!
            var subagents = sessions.subagents(run.id());
            assertThat(subagents).hasSize(1);
            var subTools = sessions.tools(subagents.getFirst().run().id());
            assertThat(subTools).isNotEmpty();
            Matcher m = IMAGE_MARKER.matcher(subTools.getFirst().output());
            assertThat(m.find()).isTrue();
            String imageId = m.group(1);
            assertThat(getBytes("/runs/" + run.id() + "/tool-images/" + imageId).statusCode())
                    .isEqualTo(200);
            assertThat(getBytes("/runs/" + subagents.getFirst().run().id() + "/tool-images/" + imageId)
                            .statusCode())
                    .isEqualTo(200);
        }
    }

    private void configureModelEndpoint(String baseUrl) {
        HarnessSettings current = settingsService.current();
        settingsService.save(
                new HarnessSettings(
                        current.revision(),
                        baseUrl,
                        "test-key",
                        "gpt-test-vision",
                        false,
                        5,
                        30,
                        current.contextMaxCharacters(),
                        current.maxSteps(),
                        15,
                        current.maxToolsPerRequest(),
                        current.contextWindowTokens(),
                        current.maxOutputTokens()),
                false);
    }

    private static boolean hasRole(JsonNode messages, String role) {
        for (JsonNode msg : messages) {
            if (role.equals(msg.path("role").asText())) return true;
        }
        return false;
    }

    /** 最小本地 OpenAI Chat Completions SSE 模拟服务。 */
    private static final class MockOpenAiServer implements AutoCloseable {
        private static final ObjectMapper JSON = new ObjectMapper();
        private HttpServer server;

        void start(Function<JsonNode, String> responder) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/v1/chat/completions", (HttpExchange ex) -> {
                try (ex) {
                    JsonNode req = JSON.readTree(ex.getRequestBody().readAllBytes());
                    String sse = responder.apply(req);
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                    ex.sendResponseHeaders(200, 0);
                    ex.getResponseBody().write(sse.getBytes(StandardCharsets.UTF_8));
                    ex.getResponseBody().flush();
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        static String textTurn(String text) {
            try {
                String encoded = JSON.writeValueAsString(text);
                return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":" + encoded
                        + "},\"finish_reason\":\"stop\"}]}\r\n\r\n"
                        + "data: [DONE]\r\n\r\n";
            } catch (Exception error) {
                throw new RuntimeException(error);
            }
        }

        static String toolCallTurn(String callId, String name, String argumentsJson) {
            try {
                var payload = Map.of(
                        "choices",
                        List.of(Map.of(
                                "index",
                                0,
                                "delta",
                                Map.of(
                                        "tool_calls",
                                        List.of(Map.of(
                                                "index",
                                                0,
                                                "id",
                                                callId,
                                                "type",
                                                "function",
                                                "function",
                                                Map.of("name", name, "arguments", argumentsJson)))),
                                "finish_reason",
                                "tool_calls")));
                return "data: " + JSON.writeValueAsString(payload) + "\r\n\r\n" + "data: [DONE]\r\n\r\n";
            } catch (Exception error) {
                throw new RuntimeException(error);
            }
        }

        @Override
        public void close() {
            if (server != null) server.stop(0);
        }
    }
}
