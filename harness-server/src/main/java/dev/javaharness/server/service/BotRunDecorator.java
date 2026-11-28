package dev.javaharness.server.service;

import dev.javaharness.adapters.bot.BotLibraryTools;
import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.bot.BotStore.Bot;
import dev.javaharness.adapters.bot.BotStore.MiniApp;
import dev.javaharness.adapters.bot.BotStore.Playbook;
import dev.javaharness.adapters.bot.BotStore.Task;
import dev.javaharness.adapters.bot.BotStore.WebSearchSettings;
import dev.javaharness.adapters.bot.BotWebTools;
import dev.javaharness.adapters.command.CommandService;
import dev.javaharness.adapters.command.CommandWorkspaceTools;
import dev.javaharness.adapters.settings.LocalSecretCipher;
import dev.javaharness.adapters.settings.ProviderSettings;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.Workspace;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 为 Bot 聊天与后台任务会话装配 RunExtension（系统提示词、工具链、联网检索与自动进度播报）。 */
final class BotRunDecorator {
    private static final Logger log = LoggerFactory.getLogger(BotRunDecorator.class);

    private final BotStore store;
    private final SessionStore sessions;
    private final SettingsService settings;
    private final Path libraryRoot;
    private final BotChatTools.Actions chatActions;
    private final Consumer<Runnable> writeTx;
    private final BiConsumer<String, Run> onChatSettled;
    private final BiConsumer<String, Run> onTaskSettled;
    private final Supplier<MemoryService> memories;
    private final Supplier<BotMiniAppService> miniApps;
    private final Supplier<BotSkillService> skills;
    private final Supplier<CommandService> commands;
    private final Supplier<LocalSecretCipher> secretCipher;

    BotRunDecorator(
            BotStore store,
            SessionStore sessions,
            SettingsService settings,
            Path libraryRoot,
            BotChatTools.Actions chatActions,
            Consumer<Runnable> writeTx,
            BiConsumer<String, Run> onChatSettled,
            BiConsumer<String, Run> onTaskSettled,
            Supplier<MemoryService> memories,
            Supplier<BotMiniAppService> miniApps,
            Supplier<BotSkillService> skills,
            Supplier<CommandService> commands,
            Supplier<LocalSecretCipher> secretCipher) {
        this.store = store;
        this.sessions = sessions;
        this.settings = settings;
        this.libraryRoot = libraryRoot;
        this.chatActions = chatActions;
        this.writeTx = writeTx;
        this.onChatSettled = onChatSettled;
        this.onTaskSettled = onTaskSettled;
        this.memories = memories;
        this.miniApps = miniApps;
        this.skills = skills;
        this.commands = commands;
        this.secretCipher = secretCipher;
    }

