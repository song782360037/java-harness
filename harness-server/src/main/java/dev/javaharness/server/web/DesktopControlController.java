package dev.javaharness.server.web;

import dev.javaharness.adapters.desktop.DesktopControlSettings;
import dev.javaharness.adapters.desktop.DesktopControlStore.DesktopApproval;
import dev.javaharness.adapters.desktop.DesktopControlStore.DesktopToolImage;
import dev.javaharness.server.service.DesktopControlService;
import dev.javaharness.server.service.DesktopControlService.EmergencyStopResult;
import dev.javaharness.server.service.DesktopControlService.StatusView;
import java.util.List;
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
 * 本机桌面控制 REST 接口：状态/设置管理、驱动一键安装与健康自检、紧急停止、
 * 分级桌面审批查询与决策、以及运行时间线截图缩略图读取。
 */
@RestController
@RequestMapping("/api")
public class DesktopControlController {
    private final DesktopControlService service;

    public DesktopControlController(DesktopControlService service) {
        this.service = service;
    }

    public record SaveSettingsRequest(
            long revision,
            boolean enabled,
            String driverMode,
            String customDriverPath,
            String defaultDeliveryMode,
            String approvalPolicy,
            boolean allowUnattendedWrite,
            boolean allowLanCompanionWrite,
            int maxImageEdge,
            int keepRecentScreenshots,
            List<String> sensitiveAppBlocklist,
            List<String> allowedApps) {}

    public record ApprovalDecisionRequest(boolean approved, String scope) {}

    @GetMapping("/desktop-control/status")
    public StatusView status() {
        return service.status();
    }

    @PutMapping(value = "/desktop-control/settings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public StatusView updateSettings(@RequestBody SaveSettingsRequest request) {
        DesktopControlSettings current = service.currentSettings();
        String approvalPolicy =
                request.approvalPolicy() == null || request.approvalPolicy().isBlank()
                        ? current.approvalPolicy()
                        : request.approvalPolicy();
        var next = new DesktopControlSettings(
                request.revision(),
                request.enabled(),
                request.driverMode(),
                request.customDriverPath(),
                request.defaultDeliveryMode(),
                approvalPolicy,
                request.allowUnattendedWrite(),
                request.allowLanCompanionWrite(),
                request.maxImageEdge(),
                request.keepRecentScreenshots(),
                request.sensitiveAppBlocklist() == null
                        ? current.sensitiveAppBlocklist()
                        : request.sensitiveAppBlocklist(),
                request.allowedApps() == null ? current.allowedApps() : request.allowedApps());
        return service.updateSettings(next);
    }

    @PostMapping("/desktop-control/driver/install")
    public StatusView installDriver() {
        return service.installDriver();
    }

    @PostMapping("/desktop-control/driver/check")
    public StatusView checkDriver() {
        return service.checkHealth();
    }

    @PostMapping("/desktop-control/emergency-stop")
    public EmergencyStopResult emergencyStop() {
        return service.emergencyStop();
    }

    @GetMapping("/runs/{runId}/desktop-approvals")
    public List<DesktopApproval> listApprovals(@PathVariable String runId) {
        return service.listApprovals(runId);
    }

    @PostMapping(value = "/desktop-approvals/{id}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DesktopApproval decideApproval(@PathVariable String id, @RequestBody ApprovalDecisionRequest request) {
        return service.decideApproval(id, request.approved(), request.scope());
    }

    @GetMapping("/runs/{runId}/tool-images/{imageId}")
    public ResponseEntity<byte[]> toolImage(@PathVariable String runId, @PathVariable String imageId) {
        DesktopToolImage image = service.getToolImage(runId, imageId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.mediaType()))
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox")
                .header("Cache-Control", "private, max-age=300")
                .body(image.content());
    }
}
