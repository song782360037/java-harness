package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.buildMultipart;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.splitChunks;
import static dev.javaharness.adapters.im.ImHttpSupport.trimTrailingSlash;
import static dev.javaharness.adapters.im.ImHttpSupport.writeJson;

import com.fasterxml.jackson.databind.JsonNode;
import dev.javaharness.adapters.im.FeishuPbbp2Codec.Frame;
import dev.javaharness.adapters.im.FeishuPbbp2Codec.Header;
import dev.javaharness.adapters.im.ImModels.ActionButton;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.InboundAttachment;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.InteractiveCallback;
import dev.javaharness.adapters.im.ImModels.OutboundAttachment;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SendResult;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 飞书（Feishu / Lark）官方开放平台 WebSocket 长连接适配器：
 * 1. 通过 {@code /callback/ws/endpoint} 获取动态 WS 地址，使用纯 Java {@link FeishuPbbp2Codec} 编解码二进制帧；
 * 2. 自动续期 {@code tenant_access_token}，接收 {@code im.message.receive_v1}（文本/富文本/图片/文件）与 {@code card.action.trigger} 按钮回调；
 * 3. 原生发送交互卡片 JSON 2.0（含 Markdown 与按钮），支持 {@code PATCH} 节流流式更新卡片与图片/文件回传。
 */
public final class FeishuWsClient implements ImChannelClient {
    public static final String DEFAULT_BASE_URL = "https://open.feishu.cn";
    private static final Logger log = LoggerFactory.getLogger(FeishuWsClient.class);

