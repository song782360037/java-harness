package dev.javaharness.server.service;

import dev.javaharness.adapters.bot.BotWebTools;
import dev.javaharness.adapters.command.CommandFreeWorkspaceTools;
import dev.javaharness.adapters.command.CommandService;
import dev.javaharness.adapters.command.CommandWorkspaceTools;
import dev.javaharness.adapters.im.ImNotificationTools;
import dev.javaharness.adapters.model.JtokkitTokenCounter;
import dev.javaharness.adapters.model.OpenAiChatCompletionProvider;
import dev.javaharness.adapters.plugins.PluginService;
import dev.javaharness.adapters.question.QuestionService;
import dev.javaharness.adapters.question.QuestionWorkspaceTools;
import dev.javaharness.adapters.settings.HarnessSettings;
import dev.javaharness.adapters.settings.JdbcSettingsStore;
import dev.javaharness.adapters.settings.ModelParameters;
import dev.javaharness.adapters.settings.ModelProfile;
import dev.javaharness.adapters.settings.ProviderSettings;
import dev.javaharness.adapters.todo.TodoWorkspaceTools;
import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.adapters.workspace.GitWorkspaceTools;
import dev.javaharness.adapters.workspace.LocalWorkspaceTools;
import dev.javaharness.adapters.workspace.MultiWorkspaceTools;
import dev.javaharness.adapters.workspace.ReviewWorkspaceTools;
import dev.javaharness.adapters.workspace.WorkspaceInstructionsLoader;
import dev.javaharness.adapters.workspace.WorkspaceRoots;
import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.ModelException;
import dev.javaharness.spi.model.ModelInfo;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.model.TokenCounter;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunConfigurationSource;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 校验并保存提供商、模型档案与设置（基于 revision 的乐观并发检查），并为每次运行捕获不可变的
 * {@link RunConfiguration}：为每个工作区根目录依次叠加本地、Git、审核与命令工具。
 */
public final class SettingsService implements RunConfigurationSource {
    private final JdbcSettingsStore store;
    private final FileChangeService changes;
    private final CommandService commands;
    private final PluginService plugins;
    private final UnattendedSubmissions unattended;
    // Flows follow the runs of their item sessions; attached once the flow orchestrator exists.
    private volatile java.util.function.BiFunction<Session, RunExtension, RunExtension> flows;
    // Bots decorate their chat sessions and isolated background task sessions; attached once BotOrchestrator exists.
    private volatile java.util.function.BiFunction<Session, RunExtension, RunExtension> bots;
    // Attended runs may ask the user; attached once the question service exists.
    private volatile QuestionService questions;
    // Shared web search configuration supplier; attached once WebSearchConfigResolver exists.
    private volatile java.util.function.Supplier<BotWebTools.SearchConfig> webSearch;
    // IM isolated session decorator & run settlement observer; attached once ImGatewayService exists.
    private volatile java.util.function.BiFunction<Session, RunExtension, RunExtension> imDecorator;
    // Optional send_im_notification tool handler injected into runs.
    private volatile ImNotificationTools.Notifier imNotifier;
    // Optional local desktop control decorator & visual retention supplier.
    private volatile java.util.function.BiFunction<Session, RunExtension, RunExtension> desktopControl;
    // Optional embedded browser control decorator.
    private volatile java.util.function.BiFunction<Session, RunExtension, RunExtension> browserControl;
    private volatile java.util.function.IntSupplier keepRecentToolImageSteps;
    private java.util.Map<String, ModelSelection> agentModels = java.util.Map.of();

    /** Parse trusted startup settings, never a profile supplied by the model. */
    public void useAgentModels(java.util.Map<String, String> routes) {
        var selected = new java.util.HashMap<String, ModelSelection>();
        routes.forEach((role, route) -> {
            if (route.isBlank()) return;
            String[] parts = route.strip().split(":", 2);
            selected.put(role, new ModelSelection(parts[0], parts.length == 2 ? parts[1] : null));
        });
        agentModels = java.util.Map.copyOf(selected);
    }

    @Override
    public RunConfiguration forAgent(String role, RunConfiguration parent) {
        ModelSelection selection = agentModels.get(role);
        return selection == null ? parent : snapshot(selection);
    }

    public SettingsService(JdbcSettingsStore store, HarnessSettings initial) {
        this(store, initial, null);
    }

    public SettingsService(JdbcSettingsStore store, HarnessSettings initial, FileChangeService changes) {
        this(store, initial, changes, null);
    }

