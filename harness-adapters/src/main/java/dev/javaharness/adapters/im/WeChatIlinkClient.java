package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.splitChunks;
import static dev.javaharness.adapters.im.ImHttpSupport.trimTrailingSlash;
import static dev.javaharness.adapters.im.ImHttpSupport.writeJson;

import com.fasterxml.jackson.databind.JsonNode;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.InboundAttachment;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.OutboundAttachment;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SendResult;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信官方 ClawBot（iLink 协议）适配器：
 * 1. 支持 Web UI 扫码登录（{@code get_bot_qrcode} / {@code get_qrcode_status}）；
 * 2. 免公网 IP 长轮询接收私信与图片/文件（{@code /ilink/bot/getupdates}），自动维护 {@code get_updates_buf} 游标与 {@code context_token}；
 * 3. 支持 {@code sendtyping} 输入状态提示、超长文本分片与多媒体文件上传（{@code /ilink/bot/getuploadurl}）。
 */
public final class WeChatIlinkClient implements ImChannelClient {
    public static final String DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com";
    private static final String CHANNEL_VERSION = "1.0.3";
    private static final Logger log = LoggerFactory.getLogger(WeChatIlinkClient.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record QrStartResult(String qrcode, String qrcodeImgContent, String baseUrl) {}

    public record QrStatusResult(
            String status, String botToken, String ilinkBotId, String ilinkUserId, String baseUrl) {}

    private final ChannelConfig channel;
    private final String baseUrl;
    private final String botToken;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));
    private final Map<String, String> typingTickets = new ConcurrentHashMap<>();
    private final Map<String, String> latestContextTokens = new ConcurrentHashMap<>();

    private volatile Listener listener;
    private volatile boolean running;
    private volatile String syncCursor;
    private Thread pollThread;

    public WeChatIlinkClient(ChannelConfig channel) {
        this.channel = channel;
        this.baseUrl = trimTrailingSlash(channel.cfg("baseUrl"), DEFAULT_BASE_URL);
        this.botToken = channel.secret("botToken");
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
        this.syncCursor = channel.stateValue("get_updates_buf");
    }

    /** 申请微信 ClawBot 扫码登录二维码。 */
    public static QrStartResult requestQrCode(String rawBaseUrl, String proxyUrl) {
        String base = trimTrailingSlash(rawBaseUrl, DEFAULT_BASE_URL);
        HttpClient client = buildClient(proxyUrl, Duration.ofSeconds(15));
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/ilink/bot/get_bot_qrcode?bot_type=3"))
                    .timeout(Duration.ofSeconds(20))
                    .header("iLink-App-ClientVersion", "1")
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("获取微信二维码失败（HTTP " + resp.statusCode() + "）");
            }
            JsonNode root = readJson(resp.body());
            String qrcode = root.path("qrcode").asText("");
            String imgContent = root.path("qrcode_img_content").asText("");
            if (qrcode.isBlank() || imgContent.isBlank()) {
                throw new IllegalStateException("微信 iLink 未返回有效的二维码内容");
            }
            return new QrStartResult(qrcode, imgContent, base);
        } catch (Exception error) {
            throw new IllegalStateException("获取微信 ClawBot 登录二维码失败：" + error.getMessage(), error);
        }
    }

    /** 查询微信 ClawBot 二维码扫码状态（wait / scaned / confirmed / expired）。 */
    public static QrStatusResult pollQrStatus(String rawBaseUrl, String proxyUrl, String qrcode) {
        String base = trimTrailingSlash(rawBaseUrl, DEFAULT_BASE_URL);
        HttpClient client = buildClient(proxyUrl, Duration.ofSeconds(15));
        try {
            String encoded = URLEncoder.encode(qrcode, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create(base + "/ilink/bot/get_qrcode_status?qrcode=" + encoded))
                    .timeout(Duration.ofSeconds(40))
                    .header("iLink-App-ClientVersion", "1")
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("查询扫码状态失败（HTTP " + resp.statusCode() + "）");
            }
            JsonNode root = readJson(resp.body());
            return new QrStatusResult(
                    root.path("status").asText("wait"),
                    root.path("bot_token").asText(""),
                    root.path("ilink_bot_id").asText(""),
                    root.path("ilink_user_id").asText(""),
                    root.path("baseurl").asText(base));
        } catch (Exception error) {
            throw new IllegalStateException("轮询微信扫码状态失败：" + error.getMessage(), error);
        }
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.WECHAT;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (botToken == null || botToken.isBlank()) {
            updateState(ConnectionState.error("尚未完成微信扫码登录，请先在设置页扫码绑定 ClawBot", null));
            return;
        }
        running = true;
        updateState(ConnectionState.connecting("正在连接微信 ClawBot (iLink)…"));
        pollThread = Thread.ofVirtual().name("im-wechat-" + channel.id()).start(this::pollLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public void sendTyping(PeerType peerType, String peerId, String replyToken) {
        if (botToken == null || botToken.isBlank() || peerId == null || peerId.isBlank()) return;
        String ctx = resolveContextToken(peerId, replyToken);
        if (ctx.isBlank()) return;
        try {
            String ticket = typingTickets.computeIfAbsent(peerId, id -> fetchTypingTicket(id, ctx));
            if (ticket == null || ticket.isBlank()) return;
            Map<String, Object> body = Map.of(
                    "ilink_user_id",
                    peerId,
                    "typing_ticket",
                    ticket,
                    "status",
                    1,
                    "base_info",
                    Map.of("channel_version", CHANNEL_VERSION));
            postIlink("/ilink/bot/sendtyping", body, Duration.ofSeconds(10));
        } catch (Exception ignored) {
            // Typing indicator is best-effort.
        }
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (botToken == null || botToken.isBlank()) {
            return SendResult.fail("微信 ClawBot 未登录，请先扫码绑定");
        }
        String toUser = message.peerId();
        if (toUser.isBlank()) return SendResult.fail("缺少目标微信用户 ID");
        String ctx = resolveContextToken(toUser, message.replyToken());
        if (ctx.isBlank()) {
            return SendResult.fail("缺少微信会话 context_token，请先在微信中给 ClawBot 发一条消息建立会话");
        }
        String combined = formatPlainBody(message);
        List<String> chunks = splitChunks(combined, 2000);
        String lastClientId = "";
        for (String chunk : chunks) {
            if (chunk.isBlank()) continue;
            String clientId = UUID.randomUUID().toString();
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("to_user_id", toUser);
            msg.put("client_id", clientId);
            msg.put("message_type", 2);
            msg.put("message_state", 2);
            msg.put("context_token", ctx);
            msg.put("item_list", List.of(Map.of("type", 1, "text_item", Map.of("text", chunk))));
            Map<String, Object> payload = Map.of("msg", msg, "base_info", Map.of("channel_version", CHANNEL_VERSION));
            try {
                JsonNode resp = postIlink("/ilink/bot/sendmessage", payload, Duration.ofSeconds(20));
                int ret = resp.path("ret").asInt(0);
                if (ret != 0) {
                    return SendResult.fail(
                            "微信发送失败（ret=" + ret + "）：" + resp.path("errmsg").asText(""));
                }
                lastClientId = clientId;
            } catch (Exception error) {
                return SendResult.fail("微信发送异常：" + error.getMessage());
            }
        }
        for (OutboundAttachment attachment : message.attachments()) {
            sendAttachment(toUser, ctx, attachment);
        }
        return SendResult.ok(lastClientId);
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
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("get_updates_buf", syncCursor == null ? "" : syncCursor);
                payload.put("base_info", Map.of("channel_version", CHANNEL_VERSION));
                JsonNode root = postIlink("/ilink/bot/getupdates", payload, Duration.ofSeconds(45));
                int ret = root.path("ret").asInt(0);
                if (ret == -14) {
                    updateState(ConnectionState.error("微信 ClawBot 登录凭证已过期，请重新扫码绑定", Instant.now()));
                    return;
                }
                if (ret != 0) {
                    throw new IllegalStateException("getupdates 返回错误 ret=" + ret + " "
                            + root.path("errmsg").asText(""));
                }
                Instant now = Instant.now();
                if (connectedAt == null) connectedAt = now;
                updateState(ConnectionState.connected(connectedAt, now, "iLink 长轮询运行中"));
                backoffMs = 1500;

                String nextBuf = root.path("get_updates_buf").asText("");
                if (!nextBuf.isEmpty() && !nextBuf.equals(syncCursor)) {
                    syncCursor = nextBuf;
                    if (listener != null) listener.onPersistState(channel.id(), Map.of("get_updates_buf", nextBuf));
                }
                JsonNode msgs = root.path("msgs");
                if (msgs.isArray()) {
                    for (JsonNode item : msgs) {
                        dispatchInbound(item);
                    }
                }
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("WeChat iLink poll error on {}: {}", channel.id(), error.getMessage());
                updateState(ConnectionState.error("轮询断开，正在重试：" + error.getMessage(), Instant.now()));
                sleepQuietly(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 30_000);
            }
        }
    }

    private void dispatchInbound(JsonNode node) {
        // message_type=1 is user inbound message; skip bot echoes (message_type=2).
        int msgType = node.path("message_type").asInt(1);
        if (msgType == 2) return;
        String fromUser = node.path("from_user_id").asText("");
        if (fromUser.isBlank()) return;
        String ctxToken = node.path("context_token").asText("");
        if (!ctxToken.isBlank()) latestContextTokens.put(fromUser, ctxToken);

        StringBuilder text = new StringBuilder();
        var attachments = new ArrayList<InboundAttachment>();
        JsonNode items = node.path("item_list");
        if (items.isArray()) {
            for (JsonNode entry : items) {
                int type = entry.path("type").asInt(0);
                if (type == 1) {
                    String part = entry.path("text_item").path("text").asText("");
                    if (!part.isEmpty()) {
                        if (!text.isEmpty()) text.append('\n');
                        text.append(part);
                    }
                } else if (type == 2) {
                    JsonNode img = entry.path("image_item");
                    String url =
                            img.path("url").asText(img.path("media").path("url").asText(""));
                    byte[] bytes = downloadBytes(http, url, Map.of());
                    if (bytes != null) {
                        attachments.add(new InboundAttachment("wechat-image.jpg", "image/jpeg", bytes, url, true));
                    }
                } else if (type == 4) {
                    JsonNode file = entry.path("file_item");
                    String fname = file.path("file_name").asText("wechat-file.txt");
                    String url = file.path("url")
                            .asText(file.path("media").path("url").asText(""));
                    byte[] bytes = downloadBytes(http, url, Map.of());
                    if (bytes != null) {
                        attachments.add(new InboundAttachment(fname, "application/octet-stream", bytes, url, false));
                    }
                }
            }
        }
        if (text.isEmpty() && attachments.isEmpty()) return;
        String msgId = node.path("msg_id")
                .asText(node.path("client_id").asText(UUID.randomUUID().toString()));
        var inbound = new InboundMessage(
                channel.id(),
                ImPlatform.WECHAT,
                PeerType.PRIVATE,
                fromUser,
                fromUser,
                node.path("from_user_name").asText(fromUser),
                text.toString().strip(),
                true,
                msgId,
                ctxToken,
                attachments,
                msgId);
        if (listener != null) listener.onMessage(inbound);
    }

    private String fetchTypingTicket(String userId, String ctxToken) {
        try {
            Map<String, Object> body = Map.of(
                    "ilink_user_id", userId,
                    "context_token", ctxToken,
                    "base_info", Map.of("channel_version", CHANNEL_VERSION));
            JsonNode resp = postIlink("/ilink/bot/getconfig", body, Duration.ofSeconds(10));
            return resp.path("typing_ticket").asText("");
        } catch (Exception ignored) {
            return "";
        }
    }

    private void sendAttachment(String toUser, String ctxToken, OutboundAttachment attachment) {
        if (attachment == null || attachment.bytes() == null || attachment.bytes().length == 0) return;
        try {
            Map<String, Object> uploadReq = Map.of(
                    "media_type",
                    attachment.image() ? 1 : 3,
                    "to_user_id",
                    toUser,
                    "file_name",
                    attachment.filename(),
                    "file_size",
                    attachment.bytes().length,
                    "base_info",
                    Map.of("channel_version", CHANNEL_VERSION));
            JsonNode uploadResp = postIlink("/ilink/bot/getuploadurl", uploadReq, Duration.ofSeconds(15));
            String uploadUrl = uploadResp
                    .path("upload_url")
                    .asText(uploadResp.path("upload_param").asText(""));
            if (uploadUrl.isBlank()) return;
            HttpRequest put = HttpRequest.newBuilder(URI.create(uploadUrl))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", attachment.mediaType())
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(attachment.bytes()))
                    .build();
            HttpResponse<String> putResp = http.send(put, HttpResponse.BodyHandlers.ofString());
            if (putResp.statusCode() < 200 || putResp.statusCode() >= 300) return;
            String fileKey = uploadResp
                    .path("filekey")
                    .asText(uploadResp.path("media_id").asText(""));
            Map<String, Object> item = attachment.image()
                    ? Map.of("type", 2, "image_item", Map.of("media", Map.of("encrypt_query_param", fileKey)))
                    : Map.of(
                            "type",
                            4,
                            "file_item",
                            Map.of(
                                    "file_name",
                                    attachment.filename(),
                                    "media",
                                    Map.of("encrypt_query_param", fileKey)));
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("to_user_id", toUser);
            msg.put("client_id", UUID.randomUUID().toString());
            msg.put("message_type", 2);
            msg.put("message_state", 2);
            msg.put("context_token", ctxToken);
            msg.put("item_list", List.of(item));
            postIlink(
                    "/ilink/bot/sendmessage",
                    Map.of("msg", msg, "base_info", Map.of("channel_version", CHANNEL_VERSION)),
                    Duration.ofSeconds(20));
        } catch (Exception error) {
            log.debug("WeChat attachment upload skipped: {}", error.getMessage());
        }
    }

    private JsonNode postIlink(String path, Object payload, Duration timeout) throws Exception {
        byte[] bytes = writeJson(payload).getBytes(StandardCharsets.UTF_8);
        String uin = Base64.getEncoder()
                .encodeToString(
                        Long.toString(Integer.toUnsignedLong(RANDOM.nextInt())).getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("AuthorizationType", "ilink_bot_token")
                .header("Authorization", "Bearer " + botToken)
                .header("X-WECHAT-UIN", uin)
                .header("iLink-App-ClientVersion", "1")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        return readJson(resp.body());
    }

    private String resolveContextToken(String peerId, String preferred) {
        if (preferred != null && !preferred.isBlank()) {
            latestContextTokens.put(peerId, preferred);
            return preferred;
        }
        return latestContextTokens.getOrDefault(peerId, "");
    }

    private static String formatPlainBody(OutboundMessage message) {
        var sb = new StringBuilder();
        if (!message.title().isBlank()) sb.append("【").append(message.title()).append("】\n");
        sb.append(message.effectivePlainText());
        if (!message.buttons().isEmpty()) {
            sb.append("\n\n可选指令：");
            for (var btn : message.buttons()) {
                sb.append("\n· ").append(btn.label());
            }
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
