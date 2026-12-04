package dev.javaharness.server.service;

import dev.javaharness.adapters.automation.AutomationStore;
import dev.javaharness.adapters.bot.BotLibraryTools;
import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.command.CommandService;
import dev.javaharness.adapters.im.ImChannelClient;
import dev.javaharness.adapters.im.ImChannelClientFactory;
import dev.javaharness.adapters.im.ImChannelStore;
import dev.javaharness.adapters.im.ImEventKind;
import dev.javaharness.adapters.im.ImModels.ActionButton;
import dev.javaharness.adapters.im.ImModels.ButtonStyle;
import dev.javaharness.adapters.im.ImModels.ChannelConfig;
import dev.javaharness.adapters.im.ImModels.ConnectionState;
import dev.javaharness.adapters.im.ImModels.DeliveryLog;
import dev.javaharness.adapters.im.ImModels.InboundAttachment;
import dev.javaharness.adapters.im.ImModels.InboundMessage;
import dev.javaharness.adapters.im.ImModels.InteractionRef;
import dev.javaharness.adapters.im.ImModels.InteractiveCallback;
import dev.javaharness.adapters.im.ImModels.OutboundAttachment;
import dev.javaharness.adapters.im.ImModels.OutboundMessage;
import dev.javaharness.adapters.im.ImModels.PairingRequest;
import dev.javaharness.adapters.im.ImModels.Peer;
import dev.javaharness.adapters.im.ImModels.PeerType;
import dev.javaharness.adapters.im.ImModels.SendResult;
import dev.javaharness.adapters.im.ImModels.SessionBinding;
import dev.javaharness.adapters.im.ImPlatform;
import dev.javaharness.adapters.im.WeChatIlinkClient;
import dev.javaharness.adapters.question.QuestionService;
import dev.javaharness.adapters.question.QuestionService.Question;
import dev.javaharness.adapters.redaction.SecretRedactor;
import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.run.RunInput;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.workspace.CommandExecution;
import dev.javaharness.spi.workspace.FileChange;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 双向 IM 网关与独立会话路由服务：
 * 1. 统一管理微信 ClawBot、企业微信、飞书、Telegram、QQ（OneBot v11 + 官方开放平台）连接器生命周期；
 * 2. 提供严格白名单 + 4 位配对码认领机制、群聊 @ 触发过滤、微信扫码登录；
 * 3. 为每个 IM 窗口维护独立隔离 Session（可选 Bot 模式或普通工作区模式），支持流式刷新、交互按钮回调、短指令与多模态附件；
 * 4. 监听全系统事件（Bot 任务/例行、定时自动化、流水线、待审批命令、AI 提问、主动通知工具）并脱敏推送。
 */
