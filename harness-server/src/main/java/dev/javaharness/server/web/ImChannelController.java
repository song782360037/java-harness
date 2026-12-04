package dev.javaharness.server.web;

import dev.javaharness.adapters.im.ImEventKind;
import dev.javaharness.adapters.im.ImModels.DeliveryLog;
import dev.javaharness.adapters.im.ImModels.Peer;
import dev.javaharness.adapters.im.ImPlatform;
import dev.javaharness.server.service.ImGatewayService;
import dev.javaharness.server.service.ImGatewayService.ChannelDraft;
import dev.javaharness.server.service.ImGatewayService.ChannelView;
import dev.javaharness.server.service.ImGatewayService.WeChatQrPollView;
import dev.javaharness.server.service.ImGatewayService.WeChatQrSession;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 双向 IM 渠道管理、微信扫码登录、配对授权、白名单与投递审计接口。 */
@RestController
@RequestMapping("/api/im")
public class ImChannelController {
    private final ImGatewayService gateway;

    public ImChannelController(ImGatewayService gateway) {
        this.gateway = gateway;
    }

    public record MetaOption(String id, String label) {}

    public record ImMeta(List<MetaOption> platforms, List<MetaOption> events) {}

    public record ToggleRequest(boolean enabled) {}

    public record TestPushRequest(String peerId, String text) {}

    public record AddPeerRequest(String peerType, String peerId, String displayName, Boolean pushEnabled) {}

    public record ConfirmPairRequest(String code, String displayName) {}

    @GetMapping("/meta")
    public ImMeta meta() {
        return new ImMeta(
                Arrays.stream(ImPlatform.values())
                        .map(p -> new MetaOption(p.name(), p.label()))
                        .toList(),
                Arrays.stream(ImEventKind.values())
                        .map(e -> new MetaOption(e.name(), e.label()))
                        .toList());
    }

    @GetMapping("/channels")
    public List<ChannelView> listChannels() {
        return gateway.listChannels();
    }

    @GetMapping("/channels/{id}")
    public ChannelView getChannel(@PathVariable String id) {
        return gateway.getChannelView(id);
    }

    @PostMapping("/channels")
    @ResponseStatus(HttpStatus.CREATED)
    public ChannelView createChannel(@RequestBody ChannelDraft draft) {
        return gateway.saveChannel(new ChannelDraft(
                "",
                draft.name(),
                draft.platform(),
                draft.enabled(),
                draft.targetMode(),
                draft.targetBotId(),
                draft.targetWorkspaceId(),
                draft.modelProfileId(),
                draft.approvalMode(),
                draft.groupRequireMention(),
                draft.allowRemoteApproval(),
                draft.config(),
                draft.secrets(),
                draft.subscribedEvents(),
                0));
    }

    @PostMapping("/channels/{id}")
    public ChannelView updateChannel(@PathVariable String id, @RequestBody ChannelDraft draft) {
        return gateway.saveChannel(new ChannelDraft(
                id,
                draft.name(),
                draft.platform(),
                draft.enabled(),
                draft.targetMode(),
                draft.targetBotId(),
                draft.targetWorkspaceId(),
                draft.modelProfileId(),
                draft.approvalMode(),
                draft.groupRequireMention(),
                draft.allowRemoteApproval(),
                draft.config(),
                draft.secrets(),
                draft.subscribedEvents(),
                draft.revision()));
    }

    @PostMapping("/channels/{id}/toggle")
    public ChannelView toggleChannel(@PathVariable String id, @RequestBody ToggleRequest request) {
        return gateway.toggleChannel(id, request.enabled());
    }

    @PostMapping("/channels/{id}/delete")
    public Map<String, Boolean> deleteChannel(@PathVariable String id) {
        gateway.deleteChannel(id);
        return Map.of("deleted", true);
    }

    @PostMapping("/channels/{id}/test")
    public Map<String, Object> testChannel(
            @PathVariable String id, @RequestBody(required = false) TestPushRequest req) {
        return gateway.sendTestNotification(id, req == null ? "" : req.peerId(), req == null ? "" : req.text());
    }

    @PostMapping("/channels/{id}/wechat/qr")
    public Map<String, String> startWeChatQr(@PathVariable String id) {
        WeChatQrSession qr = gateway.startWeChatQr(id);
        return Map.of("sessionId", qr.sessionId(), "qrcodeImgContent", qr.qrcodeImgContent());
    }

    @GetMapping("/channels/{id}/wechat/qr/{sessionId}")
    public WeChatQrPollView pollWeChatQr(@PathVariable String id, @PathVariable String sessionId) {
        return gateway.pollWeChatQr(id, sessionId);
    }

    @GetMapping("/channels/{id}/peers")
    public List<Peer> listPeers(@PathVariable String id) {
        return gateway.listPeers(id);
    }

    @PostMapping("/channels/{id}/peers")
    @ResponseStatus(HttpStatus.CREATED)
    public Peer addPeer(@PathVariable String id, @RequestBody AddPeerRequest req) {
        return gateway.addManualPeer(
                id, req.peerType(), req.peerId(), req.displayName(), req.pushEnabled() == null || req.pushEnabled());
    }

    @PostMapping("/channels/{id}/peers/{peerRowId}/toggle")
    public Map<String, Boolean> togglePeer(
            @PathVariable String id, @PathVariable String peerRowId, @RequestBody ToggleRequest req) {
        gateway.setPeerPush(id, peerRowId, req.enabled());
        return Map.of("pushEnabled", req.enabled());
    }

    @PostMapping("/channels/{id}/peers/{peerRowId}/delete")
    public Map<String, Boolean> deletePeer(@PathVariable String id, @PathVariable String peerRowId) {
        gateway.deletePeer(id, peerRowId);
        return Map.of("deleted", true);
    }

    @PostMapping("/channels/{id}/pair/confirm")
    public Peer confirmPair(@PathVariable String id, @RequestBody ConfirmPairRequest req) {
        return gateway.confirmPairing(id, req.code(), req.displayName());
    }

    @GetMapping("/channels/{id}/deliveries")
    public List<DeliveryLog> listDeliveries(@PathVariable String id, @RequestParam(defaultValue = "40") int limit) {
        return gateway.listDeliveries(id, limit);
    }
}
