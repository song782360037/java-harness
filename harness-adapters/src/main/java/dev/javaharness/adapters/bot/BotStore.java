package dev.javaharness.adapters.bot;

import static dev.javaharness.adapters.bot.BotStoreSupport.instant;
import static dev.javaharness.adapters.bot.BotStoreSupport.now;
import static dev.javaharness.adapters.bot.BotStoreSupport.nullable;
import static dev.javaharness.adapters.bot.BotStoreSupport.str;

import dev.javaharness.spi.HarnessException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Bot 工作台 JDBC 存储门面；并发协调锁与事务由调用方（BotService / BotOrchestrator）负责。
 * 任务、流程自动化与资料资产读写委托给同包内的 {@link BotTaskStore}、{@link BotWorkflowStore}、{@link BotAssetStore}。
 */
public final class BotStore {
    public record Section(String id, String name, int ordinal, boolean collapsed, Instant createdAt) {}

    public record Meta(boolean onboarded, String userDisplayName, Instant updatedAt) {}

    public record Bot(
            String id,
            String sectionId,
            String name,
            String roleSummary,
            String systemPrompt,
            boolean main,
            String shape,
            String color,
            String avatarPath,
            String outfitJson,
            boolean hidden,
            boolean pinned,
            int ordinal,
            String workspaceId,
            String chatProfileId,
            String chatReasoningEffort,
            String taskProfileId,
            String taskReasoningEffort,
            String externalAgentId,
            String approvalMode,
            String chatSessionId,
            Instant lastSeenAt,
            Instant createdAt,
            boolean archived,
            long revision,
            long lastSeq) {}

    public record Entry(
            String botId,
            long seq,
            String id,
            String requestId,
            String kind,
            String content,
            Long quoteSeq,
            String quotePreview,
            String attachmentsJson,
            String suggestionsJson,
            String taskId,
            String runId,
            String modelLabel,
            String fallbackFrom,
            boolean deleted,
            Instant createdAt) {}

    public record Summary(String botId, long throughSeq, String summaryText, Instant updatedAt) {}

    public record Task(
            String id,
            String botId,
            String originBotId,
            String delegatedByEntryId,
            String routineId,
            String playbookId,
            String title,
            String instruction,
            String sessionId,
            String runId,
            String status,
            String statusText,
            String summary,
            String errorDetail,
            String modelLabel,
            String fallbackFrom,
            boolean silentTargetChat,
            Instant createdAt,
            Instant updatedAt,
            Instant finishedAt) {}

    public record Fact(String id, String scope, String botId, String content, Instant createdAt, Instant updatedAt) {}

    public record WebSearchSettings(
            String provider,
            String endpointUrl,
            String apiKeyEncrypted,
            boolean fallbackFreeEnabled,
            int maxResults,
            int timeoutSeconds,
            long revision,
            Instant updatedAt) {}

    public record BotLimits(
            int maxConcurrentTasks,
            int taskTimeoutMinutes,
            int commandTimeoutSeconds,
            int modelSilenceSeconds,
            int maxFactsPerScope,
            long revision,
            Instant updatedAt) {}

    public record BotSkill(
            String id,
            String botId,
            String name,
            String description,
            String version,
            String sourceKind,
            String sourceRepo,
            String sourcePath,
            String sourceRef,
            int fileCount,
            String scriptsJson,
            long totalBytes,
            boolean userInvoked,
            int useCount,
            Instant lastUsedAt,
            Instant installedAt) {}

    public record BotChange(
            String id,
            String botId,
            long entrySeq,
            String toolName,
            String kind,
            String summary,
            String beforeText,
            String afterText,
            Instant createdAt) {}

    public record PendingBotApproval(
            String commandId,
            String runId,
            String sessionId,
            String botId,
            String originBotId,
            String taskId,
            String taskTitle,
            String commandText,
            String directory,
            String purpose,
            String status,
            Instant createdAt) {}

    public record Playbook(
            String id,
            String botId,
            String name,
            String whenToUse,
            String steps,
            String notes,
            String sourceSkillId,
            int useCount,
            Instant createdAt,
            Instant updatedAt,
            long revision) {}

    public record Routine(
            String id,
            String botId,
            String name,
            String instruction,
            String playbookId,
            String modelProfileId,
            String reasoningEffort,
            String scheduleKind,
            String scheduleTime,
            int scheduleWeekday,
            String cron,
            String timezone,
            boolean enabled,
            Instant nextRunAt,
            Instant lastRunAt,
            String lastTaskId,
            String lastStatus,
            Instant createdAt,
            long revision) {}

    public record BotFile(
            String id, String botId, String taskId, String relativePath, long sizeBytes, Instant updatedAt) {}

    public record MiniApp(
            String id,
            String botId,
            String name,
            String description,
            String icon,
            String color,
            int version,
            String htmlPath,
            String dataPath,
            String lastTaskId,
            Instant createdAt,
            Instant updatedAt) {}

    public record MiniAppVersion(
            String id,
            String appId,
            int version,
            String changeSummary,
            String htmlPath,
            String taskId,
            Instant createdAt) {}

