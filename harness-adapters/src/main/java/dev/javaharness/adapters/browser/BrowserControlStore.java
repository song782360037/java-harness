package dev.javaharness.adapters.browser;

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
 * 内置浏览器持久化存储：单例设置、精准审批记录、会话级域名授权与时间线截图缩略图。
 */
public final class BrowserControlStore {
    public record BrowserApproval(
            String id,
            String runId,
            String callId,
            String toolName,
            String targetUrl,
            String targetDomain,
            String triggerKind,
            String actionSummary,
            String status,
            String grantScope,
            String detail,
            String decidedBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record BrowserToolImage(
            String id,
            String runId,
            String callId,
            String mediaType,
            int width,
            int height,
            byte[] content,
            Instant createdAt) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private static final RowMapper<BrowserControlSettings> SETTINGS_MAPPER = (rs, row) -> new BrowserControlSettings(
            rs.getLong("revision"),
            rs.getBoolean("enabled"),
            rs.getBoolean("require_approval_sensitive_domains"),
            rs.getBoolean("require_approval_upload"),
            rs.getBoolean("require_approval_eval"),
            rs.getInt("max_image_edge"),
            rs.getInt("keep_recent_screenshots"),
            decodeList(rs.getString("sensitive_domains")));

    private static final RowMapper<BrowserApproval> APPROVAL_MAPPER = (rs, row) -> new BrowserApproval(
            rs.getString("id"),
            rs.getString("run_id"),
            rs.getString("call_id"),
            rs.getString("tool_name"),
            rs.getString("target_url"),
            rs.getString("target_domain"),
            rs.getString("trigger_kind"),
            rs.getString("action_summary"),
            rs.getString("status"),
            rs.getString("grant_scope"),
            rs.getString("detail"),
            rs.getString("decided_by"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            rs.getObject("updated_at", OffsetDateTime.class).toInstant());

    private static final RowMapper<BrowserToolImage> IMAGE_MAPPER = (rs, row) -> new BrowserToolImage(
            rs.getString("id"),
            rs.getString("run_id"),
            rs.getString("call_id"),
            rs.getString("media_type"),
            rs.getInt("width"),
            rs.getInt("height"),
            rs.getBytes("content"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate jdbc;

    public BrowserControlStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public BrowserControlSettings ensureSettings() {
        var rows = jdbc.query("SELECT * FROM harness_browser_control_settings WHERE id=1", SETTINGS_MAPPER);
        if (!rows.isEmpty()) return rows.getFirst();
        BrowserControlSettings defaults = BrowserControlSettings.defaults();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
                """
                INSERT INTO harness_browser_control_settings(
                    id, revision, enabled, require_approval_sensitive_domains, require_approval_upload,
                    require_approval_eval, max_image_edge, keep_recent_screenshots, sensitive_domains, updated_at
                ) VALUES (1,?,?,?,?,?,?,?,?,?)
                """,
                defaults.revision(),
                defaults.enabled(),
                defaults.requireApprovalForSensitiveDomains(),
                defaults.requireApprovalForUpload(),
                defaults.requireApprovalForEval(),
                defaults.maxImageEdge(),
                defaults.keepRecentScreenshots(),
                encodeList(defaults.sensitiveDomains()),
                now);
        return jdbc.queryForObject("SELECT * FROM harness_browser_control_settings WHERE id=1", SETTINGS_MAPPER);
    }

    public BrowserControlSettings saveSettings(BrowserControlSettings requested) {
        ensureSettings();
        BrowserControlSettings clean = requested.normalized();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        int updated = jdbc.update(
                """
                UPDATE harness_browser_control_settings
                SET revision=revision+1,
                    enabled=?,
                    require_approval_sensitive_domains=?,
                    require_approval_upload=?,
                    require_approval_eval=?,
                    max_image_edge=?,
                    keep_recent_screenshots=?,
                    sensitive_domains=?,
                    updated_at=?
                WHERE id=1 AND revision=?
                """,
                clean.enabled(),
                clean.requireApprovalForSensitiveDomains(),
                clean.requireApprovalForUpload(),
                clean.requireApprovalForEval(),
                clean.maxImageEdge(),
                clean.keepRecentScreenshots(),
                encodeList(clean.sensitiveDomains()),
                now,
                clean.revision());
        if (updated == 0) {
            throw new HarnessException("CONFLICT", "内置浏览器设置已被其他请求修改，请刷新后重试");
        }
        return jdbc.queryForObject("SELECT * FROM harness_browser_control_settings WHERE id=1", SETTINGS_MAPPER);
    }

    public BrowserApproval insertApproval(
            String runId,
            String callId,
            String toolName,
            String targetUrl,
            String targetDomain,
            String triggerKind,
            String actionSummary,
            String status,
            String grantScope,
            String detail,
            String decidedBy) {
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
                """
                INSERT INTO harness_browser_approval(
                    id, run_id, call_id, tool_name, target_url, target_domain, trigger_kind,
                    action_summary, status, grant_scope, detail, decided_by, created_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id,
                runId,
                callId,
                toolName,
                truncate(targetUrl, 1000),
                truncate(targetDomain, 256),
                truncate(triggerKind, 32),
                truncate(actionSummary, 1000),
                status,
                grantScope,
                truncate(detail, 1000),
                decidedBy,
                now,
                now);
        return getApproval(id);
    }

    public BrowserApproval getApproval(String id) {
        var rows = jdbc.query("SELECT * FROM harness_browser_approval WHERE id=?", APPROVAL_MAPPER, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "未找到内置浏览器审批记录");
        return rows.getFirst();
    }

    public BrowserApproval findApprovalByCall(String runId, String callId) {
        var rows = jdbc.query(
                "SELECT * FROM harness_browser_approval WHERE run_id=? AND call_id=?", APPROVAL_MAPPER, runId, callId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public int countApprovalsForRun(String runId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_browser_approval WHERE run_id=?", Integer.class, runId);
        return count == null ? 0 : count;
    }

    public List<BrowserApproval> listApprovalsForRun(String runId) {
        return jdbc.query(
                "SELECT * FROM harness_browser_approval WHERE run_id=? ORDER BY created_at ASC",
                APPROVAL_MAPPER,
                runId);
    }

    public List<BrowserApproval> listActiveApprovals() {
        return jdbc.query(
                "SELECT * FROM harness_browser_approval WHERE status IN ('PENDING','APPROVED','RUNNING') ORDER BY created_at ASC",
                APPROVAL_MAPPER);
    }

    public BrowserApproval updateApproval(
            String id, String status, String grantScope, String detail, String decidedBy) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                UPDATE harness_browser_approval
                SET status=?, grant_scope=?, detail=?, decided_by=?, updated_at=?
                WHERE id=?
                """, status, grantScope, truncate(detail, 1000), decidedBy, now, id);
        return getApproval(id);
    }

    public boolean hasSessionDomainGrant(String sessionId, String domain) {
        if (sessionId == null || sessionId.isBlank() || domain == null || domain.isBlank()) return false;
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_browser_session_grant WHERE session_id=? AND domain_name=?",
                Integer.class,
                sessionId,
                domain.toLowerCase());
        return count != null && count > 0;
    }

    public void addSessionDomainGrant(String sessionId, String domain) {
        if (sessionId == null || sessionId.isBlank() || domain == null || domain.isBlank()) return;
        String clean = domain.strip().toLowerCase();
        if (hasSessionDomainGrant(sessionId, clean)) return;
        jdbc.update(
                "INSERT INTO harness_browser_session_grant(session_id, domain_name, created_at) VALUES (?,?,?)",
                sessionId,
                clean,
                OffsetDateTime.now(ZoneOffset.UTC));
    }

    public String saveToolImage(String runId, String callId, String mediaType, int width, int height, byte[] content) {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO harness_browser_tool_image(id, run_id, call_id, media_type, width, height, content, created_at)
                VALUES (?,?,?,?,?,?,?,?)
                """,
                id,
                runId,
                callId,
                mediaType == null || mediaType.isBlank() ? "image/png" : mediaType,
                Math.max(0, width),
                Math.max(0, height),
                content,
                OffsetDateTime.now(ZoneOffset.UTC));
        return id;
    }

    public BrowserToolImage findToolImageForRun(String runId, String imageId) {
        var rows = jdbc.query(
                "SELECT * FROM harness_browser_tool_image WHERE run_id=? AND id=?", IMAGE_MAPPER, runId, imageId);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "未找到该浏览器截图");
        return rows.getFirst();
    }

    private static String encodeList(List<String> values) {
        try {
            return JSON.writeValueAsString(values == null ? List.of() : values);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Failed to serialize browser domain list", error);
        }
    }

    private static List<String> decodeList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return JSON.readValue(json, STRING_LIST);
        } catch (JsonProcessingException error) {
            return List.of();
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }
}
