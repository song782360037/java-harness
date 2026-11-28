package dev.javaharness.server.web;

import dev.javaharness.adapters.workspace.GitChangesManager.FileDiffView;
import dev.javaharness.server.service.BotService;
import dev.javaharness.server.service.FlowService;
import dev.javaharness.server.service.GitChangesService;
import dev.javaharness.server.service.GitChangesService.CommitResponse;
import dev.javaharness.server.service.GitChangesService.MergeWorktreeResponse;
import dev.javaharness.server.service.GitChangesService.SessionGitStatus;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 会话级 Git 变更审阅、暂存、提交与 Worktree 回并接口。 */
@RestController
@RequestMapping("/api")
public class GitChangesController {
    private final GitChangesService gitChanges;
    private final FlowService flows;
    private final BotService bots;

    public GitChangesController(GitChangesService gitChanges, FlowService flows, BotService bots) {
        this.gitChanges = gitChanges;
        this.flows = flows;
        this.bots = bots;
    }

    public record PathsRequest(List<String> paths, boolean all) {}

    public record DiscardRequest(String path) {}

    public record CommitRequest(String message, boolean stageAll) {}

    public record MergeRequest(boolean removeWorktree, boolean deleteBranch) {}

    @GetMapping("/sessions/{id}/git/status")
    public SessionGitStatus status(@PathVariable String id) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.status(id);
    }

    @GetMapping("/sessions/{id}/git/diff")
    public FileDiffView diff(
            @PathVariable String id,
            @RequestParam String path,
            @RequestParam(defaultValue = "false") boolean staged) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.diff(id, path, staged);
    }

    @PostMapping(value = "/sessions/{id}/git/stage", consumes = MediaType.APPLICATION_JSON_VALUE)
    public SessionGitStatus stage(@PathVariable String id, @RequestBody(required = false) PathsRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.stage(
                id, request == null ? List.of() : request.paths(), request != null && request.all());
    }

    @PostMapping(value = "/sessions/{id}/git/unstage", consumes = MediaType.APPLICATION_JSON_VALUE)
    public SessionGitStatus unstage(@PathVariable String id, @RequestBody(required = false) PathsRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.unstage(
                id, request == null ? List.of() : request.paths(), request != null && request.all());
    }

    @PostMapping(value = "/sessions/{id}/git/discard", consumes = MediaType.APPLICATION_JSON_VALUE)
    public SessionGitStatus discard(@PathVariable String id, @RequestBody DiscardRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.discard(id, request == null ? "" : request.path());
    }

    @PostMapping(value = "/sessions/{id}/git/commit", consumes = MediaType.APPLICATION_JSON_VALUE)
    public CommitResponse commit(@PathVariable String id, @RequestBody CommitRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.commit(
                id, request == null ? "" : request.message(), request != null && request.stageAll());
    }

    @PostMapping(value = "/sessions/{id}/worktree/merge", consumes = MediaType.APPLICATION_JSON_VALUE)
    public MergeWorktreeResponse mergeWorktree(
            @PathVariable String id, @RequestBody(required = false) MergeRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return gitChanges.mergeWorktree(
                id,
                request != null && request.removeWorktree(),
                request != null && request.deleteBranch());
    }
}
