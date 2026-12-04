package dev.javaharness.adapters.im;

import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.InteractiveCallback;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.SendResult;
import java.util.Map;

/** 统一 IM 双向通道客户端契约（每个启用渠道实例对应一个连接器）。 */
public interface ImChannelClient extends AutoCloseable {
    interface Listener {
        void onMessage(InboundMessage message);

        void onCallback(InteractiveCallback callback);

        void onStateChanged(String channelId, ConnectionState state);

        void onPersistState(String channelId, Map<String, String> statePatch);
    }

    ImPlatform platform();

    void start(Listener listener);

    ConnectionState state();

    SendResult send(OutboundMessage message);

    default SendResult updateMessage(String externalMessageId, OutboundMessage message) {
        return SendResult.fail("当前平台不支持原消息更新");
    }

    default boolean supportsStreamingUpdate() {
        return false;
    }

    default void sendTyping(ImModels.PeerType peerType, String peerId, String replyToken) {}

    default void ackCallback(InteractiveCallback callback, String toastText) {}

    @Override
    void close();
}
