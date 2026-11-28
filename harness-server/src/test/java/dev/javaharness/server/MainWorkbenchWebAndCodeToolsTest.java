package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;

import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.adapters.memory.JdbcMemoryStore;
import dev.javaharness.adapters.workspace.FileChangeService;
import dev.javaharness.server.service.SettingsService;
import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.run.ApprovalMode;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunExtension;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.Session;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.FileChange;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"harness.automations.enabled=false", "harness.usage.warm-up=false"})
class MainWorkbenchWebAndCodeToolsTest {
    @TempDir
    static Path dataDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add(
                "spring.datasource.url",
                () -> "jdbc:h2:file:" + dataDir.resolve("test-db").toAbsolutePath()
                        + ";DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0");
        registry.add(
                "harness.settings.key-file",
                () -> dataDir.resolve("settings.key").toAbsolutePath().toString());
        registry.add(
                "harness.plugins.directory",
                () -> dataDir.resolve("plugins").toAbsolutePath().toString());
        registry.add(
                "harness.bots.library-directory",
                () -> dataDir.resolve("bot-library").toAbsolutePath().toString());
    }

    @Autowired
    SettingsService settings;

    @Autowired
    SessionStore sessions;

    @Autowired
    FileChangeService fileChanges;

    @Autowired
    JdbcMemoryStore memoryStore;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void mainWorkbenchExposesWebAndFindFilesForWorkspaceButKeepsChatOnlyToolFree(@TempDir Path workspace)
            throws Exception {
        Path ws = workspace.toRealPath();
        Session withWs = sessions.createSession("有工作区会话", ws.toString());
        Session chatOnly = sessions.createSession("纯聊天会话");

        RunConfiguration config = settings.snapshot(ModelSelection.DEFAULT);
        try (RunConfiguration.Resources wsRes = config.resources().open(ws.toString());
                RunExtension wsExt = settings.extensions(withWs, "test")) {
            WorkspaceTools tools = wsExt.open("run-ws", wsRes.tools(), () -> {});
            assertThat(tools.definitions())
                    .extracting(ToolDefinition::name)
                    .contains("find_files", "search_files", "propose_file_change", "web_search", "web_fetch");
        }

        try (RunConfiguration.Resources chatRes = config.resources().open("");
                RunExtension chatExt = settings.extensions(chatOnly, "hello")) {
            WorkspaceTools tools = chatExt.open("run-chat", chatRes.tools(), () -> {});
            assertThat(tools.definitions()).isEmpty();
        }
    }

    @Test
    void fileChangeSupportsReplaceAllAndDeleteWithManualReviewAndRevert(@TempDir Path workspace) throws Exception {
        Path ws = workspace.toRealPath();
        Path target = Files.writeString(ws.resolve("Sample.txt"), "old\nkeep\nold\n");
        Path removable = Files.writeString(ws.resolve("Obsolete.txt"), "bye world\n");

        Session session = sessions.createSession("代码增强测试", ws.toString());
        String runId = sessions.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "批量替换并删除文件",
                        "NORMAL",
                        configInfo(),
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""),
                        "",
                        ApprovalMode.MANUAL)
                .run()
                .id();
        sessions.transition(runId, RunStatus.RUNNING, "");

        FileChange replaced =
                fileChanges.propose(runId, "c-replace-all", ws.toString(), "Sample.txt", "replace", "old", "new", true);
        assertThat(replaced.status()).isEqualTo("PENDING");
        assertThat(replaced.afterContent()).isEqualTo("new\nkeep\nnew\n");

        FileChange deleted =
                fileChanges.propose(runId, "c-delete", ws.toString(), "Obsolete.txt", "delete", "", "", false);
        assertThat(deleted.status()).isEqualTo("PENDING");
        assertThat(deleted.beforeContent()).isEqualTo("bye world\n");
        assertThat(deleted.afterContent()).isEmpty();
        assertThat(Files.exists(removable)).isTrue();

        sessions.transition(runId, RunStatus.COMPLETED, "done");

        FileChange appliedReplace = fileChanges.apply(replaced.id());
        assertThat(appliedReplace.status()).isEqualTo("APPLIED");
        assertThat(Files.readString(target)).isEqualTo("new\nkeep\nnew\n");

        FileChange appliedDelete = fileChanges.apply(deleted.id());
        assertThat(appliedDelete.status()).isEqualTo("APPLIED");
        assertThat(Files.exists(removable)).isFalse();

        FileChange revertedDelete = fileChanges.revert(deleted.id());
        assertThat(revertedDelete.status()).isEqualTo("REVERTED");
        assertThat(Files.exists(removable)).isTrue();
        assertThat(Files.readString(removable)).isEqualTo("bye world\n");
    }

    @Test
    void fileChangeSmartModeDeletesImmediatelyAndReverts(@TempDir Path workspace) throws Exception {
        Path ws = workspace.toRealPath();
        Path removable = Files.writeString(ws.resolve("Temp.txt"), "temp content");

        Session session = sessions.createSession("智能删除测试", ws.toString());
        String runId = sessions.submit(
                        session.id(),
                        UUID.randomUUID().toString(),
                        "删除临时文件",
                        "NORMAL",
                        configInfo(),
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""),
                        "",
                        ApprovalMode.SMART)
                .run()
                .id();
        sessions.transition(runId, RunStatus.RUNNING, "");

        FileChange deleted =
                fileChanges.propose(runId, "c-smart-del", ws.toString(), "Temp.txt", "delete", "", "", false);
        assertThat(deleted.status()).isEqualTo("APPLIED");
        assertThat(Files.exists(removable)).isFalse();

        sessions.transition(runId, RunStatus.COMPLETED, "deleted");
        FileChange reverted = fileChanges.revert(deleted.id());
        assertThat(reverted.status()).isEqualTo("REVERTED");
        assertThat(Files.readString(removable)).isEqualTo("temp content");
    }

    @Test
    void memoryStoreExcludesBotSessionsFromMining(@TempDir Path workspace) throws Exception {
        Path ws = workspace.toRealPath();
        var botStore = new BotStore(jdbc);
        Session botSession = sessions.createSession("Bot 隐藏会话", ws.toString());
        botStore.attachChatSession(botSession.id(), "bot-test-id");
        String runId = sessions.submit(
                        botSession.id(),
                        UUID.randomUUID().toString(),
                        "bot message",
                        "NORMAL",
                        configInfo(),
                        ModelSelection.DEFAULT,
                        new ModelSelection("default", ""),
                        "",
                        ApprovalMode.MANUAL)
                .run()
                .id();
        sessions.transition(runId, RunStatus.RUNNING, "");
        sessions.transition(runId, RunStatus.COMPLETED, "bot reply");

        memoryStore.enqueueRun(runId);
        Integer jobs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM harness_memory_job WHERE run_id=?", Integer.class, runId);
        assertThat(jobs).isZero();
    }

    private dev.javaharness.spi.model.ModelInfo configInfo() {
        return new dev.javaharness.spi.model.ModelInfo("openai-compatible", "test-model", true);
    }
}
