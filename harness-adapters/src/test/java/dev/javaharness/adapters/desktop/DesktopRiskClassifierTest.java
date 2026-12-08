package dev.javaharness.adapters.desktop;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.adapters.desktop.DesktopRiskClassifier.Category;
import java.util.List;
import org.junit.jupiter.api.Test;

class DesktopRiskClassifierTest {
    @Test
    void blocksDefaultSensitivePasswordManagers() {
        var settings = DesktopControlSettings.defaults();
        assertTrue(settings.isBlockedSensitiveApp("1Password", "1password.exe", "Vault"));
        assertTrue(settings.isBlockedSensitiveApp("Bitwarden", "", "Bitwarden"));
        assertTrue(settings.isBlockedSensitiveApp("KeePassXC", "", "db.kdbx"));
        assertTrue(settings.isBlockedSensitiveApp("", "", "钥匙串访问"));
        assertTrue(settings.isBlockedSensitiveApp("Credential Manager", "", ""));
        assertFalse(settings.isBlockedSensitiveApp("Notepad", "notepad.exe", "todo.txt"));
    }

    @Test
    void narrowsHighRiskStrictlyToDestructiveAndSecurityRedlines() {
        // Normal writes — including FOREGROUND delivery, normal terminals/IDEs/browsers, close window, and common
        // shortcuts.
        assertFalse(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Notepad", "doc.txt", "btn_ok")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyClickOrTypeOrScroll("FOREGROUND", "Notepad", "doc.txt", "btn_ok")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "PowerShell", "Admin", "input")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyClickOrTypeOrScroll("FOREGROUND", "Windows Terminal", "bash", "")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Ctrl", "C"), "BACKGROUND", "Notepad", "doc")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Alt", "F4"), "FOREGROUND", "Notepad", "doc")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Cmd", "Q"), "BACKGROUND", "Safari", "Home")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Ctrl", "Q"), "BACKGROUND", "Chrome", "Tab")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Alt", "Space"), "BACKGROUND", "VS Code", "main.java")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Meta", "Space"), "BACKGROUND", "Finder", "")
                .highRisk());
        assertFalse(DesktopRiskClassifier.classifyKey(List.of("Meta", "R"), "BACKGROUND", "Desktop", "")
                .highRisk());
        assertEquals(
                Category.WRITE,
                DesktopRiskClassifier.classifyAppAction("launch", "Notepad", "").category());
        assertEquals(
                Category.WRITE,
                DesktopRiskClassifier.classifyAppAction("close", "Notepad", "").category());
        assertEquals(
                Category.WRITE,
                DesktopRiskClassifier.classifyAppAction("launch", "Terminal", "")
                        .category());

        // Redline 1: force-terminate process (kill).
        assertEquals(
                Category.HIGH_RISK,
                DesktopRiskClassifier.classifyAppAction("kill", "Notepad", "").category());

        // Redline 2: destructive/system shortcuts.
        assertTrue(DesktopRiskClassifier.classifyKey(List.of("Ctrl", "Alt", "Del"), "BACKGROUND", "Desktop", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyKey(List.of("Shift", "Delete"), "BACKGROUND", "Explorer", "Files")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyKey(List.of("Ctrl", "Alt", "Backspace"), "BACKGROUND", "Desktop", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyKey(List.of("Meta", "L"), "BACKGROUND", "Desktop", "")
                .highRisk());

        // Redline 3: password/credential/OTP/private-key fields.
        assertTrue(
                DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Chrome", "Sign in", "password_input")
                        .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Browser", "输入验证码", "input_1")
                .highRisk());

        // Redline 4: security/admin system tools.
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "System Settings", "Privacy", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Registry Editor", "HKLM", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Task Manager", "Processes", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Windows Security", "Firewall", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Disk Utility", "Macintosh HD", "")
                .highRisk());
        assertTrue(DesktopRiskClassifier.classifyClickOrTypeOrScroll("BACKGROUND", "Device Manager", "USB", "")
                .highRisk());
        assertTrue(
                DesktopRiskClassifier.classifyAppAction("launch", "regedit", "").highRisk());
    }
}
