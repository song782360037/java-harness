package dev.javaharness.adapters.bot;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;

/** 包内共享的 JDBC 字段转换与序号递增辅助。 */
final class BotStoreSupport {
    private BotStoreSupport() {}

    static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    static Instant instant(OffsetDateTime value) {
        return value.toInstant();
    }

    static Instant optionalInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    static String str(String value) {
        return value == null ? "" : value;
    }

    static String nullable(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static void bumpBotSeq(JdbcTemplate jdbc, String botId) {
        jdbc.update("UPDATE harness_bot SET last_seq=last_seq+1 WHERE id=?", botId);
    }

    static void attachTaskSession(JdbcTemplate jdbc, String sessionId, String botId, String taskId) {
        jdbc.update("UPDATE harness_session SET bot_id=?,bot_task_id=? WHERE id=?", botId, taskId, sessionId);
    }
}