    public SettingsService(
            JdbcSettingsStore store, HarnessSettings initial, FileChangeService changes, CommandService commands) {
        this(store, initial, changes, commands, null);
    }

    public SettingsService(
            JdbcSettingsStore store,
            HarnessSettings initial,
            FileChangeService changes,
            CommandService commands,
            PluginService plugins) {
        this(store, initial, changes, commands, plugins, new UnattendedSubmissions());
    }

    public SettingsService(
            JdbcSettingsStore store,
            HarnessSettings initial,
            FileChangeService changes,
            CommandService commands,
            PluginService plugins,
            UnattendedSubmissions unattended) {
        this.store = store;
        this.changes = changes;
        this.commands = commands;
        this.plugins = plugins;
        this.unattended = unattended;
        if (store.current() == null) {
            validate(initial);
            store.initialize(initial);
        }
    }

    public HarnessSettings current() {
        return store.current();
    }

    public java.util.List<ModelProfile> profiles() {
        return store.profiles();
    }

    public ModelProfile profile(String id) {
        return store.profile(id);
    }

    public synchronized void deleteProfile(String id, long revision) {
        store.deleteProfile(id, revision);
    }

    public java.util.List<ProviderSettings> providers() {
        return store.providers();
    }

    public ProviderSettings provider(String id) {
        return store.provider(id);
    }

    public synchronized void deleteProvider(String id, long revision) {
        store.deleteProvider(id, revision);
    }

    public synchronized ProviderSettings saveProvider(ProviderSettings requested, boolean clearApiKey) {
        if (requested.displayName() == null
                || requested.displayName().isBlank()
                || requested.displayName().length() > 100) throw new HarnessException("INVALID", "提供商名称需为 1–100 个字符");
        var old = requested.id() == null ? null : store.provider(requested.id());
        if (requested.revision() != (old == null ? 0 : old.revision()))
            throw new HarnessException("CONFLICT", "提供商已更新，请重新加载");
        String key = requested.apiKey() == null ? "" : requested.apiKey().strip();
        if (clearApiKey && !key.isEmpty()) throw new HarnessException("INVALID", "清除 API Key 时不能同时填写新 Key");
        if (key.isEmpty() && !clearApiKey && old != null) key = old.apiKey();
        String base = requested.baseUrl() == null ? "" : requested.baseUrl().strip();
        validate(new HarnessSettings(
                1,
                base,
                key,
                "",
                requested.apiKeyRequired(),
                requested.connectTimeoutSeconds(),
                120,
                0,
                0,
                5,
                32,
                16000,
                4096));
        return store.saveProvider(new ProviderSettings(
                requested.id(),
                requested.revision(),
                requested.displayName().strip(),
                base,
                key,
                requested.apiKeyRequired(),
                requested.connectTimeoutSeconds()));
    }

    public synchronized ModelProfile saveModel(
            String id, String providerId, String name, String effort, ModelParameters parameters, long revision) {
        if (providerId == null || providerId.isBlank()) throw new HarnessException("INVALID", "请先选择提供商");
        if (name == null || name.isBlank() || name.length() > 100)
            throw new HarnessException("INVALID", "模型显示名称需为 1–100 个字符");
        if (effort == null) effort = "";
        new ModelSelection(id, effort);
        if (id == null && revision != 0) throw new HarnessException("INVALID", "新模型版本需为 0");
        if (id != null) store.profile(id);
        var normalized = new ModelParameters(
                parameters.modelName() == null ? "" : parameters.modelName().strip(),
                parameters.runTimeoutSeconds(),
                parameters.contextMaxCharacters(),
                parameters.maxSteps(),
                parameters.toolTimeoutSeconds(),
                parameters.maxToolsPerRequest(),
                parameters.contextWindowTokens(),
                parameters.maxOutputTokens());
        validate(normalized.resolve(revision, store.provider(providerId)));
        return store.saveModel(id, providerId, name.strip(), effort, normalized, revision);
    }

    public synchronized HarnessSettings save(HarnessSettings requested, boolean clearApiKey) {
        var profile = store.profile("default");
        return saveProfile("default", profile.displayName(), profile.reasoningEffort(), requested, clearApiKey)
                .settings();
    }

