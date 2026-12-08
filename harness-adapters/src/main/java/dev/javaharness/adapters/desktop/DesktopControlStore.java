package dev.javaharness.adapters.desktop;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.spi.HarnessException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 本机桌面控制持久化存储：单例配置、分级审批记录、会话级应用授权、以及观测截图缩略图。
 */
public final class DesktopControlStore {
    public record DesktopApproval(
            String id,
            String runId,
            String callId,
            String toolName,
            String targetApp,
            String windowTitle,
            String actionSummary,
            String deliveryMode,
            boolean highRisk,
            String status,
            String grantScope,
            String detail,
            String decidedBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record DesktopToolImage(
            String id,
            String runId,
            String callId,
            String mediaType,
            int width,
            int height,
            byte[] content,
            Instant createdAt) {}

    public static final String SESSION_ALL_WILDCARD = "*";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private static final RowMapper<DesktopControlSettings> SETTINGS_MAPPER = (rs, row) -> new DesktopControlSettings(
            rs.getLong("revision"),
            rs.getBoolean("enabled"),
            rs.getString("driver_mode"),
            rs.getString("custom_driver_path"),
            rs.getString("default_delivery_mode"),
            rs.getString("approval_policy"),
            rs.getBoolean("allow_unattended_write"),
            rs.getBoolean("allow_lan_companion_write"),
            rs.getInt("max_image_edge"),
            rs.getInt("keep_recent_screenshots"),
            decodeList(rs.getString("sensitive_app_blocklist")),
            decodeList(rs.getString("allowed_apps")));

    private static final RowMapper<DesktopApproval> APPROVAL_MAPPER = (rs, row) -> new DesktopApproval(
            rs.getString("id"),
            rs.getString("run_id"),
            rs.getString("call_id"),
            rs.getString("tool_name"),
            rs.getString("target_app"),
            rs.getString("window_title"),
            rs.getString("action_summary"),
            rs.getString("delivery_mode"),
            rs.getBoolean("high_risk"),
            rs.getString("status"),
            rs.getString("grant_scope"),
            rs.getString("detail"),
            rs.getString("decided_by"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    private static final RowMapper<DesktopToolImage> IMAGE_MAPPER = (rs, row) -> new DesktopToolImage(
            rs.getString("id"),
            rs.getString("run_id"),
            rs.getString("call_id"),
            rs.getString("media_type"),
            rs.getInt("width"),
            rs.getInt("height"),
            rs.getBytes("content"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate jdbc;

    public DesktopControlStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public DesktopControlSettings ensureSettings() {
        var rows = jdbc.query("SELECT * FROM harness_desktop_control_settings WHERE id=1", SETTINGS_MAPPER);
        if (!rows.isEmpty()) return rows.getFirst();
        DesktopControlSettings defaults = DesktopControlSettings.defaults();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
                """
                INSERT INTO harness_desktop_control_settings(
                    id, revision, enabled, driver_mode, custom_driver_path, default_delivery_mode, approval_policy,
                    allow_unattended_write, allow_lan_companion_write, max_image_edge, keep_recent_screenshots,
                    sensitive_app_blocklist, allowed_apps, updated_at
                ) VALUES (1,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                defaults.revision(),
                defaults.enabled(),
                defaults.driverMode(),
                defaults.customDriverPath(),
                defaults.defaultDeliveryMode(),
                defaults.approvalPolicy(),
                defaults.allowUnattendedWrite(),
                defaults.allowLanCompanionWrite(),
                defaults.maxImageEdge(),
                defaults.keepRecentScreenshots(),
                encodeList(defaults.sensitiveAppBlocklist()),
                encodeList(defaults.allowedApps()),
                now);
        return jdbc.queryForObject("SELECT * FROM harness_desktop_control_settings WHERE id=1", SETTINGS_MAPPER);
    }

    public DesktopControlSettings saveSettings(DesktopControlSettings requested) {
        ensureSettings();
        DesktopControlSettings clean = requested.normalized();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        int updated = jdbc.update(
                """
                UPDATE harness_desktop_control_settings
                SET revision=revision+1,
                    enabled=?,
                    driver_mode=?,
                    custom_driver_path=?,
                    default_delivery_mode=?,
                    approval_policy=?,
                    allow_unattended_write=?,
                    allow_lan_companion_write=?,
                    max_image_edge=?,
                    keep_recent_screenshots=?,
                    sensitive_app_blocklist=?,
                    allowed_apps=?,
                    updated_at=?
                WHERE id=1 AND revision=?
                """,
                clean.enabled(),
                clean.driverMode(),
                clean.customDriverPath(),
                clean.defaultDeliveryMode(),
                clean.approvalPolicy(),
                clean.allowUnattendedWrite(),
                clean.allowLanCompanionWrite(),
                clean.maxImageEdge(),
                clean.keepRecentScreenshots(),
                encodeList(clean.sensitiveAppBlocklist()),
                encodeList(clean.allowedApps()),
                now,
                clean.revision());
        if (updated == 0) {
            throw new HarnessException("CONFLICT", "桌面控制配置已被修改，请刷新后重试");
        }
        return ensureSettings();
    }

    public DesktopApproval insertApproval(
            String runId,
            String callId,
            String toolName,
            String targetApp,
            String windowTitle,
            String actionSummary,
            String deliveryMode,
            boolean highRisk,
            String status,
            String grantScope,
            String detail,
            String decidedBy) {
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
                """
                INSERT INTO harness_desktop_approval(
                    id, run_id, call_id, tool_name, target_app, window_title, action_summary,
                    delivery_mode, high_risk, status, grant_scope, detail, decided_by, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id,
                runId,
                clip(callId, 128),
                clip(toolName, 64),
                clip(targetApp, 256),
                clip(windowTitle, 512),
                clip(actionSummary, 1000),
                clip(deliveryMode, 16),
                highRisk,
                status,
                grantScope,
                clip(detail, 1000),
                decidedBy,
                now,
                now);
        return getApproval(id);
    }

    public DesktopApproval getApproval(String id) {
        var rows = jdbc.query("SELECT * FROM harness_desktop_approval WHERE id=?", APPROVAL_MAPPER, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "桌面操作审批不存在");
        return rows.getFirst();
    }

    public DesktopApproval findApprovalByCall(String runId, String callId) {
        var rows = jdbc.query(
                "SELECT * FROM harness_desktop_approval WHERE run_id=? AND call_id=?", APPROVAL_MAPPER, runId, callId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public List<DesktopApproval> listApprovalsForRun(String runId) {
        return jdbc.query("""
                SELECT * FROM harness_desktop_approval
                WHERE run_id=? OR run_id IN (SELECT id FROM harness_run WHERE parent_run_id=?)
                ORDER BY created_at, id
                """, APPROVAL_MAPPER, runId, runId);
    }

    public int countApprovalsForRun(String runId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_desktop_approval WHERE run_id=?", Integer.class, runId);
        return count == null ? 0 : count;
    }

    public List<DesktopApproval> listActiveApprovals() {
        return jdbc.query(
                "SELECT * FROM harness_desktop_approval WHERE status IN ('PENDING','APPROVED','RUNNING')",
                APPROVAL_MAPPER);
    }

    public DesktopApproval updateApproval(
            String id, String status, String grantScope, String detail, String decidedBy) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                UPDATE harness_desktop_approval
                SET status=?, grant_scope=?, detail=?, decided_by=?, updated_at=?
                WHERE id=?
                """, status, grantScope, clip(detail, 1000), decidedBy, now, id);
        return getApproval(id);
    }

    public boolean hasSessionAllGrant(String sessionId) {
        return hasSessionAppGrant(sessionId, SESSION_ALL_WILDCARD);
    }

    public void addSessionAllGrant(String sessionId) {
        addSessionAppGrant(sessionId, SESSION_ALL_WILDCARD);
    }

    public boolean hasSessionAppGrant(String sessionId, String appName) {
        String key = DesktopControlSettings.normalizeAppKey(appName);
        if (sessionId == null || sessionId.isBlank() || key.isEmpty()) return false;
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_desktop_session_grant WHERE session_id=? AND app_name=?",
                Integer.class,
                sessionId,
                key);
        return count != null && count > 0;
    }

    public void addSessionAppGrant(String sessionId, String appName) {
        String key = DesktopControlSettings.normalizeAppKey(appName);
        if (sessionId == null || sessionId.isBlank() || key.isEmpty()) return;
        if (hasSessionAppGrant(sessionId, key)) return;
        jdbc.update(
                "INSERT INTO harness_desktop_session_grant(session_id, app_name, created_at) VALUES (?,?,?)",
                sessionId,
                clip(key, 256),
                OffsetDateTime.now(ZoneOffset.UTC));
    }

    public DesktopToolImage saveToolImage(
            String runId, String callId, String mediaType, int width, int height, byte[] content) {
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO harness_desktop_tool_image(id, run_id, call_id, media_type, width, height, content, created_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, runId, clip(callId, 128), clip(mediaType, 100), width, height, content, now);
        return new DesktopToolImage(id, runId, callId, mediaType, width, height, content, now.toInstant());
    }

    public DesktopToolImage findToolImageForRun(String runId, String imageId) {
        var rows = jdbc.query("SELECT * FROM harness_desktop_tool_image WHERE id=?", IMAGE_MAPPER, imageId);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "桌面截图不存在或已清理");
        DesktopToolImage image = rows.getFirst();
        if (image.runId().equals(runId)) return image;
        // Also allow access when runId is the parent run of a desktop subagent (or vice versa).
        Integer related = jdbc.queryForObject("""
                SELECT COUNT(*) FROM harness_run
                WHERE (id=? AND parent_run_id=?) OR (id=? AND parent_run_id=?)
                """, Integer.class, runId, image.runId(), image.runId(), runId);
        if (related == null || related == 0) {
            throw new HarnessException("NOT_FOUND", "桌面截图不存在或不属于该任务");
        }
        return image;
    }

    private static String encodeList(List<String> values) {
        try {
            return JSON.writeValueAsString(values == null ? List.of() : values);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode desktop settings list", error);
        }
    }

    private static List<String> decodeList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<String> parsed = JSON.readValue(raw, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JsonProcessingException error) {
            return List.of();
        }
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }
}
