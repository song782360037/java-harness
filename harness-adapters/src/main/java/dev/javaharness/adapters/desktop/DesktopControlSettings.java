package dev.javaharness.adapters.desktop;

import dev.javaharness.spi.HarnessException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 本机桌面控制持久化配置（单例，乐观锁 revision）。
 * 默认关闭；无人值守自动化和局域网伴侣写操作默认关闭。
 */
public record DesktopControlSettings(
        long revision,
        boolean enabled,
        String driverMode,
        String customDriverPath,
        String defaultDeliveryMode,
        String approvalPolicy,
        boolean allowUnattendedWrite,
        boolean allowLanCompanionWrite,
        int maxImageEdge,
        int keepRecentScreenshots,
        List<String> sensitiveAppBlocklist,
        List<String> allowedApps) {
    public static final String DRIVER_AUTO_MANAGED = "AUTO_MANAGED";
    public static final String DRIVER_CUSTOM_PATH = "CUSTOM_PATH";
    public static final String DELIVERY_BACKGROUND = "BACKGROUND";
    public static final String DELIVERY_FOREGROUND = "FOREGROUND";
    public static final String APPROVAL_AUTONOMOUS = "AUTONOMOUS";
    public static final String APPROVAL_PER_APP = "PER_APP";
    public static final String APPROVAL_MANUAL = "MANUAL";

    public static final int MIN_IMAGE_EDGE = 320;
    public static final int MAX_IMAGE_EDGE = 4096;
    public static final int DEFAULT_IMAGE_EDGE = 1280;
    public static final int MIN_KEEP_SCREENSHOTS = 1;
    public static final int MAX_KEEP_SCREENSHOTS = 10;
    public static final int DEFAULT_KEEP_SCREENSHOTS = 2;
    public static final int MAX_LIST_ITEMS = 128;
    public static final int MAX_ITEM_LENGTH = 160;

    public static final List<String> DEFAULT_SENSITIVE_BLOCKLIST =
            List.of("1Password", "Bitwarden", "KeePassXC", "KeePass", "Keychain Access", "钥匙串访问", "Credential Manager");

    private static final Set<String> VALID_DRIVER_MODES = Set.of(DRIVER_AUTO_MANAGED, DRIVER_CUSTOM_PATH);
    private static final Set<String> VALID_DELIVERY_MODES = Set.of(DELIVERY_BACKGROUND, DELIVERY_FOREGROUND);
    private static final Set<String> VALID_APPROVAL_POLICIES =
            Set.of(APPROVAL_AUTONOMOUS, APPROVAL_PER_APP, APPROVAL_MANUAL);

    public static DesktopControlSettings defaults() {
        return new DesktopControlSettings(
                1L,
                false,
                DRIVER_AUTO_MANAGED,
                "",
                DELIVERY_BACKGROUND,
                APPROVAL_AUTONOMOUS,
                false,
                false,
                DEFAULT_IMAGE_EDGE,
                DEFAULT_KEEP_SCREENSHOTS,
                DEFAULT_SENSITIVE_BLOCKLIST,
                List.of());
    }

    /** 校验并规范化来自 API 的桌面控制配置。 */
    public DesktopControlSettings normalized() {
        String mode = driverMode == null || driverMode.isBlank()
                ? DRIVER_AUTO_MANAGED
                : driverMode.strip().toUpperCase(Locale.ROOT);
        if (!VALID_DRIVER_MODES.contains(mode)) {
            throw new HarnessException("INVALID", "不支持的驱动模式，仅支持 AUTO_MANAGED 或 CUSTOM_PATH");
        }
        String customPath = customDriverPath == null ? "" : customDriverPath.strip();
        if (customPath.length() > 1024 || customPath.indexOf('\0') >= 0) {
            throw new HarnessException("INVALID", "自定义驱动路径长度不能超过 1024 且不能包含空字符");
        }
        String delivery = defaultDeliveryMode == null || defaultDeliveryMode.isBlank()
                ? DELIVERY_BACKGROUND
                : defaultDeliveryMode.strip().toUpperCase(Locale.ROOT);
        if (!VALID_DELIVERY_MODES.contains(delivery)) {
            throw new HarnessException("INVALID", "不支持的默认投递模式，仅支持 BACKGROUND 或 FOREGROUND");
        }
        String policy = approvalPolicy == null || approvalPolicy.isBlank()
                ? APPROVAL_AUTONOMOUS
                : approvalPolicy.strip().toUpperCase(Locale.ROOT);
        if (!VALID_APPROVAL_POLICIES.contains(policy)) {
            throw new HarnessException("INVALID", "不支持的审批策略，仅支持 AUTONOMOUS、PER_APP 或 MANUAL");
        }
        int edge = maxImageEdge == 0 ? DEFAULT_IMAGE_EDGE : maxImageEdge;
        if (edge < MIN_IMAGE_EDGE || edge > MAX_IMAGE_EDGE) {
            throw new HarnessException("INVALID", "截图最大边长需在 " + MIN_IMAGE_EDGE + "–" + MAX_IMAGE_EDGE + " 像素之间");
        }
        int keep = keepRecentScreenshots == 0 ? DEFAULT_KEEP_SCREENSHOTS : keepRecentScreenshots;
        if (keep < MIN_KEEP_SCREENSHOTS || keep > MAX_KEEP_SCREENSHOTS) {
            throw new HarnessException(
                    "INVALID", "上下文保留截图数需在 " + MIN_KEEP_SCREENSHOTS + "–" + MAX_KEEP_SCREENSHOTS + " 之间");
        }
        List<String> blocklist = normalizeAppList(sensitiveAppBlocklist, "敏感应用黑名单");
        List<String> allowed = normalizeAppList(allowedApps, "允许自动操作应用列表");
        return new DesktopControlSettings(
                revision,
                enabled,
                mode,
                customPath,
                delivery,
                policy,
                allowUnattendedWrite,
                allowLanCompanionWrite,
                edge,
                keep,
                blocklist,
                allowed);
    }

    /** 判断目标应用或窗口标题是否命中敏感应用黑名单（不区分大小写子串匹配）。 */
    public boolean isBlockedSensitiveApp(String appName, String processName, String windowTitle) {
        if (sensitiveAppBlocklist == null || sensitiveAppBlocklist.isEmpty()) return false;
        String app = lower(appName);
        String proc = lower(processName);
        String title = lower(windowTitle);
        for (String entry : sensitiveAppBlocklist) {
            String needle = lower(entry);
            if (needle.isEmpty()) continue;
            if ((!app.isEmpty() && app.contains(needle))
                    || (!proc.isEmpty() && proc.contains(needle))
                    || (!title.isEmpty() && title.contains(needle))) {
                return true;
            }
        }
        return false;
    }

    /** 判断目标应用是否在用户预配置的允许列表中（不区分大小写精确或去扩展名匹配）。 */
    public boolean isAllowedApp(String appName) {
        if (allowedApps == null || allowedApps.isEmpty() || appName == null || appName.isBlank()) {
            return false;
        }
        String normalizedTarget = normalizeAppKey(appName);
        if (normalizedTarget.isEmpty()) return false;
        for (String entry : allowedApps) {
            String normalizedAllowed = normalizeAppKey(entry);
            if (!normalizedAllowed.isEmpty() && normalizedAllowed.equals(normalizedTarget)) {
                return true;
            }
        }
        return false;
    }

    public static String normalizeAppKey(String raw) {
        if (raw == null) return "";
        String value = raw.strip().toLowerCase(Locale.ROOT);
        if (value.endsWith(".exe")) value = value.substring(0, value.length() - 4);
        else if (value.endsWith(".app")) value = value.substring(0, value.length() - 4);
        return value.strip();
    }

    private static List<String> normalizeAppList(List<String> raw, String label) {
        if (raw == null) return List.of();
        var unique = new LinkedHashSet<String>();
        for (String item : raw) {
            if (item == null) continue;
            String trimmed = item.strip();
            if (trimmed.isEmpty()) continue;
            if (trimmed.length() > MAX_ITEM_LENGTH || trimmed.chars().anyMatch(Character::isISOControl)) {
                throw new HarnessException("INVALID", label + "每项需为 1–" + MAX_ITEM_LENGTH + " 个字符且不含控制字符");
            }
            unique.add(trimmed);
        }
        if (unique.size() > MAX_LIST_ITEMS) {
            throw new HarnessException("INVALID", label + "最多 " + MAX_LIST_ITEMS + " 项");
        }
        return List.copyOf(new ArrayList<>(unique));
    }

    private static String lower(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
