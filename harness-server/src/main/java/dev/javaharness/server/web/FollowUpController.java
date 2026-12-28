package dev.javaharness.server.web;

import dev.javaharness.server.service.BotService;
import dev.javaharness.server.service.FlowService;
import dev.javaharness.server.service.FollowUpService;
import dev.javaharness.spi.run.Run;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Ordinary interactive sessions only. Neither bots nor automated flows accept these overrides. */
@RestController
@RequestMapping("/api/sessions/{id}")
public class FollowUpController {
    private final FollowUpService service;
    private final BotService bots;
    private final FlowService flows;

    public FollowUpController(FollowUpService service, BotService bots, FlowService flows) {
        this.service = service;
        this.bots = bots;
        this.flows = flows;
    }

    /** Fetch pending messages and delivered corrections after reconnect. */
    @GetMapping("/follow-ups")
    public List<FollowUpService.Item> list(@PathVariable String id) {
        ordinary(id);
        return service.list(id);
    }

    /** Submit a new correction or next-turn request. */
    @PostMapping(value = "/follow-ups", consumes = MediaType.APPLICATION_JSON_VALUE)
    public List<FollowUpService.Item> add(@PathVariable String id, @RequestBody FollowUpService.Add input) {
        ordinary(id);
        return service.add(id, input);
    }

    /** Apply one versioned queue operation. */
    @PostMapping(value = "/follow-ups/{requestId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public List<FollowUpService.Item> change(
            @PathVariable String id, @PathVariable String requestId, @RequestBody FollowUpService.Change input) {
        ordinary(id);
        return service.change(id, requestId, input);
    }

    /** Start verification only after explicit confirmation in the review card. */
    @PostMapping(value = "/runs/{runId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Run verify(@PathVariable String id, @PathVariable String runId) {
        ordinary(id);
        return service.verify(id, runId);
    }

    private void ordinary(String id) {
        flows.requireOrdinary(id);
        bots.requireOrdinary(id);
    }
}
