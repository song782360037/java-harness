package dev.javaharness.spi.session;

import dev.javaharness.spi.model.ModelInfo;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.model.ModelUsage;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunEvent;
import dev.javaharness.spi.run.RunInput;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.run.RunStep;
import dev.javaharness.spi.run.SubagentRun;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolExecution;
import dev.javaharness.spi.workspace.Workspace;
import java.time.Instant;
import java.util.List;

/**
 * 会话、运行、事件、工作区，以及模型请求、工具调用、执行步骤等运行明细的持久化接口。
 * 存储实例同时充当引擎、插件、命令与文件修改共用的协调锁。
 */
public interface SessionStore {
    record Submission(Run run, boolean created) {}

    /** User guidance waiting for the next model step in this run. */
    record Steering(String requestId, String prompt) {
        public String suffix() {
            return "\n\n[用户在执行中追加的要求，以此为准]\n" + prompt;
        }
    }

    /** Adapters without interactive follow-ups have no pending input. */
    default List<Steering> pendingSteering(String runId) {
        return List.of();
    }

    /** Restore delivered corrections without replaying attachments or model context. */
    default String effectivePrompt(Run run) {
        return run.prompt();
    }

    /** Commit delivery together with the step that includes the guidance. */
    default void saveModelRequest(ModelRequest request, List<Steering> steering) {
        if (!steering.isEmpty()) throw new UnsupportedOperationException("Run steering not supported");
        saveModelRequest(request);
    }

    /** Notify session subscribers after a follow-up change. */
    default void followUpsUpdated(String runId) {
        commandsUpdated(runId);
    }

    record Origin(String serviceFingerprint, String recoveryOf) {}

    /** Legacy stores cannot attest to a previous endpoint. */
    default Origin origin(String runId) {
        return new Origin(null, null);
    }

