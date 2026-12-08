package dev.javaharness.adapters.desktop;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 桌面操作风险分类与安全护栏：
 * 1. 仅将真正的破坏性/安全红线标记为高风险：强制终止进程（kill）、高危系统快捷键（Ctrl+Alt+Del /
 *    Shift+Delete / Ctrl+Alt+Backspace / Meta+L）、密码/凭据/OTP 字段，以及系统设置与安全管理工具；
 * 2. 常规应用操作（含前台交付、关闭窗口、普通终端/IDE/浏览器/IM）归为标准写操作；
 * 3. 配合 {@link DesktopControlSettings#isBlockedSensitiveApp} 执行敏感应用黑名单硬拦截。
 */
public final class DesktopRiskClassifier {
    public enum Category {
        READ_ONLY,
        WRITE,
        HIGH_RISK
    }

    public record Classification(Category category, boolean highRisk, String reason) {
        public static Classification readOnly() {
            return new Classification(Category.READ_ONLY, false, "");
        }

        public static Classification standardWrite() {
            return new Classification(Category.WRITE, false, "");
        }

        public static Classification highRisk(String reason) {
            return new Classification(Category.HIGH_RISK, true, reason == null ? "高危桌面操作" : reason);
        }
    }

    private static final List<String> SYSTEM_SETTINGS_KEYWORDS = List.of(
            "system settings",
            "system preferences",
            "系统设置",
            "系统偏好设置",
            "control panel",
            "控制面板",
            "registry editor",
            "regedit",
            "task manager",
            "任务管理器",
            "activity monitor",
            "活动监视器",
            "windows security",
            "安全中心",
            "user account control",
            "用户账户控制",
            "device manager",
            "设备管理器",
            "disk utility",
            "磁盘工具",
            "gpedit",
            "mmc.exe",
            "ms-settings");

    private static final List<String> PASSWORD_FIELD_KEYWORDS = List.of(
            "password",
            "passwd",
            "passphrase",
            "secret",
            "credential",
            "otp",
            "2fa",
            "passcode",
            "pin code",
            "密码",
            "口令",
            "验证码",
            "密钥",
            "私钥");

    private DesktopRiskClassifier() {}

    public static Classification classifyClickOrTypeOrScroll(
            String deliveryMode, String appName, String windowTitle, String elementToken) {
        String sensitiveReason = sensitiveTargetReason(appName, windowTitle, elementToken);
        if (sensitiveReason != null) {
            return Classification.highRisk(sensitiveReason);
        }
        return Classification.standardWrite();
    }

    public static Classification classifyKey(
            List<String> keys, String deliveryMode, String appName, String windowTitle) {
        if (isSensitiveHotkey(keys)) {
            return Classification.highRisk("敏感快捷键：" + String.join("+", keys));
        }
        String sensitiveReason = sensitiveTargetReason(appName, windowTitle, "");
        if (sensitiveReason != null) {
            return Classification.highRisk(sensitiveReason);
        }
        return Classification.standardWrite();
    }

    public static Classification classifyAppAction(String action, String targetApp, String windowTitle) {
        String normalizedAction = action == null ? "" : action.strip().toLowerCase(Locale.ROOT);
        if (normalizedAction.equals("kill")) {
            return Classification.highRisk("强制终止应用（kill）");
        }
        String sensitiveReason = sensitiveTargetReason(targetApp, windowTitle, "");
        if (sensitiveReason != null) {
            return Classification.highRisk(sensitiveReason);
        }
        return Classification.standardWrite();
    }

    public static String sensitiveTargetReason(String appName, String windowTitle, String elementToken) {
        String app = lower(appName);
        String title = lower(windowTitle);
        String token = lower(elementToken);

        for (String keyword : PASSWORD_FIELD_KEYWORDS) {
            if (title.contains(keyword) || token.contains(keyword)) {
                return "涉及密码或凭据字段";
            }
        }
        if (app.equals("settings")
                || app.equals("systemsettings")
                || app.equals("systemsettings.exe")
                || app.equals("设置")) {
            return "目标为系统设置窗口";
        }
        for (String keyword : SYSTEM_SETTINGS_KEYWORDS) {
            if (app.contains(keyword) || title.contains(keyword)) {
                return "目标为系统设置或安全管理工具";
            }
        }
        return null;
    }

    public static boolean isSensitiveHotkey(List<String> keys) {
        if (keys == null || keys.isEmpty()) return false;
        Set<String> set = new HashSet<>();
        for (String key : keys) {
            if (key == null || key.isBlank()) continue;
            // Support either ["Ctrl", "Alt", "Del"] or ["Ctrl+Alt+Del"].
            for (String part : key.split("\\+")) {
                String norm = normalizeKey(part);
                if (!norm.isEmpty()) set.add(norm);
            }
        }
        if (set.contains("ctrl") && set.contains("alt") && set.contains("delete")) return true;
        if (set.contains("shift") && set.contains("delete")) return true;
        if (set.contains("ctrl") && set.contains("alt") && set.contains("backspace")) return true;
        if (set.contains("meta") && set.contains("l")) return true;
        return false;
    }

    private static String normalizeKey(String raw) {
        String value = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "control", "ctrl", "lctrl", "rctrl" -> "ctrl";
            case "command", "cmd", "meta", "super", "win", "windows", "lwin", "rwin", "⌘" -> "meta";
            case "alt", "option", "opt", "lalt", "ralt", "⌥" -> "alt";
            case "shift", "lshift", "rshift", "⇧" -> "shift";
            case "del", "delete", "forwarddelete" -> "delete";
            case "esc", "escape" -> "escape";
            case "bs", "backspace", "bksp" -> "backspace";
            default -> value;
        };
    }

    private static String lower(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
