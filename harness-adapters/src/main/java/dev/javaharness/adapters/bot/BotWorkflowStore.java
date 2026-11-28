package dev.javaharness.adapters.bot;

import static dev.javaharness.adapters.bot.BotStoreSupport.bumpBotSeq;
import static dev.javaharness.adapters.bot.BotStoreSupport.instant;
import static dev.javaharness.adapters.bot.BotStoreSupport.now;
import static dev.javaharness.adapters.bot.BotStoreSupport.nullable;
import static dev.javaharness.adapters.bot.BotStoreSupport.optionalInstant;
import static dev.javaharness.adapters.bot.BotStoreSupport.str;

import dev.javaharness.adapters.bot.BotStore.Playbook;
import dev.javaharness.adapters.bot.BotStore.Routine;
import dev.javaharness.spi.HarnessException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Bot 做法（Playbook）与例行定时任务（Routine）的 JDBC 读写。 */
final class BotWorkflowStore {
    private static final RowMapper<Playbook> PLAYBOOK = (rs, row) -> new Playbook(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getString("name"),
            str(rs.getString("when_to_use")),
            str(rs.getString("steps")),
            str(rs.getString("notes")),
            str(rs.getString("source_skill_id")),
            rs.getInt("use_count"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)),
            rs.getLong("revision"));

    private static final RowMapper<Routine> ROUTINE = (rs, row) -> new Routine(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getString("name"),
            str(rs.getString("instruction")),
            str(rs.getString("playbook_id")),
            str(rs.getString("model_profile_id")),
            rs.getString("reasoning_effort"),
            rs.getString("schedule_kind"),
            str(rs.getString("schedule_time")),
            rs.getInt("schedule_weekday"),
            str(rs.getString("cron")),
            str(rs.getString("timezone")),
            rs.getBoolean("enabled"),
            optionalInstant(rs.getObject("next_run_at", OffsetDateTime.class)),
            optionalInstant(rs.getObject("last_run_at", OffsetDateTime.class)),
            str(rs.getString("last_task_id")),
            str(rs.getString("last_status")),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            rs.getLong("revision"));

    private final JdbcTemplate jdbc;

    BotWorkflowStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Playbook> playbooks(String botId) {
        return jdbc.query(
                "SELECT * FROM harness_bot_playbook WHERE bot_id=? ORDER BY created_at DESC", PLAYBOOK, botId);
    }

    Playbook playbook(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot_playbook WHERE id=?", PLAYBOOK, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "做法不存在");
        return rows.getFirst();
    }

    Playbook savePlaybook(
            String id, String botId, String name, String whenToUse, String steps, String notes, String sourceSkillId) {
        OffsetDateTime time = now();
        if (id == null || id.isBlank()) {
            String newId = UUID.randomUUID().toString();
            jdbc.update(
                    """
                    INSERT INTO harness_bot_playbook(
                        id,bot_id,name,when_to_use,steps,notes,source_skill_id,use_count,created_at,updated_at,revision)
                    VALUES (?,?,?,?,?,?,?,0,?,?,1)
                    """,
                    newId,
                    botId,
                    name,
                    str(whenToUse),
                    str(steps),
                    str(notes),
                    str(sourceSkillId),
                    time,
                    time);
            bumpBotSeq(jdbc, botId);
            return playbook(newId);
        }
        Playbook existing = playbook(id);
        jdbc.update(
                """
                UPDATE harness_bot_playbook
                SET name=?,when_to_use=?,steps=?,notes=?,updated_at=?,revision=revision+1
                WHERE id=?
                """,
                name,
                str(whenToUse),
                str(steps),
                str(notes),
                time,
                id);
        bumpBotSeq(jdbc, existing.botId());
        return playbook(id);
    }

    void deletePlaybook(String id) {
        Playbook existing = playbook(id);
        jdbc.update("DELETE FROM harness_bot_playbook WHERE id=?", id);
        bumpBotSeq(jdbc, existing.botId());
    }

    void incrementPlaybookUse(String id) {
        if (id == null || id.isBlank()) return;
        jdbc.update("UPDATE harness_bot_playbook SET use_count=use_count+1 WHERE id=?", id);
    }

    List<Routine> routines(String botId) {
        return jdbc.query("SELECT * FROM harness_bot_routine WHERE bot_id=? ORDER BY created_at DESC", ROUTINE, botId);
    }

    Routine routine(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot_routine WHERE id=?", ROUTINE, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "例行任务不存在");
        return rows.getFirst();
    }

    List<Routine> dueRoutines(Instant now) {
        return jdbc.query(
                """
                SELECT r.* FROM harness_bot_routine r
                JOIN harness_bot b ON b.id = r.bot_id
                WHERE r.enabled=TRUE AND b.archived=FALSE
                  AND r.next_run_at IS NOT NULL AND r.next_run_at <= ?
                ORDER BY r.next_run_at ASC
                """,
                ROUTINE,
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
    }

    Routine saveRoutine(Routine routine) {
        OffsetDateTime time = now();
        OffsetDateTime next =
                routine.nextRunAt() == null ? null : OffsetDateTime.ofInstant(routine.nextRunAt(), ZoneOffset.UTC);
        if (routine.id() == null || routine.id().isBlank()) {
            String id = UUID.randomUUID().toString();
            jdbc.update(
                    """
                    INSERT INTO harness_bot_routine(
                        id,bot_id,name,instruction,playbook_id,model_profile_id,reasoning_effort,
                        schedule_kind,schedule_time,schedule_weekday,cron,timezone,enabled,
                        next_run_at,last_run_at,last_task_id,last_status,created_at,revision)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,NULL,'',?,1)
                    """,
                    id,
                    routine.botId(),
                    routine.name(),
                    str(routine.instruction()),
                    nullable(routine.playbookId()),
                    nullable(routine.modelProfileId()),
                    routine.reasoningEffort(),
                    routine.scheduleKind(),
                    str(routine.scheduleTime()),
                    routine.scheduleWeekday(),
                    str(routine.cron()),
                    str(routine.timezone()),
                    routine.enabled(),
                    next,
                    time);
            bumpBotSeq(jdbc, routine.botId());
            return routine(id);
        }
        Routine existing = routine(routine.id());
        int rows = jdbc.update(
                """
                UPDATE harness_bot_routine
                SET name=?,instruction=?,playbook_id=?,model_profile_id=?,reasoning_effort=?,
                    schedule_kind=?,schedule_time=?,schedule_weekday=?,cron=?,timezone=?,
                    enabled=?,next_run_at=?,revision=revision+1
                WHERE id=? AND revision=?
                """,
                routine.name(),
                str(routine.instruction()),
                nullable(routine.playbookId()),
                nullable(routine.modelProfileId()),
                routine.reasoningEffort(),
                routine.scheduleKind(),
                str(routine.scheduleTime()),
                routine.scheduleWeekday(),
                str(routine.cron()),
                str(routine.timezone()),
                routine.enabled(),
                next,
                routine.id(),
                routine.revision() > 0 ? routine.revision() : existing.revision());
        if (rows == 0) throw new HarnessException("CONFLICT", "例行任务已更新，请刷新后重试");
        bumpBotSeq(jdbc, existing.botId());
        return routine(routine.id());
    }

    void updateRoutineSchedule(String id, Instant nextRunAt) {
        OffsetDateTime next = nextRunAt == null ? null : OffsetDateTime.ofInstant(nextRunAt, ZoneOffset.UTC);
        jdbc.update("UPDATE harness_bot_routine SET next_run_at=? WHERE id=?", next, id);
    }

    void recordRoutineTrigger(String id, String taskId, String status, Instant ranAt) {
        Routine existing = routine(id);
        jdbc.update(
                "UPDATE harness_bot_routine SET last_run_at=?,last_task_id=?,last_status=? WHERE id=?",
                OffsetDateTime.ofInstant(ranAt, ZoneOffset.UTC),
                nullable(taskId),
                str(status),
                id);
        bumpBotSeq(jdbc, existing.botId());
    }

    void deleteRoutine(String id) {
        Routine existing = routine(id);
        jdbc.update("DELETE FROM harness_bot_routine WHERE id=?", id);
        bumpBotSeq(jdbc, existing.botId());
    }

    Routine updateRoutinePlaybook(String id, String playbookId) {
        Routine existing = routine(id);
        jdbc.update(
                "UPDATE harness_bot_routine SET playbook_id=?,revision=revision+1 WHERE id=?",
                nullable(playbookId),
                id);
        bumpBotSeq(jdbc, existing.botId());
        return routine(id);
    }

    boolean hasActiveTaskForRoutine(String routineId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_bot_task WHERE routine_id=? AND status IN ('QUEUED','RUNNING')",
                Integer.class,
                routineId);
        return count != null && count > 0;
    }
}
