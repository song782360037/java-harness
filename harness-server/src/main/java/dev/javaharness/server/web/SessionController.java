package dev.javaharness.server.web;

import dev.javaharness.server.service.BotService;
import dev.javaharness.server.service.ComposerInputService;
import dev.javaharness.server.service.ExternalAgentRuns;
import dev.javaharness.server.service.FlowService;
import dev.javaharness.server.service.SessionNamingService;
import dev.javaharness.server.service.WorkspaceDirectories;
import dev.javaharness.server.service.WorktreeService;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStep;
import dev.javaharness.spi.run.SubagentRun;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionSnapshot;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolExecution;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话与运行接口：新建、重命名、绑定工作区、删除会话，提交与取消运行，
 * 以及查看运行的模型请求、工具调用与执行步骤。
 */
@RestController
@RequestMapping("/api")
public class SessionController {
    private final SessionStore store;
    private final AgentEngine engine;
    private final WorkspaceDirectories directories;
    private final SessionNamingService naming;
    private final FlowService flows;
    private final BotService bots;
    private final ComposerInputService inputs;
    private final ExternalAgentRuns external;
    private final WorktreeService worktrees;

    public SessionController(
            SessionStore store,
            AgentEngine engine,
            WorkspaceDirectories directories,
            SessionNamingService naming,
            FlowService flows,
            BotService bots,
            ComposerInputService inputs,
            ExternalAgentRuns external,
            WorktreeService worktrees) {
        this.store = store;
        this.engine = engine;
        this.directories = directories;
        this.naming = naming;
        this.flows = flows;
        this.bots = bots;
        this.inputs = inputs;
        this.external = external;
        this.worktrees = worktrees;
    }

    public record CreateSession(
            String title,
            String workspace,
            String workspaceId,
            Boolean useWorktree,
            String branchName,
            String baseRef) {
        public CreateSession(String title, String workspace, String workspaceId) {
            this(title, workspace, workspaceId, false, null, null);
        }
    }

    public record DeleteSession(boolean forceWorktree, boolean deleteBranch) {}

    public record ChangeWorkspace(String workspace, String workspaceId) {}

    public record RenameSession(String title) {}

    public record ResumeRun(String requestId) {}

    public record SubmitRun(
            String requestId,
            String prompt,
            String scenario,
            String modelProfileId,
            String reasoningEffort,
            String approvalMode,
            List<ComposerInputService.Mention> mentions,
            List<String> attachmentIds,
            String externalAgentId) {}

    @GetMapping("/sessions")
    public List<Session> sessions() {
        return store.sessions();
    }

    @GetMapping("/sessions/search")
    public List<SessionStore.SearchHit> search(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return store.searchSessions(query, limit);
    }

    @PostMapping(value = "/sessions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Session create(@RequestBody CreateSession request) {
        Session created = request.workspaceId() == null
                ? store.createSession(request.title(), directories.normalize(request.workspace()))
                : store.createSessionInWorkspace(request.title(), request.workspaceId());
        if (!Boolean.TRUE.equals(request.useWorktree())) return created;
        try {
            return worktrees
                    .enable(created.id(), request.branchName(), request.baseRef())
                    .session();
        } catch (RuntimeException error) {
            try {
                store.deleteSession(created.id());
            } catch (RuntimeException ignored) {
                /* 尽力清理刚创建的空会话，保留原始异常。 */
            }
            throw error;
        }
    }