    private final ChannelConfig channel;
    private final String baseUrl;
    private final String appId;
    private final String appSecret;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));
    private final AtomicReference<WebSocket> activeWs = new AtomicReference<>();
    private final AtomicLong seqGen = new AtomicLong(1);
    private final Map<String, byte[][]> fragmentCache = new ConcurrentHashMap<>();

    private volatile Listener listener;
    private volatile boolean running;
    private volatile String cachedToken = "";
    private volatile Instant tokenExpiresAt = Instant.EPOCH;
    private volatile int serviceId;
    private Thread runnerThread;
    private ScheduledExecutorService heartbeat;

    public FeishuWsClient(ChannelConfig channel) {
        this.channel = channel;
        this.baseUrl = trimTrailingSlash(channel.cfg("baseUrl"), DEFAULT_BASE_URL);
        this.appId = channel.cfg("appId");
        this.appSecret = channel.secret("appSecret");
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.FEISHU;
    }

    @Override
    public boolean supportsStreamingUpdate() {
        return true;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (appId.isBlank() || appSecret.isBlank()) {
            updateState(ConnectionState.error("请填写飞书开放平台 App ID 与 App Secret", null));
            return;
        }
        running = true;
        heartbeat = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .daemon()
                .name("im-feishu-hb-" + channel.id())
                .factory());
        runnerThread = Thread.ofVirtual().name("im-feishu-" + channel.id()).start(this::connectLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (appId.isBlank() || appSecret.isBlank()) return SendResult.fail("缺少飞书 App ID / App Secret");
        if (message.peerId().isBlank()) return SendResult.fail("缺少飞书目标 chat_id / open_id");
        try {
            String token = tenantAccessToken();
            String receiveIdType = resolveReceiveIdType(message.peerType(), message.peerId());
            List<String> chunks = splitChunks(message.effectiveText(), 3500);
            String lastMessageId = "";
            for (int i = 0; i < chunks.size(); i++) {
                OutboundMessage part = new OutboundMessage(
                        message.peerType(),
                        message.peerId(),
                        i == 0 ? message.title() : "",
                        chunks.get(i),
                        chunks.get(i),
                        message.replyToMessageId(),
                        message.replyToken(),
                        i == chunks.size() - 1 ? message.buttons() : List.of(),
                        List.of(),
                        message.streamingId(),
                        message.streamingFinish());
                String cardJson = buildCardJson(part);
                Map<String, Object> reqBody =
                        Map.of("receive_id", message.peerId(), "msg_type", "interactive", "content", cardJson);
                JsonNode resp =
                        postAuthed("/open-apis/im/v1/messages?receive_id_type=" + receiveIdType, token, reqBody);
                if (resp.path("code").asInt(-1) != 0) {
                    return SendResult.fail("飞书发送失败："
                            + resp.path("msg")
                                    .asText("code=" + resp.path("code").asInt()));
                }
                lastMessageId = resp.path("data").path("message_id").asText("");
            }
            for (OutboundAttachment attachment : message.attachments()) {
                sendAttachment(token, receiveIdType, message.peerId(), attachment);
            }
            return SendResult.ok(lastMessageId);
        } catch (Exception error) {
            return SendResult.fail("飞书发送异常：" + error.getMessage());
        }
    }

    @Override
    public SendResult updateMessage(String externalMessageId, OutboundMessage message) {
        if (externalMessageId == null || externalMessageId.isBlank()) return send(message);
        try {
            String token = tenantAccessToken();
            String cardJson = buildCardJson(message);
            byte[] bytes = writeJson(Map.of("content", cardJson)).getBytes(StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/open-apis/im/v1/messages/" + externalMessageId))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = readJson(resp.body());
            if (root.path("code").asInt(-1) == 0) return SendResult.ok(externalMessageId);
            return SendResult.fail("飞书更新卡片失败：" + root.path("msg").asText(""));
        } catch (Exception error) {
            return SendResult.fail("飞书更新卡片异常：" + error.getMessage());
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
            try {
                updateState(ConnectionState.connecting("正在申请飞书长连接端点…"));
                EndpointInfo endpoint = fetchWsEndpoint();
                serviceId = parseServiceId(endpoint.url());
                var binaryBuf = new ByteArrayOutputStream();
                WebSocket ws = http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .buildAsync(URI.create(endpoint.url()), new WebSocket.Listener() {
                            @Override
                            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                                byte[] chunk = new byte[data.remaining()];
                                data.get(chunk);
                                binaryBuf.write(chunk, 0, chunk.length);
                                if (last) {
                                    byte[] frameBytes = binaryBuf.toByteArray();
                                    binaryBuf.reset();
                                    handleBinaryFrame(webSocket, frameBytes);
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
                                updateState(ConnectionState.error("飞书长连接异常：" + error.getMessage(), Instant.now()));
                                closedLatch.countDown();
                            }
                        })
                        .join();
                activeWs.set(ws);
                Instant connectedAt = Instant.now();
                updateState(ConnectionState.connected(connectedAt, connectedAt, "飞书 WebSocket 长连接已建立"));
                backoffMs = 2000;

                int pingSec = Math.max(15, Math.min(endpoint.pingIntervalSeconds(), 120));
                var pingTask = heartbeat.scheduleAtFixedRate(() -> sendPing(ws), pingSec, pingSec, TimeUnit.SECONDS);
                try {
                    closedLatch.await();
                } finally {
                    pingTask.cancel(false);
                }
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("Feishu WS error on {}: {}", channel.id(), error.getMessage());
                updateState(ConnectionState.error("飞书连接断开，正在重连：" + error.getMessage(), Instant.now()));
            }
            if (!running) break;
            sleepQuietly(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 30_000);
        }
    }

    private record EndpointInfo(String url, int pingIntervalSeconds) {}

    private EndpointInfo fetchWsEndpoint() throws Exception {
        byte[] body = writeJson(Map.of("AppID", appId, "AppSecret", appSecret)).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/callback/ws/endpoint"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("locale", "zh")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode root = readJson(resp.body());
        if (root.path("code").asInt(-1) != 0) {
            throw new IllegalStateException("获取飞书长连接地址失败："
                    + root.path("msg").asText("code=" + root.path("code").asInt()));
        }
        String url = root.path("data").path("URL").asText("");
        if (url.isBlank()) throw new IllegalStateException("飞书未返回有效的 WebSocket URL");
        int pingInterval =
                root.path("data").path("ClientConfig").path("PingInterval").asInt(90);
        return new EndpointInfo(url, pingInterval);
    }

    private void sendPing(WebSocket ws) {
        if (!running || activeWs.get() != ws) return;
        try {
            Frame ping = new Frame(
                    seqGen.getAndIncrement(),
                    0,
                    serviceId,
                    FeishuPbbp2Codec.METHOD_CONTROL,
                    List.of(new Header("type", "ping")),
                    "",
                    "",
                    new byte[0]);
            ws.sendBinary(ByteBuffer.wrap(FeishuPbbp2Codec.encode(ping)), true);
        } catch (Exception ignored) {
            // Reconnect loop handles broken links.
        }
    }

    private void handleBinaryFrame(WebSocket ws, byte[] raw) {
        try {
            Frame frame = FeishuPbbp2Codec.decode(raw);
            Instant now = Instant.now();
            ConnectionState prev = state.get();
            updateState(ConnectionState.connected(
                    prev.connectedAt() != null ? prev.connectedAt() : now, now, "飞书 WebSocket 长连接已建立"));

            String type = frame.header("type");
            if (frame.method() == FeishuPbbp2Codec.METHOD_CONTROL) {
                if ("ping".equals(type)) {
                    Frame pong = new Frame(
                            frame.seqId(),
                            frame.logId(),
                            frame.service(),
                            FeishuPbbp2Codec.METHOD_CONTROL,
                            List.of(new Header("type", "pong")),
                            "",
                            "",
                            new byte[0]);
                    ws.sendBinary(ByteBuffer.wrap(FeishuPbbp2Codec.encode(pong)), true);
                }
                return;
            }
            if (frame.method() != FeishuPbbp2Codec.METHOD_DATA) return;

            byte[] payload = reassemblePayload(frame);
            if (payload == null) return;

            long started = System.currentTimeMillis();
            String ackBody = "{\"code\":200}";
            if ("event".equals(type)) {
                dispatchEventPayload(new String(payload, StandardCharsets.UTF_8));
            } else if ("card".equals(type)) {
                ackBody = dispatchCardAction(new String(payload, StandardCharsets.UTF_8));
            }
            long bizRt = Math.max(1, System.currentTimeMillis() - started);
            var ackHeaders = new ArrayList<>(frame.headers());
            ackHeaders.add(new Header("biz_rt", Long.toString(bizRt)));
            Frame ack = new Frame(
                    frame.seqId(),
                    frame.logId(),
                    frame.service(),
                    FeishuPbbp2Codec.METHOD_DATA,
                    ackHeaders,
                    "",
                    "",
                    ackBody.getBytes(StandardCharsets.UTF_8));
            ws.sendBinary(ByteBuffer.wrap(FeishuPbbp2Codec.encode(ack)), true);
        } catch (Exception error) {
            log.debug("Failed to process Feishu frame: {}", error.getMessage());
        }
    }

    private byte[] reassemblePayload(Frame frame) {
        int sum = parseInt(frame.header("sum"), 1);
        int seq = parseInt(frame.header("seq"), 0);
        String msgId = frame.header("message_id");
        if (sum <= 1 || msgId.isBlank()) return frame.payload();
        byte[][] parts = fragmentCache.computeIfAbsent(msgId, k -> new byte[sum][]);
        if (seq >= 0 && seq < parts.length) parts[seq] = frame.payload();
        for (byte[] part : parts) {
            if (part == null) return null;
        }
        fragmentCache.remove(msgId);
        var merged = new ByteArrayOutputStream();
        for (byte[] part : parts) merged.write(part, 0, part.length);
        return merged.toByteArray();
    }

    private void dispatchEventPayload(String jsonText) {
        JsonNode root = readJson(jsonText);
        String eventType = root.path("header").path("event_type").asText("");
        if (!"im.message.receive_v1".equals(eventType)) return;
        JsonNode event = root.path("event");
        JsonNode sender = event.path("sender");
        if ("app".equalsIgnoreCase(sender.path("sender_type").asText(""))) return;
        String senderId = sender.path("sender_id")
                .path("open_id")
                .asText(sender.path("sender_id").path("user_id").asText(""));
        JsonNode msg = event.path("message");
        String chatId = msg.path("chat_id").asText("");
        String chatType = msg.path("chat_type").asText("p2p");
        boolean isGroup = !"p2p".equalsIgnoreCase(chatType);
        PeerType peerType = isGroup ? PeerType.GROUP : PeerType.PRIVATE;
        String peerId = chatId.isBlank() ? senderId : chatId;
        if (peerId.isBlank()) return;

        String msgId = msg.path("message_id").asText("");
        String msgType = msg.path("message_type").asText("text");
        JsonNode contentNode = readJson(msg.path("content").asText("{}"));
        String text = "";
        var attachments = new ArrayList<InboundAttachment>();
        if ("text".equals(msgType)) {
            text = contentNode.path("text").asText("");
        } else if ("post".equals(msgType)) {
            text = extractPostText(contentNode);
        } else if ("image".equals(msgType)) {
            String key = contentNode.path("image_key").asText("");
            byte[] bytes = downloadResource(msgId, key, "image");
            if (bytes != null) attachments.add(new InboundAttachment("feishu-image.png", "image/png", bytes, "", true));
        } else if ("file".equals(msgType)) {
            String key = contentNode.path("file_key").asText("");
            String fname = contentNode.path("file_name").asText("feishu-file.bin");
            byte[] bytes = downloadResource(msgId, key, "file");
            if (bytes != null) {
                attachments.add(new InboundAttachment(fname, "application/octet-stream", bytes, "", false));
            }
        }
        // Strip Feishu placeholder mention tags like @_user_1
        boolean mentioned = !isGroup
                || (msg.has("mentions")
                        && msg.path("mentions").isArray()
                        && !msg.path("mentions").isEmpty())
                || text.strip().startsWith("/");
        String cleaned = text.replaceAll("@_user_\\d+\\s*", "").strip();
        if (cleaned.isEmpty() && attachments.isEmpty()) return;

        String eventId = root.path("header").path("event_id").asText(msgId);
        if (listener != null) {
            listener.onMessage(new InboundMessage(
                    channel.id(),
                    ImPlatform.FEISHU,
                    peerType,
                    peerId,
                    senderId,
                    senderId,
                    cleaned,
                    mentioned,
                    msgId,
                    "",
                    attachments,
                    eventId));
        }
    }

    private String dispatchCardAction(String jsonText) {
        JsonNode root = readJson(jsonText);
        JsonNode event = root.has("event") ? root.path("event") : root;
        JsonNode action = event.path("action");
        JsonNode value = action.path("value");
        String act = value.path("action").asText("");
        String targetId = value.path("targetId").asText("");
        String val = value.path("value").asText("");
        String openId = event.path("operator")
                .path("open_id")
                .asText(root.path("open_id").asText(""));
        String chatId = event.path("context")
                .path("open_chat_id")
                .asText(root.path("open_chat_id").asText(openId));
        String msgId = event.path("context")
                .path("open_message_id")
                .asText(root.path("open_message_id").asText(""));
        if (!act.isBlank() && listener != null) {
            listener.onCallback(new InteractiveCallback(
                    channel.id(),
                    ImPlatform.FEISHU,
                    chatId.startsWith("oc_") ? PeerType.GROUP : PeerType.PRIVATE,
                    chatId,
                    openId,
                    openId,
                    act,
                    targetId,
                    val,
                    root.path("header").path("event_id").asText(""),
                    msgId,
                    ""));
        }
        return writeJson(Map.of("code", 200, "data", Map.of("toast", Map.of("type", "info", "content", "已提交处理"))));
    }

    private byte[] downloadResource(String messageId, String fileKey, String type) {
        if (messageId.isBlank() || fileKey.isBlank()) return null;
        try {
            String token = tenantAccessToken();
            return downloadBytes(
                    http,
                    baseUrl + "/open-apis/im/v1/messages/" + messageId + "/resources/" + fileKey + "?type=" + type,
                    Map.of("Authorization", "Bearer " + token));
        } catch (Exception ignored) {
            return null;
        }
    }

    private void sendAttachment(String token, String receiveIdType, String peerId, OutboundAttachment attachment) {
        if (attachment == null || attachment.bytes() == null || attachment.bytes().length == 0) return;
        try {
            if (attachment.image()) {
                var multipart = buildMultipart(
                        Map.of("image_type", "message"),
                        "image",
                        attachment.filename(),
                        attachment.mediaType(),
                        attachment.bytes());
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/open-apis/im/v1/images"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", multipart.contentType())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.bytes()))
                        .build();
                JsonNode up = readJson(
                        http.send(req, HttpResponse.BodyHandlers.ofString()).body());
                String imageKey = up.path("data").path("image_key").asText("");
                if (!imageKey.isBlank()) {
                    postAuthed(
                            "/open-apis/im/v1/messages?receive_id_type=" + receiveIdType,
                            token,
                            Map.of(
                                    "receive_id",
                                    peerId,
                                    "msg_type",
                                    "image",
                                    "content",
                                    writeJson(Map.of("image_key", imageKey))));
                }
            } else {
                var multipart = buildMultipart(
                        Map.of("file_type", "stream", "file_name", attachment.filename()),
                        "file",
                        attachment.filename(),
                        attachment.mediaType(),
                        attachment.bytes());
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/open-apis/im/v1/files"))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", multipart.contentType())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.bytes()))
                        .build();
                JsonNode up = readJson(
                        http.send(req, HttpResponse.BodyHandlers.ofString()).body());
                String fileKey = up.path("data").path("file_key").asText("");
                if (!fileKey.isBlank()) {
                    postAuthed(
                            "/open-apis/im/v1/messages?receive_id_type=" + receiveIdType,
                            token,
                            Map.of(
                                    "receive_id",
                                    peerId,
                                    "msg_type",
                                    "file",
                                    "content",
                                    writeJson(Map.of("file_key", fileKey))));
                }
            }
        } catch (Exception error) {
            log.debug("Feishu attachment upload skipped: {}", error.getMessage());
        }
    }

    private synchronized String tenantAccessToken() throws Exception {
        if (!cachedToken.isBlank() && Instant.now().isBefore(tokenExpiresAt.minusSeconds(120))) {
            return cachedToken;
        }
        byte[] body =
                writeJson(Map.of("app_id", appId, "app_secret", appSecret)).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/open-apis/auth/v3/tenant_access_token/internal"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode root = readJson(resp.body());
        if (root.path("code").asInt(-1) != 0) {
            throw new IllegalStateException(
                    "获取飞书 tenant_access_token 失败：" + root.path("msg").asText(""));
        }
        cachedToken = root.path("tenant_access_token").asText("");
        long expireSec = root.path("expire").asLong(7200);
        tokenExpiresAt = Instant.now().plusSeconds(expireSec);
        return cachedToken;
    }

    private JsonNode postAuthed(String path, String token, Object body) throws Exception {
        byte[] bytes = writeJson(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return readJson(resp.body());
    }

    private String buildCardJson(OutboundMessage message) {
        var elements = new ArrayList<Map<String, Object>>();
        elements.add(Map.of("tag", "markdown", "content", message.effectiveText()));
        if (!message.buttons().isEmpty()) {
            var columns = new ArrayList<Map<String, Object>>();
            for (ActionButton btn : message.buttons()) {
                String btnType = switch (btn.style()) {
                    case PRIMARY -> "primary";
                    case DANGER -> "danger";
                    default -> "default";
                };
                Map<String, Object> buttonObj = new LinkedHashMap<>();
                buttonObj.put("tag", "button");
                buttonObj.put("text", Map.of("tag", "plain_text", "content", btn.label()));
                buttonObj.put("type", btnType);
                buttonObj.put(
                        "behaviors",
                        List.of(Map.of(
                                "type",
                                "callback",
                                "value",
                                Map.of("action", btn.action(), "targetId", btn.targetId(), "value", btn.value()))));
                columns.add(Map.of("tag", "column", "width", "auto", "elements", List.of(buttonObj)));
            }
            elements.add(Map.of("tag", "column_set", "flex_mode", "none", "columns", columns));
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("schema", "2.0");
        card.put("config", Map.of("wide_screen_mode", true));
        if (!message.title().isBlank()) {
            card.put(
                    "header",
                    Map.of("title", Map.of("tag", "plain_text", "content", message.title()), "template", "blue"));
        }
        card.put("body", Map.of("elements", elements));
        return writeJson(card);
    }

    private static String resolveReceiveIdType(PeerType peerType, String peerId) {
        if (peerId.startsWith("oc_")) return "chat_id";
        if (peerId.startsWith("ou_")) return "open_id";
        return peerType == PeerType.GROUP ? "chat_id" : "open_id";
    }

    private static String extractPostText(JsonNode node) {
        var sb = new StringBuilder();
        JsonNode content =
                node.has("content") ? node.path("content") : node.path("zh_cn").path("content");
        if (content.isArray()) {
            for (JsonNode line : content) {
                if (!line.isArray()) continue;
                for (JsonNode elem : line) {
                    if ("text".equals(elem.path("tag").asText())) {
                        sb.append(elem.path("text").asText(""));
                    }
                }
                sb.append('\n');
            }
        }
        return sb.toString().strip();
    }

    private static int parseServiceId(String url) {
        try {
            String query = URI.create(url).getQuery();
            if (query == null) return 0;
            for (String part : query.split("&")) {
                if (part.startsWith("service_id=")) return Integer.parseInt(part.substring("service_id=".length()));
            }
        } catch (Exception ignored) {
            // Fall back to 0.
        }
        return 0;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.strip());
        } catch (NumberFormatException error) {
            return fallback;
        }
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
