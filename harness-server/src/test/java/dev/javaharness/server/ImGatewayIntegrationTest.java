package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.javaharness.adapters.im.ImEventKind;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImPlatform;
import dev.javaharness.server.service.BotOrchestrator;
import dev.javaharness.server.service.ImGatewayService;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:im-gateway-it;DB_CLOSE_DELAY=-1",
            "harness.model.base-url=https://api.openai.com/v1",
            "harness.model.name=",
            "harness.model.api-key=",
            "harness.session-naming.enabled=false",
            "harness.automations.enabled=false",
            "harness.im.enabled=true"
        })
class ImGatewayIntegrationTest {
    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add(
                "harness.settings.key-file",
                () -> tempDir.resolve("settings.key").toString());
        registry.add(
                "harness.bots.library-directory",
                () -> tempDir.resolve("bot-library").toString());
        registry.add("harness.usage.warm-up", () -> "false");
    }

    @LocalServerPort
    int port;

    @Autowired
    ImGatewayService gateway;

    @Autowired
    ObjectMapper json;

    private final HttpClient http = HttpClient.newHttpClient();
    private HttpServer mockTelegram;
    private final CopyOnWriteArrayList<String> mockTelegramSent = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUpMockTelegram() throws Exception {
        mockTelegramSent.clear();
        var polls = new AtomicInteger();
        mockTelegram = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockTelegram.createContext("/botTEST_TG_TOKEN/getMe", ex -> {
            byte[] body = "{\"ok\":true,\"result\":{\"username\":\"it_bot\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockTelegram.createContext("/botTEST_TG_TOKEN/getUpdates", ex -> {
            if (polls.incrementAndGet() > 1) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = "{\"ok\":true,\"result\":[]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockTelegram.createContext("/botTEST_TG_TOKEN/sendMessage", ex -> {
            mockTelegramSent.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"ok\":true,\"result\":{\"message_id\":901}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockTelegram.start();
    }

    @AfterEach
    void tearDown() {
        if (mockTelegram != null) mockTelegram.stop(0);
    }

    @Test
    void fullChannelCrudPairingIsolationAndProactivePushFlow() throws Exception {
        // 1. Metadata lists all 6 platform modes & 9 event kinds.
        JsonNode meta = getJson("/api/im/meta");
        assertThat(meta.path("platforms")).hasSize(6);
        assertThat(meta.path("events")).hasSize(ImEventKind.values().length);

        // 2. Create Telegram channel pointing at local mock Telegram server.
        String mockBase = "http://127.0.0.1:" + mockTelegram.getAddress().getPort();
        JsonNode created = postJson(
                "/api/im/channels",
                Map.ofEntries(
                        Map.entry("name", "集成测试 Telegram"),
                        Map.entry("platform", "TELEGRAM"),
                        Map.entry("enabled", true),
                        Map.entry("targetMode", "BOT"),
                        Map.entry("targetBotId", ""),
                        Map.entry("targetWorkspaceId", ""),
                        Map.entry("modelProfileId", "default"),
                        Map.entry("approvalMode", "SMART"),
                        Map.entry("groupRequireMention", true),
                        Map.entry("allowRemoteApproval", true),
                        Map.entry("config", Map.of("apiBaseUrl", mockBase)),
                        Map.entry("secrets", Map.of("botToken", "TEST_TG_TOKEN")),
                        Map.entry("subscribedEvents", ImEventKind.defaultSubscribed()),
                        Map.entry("revision", 0)));
        String channelId = created.path("id").asText();
        assertThat(channelId).isNotBlank();
        assertThat(created.path("secretsConfigured").path("botToken").asBoolean())
                .isTrue();
        // Secrets must never be echoed back.
        assertThat(created.toString()).doesNotContain("TEST_TG_TOKEN");

        // 3. Unauthorized inbound message generates a 4-digit pairing code and sends instructions.
        gateway.onMessage(new InboundMessage(
                channelId,
                ImPlatform.TELEGRAM,
                PeerType.PRIVATE,
                "chat-100",
                "user-100",
                "Alice",
                "你好",
                true,
                "m1",
                "",
                List.of(),
                "ev-pair-1"));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            JsonNode ch = getJson("/api/im/channels/" + channelId);
            assertThat(ch.path("pendingPairings")).hasSize(1);
        });
        String code = getJson("/api/im/channels/" + channelId)
                .path("pendingPairings")
                .get(0)
                .path("code")
                .asText();
        assertThat(code).matches("\\d{4}");
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(mockTelegramSent.stream().anyMatch(s -> s.contains(code)))
                        .isTrue());

        // 4. Confirm pairing via REST API and wait for welcome push.
        JsonNode paired = postJson(
                "/api/im/channels/" + channelId + "/pair/confirm", Map.of("code", code, "displayName", "Alice 办公号"));
        assertThat(paired.path("peerId").asText()).isEqualTo("chat-100");
        assertThat(paired.path("displayName").asText()).isEqualTo("Alice 办公号");
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(mockTelegramSent.stream().anyMatch(s -> s.contains("授权配对成功")))
                        .isTrue());

        // 5. Group message without @mention is silently ignored when groupRequireMention=true.
        int sentBeforeGroup = mockTelegramSent.size();
        gateway.onMessage(new InboundMessage(
                channelId,
                ImPlatform.TELEGRAM,
                PeerType.GROUP,
                "grp-200",
                "stranger",
                "Stranger",
                "普通群聊发言",
                false,
                "m2",
                "",
                List.of(),
                "ev-grp-ignore"));
        Thread.sleep(250);
        assertThat(mockTelegramSent.size()).isEqualTo(sentBeforeGroup);
        assertThat(mockTelegramSent.stream().anyMatch(s -> s.contains("grp-200")))
                .isFalse();

        // 6. Slash command /status works for authorized peer.
        int sentBeforeStatus = mockTelegramSent.size();
        gateway.onMessage(new InboundMessage(
                channelId,
                ImPlatform.TELEGRAM,
                PeerType.PRIVATE,
                "chat-100",
                "user-100",
                "Alice",
                "/status",
                true,
                "m3",
                "",
                List.of(),
                "ev-status-1"));
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(mockTelegramSent.size()).isGreaterThan(sentBeforeStatus));
        assertThat(mockTelegramSent.getLast()).contains("Bot 独立会话");

        // 7. Proactive Bot task outcome notification redacts secrets and logs delivery.
        int sentBeforePush = mockTelegramSent.size();
        gateway.notifyBotTask(new BotOrchestrator.TaskOutcome(
                "task-1",
                "bot-1",
                "小助",
                "每日巡检",
                true,
                true,
                "COMPLETED",
                "巡检完成，注意不要泄露 sk-1234567890abcdefghijklmnop",
                ""));
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(mockTelegramSent.size()).isGreaterThan(sentBeforePush));
        String pushed = mockTelegramSent.getLast();
        assertThat(pushed).contains("每日巡检");
        assertThat(pushed).doesNotContain("sk-1234567890abcdefghijklmnop");

        // 8. Test push API and delivery audit logs.
        JsonNode testRes = postJson("/api/im/channels/" + channelId + "/test", Map.of("text", "探活测试"));
        assertThat(testRes.path("sent").asInt()).isEqualTo(1);
        JsonNode deliveries = getJson("/api/im/channels/" + channelId + "/deliveries");
        assertThat(deliveries.size()).isGreaterThanOrEqualTo(2);

        // 9. Clean up channel.
        postJson("/api/im/channels/" + channelId + "/delete", Map.of());
        assertThat(getJson("/api/im/channels").size()).isZero();
    }

    private JsonNode getJson(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return json.readTree(resp.body());
    }

    private JsonNode postJson(String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return json.readTree(resp.body());
    }
}
