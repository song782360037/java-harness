package dev.javaharness.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.bot.BotStore.BotFile;
import dev.javaharness.adapters.bot.BotStore.BotLimits;
import dev.javaharness.adapters.bot.BotStore.Entry;
import dev.javaharness.adapters.bot.BotStore.Fact;
import dev.javaharness.adapters.bot.BotStore.MiniApp;
import dev.javaharness.adapters.bot.BotStore.Playbook;
import dev.javaharness.adapters.bot.BotStore.Routine;
import dev.javaharness.adapters.bot.BotStore.Summary;
import dev.javaharness.adapters.bot.BotStore.Task;
import dev.javaharness.adapters.command.CommandService;
import dev.javaharness.adapters.settings.LocalSecretCipher;
import dev.javaharness.adapters.settings.ModelProfile;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.run.RunInput;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bot 运行协调器：
 * 1. 维护每个 Bot 的聊天循环、真流式快照、多模态附件与回复中排队队列（Queued）；
 * 2. 协调聊天与后台动手任务的并发限流、超时保护、双轨长期记忆、静默跨 Bot 委派与灵动岛动态通知；
 * 3. RunExtension 装配委托给 {@link BotRunDecorator}，静默监测委托给 {@link BotSilenceMonitor}，
 *    聊天工具写操作委托给 {@link BotToolActionHandler}。
 * 锁序：BotOrchestrator → AgentEngine → SessionStore，存储事务内不回调调度器。
 */
