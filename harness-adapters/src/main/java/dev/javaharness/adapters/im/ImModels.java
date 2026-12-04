package dev.javaharness.adapters.im;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 统一 IM 双向通道的数据模型。 */
public final class ImModels {
    private ImModels() {}

    public enum PeerType {
        PRIVATE,
        GROUP;

        public static PeerType parse(String raw) {
            if ("GROUP".equalsIgnoreCase(raw)) return GROUP;
            return PRIVATE;
        }
    }

    public enum ButtonStyle {
        PRIMARY,
        DANGER,
        DEFAULT
    }

    public record InboundAttachment(
            String filename, String mediaType, byte[] bytes, String downloadUrl, boolean image) {}

    public record InboundMessage(
            String channelId,
            ImPlatform platform,
            PeerType peerType,
            String peerId,
            String senderId,
            String senderName,
            String text,
            boolean mentioned,
            String messageId,
            String replyToken,
            List<InboundAttachment> attachments,
            String rawEventId) {
        public InboundMessage {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            text = text == null ? "" : text;
            senderId = senderId == null ? "" : senderId;
            senderName = senderName == null ? "" : senderName;
            messageId = messageId == null ? "" : messageId;
            replyToken = replyToken == null ? "" : replyToken;
            rawEventId = rawEventId == null ? "" : rawEventId;
        }
    }

    public record InteractiveCallback(
            String channelId,
            ImPlatform platform,
            PeerType peerType,
            String peerId,
            String senderId,
            String senderName,
            String action,
            String targetId,
            String value,
            String callbackId,
            String messageId,
            String replyToken) {
        public InteractiveCallback {
            senderId = senderId == null ? "" : senderId;
            senderName = senderName == null ? "" : senderName;
            action = action == null ? "" : action;
            targetId = targetId == null ? "" : targetId;
            value = value == null ? "" : value;
            callbackId = callbackId == null ? "" : callbackId;
            messageId = messageId == null ? "" : messageId;
            replyToken = replyToken == null ? "" : replyToken;
        }
    }

    public record ActionButton(String label, String action, String targetId, String value, ButtonStyle style) {
        public ActionButton {
            label = label == null ? "" : label;
            action = action == null ? "" : action;
            targetId = targetId == null ? "" : targetId;
            value = value == null ? "" : value;
            style = style == null ? ButtonStyle.DEFAULT : style;
        }
    }

    public record OutboundAttachment(String filename, String mediaType, byte[] bytes, boolean image) {}

    public record OutboundMessage(
            PeerType peerType,
            String peerId,
            String title,
            String markdownText,
            String plainText,
            String replyToMessageId,
            String replyToken,
            List<ActionButton> buttons,
            List<OutboundAttachment> attachments,
            String streamingId,
            boolean streamingFinish) {
        public OutboundMessage {
            peerType = peerType == null ? PeerType.PRIVATE : peerType;
            peerId = peerId == null ? "" : peerId;
            title = title == null ? "" : title;
            markdownText = markdownText == null ? "" : markdownText;
            plainText = plainText == null ? "" : plainText;
            replyToMessageId = replyToMessageId == null ? "" : replyToMessageId;
            replyToken = replyToken == null ? "" : replyToken;
            buttons = buttons == null ? List.of() : List.copyOf(buttons);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            streamingId = streamingId == null ? "" : streamingId;
        }

        public String effectiveText() {
            if (!markdownText.isBlank()) return markdownText;
            return plainText;
        }

        public String effectivePlainText() {
            if (!plainText.isBlank()) return plainText;
            return markdownText;
        }
    }

    public record SendResult(boolean success, String externalMessageId, String detail) {
        public static SendResult ok(String externalMessageId) {
            return new SendResult(true, externalMessageId == null ? "" : externalMessageId, "");
        }

        public static SendResult fail(String detail) {
            return new SendResult(false, "", detail == null ? "发送失败" : detail);
        }
    }

    public record ConnectionState(String status, String detail, Instant connectedAt, Instant lastEventAt) {
        public static ConnectionState disconnected(String detail) {
            return new ConnectionState("DISCONNECTED", detail == null ? "" : detail, null, null);
        }

        public static ConnectionState connecting(String detail) {
            return new ConnectionState("CONNECTING", detail == null ? "" : detail, null, null);
        }

        public static ConnectionState connected(Instant connectedAt, Instant lastEventAt, String detail) {
            return new ConnectionState("CONNECTED", detail == null ? "" : detail, connectedAt, lastEventAt);
        }

        public static ConnectionState error(String detail, Instant lastEventAt) {
            return new ConnectionState("ERROR", detail == null ? "" : detail, null, lastEventAt);
        }
    }

    /** 持久化渠道配置记录（secrets 已解密供运行时构造客户端，对外视图需过滤脱敏）。 */
    public record ChannelConfig(
            String id,
            String name,
            ImPlatform platform,
            boolean enabled,
            String targetMode,
            String targetBotId,
            String targetWorkspaceId,
            String modelProfileId,
            String approvalMode,
            boolean groupRequireMention,
            boolean allowRemoteApproval,
            Map<String, String> config,
            Map<String, String> secrets,
            List<String> subscribedEvents,
            Map<String, String> state,
            long revision,
            Instant createdAt,
            Instant updatedAt) {
        public String cfg(String key) {
            return config == null ? "" : config.getOrDefault(key, "");
        }

        public String secret(String key) {
            return secrets == null ? "" : secrets.getOrDefault(key, "");
        }

        public String stateValue(String key) {
            return state == null ? "" : state.getOrDefault(key, "");
        }

        public boolean subscribes(ImEventKind kind) {
            return subscribedEvents != null && subscribedEvents.contains(kind.name());
        }
    }

    public record Peer(
            String id,
            String channelId,
            PeerType peerType,
            String peerId,
            String senderId,
            String displayName,
            boolean pushEnabled,
            String contextToken,
            String activeBotId,
            Instant createdAt,
            Instant lastSeenAt) {}

    public record SessionBinding(
            String channelId, PeerType peerType, String peerId, String sessionId, String botId, Instant updatedAt) {}

    public record PairingRequest(
            String id,
            String channelId,
            String code,
            PeerType peerType,
            String peerId,
            String senderId,
            String senderName,
            String contextToken,
            Instant createdAt,
            Instant expiresAt) {}

    public record InteractionRef(
            String shortCode,
            String kind,
            String targetId,
            String channelId,
            String summary,
            Instant createdAt,
            boolean resolved) {}

    public record DeliveryLog(
            String id,
            String channelId,
            String direction,
            String eventKind,
            String peerId,
            String status,
            String summary,
            String detail,
            Instant createdAt) {}
}
