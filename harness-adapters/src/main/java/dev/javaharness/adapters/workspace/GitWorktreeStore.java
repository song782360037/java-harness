package dev.javaharness.adapters.workspace;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** 会话级 Git Worktree 隔离记录的 JDBC 存储。 */
public final class GitWorktreeStore {
    public record SessionWorktree(
            String sessionId,
            String workspaceId,
            String repoRoot,
            String worktreePath,
            String branchName,
            String baseRef,
            Instant createdAt) {}

    private static final RowMapper<SessionWorktree> MAPPER = (rs, row) -> new SessionWorktree(
            rs.getString("session_id"),
            rs.getString("workspace_id"),
            rs.getString("repo_root"),
            rs.getString("worktree_path"),
            rs.getString("branch_name"),
            rs.getString("base_ref"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate jdbc;

    public GitWorktreeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SessionWorktree> find(String sessionId) {
        var rows = jdbc.query("SELECT * FROM harness_session_worktree WHERE session_id=?", MAPPER, sessionId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public List<SessionWorktree> list() {
        return jdbc.query("SELECT * FROM harness_session_worktree ORDER BY created_at DESC, session_id", MAPPER);
    }

    public void insert(SessionWorktree worktree) {
        jdbc.update(
                """
                INSERT INTO harness_session_worktree(session_id,workspace_id,repo_root,worktree_path,branch_name,base_ref,created_at)
                VALUES (?,?,?,?,?,?,?)
                """,
                worktree.sessionId(),
                worktree.workspaceId() == null ? "" : worktree.workspaceId(),
                worktree.repoRoot(),
                worktree.worktreePath(),
                worktree.branchName(),
                worktree.baseRef(),
                OffsetDateTime.ofInstant(worktree.createdAt(), ZoneOffset.UTC));
    }

    public void delete(String sessionId) {
        jdbc.update("DELETE FROM harness_session_worktree WHERE session_id=?", sessionId);
    }

    public boolean hasActiveRun(String sessionId) {
        String active = jdbc.queryForObject(
                "SELECT active_run_id FROM harness_session WHERE id=?", String.class, sessionId);
        return active != null;
    }

    public boolean hasPendingFileChanges(String sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_file_change c JOIN harness_run r ON r.id=c.run_id WHERE r.session_id=? AND c.status IN ('PENDING','APPLYING')",
                Integer.class,
                sessionId);
        return count != null && count > 0;
    }
}
