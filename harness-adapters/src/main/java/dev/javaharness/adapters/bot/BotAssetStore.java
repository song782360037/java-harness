package dev.javaharness.adapters.bot;

import static dev.javaharness.adapters.bot.BotStoreSupport.bumpBotSeq;
import static dev.javaharness.adapters.bot.BotStoreSupport.instant;
import static dev.javaharness.adapters.bot.BotStoreSupport.now;
import static dev.javaharness.adapters.bot.BotStoreSupport.nullable;
import static dev.javaharness.adapters.bot.BotStoreSupport.optionalInstant;
import static dev.javaharness.adapters.bot.BotStoreSupport.str;

import dev.javaharness.adapters.bot.BotStore.BotFile;
import dev.javaharness.adapters.bot.BotStore.BotSkill;
import dev.javaharness.adapters.bot.BotStore.MiniApp;
import dev.javaharness.adapters.bot.BotStore.MiniAppVersion;
import dev.javaharness.spi.HarnessException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Bot 资料库文件索引、互动小程序（含版本）与原生技能包的 JDBC 读写。 */
final class BotAssetStore {
    private static final RowMapper<BotSkill> SKILL = (rs, row) -> new BotSkill(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getString("name"),
            str(rs.getString("description")),
            str(rs.getString("version")),
            str(rs.getString("source_kind")),
            str(rs.getString("source_repo")),
            str(rs.getString("source_path")),
            str(rs.getString("source_ref")),
            rs.getInt("file_count"),
            str(rs.getString("scripts_json")).isBlank() ? "[]" : str(rs.getString("scripts_json")),
            rs.getLong("total_bytes"),
            rs.getBoolean("user_invoked"),
            rs.getInt("use_count"),
            optionalInstant(rs.getObject("last_used_at", OffsetDateTime.class)),
            instant(rs.getObject("installed_at", OffsetDateTime.class)));

    private static final RowMapper<BotFile> BOT_FILE = (rs, row) -> new BotFile(
            rs.getString("id"),
            rs.getString("bot_id"),
            str(rs.getString("task_id")),
            rs.getString("relative_path"),
            rs.getLong("size_bytes"),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<MiniApp> MINI_APP = (rs, row) -> new MiniApp(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getString("name"),
            str(rs.getString("description")),
            str(rs.getString("icon")).isBlank() ? "cube" : str(rs.getString("icon")),
            str(rs.getString("color")).isBlank() ? "#2d5d9c" : str(rs.getString("color")),
            rs.getInt("version"),
            rs.getString("html_path"),
            rs.getString("data_path"),
            str(rs.getString("last_task_id")),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private static final RowMapper<MiniAppVersion> MINI_APP_VERSION = (rs, row) -> new MiniAppVersion(
            rs.getString("id"),
            rs.getString("app_id"),
            rs.getInt("version"),
            str(rs.getString("change_summary")),
            rs.getString("html_path"),
            str(rs.getString("task_id")),
            instant(rs.getObject("created_at", OffsetDateTime.class)));

    private final JdbcTemplate jdbc;

    BotAssetStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<BotFile> files(String botId) {
        return jdbc.query("SELECT * FROM harness_bot_file WHERE bot_id=? ORDER BY updated_at DESC", BOT_FILE, botId);
    }

    void recordFile(String botId, String taskId, String relativePath, long sizeBytes) {
        OffsetDateTime time = now();
        int updated = jdbc.update(
                "UPDATE harness_bot_file SET task_id=?,size_bytes=?,updated_at=? WHERE bot_id=? AND relative_path=?",
                nullable(taskId),
                sizeBytes,
                time,
                botId,
                relativePath);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO harness_bot_file(id,bot_id,task_id,relative_path,size_bytes,updated_at) VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    botId,
                    nullable(taskId),
                    relativePath,
                    sizeBytes,
                    time);
        }
        bumpBotSeq(jdbc, botId);
    }

    List<MiniApp> miniApps(String botId) {
        return jdbc.query(
                "SELECT * FROM harness_bot_mini_app WHERE bot_id=? ORDER BY updated_at DESC", MINI_APP, botId);
    }

