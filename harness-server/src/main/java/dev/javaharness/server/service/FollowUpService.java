package dev.javaharness.server.service;

import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunInput;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.SessionStore;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One active run per session. Guidance belongs to that run, queued prompts wait for successful settlement. */
@Service
public final class FollowUpService {
    public record Item(
            String requestId, String runId, String prompt, String mode, String status, long revision, long position) {}

    public record Add(String requestId, String runId, String prompt, String mode) {}

    public record Change(String action, Long revision, String prompt) {}

    private static final RowMapper<Item> ITEM = (rs, n) -> new Item(
            rs.getString("request_id"),
            rs.getString("run_id"),
            rs.getString("prompt"),
            rs.getString("kind"),
            rs.getString("state"),
            rs.getLong("revision"),
            rs.getLong("position_no"));
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SessionStore store;
    private final AgentEngine engine;
    private final FileChangeService files;

    public FollowUpService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            SessionStore store,
            AgentEngine engine,
            FileChangeService files) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.store = store;
        this.engine = engine;
        this.files = files;
    }

    /** Keep delivered corrections visible with their original turn. */
    public List<Item> list(String session) {
        synchronized (store) {
            return jdbc.query(
                    "SELECT * FROM harness_follow_up WHERE session_id=? AND state IN ('PENDING','DELIVERED','PAUSED') ORDER BY position_no",
                    ITEM,
                    session);
        }
    }

    /** Reject stale tabs, foreign runs and prompts that would be silently truncated. */
    public List<Item> add(String session, Add input) {
        validate(input.prompt());
        if (input.requestId() == null
                || !input.requestId().matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
                || input.runId() == null
                || !("STEER".equals(input.mode()) || "QUEUE".equals(input.mode())))
            throw new HarnessException("INVALID", "补充消息的目标或类型无效");
        synchronized (store) {
            return tx.execute(status -> {
                var prior = jdbc.query(
                        "SELECT * FROM harness_follow_up WHERE session_id=? AND request_id=?",
                        ITEM,
                        session,
                        input.requestId());
                if (!prior.isEmpty()) {
                    Item item = prior.getFirst();
                    if (!item.runId().equals(input.runId())
                            || !item.prompt().equals(input.prompt())
                            || !item.mode().equals(input.mode())) throw conflict();
                    return list(session);
                }
                Run run = source(session, input.runId());
                if (run.status() != RunStatus.RUNNING && run.status() != RunStatus.QUEUED)
                    throw new HarnessException("CONFLICT", "任务已结束或正在停止，消息未发送");
                if (jdbc.queryForObject(
                                "SELECT COUNT(*) FROM harness_run WHERE session_id=? AND request_id=?",
                                Integer.class,
                                session,
                                input.requestId())
                        != 0) throw conflict();
                long pos = jdbc.queryForObject(
                        "SELECT COALESCE(MAX(position_no),0)+1 FROM harness_follow_up WHERE session_id=?",
                        Long.class,
                        session);
                jdbc.update(
                        "INSERT INTO harness_follow_up(session_id,request_id,run_id,wait_for,kind,prompt,state,position_no) VALUES(?,?,?,?,?,?,'PENDING',?)",
                        session,
                        input.requestId(),
                        run.id(),
                        run.id(),
                        input.mode(),
                        input.prompt(),
                        pos);
                store.followUpsUpdated(run.id());
                return list(session);
            });
        }
    }

    /** An edit or reorder must still refer to the version shown in the composer. */
    public List<Item> change(String session, String id, Change change) {
        if (change.action() == null || change.revision() == null) throw new HarnessException("INVALID", "缺少操作或版本");
        // Same lock order as engine.submit. A worker must not start inside an uncommitted transaction.
        synchronized (engine) {
            synchronized (store) {
                var items = list(session);
                Item item = items.stream()
                        .filter(row -> row.requestId().equals(id))
                        .findFirst()
                        .orElseThrow(FollowUpService::conflict);
                if (item.revision() != change.revision()
                        || "DELIVERED".equals(item.status())
                        || "STEER".equals(item.mode()) && "PENDING".equals(item.status())) throw conflict();
                if ("SEND".equals(change.action())) {
                    if (!"PAUSED".equals(item.status())) throw conflict();
                    dispatch(session, item);
                } else {
                    tx.executeWithoutResult(status -> {
                        switch (change.action()) {
                            case "EDIT" -> {
                                validate(change.prompt());
                                jdbc.update(
                                        "UPDATE harness_follow_up SET prompt=?,revision=revision+1 WHERE session_id=? AND request_id=?",
                                        change.prompt(),
                                        session,
                                        id);
                            }
                            case "DELETE" ->
                                jdbc.update(
                                        "UPDATE harness_follow_up SET state='DELETED',prompt='',revision=revision+1 WHERE session_id=? AND request_id=?",
                                        session,
                                        id);
                            case "UP", "DOWN" -> {
                                var queue = items.stream()
                                        .filter(i -> i.status().equals(item.status())
                                                && i.mode().equals("QUEUE"))
                                        .toList();
                                int target = queue.indexOf(item) + ("UP".equals(change.action()) ? -1 : 1);
                                if (!"QUEUE".equals(item.mode()) || target < 0 || target >= queue.size())
                                    throw conflict();
                                var other = queue.get(target);
                                position(session, item, other.position());
                                position(session, other, item.position());
                            }
                            default -> throw new HarnessException("INVALID", "未知队列操作");
                        }
                        store.followUpsUpdated(item.runId());
                    });
                }
                return list(session);
            }
        }
    }

    /** Maintain FIFO even when multiple tabs are editing the queue. */
    private void position(String session, Item item, long pos) {
        jdbc.update(
                "UPDATE harness_follow_up SET position_no=?,revision=revision+1 WHERE session_id=? AND request_id=?",
                pos,
                session,
                item.requestId());
    }

    /** A failed admission pauses the chain instead of retrying unattended against changed settings. */
    public void completed(Run run) {
        synchronized (engine) {
            synchronized (store) {
                var queue = jdbc.query(
                        "SELECT * FROM harness_follow_up WHERE wait_for=? AND kind='QUEUE' AND state='PENDING' ORDER BY position_no LIMIT 1",
                        ITEM,
                        run.id());
                if (queue.isEmpty()) return;
                try {
                    if (!run.detail().isBlank()
                            || files.list(run.id()).stream()
                                    .anyMatch(change -> !"APPLIED".equals(change.status())
                                            || !change.blockStates().isEmpty())
                            || jdbc.queryForObject(
                                            "SELECT COUNT(*) FROM harness_follow_up WHERE run_id=? AND kind='STEER' AND state='PAUSED'",
                                            Integer.class,
                                            run.id())
                                    > 0) throw conflict();
                    dispatch(run.sessionId(), queue.getFirst());
                } catch (RuntimeException failure) {
                    tx.executeWithoutResult(status -> {
                        jdbc.update(
                                "UPDATE harness_follow_up SET state='PAUSED',revision=revision+1 WHERE wait_for=? AND state='PENDING'",
                                run.id());
                        store.followUpsUpdated(run.id());
                    });
                    if (!(failure instanceof HarnessException)) throw failure;
                }
            }
        }
    }

    /** Resolve the source again so queued prompts never silently migrate to another workspace. */
    private void dispatch(String session, Item item) {
        var run = source(session, item.runId());
        engine.submit(
                session,
                item.requestId(),
                item.prompt(),
                "NORMAL",
                selection(run),
                null,
                new RunInput("", List.of(), "follow-up:" + run.id(), List.of()).fromComposer());
    }

    /** Only explicit full application may start one verification run per original turn. */
    public Run verify(String session, String id) {
        synchronized (engine) {
            synchronized (store) {
                Run run = source(session, id);
                String identity = "verify:" + id;
                String key = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8))
                        .toString();
                String prompt = "已确认应用本轮全部文件修改。请重新读取落盘内容，按照原需求和后续补充继续验证，失败时定位并修复、复测，明确列出未验证项。保留原审批要求，勿重复应用提案。";
                var prior = store.retry(session, key, prompt, "NORMAL", selection(run), identity);
                if (prior != null) return prior.run();
                if (!files.readyToVerify(id)) throw new HarnessException("CONFLICT", "请确认本轮所有修改均已完整应用，且文件未发生其他变动");
                String context = RunInput.TAG + "\n待验证的原始任务及补充要求：\n"
                        + store.effectivePrompt(run).replace("</attached_context>", "&lt;/attached_context&gt;")
                        + "\n</attached_context>\n\n";
                return engine.submit(
                                session,
                                key,
                                prompt,
                                "NORMAL",
                                selection(run),
                                null,
                                new RunInput(context, List.of(), identity, List.of()).fromComposer())
                        .run();
            }
        }
    }

    /** The top-level check excludes subagents and read-only reconciliation runs. */
    private Run source(String session, String id) {
        var run = store.run(id);
        if (!run.interactive()
                || !session.equals(run.sessionId())
                || !"NORMAL".equals(run.scenario())
                || run.recoveryOf() != null
                || jdbc.queryForObject("SELECT parent_run_id FROM harness_run WHERE id=?", String.class, id) != null)
            throw new HarnessException("CONFLICT", "仅支持本会话的普通主任务");
        return run;
    }

    private static ModelSelection selection(Run run) {
        return new ModelSelection(run.modelProfileId(), run.reasoningEffort());
    }

    private static void validate(String prompt) {
        if (prompt == null || prompt.isBlank() || prompt.length() > 4000)
            throw new HarnessException("INVALID", "补充要求须为 1 到 4000 个字符");
    }

    private static HarnessException conflict() {
        return new HarnessException("CONFLICT", "消息或任务状态已变化，请刷新后重试");
    }
}
