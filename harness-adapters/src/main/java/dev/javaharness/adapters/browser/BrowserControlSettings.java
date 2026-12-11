package dev.javaharness.adapters.browser;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 内置浏览器全局配置（单例持久化，乐观锁 revision）。
 * 默认启用内置浏览器，常规浏览与交互宽松放行，仅对敏感域名、文件上传与页面脚本执行触发审批。
 */
public record BrowserControlSettings(
        long revision,
        boolean enabled,
        boolean requireApprovalForSensitiveDomains,
        boolean requireApprovalForUpload,
        boolean requireApprovalForEval,
        int maxImageEdge,
        int keepRecentScreenshots,
        List<String> sensitiveDomains) {

    public static final int DEFAULT_MAX_IMAGE_EDGE = 1280;
    public static final int MIN_IMAGE_EDGE = 320;
    public static final int MAX_IMAGE_EDGE = 4096;
    public static final int DEFAULT_KEEP_RECENT_SCREENSHOTS = 3;
    public static final int MIN_RECENT_SCREENSHOTS = 1;
    public static final int MAX_RECENT_SCREENSHOTS = 10;

    public static final List<String> DEFAULT_SENSITIVE_DOMAINS = List.of(
            "alipay.com",
            "pay.weixin.qq.com",
            "paypal.com",
            "stripe.com",
            "icbc.com.cn",
            "cmbchina.com",
            "ccb.com",
            "abchina.com",
            "boc.cn",
            "chase.com",
            "bankofamerica.com",
            "1password.com",
            "bitwarden.com");

    public static BrowserControlSettings defaults() {
        return new BrowserControlSettings(
                1L,
                true,
                true,
                true,
                true,
                DEFAULT_MAX_IMAGE_EDGE,
                DEFAULT_KEEP_RECENT_SCREENSHOTS,
                DEFAULT_SENSITIVE_DOMAINS);
    }

    public BrowserControlSettings normalized() {
        int clampedEdge = Math.max(
                MIN_IMAGE_EDGE, Math.min(MAX_IMAGE_EDGE, maxImageEdge <= 0 ? DEFAULT_MAX_IMAGE_EDGE : maxImageEdge));
        int clampedKeep = Math.max(
                MIN_RECENT_SCREENSHOTS,
                Math.min(
                        MAX_RECENT_SCREENSHOTS,
                        keepRecentScreenshots <= 0 ? DEFAULT_KEEP_RECENT_SCREENSHOTS : keepRecentScreenshots));
        return new BrowserControlSettings(
                Math.max(1L, revision),
                enabled,
                requireApprovalForSensitiveDomains,
                requireApprovalForUpload,
                requireApprovalForEval,
                clampedEdge,
                clampedKeep,
                cleanDomains(sensitiveDomains));
    }

    public static List<String> cleanDomains(List<String> raw) {
        if (raw == null) return List.of();
        var set = new LinkedHashSet<String>();
        for (String item : raw) {
            if (item == null) continue;
            String cleaned = item.strip().toLowerCase();
            if (cleaned.startsWith("http://")) cleaned = cleaned.substring(7);
            if (cleaned.startsWith("https://")) cleaned = cleaned.substring(8);
            int slash = cleaned.indexOf('/');
            if (slash >= 0) cleaned = cleaned.substring(0, slash);
            if (cleaned.startsWith("*.")) cleaned = cleaned.substring(2);
            if (!cleaned.isEmpty() && cleaned.length() <= 253) {
                set.add(cleaned);
            }
        }
        return new ArrayList<>(set);
    }
}