    @PostMapping(value = "/sessions/{id}/workspace", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Session workspace(@PathVariable String id, @RequestBody ChangeWorkspace request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return request.workspaceId() == null
                ? store.updateWorkspace(id, directories.normalize(request.workspace()))
                : store.selectWorkspace(id, request.workspaceId());
    }

    /** Rename the session, including while a run is active. */
    @PostMapping(value = "/sessions/{id}/title", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Session rename(@PathVariable String id, @RequestBody RenameSession request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return store.renameSession(id, request.title());
    }

    @GetMapping("/sessions/{id}")
    public SessionSnapshot snapshot(@PathVariable String id) {
        return store.snapshot(id);
    }

    @GetMapping("/runs/{id}/model-request")
    public ResponseEntity<ModelRequest> modelRequest(@PathVariable String id) {
        ModelRequest request = store.modelRequest(id);
        return request == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(request);
    }

    @GetMapping("/runs/{id}/model-requests")
    public List<ModelRequest> modelRequests(@PathVariable String id) {
        return store.modelRequests(id);
    }

    @GetMapping("/runs/{id}/tools")
    public List<ToolExecution> tools(@PathVariable String id) {
        return store.tools(id);
    }

    @GetMapping("/runs/{id}/steps")
    public List<RunStep> steps(@PathVariable String id) {
        return store.steps(id);
    }

    /** Subagent runs started by this run's delegate_task calls. */
    @GetMapping("/runs/{id}/subagents")
    public List<SubagentRun> subagents(@PathVariable String id) {
        return store.subagents(id);
    }

    /** Delete the session and its history; active runs must be stopped first. */
    @PostMapping("/sessions/{id}/delete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id, @RequestBody(required = false) DeleteSession request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        worktrees.cleanupBeforeDeleteSession(
                id, request != null && request.forceWorktree(), request != null && request.deleteBranch());
        store.deleteSession(id);
    }

    @PostMapping(value = "/sessions/{id}/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Run> submit(@PathVariable String id, @RequestBody SubmitRun request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        var routed = external.submit(
                id,
                request.requestId(),
                request.prompt(),
                request.externalAgentId(),
                (request.mentions() != null && !request.mentions().isEmpty())
                        || (request.attachmentIds() != null
                                && !request.attachmentIds().isEmpty()));
        if (routed != null)
            return ResponseEntity.status(routed.created() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                    .body(routed.run());
        var selection = new ModelSelection(request.modelProfileId(), request.reasoningEffort());
        // Omitting the mode keeps the session's last choice.
        var mode = request.approvalMode() == null ? null : ApprovalMode.parse(request.approvalMode());
        String scenario = request.scenario() == null ? "NORMAL" : request.scenario();
        if (ExternalAgentRuns.SCENARIO.equals(scenario)) throw new HarnessException("INVALID", "请使用已配置的外部智能体别名");
        // An exact retry returns the existing run before re-reading mentioned files that may have changed since.
        var retry = store.retry(
                id,
                request.requestId(),
                request.prompt(),
                scenario,
                selection,
                ComposerInputService.identity(request.mentions(), request.attachmentIds()));
        var result = retry != null
                ? retry
                : engine.submit(
                        id,
                        request.requestId(),
                        request.prompt(),
                        scenario,
                        selection,
                        mode,
                        inputs.resolve(id, request.mentions(), request.attachmentIds())
                                .fromComposer());
        // 首个任务创建成功即触发 AI 命名，与任务执行并行；占位标题用于识别用户是否已手动改名。
        if (result.created()) {
            var snapshot = store.snapshot(id);
            if (snapshot.runs().size() == 1)
                naming.nameFromFirstMessage(
                        id, result.run().prompt(), selection, snapshot.session().title());
        }
        return ResponseEntity.status(result.created() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(result.run());
    }

    /** Start an explicit read-only reconciliation without replaying previous tool calls. */
    @PostMapping(value = "/sessions/{id}/runs/{runId}/resume", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Run> resume(
            @PathVariable String id, @PathVariable String runId, @RequestBody ResumeRun request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        var result = engine.resume(id, runId, request.requestId());
        return ResponseEntity.status(result.created() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(result.run());
    }

    @PostMapping(value = "/runs/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Run cancel(@PathVariable String id) {
        return ExternalAgentRuns.PROVIDER.equals(store.run(id).provider()) ? external.cancel(id) : engine.cancel(id);
    }
}