    RunExtension decorateChat(Bot bot, RunExtension existing) {
        // Chat sessions strictly never use workspace/plugin/MCP tools; close captured plugin extension cleanly.
        existing.close();
        var meta = store.ensureMeta();
        var roster = store.listBots(false);
        var playbooks = store.playbooks(bot.id());
        var skillList = bot.main() ? store.allSkills() : store.skillsForBot(bot.id());
        var routinesList = store.routines(bot.id());
        var userFacts = store.facts("USER", "");
        var botFacts = store.facts("BOT", bot.id());
        var miniAppList = store.miniApps(bot.id());
        var activeTasks = store.activeTasksForBot(bot.id());
        var summary = store.summary(bot.id());
        var recentEntries =
                summary == null ? store.entries(bot.id(), 80) : store.entriesAfter(bot.id(), summary.throughSeq());
        String workspaceName = workspaceName(bot.workspaceId());
        String instructions = BotPrompts.joinSections(BotPrompts.chatSections(
                bot,
                meta.userDisplayName(),
                roster,
                playbooks,
                skillList,
                routinesList,
                userFacts,
                botFacts,
                miniAppList,
                activeTasks,
                workspaceName));
        WorkspaceTools chatTools = new BotChatTools(bot.id(), chatActions);
        return new RunExtension() {
            @Override
            public String snapshot() {
                return "{\"botChat\":true}";
            }

            @Override
            public String instructions() {
                return instructions;
            }

            @Override
            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation) {
                return chatTools;
            }

            @Override
            public String context(TokenCounter counter, int maxTokens) {
                String memoryText = "";
                MemoryService memoryService = memories.get();
                if (memoryService != null && !bot.workspaceId().isBlank()) {
                    String lastPrompt = recentEntries.isEmpty()
                            ? bot.roleSummary()
                            : recentEntries.getLast().content();
                    try {
                        memoryText = memoryService
                                .recallInWorkspace(
                                        bot.workspaceId(), lastPrompt, counter, Math.min(1024, maxTokens / 4))
                                .text();
                    } catch (RuntimeException ignored) {
                        // Memory recall is optional.
                    }
                }
                return BotPrompts.chatContext(summary, recentEntries, memoryText, counter, maxTokens);
            }

            @Override
            public boolean allowSubagents() {
                return false;
            }

            @Override
            public boolean useDefaultGuidance() {
                return false;
            }

            @Override
            public void settled(Run run) {
                onChatSettled.accept(bot.id(), run);
            }

            @Override
            public void close() {}
        };
    }

    RunExtension decorateTask(Task task, RunExtension existing) {
        Bot bot = store.getBot(task.botId());
        Bot origin = task.originBotId().equals(task.botId()) ? bot : store.getBot(task.originBotId());
        Playbook playbook = task.playbookId().isBlank() ? null : findPlaybookQuietly(task.playbookId());
        var skillList = bot.main() ? store.allSkills() : store.skillsForBot(bot.id());
        var userFacts = store.facts("USER", "");
        var botFacts = store.facts("BOT", bot.id());
        String workspaceName = workspaceName(bot.workspaceId());
        String extra = BotPrompts.taskInstructions(
                bot,
                playbook,
                skillList,
                userFacts,
                botFacts,
                workspaceName,
                origin.name(),
                !task.originBotId().equals(task.botId()));
        return new RunExtension() {
            @Override
            public String snapshot() {
                return existing.snapshot();
            }

            @Override
            public String instructions() {
                String base = existing.instructions();
                return base == null || base.isBlank() ? extra : extra + "\n\n" + base;
            }

            @Override
            public void submitted(String runId) {
                existing.submitted(runId);
            }

            @Override
            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools baseTools = existing.open(runId, local, cancellation);
                CommandService commandService = commands.get();
                if (bot.workspaceId().isBlank() && commandService != null) {
                    Files.createDirectories(libraryRoot);
                    Path realLib = libraryRoot.toRealPath();
                    commandService.useBotLibraryRoot(realLib);
                    baseTools = new CommandWorkspaceTools(baseTools, commandService, realLib.toString(), "");
                }
                BotMiniAppService miniAppService = miniApps.get();
                BotLibraryTools.AppTools appTools = miniAppService == null
                        ? null
                        : new BotLibraryTools.AppTools() {
                            @Override
                            public String saveApp(
                                    String appId,
                                    String name,
                                    String description,
                                    String icon,
                                    String color,
                                    String changeSummary,
                                    String html,
                                    String initialDataJson) {
                                MiniApp saved = miniAppService.saveApp(
                                        bot.id(),
                                        task.id(),
                                        appId,
                                        name,
                                        description,
                                        icon,
                                        color,
                                        changeSummary,
                                        html,
                                        initialDataJson);
                                return "已保存小程序 [" + saved.name() + "](app:" + saved.id() + ")（v" + saved.version()
                                        + "），请在最终回复中保留该链接以渲染卡片。";
                            }

                            @Override
                            public String updateAppData(String appId, String dataJson) {
                                MiniApp updated = miniAppService.updateAppData(appId, task.id(), dataJson);
                                return "已更新小程序 [" + updated.name() + "](app:" + updated.id() + ") 的数据（仍为 v"
                                        + updated.version() + "）。";
                            }
                        };
                BotSkillService skillService = skills.get();
                var lastExplicitStatusNanos = new AtomicLong(0L);
                WorkspaceTools withLibrary = new BotLibraryTools(
                        baseTools,
                        libraryRoot,
                        (rel, size) -> writeTx.accept(() -> store.recordFile(bot.id(), task.id(), rel, size)),
                        appTools,
                        statusText -> {
                            lastExplicitStatusNanos.set(System.nanoTime());
                            writeTx.accept(() -> store.updateTaskStatusText(task.id(), statusText));
                        },
                        skillService == null ? null : wanted -> skillService.useSkill(bot.id(), wanted));
                WorkspaceTools withWeb = new BotWebTools(withLibrary, BotRunDecorator.this::currentSearchConfig);
                return wrapAutoTaskProgress(withWeb, task.id(), lastExplicitStatusNanos);
            }

            @Override
            public String context(TokenCounter counter, int maxTokens) {
                return existing.context(counter, maxTokens);
            }

            @Override
            public void settled(Run run) {
                existing.settled(run);
                onTaskSettled.accept(task.id(), run);
            }

            @Override
            public void close() {
                existing.close();
            }
        };
    }

    private WorkspaceTools wrapAutoTaskProgress(
            WorkspaceTools inner, String taskId, AtomicLong lastExplicitStatusNanos) {
        return new WorkspaceTools() {
            @Override
            public String workspace() {
                return inner.workspace();
            }

            @Override
            public List<ToolDefinition> definitions() {
                return inner.definitions();
            }

            @Override
            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
                return execute("", call, cancellation);
            }

            @Override
            public Result execute(String runId, ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
                if (call != null && !"set_status".equals(call.name())) {
                    long sinceExplicit = System.nanoTime() - lastExplicitStatusNanos.get();
                    if (lastExplicitStatusNanos.get() == 0L || sinceExplicit > TimeUnit.SECONDS.toNanos(12)) {
                        String label = BotMessageSupport.friendlyToolStatus(call.name());
                        if (!label.isEmpty()) {
                            try {
                                writeTx.accept(() -> store.updateTaskStatusText(taskId, label));
                            } catch (RuntimeException ignored) {
                                // Best effort progress hint.
                            }
                        }
                    }
                }
                return inner.execute(runId, call, cancellation);
            }
        };
    }

    private BotWebTools.SearchConfig currentSearchConfig() {
        WebSearchSettings cfg = store.ensureWebSearchSettings();
        String decryptedKey = "";
        LocalSecretCipher cipher = secretCipher.get();
        if (!cfg.apiKeyEncrypted().isBlank() && cipher != null) {
            try {
                decryptedKey = cipher.decrypt(cfg.apiKeyEncrypted());
            } catch (RuntimeException error) {
                log.warn("Could not decrypt bot web search API key");
            }
        }
        String deepSeekKey = "";
        try {
            deepSeekKey = settings.providers().stream()
                    .filter(p -> p.baseUrl() != null
                            && p.baseUrl().toLowerCase().contains("deepseek")
                            && p.apiKey() != null
                            && !p.apiKey().isBlank())
                    .map(ProviderSettings::apiKey)
                    .findFirst()
                    .orElse("");
        } catch (RuntimeException ignored) {
            // Optional auto-reuse.
        }
        return new BotWebTools.SearchConfig(
                cfg.provider(),
                cfg.endpointUrl(),
                decryptedKey,
                deepSeekKey,
                cfg.fallbackFreeEnabled(),
                cfg.maxResults(),
                cfg.timeoutSeconds());
    }

    private String workspaceName(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) return "";
        return sessions.workspaces().stream()
                .filter(ws -> ws.id().equals(workspaceId))
                .map(Workspace::name)
                .findFirst()
                .orElse("");
    }

    private Playbook findPlaybookQuietly(String playbookId) {
        try {
            return store.playbook(playbookId);
        } catch (HarnessException missing) {
            return null;
        }
    }
}
