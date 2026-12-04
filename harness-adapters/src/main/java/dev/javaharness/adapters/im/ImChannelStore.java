package dev.javaharness.adapters.im;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.DeliveryLog;
import dev.javaharness.adapters.im.ImModels.InteractionRef;
import dev.javaharness.adapters.im.ImModels.PairingRequest;
import dev.javaharness.adapters.im.ImModels.Peer;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SessionBinding;
import dev.javaharness.adapters.settings.LocalSecretCipher;
import dev.javaharness.spi.HarnessException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** IM 渠道、白名单授权、配对请求、独立会话映射与投递审计的 JDBC 存储。 */
public final class ImChannelStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final LocalSecretCipher cipher;

    private final RowMapper<ChannelConfig> channelMapper = (rs, row) -> new ChannelConfig(
            rs.getString("id"),
            rs.getString("name"),
            ImPlatform.parse(rs.getString("platform")),
            rs.getBoolean("enabled"),
            rs.getString("target_mode"),
            rs.getString("target_bot_id"),
            rs.getString("target_workspace_id"),
            rs.getString("model_profile_id"),
            rs.getString("approval_mode"),
            rs.getBoolean("group_require_mention"),
            rs.getBoolean("allow_remote_approval"),
            readMap(rs.getString("config_json")),
            readSecrets(rs.getString("secrets_enc")),
            readList(rs.getString("subscribed_events_json")),
            readMap(rs.getString("state_json")),
            rs.getLong("revision"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private final RowMapper<Peer> peerMapper = (rs, row) -> new Peer(
            rs.getString("id"),
            rs.getString("channel_id"),
            PeerType.parse(rs.getString("peer_type")),
            rs.getString("peer_id"),
            rs.getString("sender_id"),
            rs.getString("display_name"),
            rs.getBoolean("push_enabled"),
            rs.getString("context_token"),
            rs.getString("active_bot_id"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("last_seen_at", OffsetDateTime.class)));

    private final RowMapper<SessionBinding> sessionMapper = (rs, row) -> new SessionBinding(
            rs.getString("channel_id"),
            PeerType.parse(rs.getString("peer_type")),
            rs.getString("peer_id"),
            rs.getString("session_id"),
            rs.getString("bot_id"),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private final RowMapper<PairingRequest> pairingMapper = (rs, row) -> new PairingRequest(
            rs.getString("id"),
            rs.getString("channel_id"),
            rs.getString("code"),
            PeerType.parse(rs.getString("peer_type")),
            rs.getString("peer_id"),
            rs.getString("sender_id"),
            rs.getString("sender_name"),
            rs.getString("context_token"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("expires_at", OffsetDateTime.class)));

    private final RowMapper<InteractionRef> interactionMapper = (rs, row) -> new InteractionRef(
            rs.getString("short_code"),
            rs.getString("kind"),
            rs.getString("target_id"),
            rs.getString("channel_id"),
            rs.getString("summary"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            rs.getBoolean("resolved"));

    private final RowMapper<DeliveryLog> deliveryMapper = (rs, row) -> new DeliveryLog(
            rs.getString("id"),
            rs.getString("channel_id"),
            rs.getString("direction"),
            rs.getString("event_kind"),
            rs.getString("peer_id"),
            rs.getString("status"),
            rs.getString("summary"),
            rs.getString("detail"),
            instant(rs.getObject("created_at", OffsetDateTime.class)));

    public ImChannelStore(JdbcTemplate jdbc, LocalSecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    public List<ChannelConfig> listChannels() {
        return jdbc.query("SELECT * FROM harness_im_channel ORDER BY created_at ASC, id ASC", channelMapper);
    }

    public ChannelConfig getChannel(String id) {
        var rows = jdbc.query("SELECT * FROM harness_im_channel WHERE id=?", channelMapper, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "IM 渠道不存在");
        return rows.getFirst();
    }

    public ChannelConfig findChannel(String id) {
        var rows = jdbc.query("SELECT * FROM harness_im_channel WHERE id=?", channelMapper, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public ChannelConfig saveChannel(ChannelConfig draft) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (draft.id() == null || draft.id().isBlank()) {
            String id = UUID.randomUUID().toString();
            jdbc.update(
                    """
                    INSERT INTO harness_im_channel(
                        id, name, platform, enabled, target_mode, target_bot_id, target_workspace_id,
                        model_profile_id, approval_mode, group_require_mention, allow_remote_approval,
                        config_json, secrets_enc, subscribed_events_json, state_json, revision, created_at, updated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?)
                    """,
                    id,
                    draft.name(),
                    draft.platform().name(),
                    draft.enabled(),
                    draft.targetMode(),
                    draft.targetBotId(),
                    draft.targetWorkspaceId(),
                    draft.modelProfileId(),
                    draft.approvalMode(),
                    draft.groupRequireMention(),
                    draft.allowRemoteApproval(),
                    writeJson(draft.config()),
                    encryptSecrets(draft.secrets()),
                    writeJson(draft.subscribedEvents()),
                    writeJson(draft.state()),
                    now,
                    now);
            return getChannel(id);
        }
        int updated = jdbc.update(
                """
                UPDATE harness_im_channel SET
                    name=?, platform=?, enabled=?, target_mode=?, target_bot_id=?, target_workspace_id=?,
                    model_profile_id=?, approval_mode=?, group_require_mention=?, allow_remote_approval=?,
                    config_json=?, secrets_enc=?, subscribed_events_json=?, state_json=?,
                    revision=revision+1, updated_at=?
                WHERE id=? AND revision=?
                """,
                draft.name(),
                draft.platform().name(),
                draft.enabled(),
                draft.targetMode(),
                draft.targetBotId(),
                draft.targetWorkspaceId(),
                draft.modelProfileId(),
                draft.approvalMode(),
                draft.groupRequireMention(),
                draft.allowRemoteApproval(),
                writeJson(draft.config()),
                encryptSecrets(draft.secrets()),
                writeJson(draft.subscribedEvents()),
                writeJson(draft.state()),
                now,
                draft.id(),
                draft.revision());
        if (updated == 0) {
            if (findChannel(draft.id()) == null) throw new HarnessException("NOT_FOUND", "IM 渠道不存在");
            throw new HarnessException("CONFLICT", "IM 渠道配置已在别处更新，请刷新后重试");
        }
        return getChannel(draft.id());
    }

    public void updateChannelState(String channelId, Map<String, String> patch) {
        if (patch == null || patch.isEmpty()) return;
        ChannelConfig existing = findChannel(channelId);
        if (existing == null) return;
        var merged = new LinkedHashMap<>(existing.state());
        merged.putAll(patch);
        jdbc.update(
                "UPDATE harness_im_channel SET state_json=?, updated_at=? WHERE id=?",
                writeJson(merged),
                OffsetDateTime.now(ZoneOffset.UTC),
                channelId);
    }

    public void updateChannelSecretsAndConfig(
            String channelId, Map<String, String> configPatch, Map<String, String> secretPatch, Boolean enabled) {
        ChannelConfig existing = getChannel(channelId);
        var cfg = new LinkedHashMap<>(existing.config());
        if (configPatch != null) cfg.putAll(configPatch);
        var sec = new LinkedHashMap<>(existing.secrets());
        if (secretPatch != null) sec.putAll(secretPatch);
        boolean nextEnabled = enabled == null ? existing.enabled() : enabled;
        jdbc.update(
                "UPDATE harness_im_channel SET enabled=?, config_json=?, secrets_enc=?, revision=revision+1, updated_at=? WHERE id=?",
                nextEnabled,
                writeJson(cfg),
                encryptSecrets(sec),
                OffsetDateTime.now(ZoneOffset.UTC),
                channelId);
    }

    public void deleteChannel(String id) {
        int rows = jdbc.update("DELETE FROM harness_im_channel WHERE id=?", id);
        if (rows == 0) throw new HarnessException("NOT_FOUND", "IM 渠道不存在");
    }

    public List<Peer> listPeers(String channelId) {
        return jdbc.query(
                "SELECT * FROM harness_im_peer WHERE channel_id=? ORDER BY last_seen_at DESC, id ASC",
                peerMapper,
                channelId);
    }

    public List<Peer> listPushPeers(String channelId) {
        return jdbc.query(
                "SELECT * FROM harness_im_peer WHERE channel_id=? AND push_enabled=TRUE ORDER BY last_seen_at DESC",
                peerMapper,
                channelId);
    }

    public Peer findPeer(String channelId, PeerType peerType, String peerId) {
        var rows = jdbc.query(
                "SELECT * FROM harness_im_peer WHERE channel_id=? AND peer_type=? AND peer_id=?",
                peerMapper,
                channelId,
                peerType.name(),
                peerId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Peer getPeer(String id) {
        var rows = jdbc.query("SELECT * FROM harness_im_peer WHERE id=?", peerMapper, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "授权对象不存在");
        return rows.getFirst();
    }

    public Peer upsertPeer(
            String channelId,
            PeerType peerType,
            String peerId,
            String senderId,
            String displayName,
            boolean pushEnabled,
            String contextToken) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Peer existing = findPeer(channelId, peerType, peerId);
        if (existing == null) {
            String id = UUID.randomUUID().toString();
            jdbc.update(
                    """
                    INSERT INTO harness_im_peer(
                        id, channel_id, peer_type, peer_id, sender_id, display_name,
                        push_enabled, context_token, active_bot_id, created_at, last_seen_at)
                    VALUES (?,?,?,?,?,?,?,?,'',?,?)
                    """,
                    id,
                    channelId,
                    peerType.name(),
                    peerId,
                    safe(senderId, 160),
                    safe(displayName, 120),
                    pushEnabled,
                    safe(contextToken, 512),
                    now,
                    now);
            return getPeer(id);
        }
        String nextSender = senderId == null || senderId.isBlank() ? existing.senderId() : safe(senderId, 160);
        String nextName =
                displayName == null || displayName.isBlank() ? existing.displayName() : safe(displayName, 120);
        String nextToken =
                contextToken == null || contextToken.isBlank() ? existing.contextToken() : safe(contextToken, 512);
        jdbc.update(
                "UPDATE harness_im_peer SET sender_id=?, display_name=?, push_enabled=?, context_token=?, last_seen_at=? WHERE id=?",
                nextSender,
                nextName,
                pushEnabled,
                nextToken,
                now,
                existing.id());
        return getPeer(existing.id());
    }

    public void touchPeer(String channelId, PeerType peerType, String peerId, String senderId, String contextToken) {
        Peer existing = findPeer(channelId, peerType, peerId);
        if (existing == null) return;
        String nextSender = senderId == null || senderId.isBlank() ? existing.senderId() : safe(senderId, 160);
        String nextToken =
                contextToken == null || contextToken.isBlank() ? existing.contextToken() : safe(contextToken, 512);
        jdbc.update(
                "UPDATE harness_im_peer SET sender_id=?, context_token=?, last_seen_at=? WHERE id=?",
                nextSender,
                nextToken,
                OffsetDateTime.now(ZoneOffset.UTC),
                existing.id());
    }

    public void setPeerPushEnabled(String peerRowId, boolean enabled) {
        int rows = jdbc.update("UPDATE harness_im_peer SET push_enabled=? WHERE id=?", enabled, peerRowId);
        if (rows == 0) throw new HarnessException("NOT_FOUND", "授权对象不存在");
    }

    public void setPeerActiveBot(String channelId, PeerType peerType, String peerId, String botId) {
        jdbc.update(
                "UPDATE harness_im_peer SET active_bot_id=? WHERE channel_id=? AND peer_type=? AND peer_id=?",
                safe(botId, 36),
                channelId,
                peerType.name(),
                peerId);
    }

    public void deletePeer(String peerRowId) {
        int rows = jdbc.update("DELETE FROM harness_im_peer WHERE id=?", peerRowId);
        if (rows == 0) throw new HarnessException("NOT_FOUND", "授权对象不存在");
    }

    public SessionBinding findSession(String channelId, PeerType peerType, String peerId) {
        var rows = jdbc.query(
                "SELECT * FROM harness_im_session WHERE channel_id=? AND peer_type=? AND peer_id=?",
                sessionMapper,
                channelId,
                peerType.name(),
                peerId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public SessionBinding findSessionBySessionId(String sessionId) {
        var rows = jdbc.query("SELECT * FROM harness_im_session WHERE session_id=?", sessionMapper, sessionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void saveSession(String channelId, PeerType peerType, String peerId, String sessionId, String botId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        int updated = jdbc.update(
                "UPDATE harness_im_session SET session_id=?, bot_id=?, updated_at=? WHERE channel_id=? AND peer_type=? AND peer_id=?",
                sessionId,
                safe(botId, 36),
                now,
                channelId,
                peerType.name(),
                peerId);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO harness_im_session(channel_id, peer_type, peer_id, session_id, bot_id, updated_at) VALUES (?,?,?,?,?,?)",
                    channelId,
                    peerType.name(),
                    peerId,
                    sessionId,
                    safe(botId, 36),
                    now);
        }
    }

    public void deleteSession(String channelId, PeerType peerType, String peerId) {
        jdbc.update(
                "DELETE FROM harness_im_session WHERE channel_id=? AND peer_type=? AND peer_id=?",
                channelId,
                peerType.name(),
                peerId);
    }

    public PairingRequest createPairing(
            String channelId,
            String code,
            PeerType peerType,
            String peerId,
            String senderId,
            String senderName,
            String contextToken,
            Instant expiresAt) {
        pruneExpiredPairings();
        jdbc.update(
                "DELETE FROM harness_im_pairing WHERE channel_id=? AND peer_type=? AND peer_id=?",
                channelId,
                peerType.name(),
                peerId);
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update(
                """
                INSERT INTO harness_im_pairing(
                    id, channel_id, code, peer_type, peer_id, sender_id, sender_name, context_token, created_at, expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """,
                id,
                channelId,
                code,
                peerType.name(),
                peerId,
                safe(senderId, 160),
                safe(senderName, 120),
                safe(contextToken, 512),
                now,
                OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        return jdbc.queryForObject("SELECT * FROM harness_im_pairing WHERE id=?", pairingMapper, id);
    }

    public List<PairingRequest> listPairings(String channelId) {
        pruneExpiredPairings();
        return jdbc.query(
                "SELECT * FROM harness_im_pairing WHERE channel_id=? ORDER BY created_at DESC",
                pairingMapper,
                channelId);
    }

    public PairingRequest consumePairing(String channelId, String code) {
        pruneExpiredPairings();
        var rows = jdbc.query(
                "SELECT * FROM harness_im_pairing WHERE channel_id=? AND code=? ORDER BY created_at DESC",
                pairingMapper,
                channelId,
                code);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "配对码无效或已过期，请在 IM 中重新发一条消息获取");
        PairingRequest found = rows.getFirst();
        jdbc.update("DELETE FROM harness_im_pairing WHERE id=?", found.id());
        return found;
    }

    public void pruneExpiredPairings() {
        jdbc.update("DELETE FROM harness_im_pairing WHERE expires_at < ?", OffsetDateTime.now(ZoneOffset.UTC));
    }

    public InteractionRef registerInteraction(
            String prefix, String kind, String targetId, String channelId, String summary) {
        var existing = jdbc.query(
                "SELECT * FROM harness_im_interaction WHERE kind=? AND target_id=? AND resolved=FALSE",
                interactionMapper,
                kind,
                targetId);
        if (!existing.isEmpty()) return existing.getFirst();
        Integer count =
                jdbc.queryForObject("SELECT COUNT(*) FROM harness_im_interaction WHERE kind=?", Integer.class, kind);
        int seq = (count == null ? 0 : count) + 1;
        String code = prefix + seq;
        while (!jdbc.query(
                        "SELECT short_code FROM harness_im_interaction WHERE short_code=?",
                        (rs, n) -> rs.getString(1),
                        code)
                .isEmpty()) {
            seq++;
            code = prefix + seq;
        }
        jdbc.update(
                "INSERT INTO harness_im_interaction(short_code, kind, target_id, channel_id, summary, created_at, resolved) VALUES (?,?,?,?,?,?,FALSE)",
                code,
                kind,
                targetId,
                safe(channelId, 36),
                safe(summary, 300),
                OffsetDateTime.now(ZoneOffset.UTC));
        return jdbc.queryForObject("SELECT * FROM harness_im_interaction WHERE short_code=?", interactionMapper, code);
    }

    public InteractionRef findInteraction(String codeOrTargetId) {
        if (codeOrTargetId == null || codeOrTargetId.isBlank()) return null;
        String key = codeOrTargetId.strip();
        if (key.startsWith("#")) key = key.substring(1);
        var byCode = jdbc.query(
                "SELECT * FROM harness_im_interaction WHERE UPPER(short_code)=UPPER(?)", interactionMapper, key);
        if (!byCode.isEmpty()) return byCode.getFirst();
        var byTarget = jdbc.query(
                "SELECT * FROM harness_im_interaction WHERE target_id=? ORDER BY created_at DESC",
                interactionMapper,
                key);
        return byTarget.isEmpty() ? null : byTarget.getFirst();
    }

    public List<InteractionRef> listOpenInteractions() {
        return jdbc.query(
                "SELECT * FROM harness_im_interaction WHERE resolved=FALSE ORDER BY created_at DESC LIMIT 30",
                interactionMapper);
    }

    public void resolveInteraction(String kind, String targetId) {
        jdbc.update("UPDATE harness_im_interaction SET resolved=TRUE WHERE kind=? AND target_id=?", kind, targetId);
    }

    public void recordDelivery(
            String channelId,
            String direction,
            String eventKind,
            String peerId,
            String status,
            String summary,
            String detail) {
        jdbc.update(
                """
                INSERT INTO harness_im_delivery(
                    id, channel_id, direction, event_kind, peer_id, status, summary, detail, created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,
                UUID.randomUUID().toString(),
                channelId,
                direction,
                safe(eventKind, 32),
                safe(peerId, 160),
                status,
                safe(summary, 300),
                safe(detail, 1000),
                OffsetDateTime.now(ZoneOffset.UTC));
        // Keep the audit log bounded per channel.
        jdbc.update("""
                DELETE FROM harness_im_delivery
                WHERE channel_id=? AND id NOT IN (
                    SELECT id FROM harness_im_delivery WHERE channel_id=? ORDER BY created_at DESC LIMIT 200
                )
                """, channelId, channelId);
    }

    public List<DeliveryLog> listDeliveries(String channelId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return jdbc.query(
                "SELECT * FROM harness_im_delivery WHERE channel_id=? ORDER BY created_at DESC LIMIT ?",
                deliveryMapper,
                channelId,
                bounded);
    }

    private String encryptSecrets(Map<String, String> secrets) {
        if (secrets == null || secrets.isEmpty()) return "";
        var nonEmpty = new LinkedHashMap<String, String>();
        secrets.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null && !v.isBlank()) nonEmpty.put(k, v);
        });
        if (nonEmpty.isEmpty()) return "";
        return cipher.encrypt(writeJson(nonEmpty));
    }

    private Map<String, String> readSecrets(String encrypted) {
        if (encrypted == null || encrypted.isBlank()) return Map.of();
        return readMap(cipher.decrypt(encrypted));
    }

    private static Map<String, String> readMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            Map<String, String> parsed = JSON.readValue(raw, MAP_TYPE);
            return parsed == null ? Map.of() : Map.copyOf(parsed);
        } catch (Exception error) {
            return Map.of();
        }
    }

    private static List<String> readList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            List<String> parsed = JSON.readValue(raw, LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (Exception error) {
            return List.of();
        }
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception error) {
            throw new IllegalStateException("Failed to serialize IM JSON", error);
        }
    }

    private static Instant instant(OffsetDateTime odt) {
        return odt == null ? Instant.EPOCH : odt.toInstant();
    }

    private static String safe(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }
}