public final class ImGatewayService implements ImChannelClient.Listener, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ImGatewayService.class);
    private static final Duration PAIRING_TTL = Duration.ofMinutes(5);
    private static final int MAX_SEEN_EVENTS = 1000;

    public record ChannelDraft(
            String id,
            String name,
            String platform,
            boolean enabled,
            String targetMode,
            String targetBotId,
            String targetWorkspaceId,
            String modelProfileId,
            String approvalMode,
            boolean groupRequireMention,
            boolean allowRemoteApproval,
            Map<String, String> config,
            Map<String, String> secrets,
            List<String> subscribedEvents,
            long revision) {}

    public record ChannelView(
            String id,
            String name,
            String platform,
            String platformLabel,
            boolean enabled,
            String targetMode,
            String targetBotId,
            String targetWorkspaceId,
            String modelProfileId,
            String approvalMode,
            boolean groupRequireMention,
            boolean allowRemoteApproval,
            Map<String, String> config,
            Map<String, Boolean> secretsConfigured,
            List<String> subscribedEvents,
            long revision,
            Instant createdAt,
            Instant updatedAt,
            ConnectionState connection,
            int peerCount,
            List<PairingRequest> pendingPairings) {}

    public record WeChatQrSession(
            String sessionId,
            String channelId,
            String qrcode,
            String qrcodeImgContent,
            String baseUrl,
            String proxyUrl) {}

    public record WeChatQrPollView(String status, String detail, String ilinkUserId, boolean bound) {}

    private record ActiveImRun(
            String channelId,
            PeerType peerType,
            String peerId,
            String replyToMessageId,
            String replyToken,
            String streamingMessageId,
            String sessionId) {}

    private final ImChannelStore store;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final AgentEngine engine;
    private final SettingsService settings;
    private final BotStore botStore;
    private final BotOrchestrator botOrchestrator;
    private final AutomationStore automationStore;
    private final FlowOrchestrator flowOrchestrator;
    private final CommandService commands;
    private final QuestionService questions;
    private final FileChangeService fileChanges;
    private final ComposerInputService composerInputs;
    private final Path botLibraryRoot;
    private final ImChannelClientFactory clientFactory;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    private final Map<String, ImChannelClient> clients = new ConcurrentHashMap<>();
    private final Map<String, ConnectionState> states = new ConcurrentHashMap<>();
    private final Map<String, ActiveImRun> activeRuns = new ConcurrentHashMap<>();
    private final Map<String, WeChatQrSession> qrSessions = new ConcurrentHashMap<>();
    private final Map<String, Instant> seenEvents = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public ImGatewayService(
            ImChannelStore store,
            SessionStore sessions,
            TransactionTemplate tx,
            AgentEngine engine,
            SettingsService settings,
            BotStore botStore,
            BotOrchestrator botOrchestrator,
            AutomationStore automationStore,
            FlowOrchestrator flowOrchestrator,
            CommandService commands,
            QuestionService questions,
            FileChangeService fileChanges,
            ComposerInputService composerInputs,
            Path botLibraryRoot) {
        this(
                store,
                sessions,
                tx,
                engine,
                settings,
                botStore,
                botOrchestrator,
                automationStore,
                flowOrchestrator,
                commands,
                questions,
                fileChanges,
                composerInputs,
                botLibraryRoot,
                new ImChannelClientFactory());
    }

    public ImGatewayService(
            ImChannelStore store,
            SessionStore sessions,
            TransactionTemplate tx,
            AgentEngine engine,
            SettingsService settings,
            BotStore botStore,
            BotOrchestrator botOrchestrator,
            AutomationStore automationStore,
            FlowOrchestrator flowOrchestrator,
            CommandService commands,
            QuestionService questions,
            FileChangeService fileChanges,
            ComposerInputService composerInputs,
            Path botLibraryRoot,
            ImChannelClientFactory clientFactory) {
        this.store = store;
        this.sessions = sessions;
        this.tx = tx;
        this.engine = engine;
        this.settings = settings;
        this.botStore = botStore;
        this.botOrchestrator = botOrchestrator;
        this.automationStore = automationStore;
        this.flowOrchestrator = flowOrchestrator;
        this.commands = commands;
        this.questions = questions;
        this.fileChanges = fileChanges;
        this.composerInputs = composerInputs;
        this.botLibraryRoot = botLibraryRoot.toAbsolutePath().normalize();
        this.clientFactory = clientFactory;
    }

    public void startAll() {
        if (closed) return;
        for (ChannelConfig channel : store.listChannels()) {
            if (channel.enabled()) startClient(channel);
        }
    }

    public List<ChannelView> listChannels() {
        return store.listChannels().stream().map(this::toView).toList();
    }

    public ChannelView getChannelView(String id) {
        return toView(store.getChannel(id));
    }

    public synchronized ChannelView saveChannel(ChannelDraft draft) {
        String name = draft.name() == null ? "" : draft.name().strip();
        if (name.isEmpty() || name.length() > 100) {
            throw new HarnessException("INVALID", "渠道名称需为 1–100 个字符");
        }
        ImPlatform platform = ImPlatform.parse(draft.platform());
        String targetMode = "WORKSPACE".equalsIgnoreCase(draft.targetMode()) ? "WORKSPACE" : "BOT";
        String targetBotId =
                draft.targetBotId() == null ? "" : draft.targetBotId().strip();
        String targetWorkspaceId = draft.targetWorkspaceId() == null
                ? ""
                : draft.targetWorkspaceId().strip();
        if ("BOT".equals(targetMode) && targetBotId.isEmpty()) {
            Bot mainBot = botStore.findMainBot();
            if (mainBot != null) targetBotId = mainBot.id();
        }
        String modelProfileId =
                draft.modelProfileId() == null || draft.modelProfileId().isBlank()
                        ? "default"
                        : draft.modelProfileId().strip();
        String approvalMode = normalizeApprovalMode(draft.approvalMode());
        List<String> events = draft.subscribedEvents() == null
                ? ImEventKind.defaultSubscribed()
                : draft.subscribedEvents().stream()
                        .filter(ImEventKind::isValid)
                        .distinct()
                        .toList();

        ChannelConfig existing = draft.id() == null || draft.id().isBlank() ? null : store.getChannel(draft.id());
        Map<String, String> cleanConfig = cleanMap(draft.config());
        Map<String, String> mergedSecrets = new LinkedHashMap<>();
        if (existing != null) mergedSecrets.putAll(existing.secrets());
        if (draft.secrets() != null) {
            draft.secrets().forEach((k, v) -> {
                if (k == null || k.isBlank()) return;
                if (v == null) return;
                String trimmed = v.strip();
                if (!trimmed.isEmpty()) mergedSecrets.put(k, trimmed);
            });
        }
        Map<String, String> stateMap = existing == null ? Map.of() : existing.state();
        long rev = draft.revision() > 0 ? draft.revision() : (existing == null ? 0 : existing.revision());

        ChannelConfig toSave = new ChannelConfig(
                existing == null ? "" : existing.id(),
                name,
                platform,
                draft.enabled(),
                targetMode,
                targetBotId,
                targetWorkspaceId,
                modelProfileId,
                approvalMode,
                draft.groupRequireMention(),
                draft.allowRemoteApproval(),
                cleanConfig,
                mergedSecrets,
                events,
                stateMap,
                rev,
                existing == null ? Instant.now() : existing.createdAt(),
                Instant.now());
        ChannelConfig saved = write(() -> store.saveChannel(toSave));
        restartClient(saved);
        return toView(saved);
    }

    public synchronized ChannelView toggleChannel(String id, boolean enabled) {
        ChannelConfig existing = store.getChannel(id);
        ChannelConfig updated = new ChannelConfig(
                existing.id(),
                existing.name(),
                existing.platform(),
                enabled,
                existing.targetMode(),
                existing.targetBotId(),
                existing.targetWorkspaceId(),
                existing.modelProfileId(),
                existing.approvalMode(),
                existing.groupRequireMention(),
                existing.allowRemoteApproval(),
                existing.config(),
                existing.secrets(),
                existing.subscribedEvents(),
                existing.state(),
                existing.revision(),
                existing.createdAt(),
                Instant.now());
        ChannelConfig saved = write(() -> store.saveChannel(updated));
        restartClient(saved);
        return toView(saved);
    }

    public synchronized void deleteChannel(String id) {
        stopClient(id);
        write(() -> {
            store.deleteChannel(id);
            return null;
        });
    }

    public WeChatQrSession startWeChatQr(String channelId) {
        ChannelConfig channel = store.getChannel(channelId);
        if (channel.platform() != ImPlatform.WECHAT) {
            throw new HarnessException("INVALID", "仅微信 ClawBot 渠道支持扫码登录");
        }
        var qr = WeChatIlinkClient.requestQrCode(channel.cfg("baseUrl"), channel.cfg("proxyUrl"));
        String sid = UUID.randomUUID().toString();
        var session = new WeChatQrSession(
                sid, channelId, qr.qrcode(), qr.qrcodeImgContent(), qr.baseUrl(), channel.cfg("proxyUrl"));
        qrSessions.put(sid, session);
        return session;
    }

    public WeChatQrPollView pollWeChatQr(String channelId, String sessionId) {
        WeChatQrSession qr = qrSessions.get(sessionId);
        if (qr == null || !qr.channelId().equals(channelId)) {
            throw new HarnessException("NOT_FOUND", "二维码会话不存在或已过期，请重新生成");
        }
        var result = WeChatIlinkClient.pollQrStatus(qr.baseUrl(), qr.proxyUrl(), qr.qrcode());
        if ("confirmed".equalsIgnoreCase(result.status()) && !result.botToken().isBlank()) {
            qrSessions.remove(sessionId);
            Map<String, String> cfgPatch = new LinkedHashMap<>();
            if (!result.baseUrl().isBlank()) cfgPatch.put("baseUrl", result.baseUrl());
            if (!result.ilinkBotId().isBlank()) cfgPatch.put("ilinkBotId", result.ilinkBotId());
            write(() -> {
                store.updateChannelSecretsAndConfig(channelId, cfgPatch, Map.of("botToken", result.botToken()), true);
                if (!result.ilinkUserId().isBlank()) {
                    store.upsertPeer(
                            channelId,
                            PeerType.PRIVATE,
                            result.ilinkUserId(),
                            result.ilinkUserId(),
                            "已扫码微信账号",
                            true,
                            "");
                }
                return null;
            });
            restartClient(store.getChannel(channelId));
            return new WeChatQrPollView("confirmed", "微信 ClawBot 扫码绑定成功，已自动上线", result.ilinkUserId(), true);
        }
        if ("expired".equalsIgnoreCase(result.status())) {
            qrSessions.remove(sessionId);
            return new WeChatQrPollView("expired", "二维码已过期，请重新刷新", "", false);
        }
        if ("scaned".equalsIgnoreCase(result.status())) {
            return new WeChatQrPollView("scaned", "已扫码，请在手机微信上点击确认授权", "", false);
        }
        return new WeChatQrPollView("wait", "等待微信扫码…", "", false);
    }

    public List<Peer> listPeers(String channelId) {
        store.getChannel(channelId);
        return store.listPeers(channelId);
    }

    public Peer addManualPeer(
            String channelId, String peerType, String peerId, String displayName, boolean pushEnabled) {
        store.getChannel(channelId);
        String pid = peerId == null ? "" : peerId.strip();
        if (pid.isEmpty() || pid.length() > 160) throw new HarnessException("INVALID", "请输入有效的用户或群组 ID");
        PeerType type = PeerType.parse(peerType);
        String name = displayName == null || displayName.isBlank() ? pid : displayName.strip();
        return write(() -> store.upsertPeer(channelId, type, pid, pid, name, pushEnabled, ""));
    }

    public void setPeerPush(String channelId, String peerRowId, boolean enabled) {
        Peer peer = store.getPeer(peerRowId);
        if (!peer.channelId().equals(channelId)) throw new HarnessException("NOT_FOUND", "授权对象不属于该渠道");
        write(() -> {
            store.setPeerPushEnabled(peerRowId, enabled);
            return null;
        });
    }

    public void deletePeer(String channelId, String peerRowId) {
        Peer peer = store.getPeer(peerRowId);
        if (!peer.channelId().equals(channelId)) throw new HarnessException("NOT_FOUND", "授权对象不属于该渠道");
        write(() -> {
            store.deletePeer(peerRowId);
            store.deleteSession(channelId, peer.peerType(), peer.peerId());
            return null;
        });
    }

    public Peer confirmPairing(String channelId, String code, String displayName) {
        ChannelConfig channel = store.getChannel(channelId);
        String cleaned = code == null ? "" : code.strip();
        if (!cleaned.matches("\\d{4}")) throw new HarnessException("INVALID", "请输入 4 位数字配对码");
        PairingRequest req = write(() -> store.consumePairing(channelId, cleaned));
        String name = displayName != null && !displayName.isBlank()
                ? displayName.strip()
                : (req.senderName().isBlank() ? req.peerId() : req.senderName());
        Peer peer = write(() -> store.upsertPeer(
                channelId, req.peerType(), req.peerId(), req.senderId(), name, true, req.contextToken()));
        sendToPeerAsync(
                channel,
                peer,
                "PAIRING",
                new OutboundMessage(
                        peer.peerType(),
                        peer.peerId(),
                        "授权配对成功",
                        "已绑定到 **Java Harness**（渠道：" + channel.name() + "）。\n\n现在可以直接发消息对话，或发送 `/help` 查看可用指令。",
                        "已绑定到 Java Harness（渠道：" + channel.name() + "）。现在可以直接发消息对话，或发送 /help 查看可用指令。",
                        "",
                        peer.contextToken(),
                        List.of(),
                        List.of(),
                        "",
                        true));
        return peer;
    }

    public List<DeliveryLog> listDeliveries(String channelId, int limit) {
        store.getChannel(channelId);
        return store.listDeliveries(channelId, limit);
    }

    public Map<String, Object> sendTestNotification(String channelId, String peerId, String text) {
        ChannelConfig channel = store.getChannel(channelId);
        List<Peer> targets = peerId != null && !peerId.isBlank()
                ? store.listPeers(channelId).stream()
                        .filter(p -> p.id().equals(peerId) || p.peerId().equals(peerId))
                        .toList()
                : store.listPushPeers(channelId);
        if (targets.isEmpty()) {
            throw new HarnessException("INVALID", "该渠道尚未绑定任何授权对象；请先在 IM 中给机器人发消息配对，或手动添加目标 ID");
        }
        String body = text == null || text.isBlank() ? "这是一条来自 Java Harness 的测试消息，双向 IM 通道工作正常。" : text.strip();
        int ok = 0;
        var errors = new ArrayList<String>();
        for (Peer target : targets) {
            SendResult result = sendToPeerSync(
                    channel,
                    target,
                    "TEST",
                    new OutboundMessage(
                            target.peerType(),
                            target.peerId(),
                            "Java Harness 测试通知",
                            body,
                            body,
                            "",
                            target.contextToken(),
                            List.of(),
                            List.of(),
                            "",
                            true));
            if (result.success()) ok++;
            else errors.add(target.displayName() + ": " + result.detail());
        }
        return Map.of("sent", ok, "total", targets.size(), "errors", errors);
    }

    // --- Event hooks called by core Harness services ---

    public void notifyBotTask(BotOrchestrator.TaskOutcome outcome) {
        ImEventKind kind = outcome.routine()
                ? ImEventKind.BOT_ROUTINE
                : (outcome.completed() ? ImEventKind.BOT_TASK_DONE : ImEventKind.BOT_TASK_FAILED);
        String title = outcome.routine()
                ? "例行任务 · " + outcome.title()
                : (outcome.completed() ? "Bot 任务完成 · " + outcome.botName() : "Bot 任务失败 · " + outcome.botName());
        String content = outcome.completed()
                ? clip(outcome.output().isBlank() ? "任务「" + outcome.title() + "」已完成。" : outcome.output(), 2400)
                : "任务「" + outcome.title() + "」执行失败（" + outcome.finalStatus() + "）：" + clip(outcome.errorDetail(), 600);
        broadcastEvent(kind, title, content, List.of(), List.of());
    }

    public void notifyFlow(FlowOrchestrator.FlowNotice notice) {
        if ("FLOW_HUMAN".equals(notice.kind())) {
            InteractionRef ref =
                    write(() -> store.registerInteraction("F", "FLOW", notice.itemId(), "", notice.itemTitle()));
            var buttons = new ArrayList<ActionButton>();
            if (notice.options().isEmpty()) {
                buttons.add(new ActionButton("通过继续", "flow_decide", ref.shortCode(), "", ButtonStyle.PRIMARY));
            } else {
                for (String opt : notice.options()) {
                    buttons.add(new ActionButton(opt, "flow_decide", ref.shortCode(), opt, ButtonStyle.PRIMARY));
                }
            }
            String md = "流水线 **「" + notice.flowName() + "」** 事项 **「" + notice.itemTitle() + "」** 停在节点 **"
                    + notice.nodeName() + "**。\n\n" + notice.detail()
                    + "\n\n可点击按钮处理，或回复 `/approve " + ref.shortCode()
                    + (notice.options().isEmpty() ? "" : " " + notice.options().getFirst()) + "`。";
            broadcastEvent(ImEventKind.FLOW_HUMAN, "流水线等待把关 · #" + ref.shortCode(), md, buttons, List.of());
        } else {
            String title = "FLOW_DONE".equals(notice.kind()) ? "流水线已完成" : "流水线异常结束";
            String md = "流水线 **「" + notice.flowName() + "」** 事项 **「" + notice.itemTitle() + "」**：" + notice.detail();
            broadcastEvent(ImEventKind.FLOW_DONE, title, md, List.of(), List.of());
        }
    }

    public void notifyPendingCommand(CommandExecution cmd) {
        InteractionRef ref =
                write(() -> store.registerInteraction("A", "COMMAND", cmd.id(), "", clip(cmd.command(), 120)));
        var buttons = List.of(
                new ActionButton("批准 #" + ref.shortCode(), "approve_cmd", ref.shortCode(), "", ButtonStyle.PRIMARY),
                new ActionButton("拒绝 #" + ref.shortCode(), "reject_cmd", ref.shortCode(), "", ButtonStyle.DANGER));
        String md = "有命令等待审批（编号 `#" + ref.shortCode() + "`）：\n\n"
                + "**命令**：`" + clip(cmd.command(), 400) + "`\n"
                + "**目录**：`" + cmd.directory() + "`\n"
                + "**用途**：" + clip(cmd.purpose(), 200)
                + "\n\n点击按钮，或回复 `/approve " + ref.shortCode() + "` / `/reject " + ref.shortCode() + "`。";
        broadcastEvent(ImEventKind.APPROVAL_PENDING, "命令待审批 · #" + ref.shortCode(), md, buttons, List.of());
    }

    public void notifyPendingQuestion(Question q) {
        InteractionRef ref =
                write(() -> store.registerInteraction("Q", "QUESTION", q.id(), "", clip(q.question(), 120)));
        var buttons = new ArrayList<ActionButton>();
        var optsText = new StringBuilder();
        for (int i = 0; i < q.options().size(); i++) {
            var opt = q.options().get(i);
            optsText.append(i + 1).append(". **").append(opt.label()).append("**");
            if (!opt.description().isBlank()) optsText.append(" — ").append(opt.description());
            optsText.append('\n');
            buttons.add(new ActionButton(opt.label(), "answer_q", ref.shortCode(), opt.label(), ButtonStyle.PRIMARY));
        }
        buttons.add(new ActionButton("跳过", "skip_q", ref.shortCode(), "", ButtonStyle.DEFAULT));
        String md = "AI 向你提问（编号 `#" + ref.shortCode() + "`）：\n\n"
                + q.question() + "\n\n" + optsText
                + "\n点击选项按钮，或回复 `/answer " + ref.shortCode() + " 你的回答`。";
        broadcastEvent(ImEventKind.QUESTION_PENDING, "AI 提问等待回复 · #" + ref.shortCode(), md, buttons, List.of());
    }

    /** 供模型内置工具 {@code send_im_notification} 调用。 */
    public String notifyFromTool(String channelHint, String title, String message, String attachmentPath) {
        List<ChannelConfig> channels = store.listChannels().stream()
                .filter(c -> c.enabled() && c.subscribes(ImEventKind.TOOL_NOTIFY))
                .filter(c -> channelHint == null
                        || channelHint.isBlank()
                        || c.name().toLowerCase(Locale.ROOT).contains(channelHint.toLowerCase(Locale.ROOT))
                        || c.platform().name().equalsIgnoreCase(channelHint)
                        || c.platform().label().toLowerCase(Locale.ROOT).contains(channelHint.toLowerCase(Locale.ROOT)))
                .toList();
        if (channels.isEmpty()) {
            return "未找到已启用且订阅工具通知的 IM 渠道（请先在「设置 → IM 渠道」配置并启用渠道）。";
        }
        List<OutboundAttachment> attachments = loadOutboundAttachment(attachmentPath);
        int sent = 0;
        var details = new ArrayList<String>();
        for (ChannelConfig ch : channels) {
            for (Peer peer : store.listPushPeers(ch.id())) {
                SendResult res = sendToPeerSync(
                        ch,
                        peer,
                        ImEventKind.TOOL_NOTIFY.name(),
                        new OutboundMessage(
                                peer.peerType(),
                                peer.peerId(),
                                title.isBlank() ? "Bot 主动通知" : title,
                                message,
                                message,
                                "",
                                peer.contextToken(),
                                List.of(),
                                attachments,
                                "",
                                true));
                if (res.success()) sent++;
                else details.add(ch.name() + "/" + peer.displayName() + " 失败: " + res.detail());
            }
        }
        if (sent == 0) {
            return "未能送达任何已授权 IM 对象。" + String.join("; ", details);
        }
        return "已向 " + sent + " 个 IM 对象发送通知" + (details.isEmpty() ? "。" : "（部分失败：" + String.join("; ", details) + "）");
    }

    /**
     * SettingsService 扩展钩子：
     * 1. 为 IM 独立 Bot 会话注入 Bot 人设、资料库、技能与长期记忆（不写入桌面 Bot 主聊天时间线）；
     * 2. 监听 IM 独立会话与定时自动化会话的 Run 终态，触发回复/推送。
     */
    public RunExtension decorateSession(Session session, RunExtension existing) {
        SessionBinding imBinding = store.findSessionBySessionId(session.id());
        String botPrompt = "";
        Path botLibDir = null;
        if (imBinding != null && !imBinding.botId().isBlank()) {
            try {
                Bot bot = botStore.getBot(imBinding.botId());
                botPrompt = buildIsolatedBotInstructions(bot);
                botLibDir = botLibraryRoot.resolve(bot.id());
            } catch (RuntimeException ignored) {
                // Bot may have been removed; continue as standard session.
            }
        }
        final String extraInstructions = botPrompt;
        final Path libDir = botLibDir;
        return new RunExtension() {
            @Override
            public String snapshot() {
                return existing.snapshot();
            }

            @Override
            public String instructions() {
                String base = existing.instructions();
                if (extraInstructions.isEmpty()) return base;
                if (base == null || base.isBlank()) return extraInstructions;
                return extraInstructions + "\n\n" + base;
            }

            @Override
            public void submitted(String runId) {
                existing.submitted(runId);
            }

            @Override
            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools tools = existing.open(runId, local, cancellation);
                if (libDir != null) {
                    Files.createDirectories(libDir);
                    tools = new BotLibraryTools(tools, libDir, (p, s) -> {});
                }
                return tools;
            }

            @Override
            public String context(TokenCounter counter, int maxTokens) {
                return existing.context(counter, maxTokens);
            }

            @Override
            public void settled(Run run) {
                existing.settled(run);
                onAnyRunSettled(session, run);
            }

            @Override
            public boolean allowSubagents() {
                return existing.allowSubagents();
            }

            @Override
            public boolean useDefaultGuidance() {
                return existing.useDefaultGuidance();
            }

            @Override
            public void close() {
                existing.close();
            }
        };
    }

    // --- ImChannelClient.Listener callbacks ---

    @Override
    public void onMessage(InboundMessage message) {
        if (closed) return;
        if (isDuplicateEvent(message.channelId(), message.rawEventId())) return;
        workers.execute(() -> handleInboundMessage(message));
    }

    @Override
    public void onCallback(InteractiveCallback callback) {
        if (closed) return;
        workers.execute(() -> handleInteractiveCallback(callback));
    }

    @Override
    public void onStateChanged(String channelId, ConnectionState state) {
        states.put(channelId, state);
    }

    @Override
    public void onPersistState(String channelId, Map<String, String> statePatch) {
        if (closed || statePatch == null || statePatch.isEmpty()) return;
        try {
            write(() -> {
                store.updateChannelState(channelId, statePatch);
                return null;
            });
        } catch (RuntimeException error) {
            log.debug("Could not persist IM channel state for {}: {}", channelId, error.getMessage());
        }
    }

    // --- Inbound handling ---

    private void handleInboundMessage(InboundMessage message) {
        ChannelConfig channel = store.findChannel(message.channelId());
        if (channel == null || !channel.enabled()) return;

        if (message.peerType() == PeerType.GROUP && channel.groupRequireMention() && !message.mentioned()) {
            return;
        }

        Peer authorized = store.findPeer(channel.id(), message.peerType(), message.peerId());
        if (authorized == null) {
            handleUnauthorizedPairing(channel, message);
            return;
        }
        write(() -> {
            store.touchPeer(
                    channel.id(), message.peerType(), message.peerId(), message.senderId(), message.replyToken());
            store.recordDelivery(
                    channel.id(),
                    "INBOUND",
                    "MESSAGE",
                    message.peerId(),
                    "SUCCESS",
                    clip(message.text(), 120),
                    message.senderName());
            return null;
        });

        String text = message.text().strip();
        if (text.startsWith("/")) {
            if (handleSlashCommand(channel, authorized, message, text)) return;
        }

        runConversationTurn(channel, authorized, message, text);
    }

    private void handleUnauthorizedPairing(ChannelConfig channel, InboundMessage message) {
        String code = String.format("%04d", random.nextInt(10_000));
        write(() -> store.createPairing(
                channel.id(),
                code,
                message.peerType(),
                message.peerId(),
                message.senderId(),
                message.senderName(),
                message.replyToken(),
                Instant.now().plus(PAIRING_TTL)));
        if (botOrchestrator != null) {
            botOrchestrator.pushNotice(
                    "IM_PAIRING",
                    "",
                    channel.name(),
                    "收到 IM 配对请求",
                    (message.senderName().isBlank() ? message.peerId() : message.senderName()) + " 请求连接，配对码 " + code
                            + "（请在「设置 → IM 渠道」确认）");
        }
        ImChannelClient client = clients.get(channel.id());
        if (client != null) {
            String hint = "当前对话尚未授权接入 Java Harness。\n\n"
                    + "配对码：**" + code + "**（5 分钟内有效）\n"
                    + "请打开桌面端「设置 → IM 渠道 → " + channel.name() + "」，输入该 4 位配对码确认放行。";
            client.send(new OutboundMessage(
                    message.peerType(),
                    message.peerId(),
                    "需要配对授权",
                    hint,
                    hint.replace("**", ""),
                    message.messageId(),
                    message.replyToken(),
                    List.of(),
                    List.of(),
                    "",
                    true));
        }
    }

    private boolean handleSlashCommand(ChannelConfig channel, Peer peer, InboundMessage message, String text) {
        String[] parts = text.split("\\s+", 3);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg1 = parts.length > 1 ? parts[1].strip() : "";
        String arg2 = parts.length > 2 ? parts[2].strip() : "";

        switch (cmd) {
            case "/help" -> {
                String help = """
                        **可用指令**
                        - `/new` — 重开当前窗口的独立新会话
                        - `/stop` — 停止当前正在运行的任务
                        - `/bot <名称>` — 切换当前窗口绑定的 Bot 人设（Bot 模式下生效）
                        - `/status` — 查看当前窗口状态与待处理审批/提问
                        - `/approve <编号> [分支]` — 批准命令、文件修改或通过流水线人工节点
                        - `/reject <编号>` — 拒绝命令或文件修改
                        - `/answer <编号> <内容>` — 回答 AI 提问
                        """;
                replySimple(channel, message, "IM 指令帮助", help);
                return true;
            }
            case "/new" -> {
                write(() -> {
                    store.deleteSession(channel.id(), peer.peerType(), peer.peerId());
                    return null;
                });
                replySimple(channel, message, "已开启新会话", "上下文已重置，下一条消息将在全新独立会话中开始。");
                return true;
            }
            case "/stop" -> {
                SessionBinding binding = store.findSession(channel.id(), peer.peerType(), peer.peerId());
                if (binding == null) {
                    replySimple(channel, message, "没有运行中任务", "当前窗口尚未创建会话。");
                    return true;
                }
                var snap = sessions.snapshot(binding.sessionId());
                Run active = snap.runs().stream()
                        .filter(r -> r.status().active())
                        .findFirst()
                        .orElse(null);
                if (active == null) {
                    replySimple(channel, message, "没有运行中任务", "当前没有正在执行的任务。");
                } else {
                    engine.cancel(active.id());
                    replySimple(channel, message, "已请求停止", "正在取消任务 `" + active.id() + "`。");
                }
                return true;
            }
            case "/bot" -> {
                if (!"BOT".equals(channel.targetMode())) {
                    replySimple(channel, message, "当前为工作区模式", "该渠道绑定的是普通工作区模式，不支持切换 Bot。");
                    return true;
                }
                if (arg1.isEmpty()) {
                    var names = botStore.listBots(false).stream().map(Bot::name).toList();
                    replySimple(channel, message, "可选 Bot 成员", "用法：`/bot <名称>`\n可选：" + String.join("、", names));
                    return true;
                }
                Bot found = botStore.listBots(false).stream()
                        .filter(b -> b.name().equalsIgnoreCase(arg1) || b.id().equals(arg1))
                        .findFirst()
                        .orElse(null);
                if (found == null) {
                    replySimple(channel, message, "未找到 Bot", "未找到名为「" + arg1 + "」的 Bot。");
                    return true;
                }
                write(() -> {
                    store.setPeerActiveBot(channel.id(), peer.peerType(), peer.peerId(), found.id());
                    store.deleteSession(channel.id(), peer.peerType(), peer.peerId());
                    return null;
                });
                replySimple(
                        channel,
                        message,
                        "已切换 Bot",
                        "当前窗口已切换为 **" + found.name() + "**（" + found.roleSummary() + "），并开启新独立会话。");
                return true;
            }
            case "/status" -> {
                var sb = new StringBuilder();
                sb.append("渠道：**")
                        .append(channel.name())
                        .append("**（")
                        .append(channel.platform().label())
                        .append("）\n");
                sb.append("模式：")
                        .append("BOT".equals(channel.targetMode()) ? "Bot 独立会话" : "普通工作区会话")
                        .append('\n');
                sb.append("远程审批：")
                        .append(channel.allowRemoteApproval() ? "已开启" : "已关闭")
                        .append('\n');
                List<InteractionRef> open = store.listOpenInteractions();
                if (!open.isEmpty()) {
                    sb.append("\n**待处理交互**：\n");
                    for (InteractionRef ref : open) {
                        sb.append("- `#")
                                .append(ref.shortCode())
                                .append("` [")
                                .append(ref.kind())
                                .append("] ")
                                .append(ref.summary())
                                .append('\n');
                    }
                }
                replySimple(channel, message, "运行状态", sb.toString());
                return true;
            }
            case "/approve" -> {
                String result = executeApprovalAction(channel, true, arg1, arg2);
                replySimple(channel, message, "审批结果", result);
                return true;
            }
            case "/reject" -> {
                String result = executeApprovalAction(channel, false, arg1, arg2);
                replySimple(channel, message, "审批结果", result);
                return true;
            }
            case "/answer" -> {
                String result = executeQuestionAnswer(arg1, arg2, false);
                replySimple(channel, message, "提问回复", result);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private void handleInteractiveCallback(InteractiveCallback callback) {
        ChannelConfig channel = store.findChannel(callback.channelId());
        if (channel == null || !channel.enabled()) return;
        Peer peer = store.findPeer(channel.id(), callback.peerType(), callback.peerId());
        ImChannelClient client = clients.get(channel.id());
        if (peer == null) {
            if (client != null) client.ackCallback(callback, "未授权的操作来源");
            return;
        }
        String result = switch (callback.action()) {
            case "approve_cmd" -> executeApprovalAction(channel, true, callback.targetId(), "");
            case "reject_cmd" -> executeApprovalAction(channel, false, callback.targetId(), "");
            case "apply_file" -> executeApprovalAction(channel, true, callback.targetId(), "");
            case "reject_file" -> executeApprovalAction(channel, false, callback.targetId(), "");
            case "flow_decide" -> executeApprovalAction(channel, true, callback.targetId(), callback.value());
            case "answer_q" -> executeQuestionAnswer(callback.targetId(), callback.value(), false);
            case "skip_q" -> executeQuestionAnswer(callback.targetId(), "", true);
            default -> "未识别的交互操作：" + callback.action();
        };
        if (client != null) {
            client.ackCallback(callback, clip(result, 60));
            client.send(new OutboundMessage(
                    callback.peerType(),
                    callback.peerId(),
                    "操作反馈",
                    result,
                    result,
                    callback.messageId(),
                    callback.replyToken().isBlank() ? peer.contextToken() : callback.replyToken(),
                    List.of(),
                    List.of(),
                    "",
                    true));
        }
    }

    private String executeApprovalAction(ChannelConfig channel, boolean approve, String codeOrId, String extra) {
        if (!channel.allowRemoteApproval()) {
            return "该渠道未开启「允许 IM 远程审批」权限，请在桌面端开启后再操作。";
        }
        if (codeOrId == null || codeOrId.isBlank()) {
            return "请指定待处理编号，例如 `/approve A1`。";
        }
        InteractionRef ref = store.findInteraction(codeOrId);
        if (ref == null) {
            return "未找到编号 `" + codeOrId + "` 对应的待处理项。";
        }
        try {
            return switch (ref.kind()) {
                case "COMMAND" -> {
                    CommandExecution cmd = approve ? commands.approve(ref.targetId()) : commands.reject(ref.targetId());
                    write(() -> {
                        store.resolveInteraction("COMMAND", ref.targetId());
                        return null;
                    });
                    yield (approve ? "已批准命令" : "已拒绝命令") + " `#" + ref.shortCode() + "`（当前状态：" + cmd.status() + "）。";
                }
                case "FILE_CHANGE" -> {
                    FileChange change =
                            approve ? fileChanges.apply(ref.targetId()) : fileChanges.reject(ref.targetId());
                    write(() -> {
                        store.resolveInteraction("FILE_CHANGE", ref.targetId());
                        return null;
                    });
                    yield (approve ? "已应用文件修改" : "已拒绝文件修改") + " `#" + ref.shortCode() + "`（" + change.path() + " → "
                            + change.status() + "）。";
                }
                case "FLOW" -> {
                    if (flowOrchestrator == null) yield "流水线服务未启用。";
                    var item = approve
                            ? flowOrchestrator.decide(ref.targetId(), extra, "通过 IM 渠道确认")
                            : flowOrchestrator.stop(ref.targetId());
                    write(() -> {
                        store.resolveInteraction("FLOW", ref.targetId());
                        return null;
                    });
                    yield (approve ? "已推进流水线" : "已停止流水线") + "「" + item.title() + "」（当前状态：" + item.status() + "）。";
                }
                default -> "不支持的审批类型：" + ref.kind();
            };
        } catch (HarnessException error) {
            return "操作失败：" + error.getMessage();
        }
    }

    private String executeQuestionAnswer(String codeOrId, String answerText, boolean skip) {
        if (codeOrId == null || codeOrId.isBlank()) {
            return "请指定提问编号，例如 `/answer Q1 你的回答`。";
        }
        InteractionRef ref = store.findInteraction(codeOrId);
        if (ref == null || !"QUESTION".equals(ref.kind())) {
            return "未找到编号 `" + codeOrId + "` 对应的 AI 提问。";
        }
        try {
            if (skip) {
                questions.skip(ref.targetId());
                write(() -> {
                    store.resolveInteraction("QUESTION", ref.targetId());
                    return null;
                });
                return "已跳过提问 `#" + ref.shortCode() + "`，AI 将自行判断继续执行。";
            }
            if (answerText == null || answerText.isBlank()) {
                return "请在编号后填写回答内容，例如 `/answer " + ref.shortCode() + " 方案 A`。";
            }
            Question q = questions.answer(ref.targetId(), List.of(), answerText);
            write(() -> {
                store.resolveInteraction("QUESTION", ref.targetId());
                return null;
            });
            return "已提交回答到 `#" + ref.shortCode() + "`（状态：" + q.status() + "），AI 继续处理中。";
        } catch (HarnessException error) {
            return "提交回答失败：" + error.getMessage();
        }
    }

    private void runConversationTurn(ChannelConfig channel, Peer peer, InboundMessage message, String text) {
        ImChannelClient client = clients.get(channel.id());
        if (client == null) return;

        // Upload any inbound images/files via ComposerInputService.
        var uploadedIds = new ArrayList<String>();
        for (InboundAttachment att : message.attachments()) {
            if (att.bytes() == null || att.bytes().length == 0) continue;
            try {
                var saved = composerInputs.upload(att.filename(), att.bytes());
                uploadedIds.add(saved.id());
            } catch (RuntimeException error) {
                log.debug("Skipped unsupported IM attachment {}: {}", att.filename(), error.getMessage());
            }
        }
        String prompt = text;
        if (prompt.isEmpty() && !uploadedIds.isEmpty()) {
            prompt = "请查看我发送的附件并回复。";
        }
        if (prompt.isEmpty()) return;

        SessionBinding binding = resolveOrCreateSession(channel, peer);
        ModelSelection selection = resolveModelSelection(channel, binding.botId());
        ApprovalMode approvalMode = resolveApprovalMode(channel, binding.botId());
        RunInput runInput = uploadedIds.isEmpty()
                ? RunInput.EMPTY
                : composerInputs.resolve(binding.sessionId(), List.of(), uploadedIds);

        client.sendTyping(message.peerType(), message.peerId(), message.replyToken());
        String streamingMsgId = "";
        if (client.supportsStreamingUpdate()) {
            SendResult placeholder = client.send(new OutboundMessage(
                    message.peerType(),
                    message.peerId(),
                    "",
                    "正在思考与处理中…",
                    "正在思考与处理中…",
                    message.messageId(),
                    message.replyToken(),
                    List.of(),
                    List.of(),
                    "st_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    false));
            if (placeholder.success()) streamingMsgId = placeholder.externalMessageId();
        }

        try {
            var submission = engine.submit(
                    binding.sessionId(),
                    UUID.randomUUID().toString(),
                    prompt,
                    "NORMAL",
                    selection,
                    approvalMode,
                    runInput);
            Run run = submission.run();
            var active = new ActiveImRun(
                    channel.id(),
                    message.peerType(),
                    message.peerId(),
                    message.messageId(),
                    message.replyToken(),
                    streamingMsgId,
                    binding.sessionId());
            activeRuns.put(run.id(), active);
            workers.execute(() -> streamProgressLoop(run.id(), active, client));
        } catch (HarnessException error) {
            String errText = "无法提交请求：" + error.getMessage();
            if (!streamingMsgId.isBlank()) {
                client.updateMessage(
                        streamingMsgId,
                        new OutboundMessage(
                                message.peerType(),
                                message.peerId(),
                                "处理失败",
                                errText,
                                errText,
                                message.messageId(),
                                message.replyToken(),
                                List.of(),
                                List.of(),
                                streamingMsgId,
                                true));
            } else {
                replySimple(channel, message, "处理失败", errText);
            }
        }
    }

    private void streamProgressLoop(String runId, ActiveImRun active, ImChannelClient client) {
        String lastSent = "";
        while (!closed && activeRuns.containsKey(runId)) {
            try {
                Thread.sleep(1300);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!activeRuns.containsKey(runId)) return;
            try {
                Run current = sessions.run(runId);
                if (!current.status().active()) return;
                if (client.supportsStreamingUpdate()
                        && !active.streamingMessageId().isBlank()) {
                    String out = SecretRedactor.redact(current.output());
                    if (!out.isBlank() && out.length() > lastSent.length() + 12) {
                        lastSent = out;
                        String preview = clip(out, 3200) + "\n\n_（生成中…）_";
                        client.updateMessage(
                                active.streamingMessageId(),
                                new OutboundMessage(
                                        active.peerType(),
                                        active.peerId(),
                                        "",
                                        preview,
                                        preview,
                                        active.replyToMessageId(),
                                        active.replyToken(),
                                        List.of(),
                                        List.of(),
                                        active.streamingMessageId(),
                                        false));
                    }
                } else {
                    client.sendTyping(active.peerType(), active.peerId(), active.replyToken());
                }
            } catch (RuntimeException ignored) {
                return;
            }
        }
    }

    private void onAnyRunSettled(Session session, Run run) {
        ActiveImRun active = activeRuns.remove(run.id());
        if (active != null) {
            workers.execute(() -> deliverImRunFinal(active, run));
            return;
        }
        // Check if this was a scheduled Automation run.
        workers.execute(() -> maybeNotifyAutomationRun(session, run));
    }

    private void deliverImRunFinal(ActiveImRun active, Run run) {
        ChannelConfig channel = store.findChannel(active.channelId());
        ImChannelClient client = clients.get(active.channelId());
        if (channel == null || client == null) return;
        Peer peer = store.findPeer(active.channelId(), active.peerType(), active.peerId());
        String token = !active.replyToken().isBlank() ? active.replyToken() : (peer == null ? "" : peer.contextToken());

        String output =
                SecretRedactor.redact(run.output() == null ? "" : run.output().strip());
        String body;
        if (run.status() == RunStatus.COMPLETED) {
            body = output.isBlank() ? "（已完成，无文本输出）" : output;
        } else {
            body = (output.isBlank() ? "" : output + "\n\n")
                    + "任务结束（状态：" + run.status().name()
                    + (run.detail().isBlank() ? "" : "，" + SecretRedactor.redact(run.detail())) + "）。";
        }
        var outbound = new OutboundMessage(
                active.peerType(),
                active.peerId(),
                "",
                body,
                body,
                active.replyToMessageId(),
                token,
                List.of(),
                List.of(),
                active.streamingMessageId(),
                true);
        SendResult result;
        if (client.supportsStreamingUpdate() && !active.streamingMessageId().isBlank() && body.length() <= 3500) {
            result = client.updateMessage(active.streamingMessageId(), outbound);
            if (!result.success()) result = client.send(outbound);
        } else {
            result = client.send(outbound);
        }
        SendResult finalResult = result;
        write(() -> {
            store.recordDelivery(
                    channel.id(),
                    "OUTBOUND",
                    "REPLY",
                    active.peerId(),
                    finalResult.success() ? "SUCCESS" : "FAILED",
                    clip(body, 120),
                    finalResult.detail());
            return null;
        });

        // If any pending file changes await approval on this completed run, offer interactive buttons.
        if (run.status() == RunStatus.COMPLETED && channel.allowRemoteApproval()) {
            try {
                for (FileChange change : fileChanges.list(run.id())) {
                    if (!"PENDING".equals(change.status())) continue;
                    InteractionRef ref = write(() -> store.registerInteraction(
                            "C", "FILE_CHANGE", change.id(), channel.id(), change.operation() + " " + change.path()));
                    var buttons = List.of(
                            new ActionButton(
                                    "应用修改 #" + ref.shortCode(), "apply_file", ref.shortCode(), "", ButtonStyle.PRIMARY),
                            new ActionButton(
                                    "拒绝 #" + ref.shortCode(), "reject_file", ref.shortCode(), "", ButtonStyle.DANGER));
                    String fcMsg = "待审核文件修改（`#" + ref.shortCode() + "`）：`" + change.path() + "`（" + change.operation()
                            + "）。\n可点击按钮或回复 `/approve " + ref.shortCode() + "` / `/reject " + ref.shortCode() + "`。";
                    client.send(new OutboundMessage(
                            active.peerType(),
                            active.peerId(),
                            "文件修改待审核",
                            fcMsg,
                            fcMsg,
                            "",
                            token,
                            buttons,
                            List.of(),
                            "",
                            true));
                }
            } catch (RuntimeException ignored) {
                // Best-effort file change card.
            }
        }
    }

    private void maybeNotifyAutomationRun(Session session, Run run) {
        if (automationStore == null) return;
        try {
            // Automation sessions are titled "<Automation Name> · MM-dd HH:mm" and recorded in harness_automation_run.
            for (var auto : automationStore.list()) {
                var runs = automationStore.executions(auto.id(), 5);
                boolean match = runs.stream()
                        .anyMatch(
                                r -> run.id().equals(r.runId()) || session.id().equals(r.sessionId()));
                if (!match) continue;
                String title = "定时自动化" + (run.status() == RunStatus.COMPLETED ? "完成" : "失败") + " · " + auto.name();
                String out = run.status() == RunStatus.COMPLETED
                        ? clip(run.output().isBlank() ? "执行完成。" : run.output(), 2400)
                        : "执行状态：" + run.status().name() + (run.detail().isBlank() ? "" : " — " + run.detail());
                broadcastEvent(ImEventKind.AUTOMATION, title, out, List.of(), List.of());
                return;
            }
        } catch (RuntimeException ignored) {
            // Best-effort automation check.
        }
    }

    private SessionBinding resolveOrCreateSession(ChannelConfig channel, Peer peer) {
        SessionBinding existing = store.findSession(channel.id(), peer.peerType(), peer.peerId());
        if (existing != null) {
            try {
                sessions.snapshot(existing.sessionId());
                return existing;
            } catch (HarnessException missing) {
                // Session was deleted; create a fresh one below.
            }
        }
        String botId = "";
        String workspaceId = channel.targetWorkspaceId();
        String titlePrefix = "IM · " + channel.name();
        if ("BOT".equals(channel.targetMode())) {
            botId = !peer.activeBotId().isBlank() ? peer.activeBotId() : channel.targetBotId();
            if (botId.isBlank()) {
                Bot mainBot = botStore.findMainBot();
                if (mainBot != null) botId = mainBot.id();
            }
            if (!botId.isBlank()) {
                try {
                    Bot bot = botStore.getBot(botId);
                    workspaceId = bot.workspaceId();
                    titlePrefix = "IM · " + bot.name();
                } catch (HarnessException ignored) {
                    botId = "";
                }
            }
        }
        String finalWorkspaceId = workspaceId;
        String finalBotId = botId;
        String title =
                clip(titlePrefix + " · " + (peer.displayName().isBlank() ? peer.peerId() : peer.displayName()), 96);
        String sessionId = write(() -> {
            Session created = finalWorkspaceId == null || finalWorkspaceId.isBlank()
                    ? sessions.createSession(title)
                    : sessions.createSessionInWorkspace(title, finalWorkspaceId);
            store.saveSession(channel.id(), peer.peerType(), peer.peerId(), created.id(), finalBotId);
            return created.id();
        });
        return new SessionBinding(channel.id(), peer.peerType(), peer.peerId(), sessionId, finalBotId, Instant.now());
    }

    private ModelSelection resolveModelSelection(ChannelConfig channel, String botId) {
        if ("BOT".equals(channel.targetMode()) && botId != null && !botId.isBlank()) {
            try {
                Bot bot = botStore.getBot(botId);
                String profile = bot.chatProfileId().isBlank() ? channel.modelProfileId() : bot.chatProfileId();
                return new ModelSelection(profile.isBlank() ? "default" : profile, bot.chatReasoningEffort());
            } catch (HarnessException ignored) {
                // Fallback below.
            }
        }
        String profile = channel.modelProfileId().isBlank() ? "default" : channel.modelProfileId();
        return new ModelSelection(profile, null);
    }

    private ApprovalMode resolveApprovalMode(ChannelConfig channel, String botId) {
        if ("BOT".equals(channel.targetMode()) && botId != null && !botId.isBlank()) {
            try {
                Bot bot = botStore.getBot(botId);
                return ApprovalMode.valueOf(normalizeApprovalMode(bot.approvalMode()));
            } catch (RuntimeException ignored) {
                // Fallback below.
            }
        }
        return ApprovalMode.valueOf(normalizeApprovalMode(channel.approvalMode()));
    }

    private String buildIsolatedBotInstructions(Bot bot) {
        var sb = new StringBuilder();
        sb.append("你是 ")
                .append(bot.name())
                .append("（")
                .append(bot.roleSummary())
                .append("）。");
        sb.append("你正在通过独立隔离的 IM 会话与用户直接沟通，回复请清晰简洁、适合移动端与即时通讯阅读。\n\n");
        if (!bot.systemPrompt().isBlank()) sb.append(bot.systemPrompt()).append("\n\n");
        var facts = botStore.facts("BOT", bot.id());
        if (!facts.isEmpty()) {
            sb.append("【长期记忆与偏好】\n");
            for (var fact : facts.stream().limit(20).toList()) {
                sb.append("- ").append(fact.content()).append('\n');
            }
            sb.append('\n');
        }
        var playbooks = botStore.playbooks(bot.id());
        if (!playbooks.isEmpty()) {
            sb.append("【SOP 做法参考】\n");
            for (var pb : playbooks.stream().limit(8).toList()) {
                sb.append("- ")
                        .append(pb.name())
                        .append("：")
                        .append(clip(pb.steps(), 200))
                        .append('\n');
            }
        }
        return sb.toString().strip();
    }

    private void broadcastEvent(
            ImEventKind kind,
            String title,
            String markdown,
            List<ActionButton> buttons,
            List<OutboundAttachment> attachments) {
        String safeTitle = SecretRedactor.redact(title);
        String safeBody = SecretRedactor.redact(markdown);
        workers.execute(() -> {
            for (ChannelConfig ch : store.listChannels()) {
                if (!ch.enabled() || !ch.subscribes(kind)) continue;
                for (Peer peer : store.listPushPeers(ch.id())) {
                    sendToPeerSync(
                            ch,
                            peer,
                            kind.name(),
                            new OutboundMessage(
                                    peer.peerType(),
                                    peer.peerId(),
                                    safeTitle,
                                    safeBody,
                                    safeBody,
                                    "",
                                    peer.contextToken(),
                                    buttons,
                                    attachments,
                                    "",
                                    true));
                }
            }
        });
    }

    private void replySimple(ChannelConfig channel, InboundMessage inbound, String title, String markdown) {
        ImChannelClient client = clients.get(channel.id());
        if (client == null) return;
        String safeMd = SecretRedactor.redact(markdown);
        client.send(new OutboundMessage(
                inbound.peerType(),
                inbound.peerId(),
                title,
                safeMd,
                safeMd.replace("**", "").replace("`", ""),
                inbound.messageId(),
                inbound.replyToken(),
                List.of(),
                List.of(),
                "",
                true));
    }

    private void sendToPeerAsync(ChannelConfig channel, Peer peer, String eventKind, OutboundMessage message) {
        workers.execute(() -> sendToPeerSync(channel, peer, eventKind, message));
    }

    private SendResult sendToPeerSync(ChannelConfig channel, Peer peer, String eventKind, OutboundMessage rawMessage) {
        ImChannelClient client = clients.get(channel.id());
        if (client == null) {
            if (channel.enabled()) {
                startClient(channel);
                client = clients.get(channel.id());
            }
        }
        if (client == null) {
            SendResult fail = SendResult.fail("渠道未启用或未初始化");
            write(() -> {
                store.recordDelivery(
                        channel.id(),
                        "OUTBOUND",
                        eventKind,
                        peer.peerId(),
                        "FAILED",
                        rawMessage.title(),
                        fail.detail());
                return null;
            });
            return fail;
        }
        var safeMsg = new OutboundMessage(
                rawMessage.peerType(),
                rawMessage.peerId(),
                SecretRedactor.redact(rawMessage.title()),
                SecretRedactor.redact(rawMessage.markdownText()),
                SecretRedactor.redact(rawMessage.plainText()),
                rawMessage.replyToMessageId(),
                rawMessage.replyToken(),
                rawMessage.buttons(),
                rawMessage.attachments(),
                rawMessage.streamingId(),
                rawMessage.streamingFinish());
        SendResult result = client.send(safeMsg);
        write(() -> {
            store.recordDelivery(
                    channel.id(),
                    "OUTBOUND",
                    eventKind,
                    peer.peerId(),
                    result.success() ? "SUCCESS" : "FAILED",
                    clip(safeMsg.title().isBlank() ? safeMsg.effectivePlainText() : safeMsg.title(), 120),
                    result.detail());
            return null;
        });
        return result;
    }

    private List<OutboundAttachment> loadOutboundAttachment(String attachmentPath) {
        if (attachmentPath == null || attachmentPath.isBlank()) return List.of();
        try {
            Path path = Path.of(attachmentPath.strip()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) return List.of();
            long size = Files.size(path);
            if (size <= 0 || size > 10 * 1024 * 1024) return List.of();
            byte[] bytes = Files.readAllBytes(path);
            String name = path.getFileName().toString();
            String lower = name.toLowerCase(Locale.ROOT);
            boolean isImage = lower.endsWith(".png")
                    || lower.endsWith(".jpg")
                    || lower.endsWith(".jpeg")
                    || lower.endsWith(".gif")
                    || lower.endsWith(".webp");
            String mediaType = lower.endsWith(".png")
                    ? "image/png"
                    : (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
                            ? "image/jpeg"
                            : lower.endsWith(".gif")
                                    ? "image/gif"
                                    : lower.endsWith(".webp") ? "image/webp" : "application/octet-stream";
            return List.of(new OutboundAttachment(name, mediaType, bytes, isImage));
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private void restartClient(ChannelConfig channel) {
        stopClient(channel.id());
        if (channel.enabled() && !closed) {
            startClient(channel);
        } else {
            states.put(channel.id(), ConnectionState.disconnected("已停用"));
        }
    }

    private void startClient(ChannelConfig channel) {
        ImChannelClient client = clientFactory.create(channel);
        clients.put(channel.id(), client);
        states.put(channel.id(), ConnectionState.connecting("正在启动…"));
        try {
            client.start(this);
        } catch (RuntimeException error) {
            states.put(channel.id(), ConnectionState.error("启动失败：" + error.getMessage(), Instant.now()));
        }
    }

    private void stopClient(String channelId) {
        ImChannelClient old = clients.remove(channelId);
        if (old != null) {
            try {
                old.close();
            } catch (RuntimeException ignored) {
                // Best-effort close.
            }
        }
    }

    private ChannelView toView(ChannelConfig ch) {
        var secretsConfigured = new LinkedHashMap<String, Boolean>();
        ch.secrets().forEach((k, v) -> secretsConfigured.put(k, v != null && !v.isBlank()));
        ConnectionState conn = states.getOrDefault(
                ch.id(), ch.enabled() ? ConnectionState.disconnected("未连接") : ConnectionState.disconnected("已停用"));
        return new ChannelView(
                ch.id(),
                ch.name(),
                ch.platform().name(),
                ch.platform().label(),
                ch.enabled(),
                ch.targetMode(),
                ch.targetBotId(),
                ch.targetWorkspaceId(),
                ch.modelProfileId(),
                ch.approvalMode(),
                ch.groupRequireMention(),
                ch.allowRemoteApproval(),
                ch.config(),
                secretsConfigured,
                ch.subscribedEvents(),
                ch.revision(),
                ch.createdAt(),
                ch.updatedAt(),
                conn,
                store.listPeers(ch.id()).size(),
                store.listPairings(ch.id()));
    }

    private boolean isDuplicateEvent(String channelId, String eventId) {
        if (eventId == null || eventId.isBlank()) return false;
        String key = channelId + ":" + eventId;
        Instant now = Instant.now();
        if (seenEvents.size() > MAX_SEEN_EVENTS) {
            Instant cutoff = now.minus(Duration.ofMinutes(10));
            seenEvents.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
        }
        return seenEvents.putIfAbsent(key, now) != null;
    }

    private static Map<String, String> cleanMap(Map<String, String> input) {
        if (input == null || input.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, String>();
        input.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) out.put(k.strip(), v.strip());
        });
        return out;
    }

    private static String normalizeApprovalMode(String raw) {
        if (raw == null || raw.isBlank()) return "SMART";
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        if (Set.of("MANUAL", "SMART", "FULL_ACCESS").contains(upper)) return upper;
        return "SMART";
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private <T> T write(Supplier<T> work) {
        synchronized (sessions) {
            return tx.execute(status -> work.get());
        }
    }

    @Override
    public void close() {
        closed = true;
        for (String id : List.copyOf(clients.keySet())) {
            stopClient(id);
        }
        workers.shutdownNow();
    }
}
