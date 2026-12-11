package dev.javaharness.server.web;

import dev.javaharness.adapters.browser.BrowserControlSettings;
import dev.javaharness.adapters.browser.BrowserControlStore.BrowserApproval;
import dev.javaharness.adapters.browser.BrowserControlStore.BrowserToolImage;
import dev.javaharness.server.service.BrowserControlService;
import dev.javaharness.server.service.BrowserControlService.InterruptResult;
import dev.javaharness.server.service.BrowserControlService.StatusView;
import dev.javaharness.spi.HarnessException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内置浏览器 REST 接口：状态/设置、开发模式宿主注册、人工接管确认、急停、精准审批与截图读取。
 */
@RestController
@RequestMapping("/api")
public class BrowserControlController {
    private final BrowserControlService service;

    public BrowserControlController(BrowserControlService service) {
        this.service = service;
    }

    public record SaveSettingsRequest(
            long revision,
            boolean enabled,
            boolean requireApprovalForSensitiveDomains,
            boolean requireApprovalForUpload,
            boolean requireApprovalForEval,
            int maxImageEdge,
            int keepRecentScreenshots,
            List<String> sensitiveDomains) {}

    public record RegisterHostRequest(String bridgeUrl, String bridgeToken) {}

    public record ApprovalDecisionRequest(boolean approved, String scope) {}

    public record HandoffDecisionRequest(boolean resumed, String note) {}

    @GetMapping("/browser-control/status")
    public StatusView status() {
        return service.status();
    }

    @PutMapping(value = "/browser-control/settings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public StatusView updateSettings(@RequestBody SaveSettingsRequest request) {
        BrowserControlSettings current = service.currentSettings();
        var next = new BrowserControlSettings(
                request.revision(),
                request.enabled(),
                request.requireApprovalForSensitiveDomains(),
                request.requireApprovalForUpload(),
                request.requireApprovalForEval(),
                request.maxImageEdge(),
                request.keepRecentScreenshots(),
                request.sensitiveDomains() == null ? current.sensitiveDomains() : request.sensitiveDomains());
        return service.updateSettings(next);
    }

    @PostMapping(value = "/browser-control/host/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    public StatusView registerHost(@RequestBody RegisterHostRequest request, HttpServletRequest httpRequest) {
        String remote = httpRequest.getRemoteAddr();
        if (!"127.0.0.1".equals(remote) && !"::1".equals(remote) && !"0:0:0:0:0:0:0:1".equals(remote)) {
            throw new HarnessException("FORBIDDEN", "仅允许本机桌面进程注册内置浏览器桥接地址");
        }
        return service.registerHost(request.bridgeUrl(), request.bridgeToken());
    }

    @PostMapping("/browser-control/interrupt")
    public InterruptResult interrupt() {
        return service.interruptAll();
    }

    @PostMapping("/browser-control/clear-data")
    public Map<String, Object> clearData() throws Exception {
        service.clearBrowsingData();
        return Map.of("ok", true);
    }

    @PostMapping(value = "/browser-control/handoffs/{handoffId}/resolve", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> resolveHandoff(
            @PathVariable String handoffId, @RequestBody HandoffDecisionRequest request) {
        boolean ok = service.resolveHandoff(handoffId, request.resumed(), request.note());
        return Map.of("ok", ok);
    }

    @GetMapping("/runs/{runId}/browser-approvals")
    public List<BrowserApproval> listApprovals(@PathVariable String runId) {
        return service.listApprovals(runId);
    }

    @PostMapping(value = "/browser-approvals/{id}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    public BrowserApproval decideApproval(@PathVariable String id, @RequestBody ApprovalDecisionRequest request) {
        return service.decideApproval(id, request.approved(), request.scope());
    }

    @GetMapping("/runs/{runId}/browser-images/{imageId}")
    public ResponseEntity<byte[]> toolImage(@PathVariable String runId, @PathVariable String imageId) {
        BrowserToolImage image = service.getToolImage(runId, imageId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.mediaType()))
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox")
                .header("Cache-Control", "private, max-age=300")
                .body(image.content());
    }
}
