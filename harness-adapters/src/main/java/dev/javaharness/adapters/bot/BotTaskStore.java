package dev.javaharness.adapters.bot;

import static dev.javaharness.adapters.bot.BotStoreSupport.attachTaskSession;
import static dev.javaharness.adapters.bot.BotStoreSupport.bumpBotSeq;
import static dev.javaharness.adapters.bot.BotStoreSupport.instant;
import static dev.javaharness.adapters.bot.BotStoreSupport.now;
import static dev.javaharness.adapters.bot.BotStoreSupport.nullable;
import static dev.javaharness.adapters.bot.BotStoreSupport.optionalInstant;
import static dev.javaharness.adapters.bot.BotStoreSupport.str;

import dev.javaharness.adapters.bot.BotStore.PendingBotApproval;
import dev.javaharness.adapters.bot.BotStore.Task;
import dev.javaharness.spi.HarnessException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Bot 后台任务与待审批命令的 JDBC 读写。 */
final class BotTaskStore {
    private static final RowMapper<Task> TASK = (rs, row) -> new Task(
            rs.getString("id"),
            rs.getString("bot_id"),
            rs.getString("origin_bot_id"),
            str(rs.getString("delegated_by_entry_id")),
            str(rs.getString("routine_id")),
            str(rs.getString("playbook_id")),
            str(rs.getString("title")),
            str(rs.getString("instruction")),
            rs.getString("session_id"),
            str(rs.getString("run_id")),
            rs.getString("status"),
            str(rs.getString("status_text")),
            str(rs.getString("summary")),
            str(rs.getString("error_detail")),
            str(rs.getString("model_label")),
            str(rs.getString("fallback_from")),
            rs.getBoolean("silent_target_chat"),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)),
            optionalInstant(rs.getObject("finished_at", OffsetDateTime.class)));

    private static final RowMapper<PendingBotApproval> PENDING_APPROVAL = (rs, row) -> new PendingBotApproval(
            rs.getString("id"),
            rs.getString("run_id"),
            rs.getString("session_id"),
            rs.getString("bot_id"),
            rs.getString("origin_bot_id"),
            rs.getString("task_id"),
            str(rs.getString("title")),
            str(rs.getString("command_text")),
            str(rs.getString("directory")),
            str(rs.getString("purpose")),
            rs.getString("status"),
            instant(rs.getObject("created_at", OffsetDateTime.class)));

    private final JdbcTemplate jdbc;

    BotTaskStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Task createTask(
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
        String id = UUID.randomUUID().toString();
        OffsetDateTime time = now();
        jdbc.update(
                """
                INSERT INTO harness_bot_task(
                    id,bot_id,origin_bot_id,delegated_by_entry_id,routine_id,playbook_id,
                    title,instruction,session_id,run_id,status,summary,error_detail,
                    model_label,fallback_from,silent_target_chat,created_at,updated_at,finished_at)
                VALUES (?,?,?,?,?,?,?,?,?,NULL,'QUEUED','','',?,?,?,?,?,NULL)
                """,
                id,
                botId,
                originBotId,
                nullable(delegatedByEntryId),
                nullable(routineId),
                nullable(playbookId),
                title,
                str(instruction),
                sessionId,
                str(modelLabel),
                str(fallbackFrom),
                silentTargetChat,
                time,
                time);
        attachTaskSession(jdbc, sessionId, botId, id);
        bumpBotSeq(jdbc, botId);
        if (!botId.equals(originBotId)) bumpBotSeq(jdbc, originBotId);
        return task(id);
    }

    Task task(String id) {
        var rows = jdbc.query("SELECT * FROM harness_bot_task WHERE id=?", TASK, id);
        if (rows.isEmpty()) throw new HarnessException("NOT_FOUND", "后台任务不存在");
        return rows.getFirst();
    }

    Task taskBySession(String sessionId) {
        var rows = jdbc.query("SELECT * FROM harness_bot_task WHERE session_id=? LIMIT 1", TASK, sessionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    List<Task> tasksForBot(String botId, int limit) {
        return jdbc.query(
                """
                SELECT * FROM harness_bot_task
                WHERE bot_id=? OR origin_bot_id=?
                ORDER BY created_at DESC LIMIT ?
                """,
                TASK,
                botId,
                botId,
                Math.max(1, Math.min(limit, 100)));
    }

    List<Task> activeTasksForBot(String botId) {
        return jdbc.query(
                """
                SELECT * FROM harness_bot_task
                WHERE bot_id=? AND status IN ('QUEUED','RUNNING')
                ORDER BY created_at ASC
                """,
                TASK,
                botId);
    }

    List<Task> allActiveTasks() {
        return jdbc.query(
                "SELECT * FROM harness_bot_task WHERE status IN ('QUEUED','RUNNING') ORDER BY created_at ASC", TASK);
    }

    Task latestFailedTaskAfter(String botId, Instant after) {
        var rows = jdbc.query(
                """
                SELECT * FROM harness_bot_task
                WHERE bot_id=? AND status IN ('FAILED','INTERRUPTED') AND finished_at IS NOT NULL AND finished_at > ?
                ORDER BY finished_at DESC LIMIT 1
                """,
                TASK,
                botId,
                OffsetDateTime.ofInstant(after, ZoneOffset.UTC));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    int countCompletedTasks(String botId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_bot_task WHERE bot_id=? AND status='COMPLETED'", Integer.class, botId);
        return count == null ? 0 : count;
    }

    int countCompletedPlaybookTasks(String botId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_bot_task WHERE bot_id=? AND status='COMPLETED' AND playbook_id IS NOT NULL",
                Integer.class,
                botId);
        return count == null ? 0 : count;
    }

    void updateTaskRun(String taskId, String runId, String status) {
        Task existing = task(taskId);
        jdbc.update(
                "UPDATE harness_bot_task SET run_id=?,status=?,updated_at=? WHERE id=?",
                nullable(runId),
                status,
                now(),
                taskId);
        bumpBotSeq(jdbc, existing.botId());
        if (!existing.botId().equals(existing.originBotId())) bumpBotSeq(jdbc, existing.originBotId());
    }

    void updateTaskStatusText(String taskId, String statusText) {
        Task existing = task(taskId);
        String clean = str(statusText);
        if (clean.length() > 120) clean = clean.substring(0, 120);
        jdbc.update("UPDATE harness_bot_task SET status_text=?,updated_at=? WHERE id=?", clean, now(), taskId);
        bumpBotSeq(jdbc, existing.botId());
        if (!existing.botId().equals(existing.originBotId())) bumpBotSeq(jdbc, existing.originBotId());
    }

    int countRunningTasks() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM harness_bot_task WHERE status='RUNNING'", Integer.class);
        return count == null ? 0 : count;
    }

    List<Task> queuedTasks() {
        return jdbc.query("SELECT * FROM harness_bot_task WHERE status='QUEUED' ORDER BY created_at ASC", TASK);
    }

    void finishTask(String taskId, String status, String summary, String errorDetail) {
        Task existing = task(taskId);
        OffsetDateTime time = now();
        jdbc.update(
                """
                UPDATE harness_bot_task
                SET status=?,summary=?,error_detail=?,updated_at=?,finished_at=?
                WHERE id=?
                """,
                status,
                str(summary),
                str(errorDetail),
                time,
                time,
                taskId);
        bumpBotSeq(jdbc, existing.botId());
        if (!existing.botId().equals(existing.originBotId())) bumpBotSeq(jdbc, existing.originBotId());
    }

    void interruptActiveTasks() {
        OffsetDateTime time = now();
        jdbc.update(
                """
                UPDATE harness_bot_task
                SET status='INTERRUPTED',error_detail='服务重启，后台任务已中断',updated_at=?,finished_at=?
                WHERE status IN ('QUEUED','RUNNING')
                """,
                time,
                time);
    }

    List<PendingBotApproval> pendingApprovalsForBot(String botId) {
        return jdbc.query(
                """
                SELECT c.id, c.run_id, r.session_id, t.bot_id, t.origin_bot_id, t.id AS task_id,
                       t.title, c.command_text, c.directory, c.purpose, c.status, c.created_at
                FROM harness_command c
                JOIN harness_run r ON r.id = c.run_id
                JOIN harness_bot_task t ON t.session_id = r.session_id
                WHERE (t.bot_id = ? OR t.origin_bot_id = ?)
                  AND c.status IN ('PENDING', 'REVIEWING')
                  AND r.status = 'RUNNING'
                ORDER BY c.created_at ASC
                """,
                PENDING_APPROVAL,
                botId,
                botId);
    }

    List<PendingBotApproval> allPendingBotApprovals() {
        return jdbc.query(
                """
                SELECT c.id, c.run_id, r.session_id, t.bot_id, t.origin_bot_id, t.id AS task_id,
                       t.title, c.command_text, c.directory, c.purpose, c.status, c.created_at
                FROM harness_command c
                JOIN harness_run r ON r.id = c.run_id
                JOIN harness_bot_task t ON t.session_id = r.session_id
                WHERE c.status IN ('PENDING', 'REVIEWING')
                  AND r.status = 'RUNNING'
                ORDER BY c.created_at ASC
                """,
                PENDING_APPROVAL);
    }

    boolean isBotTaskCommand(String commandId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM harness_command c
                JOIN harness_run r ON r.id = c.run_id
                JOIN harness_bot_task t ON t.session_id = r.session_id
                WHERE c.id = ?
                """,
                Integer.class,
                commandId);
        return count != null && count > 0;
    }
}
