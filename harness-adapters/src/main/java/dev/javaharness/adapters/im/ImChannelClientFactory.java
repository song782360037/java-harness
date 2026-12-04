package dev.javaharness.adapters.im;

import dev.javaharness.adapters.im.ImModels.ChannelConfig;

/** 根据渠道平台类型构造对应的双向 IM 客户端适配器。 */
public final class ImChannelClientFactory {
    public ImChannelClient create(ChannelConfig channel) {
        return switch (channel.platform()) {
            case WECHAT -> new WeChatIlinkClient(channel);
            case WECOM -> new WeComWsClient(channel);
            case FEISHU -> new FeishuWsClient(channel);
            case TELEGRAM -> new TelegramBotClient(channel);
            case QQ_ONEBOT -> new QqOneBotClient(channel);
            case QQ_OFFICIAL -> new QqOfficialWsClient(channel);
        };
    }
}