    /** Capture provenance in the same transaction as the admitted task. */
    default Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelInfo model,
            ModelSelection requested,
            ModelSelection selected,
            String extensions,
            ApprovalMode mode,
            RunInput input,
            Origin origin) {
        return submit(sessionId, requestId, prompt, scenario, model, requested, selected, extensions, mode, input);
    }

    /** 会话在某个工作区下的滚动历史摘要，覆盖合格历史的前 coveredTurns 轮，截止于 throughRunId。 */
    record CompactedHistory(String throughRunId, int coveredTurns, String summary) {}

    /** 跨会话全文检索命中项：返回所属会话、命中位置（title / prompt / output）、摘要片段与命中时间。 */
    record SearchHit(Session session, String matchedIn, String snippet, Instant matchedAt) {}

    Session createSession(String title);

    Session createSession(String title, String workspace);

    Session updateWorkspace(String sessionId, String workspace);
    /** Replace only the session's active working directory while keeping its reusable workspace binding intact. */
    default Session replaceWorkspacePath(String sessionId, String workspace) {
        throw new UnsupportedOperationException("replaceWorkspacePath");
    }
    /** List reusable workspaces independently of their sessions. */
    List<Workspace> workspaces();

    Workspace workspace(String id);
    /** Save a workspace; an empty id creates it, otherwise revision must match. */
    Workspace saveWorkspace(String id, String name, List<String> directories, String icon, String color, long revision);
    /** Bind a session to a reusable workspace, or clear the binding with an empty id. */
    Session selectWorkspace(String sessionId, String workspaceId);

    Session createSessionInWorkspace(String title, String workspaceId);
    /** Rename a session without changing its workspace or active run. */
    Session renameSession(String sessionId, String title);
    /** Rename only when the current title still matches, atomically; false when it changed first. */
    boolean renameSessionIfTitle(String sessionId, String expectedTitle, String title);
    /** Delete a session and all of its run artifacts; rejects while a run is active. */
    void deleteSession(String sessionId);

    List<Session> sessions();

    /** 在普通可见会话的标题、提问与回复中检索关键字；空白查询返回空列表。 */
    default List<SearchHit> searchSessions(String query, int limit) {
        return List.of();
    }

    SessionSnapshot snapshot(String sessionId);

    Run run(String runId);
    /** Runs preceding this run's QUEUED event, ordered by session sequence. */
    List<Run> contextHistory(String runId);

    /** 读取会话在该工作区下的历史摘要；没有或不支持时返回 null。 */
    default CompactedHistory compactedHistory(String sessionId, String workspace) {
        return null;
    }

    /** 保存（覆盖）会话在该工作区下的历史摘要；不支持时忽略。 */
    default void saveCompactedHistory(String sessionId, String workspace, CompactedHistory history) {}

    void saveModelRequest(ModelRequest request);
    /** Null for legacy runs or work cancelled before request preparation. */
    ModelRequest modelRequest(String runId);

    List<ModelRequest> modelRequests(String runId);

    Run bindWorkspace(String runId, String workspace);

    List<ModelMessage> conversation(String runId);

    void completeRun(String runId, List<ModelMessage> messages);

    void completeRun(String runId, List<ModelMessage> messages, String detail);

    void beginTools(String runId, int step, List<ToolCall> calls);

    void updateTool(String runId, String callId, String status, String output);

    List<ToolExecution> tools(String runId);
    /** Append display-only reasoning to a running step; text beyond the step budget is dropped. */
    void appendReasoning(String runId, int step, String text);
    /** Record the provider-reported usage of a running step. */
    void recordUsage(String runId, int step, ModelUsage usage);

    /** Auxiliary summary requests do not create conversation steps. */
    default void recordCompactionUsage(String runId, int chunk, ModelUsage usage) {}
    /** Ledger entries recorded at or after the instant, including those of deleted sessions. */
    List<UsageEntry> usageSince(Instant from);
    /** Steps recorded since request snapshots began; empty for legacy runs. */
    List<RunStep> steps(String runId);

    Submission submit(String sessionId, String requestId, String prompt, String scenario, ModelInfo model);

    Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelInfo model,
            ModelSelection requested,
            ModelSelection selected);
    /** Persist the extension selection in the same transaction as the new run. */
    default Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelInfo model,
            ModelSelection requested,
            ModelSelection selected,
            String extensions) {
        return submit(sessionId, requestId, prompt, scenario, model, requested, selected);
    }
    /** A non-null approval mode becomes the session's choice only when the run is created; null keeps it. */
    default Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelInfo model,
            ModelSelection requested,
            ModelSelection selected,
            String extensions,
            ApprovalMode approvalMode) {
        return submit(sessionId, requestId, prompt, scenario, model, requested, selected, extensions);
    }
    /** Persist input identity and attachment ownership in the submission transaction. */
    default Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelInfo model,
            ModelSelection requested,
            ModelSelection selected,
            String extensions,
            ApprovalMode mode,
            RunInput input) {
        return submit(sessionId, requestId, prompt, scenario, model, requested, selected, extensions, mode);
    }

    /** Compare references without reopening the files of a retried request. */
    default Submission retry(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelSelection requested,
            String identity) {
        return retry(sessionId, requestId, prompt, scenario, requested);
    }

    /** Notify clients that extension preparation or an external approval changed. */
    default void pluginsUpdated(String runId) {
        commandsUpdated(runId);
    }
    /** Notify clients that a question asked to the user was created or settled. */
    default void questionsUpdated(String runId) {
        commandsUpdated(runId);
    }
    /** Validate an exact retry before resolving a profile that may have changed or been deleted. */
    Submission retry(String sessionId, String requestId, String prompt, String scenario, ModelSelection requested);

    Run transition(String runId, RunStatus status, String detail);

    void appendText(String runId, String text);

    /**
     * Start a RUNNING subagent run for a delegate_task call of a running top-level run, copying its session,
     * model, selection and workspace. Subagents never hold the session slot and never enter conversation history.
     */
    Run startSubagent(String parentRunId, String parentCallId, String agent, String prompt);

    /** Record the actual model on routed child runs rather than billing the parent's profile. */
    default Run startSubagent(
            String parentRunId,
            String parentCallId,
            String agent,
            String prompt,
            ModelInfo model,
            ModelSelection selection) {
        throw new UnsupportedOperationException("Child model routing not supported");
    }
    /** Subagent runs of one parent, in creation order. */
    List<SubagentRun> subagents(String runId);

    List<RunEvent> events(String sessionId, long after, int limit);

    void recoverInterruptedRuns();

    void fileChangesUpdated(String runId);

    void commandsUpdated(String runId);
}
