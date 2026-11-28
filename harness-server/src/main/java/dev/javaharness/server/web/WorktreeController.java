package dev.javaharness.server.web;

import dev.javaharness.adapters.workspace.GitWorktreeStore.SessionWorktree;
import dev.javaharness.server.service.BotService;
import dev.javaharness.server.service.FlowService;
import dev.javaharness.server.service.WorktreeService;
import dev.javaharness.server.service.WorktreeService.WorktreeMutation;
import dev.javaharness.server.service.WorktreeService.WorktreeView;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 会话级 Git Worktree 隔离接口：查询隔离状态、创建独立 Worktree、以及安全移除并恢复主目录。 */
@RestController
@RequestMapping("/api")
public class WorktreeController {
    private final WorktreeService worktrees;
    private final FlowService flows;
    private final BotService bots;

    public WorktreeController(WorktreeService worktrees, FlowService flows, BotService bots) {
        this.worktrees = worktrees;
        this.flows = flows;
        this.bots = bots;
    }

    public record EnableWorktree(String branchName, String baseRef) {}

    public record RemoveWorktree(boolean force, boolean deleteBranch) {}

    @GetMapping("/worktrees")
    public List<SessionWorktree> list() {
        return worktrees.list();
    }

    @GetMapping("/sessions/{id}/worktree")
    public WorktreeView inspect(@PathVariable String id) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return worktrees.inspect(id);
    }

    @PostMapping(value = "/sessions/{id}/worktree", consumes = MediaType.APPLICATION_JSON_VALUE)
    public WorktreeMutation enable(
            @PathVariable String id, @RequestBody(required = false) EnableWorktree request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return worktrees.enable(
                id,
                request == null ? null : request.branchName(),
                request == null ? null : request.baseRef());
    }

    @PostMapping(value = "/sessions/{id}/worktree/remove", consumes = MediaType.APPLICATION_JSON_VALUE)
    public WorktreeMutation remove(
            @PathVariable String id, @RequestBody(required = false) RemoveWorktree request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return worktrees.remove(
                id,
                request != null && request.force(),
                request != null && request.deleteBranch());
    }
}
