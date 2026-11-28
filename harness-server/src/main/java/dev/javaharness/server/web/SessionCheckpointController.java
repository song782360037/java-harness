package dev.javaharness.server.web;

import dev.javaharness.server.service.BotService;
import dev.javaharness.server.service.FlowService;
import dev.javaharness.server.service.SessionCheckpointService;
import dev.javaharness.server.service.SessionCheckpointService.ForkResult;
import dev.javaharness.server.service.SessionCheckpointService.RewindResult;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 会话分叉（Fork）与检查点回退（Rewind）接口。 */
@RestController
@RequestMapping("/api")
public class SessionCheckpointController {
    private final SessionCheckpointService checkpoints;
    private final FlowService flows;
    private final BotService bots;

    public SessionCheckpointController(
            SessionCheckpointService checkpoints, FlowService flows, BotService bots) {
        this.checkpoints = checkpoints;
        this.flows = flows;
        this.bots = bots;
    }

    public record ForkRequest(String throughRunId, String title) {}

    public record RewindRequest(String targetRunId, boolean inclusive, boolean revertFiles) {}

    @PostMapping(value = "/sessions/{id}/fork", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ForkResult fork(@PathVariable String id, @RequestBody(required = false) ForkRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return checkpoints.fork(
                id,
                request == null ? null : request.throughRunId(),
                request == null ? null : request.title());
    }

    @PostMapping(value = "/sessions/{id}/rewind", consumes = MediaType.APPLICATION_JSON_VALUE)
    public RewindResult rewind(@PathVariable String id, @RequestBody RewindRequest request) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
        return checkpoints.rewind(
                id,
                request == null ? "" : request.targetRunId(),
                request != null && request.inclusive(),
                request != null && request.revertFiles());
    }
}
