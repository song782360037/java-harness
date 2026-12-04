package dev.javaharness.adapters.im;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.javaharness.adapters.im.FeishuPbbp2Codec.Frame;
import dev.javaharness.adapters.im.FeishuPbbp2Codec.Header;
import dev.javaharness.adapters.im.ImModels.ActionButton;
import dev.javaharness.adapters.im.ImModels.ButtonStyle;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.InteractiveCallback;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SendResult;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ImAdaptersProtocolTest {

    @Test
    void feishuPbbp2CodecRoundTripsControlAndDataFrames() {
        byte[] payload = "{\"event\":\"im.message.receive_v1\"}".getBytes(StandardCharsets.UTF_8);
        Frame original = new Frame(
                42L,
                99887766L,
                7,
                FeishuPbbp2Codec.METHOD_DATA,
                List.of(new Header("type", "event"), new Header("message_id", "om_123")),
                "",
                "json",
                payload);
        byte[] encoded = FeishuPbbp2Codec.encode(original);
        Frame decoded = FeishuPbbp2Codec.decode(encoded);

        assertEquals(42L, decoded.seqId());
        assertEquals(99887766L, decoded.logId());
        assertEquals(7, decoded.service());
        assertEquals(FeishuPbbp2Codec.METHOD_DATA, decoded.method());
        assertEquals("event", decoded.header("type"));
        assertEquals("om_123", decoded.header("message_id"));
        assertEquals("json", decoded.payloadType());
        assertArrayEquals(payload, decoded.payload());
    }

    @Test
    void weChatIlinkQrLoginPollingAndReplyWorkAgainstMockServer() throws Exception {
        var sentPayloads = new CopyOnWriteArrayList<String>();
        var updateCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ilink/bot/get_bot_qrcode", ex -> {
            byte[] body = """
                    {"qrcode":"qr_abc","qrcode_img_content":"https://weixin.qq.com/x/clawbot"}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/ilink/bot/get_qrcode_status", ex -> {
            byte[] body = """
                    {"status":"confirmed","bot_token":"ilink_tok_1","ilink_bot_id":"bot_1","ilink_user_id":"user_1@im.wechat","baseurl":"http://127.0.0.1:%d"}
                    """.formatted(server.getAddress().getPort()).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/ilink/bot/getupdates", ex -> {
            int n = updateCalls.incrementAndGet();
            String resp = n == 1 ? """
                      {"ret":0,"get_updates_buf":"cursor_2","msgs":[{"msg_id":"wx1","message_type":1,"from_user_id":"user_1@im.wechat","context_token":"ctx_secret_1","item_list":[{"type":1,"text_item":{"text":"你好微信"}}]}]}
                      """ : "{\"ret\":0,\"get_updates_buf\":\"cursor_2\",\"msgs\":[]}";
            if (n > 1) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/ilink/bot/sendmessage", ex -> {
            sentPayloads.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"ret\":0}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            var qr = WeChatIlinkClient.requestQrCode(baseUrl, "");
            assertEquals("qr_abc", qr.qrcode());
            var status = WeChatIlinkClient.pollQrStatus(baseUrl, "", qr.qrcode());
            assertEquals("confirmed", status.status());
            assertEquals("ilink_tok_1", status.botToken());

            var received = new CountDownLatch(1);
            var captured = new AtomicReference<InboundMessage>();
            var persistedCursor = new AtomicReference<String>();
            ChannelConfig cfg = sampleChannel(
                    "ch-wx", ImPlatform.WECHAT, Map.of("baseUrl", baseUrl), Map.of("botToken", status.botToken()));
            try (var client = new WeChatIlinkClient(cfg)) {
                client.start(new ImChannelClient.Listener() {
                    @Override
                    public void onMessage(InboundMessage message) {
                        captured.set(message);
                        received.countDown();
                    }

                    @Override
                    public void onCallback(InteractiveCallback callback) {}

                    @Override
                    public void onStateChanged(String channelId, ConnectionState state) {}

                    @Override
                    public void onPersistState(String channelId, Map<String, String> statePatch) {
                        persistedCursor.set(statePatch.get("get_updates_buf"));
                    }
                });
                assertTrue(received.await(5, TimeUnit.SECONDS));
                assertEquals("你好微信", captured.get().text());
                assertEquals("ctx_secret_1", captured.get().replyToken());
                assertEquals("cursor_2", persistedCursor.get());

                SendResult sendResult = client.send(new OutboundMessage(
                        PeerType.PRIVATE,
                        "user_1@im.wechat",
                        "回复",
                        "收到！",
                        "收到！",
                        "",
                        "ctx_secret_1",
                        List.of(),
                        List.of(),
                        "",
                        true));
                assertTrue(sendResult.success());
                assertEquals(1, sentPayloads.size());
                assertTrue(sentPayloads.getFirst().contains("ctx_secret_1"));
                assertTrue(sentPayloads.getFirst().contains("收到！"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void telegramLongPollingButtonsAndStreamingUpdateWorkAgainstMockServer() throws Exception {
        var sentMessages = new CopyOnWriteArrayList<String>();
        var editedMessages = new CopyOnWriteArrayList<String>();
        var polls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/botTOK/getMe", ex -> {
            byte[] body =
                    "{\"ok\":true,\"result\":{\"username\":\"harness_test_bot\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/botTOK/getUpdates", ex -> {
            int n = polls.incrementAndGet();
            String resp = n == 1 ? """
                      {"ok":true,"result":[
                        {"update_id":10,"message":{"message_id":101,"chat":{"id":555,"type":"private"},"from":{"id":555,"first_name":"Alice"},"text":"hello tg"}},
                        {"update_id":11,"callback_query":{"id":"cb1","from":{"id":555,"first_name":"Alice"},"data":"approve_cmd|A1","message":{"message_id":102,"chat":{"id":555,"type":"private"}}}}
                      ]}
                      """ : "{\"ok\":true,\"result\":[]}";
            if (n > 1) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/botTOK/sendMessage", ex -> {
            sentMessages.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"ok\":true,\"result\":{\"message_id\":201}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/botTOK/editMessageText", ex -> {
            editedMessages.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"ok\":true,\"result\":{\"message_id\":201}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            var msgLatch = new CountDownLatch(1);
            var cbLatch = new CountDownLatch(1);
            var gotMsg = new AtomicReference<InboundMessage>();
            var gotCb = new AtomicReference<InteractiveCallback>();
            ChannelConfig cfg = sampleChannel(
                    "ch-tg", ImPlatform.TELEGRAM, Map.of("apiBaseUrl", baseUrl), Map.of("botToken", "TOK"));
            try (var client = new TelegramBotClient(cfg)) {
                client.start(new ImChannelClient.Listener() {
                    @Override
                    public void onMessage(InboundMessage message) {
                        gotMsg.set(message);
                        msgLatch.countDown();
                    }

                    @Override
                    public void onCallback(InteractiveCallback callback) {
                        gotCb.set(callback);
                        cbLatch.countDown();
                    }

                    @Override
                    public void onStateChanged(String channelId, ConnectionState state) {}

                    @Override
                    public void onPersistState(String channelId, Map<String, String> statePatch) {}
                });
                assertTrue(msgLatch.await(5, TimeUnit.SECONDS));
                assertTrue(cbLatch.await(5, TimeUnit.SECONDS));
                assertEquals("hello tg", gotMsg.get().text());
                assertEquals("approve_cmd", gotCb.get().action());
                assertEquals("A1", gotCb.get().targetId());

                var res = client.send(new OutboundMessage(
                        PeerType.PRIVATE,
                        "555",
                        "审批",
                        "确认执行？",
                        "确认执行？",
                        "101",
                        "",
                        List.of(new ActionButton("批准", "approve_cmd", "A1", "", ButtonStyle.PRIMARY)),
                        List.of(),
                        "",
                        true));
                assertTrue(res.success());
                assertEquals("201", res.externalMessageId());
                assertTrue(sentMessages.getFirst().contains("inline_keyboard"));

                var editRes = client.updateMessage(
                        "201",
                        new OutboundMessage(
                                PeerType.PRIVATE,
                                "555",
                                "",
                                "流式更新内容",
                                "流式更新内容",
                                "",
                                "",
                                List.of(),
                                List.of(),
                                "",
                                true));
                assertTrue(editRes.success());
                assertEquals(1, editedMessages.size());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void qqOneBotReverseWebSocketReceivesAndSendsFrames() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        var inboundLatch = new CountDownLatch(1);
        var outboundLatch = new CountDownLatch(1);
        var inboundRef = new AtomicReference<InboundMessage>();
        var outboundText = new AtomicReference<String>();
        ChannelConfig cfg = sampleChannel(
                "ch-qq",
                ImPlatform.QQ_ONEBOT,
                Map.of("wsMode", "REVERSE", "reversePort", Integer.toString(port)),
                Map.of("accessToken", "qq_tok"));
        try (var client = new QqOneBotClient(cfg)) {
            client.start(new ImChannelClient.Listener() {
                @Override
                public void onMessage(InboundMessage message) {
                    inboundRef.set(message);
                    inboundLatch.countDown();
                }

                @Override
                public void onCallback(InteractiveCallback callback) {}

                @Override
                public void onStateChanged(String channelId, ConnectionState state) {}

                @Override
                public void onPersistState(String channelId, Map<String, String> statePatch) {}
            });
            Thread.sleep(250);
            HttpClient http = HttpClient.newHttpClient();
            WebSocket ws = http.newWebSocketBuilder()
                    .header("Authorization", "Bearer qq_tok")
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/"), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            outboundText.set(data.toString());
                            outboundLatch.countDown();
                            webSocket.request(1);
                            return CompletableFuture.completedFuture(null);
                        }
                    })
                    .join();
            try {
                String event = """
                        {"post_type":"message","message_type":"private","self_id":10001,"user_id":20002,"message_id":9,"sender":{"nickname":"Bob"},"message":[{"type":"text","data":{"text":"你好 QQ"}}]}
                        """;
                ws.sendText(event, true).join();
                assertTrue(inboundLatch.await(5, TimeUnit.SECONDS));
                assertEquals("你好 QQ", inboundRef.get().text());
                assertEquals("20002", inboundRef.get().peerId());

                SendResult sent = client.send(new OutboundMessage(
                        PeerType.PRIVATE, "20002", "", "QQ 收到", "QQ 收到", "", "", List.of(), List.of(), "", true));
                assertTrue(sent.success());
                assertTrue(outboundLatch.await(5, TimeUnit.SECONDS));
                assertTrue(outboundText.get().contains("send_private_msg"));
                assertTrue(outboundText.get().contains("QQ 收到"));
            } finally {
                ws.abort();
            }
        }
    }

    @Test
    void imNotificationToolsDelegatesProactiveNotification() throws Exception {
        var called = new AtomicReference<String>();
        var tools = new ImNotificationTools(WorkspaceTools.disabled(), (channel, title, message, attachmentPath) -> {
            called.set(channel + "|" + title + "|" + message);
            return "已发送";
        });
        assertTrue(tools.definitions().stream().anyMatch(d -> ImNotificationTools.TOOL_NAME.equals(d.name())));
        var result = tools.execute(
                new ToolCall(
                        "c1",
                        ImNotificationTools.TOOL_NAME,
                        "{\"channel\":\"飞书\",\"title\":\"日报\",\"message\":\"任务完成\"}"),
                () -> {});
        assertTrue(result.success());
        assertEquals("已发送", result.output());
        assertEquals("飞书|日报|任务完成", called.get());
    }

    private static ChannelConfig sampleChannel(
            String id, ImPlatform platform, Map<String, String> config, Map<String, String> secrets) {
        return new ChannelConfig(
                id,
                "测试渠道",
                platform,
                true,
                "BOT",
                "",
                "",
                "default",
                "SMART",
                true,
                true,
                config,
                secrets,
                ImEventKind.defaultSubscribed(),
                Map.of(),
                1,
                Instant.now(),
                Instant.now());
    }
}
