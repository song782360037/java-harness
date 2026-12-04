package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.decodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.encodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.splitChunks;
import static dev.javaharness.adapters.im.ImHttpSupport.stripMentionPrefix;
import static dev.javaharness.adapters.im.ImHttpSupport.trimTrailingSlash;
import static dev.javaharness.adapters.im.ImHttpSupport.writeJson;

import com.fasterxml.jackson.databind.JsonNode;
import dev.javaharness.adapters.im.ImModels.ActionButton;
import dev.javaharness.adapters.im.ImModels.ButtonStyle;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.InboundAttachment;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.InteractiveCallback;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SendResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * QQ 官方机器人开放平台 API v2 WebSocket Gateway 适配器：
 * 1. 通过 {@code https://bots.qq.com/app/getAppAccessToken} 获取并自动续期 {@code access_token}；
 * 2. 通过 {@code /gateway} 建连 WS，遵循 {@code op:10 Hello → op:2 Identify (GROUP_AND_C2C_EVENT) → op:1 Heartbeat → op:0 Dispatch}；
 * 3. 支持 {@code C2C_MESSAGE_CREATE}、{@code GROUP_AT_MESSAGE_CREATE}、{@code INTERACTION_CREATE} 回调与单聊/群聊消息回复。
 */
public final class QqOfficialWsClient implements ImChannelClient {
    public static final String DEFAULT_TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken";
    public static final String DEFAULT_API_BASE = "https://api.sgroup.qq.com";
    // GROUP_AND_C2C_EVENT (1 << 25) | INTERACTION (1 << 26)
    private static final int DEFAULT_INTENTS = (1 << 25) | (1 << 26);
    private static final Logger log = LoggerFactory.getLogger(QqOfficialWsClient.class);

    private final ChannelConfig channel;
    private final String appId;
    private final String clientSecret;
    private final String tokenUrl;
    private final String apiBase;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));
    private final AtomicReference<WebSocket> activeWs = new AtomicReference<>();
    private final AtomicInteger msgSeq = new AtomicInteger(1);

    private volatile Listener listener;
    private volatile boolean running;
    private volatile String cachedToken = "";
    private volatile Instant tokenExpiresAt = Instant.EPOCH;
    private volatile Long lastSeq;
    private Thread runnerThread;
    private ScheduledExecutorService heartbeat;

    public QqOfficialWsClient(ChannelConfig channel) {
        this.channel = channel;
        this.appId = channel.cfg("appId");
        this.clientSecret = channel.secret("clientSecret");
        String configuredTokenUrl = channel.cfg("tokenUrl");
        this.tokenUrl = configuredTokenUrl.isBlank() ? DEFAULT_TOKEN_URL : configuredTokenUrl.strip();
        this.apiBase = trimTrailingSlash(channel.cfg("apiBaseUrl"), DEFAULT_API_BASE);
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.QQ_OFFICIAL;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (appId.isBlank() || clientSecret.isBlank()) {
            updateState(ConnectionState.error("请填写 QQ 官方机器人的 AppID 与 ClientSecret", null));
            return;
        }
        running = true;
        heartbeat = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("im-qqbot-hb-" + channel.id()).factory());
        runnerThread = Thread.ofVirtual().name("im-qqbot-" + channel.id()).start(this::connectLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (appId.isBlank() || clientSecret.isBlank()) return SendResult.fail("缺少 QQ 官方机器人凭据");
        if (message.peerId().isBlank()) return SendResult.fail("缺少目标 openid / group_openid");
        try {
            String token = accessToken();
            String path = message.peerType() == PeerType.GROUP
                    ? "/v2/groups/" + message.peerId() + "/messages"
                    : "/v2/users/" + message.peerId() + "/messages";
            String formatted = formatPlainBody(message);
            List<String> chunks = splitChunks(formatted, 1800);
            String lastId = "";
            for (int i = 0; i < chunks.size(); i++) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("content", chunks.get(i));
                body.put("msg_type", 0);
                body.put("msg_seq", msgSeq.getAndIncrement());
                if (!message.replyToMessageId().isBlank()) {
                    body.put("msg_id", message.replyToMessageId());
                }
                if (i == chunks.size() - 1 && !message.buttons().isEmpty()) {
                    body.put("keyboard", buildKeyboard(message.buttons()));
                }
                JsonNode resp = postAuthed(path, token, body);
                if (resp.has("code") && resp.path("code").asInt(0) != 0) {
                    // Retry without keyboard if the bot lacks QQ official keyboard permission.
                    if (body.containsKey("keyboard")) {
                        body.remove("keyboard");
                        resp = postAuthed(path, token, body);
                    }
                    if (resp.has("code") && resp.path("code").asInt(0) != 0) {
                        return SendResult.fail("QQ 官方消息发送失败："
                                + resp.path("message")
                                        .asText("code=" + resp.path("code").asInt()));
                    }
                }
                lastId = resp.path("id").asText("");
            }
            return SendResult.ok(lastId);
        } catch (Exception error) {
            return SendResult.fail("QQ 官方消息发送异常：" + error.getMessage());
        }
    }

    @Override
    public void ackCallback(InteractiveCallback callback, String toastText) {
        if (callback == null || callback.callbackId().isBlank()) return;
        try {
            String token = accessToken();
            byte[] bytes = writeJson(Map.of("code", 0)).getBytes(StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + "/interactions/" + callback.callbackId()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "QQBot " + token)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
            // Best-effort.
        }
    }

    @Override
    public synchronized void close() {
        running = false;
        WebSocket ws = activeWs.getAndSet(null);
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (Exception ignored) {
                ws.abort();
            }
        }
        if (heartbeat != null) heartbeat.shutdownNow();
        if (runnerThread != null) runnerThread.interrupt();
        updateState(ConnectionState.disconnected("已停止"));
    }

    private void connectLoop() {
        long backoffMs = 2000;
        while (running && !Thread.currentThread().isInterrupted()) {
            var closedLatch = new CountDownLatch(1);
            var hbFutureRef = new AtomicReference<java.util.concurrent.ScheduledFuture<?>>();
            try {
                updateState(ConnectionState.connecting("正在获取 QQ 官方 Gateway 地址…"));
                String token = accessToken();
                String wsUrl = fetchGatewayUrl(token);
                var buf = new StringBuilder();
                WebSocket ws = http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                buf.append(data);
                                if (last) {
                                    String full = buf.toString();
                                    buf.setLength(0);
                                    handleGatewayFrame(webSocket, full, token, hbFutureRef);
                                }
                                webSocket.request(1);
                                return CompletableFuture.completedFuture(null);
                            }

                            @Override
                            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                                activeWs.compareAndSet(webSocket, null);
                                closedLatch.countDown();
                                return CompletableFuture.completedFuture(null);
                            }

                            @Override
                            public void onError(WebSocket webSocket, Throwable error) {
                                activeWs.compareAndSet(webSocket, null);
                                updateState(ConnectionState.error("QQ 官方 WS 异常：" + error.getMessage(), Instant.now()));
                                closedLatch.countDown();
                            }
                        })
                        .join();
                activeWs.set(ws);
                backoffMs = 2000;
                try {
                    closedLatch.await();
                } finally {
                    var f = hbFutureRef.getAndSet(null);
                    if (f != null) f.cancel(false);
                }
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("QQ Official WS error: {}", error.getMessage());
                updateState(ConnectionState.error("连接断开，正在重连：" + error.getMessage(), Instant.now()));
            }
            if (!running) break;
            sleepQuietly(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 30_000);
        }
    }

    private void handleGatewayFrame(
            WebSocket ws,
            String raw,
            String token,
            AtomicReference<java.util.concurrent.ScheduledFuture<?>> hbFutureRef) {
        JsonNode root = readJson(raw);
        int op = root.path("op").asInt(-1);
        if (root.has("s") && !root.path("s").isNull()) lastSeq = root.path("s").asLong();
        if (op == 10) {
            long intervalMs = root.path("d").path("heartbeat_interval").asLong(45_000);
            Map<String, Object> identify = Map.of(
                    "op",
                    2,
                    "d",
                    Map.of("token", "QQBot " + token, "intents", DEFAULT_INTENTS, "shard", List.of(0, 1)));
            ws.sendText(writeJson(identify), true);
            var existing = hbFutureRef.getAndSet(heartbeat.scheduleAtFixedRate(
                    () -> sendHeartbeat(ws), intervalMs, intervalMs, TimeUnit.MILLISECONDS));
            if (existing != null) existing.cancel(false);
            return;
        }
        if (op == 11) {
            Instant now = Instant.now();
            ConnectionState prev = state.get();
            updateState(ConnectionState.connected(
                    prev.connectedAt() != null ? prev.connectedAt() : now, now, "QQ 官方 Gateway 已连接"));
            return;
        }
        if (op == 7 || op == 9) {
            ws.abort();
            return;
        }
        if (op != 0) return;

        String eventType = root.path("t").asText("");
        JsonNode d = root.path("d");
        Instant now = Instant.now();
        ConnectionState prev = state.get();
        updateState(ConnectionState.connected(
                prev.connectedAt() != null ? prev.connectedAt() : now, now, "QQ 官方 Gateway 已连接"));

        if ("READY".equals(eventType)) {
            updateState(ConnectionState.connected(now, now, "QQ 官方机器人已就绪"));
            return;
        }
        if ("C2C_MESSAGE_CREATE".equals(eventType)) {
            dispatchMessage(
                    PeerType.PRIVATE, d.path("author").path("user_openid").asText(""), d);
        } else if ("GROUP_AT_MESSAGE_CREATE".equals(eventType)) {
            dispatchMessage(PeerType.GROUP, d.path("group_openid").asText(""), d);
        } else if ("INTERACTION_CREATE".equals(eventType)) {
            dispatchInteraction(d);
        }
    }

    private void dispatchMessage(PeerType peerType, String peerId, JsonNode d) {
        if (peerId.isBlank()) return;
        String senderId = d.path("author")
                .path("member_openid")
                .asText(d.path("author").path("user_openid").asText(peerId));
        String content = stripMentionPrefix(d.path("content").asText(""));
        var attachments = new ArrayList<InboundAttachment>();
        JsonNode atts = d.path("attachments");
        if (atts.isArray()) {
            for (JsonNode att : atts) {
                String url = att.path("url").asText("");
                String fname = att.path("filename").asText("qq-file.bin");
                String ctype = att.path("content_type").asText("application/octet-stream");
                byte[] bytes = downloadBytes(http, url, Map.of());
                if (bytes != null) {
                    attachments.add(new InboundAttachment(fname, ctype, bytes, url, ctype.startsWith("image/")));
                }
            }
        }
        if (content.isEmpty() && attachments.isEmpty()) return;
        String msgId = d.path("id").asText("");
        if (listener != null) {
            listener.onMessage(new InboundMessage(
                    channel.id(),
                    ImPlatform.QQ_OFFICIAL,
                    peerType,
                    peerId,
                    senderId,
                    senderId,
                    content,
                    true,
                    msgId,
                    msgId,
                    attachments,
                    msgId));
        }
    }

    private void dispatchInteraction(JsonNode d) {
        String buttonData = d.path("data").path("resolved").path("button_data").asText("");
        if (buttonData.isBlank()) return;
        String[] decoded = decodeCallbackData(buttonData);
        boolean isGroup = !d.path("group_openid").asText("").isBlank();
        String peerId = isGroup
                ? d.path("group_openid").asText("")
                : d.path("user_openid").asText("");
        if (peerId.isBlank() || listener == null) return;
        String senderId =
                d.path("group_member_openid").asText(d.path("user_openid").asText(peerId));
        listener.onCallback(new InteractiveCallback(
                channel.id(),
                ImPlatform.QQ_OFFICIAL,
                isGroup ? PeerType.GROUP : PeerType.PRIVATE,
                peerId,
                senderId,
                senderId,
                decoded[0],
                decoded[1],
                decoded[2],
                d.path("id").asText(""),
                "",
                ""));
    }

    private void sendHeartbeat(WebSocket ws) {
        if (!running || activeWs.get() != ws) return;
        try {
            Map<String, Object> hb = new LinkedHashMap<>();
            hb.put("op", 1);
            hb.put("d", lastSeq);
            ws.sendText(writeJson(hb), true);
        } catch (Exception ignored) {
            // Reconnect handles failures.
        }
    }

    private synchronized String accessToken() throws Exception {
        if (!cachedToken.isBlank() && Instant.now().isBefore(tokenExpiresAt.minusSeconds(60))) {
            return cachedToken;
        }
        byte[] bytes =
                writeJson(Map.of("appId", appId, "clientSecret", clientSecret)).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode root = readJson(resp.body());
        String token = root.path("access_token").asText("");
        if (token.isBlank()) {
            throw new IllegalStateException("获取 QQ access_token 失败：" + resp.body());
        }
        long expiresIn = root.path("expires_in").asLong(7200);
        cachedToken = token;
        tokenExpiresAt = Instant.now().plusSeconds(expiresIn);
        return cachedToken;
    }

    private String fetchGatewayUrl(String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + "/gateway"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "QQBot " + token)
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode root = readJson(resp.body());
        String url = root.path("url").asText("");
        if (url.isBlank()) throw new IllegalStateException("未获取到 QQ Gateway WebSocket 地址");
        return url;
    }

    private JsonNode postAuthed(String path, String token, Object body) throws Exception {
        byte[] bytes = writeJson(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "QQBot " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return readJson(resp.body());
    }

    private Map<String, Object> buildKeyboard(List<ActionButton> buttons) {
        var btnList = new ArrayList<Map<String, Object>>();
        int id = 1;
        for (ActionButton btn : buttons) {
            btnList.add(Map.of(
                    "id", Integer.toString(id++),
                    "render_data",
                            Map.of(
                                    "label", btn.label(),
                                    "visited_label", btn.label(),
                                    "style", btn.style() == ButtonStyle.PRIMARY ? 1 : 0),
                    "action",
                            Map.of(
                                    "type", 1,
                                    "permission", Map.of("type", 2),
                                    "data", encodeCallbackData(btn.action(), btn.targetId(), btn.value()))));
        }
        return Map.of("content", Map.of("rows", List.of(Map.of("buttons", btnList))));
    }

    private static String formatPlainBody(OutboundMessage message) {
        var sb = new StringBuilder();
        if (!message.title().isBlank()) sb.append("【").append(message.title()).append("】\n");
        sb.append(message.effectivePlainText());
        if (!message.buttons().isEmpty()) {
            sb.append("\n\n可选指令：");
            for (var btn : message.buttons()) sb.append("\n· ").append(btn.label());
        }
        return sb.toString().strip();
    }

    private void updateState(ConnectionState next) {
        state.set(next);
        if (listener != null) listener.onStateChanged(channel.id(), next);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
