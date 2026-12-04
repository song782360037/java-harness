package dev.javaharness.adapters.im;

import dev.javaharness.spi.HarnessException;
import java.util.Locale;

/** 支持的双向 IM 平台类型（全部支持免公网 IP 长连接或长轮询接入）。 */
public enum ImPlatform {
    WECHAT("微信 ClawBot (iLink)"),
    WECOM("企业微信长连接"),
    FEISHU("飞书长连接"),
    TELEGRAM("Telegram"),
    QQ_ONEBOT("QQ (OneBot v11)"),
    QQ_OFFICIAL("QQ 官方开放平台");

    private final String label;

    ImPlatform(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static ImPlatform parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new HarnessException("INVALID", "请选择 IM 平台类型");
        }
        try {
            return ImPlatform.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new HarnessException("INVALID", "不支持的 IM 平台：" + raw);
        }
    }
}