    public synchronized ModelProfile saveProfile(
            String id, String name, String effort, HarnessSettings requested, boolean clearApiKey) {
        if (name == null || name.isBlank() || name.length() > 100)
            throw new HarnessException("INVALID", "配置名称需为 1–100 个字符");
        if (effort == null) effort = "";
        new ModelSelection(id, effort);
        var current = id == null
                ? requested.withKeyAndRevision("", 0)
                : store.profile(id).settings();
        if (requested.revision() != current.revision()) throw new HarnessException("CONFLICT", "配置已更新，请重新加载后编辑");
        String key = requested.apiKey() == null ? "" : requested.apiKey().strip();
        if (clearApiKey && !key.isEmpty()) throw new HarnessException("INVALID", "清除 API Key 时不能同时填写新 Key");
        if (key.isEmpty() && !clearApiKey) key = current.apiKey();
        var value = new HarnessSettings(
                current.revision(),
                requested.baseUrl() == null ? "" : requested.baseUrl().strip(),
                key,
                requested.modelName() == null ? "" : requested.modelName().strip(),
                requested.apiKeyRequired(),
                requested.connectTimeoutSeconds(),
                requested.runTimeoutSeconds(),
                requested.contextMaxCharacters(),
                requested.maxSteps(),
                requested.toolTimeoutSeconds(),
                requested.maxToolsPerRequest(),
                requested.contextWindowTokens(),
                requested.maxOutputTokens());
        validate(value);
        return id == null
                ? store.createProfile(name.strip(), effort, value)
                : store.saveProfile(id, name.strip(), effort, value, current.revision());
    }

    private static OpenAiChatCompletionProvider provider(HarnessSettings settings) {
        return new OpenAiChatCompletionProvider(
                URI.create(settings.baseUrl()),
                settings.apiKey(),
                settings.modelName(),
                settings.apiKeyRequired(),
                Duration.ofSeconds(settings.connectTimeoutSeconds()));
    }

    private static void validate(HarnessSettings settings) {
        if (settings.baseUrl() == null
                || settings.baseUrl().length() > 2048
                || settings.apiKey() == null
                || settings.apiKey().length() > 8192
                || settings.connectTimeoutSeconds() < 1
                || settings.connectTimeoutSeconds() > 300
                || settings.runTimeoutSeconds() < 1
                || settings.runTimeoutSeconds() > 86400
                || settings.contextWindowTokens() < 1024
                || settings.contextWindowTokens() > 2_000_000
                || settings.maxOutputTokens() < 64
                || settings.maxOutputTokens() >= settings.contextWindowTokens()
                || settings.toolTimeoutSeconds() < 1
                || settings.toolTimeoutSeconds() > 300
                || settings.maxToolsPerRequest() < 1
                || settings.maxToolsPerRequest() > ToolCall.MAX_BATCH_SIZE) {
            throw new HarnessException(
                    "INVALID",
                    "请检查配置：连接/工具超时 1–300 秒，任务超时 1–86400 秒，上下文窗口 1024–2000000 tokens 且大于最大输出，单次工具上限 1–"
                            + ToolCall.MAX_BATCH_SIZE);
        }
        try (var ignored = provider(settings)) {
            /* Constructor validates endpoint, credentials and model without networking. */
        } catch (IllegalArgumentException error) {
            throw new HarnessException("INVALID", "模型配置无效：请检查基础地址、模型名称和 API Key 格式；远程地址需 HTTPS，本机可用 HTTP");
        }
    }

    public static ModelInfo info(HarnessSettings value) {
        return new ModelInfo(
                "openai-compatible",
                value.modelName(),
                !value.modelName().isBlank()
                        && (!value.apiKeyRequired() || !value.apiKey().isEmpty()));
    }

    @Override
    public RunConfiguration snapshot() {
        return snapshot(ModelSelection.DEFAULT);
    }

    @Override
    public RunExtension extensions(Session session, String prompt) {
        var extension = plugins == null ? RunExtension.none() : plugins.prepare(session, prompt);
        if (unattended.commandsBlocked(session.id())) extension = withoutCommands(extension);
        var desktopDecorator = desktopControl;
        if (desktopDecorator != null) {
            try {
                extension = desktopDecorator.apply(session, extension);
            } catch (RuntimeException error) {
                extension.close();
                throw error;
            }
        }
        var browserDecorator = browserControl;
        if (browserDecorator != null) {
            try {
                extension = browserDecorator.apply(session, extension);
            } catch (RuntimeException error) {
                extension.close();
                throw error;
            }
        }
        var botDecorator = bots;
        if (botDecorator != null) {
            try {
                var botDecorated = botDecorator.apply(session, extension);
                if (botDecorated != extension) return wrapIm(session, botDecorated);
            } catch (RuntimeException error) {
                extension.close();
                throw error;
            }
        }
        var interactive = withInteraction(
                extension,
                unattended.unattended(session.id()) ? null : questions,
                webSearch,
                WorkspaceInstructionsLoader.load(session.workspace()).promptBlock());
        var flowDecorator = flows;
        if (flowDecorator != null) {
            try {
                interactive = flowDecorator.apply(session, interactive);
            } catch (RuntimeException error) {
                interactive.close();
                throw error;
            }
        }
        return wrapIm(session, interactive);
    }

