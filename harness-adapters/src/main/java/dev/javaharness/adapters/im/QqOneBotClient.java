package dev.javaharness.adapters.im;

import static dev.javaharness.adapters.im.ImHttpSupport.buildClient;
import static dev.javaharness.adapters.im.ImHttpSupport.downloadBytes;
import static dev.javaharness.adapters.im.ImHttpSupport.readJson;
import static dev.javaharness.adapters.im.ImHttpSupport.splitChunks;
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
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * QQ OneBot v11 适配器（兼容 NapCat / LLOneBot / Lagrange）：
 * 1. 支持正向 WebSocket（主动连接 OneBot 服务端）与反向 WebSocket（内置轻量 RFC 6455 WS 监听端口等待 OneBot 客户端连入）；
 * 2. 完整解析私聊/群聊、数组消息段与 CQ 码（文本、`@` 识别、图片下载、文件）；
 * 3. 支持文本分片与 base64 图片消息段回传。
 */
public final class QqOneBotClient implements ImChannelClient {
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final Logger log = LoggerFactory.getLogger(QqOneBotClient.class);

    private final ChannelConfig channel;
    private final boolean reverseMode;
    private final String wsUrl;
    private final int reversePort;
    private final String accessToken;
    private final HttpClient http;
    private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.disconnected("尚未启动"));
    private final AtomicReference<WebSocket> forwardWs = new AtomicReference<>();
    private final AtomicReference<ReverseConnection> reverseConn = new AtomicReference<>();

    private volatile Listener listener;
    private volatile boolean running;
    private volatile String selfId = "";
    private Thread runnerThread;
    private ServerSocket serverSocket;

    public QqOneBotClient(ChannelConfig channel) {
        this.channel = channel;
        this.reverseMode = "REVERSE".equalsIgnoreCase(channel.cfg("wsMode"));
        this.wsUrl = channel.cfg("wsUrl");
        this.reversePort = parsePort(channel.cfg("reversePort"), 8081);
        this.accessToken = channel.secret("accessToken");
        this.http = buildClient(channel.cfg("proxyUrl"), Duration.ofSeconds(15));
    }

    @Override
    public ImPlatform platform() {
        return ImPlatform.QQ_ONEBOT;
    }

    @Override
    public synchronized void start(Listener listener) {
        this.listener = listener;
        if (!reverseMode && wsUrl.isBlank()) {
            updateState(ConnectionState.error("正向模式请填写 OneBot WebSocket 地址（如 ws://127.0.0.1:3001）", null));
            return;
        }
        running = true;
        runnerThread = Thread.ofVirtual()
                .name("im-onebot-" + channel.id())
                .start(reverseMode ? this::reverseServerLoop : this::forwardConnectLoop);
    }

    @Override
    public ConnectionState state() {
        return state.get();
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (message.peerId().isBlank()) return SendResult.fail("缺少目标 QQ 号或群号");
        long numericTarget;
        try {
            numericTarget = Long.parseLong(message.peerId().strip());
        } catch (NumberFormatException error) {
            return SendResult.fail("OneBot 目标 ID 必须是纯数字 QQ 号或群号");
        }
        String action = message.peerType() == PeerType.GROUP ? "send_group_msg" : "send_private_msg";
        String idField = message.peerType() == PeerType.GROUP ? "group_id" : "user_id";

        String formatted = formatPlainBody(message);
        List<String> chunks = splitChunks(formatted, 2000);
        String lastEcho = "";
        for (int i = 0; i < chunks.size(); i++) {
            var segments = new ArrayList<Map<String, Object>>();
            if (!chunks.get(i).isBlank()) {
                segments.add(Map.of("type", "text", "data", Map.of("text", chunks.get(i))));
            }
            if (i == chunks.size() - 1) {
                for (OutboundAttachment att : message.attachments()) {
                    if (att.image() && att.bytes() != null && att.bytes().length > 0) {
                        String b64 = Base64.getEncoder().encodeToString(att.bytes());
                        segments.add(Map.of("type", "image", "data", Map.of("file", "base64://" + b64)));
                    }
                }
            }
            if (segments.isEmpty()) continue;
            String echo = "ob_" + UUID.randomUUID().toString().substring(0, 12);
            Map<String, Object> frame = Map.of(
                    "action", action,
                    "params", Map.of(idField, numericTarget, "message", segments),
                    "echo", echo);
            SendResult res = sendRawFrame(writeJson(frame), echo);
            if (!res.success()) return res;
            lastEcho = echo;
        }
        return SendResult.ok(lastEcho);
    }

    @Override
    public synchronized void close() {
        running = false;
        WebSocket ws = forwardWs.getAndSet(null);
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (Exception ignored) {
                ws.abort();
            }
        }
        ReverseConnection rc = reverseConn.getAndSet(null);
        if (rc != null) rc.close();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Ignore close failure.
            }
            serverSocket = null;
        }
        if (runnerThread != null) runnerThread.interrupt();
        updateState(ConnectionState.disconnected("已停止"));
    }

    private SendResult sendRawFrame(String jsonText, String echo) {
        WebSocket ws = forwardWs.get();
        if (ws != null) {
            try {
                ws.sendText(jsonText, true).join();
                return SendResult.ok(echo);
            } catch (Exception error) {
                return SendResult.fail("OneBot 正向 WS 发送失败：" + error.getMessage());
            }
        }
        ReverseConnection rc = reverseConn.get();
        if (rc != null) {
            try {
                rc.sendText(jsonText);
                return SendResult.ok(echo);
            } catch (Exception error) {
                return SendResult.fail("OneBot 反向 WS 发送失败：" + error.getMessage());
            }
        }
        return SendResult.fail("OneBot WebSocket 尚未连接");
    }

    private void forwardConnectLoop() {
        long backoffMs = 2000;
        while (running && !Thread.currentThread().isInterrupted()) {
            var closedLatch = new CountDownLatch(1);
            try {
                updateState(ConnectionState.connecting("正在连接 OneBot WS：" + wsUrl));
                var builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15));
                if (!accessToken.isBlank()) builder.header("Authorization", "Bearer " + accessToken);
                var buf = new StringBuilder();
                WebSocket ws = builder.buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                            @Override
                            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                                buf.append(data);
                                if (last) {
                                    String full = buf.toString();
                                    buf.setLength(0);
                                    handleOneBotEvent(full);
                                }
                                webSocket.request(1);
                                return CompletableFuture.completedFuture(null);
                            }

                            @Override
                            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                                forwardWs.compareAndSet(webSocket, null);
                                closedLatch.countDown();
                                return CompletableFuture.completedFuture(null);
                            }

                            @Override
                            public void onError(WebSocket webSocket, Throwable error) {
                                forwardWs.compareAndSet(webSocket, null);
                                updateState(ConnectionState.error("OneBot 连接异常：" + error.getMessage(), Instant.now()));
                                closedLatch.countDown();
                            }
                        })
                        .join();
                forwardWs.set(ws);
                Instant now = Instant.now();
                updateState(ConnectionState.connected(now, now, "OneBot 正向 WS 已连接"));
                backoffMs = 2000;
                closedLatch.await();
            } catch (Exception error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                log.debug("OneBot forward WS error: {}", error.getMessage());
                updateState(ConnectionState.error("连接断开，正在重连：" + error.getMessage(), Instant.now()));
            }
            if (!running) break;
            sleepQuietly(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 30_000);
        }
    }

    private void reverseServerLoop() {
        try (ServerSocket ss = new ServerSocket(reversePort, 8, InetAddress.getByName("0.0.0.0"))) {
            serverSocket = ss;
            updateState(ConnectionState.connecting("等待 OneBot 反向 WS 连入（端口 " + reversePort + "）"));
            while (running && !Thread.currentThread().isInterrupted()) {
                Socket socket = ss.accept();
                Thread.ofVirtual().name("im-onebot-rev-client").start(() -> serveReverseClient(socket));
            }
        } catch (Exception error) {
            if (running) {
                updateState(ConnectionState.error(
                        "反向 WS 监听失败（端口 " + reversePort + "）：" + error.getMessage(), Instant.now()));
            }
        }
    }

    private void serveReverseClient(Socket socket) {
        try (socket) {
            var in = new BufferedInputStream(socket.getInputStream());
            var out = socket.getOutputStream();
            Map<String, String> headers = readHttpHeaders(in);
            String wsKey = headers.getOrDefault("sec-websocket-key", "");
            if (wsKey.isBlank()) return;
            if (!accessToken.isBlank()) {
                String auth = headers.getOrDefault("authorization", "");
                if (!auth.equals("Bearer " + accessToken) && !auth.equals("Token " + accessToken)) {
                    out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
            }
            String accept = Base64.getEncoder()
                    .encodeToString(MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + WS_MAGIC).getBytes(StandardCharsets.US_ASCII)));
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            var conn = new ReverseConnection(socket, out);
            ReverseConnection previous = reverseConn.getAndSet(conn);
            if (previous != null) previous.close();
            Instant now = Instant.now();
            updateState(ConnectionState.connected(now, now, "OneBot 反向 WS 客户端已连入（端口 " + reversePort + "）"));

            while (running && !socket.isClosed()) {
                String frame = readWsTextFrame(in, conn);
                if (frame == null) break;
                handleOneBotEvent(frame);
            }
            reverseConn.compareAndSet(conn, null);
            if (running) {
                updateState(ConnectionState.connecting("反向 WS 客户端断开，等待重连（端口 " + reversePort + "）"));
            }
        } catch (Exception error) {
            if (running) log.debug("OneBot reverse WS client closed: {}", error.getMessage());
        }
    }

    private void handleOneBotEvent(String raw) {
        JsonNode root = readJson(raw);
        if (root.has("self_id")) selfId = root.path("self_id").asText(selfId);
        Instant now = Instant.now();
        ConnectionState prev = state.get();
        updateState(ConnectionState.connected(
                prev.connectedAt() != null ? prev.connectedAt() : now,
                now,
                prev.detail().isBlank() ? "OneBot 已连接" : prev.detail()));

        if (!"message".equals(root.path("post_type").asText(""))) return;
        String msgType = root.path("message_type").asText("");
        boolean isGroup = "group".equals(msgType);
        String senderId = root.path("user_id").asText("");
        String peerId = isGroup ? root.path("group_id").asText("") : senderId;
        if (peerId.isBlank()) return;
        String senderName = root.path("sender").path("card").asText("");
        if (senderName.isBlank())
            senderName = root.path("sender").path("nickname").asText(senderId);

        var text = new StringBuilder();
        var attachments = new ArrayList<InboundAttachment>();
        boolean mentioned = !isGroup;

        JsonNode messageNode = root.path("message");
        if (messageNode.isArray()) {
            for (JsonNode seg : messageNode) {
                String segType = seg.path("type").asText("");
                JsonNode data = seg.path("data");
                if ("text".equals(segType)) {
                    text.append(data.path("text").asText(""));
                } else if ("at".equals(segType)) {
                    String qq = data.path("qq").asText("");
                    if (!selfId.isBlank() && selfId.equals(qq)) mentioned = true;
                } else if ("image".equals(segType)) {
                    String url = data.path("url").asText("");
                    byte[] bytes = downloadBytes(http, url, Map.of());
                    if (bytes != null)
                        attachments.add(new InboundAttachment("qq-image.jpg", "image/jpeg", bytes, url, true));
                }
            }
        } else {
            String rawMsg = root.path("raw_message").asText(messageNode.asText(""));
            if (!selfId.isBlank() && rawMsg.contains("[CQ:at,qq=" + selfId + "]")) mentioned = true;
            text.append(rawMsg.replaceAll("\\[CQ:[^]]+]", ""));
        }
        String cleaned = text.toString().strip();
        if (cleaned.startsWith("/")) mentioned = true;
        if (cleaned.isEmpty() && attachments.isEmpty()) return;

        String msgId = root.path("message_id").asText(UUID.randomUUID().toString());
        if (listener != null) {
            listener.onMessage(new InboundMessage(
                    channel.id(),
                    ImPlatform.QQ_ONEBOT,
                    isGroup ? PeerType.GROUP : PeerType.PRIVATE,
                    peerId,
                    senderId,
                    senderName,
                    cleaned,
                    mentioned,
                    msgId,
                    "",
                    attachments,
                    msgId));
        }
    }

    private static Map<String, String> readHttpHeaders(InputStream in) throws IOException {
        var headers = new LinkedHashMap<String, String>();
        var lineBuf = new ByteArrayOutputStream();
        boolean firstLine = true;
        while (true) {
            lineBuf.reset();
            int prev = -1;
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n' && prev == '\r') break;
                lineBuf.write(b);
                prev = b;
            }
            if (b == -1) break;
            byte[] bytes = lineBuf.toByteArray();
            int len = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
            String line = new String(bytes, 0, len, StandardCharsets.US_ASCII);
            if (line.isEmpty()) break;
            if (firstLine) {
                firstLine = false;
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(
                        line.substring(0, colon).strip().toLowerCase(),
                        line.substring(colon + 1).strip());
            }
        }
        return headers;
    }

    private static String readWsTextFrame(InputStream in, ReverseConnection conn) throws IOException {
        while (true) {
            int b1 = in.read();
            if (b1 == -1) return null;
            int b2 = in.read();
            if (b2 == -1) return null;
            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7F;
            if (len == 126) {
                len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
            }
            if (len > 4 * 1024 * 1024) throw new IOException("WebSocket frame too large");
            byte[] mask = new byte[4];
            if (masked) readFully(in, mask);
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            }
            if (opcode == 0x8) return null; // Close
            if (opcode == 0x9) {
                conn.sendPong(payload);
                continue;
            }
            if (opcode == 0xA) continue; // Pong
            if (opcode == 0x1) return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int off = 0;
        while (off < target.length) {
            int n = in.read(target, off, target.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    private static final class ReverseConnection {
        private final Socket socket;
        private final OutputStream out;

        ReverseConnection(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        synchronized void sendText(String text) throws IOException {
            writeFrame(0x81, text.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void sendPong(byte[] payload) throws IOException {
            writeFrame(0x8A, payload);
        }

        private void writeFrame(int firstByte, byte[] payload) throws IOException {
            out.write(firstByte);
            if (payload.length < 126) {
                out.write(payload.length);
            } else if (payload.length <= 65535) {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            } else {
                out.write(127);
                long len = payload.length;
                for (int i = 7; i >= 0; i--) out.write((int) ((len >>> (8 * i)) & 0xFF));
            }
            out.write(payload);
            out.flush();
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Ignore.
            }
        }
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

    private static int parsePort(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.strip());
            return p >= 1024 && p <= 65535 ? p : fallback;
        } catch (Exception ignored) {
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