    List<MiniApp> miniAppsByTask(String taskId) {
        if (taskId == null || taskId.isBlank()) return List.of();
        return jdbc.query(
                "SELECT * FROM harness_bot_mini_app WHERE last_task_id=? ORDER BY updated_at ASC", MINI_APP, taskId);
    }

    MiniApp miniApp(String appId) {
        var rows = jdbc.query("SELECT * FROM harness_bot_mini_app WHERE id=?", MINI_APP, appId);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "小程序不存在");
        return rows.getFirst();
    }

    int nextMiniAppVersion(String appId) {
        if (appId == null || appId.isBlank()) return 1;
        var rows = jdbc.query("SELECT version FROM harness_bot_mini_app WHERE id=?", (rs, row) -> rs.getInt(1), appId);
        return rows.isEmpty() ? 1 : rows.getFirst() + 1;
    }

    List<MiniAppVersion> miniAppVersions(String appId) {
        return jdbc.query(
                "SELECT * FROM harness_bot_mini_app_version WHERE app_id=? ORDER BY version ASC",
                MINI_APP_VERSION,
                appId);
    }

    MiniAppVersion miniAppVersion(String appId, int version) {
        var rows = jdbc.query(
                "SELECT * FROM harness_bot_mini_app_version WHERE app_id=? AND version=?",
                MINI_APP_VERSION,
                appId,
                version);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "小程序版本 v" + version + " 不存在");
        return rows.getFirst();
    }

    MiniApp upsertMiniApp(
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
        OffsetDateTime time = now();
        var existingRows = appId == null || appId.isBlank()
                ? List.<MiniApp>of()
                : jdbc.query("SELECT * FROM harness_bot_mini_app WHERE id=?", MINI_APP, appId);
        if (existingRows.isEmpty()) {
            String id = (appId == null || appId.isBlank()) ? UUID.randomUUID().toString() : appId;
            String cleanIcon = (icon == null || icon.isBlank()) ? "cube" : icon.strip();
            String cleanColor = (color == null || color.isBlank()) ? "#2d5d9c" : color.strip();
            String summary = (changeSummary == null || changeSummary.isBlank()) ? "初始版本" : changeSummary.strip();
            jdbc.update(
                    """
                    INSERT INTO harness_bot_mini_app(
                        id,bot_id,name,description,icon,color,version,html_path,data_path,last_task_id,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,1,?,?,?,?,?)
                    """,
                    id,
                    botId,
                    name,
                    str(description),
                    cleanIcon,
                    cleanColor,
                    htmlPath,
                    dataPath,
                    nullable(taskId),
                    time,
                    time);
            jdbc.update(
                    """
                    INSERT INTO harness_bot_mini_app_version(
                        id,app_id,version,change_summary,html_path,task_id,created_at)
                    VALUES (?,?,1,?,?,?,?)
                    """,
                    UUID.randomUUID().toString(),
                    id,
                    summary,
                    htmlPath,
                    nullable(taskId),
                    time);
            bumpBotSeq(jdbc, botId);
            return miniApp(id);
        }
        MiniApp existing = existingRows.getFirst();
        int nextVersion = existing.version() + 1;
        String cleanIcon = (icon == null || icon.isBlank()) ? existing.icon() : icon.strip();
        String cleanColor = (color == null || color.isBlank()) ? existing.color() : color.strip();
        String summary = (changeSummary == null || changeSummary.isBlank())
                ? "更新至 v" + nextVersion
                : changeSummary.strip();
        jdbc.update(
                """
                UPDATE harness_bot_mini_app
                SET name=?,description=?,icon=?,color=?,version=?,html_path=?,data_path=?,last_task_id=?,updated_at=?
                WHERE id=?
                """,
                name,
                str(description),
                cleanIcon,
                cleanColor,
                nextVersion,
                htmlPath,
                dataPath,
                nullable(taskId),
                time,
                existing.id());
        jdbc.update(
                """
                INSERT INTO harness_bot_mini_app_version(
                    id,app_id,version,change_summary,html_path,task_id,created_at)
                VALUES (?,?,?,?,?,?,?)
                """,
                UUID.randomUUID().toString(),
                existing.id(),
                nextVersion,
                summary,
                htmlPath,
                nullable(taskId),
                time);
        bumpBotSeq(jdbc, existing.botId());
        return miniApp(existing.id());
    }

    MiniApp touchMiniAppData(String appId, String taskId) {
        MiniApp existing = miniApp(appId);
        OffsetDateTime time = now();
        jdbc.update(
                "UPDATE harness_bot_mini_app SET last_task_id=?,updated_at=? WHERE id=?",
                nullable(taskId == null || taskId.isBlank() ? existing.lastTaskId() : taskId),
                time,
                appId);
        bumpBotSeq(jdbc, existing.botId());
        return miniApp(appId);
    }

    void deleteMiniApp(String appId) {
        MiniApp existing = miniApp(appId);
        jdbc.update("DELETE FROM harness_bot_mini_app WHERE id=?", appId);
        bumpBotSeq(jdbc, existing.botId());
    }

    List<BotSkill> skillsForBot(String botId) {
        return jdbc.query(
                "SELECT * FROM harness_bot_skill WHERE bot_id=? ORDER BY installed_at DESC, name ASC", SKILL, botId);
    }

    List<BotSkill> allSkills() {
        return jdbc.query(
                """
                SELECT s.* FROM harness_bot_skill s
                JOIN harness_bot b ON b.id = s.bot_id
                WHERE b.archived = FALSE
                ORDER BY s.installed_at DESC, s.name ASC
                """,
                SKILL);
    }

    BotSkill requireSkill(String botId, String name) {
        var rows = jdbc.query("SELECT * FROM harness_bot_skill WHERE bot_id=? AND name=?", SKILL, botId, name);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "技能不存在：" + name);
        return rows.getFirst();
    }

    int countSkills(String botId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_bot_skill WHERE bot_id=?", Integer.class, botId);
        return count == null ? 0 : count;
    }

    BotSkill upsertSkill(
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
        OffsetDateTime time = now();
        int updated = jdbc.update(
                """
                UPDATE harness_bot_skill
                SET description=?,version=?,source_kind=?,source_repo=?,source_path=?,source_ref=?,
                    file_count=?,scripts_json=?,total_bytes=?,user_invoked=?,installed_at=?
                WHERE bot_id=? AND name=?
                """,
                str(description),
                str(version),
                str(sourceKind),
                str(sourceRepo),
                str(sourcePath),
                str(sourceRef),
                fileCount,
                scriptsJson == null || scriptsJson.isBlank() ? "[]" : scriptsJson,
                totalBytes,
                userInvoked,
                time,
                botId,
                name);
        if (updated == 0) {
            jdbc.update(
                    """
                    INSERT INTO harness_bot_skill(
                        id,bot_id,name,description,version,source_kind,source_repo,source_path,source_ref,
                        file_count,scripts_json,total_bytes,user_invoked,use_count,last_used_at,installed_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,0,NULL,?)
                    """,
                    UUID.randomUUID().toString(),
                    botId,
                    name,
                    str(description),
                    str(version),
                    str(sourceKind),
                    str(sourceRepo),
                    str(sourcePath),
                    str(sourceRef),
                    fileCount,
                    scriptsJson == null || scriptsJson.isBlank() ? "[]" : scriptsJson,
                    totalBytes,
                    userInvoked,
                    time);
        }
        bumpBotSeq(jdbc, botId);
        return requireSkill(botId, name);
    }

    void deleteSkills(String botId, List<String> names) {
        if (names == null || names.isEmpty()) return;
        for (String name : names) {
            jdbc.update("DELETE FROM harness_bot_skill WHERE bot_id=? AND name=?", botId, name);
        }
        bumpBotSeq(jdbc, botId);
    }

    void incrementSkillUse(String botId, String name) {
        jdbc.update(
                "UPDATE harness_bot_skill SET use_count=use_count+1, last_used_at=? WHERE bot_id=? AND name=?",
                now(),
                botId,
                name);
        bumpBotSeq(jdbc, botId);
    }
}