    private RunExtension wrapIm(Session session, RunExtension current) {
        RunExtension wrapped = current;
        var notifier = imNotifier;
        if (notifier != null) wrapped = withImNotifier(wrapped, notifier);
        var decorator = imDecorator;
        if (decorator == null) return wrapped;
        try {
            return decorator.apply(session, wrapped);
        } catch (RuntimeException error) {
            wrapped.close();
            throw error;
        }
    }

    /** Attach IM isolated session decorator and run settlement observer. */
    public void useImExtension(java.util.function.BiFunction<Session, RunExtension, RunExtension> decorator) {
        this.imDecorator = decorator;
    }

    /** Attach the active IM proactive notification tool handler. */
    public void useImNotifier(ImNotificationTools.Notifier notifier) {
        this.imNotifier = notifier;
    }

    /** Let bots wrap the extension of their chat and background task sessions. */
    public void useBots(java.util.function.BiFunction<Session, RunExtension, RunExtension> decorator) {
        bots = decorator;
    }

    /** Let flows observe the settlement of runs in their item sessions. */
    public void useFlows(java.util.function.BiFunction<Session, RunExtension, RunExtension> decorator) {
        flows = decorator;
    }

    /** Let attended runs ask the user questions; set once the question service exists. */
    public void useQuestions(QuestionService questions) {
        this.questions = questions;
    }

    /** Attach shared web search/fetch configuration for main workbench sessions. */
    public void useWebSearch(java.util.function.Supplier<BotWebTools.SearchConfig> webSearch) {
        this.webSearch = webSearch;
    }

    /** Attach local desktop control tool decorator; disabled settings pass through unchanged. */
    public void useDesktopControl(java.util.function.BiFunction<Session, RunExtension, RunExtension> decorator) {
        this.desktopControl = decorator;
    }

    /** Attach embedded browser control tool decorator; disabled or unattached hosts pass through unchanged. */
    public void useBrowserControl(java.util.function.BiFunction<Session, RunExtension, RunExtension> decorator) {
        this.browserControl = decorator;
    }

    /** Attach visual sliding-window screenshot step retention count. */
    public void useKeepRecentToolImageSteps(java.util.function.IntSupplier supplier) {
        this.keepRecentToolImageSteps = supplier;
    }

