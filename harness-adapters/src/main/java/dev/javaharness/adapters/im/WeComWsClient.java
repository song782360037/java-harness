package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.decodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.encodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.stripMentionPrefix;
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
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 企业微信官方智能机器人 WebSocket 长连接适配器：
 * 1. 主动连接 {@code wss://openws.work.weixin.qq.com}（支持私有化自定义地址），发送 {@code aibot_subscribe} 鉴权并维持 30 秒心跳；
 * 2. 接收 {@code aibot_msg_callback}（文本/Markdown/图片/文件）与 {@code aibot_event_callback}（模板卡片按钮点击回调）；
 * 3. 回复支持原生流式输出 {@code aibot_respond_msg}（{@code stream.id} + {@code finish}）与交互卡片按钮，主动推送走 {@code aibot_send_msg}。
 */
public final class WeComWsClient implements ImChannelClient {
    public static final String DEFAULT_WS_URL = "wss://openws.work.weixin.qq.com";
    private static final Logger log = LoggerFactory.getLogger(WeComWsClient.class);

    private final ChannelConfig channel;
    private final String wsUrl;
    private final String botId;
    private final String secret;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));
    private final AtomicReference<WebSocket> activeWs = new AtomicReference<>();

    private volatile Listener listener;
    private volatile boolean running;
    private Thread runnerThread;
    private ScheduledExecutorService heartbeat;

    public WeComWsClient(ChannelConfig channel) {
        this.channel = channel;
        String configured = channel.cfg("wsUrl");
        this.wsUrl = configured.isBlank() ? DEFAULT_WS_URL : configured.strip();
        this.botId = channel.cfg("botId");
        this.secret = channel.secret("secret");
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.WECOM;
    }

    @Override
    public boolean supportsStreamingUpdate() {
        return true;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (botId.isBlank() || secret.isBlank()) {
            updateState(ConnectionState.error("请填写企业微信智能机器人的 Bot ID 与 Secret", null));
            return;
        }
        running = true;
        heartbeat = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("im-wecom-hb-" + channel.id()).factory());
        runnerThread = Thread.ofVirtual().name("im-wecom-" + channel.id()).start(this::connectLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public SendResult send(OutboundMessage message) {
        WebSocket ws = activeWs.get();
        if (ws == null) return SendResult.fail("企业微信长连接未建立");
        try {
            String streamId = message.streamingId().isBlank()
                    ? "st_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                    : message.streamingId();
            if (!message.replyToken().isBlank()) {
                return sendRespondFrame(ws, message, streamId);
            }
            return sendProactiveFrame(ws, message);
        } catch (Exception error) {
            return SendResult.fail("企业微信发送失败：" + error.getMessage());
        }
    }

    @Override
    public SendResult updateMessage(String externalMessageId, OutboundMessage message) {
        WebSocket ws = activeWs.get();
        if (ws == null) return SendResult.fail("企业微信长连接未建立");
        if (message.replyToken().isBlank()) return sendProactiveFrame(ws, message);
        String streamId = externalMessageId != null && !externalMessageId.isBlank()
                ? externalMessageId
                : (message.streamingId().isBlank() ? UUID.randomUUID().toString() : message.streamingId());
        return sendRespondFrame(ws, message, streamId);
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

    private SendResult sendRespondFrame(WebSocket ws, OutboundMessage message, String streamId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!message.buttons().isEmpty()) {
            body.put("msgtype", "template_card");
            body.put("template_card", buildTemplateCard(message));
        } else {
            String content = formatMarkdown(message);
            body.put("msgtype", "markdown");
            body.put("markdown", Map.of("content", content));
            body.put("stream", Map.of("id", streamId, "finish", message.streamingFinish()));
        }
        Map<String, Object> frame =
                Map.of("cmd", "aibot_respond_msg", "headers", Map.of("req_id", message.replyToken()), "body", body);
        ws.sendText(writeJson(frame), true).join();
        return SendResult.ok(streamId);
    }

    private SendResult sendProactiveFrame(WebSocket ws, OutboundMessage message) {
        String reqId = "push_" + System.currentTimeMillis() + "_"
                + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chatid", message.peerId());
        body.put("chat_type", message.peerType() == PeerType.GROUP ? 2 : 1);
        if (!message.buttons().isEmpty()) {
            body.put("msgtype", "template_card");
            body.put("template_card", buildTemplateCard(message));
        } else {
            body.put("msgtype", "markdown");
            body.put("markdown", Map.of("content", formatMarkdown(message)));
        }
        Map<String, Object> frame = Map.of("cmd", "aibot_send_msg", "headers", Map.of("req_id", reqId), "body", body);
        ws.sendText(writeJson(frame), true).join();
        return SendResult.ok(reqId);
    }

    private Map<String, Object> buildTemplateCard(OutboundMessage message) {
        var buttons = new ArrayList<Map<String, Object>>();
        for (ActionButton btn : message.buttons()) {
            buttons.add(Map.of(
                    "text", btn.label(),
                    "style", btn.style() == ButtonStyle.PRIMARY ? 1 : (btn.style() == ButtonStyle.DANGER ? 3 : 2),
                    "key", encodeCallbackData(btn.action(), btn.targetId(), btn.value())));
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("card_type", "button_interaction");
        card.put("main_title", Map.of("title", message.title().isBlank() ? "Java Harness 通知" : message.title()));
        card.put("sub_title_text", message.effectivePlainText());
        card.put("button_list", buttons);
        card.put(
                "task_id",
                "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        return card;
    }

    private void connectLoop() {
        long backoffMs = 2000;
        while (running && !Thread.currentThread().isInterrupted()) {
            var closedLatch = new CountDownLatch(1);
            try {
                updateState(ConnectionState.connecting("正在连接企业微信长连接…"));
                var buffer = new StringBuilder();
                WebSocket ws = http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                buffer.append(data);
                                if (last) {
                                    String full = buffer.toString();
                                    buffer.setLength(0);
                                    handleIncomingFrame(full);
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
                                updateState(ConnectionState.error("企业微信连接异常：" + error.getMessage(), Instant.now()));
                                closedLatch.countDown();
                            }
                        })
                        .join();
                activeWs.set(ws);
                sendSubscribe(ws);
                Instant connectedAt = Instant.now();
                updateState(ConnectionState.connected(connectedAt, connectedAt, "企业微信 WebSocket 已连接"));
                backoffMs = 2000;

                var pingTask = heartbeat.scheduleAtFixedRate(() -> sendPing(ws), 30, 30, TimeUnit.SECONDS);
                try {
                    closedLatch.await();
                } finally {
                    pingTask.cancel(false);
                }
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("WeCom WS error on {}: {}", channel.id(), error.getMessage());
                updateState(ConnectionState.error("连接断开，正在重连：" + error.getMessage(), Instant.now()));
            }
            if (!running) break;
            sleepQuietly(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 30_000);
        }
    }

    private void sendSubscribe(WebSocket ws) {
        String reqId = "sub_" + System.currentTimeMillis();
        Map<String, Object> frame = Map.of(
                "cmd", "aibot_subscribe",
                "headers", Map.of("req_id", reqId),
                "body", Map.of("bot_id", botId, "secret", secret));
        ws.sendText(writeJson(frame), true).join();
    }

    private void sendPing(WebSocket ws) {
        if (!running || activeWs.get() != ws) return;
        try {
            Map<String, Object> frame =
                    Map.of("cmd", "ping", "headers", Map.of("req_id", "ping_" + System.currentTimeMillis()));
            ws.sendText(writeJson(frame), true);
        } catch (Exception ignored) {
            // Reconnect loop handles broken connections.
        }
    }

    private void handleIncomingFrame(String raw) {
        JsonNode root = readJson(raw);
        String cmd = root.path("cmd").asText("");
        String reqId = root.path("headers").path("req_id").asText("");
        JsonNode body = root.path("body");
        Instant now = Instant.now();
        ConnectionState prev = state.get();
        updateState(ConnectionState.connected(
                prev.connectedAt() != null ? prev.connectedAt() : now, now, "企业微信 WebSocket 已连接"));

        if ("aibot_msg_callback".equals(cmd)) {
            dispatchMessageCallback(reqId, body);
        } else if ("aibot_event_callback".equals(cmd)) {
            dispatchEventCallback(reqId, body);
        }
    }

    private void dispatchMessageCallback(String reqId, JsonNode body) {
        String chatTypeRaw = body.path("chattype").asText(body.path("chat_type").asText("single"));
        boolean isGroup = "group".equalsIgnoreCase(chatTypeRaw) || "2".equals(chatTypeRaw);
        PeerType peerType = isGroup ? PeerType.GROUP : PeerType.PRIVATE;
        String senderId =
                body.path("from").path("userid").asText(body.path("sender_id").asText(""));
        String senderName = body.path("from").path("name").asText(senderId);
        String peerId = isGroup
                ? body.path("chatid").asText(senderId)
                : (senderId.isBlank() ? body.path("chatid").asText("") : senderId);
        if (peerId.isBlank()) return;

        String msgType = body.path("msgtype").asText("text");
        String text = "";
        var attachments = new ArrayList<InboundAttachment>();
        if ("text".equals(msgType)) {
            text = body.path("text").path("content").asText("");
        } else if ("markdown".equals(msgType)) {
            text = body.path("markdown").path("content").asText("");
        } else if ("mixed".equals(msgType)) {
            var sb = new StringBuilder();
            for (JsonNode item : body.path("mixed").path("msg_item")) {
                String t = item.path("msgtype").asText("");
                if ("text".equals(t)) {
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(item.path("text").path("content").asText(""));
                } else if ("image".equals(t)) {
                    String url = item.path("image").path("url").asText("");
                    byte[] bytes = downloadBytes(http, url, Map.of());
                    if (bytes != null) {
                        attachments.add(new InboundAttachment("wecom-image.png", "image/png", bytes, url, true));
                    }
                }
            }
            text = sb.toString();
        } else if ("image".equals(msgType)) {
            String url = body.path("image").path("url").asText("");
            byte[] bytes = downloadBytes(http, url, Map.of());
            if (bytes != null) attachments.add(new InboundAttachment("wecom-image.png", "image/png", bytes, url, true));
        } else if ("file".equals(msgType)) {
            String url = body.path("file").path("url").asText("");
            String fname = body.path("file").path("filename").asText("wecom-file.bin");
            byte[] bytes = downloadBytes(http, url, Map.of());
            if (bytes != null) {
                attachments.add(new InboundAttachment(fname, "application/octet-stream", bytes, url, false));
            }
        }
        String cleaned = isGroup ? stripMentionPrefix(text) : text.strip();
        if (cleaned.isEmpty() && attachments.isEmpty()) return;

        String msgId = body.path("msgid").asText(reqId);
        // Enterprise WeChat group bots only push callbacks when @mentioned.
        boolean mentioned = true;
        if (listener != null) {
            listener.onMessage(new InboundMessage(
                    channel.id(),
                    ImPlatform.WECOM,
                    peerType,
                    peerId,
                    senderId,
                    senderName,
                    cleaned,
                    mentioned,
                    msgId,
                    reqId,
                    attachments,
                    msgId));
        }
    }

    private void dispatchEventCallback(String reqId, JsonNode body) {
        String eventType = body.path("event").path("eventtype").asText("");
        if (!"template_card_event".equals(eventType)) return;
        String eventKey =
                body.path("event").path("template_card_event").path("event_key").asText("");
        if (eventKey.isBlank()) return;
        String[] decoded = decodeCallbackData(eventKey);
        String chatTypeRaw = body.path("chattype").asText("single");
        boolean isGroup = "group".equalsIgnoreCase(chatTypeRaw);
        String senderId = body.path("from").path("userid").asText("");
        String peerId = isGroup ? body.path("chatid").asText(senderId) : senderId;
        if (listener != null) {
            listener.onCallback(new InteractiveCallback(
                    channel.id(),
                    ImPlatform.WECOM,
                    isGroup ? PeerType.GROUP : PeerType.PRIVATE,
                    peerId,
                    senderId,
                    senderId,
                    decoded[0],
                    decoded[1],
                    decoded[2],
                    reqId,
                    body.path("msgid").asText(""),
                    reqId));
        }
    }

    private static String formatMarkdown(OutboundMessage message) {
        var sb = new StringBuilder();
        if (!message.title().isBlank())
            sb.append("### ").append(message.title()).append("\n\n");
        sb.append(message.effectiveText());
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