    public record LayoutItem(String botId, String sectionId, boolean pinned, int ordinal) {}

    private static final RowMapper<Section> SECTION = (rs, row) -> new Section(
            rs.getString("id"),
            rs.getString("name"),
            rs.getInt("ordinal"),
            rs.getBoolean("collapsed"),
            instant(rs.getObject("created_at", OffsetDateTime.class)));

    private static final RowMapper<Meta> META = (rs, row) -> new Meta(
            rs.getBoolean("onboarded"),
            str(rs.getString("user_display_name")),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<Bot> BOT = (rs, row) -> new Bot(
            rs.getString("id"),
            str(rs.getString("section_id")),
            rs.getString("name"),
            str(rs.getString("role_summary")),
            str(rs.getString("system_prompt")),
            rs.getBoolean("is_main"),
            str(rs.getString("shape")),
            str(rs.getString("color")),
            str(rs.getString("avatar_path")),
            str(rs.getString("outfit_json")).isBlank() ? "[]" : str(rs.getString("outfit_json")),
            rs.getBoolean("hidden"),
            rs.getBoolean("pinned"),
            rs.getInt("ordinal"),
            str(rs.getString("workspace_id")),
            str(rs.getString("chat_profile_id")),
            rs.getString("chat_reasoning_effort"),
            str(rs.getString("task_profile_id")),
            rs.getString("task_reasoning_effort"),
            str(rs.getString("external_agent_id")),
            str(rs.getString("approval_mode")),
            rs.getString("chat_session_id"),
            instant(rs.getObject("last_seen_at", OffsetDateTime.class)),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            rs.getBoolean("archived"),
            rs.getLong("revision"),
            rs.getLong("last_seq"));

    private static final RowMapper<Entry> ENTRY = (rs, row) -> {
        long quote = rs.getLong("quote_seq");
        Long quoteSeq = rs.wasNull() ? null : quote;
        return new Entry(
                rs.getString("bot_id"),
                rs.getLong("seq"),
                rs.getString("id"),
                rs.getString("request_id"),
                rs.getString("kind"),
                str(rs.getString("content")),
                quoteSeq,
                str(rs.getString("quote_preview")),
                str(rs.getString("attachments_json")),
                str(rs.getString("suggestions_json")),
                str(rs.getString("task_id")),
                str(rs.getString("run_id")),
                str(rs.getString("model_label")),
                str(rs.getString("fallback_from")),
                rs.getBoolean("deleted"),
                instant(rs.getObject("created_at", OffsetDateTime.class)));
    };

    private static final RowMapper<Summary> SUMMARY = (rs, row) -> new Summary(
            rs.getString("bot_id"),
            rs.getLong("through_seq"),
            str(rs.getString("summary_text")),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<Fact> FACT = (rs, row) -> new Fact(
            rs.getString("id"),
            rs.getString("scope"),
            str(rs.getString("bot_id")),
            str(rs.getString("content")),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<WebSearchSettings> WEB_SEARCH = (rs, row) -> new WebSearchSettings(
            rs.getString("provider"),
            str(rs.getString("endpoint_url")),
            str(rs.getString("api_key_encrypted")),
            rs.getBoolean("fallback_free_enabled"),
            rs.getInt("max_results"),
            rs.getInt("timeout_seconds"),
            rs.getLong("revision"),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<BotLimits> LIMITS = (rs, row) -> new BotLimits(
            rs.getInt("max_concurrent_tasks"),
            rs.getInt("task_timeout_minutes"),
            rs.getInt("command_timeout_seconds"),
            rs.getInt("model_silence_seconds"),
            rs.getInt("max_facts_per_scope"),
            rs.getLong("revision"),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<BotChange> CHANGE = (rs, row) -> new BotChange(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getLong("entry_seq"),
            str(rs.getString("tool_name")),
            rs.getString("kind"),
            str(rs.getString("summary")),
            str(rs.getString("before_text")),
            str(rs.getString("after_text")),
            instant(rs.getObject("created_at", OffsetDateTime.class)));

    private final JdbcTemplate jdbc;
    private final BotTaskStore tasks;
    private final BotWorkflowStore workflows;
    private final BotAssetStore assets;

    public BotStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.tasks = new BotTaskStore(jdbc);
        this.workflows = new BotWorkflowStore(jdbc);
        this.assets = new BotAssetStore(jdbc);
    }

    public Meta ensureMeta() {
        var rows = jdbc.query("SELECT * FROM harness_bot_meta WHERE id='default'", META);
        if (!rows.isEmpty()) return rows.getFirst();
        OffsetDateTime time = now();
        jdbc.update(
                "INSERT INTO harness_bot_meta(id,onboarded,user_display_name,updated_at) VALUES ('default',FALSE,'',?)",
                time);
        return new Meta(false, "", time.toInstant());
    }

    public Meta updateMeta(boolean onboarded, String userDisplayName) {
        ensureMeta();
        OffsetDateTime time = now();
        jdbc.update(
                "UPDATE harness_bot_meta SET onboarded=?,user_display_name=?,updated_at=? WHERE id='default'",
                onboarded,
                str(userDisplayName),
                time);
        return new Meta(onboarded, str(userDisplayName), time.toInstant());
    }

    public List<Section> sections() {
        return jdbc.query("SELECT * FROM harness_bot_section ORDER BY ordinal, created_at", SECTION);
    }

    public Section createSection(String name) {
        String id = UUID.randomUUID().toString();
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(ordinal),-1) FROM harness_bot_section", Integer.class);
        OffsetDateTime time = now();
        jdbc.update(
                "INSERT INTO harness_bot_section(id,name,ordinal,collapsed,created_at) VALUES (?,?,?,FALSE,?)",
                id,
                name,
                (max == null ? 0 : max + 1),
                time);
        return section(id);
    }

    public Section section(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot_section WHERE id=?", SECTION, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "分组不存在");
        return rows.getFirst();
    }

    public Section updateSection(String id, String name, Boolean collapsed, Integer ordinal) {
        Section existing = section(id);
        jdbc.update(
                "UPDATE harness_bot_section SET name=?,collapsed=?,ordinal=? WHERE id=?",
                name == null ? existing.name() : name,
                collapsed == null ? existing.collapsed() : collapsed,
                ordinal == null ? existing.ordinal() : ordinal,
                id);
        return section(id);
    }

    public void deleteSection(String id) {
        section(id);
        jdbc.update("UPDATE harness_bot SET section_id=NULL WHERE section_id=?", id);
        jdbc.update("DELETE FROM harness_bot_section WHERE id=?", id);
    }

    public List<Bot> listBots(boolean includeArchived) {
        String sql = includeArchived
                ? "SELECT * FROM harness_bot ORDER BY is_main DESC, pinned DESC, ordinal, created_at"
                : "SELECT * FROM harness_bot WHERE archived=FALSE ORDER BY is_main DESC, pinned DESC, ordinal, created_at";
        return jdbc.query(sql, BOT);
    }

    public Bot getBot(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot WHERE id=?", BOT, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "Bot 不存在");
        return rows.getFirst();
    }

    public Bot findMainBot() {
        var rows = jdbc.query("SELECT * FROM harness_bot WHERE is_main=TRUE AND archived=FALSE LIMIT 1", BOT);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Bot findBotByName(String name) {
        if (name == null || name.isBlank()) return null;
        var rows = jdbc.query(
                "SELECT * FROM harness_bot WHERE archived=FALSE AND LOWER(name)=LOWER(?) LIMIT 1", BOT, name.strip());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Bot findBotByChatSession(String sessionId) {
        var rows = jdbc.query("SELECT * FROM harness_bot WHERE chat_session_id=? LIMIT 1", BOT, sessionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Bot insertBot(
            String sectionId,
            String name,
            String roleSummary,
            String systemPrompt,
            boolean main,
            String shape,
            String color,
            boolean pinned,
            String workspaceId,
            String chatProfileId,
            String chatReasoningEffort,
            String taskProfileId,
            String taskReasoningEffort,
            String externalAgentId,
            String approvalMode,
            String chatSessionId) {
        String id = UUID.randomUUID().toString();
        OffsetDateTime time = now();
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(ordinal),-1) FROM harness_bot WHERE archived=FALSE", Integer.class);
        jdbc.update(
                """
                INSERT INTO harness_bot(
                    id,section_id,name,role_summary,system_prompt,is_main,shape,color,avatar_path,outfit_json,hidden,pinned,ordinal,
                    workspace_id,chat_profile_id,chat_reasoning_effort,task_profile_id,task_reasoning_effort,
                    external_agent_id,approval_mode,chat_session_id,last_seen_at,created_at,archived,revision,last_seq)
                VALUES (?,?,?,?,?,?,?,?,'',?,FALSE,?,?,?,?,?,?,?,?,?,?,?,?,FALSE,1,1)
                """,
                id,
                nullable(sectionId),
                name,
                str(roleSummary),
                str(systemPrompt),
                main,
                shape,
                color,
                main ? "[\"goldCrown\"]" : "[]",
                pinned,
                (max == null ? 0 : max + 1),
                nullable(workspaceId),
                nullable(chatProfileId),
                chatReasoningEffort,
                nullable(taskProfileId),
                taskReasoningEffort,
                str(externalAgentId),
                approvalMode,
                chatSessionId,
                time,
                time);
        attachChatSession(chatSessionId, id);
        return getBot(id);
    }

    public Bot updateBot(Bot updated) {
        int rows = jdbc.update(
                """
                UPDATE harness_bot
                SET section_id=?,name=?,role_summary=?,system_prompt=?,shape=?,color=?,avatar_path=?,outfit_json=?,hidden=?,pinned=?,ordinal=?,
                    workspace_id=?,chat_profile_id=?,chat_reasoning_effort=?,task_profile_id=?,task_reasoning_effort=?,
                    external_agent_id=?,approval_mode=?,revision=revision+1,last_seq=last_seq+1
                WHERE id=? AND revision=?
                """,
                nullable(updated.sectionId()),
                updated.name(),
                str(updated.roleSummary()),
                str(updated.systemPrompt()),
                updated.shape(),
                updated.color(),
                str(updated.avatarPath()),
                updated.outfitJson() == null || updated.outfitJson().isBlank() ? "[]" : updated.outfitJson(),
                updated.hidden(),
                updated.pinned(),
                updated.ordinal(),
                nullable(updated.workspaceId()),
                nullable(updated.chatProfileId()),
                updated.chatReasoningEffort(),
                nullable(updated.taskProfileId()),
                updated.taskReasoningEffort(),
                str(updated.externalAgentId()),
                updated.approvalMode(),
                updated.id(),
                updated.revision());
        if (rows == 0) throw new HarnessException("CONFLICT", "Bot 已更新，请刷新后重试");
        return getBot(updated.id());
    }

    public Bot updateBotAvatar(String id, String avatarPath) {
        jdbc.update(
                "UPDATE harness_bot SET avatar_path=?,revision=revision+1,last_seq=last_seq+1 WHERE id=?",
                str(avatarPath),
                id);
        return getBot(id);
    }

    public void archiveBot(String id) {
        Bot bot = getBot(id);
        if (bot.main()) throw new HarnessException("CONFLICT", "主 Bot 不能删除或归档");
        jdbc.update("UPDATE harness_bot SET archived=TRUE,revision=revision+1,last_seq=last_seq+1 WHERE id=?", id);
    }

    public void markSeen(String id) {
        jdbc.update("UPDATE harness_bot SET last_seen_at=?,last_seq=last_seq+1 WHERE id=?", now(), id);
    }

    public void markUnread(String id) {
        jdbc.update(
                "UPDATE harness_bot SET last_seen_at=?,last_seq=last_seq+1 WHERE id=?",
                OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC),
                id);
    }

    public int countUnreadEntries(String botId, Instant lastSeenAt) {
        Instant seen = lastSeenAt == null ? Instant.EPOCH : lastSeenAt;
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM harness_bot_entry
                WHERE bot_id=? AND deleted=FALSE AND kind IN ('ASSISTANT','TASK_RESULT') AND created_at > ?
                """,
                Integer.class,
                botId,
                OffsetDateTime.ofInstant(seen, ZoneOffset.UTC));
        return count == null ? 0 : count;
    }

    public void updateLayout(List<LayoutItem> items) {
        for (LayoutItem item : items) {
            jdbc.update(
                    "UPDATE harness_bot SET section_id=?,pinned=?,ordinal=?,last_seq=last_seq+1 WHERE id=?",
                    nullable(item.sectionId()),
                    item.pinned(),
                    item.ordinal(),
                    item.botId());
        }
    }

    public void bumpBotSeq(String botId) {
        BotStoreSupport.bumpBotSeq(jdbc, botId);
    }

    public void attachChatSession(String sessionId, String botId) {
        jdbc.update("UPDATE harness_session SET bot_id=? WHERE id=?", botId, sessionId);
    }

    public void attachTaskSession(String sessionId, String botId, String taskId) {
        BotStoreSupport.attachTaskSession(jdbc, sessionId, botId, taskId);
    }

    public boolean isBotSession(String sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_session WHERE id=? AND (bot_id IS NOT NULL OR bot_task_id IS NOT NULL)",
                Integer.class,
                sessionId);
        return count != null && count > 0;
    }

    public Entry entryByRequest(String botId, String requestId) {
        if (requestId == null || requestId.isBlank()) return null;
        var rows =
                jdbc.query("SELECT * FROM harness_bot_entry WHERE bot_id=? AND request_id=?", ENTRY, botId, requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Entry entryBySeq(String botId, long seq) {
        var rows = jdbc.query("SELECT * FROM harness_bot_entry WHERE bot_id=? AND seq=?", ENTRY, botId, seq);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Entry appendEntry(
            String botId,
            String requestId,
            String kind,
            String content,
            Long quoteSeq,
            String quotePreview,
            String attachmentsJson,
            String suggestionsJson,
            String taskId,
            String runId,
            String modelLabel,
            String fallbackFrom) {
        Long max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq),0) FROM harness_bot_entry WHERE bot_id=?", Long.class, botId);
        long nextSeq = (max == null ? 0L : max) + 1L;
        String id = UUID.randomUUID().toString();
        OffsetDateTime time = now();
        jdbc.update(
                """
                INSERT INTO harness_bot_entry(
                    bot_id,seq,id,request_id,kind,content,quote_seq,quote_preview,
                    attachments_json,suggestions_json,task_id,run_id,model_label,fallback_from,deleted,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,FALSE,?)
                """,
                botId,
                nextSeq,
                id,
                nullable(requestId),
                kind,
                str(content),
                quoteSeq,
                str(quotePreview),
                attachmentsJson == null || attachmentsJson.isBlank() ? "[]" : attachmentsJson,
                suggestionsJson == null || suggestionsJson.isBlank() ? "[]" : suggestionsJson,
                nullable(taskId),
                nullable(runId),
                str(modelLabel),
                str(fallbackFrom),
                time);
        bumpBotSeq(botId);
        return entryBySeq(botId, nextSeq);
    }

    /** Release the retry key only for a user message whose Run submission failed. */
    public void discardUnsubmitted(String botId,long seq) {
        jdbc.update("DELETE FROM harness_bot_entry WHERE bot_id=? AND seq=? AND kind='USER' AND run_id IS NULL",botId,seq);
        bumpBotSeq(botId);
    }

    public List<Entry> entries(String botId, int limit) {
        int capped = Math.max(1, Math.min(limit, 500));
        return jdbc.query(
                """
                SELECT * FROM (
                    SELECT * FROM harness_bot_entry
                    WHERE bot_id=? AND deleted=FALSE
                    ORDER BY seq DESC
                    LIMIT ?
                ) recent ORDER BY seq ASC
                """,
                ENTRY,
                botId,
                capped);
    }

    public List<Entry> entriesAfter(String botId, long afterSeq) {
        return jdbc.query(
                "SELECT * FROM harness_bot_entry WHERE bot_id=? AND deleted=FALSE AND seq>? ORDER BY seq ASC",
                ENTRY,
                botId,
                afterSeq);
    }

    public List<Entry> entriesAround(String botId, long centerSeq, int window) {
        long from = Math.max(1L, centerSeq - window);
        long to = centerSeq + window;
        return jdbc.query(
                "SELECT * FROM harness_bot_entry WHERE bot_id=? AND deleted=FALSE AND seq BETWEEN ? AND ? ORDER BY seq ASC",
                ENTRY,
                botId,
                from,
                to);
    }

    public List<Entry> searchEntries(String botId, String query, int limit) {
        String normalized = query == null ? "" : query.strip();
        if (normalized.isEmpty()) return List.of();
        String pattern =
                "%" + normalized.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.query(
                """
                SELECT * FROM harness_bot_entry
                WHERE bot_id=? AND deleted=FALSE AND LOWER(content) LIKE LOWER(?) ESCAPE '\\'
                ORDER BY seq DESC
                LIMIT ?
                """,
                ENTRY,
                botId,
                pattern,
                Math.max(1, Math.min(limit, 30)));
    }

    public void softDeleteEntries(String botId, List<Long> seqs) {
        if (seqs == null || seqs.isEmpty()) return;
        for (Long seq : seqs) {
            if (seq != null) {
                jdbc.update("UPDATE harness_bot_entry SET deleted=TRUE WHERE bot_id=? AND seq=?", botId, seq);
            }
        }
        bumpBotSeq(botId);
    }

    public void updateEntryAttachmentsJson(String botId, long seq, String attachmentsJson) {
        jdbc.update(
                "UPDATE harness_bot_entry SET attachments_json=? WHERE bot_id=? AND seq=?",
                attachmentsJson == null || attachmentsJson.isBlank() ? "[]" : attachmentsJson,
                botId,
                seq);
        bumpBotSeq(botId);
    }

    public void markAllSeen() {
        OffsetDateTime time = now();
        jdbc.update("UPDATE harness_bot SET last_seen_at=?, last_seq=last_seq+1 WHERE archived=FALSE", time);
    }

    public int countActiveTurns(String botId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_bot_entry WHERE bot_id=? AND deleted=FALSE AND kind='ASSISTANT'",
                Integer.class,
                botId);
        return count == null ? 0 : count;
    }

    public String lastPreview(String botId) {
        var rows = jdbc.query(
                """
                SELECT content FROM harness_bot_entry
                WHERE bot_id=? AND deleted=FALSE AND kind IN ('ASSISTANT','TASK_RESULT','USER')
                ORDER BY seq DESC LIMIT 1
                """,
                (rs, row) -> str(rs.getString("content")),
                botId);
        if (rows.isEmpty()) return "";
        String text = rows.getFirst().replaceAll("\\s+", " ").strip();
        return text.length() > 80 ? text.substring(0, 80) + "…" : text;
    }

    public long latestEntrySeq(String botId) {
        Long max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq),0) FROM harness_bot_entry WHERE bot_id=?", Long.class, botId);
        return max == null ? 0L : max;
    }

    public Summary summary(String botId) {
        var rows = jdbc.query("SELECT * FROM harness_bot_summary WHERE bot_id=?", SUMMARY, botId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Summary saveSummary(String botId, long throughSeq, String text) {
        OffsetDateTime time = now();
        int updated = jdbc.update(
                "UPDATE harness_bot_summary SET through_seq=?,summary_text=?,updated_at=? WHERE bot_id=?",
                throughSeq,
                str(text),
                time,
                botId);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO harness_bot_summary(bot_id,through_seq,summary_text,updated_at) VALUES (?,?,?,?)",
                    botId,
                    throughSeq,
                    str(text),
                    time);
        }
        return new Summary(botId, throughSeq, str(text), time.toInstant());
    }

    public List<Fact> facts(String scope, String botId) {
        if ("USER".equals(scope)) {
            return jdbc.query("SELECT * FROM harness_bot_fact WHERE scope='USER' ORDER BY created_at ASC", FACT);
        }
        return jdbc.query(
                "SELECT * FROM harness_bot_fact WHERE scope='BOT' AND bot_id=? ORDER BY created_at ASC", FACT, botId);
    }

    public Fact fact(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot_fact WHERE id=?", FACT, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "记忆不存在");
        return rows.getFirst();
    }

    public Fact addFact(String scope, String botId, String content, int maxPerScope) {
        String normalizedScope = "USER".equalsIgnoreCase(scope) ? "USER" : "BOT";
        String owner = "USER".equals(normalizedScope) ? "" : str(botId);
        String id = UUID.randomUUID().toString();
        OffsetDateTime time = now();
        jdbc.update(
                "INSERT INTO harness_bot_fact(id,scope,bot_id,content,created_at,updated_at) VALUES (?,?,?,?,?,?)",
                id,
                normalizedScope,
                owner,
                content,
                time,
                time);
        int cap = Math.max(5, Math.min(maxPerScope, 200));
        List<Fact> current = facts(normalizedScope, owner);
        if (current.size() > cap) {
            for (int i = 0; i < current.size() - cap; i++) {
                jdbc.update("DELETE FROM harness_bot_fact WHERE id=?", current.get(i).id());
            }
        }
        if (!owner.isBlank()) bumpBotSeq(owner);
        else jdbc.update("UPDATE harness_bot SET last_seq=last_seq+1 WHERE archived=FALSE");
        return fact(id);
    }

    public void deleteFact(String id) {
        Fact existing = fact(id);
        jdbc.update("DELETE FROM harness_bot_fact WHERE id=?", id);
        if (!existing.botId().isBlank()) bumpBotSeq(existing.botId());
        else jdbc.update("UPDATE harness_bot SET last_seq=last_seq+1 WHERE archived=FALSE");
    }

    public WebSearchSettings ensureWebSearchSettings() {
        var rows = jdbc.query("SELECT * FROM harness_bot_web_search_settings WHERE id='default'", WEB_SEARCH);
        if (!rows.isEmpty()) return rows.getFirst();
        OffsetDateTime time = now();
        jdbc.update(
                """
                INSERT INTO harness_bot_web_search_settings(
                    id,provider,endpoint_url,api_key_encrypted,fallback_free_enabled,max_results,timeout_seconds,revision,updated_at)
                VALUES ('default','DUCKDUCKGO','','',TRUE,6,15,1,?)
                """,
                time);
        return new WebSearchSettings("DUCKDUCKGO", "", "", true, 6, 15, 1, time.toInstant());
    }

    public WebSearchSettings saveWebSearchSettings(
            String provider,
            String endpointUrl,
            String apiKeyEncrypted,
            boolean fallbackFreeEnabled,
            int maxResults,
            int timeoutSeconds,
            long revision) {
        WebSearchSettings current = ensureWebSearchSettings();
        long expected = revision > 0 ? revision : current.revision();
        OffsetDateTime time = now();
        int updated = jdbc.update(
                """
                UPDATE harness_bot_web_search_settings
                SET provider=?,endpoint_url=?,api_key_encrypted=?,fallback_free_enabled=?,
                    max_results=?,timeout_seconds=?,revision=revision+1,updated_at=?
                WHERE id='default' AND revision=?
                """,
                provider,
                str(endpointUrl),
                str(apiKeyEncrypted),
                fallbackFreeEnabled,
                maxResults,
                timeoutSeconds,
                time,
                expected);
        if (updated == 0) throw new HarnessException("CONFLICT", "搜索设置已更新，请刷新后重试");
        return ensureWebSearchSettings();
    }

    public BotLimits ensureLimits() {
        var rows = jdbc.query("SELECT * FROM harness_bot_limits WHERE id='default'", LIMITS);
        if (!rows.isEmpty()) return rows.getFirst();
        OffsetDateTime time = now();
        jdbc.update(
                """
                INSERT INTO harness_bot_limits(
                    id,max_concurrent_tasks,task_timeout_minutes,command_timeout_seconds,model_silence_seconds,max_facts_per_scope,revision,updated_at)
                VALUES ('default',3,15,300,300,50,1,?)
                """,
                time);
        return new BotLimits(3, 15, 300, 300, 50, 1, time.toInstant());
    }

    public BotLimits saveLimits(
            int maxConcurrentTasks,
            int taskTimeoutMinutes,
            int commandTimeoutSeconds,
            int maxFactsPerScope,
            long revision) {
        return saveLimits(
                maxConcurrentTasks,
                taskTimeoutMinutes,
                commandTimeoutSeconds,
                ensureLimits().modelSilenceSeconds(),
                maxFactsPerScope,
                revision);
    }

    public BotLimits saveLimits(
            int maxConcurrentTasks,
            int taskTimeoutMinutes,
            int commandTimeoutSeconds,
            int modelSilenceSeconds,
            int maxFactsPerScope,
            long revision) {
        BotLimits current = ensureLimits();
        long expected = revision > 0 ? revision : current.revision();
        OffsetDateTime time = now();
        int updated = jdbc.update(
                """
                UPDATE harness_bot_limits
                SET max_concurrent_tasks=?,task_timeout_minutes=?,command_timeout_seconds=?,
                    model_silence_seconds=?,max_facts_per_scope=?,revision=revision+1,updated_at=?
                WHERE id='default' AND revision=?
                """,
                maxConcurrentTasks,
                taskTimeoutMinutes,
                commandTimeoutSeconds,
                modelSilenceSeconds,
                maxFactsPerScope,
                time,
                expected);
        if (updated == 0) throw new HarnessException("CONFLICT", "运行限制配置已更新，请刷新后重试");
        return ensureLimits();
    }

    public BotChange recordChange(
            String botId,
            long entrySeq,
            String toolName,
            String kind,
            String summary,
            String beforeText,
            String afterText) {
        String id = UUID.randomUUID().toString();
        OffsetDateTime time = now();
        jdbc.update(
                """
                INSERT INTO harness_bot_change(
                    id,bot_id,entry_seq,tool_name,kind,summary,before_text,after_text,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,
                id,
                botId,
                entrySeq,
                str(toolName),
                kind,
                str(summary).length() > 500 ? str(summary).substring(0, 500) : str(summary),
                str(beforeText),
                str(afterText),
                time);
        bumpBotSeq(botId);
        return new BotChange(
                id,
                botId,
                entrySeq,
                str(toolName),
                kind,
                str(summary),
                str(beforeText),
                str(afterText),
                time.toInstant());
    }

    public List<BotChange> changesForBot(String botId, int limit) {
        return jdbc.query(
                "SELECT * FROM harness_bot_change WHERE bot_id=? ORDER BY created_at DESC LIMIT ?",
                CHANGE,
                botId,
                Math.max(1, Math.min(limit, 100)));
    }

    // ---- Task & Approval delegation ----

    public Task createTask(
            String botId,
            String originBotId,
            String delegatedByEntryId,
            String routineId,
            String playbookId,
            String title,
            String instruction,
            String sessionId,
            String modelLabel,
            String fallbackFrom,
            boolean silentTargetChat) {
        return tasks.createTask(
                botId,
                originBotId,
                delegatedByEntryId,
                routineId,
                playbookId,
                title,
                instruction,
                sessionId,
                modelLabel,
                fallbackFrom,
                silentTargetChat);
    }

    public Task task(String id) {
        return tasks.task(id);
    }

    public Task taskBySession(String sessionId) {
        return tasks.taskBySession(sessionId);
    }

    public List<Task> tasksForBot(String botId, int limit) {
        return tasks.tasksForBot(botId, limit);
    }

    public List<Task> activeTasksForBot(String botId) {
        return tasks.activeTasksForBot(botId);
    }

    public List<Task> allActiveTasks() {
        return tasks.allActiveTasks();
    }

    public Task latestFailedTaskAfter(String botId, Instant after) {
        return tasks.latestFailedTaskAfter(botId, after);
    }

    public int countCompletedTasks(String botId) {
        return tasks.countCompletedTasks(botId);
    }

    public int countCompletedPlaybookTasks(String botId) {
        return tasks.countCompletedPlaybookTasks(botId);
    }

    public void updateTaskRun(String taskId, String runId, String status) {
        tasks.updateTaskRun(taskId, runId, status);
    }

    public void updateTaskStatusText(String taskId, String statusText) {
        tasks.updateTaskStatusText(taskId, statusText);
    }

    public int countRunningTasks() {
        return tasks.countRunningTasks();
    }

    public List<Task> queuedTasks() {
        return tasks.queuedTasks();
    }

    public void finishTask(String taskId, String status, String summary, String errorDetail) {
        tasks.finishTask(taskId, status, summary, errorDetail);
    }

    public void interruptActiveTasks() {
        tasks.interruptActiveTasks();
    }

    public List<PendingBotApproval> pendingApprovalsForBot(String botId) {
        return tasks.pendingApprovalsForBot(botId);
    }

    public List<PendingBotApproval> allPendingBotApprovals() {
        return tasks.allPendingBotApprovals();
    }

    public boolean isBotTaskCommand(String commandId) {
        return tasks.isBotTaskCommand(commandId);
    }

    // ---- Playbook & Routine delegation ----

    public List<Playbook> playbooks(String botId) {
        return workflows.playbooks(botId);
    }

    public Playbook playbook(String id) {
        return workflows.playbook(id);
    }

    public Playbook savePlaybook(
            String id, String botId, String name, String whenToUse, String steps, String notes, String sourceSkillId) {
        return workflows.savePlaybook(id, botId, name, whenToUse, steps, notes, sourceSkillId);
    }

    public void deletePlaybook(String id) {
        workflows.deletePlaybook(id);
    }

    public void incrementPlaybookUse(String id) {
        workflows.incrementPlaybookUse(id);
    }

    public List<Routine> routines(String botId) {
        return workflows.routines(botId);
    }

    public Routine routine(String id) {
        return workflows.routine(id);
    }

    public List<Routine> dueRoutines(Instant now) {
        return workflows.dueRoutines(now);
    }

    public Routine saveRoutine(Routine routine) {
        return workflows.saveRoutine(routine);
    }

    public void updateRoutineSchedule(String id, Instant nextRunAt) {
        workflows.updateRoutineSchedule(id, nextRunAt);
    }

    public void recordRoutineTrigger(String id, String taskId, String status, Instant ranAt) {
        workflows.recordRoutineTrigger(id, taskId, status, ranAt);
    }

    public void deleteRoutine(String id) {
        workflows.deleteRoutine(id);
    }

    public Routine updateRoutinePlaybook(String id, String playbookId) {
        return workflows.updateRoutinePlaybook(id, playbookId);
    }

    public boolean hasActiveTaskForRoutine(String routineId) {
        return workflows.hasActiveTaskForRoutine(routineId);
    }

    // ---- Files, MiniApps & Skills delegation ----

    public List<BotFile> files(String botId) {
        return assets.files(botId);
    }

    public void recordFile(String botId, String taskId, String relativePath, long sizeBytes) {
        assets.recordFile(botId, taskId, relativePath, sizeBytes);
    }

    public List<MiniApp> miniApps(String botId) {
        return assets.miniApps(botId);
    }

    public List<MiniApp> miniAppsByTask(String taskId) {
        return assets.miniAppsByTask(taskId);
    }

    public MiniApp miniApp(String appId) {
        return assets.miniApp(appId);
    }

    public int nextMiniAppVersion(String appId) {
        return assets.nextMiniAppVersion(appId);
    }

    public List<MiniAppVersion> miniAppVersions(String appId) {
        return assets.miniAppVersions(appId);
    }

    public MiniAppVersion miniAppVersion(String appId, int version) {
        return assets.miniAppVersion(appId, version);
    }

    public MiniApp upsertMiniApp(
            String appId,
            String botId,
            String name,
            String description,
            String htmlPath,
            String dataPath,
            String taskId) {
        return assets.upsertMiniApp(appId, botId, name, description, "", "", htmlPath, dataPath, taskId, "");
    }

    public MiniApp upsertMiniApp(
            String appId,
            String botId,
            String name,
            String description,
            String icon,
            String color,
            String htmlPath,
            String dataPath,
            String taskId,
            String changeSummary) {
        return assets.upsertMiniApp(
                appId, botId, name, description, icon, color, htmlPath, dataPath, taskId, changeSummary);
    }

    public MiniApp touchMiniAppData(String appId, String taskId) {
        return assets.touchMiniAppData(appId, taskId);
    }

    public void deleteMiniApp(String appId) {
        assets.deleteMiniApp(appId);
    }

    public List<BotSkill> skillsForBot(String botId) {
        return assets.skillsForBot(botId);
    }

    public List<BotSkill> allSkills() {
        return assets.allSkills();
    }

    public BotSkill requireSkill(String botId, String name) {
        return assets.requireSkill(botId, name);
    }

    public int countSkills(String botId) {
        return assets.countSkills(botId);
    }

    public BotSkill upsertSkill(
            String botId,
            String name,
            String description,
            String version,
            String sourceKind,
            String sourceRepo,
            String sourcePath,
            String sourceRef,
            int fileCount,
            String scriptsJson,
            long totalBytes,
            boolean userInvoked) {
        return assets.upsertSkill(
                botId,
                name,
                description,
                version,
                sourceKind,
                sourceRepo,
                sourcePath,
                sourceRef,
                fileCount,
                scriptsJson,
                totalBytes,
                userInvoked);
    }

    public void deleteSkills(String botId, List<String> names) {
        assets.deleteSkills(botId, names);
    }

    public void incrementSkillUse(String botId, String name) {
        assets.incrementSkillUse(botId, name);
    }

    /** Coalesced structural version across bots, tasks, skills and pending command approvals (decoupled from per-token streaming). */
    public String globalVersion() {
        Long botSeq = jdbc.queryForObject("SELECT COALESCE(SUM(last_seq),0) FROM harness_bot", Long.class);
        Long taskCount = jdbc.queryForObject("SELECT COUNT(*) FROM harness_bot_task", Long.class);
        Long pendingApprovals = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM harness_command c
                JOIN harness_run r ON r.id = c.run_id
                JOIN harness_bot_task t ON t.session_id = r.session_id
                WHERE c.status IN ('PENDING', 'REVIEWING') AND r.status = 'RUNNING'
                """,
                Long.class);
        Long factCount = jdbc.queryForObject("SELECT COUNT(*) FROM harness_bot_fact", Long.class);
        Long skillCount = jdbc.queryForObject("SELECT COUNT(*) FROM harness_bot_skill", Long.class);
        return (botSeq == null ? 0L : botSeq) + ":" + (taskCount == null ? 0L : taskCount) + ":"
                + (pendingApprovals == null ? 0L : pendingApprovals) + ":" + (factCount == null ? 0L : factCount)
                + ":" + (skillCount == null ? 0L : skillCount);
    }
}