    /** Add the todo checklist, optional web tools, project instructions, and when someone can answer, the question tool. */
    private static RunExtension withInteraction(
            RunExtension extension,
            QuestionService questions,
            java.util.function.Supplier<BotWebTools.SearchConfig> webSearch,
            String projectInstructions) {
        return new RunExtension() {
            public String snapshot() {
                return extension.snapshot();
            }

            public String instructions() {
                String base = extension.instructions();
                if (projectInstructions == null || projectInstructions.isBlank()) return base;
                if (base == null || base.isBlank()) return projectInstructions;
                return base + "\n\n" + projectInstructions;
            }

            public void submitted(String runId) {
                extension.submitted(runId);
            }

            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools tools = new TodoWorkspaceTools(extension.open(runId, local, cancellation));
                if (questions != null) tools = new QuestionWorkspaceTools(tools, questions);
                if (webSearch != null
                        && !tools.definitions().isEmpty()
                        && dev.javaharness.spi.tool.ToolDefinition.visibleCount(tools.definitions()) <= 126) {
                    tools = new BotWebTools(tools, webSearch);
                }
                return tools;
            }

            public String context(TokenCounter counter, int maxTokens) {
                return extension.context(counter, maxTokens);
            }

            public void settled(Run run) {
                extension.settled(run);
            }

            public int keepRecentToolImageSteps() {
                return extension.keepRecentToolImageSteps();
            }

            public void close() {
                extension.close();
            }
        };
    }

    private static RunExtension withImNotifier(RunExtension extension, ImNotificationTools.Notifier notifier) {
        return new RunExtension() {
            public String snapshot() {
                return extension.snapshot();
            }

            public String instructions() {
                return extension.instructions();
            }

            public void submitted(String runId) {
                extension.submitted(runId);
            }

            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                WorkspaceTools tools = extension.open(runId, local, cancellation);
                if (!tools.definitions().isEmpty() && dev.javaharness.spi.tool.ToolDefinition.visibleCount(tools.definitions()) < 128) {
                    return new ImNotificationTools(tools, notifier);
                }
                return tools;
            }

            public String context(TokenCounter counter, int maxTokens) {
                return extension.context(counter, maxTokens);
            }

            public void settled(Run run) {
                extension.settled(run);
            }

            public boolean allowSubagents() {
                return extension.allowSubagents();
            }

            public boolean useDefaultGuidance() {
                return extension.useDefaultGuidance();
            }

            public int keepRecentToolImageSteps() {
                return extension.keepRecentToolImageSteps();
            }

            public void close() {
                extension.close();
            }
        };
    }

    /** Hide the command tool from an unattended automation run, keeping the captured plugin extension. */
    private static RunExtension withoutCommands(RunExtension extension) {
        return new RunExtension() {
            public String snapshot() {
                return extension.snapshot();
            }

            public String instructions() {
                return extension.instructions() + "\n\n本次是定时自动化的无人值守运行，未提供 propose_command；需要构建或测试时，在回答中列出建议执行的命令。";
            }

            public void submitted(String runId) {
                extension.submitted(runId);
            }

            public WorkspaceTools open(String runId, WorkspaceTools local, ModelProvider.Cancellation cancellation)
                    throws Exception {
                return extension.open(runId, new CommandFreeWorkspaceTools(local), cancellation);
            }

            public void close() {
                extension.close();
            }
        };
    }

    @Override
    public RunConfiguration snapshot(ModelSelection selection) {
        var profile = store.profile(selection.profileId() == null ? "default" : selection.profileId());
        HarnessSettings captured = profile.settings();
        var chosen = new ModelSelection(
                profile.id(),
                selection.reasoningEffort() == null ? profile.reasoningEffort() : selection.reasoningEffort());
        int keepSteps = keepRecentToolImageSteps == null
                ? RunConfiguration.DEFAULT_KEEP_RECENT_TOOL_IMAGE_STEPS
                : Math.max(1, Math.min(32, keepRecentToolImageSteps.getAsInt()));
        return new RunConfiguration(
                info(captured),
                Duration.ofSeconds(captured.runTimeoutSeconds()),
                captured.contextWindowTokens(),
                captured.maxOutputTokens(),
                captured.maxToolsPerRequest(),
                new JtokkitTokenCounter(captured.modelName()),
                workspace -> {
                    var model = provider(captured);
                    try {
                        var roots = WorkspaceRoots.directories(workspace);
                        var delegates = new java.util.ArrayList<WorkspaceTools>();
                        for (int i = 0; i < roots.size(); i++) {
                            WorkspaceTools root = new LocalWorkspaceTools(
                                    Path.of(roots.get(i)), Duration.ofSeconds(captured.toolTimeoutSeconds()));
                            // Revalidate the captured root before using its immutable review-directory mapping.
                            if (!root.workspace().equals(roots.get(i)))
                                throw new java.io.IOException("Workspace changed");
                            root = new GitWorkspaceTools(root, Duration.ofSeconds(captured.toolTimeoutSeconds()));
                            String prefix = roots.size() > 1 ? "@" + (i + 1) + "/" : "";
                            if (changes != null) root = new ReviewWorkspaceTools(root, changes, workspace, prefix);
                            if (commands != null) root = new CommandWorkspaceTools(root, commands, workspace, prefix);
                            delegates.add(root);
                        }
                        WorkspaceTools tools = roots.isEmpty()
                                ? WorkspaceTools.disabled()
                                : roots.size() == 1
                                        ? delegates.getFirst()
                                        : new MultiWorkspaceTools(workspace, delegates);
                        return new RunConfiguration.Resources(model, tools, model::close);
                    } catch (Exception error) {
                        model.close();
                        throw new ModelException("会话工作区不可访问，请确认目录仍存在，或切换工作区后重试");
                    }
                },
                chosen,
                keepSteps, endpointFingerprint(captured.baseUrl()));
    }

    /** Bind recovery to the configured service endpoint without storing a URL or credential in the run. */
    private static String endpointFingerprint(String baseUrl) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.util.Objects.toString(baseUrl, "").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
