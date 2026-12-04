package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.buildMultipart;
import static dev.javaharness.adapters.im.ImHttpSupport.decodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.encodeCallbackData;
import static dev.javaharness.adapters.im.ImHttpSupport.escapeHtml;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.splitChunks;
import static dev.javaharness.adapters.im.ImHttpSupport.stripMentionPrefix;
import static dev.javaharness.adapters.im.ImHttpSupport.trimTrailingSlash;
import static dev.javaharness.adapters.im.ImHttpSupport.writeJson;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Telegram 官方 Bot API Long Polling 适配器：
 * 1. 支持自定义 {@code apiBaseUrl} 与 HTTP 代理（国内环境免折腾）；
 * 2. 长轮询 {@code getUpdates}（{@code message} + {@code callback_query}），自动持久化 {@code offset}；
 * 3. 原生支持 {@code InlineKeyboardMarkup} 审批/提问按钮回调、{@code editMessageText} 节流流式更新、{@code sendChatAction} 与图片/文件收发。
 */
public final class TelegramBotClient implements ImChannelClient {
    public static final String DEFAULT_BASE_URL = "https://api.telegram.org";
    private static final Logger log = LoggerFactory.getLogger(TelegramBotClient.class);

    private final ChannelConfig channel;
    private final String baseUrl;
    private final String botToken;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));

    private volatile Listener listener;
    private volatile boolean running;
    private volatile String botUsername = "";
    private volatile long offset;
    private Thread pollThread;

    public TelegramBotClient(ChannelConfig channel) {
        this.channel = channel;
        this.baseUrl = trimTrailingSlash(channel.cfg("apiBaseUrl"), DEFAULT_BASE_URL);
        this.botToken = channel.secret("botToken");
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
        this.offset = parseLong(channel.stateValue("last_update_id"), 0L);
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.TELEGRAM;
    }

    @Override
    public boolean supportsStreamingUpdate() {
        return true;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (botToken == null || botToken.isBlank()) {
            updateState(ConnectionState.error("请填写 Telegram Bot Token", null));
            return;
        }
        running = true;
        updateState(ConnectionState.connecting("正在连接 Telegram Bot API…"));
        pollThread = Thread.ofVirtual().name("im-tg-" + channel.id()).start(this::pollLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public void sendTyping(PeerType peerType, String peerId, String replyToken) {
        if (botToken.isBlank() || peerId.isBlank()) return;
        try {
            postJson("sendChatAction", Map.of("chat_id", peerId, "action", "typing"), Duration.ofSeconds(8));
        } catch (Exception ignored) {
            // Best-effort.
        }
    }

    @Override
    public void ackCallback(InteractiveCallback callback, String toastText) {
        if (callback == null || callback.callbackId().isBlank()) return;
        try {
            postJson(
                    "answerCallbackQuery",
                    Map.of("callback_query_id", callback.callbackId(), "text", toastText == null ? "已处理" : toastText),
                    Duration.ofSeconds(10));
        } catch (Exception ignored) {
            // Best-effort.
        }
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (botToken.isBlank()) return SendResult.fail("缺少 Telegram Bot Token");
        String chatId = message.peerId();
        if (chatId.isBlank()) return SendResult.fail("缺少 Telegram chat_id");
        String formatted = formatHtml(message);
        List<String> chunks = splitChunks(formatted, 3800);
        String lastMessageId = "";
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("chat_id", chatId);
            body.put("text", chunks.get(i));
            body.put("parse_mode", "HTML");
            body.put("disable_web_page_preview", true);
            if (i == 0 && !message.replyToMessageId().isBlank()) {
                long replyId = parseLong(message.replyToMessageId(), 0L);
                if (replyId > 0) body.put("reply_to_message_id", replyId);
            }
            if (i == chunks.size() - 1 && !message.buttons().isEmpty()) {
                body.put("reply_markup", buildInlineKeyboard(message.buttons()));
            }
            try {
                JsonNode resp = postJson("sendMessage", body, Duration.ofSeconds(20));
                if (!resp.path("ok").asBoolean(false)) {
                    // Fallback to plain text if HTML tags caused Telegram parser error.
                    body.remove("parse_mode");
                    body.put("text", i == 0 ? message.effectivePlainText() : chunks.get(i));
                    resp = postJson("sendMessage", body, Duration.ofSeconds(20));
                }
                if (!resp.path("ok").asBoolean(false)) {
                    return SendResult.fail(
                            "Telegram 发送失败：" + resp.path("description").asText(""));
                }
                lastMessageId = resp.path("result").path("message_id").asText("");
            } catch (Exception error) {
                return SendResult.fail("Telegram 发送异常：" + error.getMessage());
            }
        }
        for (OutboundAttachment attachment : message.attachments()) {
            sendAttachment(chatId, attachment);
        }
        return SendResult.ok(lastMessageId);
    }

    @Override
    public SendResult updateMessage(String externalMessageId, OutboundMessage message) {
        long msgId = parseLong(externalMessageId, 0L);
        if (msgId <= 0 || message.peerId().isBlank()) return send(message);
        try {
            String formatted = formatHtml(message);
            if (formatted.length() > 3900) formatted = formatted.substring(0, 3900) + "…";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("chat_id", message.peerId());
            body.put("message_id", msgId);
            body.put("text", formatted);
            body.put("parse_mode", "HTML");
            if (!message.buttons().isEmpty()) {
                body.put("reply_markup", buildInlineKeyboard(message.buttons()));
            }
            JsonNode resp = postJson("editMessageText", body, Duration.ofSeconds(15));
            if (resp.path("ok").asBoolean(false)) return SendResult.ok(externalMessageId);
            String desc = resp.path("description").asText("");
            if (desc.contains("message is not modified")) return SendResult.ok(externalMessageId);
            return SendResult.fail("Telegram 更新消息失败：" + desc);
        } catch (Exception error) {
            return SendResult.fail("Telegram 更新消息异常：" + error.getMessage());
        }
    }

    @Override
    public synchronized void close() {
        running = false;
        if (pollThread != null) pollThread.interrupt();
        updateState(ConnectionState.disconnected("已停止"));
    }

    private void pollLoop() {
        Instant connectedAt = null;
        long backoffMs = 1500;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                if (botUsername.isBlank()) {
                    JsonNode me = postJson("getMe", Map.of(), Duration.ofSeconds(15));
                    if (me.path("ok").asBoolean(false)) {
                        botUsername = me.path("result").path("username").asText("");
                    } else {
                        throw new IllegalStateException(me.path("description").asText("getMe 失败"));
                    }
                }
                Map<String, Object> req = new LinkedHashMap<>();
                if (offset > 0) req.put("offset", offset);
                req.put("timeout", 25);
                req.put("allowed_updates", List.of("message", "callback_query"));
                JsonNode root = postJson("getUpdates", req, Duration.ofSeconds(35));
                if (!root.path("ok").asBoolean(false)) {
                    throw new IllegalStateException(root.path("description").asText("getUpdates 失败"));
                }
                Instant now = Instant.now();
                if (connectedAt == null) connectedAt = now;
                updateState(ConnectionState.connected(
                        connectedAt, now, botUsername.isBlank() ? "Telegram 长轮询已连接" : "已连接 @" + botUsername));
                backoffMs = 1500;

                JsonNode results = root.path("result");
                if (results.isArray()) {
                    long maxUpdateId = offset;
                    for (JsonNode update : results) {
                        long updateId = update.path("update_id").asLong(0);
                        if (updateId >= maxUpdateId) maxUpdateId = updateId + 1;
                        dispatchUpdate(update);
                    }
                    if (maxUpdateId > offset) {
                        offset = maxUpdateId;
                        if (listener != null) {
                            listener.onPersistState(channel.id(), Map.of("last_update_id", Long.toString(offset)));
                        }
                    }
                }
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("Telegram poll error on {}: {}", channel.id(), error.getMessage());
                updateState(ConnectionState.error("连接异常，正在重试：" + error.getMessage(), Instant.now()));
                sleepQuietly(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 30_000);
            }
        }
    }

    private void dispatchUpdate(JsonNode update) {
        if (update.has("callback_query")) {
            JsonNode cq = update.path("callback_query");
            String data = cq.path("data").asText("");
            String[] decoded = decodeCallbackData(data);
            JsonNode msg = cq.path("message");
            String chatId = msg.path("chat").path("id").asText("");
            String chatType = msg.path("chat").path("type").asText("private");
            PeerType peerType = "private".equals(chatType) ? PeerType.PRIVATE : PeerType.GROUP;
            JsonNode from = cq.path("from");
            String senderId = from.path("id").asText("");
            String senderName = displayName(from);
            if (listener != null && !chatId.isBlank()) {
                listener.onCallback(new InteractiveCallback(
                        channel.id(),
                        ImPlatform.TELEGRAM,
                        peerType,
                        chatId,
                        senderId,
                        senderName,
                        decoded[0],
                        decoded[1],
                        decoded[2],
                        cq.path("id").asText(""),
                        msg.path("message_id").asText(""),
                        ""));
            }
            return;
        }
        JsonNode msg = update.path("message");
        if (msg.isMissingNode() || msg.isNull()) return;
        String chatId = msg.path("chat").path("id").asText("");
        if (chatId.isBlank()) return;
        String chatType = msg.path("chat").path("type").asText("private");
        boolean isGroup = !"private".equals(chatType);
        JsonNode from = msg.path("from");
        String senderId = from.path("id").asText("");
        String senderName = displayName(from);
        String rawText = msg.path("text").asText(msg.path("caption").asText(""));
        boolean mentioned = !isGroup
                || rawText.startsWith("/")
                || (!botUsername.isBlank() && rawText.toLowerCase().contains("@" + botUsername.toLowerCase()))
                || isReplyToBot(msg);
        String cleaned = isGroup ? stripBotMention(rawText) : rawText.strip();

        var attachments = new ArrayList<InboundAttachment>();
        if (msg.has("photo")
                && msg.path("photo").isArray()
                && !msg.path("photo").isEmpty()) {
            JsonNode largest = msg.path("photo").get(msg.path("photo").size() - 1);
            String fileId = largest.path("file_id").asText("");
            byte[] bytes = downloadTelegramFile(fileId);
            if (bytes != null)
                attachments.add(new InboundAttachment("telegram-photo.jpg", "image/jpeg", bytes, "", true));
        }
        if (msg.has("document")) {
            JsonNode doc = msg.path("document");
            String fileId = doc.path("file_id").asText("");
            String fname = doc.path("file_name").asText("telegram-file.bin");
            String mime = doc.path("mime_type").asText("application/octet-stream");
            byte[] bytes = downloadTelegramFile(fileId);
            if (bytes != null) {
                attachments.add(new InboundAttachment(fname, mime, bytes, "", mime.startsWith("image/")));
            }
        }
        if (cleaned.isEmpty() && attachments.isEmpty()) return;
        String msgId = msg.path("message_id").asText("");
        if (listener != null) {
            listener.onMessage(new InboundMessage(
                    channel.id(),
                    ImPlatform.TELEGRAM,
                    isGroup ? PeerType.GROUP : PeerType.PRIVATE,
                    chatId,
                    senderId,
                    senderName,
                    cleaned,
                    mentioned,
                    msgId,
                    "",
                    attachments,
                    update.path("update_id").asText(msgId)));
        }
    }

    private byte[] downloadTelegramFile(String fileId) {
        if (fileId == null || fileId.isBlank()) return null;
        try {
            JsonNode resp = postJson("getFile", Map.of("file_id", fileId), Duration.ofSeconds(15));
            String filePath = resp.path("result").path("file_path").asText("");
            if (filePath.isBlank()) return null;
            return downloadBytes(http, baseUrl + "/file/bot" + botToken + "/" + filePath, Map.of());
        } catch (Exception ignored) {
            return null;
        }
    }

    private void sendAttachment(String chatId, OutboundAttachment attachment) {
        if (attachment == null || attachment.bytes() == null || attachment.bytes().length == 0) return;
        try {
            String method = attachment.image() ? "sendPhoto" : "sendDocument";
            String field = attachment.image() ? "photo" : "document";
            var multipart = buildMultipart(
                    Map.of("chat_id", chatId),
                    field,
                    attachment.filename(),
                    attachment.mediaType(),
                    attachment.bytes());
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/bot" + botToken + "/" + method))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", multipart.contentType())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.bytes()))
                    .build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception error) {
            log.debug("Telegram attachment upload failed: {}", error.getMessage());
        }
    }

    private JsonNode postJson(String method, Object body, Duration timeout) throws Exception {
        byte[] bytes = writeJson(body).getBytes(StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/bot" + botToken + "/" + method))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return readJson(resp.body());
    }

    private Map<String, Object> buildInlineKeyboard(List<ActionButton> buttons) {
        var rows = new ArrayList<List<Map<String, String>>>();
        var currentRow = new ArrayList<Map<String, String>>();
        for (ActionButton btn : buttons) {
            currentRow.add(Map.of(
                    "text", btn.label(),
                    "callback_data", encodeCallbackData(btn.action(), btn.targetId(), btn.value())));
            if (currentRow.size() >= 2) {
                rows.add(currentRow);
                currentRow = new ArrayList<>();
            }
        }
        if (!currentRow.isEmpty()) rows.add(currentRow);
        return Map.of("inline_keyboard", rows);
    }

    private boolean isReplyToBot(JsonNode msg) {
        String replyUser =
                msg.path("reply_to_message").path("from").path("username").asText("");
        return !botUsername.isBlank() && botUsername.equalsIgnoreCase(replyUser);
    }

    private String stripBotMention(String text) {
        if (text == null) return "";
        String cleaned = botUsername.isBlank()
                ? stripMentionPrefix(text)
                : text.replaceAll("(?i)@" + java.util.regex.Pattern.quote(botUsername), "");
        return cleaned.strip();
    }

    private static String displayName(JsonNode from) {
        String first = from.path("first_name").asText("");
        String last = from.path("last_name").asText("");
        String full = (first + " " + last).strip();
        if (!full.isEmpty()) return full;
        String username = from.path("username").asText("");
        return username.isEmpty() ? from.path("id").asText("Telegram 用户") : "@" + username;
    }

    private static String formatHtml(OutboundMessage message) {
        var sb = new StringBuilder();
        if (!message.title().isBlank()) {
            sb.append("<b>").append(escapeHtml(message.title())).append("</b>\n\n");
        }
        sb.append(escapeHtml(message.effectiveText()));
        return sb.toString().strip();
    }

    private static long parseLong(String value, long fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            return Long.parseLong(value.strip());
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