public final class BotOrchestrator implements BotChatTools.Actions, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(BotOrchestrator.class);
    private static final int COMPACT_THRESHOLD = 36;
    private static final int COMPACT_KEEP_RECENT = 14;
    private static final int MAX_NOTICES = 30;

    public record QueuedMessage(
            String id,
            String content,
            Long quoteSeq,
            String quotePreview,
            List<String> attachmentIds,
            String attachmentsJson,
            Instant queuedAt) {}

    public record PostResult(boolean queued, Entry entry, QueuedMessage queuedMessage) {}

    public record IslandNotice(
            long id, String kind, String botId, String botName, String title, String detail, Instant createdAt) {}

    public record ActiveChatStream(String botId, String runId, String status, String output) {}

    public record TaskOutcome(
            String taskId,
            String botId,
            String botName,
            String title,
            boolean routine,
            boolean completed,
            String finalStatus,
            String output,
            String errorDetail) {}

    private record ResolvedModel(ModelSelection selection, String modelLabel, String fallbackFrom) {}

    private record ActiveChat(String botId, String runId, String modelLabel, String fallbackFrom, boolean fromLan) {}

    private record PendingTaskLaunch(
            String taskId,
            String sessionId,
            String targetBotId,
            String externalAgentId,
            boolean useAcp,
            String playbookId,
            String instruction,
            ModelSelection selection,
            ApprovalMode approvalMode,
            boolean unattendedRun,
            boolean fromLan) {}

    private final BotStore store;
    private final SessionStore sessions;
    private final TransactionTemplate tx;
    private final AgentEngine engine;
    private final SettingsService settings;
    private final Path libraryRoot;
    private final ExecutorService async = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("harness-bot-task-deadlines").factory());

    private final Map<String, ActiveChat> activeChats = new HashMap<>();
    private final Map<String, List<QueuedMessage>> queuedByBot = new HashMap<>();
    private final java.util.Set<String> lanQueuedBotIds = new java.util.HashSet<>();
    private final Map<String, String> activeTaskRuns = new HashMap<>();
    private final Deque<PendingTaskLaunch> waitingTasks = new ArrayDeque<>();
    private final Map<String, ScheduledFuture<?>> taskTimers = new HashMap<>();
    private final Deque<IslandNotice> notices = new ArrayDeque<>();
    private final AtomicLong noticeSeq = new AtomicLong();
    private final ObjectMapper json = new ObjectMapper();
    private final BotSilenceMonitor silenceMonitor;
    private final BotRunDecorator runDecorator;
    private final BotToolActionHandler toolActions;

    private ExternalAgentRuns externalAgents;
    private MemoryService memories;
    private BotRoutineScheduler routines;
    private BotMiniAppService miniApps;
    private BotSkillService skillService;
    private CommandService commands;
    private ComposerInputService composerInputs;
    private LocalSecretCipher secretCipher;
    private UnattendedSubmissions unattended;
    private volatile java.util.function.Consumer<TaskOutcome> onTaskOutcome;
    private volatile boolean closed;

    public void useExternalAgents(ExternalAgentRuns externalAgents) {
        this.externalAgents = externalAgents;
        if (externalAgents != null) externalAgents.onSettled(this::onExternalRunSettled);
    }

    public void useMemories(MemoryService memories) {
        this.memories = memories;
    }

    public void useRoutines(BotRoutineScheduler routines) {
        this.routines = routines;
    }

    public void useMiniApps(BotMiniAppService miniApps) {
        this.miniApps = miniApps;
    }

    public void useSkills(BotSkillService skillService) {
        this.skillService = skillService;
    }

    public void useCommands(CommandService commands) {
        this.commands = commands;
        if (commands != null) {
            BotLimits limits = store.ensureLimits();
            commands.useMaxCommandTimeoutSeconds(limits.commandTimeoutSeconds());
        }
    }

    public void useComposerInputs(ComposerInputService composerInputs) {
        this.composerInputs = composerInputs;
    }

    public void useSecretCipher(LocalSecretCipher secretCipher) {
        this.secretCipher = secretCipher;
    }

    public void useUnattended(UnattendedSubmissions unattended) {
        this.unattended = unattended;
    }

    public void onTaskOutcome(java.util.function.Consumer<TaskOutcome> listener) {
        this.onTaskOutcome = listener;
    }

    private void onExternalRunSettled(Run run) {
        Task task = store.taskBySession(run.sessionId());
        if (task != null) {
            onTaskRunSettled(task.id(), run);
        }
    }

    public BotOrchestrator(
            BotStore store,
            SessionStore sessions,
            TransactionTemplate tx,
            AgentEngine engine,
            SettingsService settings,
            Path libraryRoot) {
        this.store = store;
        this.sessions = sessions;
        this.tx = tx;
        this.engine = engine;
        this.settings = settings;
        this.libraryRoot = libraryRoot.toAbsolutePath().normalize();
        this.silenceMonitor = new BotSilenceMonitor(store, sessions, engine);
        this.runDecorator = new BotRunDecorator(
                store,
                sessions,
                settings,
                this.libraryRoot,
                this,
                this::writeVoid,
                this::onChatRunSettled,
                this::onTaskRunSettled,
                () -> memories,
                () -> miniApps,
                () -> skillService,
                () -> commands,
                () -> secretCipher);
        this.toolActions = new BotToolActionHandler(
                store,
                sessions,
                settings,
                this::writeAny,
                this::pushNotice,
                this::cancelTask,
                () -> routines,
                () -> skillService);
        write(() -> {
            store.interruptActiveTasks();
            store.ensureMeta();
            store.ensureLimits();
            store.ensureWebSearchSettings();
            ensureMainBotLocked();
            return null;
        });
        deadlines.scheduleWithFixedDelay(this::checkModelSilence, 2, 2, TimeUnit.SECONDS);
    }

    /** 确保内置主 Bot 存在；在会话存储锁与事务内调用。 */
    private Bot ensureMainBotLocked() {
        Bot existing = store.findMainBot();
        if (existing != null) return existing;
        String chatSessionId = sessions.createSession("Bot · " + BotTemplates.DEFAULT_MAIN_NAME)
                .id();
        return store.insertBot(
                "",
                BotTemplates.DEFAULT_MAIN_NAME,
                BotTemplates.DEFAULT_MAIN_ROLE,
                BotTemplates.DEFAULT_MAIN_PROMPT,
                true,
                "orb",
                "#276649",
                true,
                "",
                "",
                null,
                "",
                null,
                "",
                ApprovalMode.SMART.name(),
                chatSessionId);
    }

    /** SettingsService 扩展钩子：识别 Bot 聊天会话与后台任务会话，注入对应工具与上下文。 */
    public RunExtension decorate(Session session, RunExtension existing) {
        Bot chatBot = store.findBotByChatSession(session.id());
        if (chatBot != null) {
            return runDecorator.decorateChat(chatBot, existing);
        }
        Task task = store.taskBySession(session.id());
        if (task != null) {
            return runDecorator.decorateTask(task, existing);
        }
        return existing;
    }

    /** 发送消息给指定 Bot（兼容旧签名）。 */
    public synchronized PostResult postMessage(
            String botId, String requestId, String content, Long quoteSeq, String attachmentsJson) {
        return postMessage(botId, requestId, content, quoteSeq, List.of(), attachmentsJson);
    }

    /** 发送消息给指定 Bot（支持多模态附件）：空闲立即发起聊天轮次，正在回复时进入排队队列。 */
    public synchronized PostResult postMessage(
            String botId,
            String requestId,
            String content,
            Long quoteSeq,
            List<String> attachmentIds,
            String fallbackAttachmentsJson) {
        return postMessage(botId, requestId, content, quoteSeq, attachmentIds, fallbackAttachmentsJson, "", false);
    }

    /** 发送消息给指定 Bot（支持多模态附件与「正在查看小程序」上下文注入）。 */
    public synchronized PostResult postMessage(
            String botId,
            String requestId,
            String content,
            Long quoteSeq,
            List<String> attachmentIds,
            String fallbackAttachmentsJson,
            String viewingMiniAppId,
            boolean fromMiniApp) {
        if (closed) throw new HarnessException("UNAVAILABLE", "服务正在停止");
        String text = content == null ? "" : content.strip();
        List<String> ids = attachmentIds == null
                ? List.of()
                : attachmentIds.stream()
                        .filter(s -> s != null && !s.isBlank())
                        .distinct()
                        .toList();
        if (text.isEmpty() && ids.isEmpty()) throw new HarnessException("INVALID", "消息或附件不能同时为空");
        if (text.length() > 20_000) throw new HarnessException("INVALID", "消息不能超过 20000 个字符");
        Bot bot = store.getBot(botId);
        if (bot.archived()) throw new HarnessException("CONFLICT", "该 Bot 已归档");

        if (requestId != null && !requestId.isBlank()) {
            Entry existing = store.entryByRequest(botId, requestId);
            if (existing != null) return new PostResult(false, existing, null);
        }

        String quotePreview = BotMessageSupport.resolveQuotePreview(store, botId, quoteSeq);
        BotMessageSupport.PreparedAttachments prepared = BotMessageSupport.prepareAttachments(
                bot, ids, fallbackAttachmentsJson, composerInputs, libraryRoot, json, this::writeVoid, store);
        String miniAppContextNote = BotMessageSupport.buildMiniAppContextNote(store, viewingMiniAppId, fromMiniApp);
        String combinedNote = BotMessageSupport.combineNotes(prepared.libraryNote(), miniAppContextNote);
        boolean fromLan = unattended != null && unattended.isLanCompanionContext();
        if (activeChats.containsKey(botId)) {
            var queued = new QueuedMessage(
                    UUID.randomUUID().toString(),
                    text,
                    quoteSeq,
                    quotePreview,
                    ids,
                    prepared.attachmentsJson(),
                    Instant.now());
            queuedByBot.computeIfAbsent(botId, key -> new ArrayList<>()).add(queued);
            if (fromLan) lanQueuedBotIds.add(botId);
            writeVoid(() -> store.bumpBotSeq(botId));
            return new PostResult(true, null, queued);
        }

        Entry entry = write(() -> store.appendEntry(
                botId,
                requestId,
                "USER",
                text,
                quoteSeq,
                quotePreview,
                prepared.attachmentsJson(),
                "[]",
                "",
                "",
                "",
                ""));
        String prompt = BotMessageSupport.buildUserPrompt(text, quoteSeq, quotePreview, combinedNote);
        startChatTurnLocked(bot, prompt, prepared.runInput(), ids, fromLan);
        return new PostResult(false, entry, null);
    }

    /** 停止 Bot 当前正在进行的聊天回复（保留已生成内容，不清空排队中的后续消息）。 */
    public synchronized void stopChat(String botId) {
        ActiveChat active = activeChats.get(botId);
        if (active != null && active.runId() != null) {
            try {
                engine.cancel(active.runId());
            } catch (RuntimeException error) {
                log.warn("Could not cancel bot chat run {}", active.runId(), error);
            }
        }
    }

    public synchronized boolean isReplying(String botId) {
        return activeChats.containsKey(botId);
    }

    public synchronized boolean hasLiveWork() {
        return !activeChats.isEmpty() || !activeTaskRuns.isEmpty();
    }

    public synchronized String activeChatRunId(String botId) {
        ActiveChat active = activeChats.get(botId);
        return active == null ? "" : active.runId();
    }

    /** 获取当前所有正在流式回复中的聊天输出快照，供 SSE 高频推送（不触发全量快照拉取）。 */
    public List<ActiveChatStream> activeChatSnapshots() {
        List<ActiveChat> copy;
        synchronized (this) {
            if (activeChats.isEmpty()) return List.of();
            copy = List.copyOf(activeChats.values());
        }
        var result = new ArrayList<ActiveChatStream>(copy.size());
        for (ActiveChat chat : copy) {
            try {
                Run run = sessions.run(chat.runId());
                result.add(new ActiveChatStream(
                        chat.botId(), run.id(), run.status().name(), run.output()));
            } catch (HarnessException ignored) {
                // Run not visible yet.
            }
        }
        return result;
    }

    public synchronized List<QueuedMessage> queuedMessages(String botId) {
        List<QueuedMessage> list = queuedByBot.get(botId);
        return list == null ? List.of() : List.copyOf(list);
    }

    public synchronized List<IslandNotice> recentNotices(long afterId) {
        return notices.stream().filter(n -> n.id() > afterId).toList();
    }

    public synchronized long latestNoticeId() {
        return noticeSeq.get();
    }

    public synchronized void pushNotice(String kind, String botId, String botName, String title, String detail) {
        long id = noticeSeq.incrementAndGet();
        notices.addLast(new IslandNotice(id, kind, botId, botName, title, detail, Instant.now()));
        while (notices.size() > MAX_NOTICES) notices.removeFirst();
        if (botId != null && !botId.isBlank()) {
            try {
                writeVoid(() -> store.bumpBotSeq(botId));
            } catch (RuntimeException ignored) {
                // Ignore if bot was just archived.
            }
        }
    }

    /** 限流上限被调高时，唤醒排队中的后台任务并更新命令超时上限。 */
    public void onLimitsUpdated() {
        BotLimits limits = store.ensureLimits();
        if (commands != null) {
            commands.useMaxCommandTimeoutSeconds(limits.commandTimeoutSeconds());
        }
        drainWaitingTasks();
    }

    @Override
    public Task startTask(
            String botId,
            String originBotId,
            String title,
            String instruction,
            String playbookId,
            String modelProfileId,
            boolean silentTargetChat) {
        return startTaskInternal(
                botId, originBotId, "", title, instruction, playbookId, modelProfileId, "", silentTargetChat);
    }

    @Override
    public Task startTask(
            String botId,
            String originBotId,
            String title,
            String instruction,
            String playbookId,
            String modelProfileId,
            String miniAppId,
            boolean silentTargetChat) {
        return startTaskInternal(
                botId, originBotId, "", title, instruction, playbookId, modelProfileId, miniAppId, silentTargetChat);
    }

    public Task startRoutineTask(
            String botId,
            String routineId,
            String title,
            String instruction,
            String playbookId,
            String modelProfileId) {
        return startTaskInternal(botId, botId, routineId, title, instruction, playbookId, modelProfileId, "", false);
    }

    private Task startTaskInternal(
            String botId,
            String originBotId,
            String routineId,
            String title,
            String instruction,
            String playbookId,
            String modelProfileId,
            String miniAppId,
            boolean silentTargetChat) {
        if (closed) throw new HarnessException("UNAVAILABLE", "服务正在停止");
        String cleanTitle =
                title == null ? "" : title.replaceAll("\\p{Cntrl}", " ").strip();
        if (cleanTitle.isEmpty()) cleanTitle = "后台任务";
        if (cleanTitle.length() > 120) cleanTitle = cleanTitle.substring(0, 120);
        String rawInstruction = instruction == null ? "" : instruction.strip();
        if (rawInstruction.isEmpty()) throw new HarnessException("INVALID", "任务指令不能为空");
        String cleanInstruction = BotMessageSupport.enrichWithMiniAppContext(store, rawInstruction, miniAppId);

        Bot targetBot = store.getBot(botId);
        boolean useAcp = externalAgents != null
                && !targetBot.externalAgentId().isBlank()
                && !targetBot.workspaceId().isBlank()
                && (modelProfileId == null || modelProfileId.isBlank());
        String chosenProfile =
                modelProfileId != null && !modelProfileId.isBlank() ? modelProfileId : targetBot.taskProfileId();
        ResolvedModel resolved = useAcp
                ? new ResolvedModel(ModelSelection.DEFAULT, "ACP · " + targetBot.externalAgentId(), "")
                : resolveModel(chosenProfile, targetBot.taskReasoningEffort());
        ApprovalMode approvalMode = BotMessageSupport.parseApprovalMode(targetBot.approvalMode());
        String finalTitle = cleanTitle;
        Task task = write(() -> {
            String sessionTitle = ("Bot任务 · " + targetBot.name() + " · " + finalTitle);
            if (sessionTitle.length() > 99) sessionTitle = sessionTitle.substring(0, 99);
            Session session = targetBot.workspaceId().isBlank()
                    ? sessions.createSession(sessionTitle)
                    : sessions.createSessionInWorkspace(sessionTitle, targetBot.workspaceId());
            return store.createTask(
                    targetBot.id(),
                    originBotId,
                    "",
                    routineId,
                    playbookId,
                    finalTitle,
                    cleanInstruction,
                    session.id(),
                    resolved.modelLabel(),
                    resolved.fallbackFrom(),
                    silentTargetChat);
        });

        boolean originFromLan;
        synchronized (this) {
            ActiveChat originChat = activeChats.get(originBotId);
            originFromLan = (unattended != null && unattended.isLanCompanionContext())
                    || (originChat != null && originChat.fromLan());
        }
        boolean originUnattended = unattended != null && unattended.isUnattendedContext();
        if (unattended != null) {
            if (originUnattended) unattended.markSessionUnattended(task.sessionId());
            if (originFromLan) unattended.markSessionLanCompanion(task.sessionId());
        }
        var launch = new PendingTaskLaunch(
                task.id(),
                task.sessionId(),
                targetBot.id(),
                targetBot.externalAgentId(),
                useAcp,
                playbookId == null ? "" : playbookId,
                cleanInstruction,
                resolved.selection(),
                approvalMode,
                originUnattended,
                originFromLan);

        boolean launchNow;
        int maxConcurrent = Math.max(1, store.ensureLimits().maxConcurrentTasks());
        synchronized (this) {
            if (activeTaskRuns.size() < maxConcurrent) {
                activeTaskRuns.put(task.id(), "");
                launchNow = true;
            } else {
                waitingTasks.addLast(launch);
                launchNow = false;
            }
        }
        if (launchNow) {
            launchTaskNow(launch);
        }
        return store.task(task.id());
    }

    private void launchTaskNow(PendingTaskLaunch launch) {
        try {
            SessionStore.Submission submission;
            if (launch.useAcp()) {
                Playbook playbook = launch.playbookId().isBlank() ? null : findPlaybookQuietly(launch.playbookId());
                String acpPrompt = playbook == null
                        ? launch.instruction()
                        : "按做法「" + playbook.name() + "」执行：\n" + playbook.steps() + "\n\n任务指令：\n" + launch.instruction();
                submission = externalAgents.submitDirect(
                        launch.sessionId(), UUID.randomUUID().toString(), acpPrompt, launch.externalAgentId());
            } else {
                Supplier<SessionStore.Submission> submit = () -> engine.submit(
                        launch.sessionId(),
                        UUID.randomUUID().toString(),
                        launch.instruction(),
                        "NORMAL",
                        launch.selection(),
                        launch.approvalMode());
                submission = unattended != null && (launch.unattendedRun() || launch.fromLan())
                        ? unattended.submitWithOrigin(
                                launch.sessionId(), true, launch.unattendedRun(), launch.fromLan(), submit)
                        : submit.get();
            }
            String runId = submission.run().id();
            int timeoutMinutes = Math.max(1, store.ensureLimits().taskTimeoutMinutes());
            synchronized (this) {
                activeTaskRuns.put(launch.taskId(), runId);
                ScheduledFuture<?> future =
                        deadlines.schedule(() -> timeoutTask(launch.taskId(), runId), timeoutMinutes, TimeUnit.MINUTES);
                taskTimers.put(launch.taskId(), future);
            }
            writeVoid(() -> store.updateTaskRun(launch.taskId(), runId, "RUNNING"));
        } catch (RuntimeException error) {
            synchronized (this) {
                activeTaskRuns.remove(launch.taskId());
                cancelTaskTimerLocked(launch.taskId());
            }
            String detail = error.getMessage() == null ? "无法启动后台任务" : error.getMessage();
            writeVoid(() -> store.finishTask(launch.taskId(), "FAILED", "", detail));
            drainWaitingTasks();
            throw error;
        }
    }

    private void timeoutTask(String taskId, String runId) {
        if (closed) return;
        synchronized (this) {
            if (!runId.equals(activeTaskRuns.get(taskId))) return;
        }
        log.warn("Bot background task {} timed out, cancelling run {}", taskId, runId);
        try {
            if (externalAgents != null && externalAgents.owns(runId)) {
                externalAgents.cancel(runId);
            } else {
                engine.cancel(runId);
            }
        } catch (RuntimeException error) {
            log.warn("Failed to cancel timed-out bot task {}", taskId, error);
        }
    }

    private void drainWaitingTasks() {
        if (closed) return;
        int maxConcurrent = Math.max(1, store.ensureLimits().maxConcurrentTasks());
        while (true) {
            PendingTaskLaunch next = null;
            synchronized (this) {
                if (activeTaskRuns.size() >= maxConcurrent) return;
                while (!waitingTasks.isEmpty()) {
                    PendingTaskLaunch candidate = waitingTasks.pollFirst();
                    Task current = store.task(candidate.taskId());
                    if ("QUEUED".equals(current.status())) {
                        activeTaskRuns.put(candidate.taskId(), "");
                        next = candidate;
                        break;
                    }
                }
            }
            if (next == null) return;
            try {
                launchTaskNow(next);
            } catch (RuntimeException error) {
                log.warn("Failed to launch queued bot task {}", next.taskId(), error);
            }
        }
    }

    private void cancelTaskTimerLocked(String taskId) {
        ScheduledFuture<?> future = taskTimers.remove(taskId);
        if (future != null) future.cancel(false);
    }

    public synchronized Task cancelTask(String taskId) {
        Task task = store.task(taskId);
        if (!"QUEUED".equals(task.status()) && !"RUNNING".equals(task.status())) {
            return task;
        }
        waitingTasks.removeIf(item -> item.taskId().equals(taskId));
        String runId = activeTaskRuns.remove(taskId);
        cancelTaskTimerLocked(taskId);
        if (runId == null || runId.isBlank()) runId = task.runId();
        if (runId != null && !runId.isBlank()) {
            try {
                if (externalAgents != null && externalAgents.owns(runId)) {
                    externalAgents.cancel(runId);
                } else {
                    engine.cancel(runId);
                }
            } catch (RuntimeException error) {
                log.warn("Could not cancel bot task run {}", runId, error);
            }
        }
        writeVoid(() -> {
            Task current = store.task(taskId);
            if ("QUEUED".equals(current.status()) || "RUNNING".equals(current.status())) {
                store.finishTask(taskId, "CANCELLED", current.summary(), "已手动取消");
            }
        });
        async.execute(this::drainWaitingTasks);
        return store.task(taskId);
    }

    // ---- BotChatTools.Actions delegation ----

    @Override
    public List<Bot> listBots() {
        return toolActions.listBots();
    }

    @Override
    public Bot resolveBot(String idOrName) {
        return toolActions.resolveBot(idOrName);
    }

    @Override
    public Bot createBot(
            String name, String roleSummary, String systemPrompt, String shape, String color, String workspaceId) {
        return toolActions.createBot(name, roleSummary, systemPrompt, shape, color, workspaceId);
    }

    @Override
    public Bot updateBotFromTool(
            String botIdOrName,
            String name,
            String roleSummary,
            String systemPrompt,
            String workspaceId,
            String approvalMode) {
        return toolActions.updateBotFromTool(botIdOrName, name, roleSummary, systemPrompt, workspaceId, approvalMode);
    }

    @Override
    public void archiveBotFromTool(String botIdOrName) {
        toolActions.archiveBotFromTool(botIdOrName);
    }

    @Override
    public Playbook savePlaybookFromTool(
            String botId, String id, String name, String whenToUse, String steps, String notes) {
        return toolActions.savePlaybookFromTool(botId, id, name, whenToUse, steps, notes);
    }

    @Override
    public void deletePlaybookFromTool(String botId, String playbookId) {
        toolActions.deletePlaybookFromTool(botId, playbookId);
    }

    @Override
    public String setModelFromTool(String callerBotId, String targetBotIdOrName, String scope, String modelProfileId) {
        return toolActions.setModelFromTool(callerBotId, targetBotIdOrName, scope, modelProfileId);
    }

    @Override
    public List<Entry> searchHistory(String botId, String query, int limit) {
        return toolActions.searchHistory(botId, query, limit);
    }

    @Override
    public List<Entry> readHistory(String botId, long aroundSeq, int window) {
        return toolActions.readHistory(botId, aroundSeq, window);
    }

    @Override
    public List<BotFile> listLibraryFiles(String botId) {
        return toolActions.listLibraryFiles(botId);
    }

    @Override
    public Routine createRoutineFromTool(
            String botId,
            String name,
            String instruction,
            String scheduleKind,
            String scheduleTime,
            Integer scheduleWeekday,
            String cron,
            String timezone,
            String playbookId,
            String modelProfileId) {
        return toolActions.createRoutineFromTool(
                botId,
                name,
                instruction,
                scheduleKind,
                scheduleTime,
                scheduleWeekday,
                cron,
                timezone,
                playbookId,
                modelProfileId);
    }

    @Override
    public Routine toggleRoutineFromTool(String botId, String routineId, boolean enabled) {
        return toolActions.toggleRoutineFromTool(botId, routineId, enabled);
    }

    @Override
    public void deleteRoutineFromTool(String botId, String routineId) {
        toolActions.deleteRoutineFromTool(botId, routineId);
    }

    @Override
    public Routine setRoutinePlaybookFromTool(String botId, String routineId, String playbookId) {
        return toolActions.setRoutinePlaybookFromTool(botId, routineId, playbookId);
    }

    @Override
    public List<Routine> listRoutinesFromTool(String botId) {
        return toolActions.listRoutinesFromTool(botId);
    }

    @Override
    public List<MiniApp> listAppsFromTool(String botId) {
        return toolActions.listAppsFromTool(botId);
    }

    @Override
    public Fact rememberFromTool(String botId, String scope, String text) {
        return toolActions.rememberFromTool(botId, scope, text);
    }

    @Override
    public void forgetFromTool(String botId, String factId) {
        toolActions.forgetFromTool(botId, factId);
    }

    @Override
    public Task stopTaskFromTool(String botId, String taskId) {
        return toolActions.stopTaskFromTool(botId, taskId);
    }

    @Override
    public String listBotLevelsFromTool() {
        return toolActions.listBotLevelsFromTool();
    }

    @Override
    public String installSkillFromTool(String botId, String targetBotIdOrName, String source) {
        return toolActions.installSkillFromTool(botId, targetBotIdOrName, source);
    }

    @Override
    public String removeSkillFromTool(String botId, String targetBotIdOrName, List<String> names) {
        return toolActions.removeSkillFromTool(botId, targetBotIdOrName, names);
    }

    // ---- Settlement, silence watchdog & compaction ----

    private void checkModelSilence() {
        if (closed || !hasLiveWork()) return;
        List<String> activeChatRunIds;
        List<String> activeTaskRunIds;
        synchronized (this) {
            activeChatRunIds = activeChats.values().stream()
                    .map(ActiveChat::runId)
                    .filter(id -> id != null && !id.isBlank())
                    .toList();
            activeTaskRunIds = activeTaskRuns.values().stream()
                    .filter(id -> id != null && !id.isBlank())
                    .toList();
        }
        silenceMonitor.checkRuns(activeChatRunIds, activeTaskRunIds, externalAgents);
    }

    private void startChatTurnLocked(
            Bot bot, String prompt, RunInput runInput, List<String> attachmentIds, boolean fromLan) {
        ResolvedModel resolved = resolveModel(bot.chatProfileId(), bot.chatReasoningEffort());
        RunInput effectiveInput = runInput == null ? RunInput.EMPTY : runInput;
        var submission = engine.submit(
                bot.chatSessionId(),
                UUID.randomUUID().toString(),
                prompt,
                "NORMAL",
                resolved.selection(),
                ApprovalMode.MANUAL,
                effectiveInput);
        if (composerInputs != null && attachmentIds != null && !attachmentIds.isEmpty()) {
            composerInputs.bind(submission.run().id(), attachmentIds);
        }
        activeChats.put(
                bot.id(),
                new ActiveChat(
                        bot.id(), submission.run().id(), resolved.modelLabel(), resolved.fallbackFrom(), fromLan));
        writeVoid(() -> store.bumpBotSeq(bot.id()));
    }

    private void onChatRunSettled(String botId, Run run) {
        synchronized (this) {
            ActiveChat finished = activeChats.remove(botId);
            boolean silenceTimeout = silenceMonitor.consumeTimedOut(run.id());
            String text = run.output() == null ? "" : run.output().strip();
            String modelLabel = finished != null ? finished.modelLabel() : run.model();
            String fallbackFrom = finished != null ? finished.fallbackFrom() : "";
            Bot currentBot = store.getBot(botId);
            if (run.status() == RunStatus.COMPLETED) {
                if (!text.isEmpty()) {
                    var parsed = BotMessageSupport.extractSuggestions(text, json);
                    int beforeLv = currentLevel(botId);
                    write(() -> store.appendEntry(
                            botId,
                            "",
                            "ASSISTANT",
                            parsed.body(),
                            null,
                            "",
                            "[]",
                            parsed.suggestionsJson(),
                            "",
                            run.id(),
                            modelLabel,
                            fallbackFrom));
                    int afterLv = currentLevel(botId);
                    if (afterLv > beforeLv) {
                        pushNotice(
                                "LEVEL_UP", botId, currentBot.name(), "等级提升", currentBot.name() + " 升到了 Lv." + afterLv);
                    } else {
                        pushNotice(
                                "BOT_REPLIED",
                                botId,
                                currentBot.name(),
                                currentBot.name() + " 回复了消息",
                                BotMessageSupport.clip(parsed.body(), 60));
                    }
                }
            } else if (silenceTimeout) {
                if (!text.isEmpty()) {
                    var parsed = BotMessageSupport.extractSuggestions(text, json);
                    write(() -> store.appendEntry(
                            botId,
                            "",
                            "ASSISTANT",
                            parsed.body(),
                            null,
                            "",
                            "[]",
                            "[]",
                            "",
                            run.id(),
                            modelLabel.isBlank() ? "已超时" : modelLabel + " · 已超时",
                            fallbackFrom));
                }
                int silenceSec = store.ensureLimits().modelSilenceSeconds();
                write(() -> store.appendEntry(
                        botId,
                        "",
                        "SYSTEM",
                        "模型连续 " + silenceSec + " 秒无响应，已自动停止本次回复",
                        null,
                        "",
                        "[]",
                        "[]",
                        "",
                        run.id(),
                        modelLabel,
                        fallbackFrom));
            } else if (run.status() == RunStatus.CANCELLED) {
                if (!text.isEmpty()) {
                    var parsed = BotMessageSupport.extractSuggestions(text, json);
                    String stoppedLabel = modelLabel.isBlank() ? "已停止" : modelLabel + " · 已停止";
                    write(() -> store.appendEntry(
                            botId,
                            "",
                            "ASSISTANT",
                            parsed.body(),
                            null,
                            "",
                            "[]",
                            "[]",
                            "",
                            run.id(),
                            stoppedLabel,
                            fallbackFrom));
                } else {
                    writeVoid(() -> store.bumpBotSeq(botId));
                }
            } else if (run.status() == RunStatus.FAILED || run.status() == RunStatus.TIMED_OUT) {
                if (run.status() == RunStatus.TIMED_OUT && !text.isEmpty()) {
                    var parsed = BotMessageSupport.extractSuggestions(text, json);
                    write(() -> store.appendEntry(
                            botId,
                            "",
                            "ASSISTANT",
                            parsed.body(),
                            null,
                            "",
                            "[]",
                            "[]",
                            "",
                            run.id(),
                            modelLabel.isBlank() ? "已超时" : modelLabel + " · 已超时",
                            fallbackFrom));
                }
                String reason = run.detail() == null || run.detail().isBlank() ? "本次回复未完成" : run.detail();
                write(() -> store.appendEntry(
                        botId,
                        "",
                        "SYSTEM",
                        "回复失败：" + reason,
                        null,
                        "",
                        "[]",
                        "[]",
                        "",
                        run.id(),
                        modelLabel,
                        fallbackFrom));
            } else {
                writeVoid(() -> store.bumpBotSeq(botId));
            }

            List<QueuedMessage> queued = queuedByBot.remove(botId);
            boolean queuedFromLan = lanQueuedBotIds.remove(botId);
            if (!closed && queued != null && !queued.isEmpty()) {
                String merged = BotMessageSupport.mergeQueued(queued);
                Long quoteSeq = queued.getFirst().quoteSeq();
                String quotePreview = queued.getFirst().quotePreview();
                var mergedIds = new ArrayList<String>();
                for (QueuedMessage q : queued) {
                    if (q.attachmentIds() != null) mergedIds.addAll(q.attachmentIds());
                }
                BotMessageSupport.PreparedAttachments prepared = BotMessageSupport.prepareAttachments(
                        currentBot, mergedIds, "[]", composerInputs, libraryRoot, json, this::writeVoid, store);
                write(() -> store.appendEntry(
                        botId,
                        "",
                        "USER",
                        merged,
                        quoteSeq,
                        quotePreview,
                        prepared.attachmentsJson(),
                        "[]",
                        "",
                        "",
                        "",
                        ""));
                String nextPrompt =
                        BotMessageSupport.buildUserPrompt(merged, quoteSeq, quotePreview, prepared.libraryNote());
                startChatTurnLocked(currentBot, nextPrompt, prepared.runInput(), mergedIds, queuedFromLan);
            }
        }
        if (run.status() == RunStatus.COMPLETED) {
            maybeCompactAsync(botId);
        }
    }

    private void onTaskRunSettled(String taskId, Run run) {
        synchronized (this) {
            activeTaskRuns.remove(taskId);
            cancelTaskTimerLocked(taskId);
        }
        boolean silenceTimeout = silenceMonitor.consumeTimedOut(run.id());
        Task task = store.task(taskId);
        Bot worker = store.getBot(task.botId());
        Bot origin = task.originBotId().equals(task.botId()) ? worker : store.getBot(task.originBotId());
        boolean completed = !silenceTimeout && run.status() == RunStatus.COMPLETED;
        String finalStatus = silenceTimeout
                ? "FAILED"
                : switch (run.status()) {
                    case COMPLETED -> "COMPLETED";
                    case CANCELLED -> "CANCELLED";
                    case INTERRUPTED -> "INTERRUPTED";
                    default -> "FAILED";
                };
        String output = run.output() == null ? "" : run.output().strip();
        String errorDetail = completed
                ? ""
                : silenceTimeout
                        ? "模型连续 " + store.ensureLimits().modelSilenceSeconds() + " 秒无响应，已自动停止"
                        : (run.detail() == null || run.detail().isBlank()
                                ? "任务未完成（" + finalStatus + "）"
                                : run.detail());

        int beforeLv = currentLevel(worker.id());
        writeVoid(() -> {
            store.finishTask(taskId, finalStatus, output, errorDetail);
            if (!task.routineId().isBlank()) {
                try {
                    store.recordRoutineTrigger(task.routineId(), taskId, finalStatus, Instant.now());
                } catch (HarnessException ignored) {
                    // Routine may have been deleted while running.
                }
            }
            if (completed && !task.playbookId().isBlank()) {
                store.incrementPlaybookUse(task.playbookId());
            }
        });

        boolean delegated = !task.originBotId().equals(task.botId());
        String displayOutput = output;
        if (completed) {
            List<MiniApp> taskApps = store.miniAppsByTask(taskId);
            if (!taskApps.isEmpty()) {
                var missingLinks = new ArrayList<String>();
                for (MiniApp app : taskApps) {
                    if (!displayOutput.contains("](app:" + app.id() + ")")) {
                        missingLinks.add("[" + app.name() + "](app:" + app.id() + ")");
                    }
                }
                if (!missingLinks.isEmpty()) {
                    displayOutput = displayOutput.isEmpty()
                            ? "已生成交互小程序：" + String.join("、", missingLinks)
                            : displayOutput + "\n\n交互小程序：" + String.join("、", missingLinks);
                }
            }
        }
        String resultContent =
                BotMessageSupport.formatTaskResult(task, worker, delegated, completed, displayOutput, errorDetail);
        write(() -> store.appendEntry(
                origin.id(),
                "",
                "TASK_RESULT",
                resultContent,
                null,
                "",
                "[]",
                "[]",
                taskId,
                run.id(),
                task.modelLabel(),
                task.fallbackFrom()));

        if (completed) {
            pushNotice("TASK_DONE", origin.id(), worker.name(), "后台任务完成", worker.name() + " 完成了「" + task.title() + "」");
            int afterLv = currentLevel(worker.id());
            if (afterLv > beforeLv) {
                pushNotice("LEVEL_UP", worker.id(), worker.name(), "等级提升", worker.name() + " 升到了 Lv." + afterLv);
            }
        } else if (!"CANCELLED".equals(finalStatus)) {
            pushNotice(
                    "TASK_FAILED",
                    worker.id(),
                    worker.name(),
                    "后台任务失败",
                    worker.name() + " 的「" + task.title() + "」未跑成：" + BotMessageSupport.clip(errorDetail, 60));
        }

        var outcomeListener = onTaskOutcome;
        if (outcomeListener != null && !"CANCELLED".equals(finalStatus)) {
            var outcome = new TaskOutcome(
                    taskId,
                    worker.id(),
                    worker.name(),
                    task.title(),
                    task.routineId() != null && !task.routineId().isBlank(),
                    completed,
                    finalStatus,
                    displayOutput,
                    errorDetail);
            async.execute(() -> {
                try {
                    outcomeListener.accept(outcome);
                } catch (RuntimeException ignored) {
                    // Best-effort IM notification.
                }
            });
        }

        if (delegated && !closed) {
            String synthesisPrompt = "你委派给 [" + worker.name() + "](bot:" + worker.id() + ") 的后台任务「"
                    + task.title() + "」已结束（状态：" + finalStatus + "）。\n"
                    + (completed ? "任务结论如下：\n" + output : "失败原因：" + errorDetail)
                    + "\n请结合当前上下文，用简洁清晰的话向用户汇报结果。";
            synchronized (this) {
                if (activeChats.containsKey(origin.id())) {
                    queuedByBot
                            .computeIfAbsent(origin.id(), key -> new ArrayList<>())
                            .add(new QueuedMessage(
                                    UUID.randomUUID().toString(),
                                    synthesisPrompt,
                                    null,
                                    "",
                                    List.of(),
                                    "[]",
                                    Instant.now()));
                } else {
                    try {
                        startChatTurnLocked(origin, synthesisPrompt, RunInput.EMPTY, List.of(), false);
                    } catch (RuntimeException error) {
                        log.warn("Could not trigger synthesis turn on {}", origin.id(), error);
                    }
                }
            }
        }

        async.execute(this::drainWaitingTasks);
    }

    private void maybeCompactAsync(String botId) {
        if (closed) return;
        async.execute(() -> {
            try {
                Summary existing = store.summary(botId);
                long afterSeq = existing == null ? 0L : existing.throughSeq();
                List<Entry> newer = store.entriesAfter(botId, afterSeq);
                if (newer.size() < COMPACT_THRESHOLD) return;
                List<Entry> toCompact = newer.subList(0, newer.size() - COMPACT_KEEP_RECENT);
                if (toCompact.isEmpty()) return;
                long throughSeq = toCompact.getLast().seq();
                RunConfiguration config = settings.snapshot(ModelSelection.DEFAULT);
                if (!config.modelInfo().configured()) return;
                var prompt = new StringBuilder("请把以下历史对话压缩成一段精炼的事实摘要（保留关键决定、产物路径、用户偏好与未完事项，不超过 600 字）：\n\n");
                if (existing != null && !existing.summaryText().isBlank()) {
                    prompt.append("【此前摘要】\n").append(existing.summaryText()).append("\n\n【新增记录】\n");
                }
                for (Entry entry : toCompact) {
                    prompt.append('#')
                            .append(entry.seq())
                            .append(' ')
                            .append(entry.kind())
                            .append(": ")
                            .append(BotMessageSupport.clip(entry.content(), 400))
                            .append('\n');
                }
                try (RunConfiguration.Resources resources = config.resources().open("")) {
                    var request = new ModelRequest(
                            "bot-compact-" + botId,
                            config.modelInfo().model(),
                            "NORMAL",
                            List.of(new ModelMessage("user", prompt.toString())),
                            null,
                            1,
                            "",
                            List.of(),
                            "你是对话摘要器，只输出紧凑客观的中文事实摘要。",
                            true);
                    var turn = resources.model().complete(request, () -> {}, chunk -> {});
                    if (turn.text() != null && !turn.text().isBlank()) {
                        Bot bot = store.getBot(botId);
                        write(() ->
                                store.saveSummary(botId, throughSeq, turn.text().strip()));
                        pushNotice("COMPACTED", botId, bot.name(), "对话已自动压缩", "整理了前 " + toCompact.size() + " 条历史消息");
                    }
                }
            } catch (Exception error) {
                log.debug("Bot history compaction skipped for {}: {}", botId, error.getMessage());
            }
        });
    }

    private ResolvedModel resolveModel(String profileId, String reasoningEffort) {
        String requested = profileId == null ? "" : profileId.strip();
        if (!requested.isEmpty() && !"default".equals(requested)) {
            try {
                ModelProfile profile = settings.profile(requested);
                if (SettingsService.info(profile.settings()).configured()) {
                    return new ResolvedModel(
                            new ModelSelection(profile.id(), reasoningEffort), profile.displayName(), "");
                }
                return fallbackToDefault(profile.displayName());
            } catch (HarnessException missing) {
                return fallbackToDefault(requested);
            }
        }
        ModelProfile def = settings.profile("default");
        return new ResolvedModel(new ModelSelection("default", reasoningEffort), def.displayName(), "");
    }

    private ResolvedModel fallbackToDefault(String originalLabel) {
        ModelProfile def = settings.profile("default");
        return new ResolvedModel(new ModelSelection("default", null), def.displayName(), originalLabel);
    }

    private Playbook findPlaybookQuietly(String playbookId) {
        try {
            return store.playbook(playbookId);
        } catch (HarnessException missing) {
            return null;
        }
    }

    private int currentLevel(String botId) {
        return BotTemplates.experience(
                        store.countActiveTurns(botId),
                        store.playbooks(botId).size(),
                        store.countCompletedPlaybookTasks(botId),
                        store.countCompletedTasks(botId))
                .level();
    }

    private <T> T write(Supplier<T> work) {
        synchronized (sessions) {
            return tx.execute(status -> work.get());
        }
    }

    private Object writeAny(Supplier<?> work) {
        synchronized (sessions) {
            return tx.execute(status -> work.get());
        }
    }

    private void writeVoid(Runnable work) {
        synchronized (sessions) {
            tx.execute(status -> {
                work.run();
                return null;
            });
        }
    }

    @Override
    public void close() {
        closed = true;
        List<String> runsToStop = new ArrayList<>();
        synchronized (this) {
            queuedByBot.clear();
            waitingTasks.clear();
            taskTimers.values().forEach(f -> f.cancel(false));
            taskTimers.clear();
            activeChats.values().forEach(chat -> runsToStop.add(chat.runId()));
            runsToStop.addAll(activeTaskRuns.values());
        }
        for (String runId : runsToStop) {
            if (runId == null || runId.isBlank()) continue;
            try {
                engine.cancel(runId);
            } catch (RuntimeException ignored) {
                // Best effort during shutdown.
            }
        }
        deadlines.shutdownNow();
        async.shutdownNow();
    }
}
