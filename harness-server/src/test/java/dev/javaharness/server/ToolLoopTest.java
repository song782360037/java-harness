package dev.javaharness.server;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import dev.javaharness.adapters.session.JdbcSessionStore;
import dev.javaharness.adapters.workspace.LocalWorkspaceTools;
import dev.javaharness.core.DefaultAgentEngine;
import dev.javaharness.spi.model.ModelImage;
import dev.javaharness.spi.model.ModelInfo;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelTurn;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.run.RunStep;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.tool.ToolExecution;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class ToolLoopTest {
    @TempDir
    Path directory;

    JdbcSessionStore store;
    JdbcTemplate jdbc;
    WorkspaceTools tools;
    List<ModelRequest> requests = new CopyOnWriteArrayList<>();
    static final ModelInfo INFO = new ModelInfo("openai-compatible", "test", true);

    @BeforeEach
    void setup() throws Exception {
        open("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        Files.writeString(directory.resolve("App.java"), "class App {}\n");
        tools = new LocalWorkspaceTools(directory, Duration.ofSeconds(5));
    }

    void open(String url) {
        var ds = new DriverManagerDataSource(url, "sa", "");
        Flyway.configure().dataSource(ds).load().migrate();
        jdbc = new JdbcTemplate(ds);
        store = new JdbcSessionStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)));
    }

    @FunctionalInterface
    interface Reply {
        ModelTurn run(ModelRequest request, ModelProvider.Cancellation cancel) throws Exception;
    }

    ModelProvider model(Reply reply) {
        return new ModelProvider() {
            public ModelInfo info() {
                return INFO;
            }

            public void stream(ModelRequest request, Cancellation cancel, Consumer<String> text) {
                throw new AssertionError("Use complete");
            }

            public ModelTurn complete(ModelRequest request, Cancellation cancel, Consumer<String> text)
                    throws Exception {
                requests.add(request);
                assertThat(store.modelRequests(request.runId()).getLast()).isEqualTo(request);
                ModelTurn result = reply.run(request, cancel);
                if (!result.text().isEmpty()) text.accept(result.text());
                return result;
            }
        };
    }

    ToolCall read(String id) {
        return new ToolCall(id, "read_file", "{\"path\":\"App.java\"}");
    }

    /** Distinct reads of a long file, so a long investigation keeps finding new evidence. */
    ToolCall readLine(String id, int line) {
        return new ToolCall(
                id, "read_file", "{\"path\":\"Long.java\",\"start_line\":" + line + ",\"end_line\":" + line + "}");
    }

    void writeLongFile() throws Exception {
        Files.writeString(
                directory.resolve("Long.java"),
                String.join(
                        "\n",
                        java.util.stream.IntStream.rangeClosed(1, 50)
                                .mapToObj(i -> "// line " + i)
                                .toList()));
    }

    ModelTurn answer() {
        return new ModelTurn("分析完成", List.of());
    }

    DefaultAgentEngine engine(ModelProvider model, WorkspaceTools workspace, int maxTools, int budget) {
        return new DefaultAgentEngine(store, model, Duration.ofSeconds(15), budget, workspace, maxTools);
    }

    Run submit(DefaultAgentEngine engine, String session) {
        return engine.submit(session, UUID.randomUUID().toString(), "分析项目", "NORMAL")
                .run();
    }

    Run settled(Run run) {
        await().atMost(Duration.ofSeconds(5))
                .until(() -> !store.run(run.id()).status().active());
        return store.run(run.id());
    }

    @Test
    void orderedToolsSnapshotsAndWholeHistorySurviveDatabaseReopen() {
        String url =
                "jdbc:h2:file:" + directory.resolve("history").toString().replace('\\', '/') + ";DB_CLOSE_DELAY=-1";
        open(url);
        ModelProvider model = model((request, cancel) -> request.step() == 1
                ? new ModelTurn(
                        "先读取代码",
                        List.of(read("read"), new ToolCall("search", "search_files", "{\"query\":\"class App\"}")))
                : answer());
        String session = store.createSession("tools").id();
        Run first;
        List<ModelMessage> transcript;
        try (var engine = engine(model, tools, 8, 32000)) {
            first = settled(submit(engine, session));
            assertThat(first.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(first.workspace()).isEqualTo(tools.workspace());
            assertThat(store.tools(first.id()))
                    .extracting(ToolExecution::status)
                    .containsExactly("COMPLETED", "COMPLETED");
            assertThat(store.tools(first.id()))
                    .extracting(ToolExecution::output)
                    .allMatch(text -> text.contains("class App"));
            assertThat(store.modelRequests(first.id()))
                    .extracting(ModelRequest::step)
                    .containsExactly(1, 2);
            assertThat(store.steps(first.id()))
                    .extracting(RunStep::step, RunStep::outputStart)
                    .containsExactly(tuple(1, 0), tuple(2, "先读取代码".length()));
            assertThat(store.steps(first.id()))
                    .allSatisfy(step -> assertThat(step.finishedAt()).isAfterOrEqualTo(step.startedAt()));
            assertThat(store.tools(first.id()))
                    .allSatisfy(tool -> assertThat(tool.finishedAt()).isAfterOrEqualTo(tool.startedAt()));
            transcript = store.conversation(first.id());
            assertThat(transcript)
                    .extracting(ModelMessage::role)
                    .containsExactly("user", "assistant", "tool", "tool", "assistant");
            ModelMessage.validate(transcript, false);
        }
        jdbc.execute("SHUTDOWN");
        open(url);
        try (var engine = engine(model((request, cancel) -> answer()), tools, 8, 32000)) {
            assertThat(store.conversation(first.id())).isEqualTo(transcript);
            assertThat(store.tools(first.id())).hasSize(2);
            Run next = settled(submit(engine, session));
            assertThat(next.context().includedTurns()).isEqualTo(1);
            assertThat(store.modelRequest(next.id()).messages().subList(0, 5)).isEqualTo(transcript);
            ModelMessage.validate(store.modelRequest(next.id()).messages(), true);
        }
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void distinctReadsOverlapButFinishBeforeSerialWorkAndKeepWireOrder() {
        var both = new CountDownLatch(2);
        var completed = new AtomicInteger();
        WorkspaceTools batch = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return List.of(
                        new ToolDefinition(
                                "read_file", "read", java.util.Map.of(), ToolDefinition.Policy.PARALLEL_READ),
                        new ToolDefinition("serial", "serial", java.util.Map.of()));
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
                if (call.name().equals("serial")) assertThat(completed.get()).isEqualTo(2);
                else {
                    both.countDown();
                    assertThat(both.await(2, TimeUnit.SECONDS)).isTrue();
                    completed.incrementAndGet();
                }
                return new Result(true, call.id());
            }
        };
        var provider = model((request, cancel) -> request.step() == 1
                ? new ModelTurn(
                        "", List.of(readLine("left", 1), readLine("right", 2), new ToolCall("end", "serial", "{}")))
                : answer());
        try (var engine = engine(provider, batch, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("batch").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(requests.getLast().messages().subList(2, 5))
                    .extracting(ModelMessage::content)
                    .containsExactly("left", "right", "end");
        }
    }

    @Test
    void discoveryOnlyAuthorizesMatchingToolsOnTheFollowingStep() {
        var invoked = new CopyOnWriteArrayList<String>();
        WorkspaceTools plugins = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return java.util.stream.IntStream.range(0, 150)
                        .mapToObj(index -> new ToolDefinition(
                                "plugin_" + index,
                                "lookup " + index,
                                java.util.Map.of("type", "object"),
                                ToolDefinition.Policy.DISCOVERABLE))
                        .toList();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) {
                invoked.add(call.id());
                return new Result(true, "ok");
            }
        };
        var provider = model((request, cancel) -> switch (request.step()) {
            case 1 ->
                new ModelTurn(
                        "",
                        List.of(
                                new ToolCall("discover", "search_tools", "{\"query\":\"lookup 149\"}"),
                                new ToolCall("early", "plugin_149", "{}")));
            case 2 ->
                new ModelTurn(
                        "",
                        List.of(
                                new ToolCall("allowed", "plugin_149", "{}"),
                                new ToolCall("hidden", "plugin_100", "{}")));
            default -> answer();
        });
        try (var engine = engine(provider, plugins, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("catalog").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(invoked).containsExactly("allowed");
            assertThat(requests.getLast().tools()).extracting(ToolDefinition::name).doesNotContain("plugin_149");
            assertThat(requests.getFirst().tools())
                    .extracting(ToolDefinition::name)
                    .contains("search_tools")
                    .doesNotContain("plugin_149");
            assertThat(requests.get(1).tools())
                    .extracting(ToolDefinition::name)
                    .contains("plugin_149")
                    .doesNotContain("plugin_100");
        }
    }

    @Test
    void failedVerificationRequiresCorrectionWithoutPublishingTheRejectedAnswer() {
        var attempts = new AtomicInteger();
        WorkspaceTools checks = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return List.of(new ToolDefinition("verify", "test", java.util.Map.of()));
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) {
                boolean passed = attempts.incrementAndGet() == 2;
                return new Result(
                        passed,
                        passed ? "ok" : "failure",
                        List.of(),
                        passed ? Evidence.TEST_OK : Evidence.TEST_FAILED);
            }
        };
        var provider = model((request, cancel) -> switch (request.step()) {
            case 1, 3 -> new ModelTurn("", List.of(new ToolCall("check" + request.step(), "verify", "{}")));
            case 2 -> new ModelTurn("测试全部通过，错误声明", List.of());
            default -> new ModelTurn("复测通过", List.of());
        });
        try (var engine = engine(provider, checks, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("verification").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.output()).isEqualTo("复测通过");
            assertThat(requests.get(2).instructions()).contains("执行证据冲突");
            assertThat(attempts.get()).isEqualTo(2);
            ModelMessage.validate(store.conversation(run.id()), false);
        }
    }

    @Test
    void pendingPlanCannotBeReportedAsFinishedTwice() {
        var todo = new dev.javaharness.adapters.todo.TodoWorkspaceTools(tools);
        var provider = model((request, cancel) -> request.step() == 1
                ? new ModelTurn(
                        "",
                        List.of(
                                new ToolCall(
                                        "plan",
                                        "update_todos",
                                        "{\"todos\":[{\"content\":\"检查\",\"status\":\"in_progress\",\"acceptance\":\"输出正确\"}]}")))
                : new ModelTurn("全部完成", List.of()));
        try (var engine = engine(provider, todo, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("plan").id()));
            assertThat(run.status()).isEqualTo(RunStatus.FAILED);
            assertThat(run.output()).doesNotContain("全部完成");
            assertThat(requests).hasSize(3);
            assertThat(store.tools(run.id()).getFirst().output()).contains("检查 → 输出正确");
        }
    }

    @Test
    void toolFailureIsPairedAndReturnedToModelForCorrection() {
        var model = model((request, cancel) -> switch (request.step()) {
            case 1 -> new ModelTurn("", List.of(new ToolCall("bad", "read_file", "{\"path\":\"../outside\"}")));
            case 2 -> {
                assertThat(request.messages().getLast().content()).contains("无法访问");
                yield new ModelTurn("", List.of(read("good")));
            }
            default -> answer();
        });
        try (var engine = engine(model, tools, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("correction").id()));
            assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(store.tools(run.id())).extracting(ToolExecution::status).containsExactly("FAILED", "COMPLETED");
            assertThat(store.modelRequests(run.id())).hasSize(3);
        }
    }

    @Test
    void budgetCompactsLargeResultsBeforeAnotherModelCall() throws Exception {
        var model = model((request, cancel) ->
                request.step() == 1 ? new ModelTurn("", List.of(read("r" + request.step()))) : answer());
        Files.writeString(directory.resolve("App.java"), "x".repeat(30000));
        try (var engine = engine(model, tools, 32, 4000)) {
            Run run = settled(submit(engine, store.createSession("budget").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(requests).hasSize(2);
            assertThat(requests.getLast().messages().getLast().content()).contains("已压缩", "read_tool_output");
            assertThat(store.tools(run.id()).getFirst().output().length()).isGreaterThan(1024);
            assertThat(requests.getLast().context().tokens()).isLessThan(3000);
            ModelMessage.validate(store.conversation(run.id()), false);
        }
    }

    @Test
    void alternatingToolsAndFailedBatchesHaveBoundedRecovery() throws Exception {
        writeLongFile();
        for (boolean alternate : List.of(true, false)) {
            var model = model((request, cancel) -> request.finalAnswerOnly()
                    ? answer()
                    : new ModelTurn(
                            "",
                            List.of(
                                    alternate
                                            ? readLine("r" + request.step(), 1 + request.step() % 2)
                                            : new ToolCall("f" + request.step(), "missing" + request.step(), "{}"))));
            try (var engine = engine(model, tools, 8, 32000)) {
                Run run = settled(submit(engine, store.createSession("loop").id()));
                assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
                assertThat(store.tools(run.id())).hasSize(alternate ? 6 : 4);
                assertThat(run.detail()).contains(alternate ? "交替" : "未成功");
                assertThat(requests.getLast().finalAnswerOnly()).isTrue();
            }
        }
    }

    @Test
    void oversizedArgumentsForceEvidenceOnlyAnswerWithoutReplayingTools() {
        var model = model((request, cancel) -> request.step() == 1
                ? new ModelTurn(
                        "", List.of(new ToolCall("huge", "read_file", "{\"path\":\"" + "x".repeat(18000) + "\"}")))
                : answer());
        try (var engine = engine(model, fixed(call -> "evidence"), 8, 4000)) {
            Run run = settled(submit(engine, store.createSession("close").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(requests.getLast().finalAnswerOnly()).isTrue();
            assertThat(requests.getLast().messages().getFirst().content()).contains("分析项目", "evidence");
            assertThat(store.tools(run.id())).hasSize(1);
        }
    }

    @Test
    void cancellationDuringToolDropsLateResultAndPreventsNextToolAndModel() throws Exception {
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executions = new AtomicInteger();
        WorkspaceTools blocking = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return tools.definitions();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) throws Exception {
                executions.incrementAndGet();
                reached.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    release.await();
                }
                return new Result(true, "late result");
            }
        };
        try (var engine = engine(
                model((request, cancel) -> new ModelTurn("", List.of(read("a"), read("b")))), blocking, 8, 32000)) {
            Run run = submit(engine, store.createSession("cancel").id());
            assertThat(reached.await(3, TimeUnit.SECONDS)).isTrue();
            engine.cancel(run.id());
            assertThat(store.run(run.id()).status()).isEqualTo(RunStatus.CANCELLING);
            release.countDown();
            assertThat(settled(run).status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(executions).hasValue(1);
            assertThat(requests).hasSize(1);
            assertThat(store.tools(run.id()))
                    .allMatch(tool ->
                            tool.status().equals("CANCELLED") && !tool.output().contains("late result"));
            assertThat(store.tools(run.id()))
                    .allSatisfy(tool -> assertThat(tool.finishedAt()).isNotNull());
            assertThat(store.steps(run.id()))
                    .allSatisfy(step -> assertThat(step.finishedAt()).isNotNull());
        } finally {
            release.countDown();
        }
    }

    @Test
    void excessToolsDoNoWorkAndCanBeRequestedAgainInTheNextStep() {
        var executions = new AtomicInteger();
        WorkspaceTools counted = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return tools.definitions();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) {
                executions.incrementAndGet();
                return new Result(true, call.id());
            }
        };
        var model = model((request, cancel) -> switch (request.step()) {
            case 1 ->
                new ModelTurn(
                        "",
                        java.util.stream.IntStream.range(0, 9)
                                .mapToObj(i -> read("r" + i))
                                .toList());
            case 2 -> {
                assertThat(executions).hasValue(8);
                assertThat(request.messages().getLast().toolCallId()).isEqualTo("r8");
                assertThat(request.messages().getLast().content()).contains("未执行");
                yield new ModelTurn("", List.of(read("retry-r8")));
            }
            default -> answer();
        });
        try (var engine = engine(model, counted, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("tool-budget").id()));
            assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(executions).hasValue(9);
            assertThat(store.tools(run.id()).get(8).status()).isEqualTo("SKIPPED");
            assertThat(store.tools(run.id()).get(9).status()).isEqualTo("COMPLETED");
            assertThat(requests).hasSize(3);
            ModelMessage.validate(store.conversation(run.id()), false);
        }
    }

    @Test
    void explicitRecoveryReconcilesCurrentFilesWithoutReplayingActions() {
        String session = store.createSession("reconcile", tools.workspace()).id();
        var source = store.submit(session, UUID.randomUUID().toString(), "原始需求", "NORMAL", INFO)
                .run();
        store.transition(source.id(), RunStatus.RUNNING, "");
        store.beginTools(source.id(), 1, List.of(new ToolCall("cmd", "propose_command", "{\"command\":\"private\"}")));
        store.updateTool(source.id(), "cmd", "RUNNING", "");
        var provider = model((request, cancellation) -> request.step() == 1
                ? new ModelTurn("", List.of(new ToolCall("again", "propose_command", "{}"), read("current")))
                : answer());
        try (var engine = engine(provider, tools, 8, 32000)) {
            String key = UUID.randomUUID().toString();
            assertThat(store.run(source.id()).status()).isEqualTo(RunStatus.INTERRUPTED);
            var recovered = settled(engine.resume(session, source.id(), key).run());
            assertThat(recovered.status()).as(recovered.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(engine.resume(session, source.id(), key).run().id()).isEqualTo(recovered.id());
            assertThat(requests).hasSize(2);
            assertThat(requests.getFirst().messages().getLast().content())
                    .contains("原始需求", "propose_command INTERRUPTED")
                    .doesNotContain("private");
            assertThat(requests.getFirst().tools())
                    .extracting(ToolDefinition::name)
                    .doesNotContain("delegate_task", "propose_command", "propose_file_change", "spawn_agent");
            assertThat(store.tools(recovered.id()))
                    .extracting(ToolExecution::status)
                    .containsExactly("FAILED", "COMPLETED");
            assertThat(store.tools(recovered.id()).getLast().output()).contains("class App");
            assertThatThrownBy(() -> engine.resume(
                            session, recovered.id(), UUID.randomUUID().toString()))
                    .hasMessageContaining("未完成");
            assertThatThrownBy(() -> engine.resume(store.createSession("other").id(), source.id(), key))
                    .hasMessageContaining("本会话");
            store.updateWorkspace(session, "");
            assertThat(engine.resume(session, source.id(), key).run().id()).isEqualTo(recovered.id());
            assertThatThrownBy(() -> engine.resume(
                            session, source.id(), UUID.randomUUID().toString()))
                    .hasMessageContaining("原工作区");
        }
    }

    @Test
    void recoveryRequiresTheSameServiceIdentityEvenForTheSameModelName() {
        var session = store.createSession("endpoint", tools.workspace()).id();
        var source = store.submit(session, UUID.randomUUID().toString(), "旧任务", "NORMAL", INFO).run();
        store.transition(source.id(), RunStatus.INTERRUPTED, "stop");
        jdbc.update("UPDATE harness_run SET service_fingerprint='old' WHERE id=?", source.id());
        try (var engine = engine(model((request, cancel) -> answer()), tools, 8, 32000)) {
            assertThatThrownBy(() -> engine.resume(session, source.id(), UUID.randomUUID().toString())).hasMessageContaining("模型服务");
            assertThat(requests).isEmpty();
            assertThat(store.snapshot(session).runs()).hasSize(1);
        }
    }

    @Test
    void recoveryInterruptsPendingAndRunningToolsWithoutReexecution() {
        Run run = store.submit(
                        store.createSession("restart").id(), UUID.randomUUID().toString(), "prompt", "NORMAL", INFO)
                .run();
        store.transition(run.id(), RunStatus.RUNNING, "");
        store.beginTools(run.id(), 1, List.of(read("a"), read("b")));
        store.updateTool(run.id(), "a", "RUNNING", "");
        try (var engine = engine(model((request, cancel) -> answer()), tools, 8, 32000)) {
            assertThat(store.run(run.id()).status()).isEqualTo(RunStatus.INTERRUPTED);
            assertThat(store.tools(run.id()))
                    .extracting(ToolExecution::status)
                    .containsExactly("INTERRUPTED", "INTERRUPTED");
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void longInvestigationRunsUntilModelHasEnoughEvidence() throws Exception {
        writeLongFile();
        var model = model((request, cancel) -> {
            assertThat(request.finalAnswerOnly()).isFalse();
            return request.step() <= 40
                    ? new ModelTurn("", List.of(readLine("r" + request.step(), request.step())))
                    : answer();
        });
        try (var engine = new DefaultAgentEngine(store, model, Duration.ofSeconds(30), 32000, tools, 32)) {
            Run submitted =
                    submit(engine, store.createSession("long-investigation").id());
            await().atMost(Duration.ofSeconds(20))
                    .until(() -> !store.run(submitted.id()).status().active());
            Run run = store.run(submitted.id());
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.output()).isEqualTo("分析完成");
            assertThat(run.detail()).isEmpty();
            assertThat(requests).hasSize(41);
            assertThat(store.modelRequests(run.id()).getLast().step()).isEqualTo(41);
            assertThat(store.tools(run.id()))
                    .hasSize(40)
                    .allMatch(tool -> tool.status().equals("COMPLETED"));
            ModelMessage.validate(store.conversation(run.id()), false);
        }
    }

    @Test
    void unboundedInvestigationCanStillBeStoppedByUser() throws Exception {
        writeLongFile();
        var reached = new CountDownLatch(1);
        var model = model((request, cancel) -> {
            if (request.step() < 10) return new ModelTurn("", List.of(readLine("r" + request.step(), request.step())));
            assertThat(request.finalAnswerOnly()).isFalse();
            reached.countDown();
            new CountDownLatch(1).await();
            return answer();
        });
        try (var engine = engine(model, tools, 32, 32000)) {
            Run run = submit(engine, store.createSession("stop-unbounded").id());
            assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue();
            engine.cancel(run.id());
            assertThat(settled(run).status()).isEqualTo(RunStatus.CANCELLED);
            assertThat(requests).hasSize(10);
            assertThat(store.modelRequests(run.id()).getLast().finalAnswerOnly())
                    .isFalse();
        }
    }

    @Test
    void softDeadlineSkipsRemainingToolsAndRequestsAFinalAnswer() throws Exception {
        WorkspaceTools slow = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return tools.definitions();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) throws Exception {
                Thread.sleep(5_000);
                return new Result(true, "slow result");
            }
        };
        var model = model((request, cancel) ->
                request.finalAnswerOnly() ? answer() : new ModelTurn("", List.of(read("a"), read("b"))));
        try (var engine = new DefaultAgentEngine(store, model, Duration.ofSeconds(6), 32000, slow, 32)) {
            Run submitted = submit(engine, store.createSession("soft-deadline").id());
            await().atMost(Duration.ofSeconds(12))
                    .until(() -> !store.run(submitted.id()).status().active());
            Run run = store.run(submitted.id());
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.detail()).contains("时间预算");
            assertThat(store.tools(run.id())).extracting(ToolExecution::status).containsExactly("COMPLETED", "SKIPPED");
            assertThat(requests).hasSize(2);
            assertThat(requests.getLast().finalAnswerOnly()).isTrue();
            assertThat(requests.getLast().tools()).isEmpty();
        }
    }

    @Test
    void oversizedToolHistoryKeepsTheQuestionAndAnswerButExcludesOtherWorkspaces() throws Exception {
        Files.writeString(directory.resolve("App.java"), "x".repeat(30000));
        String session = store.createSession("history").id();
        var model = model((request, cancel) -> request.step() == 1 ? new ModelTurn("", List.of(read("r"))) : answer());
        try (var engine = engine(model, tools, 8, 32000)) {
            assertThat(settled(submit(engine, session)).status()).isEqualTo(RunStatus.COMPLETED);
        }
        try (var engine = engine(model((request, cancel) -> answer()), tools, 8, 4000)) {
            Run run = settled(submit(engine, session));
            assertThat(run.context().droppedTurns()).isZero();
            assertThat(store.modelRequest(run.id()).messages())
                    .extracting(ModelMessage::content)
                    .containsExactly("分析项目", "分析完成", "分析项目");
        }
        try (var engine = engine(model((request, cancel) -> answer()), WorkspaceTools.disabled(), 8, 32000)) {
            Run run = settled(submit(engine, session));
            assertThat(run.context().excludedTurns()).isEqualTo(2);
            assertThat(store.modelRequest(run.id()).messages()).hasSize(1);
        }
    }

    WorkspaceTools fixed(java.util.function.Function<ToolCall, String> output) {
        return new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return tools.definitions();
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) {
                return new Result(true, output.apply(call));
            }
        };
    }

    @Test
    void largeToolOutputIsPreviewedForTheModelAndReadableBySlices() {
        String full = "H".repeat(10_000) + "MIDDLE-MARKER" + "T".repeat(10_000);
        var model = model((request, cancel) -> switch (request.step()) {
            case 1 -> {
                assertThat(request.tools()).extracting(ToolDefinition::name).contains("read_tool_output");
                yield new ModelTurn("", List.of(read("big")));
            }
            case 2 -> {
                String preview = request.messages().getLast().content();
                assertThat(preview).hasSizeLessThan(10_000).contains("read_tool_output", "call_id=big");
                assertThat(preview)
                        .doesNotContain("MIDDLE-MARKER")
                        .startsWith("HHH")
                        .endsWith("TTT");
                yield new ModelTurn(
                        "",
                        List.of(
                                new ToolCall(
                                        "slice",
                                        "read_tool_output",
                                        "{\"call_id\":\"big\",\"offset\":9990,\"limit\":100}"),
                                new ToolCall("missing", "read_tool_output", "{\"call_id\":\"nope\"}"),
                                new ToolCall("bad", "read_tool_output", "{\"call_id\":\"big\",\"offset\":-5}")));
            }
            case 3 -> {
                var results = request.messages()
                        .subList(
                                request.messages().size() - 3,
                                request.messages().size());
                assertThat(results.get(0).content()).contains("MIDDLE-MARKER", "offset=10090");
                assertThat(results.get(1).content()).contains("未找到");
                assertThat(results.get(2).content()).contains("offset 需为非负整数");
                yield answer();
            }
            default -> throw new AssertionError("unexpected step");
        });
        try (var engine = engine(model, fixed(call -> full), 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("spill").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(store.tools(run.id()))
                    .extracting(ToolExecution::status)
                    .containsExactly("COMPLETED", "COMPLETED", "FAILED", "FAILED");
            assertThat(store.tools(run.id()).getFirst().output()).isEqualTo(full);
            assertThat(store.conversation(run.id()).get(2).content()).doesNotContain("MIDDLE-MARKER");
        }
    }

    @Test
    void fullToolListLeavesOutputsWholeInsteadOfExceedingTheToolLimit() {
        String full = "H".repeat(10_000) + "MIDDLE-MARKER" + "T".repeat(10_000);
        var many = java.util.stream.IntStream.range(0, 128)
                .mapToObj(i -> new ToolDefinition("t" + i, "tool " + i, java.util.Map.of("type", "object")))
                .toList();
        WorkspaceTools crowded = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return many;
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) {
                return new Result(true, full);
            }
        };
        var model = model((request, cancel) -> {
            assertThat(request.tools()).hasSize(128);
            if (request.step() == 1) return new ModelTurn("", List.of(new ToolCall("big", "t0", "{}")));
            assertThat(request.messages().getLast().content()).isEqualTo(full);
            return answer();
        });
        try (var engine = engine(model, crowded, 8, 64000)) {
            Run run = settled(submit(engine, store.createSession("crowded").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(requests).hasSize(2);
        }
    }

    @Test
    void blankTurnsRetryOnceAndNeverCompleteWithoutText() {
        var blank = new ModelTurn("  ", List.of());
        try (var engine = engine(model((request, cancel) -> request.step() == 1 ? blank : answer()), tools, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("recover").id()));
            assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(store.conversation(run.id())).hasSize(2);
            assertThat(run.output()).isEqualTo(answer().text());
        }
        try (var engine = engine(model((request, cancel) -> blank), tools, 8, 32000)) {
            var run = settled(submit(engine, store.createSession("empty").id()));
            assertThat(run.status()).isEqualTo(RunStatus.FAILED);
            assertThat(store.modelRequests(run.id())).hasSize(2);
        }
    }

    @Test
    void intermittentRereadsAndFreshCallsDoNotStopTheBatch() throws Exception {
        writeLongFile();
        var model = model((request, cancel) -> switch (request.step()) {
            case 1, 3 -> new ModelTurn("", List.of(read("r" + request.step())));
            case 2, 4 -> new ModelTurn("", List.of(readLine("line" + request.step(), request.step())));
            case 5 -> new ModelTurn("", List.of(read("again"), readLine("fresh", 9)));
            default -> answer();
        });
        try (var engine = engine(model, tools, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("progress").id()));
            assertThat(store.tools(run.id()))
                    .hasSize(6)
                    .allMatch(tool -> tool.status().equals("COMPLETED"));
            assertThat(requests).noneMatch(ModelRequest::finalAnswerOnly);
        }
    }

    @Test
    void repeatedIdenticalCallsAndResultsStopToolsAndRequestAFinalAnswer() {
        var model = model((request, cancel) ->
                request.finalAnswerOnly() ? answer() : new ModelTurn("", List.of(read("r" + request.step()))));
        try (var engine = engine(model, tools, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("repeat").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.detail()).contains("重复的工具调用");
            assertThat(requests).hasSize(4);
            assertThat(requests.get(1).messages().getLast().content()).doesNotContain("没有获得新信息");
            assertThat(requests.get(2).messages().getLast().content()).contains("没有获得新信息");
            assertThat(requests.getLast().finalAnswerOnly()).isTrue();
            assertThat(requests.getLast().tools()).isEmpty();
            assertThat(requests.getLast().instructions()).contains("重复");
            assertThat(store.tools(run.id()))
                    .hasSize(3)
                    .allMatch(tool -> tool.status().equals("COMPLETED"));
        }
    }

    @Test
    void duplicatesWithinOneStepCountOnceAndStopOnlyAfterAnEarlierWarning() {
        var model = model((request, cancel) -> request.finalAnswerOnly()
                ? answer()
                : new ModelTurn(
                        "",
                        java.util.stream.Stream.of("a", "b", "c", "d")
                                .map(id -> read(id + request.step()))
                                .toList()));
        try (var engine = engine(model, tools, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("repeat-step").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            // Step 1 duplicates are warned but not stopped; step 3 reaches the third repeat and skips the rest.
            assertThat(requests.get(1).messages().getLast().content()).contains("没有获得新信息");
            assertThat(store.tools(run.id()))
                    .extracting(ToolExecution::status)
                    .containsExactly(
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "COMPLETED",
                            "SKIPPED",
                            "SKIPPED",
                            "SKIPPED");
            assertThat(requests).hasSize(4);
            assertThat(requests.getLast().finalAnswerOnly()).isTrue();
        }
    }

    @Test
    void sameCallWithChangingResultsIsNotTreatedAsRepeated() {
        var counter = new AtomicInteger();
        var model = model((request, cancel) ->
                request.step() <= 5 ? new ModelTurn("", List.of(read("r" + request.step()))) : answer());
        try (var engine = engine(model, fixed(call -> "status " + counter.incrementAndGet()), 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("changing").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.detail()).isEmpty();
            assertThat(requests).hasSize(6);
            assertThat(requests).noneMatch(ModelRequest::finalAnswerOnly);
        }
    }

    @Test
    void incompleteOrDuplicateToolPairsCannotBecomeRequests() {
        var user = new ModelMessage("user", "prompt");
        var assistant = new ModelMessage("assistant", "", List.of(read("a")), null);
        assertThatThrownBy(() -> ModelMessage.validate(List.of(user, assistant), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelMessage.validate(
                        List.of(user, assistant, new ModelMessage("tool", "result", List.of(), "wrong")), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelMessage.validate(
                        List.of(user, new ModelMessage("assistant", "", List.of(read("a"), read("a")), null)), true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void v3SnapshotsRemainReadableAfterV4Migration() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(ds).target("3").load().migrate();
        var old = new JdbcTemplate(ds);
        old.update("INSERT INTO harness_session(id,title,created_at) VALUES ('s','legacy',CURRENT_TIMESTAMP)");
        old.update("""
                INSERT INTO harness_run(id,session_id,request_id,prompt,scenario,status,output,detail,created_at,provider,model)
                VALUES ('r','s',?,'old','NORMAL','COMPLETED','answer','',CURRENT_TIMESTAMP,'openai-compatible','test')
                """, UUID.randomUUID().toString());
        old.update("INSERT INTO harness_model_request(run_id,request_json) VALUES ('r',?)", """
                {"runId":"r","model":"test","scenario":"NORMAL","messages":[{"role":"user","content":"old"}],
                 "context":{"includedTurns":0,"droppedTurns":0,"excludedTurns":0,"characters":3,"maxCharacters":32000}}
                """);
        Flyway.configure().dataSource(ds).load().migrate();
        var migrated = new JdbcSessionStore(old, new TransactionTemplate(new DataSourceTransactionManager(ds)));
        assertThat(migrated.modelRequest("r").step()).isEqualTo(1);
        assertThat(migrated.modelRequest("r").context().compactedTurns()).isZero();
        assertThat(migrated.modelRequests("r")).hasSize(1);
        assertThat(migrated.modelRequest("r").tools()).isEmpty();
        assertThat(migrated.modelRequest("r").instructions()).isEmpty();
        assertThat(migrated.modelRequest("r").finalAnswerOnly()).isFalse();
        assertThat(migrated.run("r").workspace()).isEmpty();
        assertThat(migrated.conversation("r"))
                .containsExactly(new ModelMessage("user", "old"), new ModelMessage("assistant", "answer"));
    }

    @Test
    void visualSlidingWindowPrunesOlderToolImagesAndChangingScreenshotsDoNotStall() {
        var stepCounter = new AtomicInteger();
        WorkspaceTools observer = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return List.of(new ToolDefinition("desktop_observe", "observe", java.util.Map.of("type", "object")));
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) {
                int n = stepCounter.incrementAndGet();
                String payload = java.util.Base64.getEncoder().encodeToString(("frame-" + n).getBytes());
                // Same text output every time, but different screenshot bytes.
                return new Result(
                        true, "screen-state", List.of(new ModelImage("frame-" + n + ".png", "image/png", payload)));
            }
        };
        ModelProvider visualModel = new ModelProvider() {
            public ModelInfo info() {
                return INFO;
            }

            public void stream(ModelRequest request, Cancellation cancel, Consumer<String> text) {
                throw new AssertionError("Use complete");
            }

            public ModelTurn complete(ModelRequest request, Cancellation cancel, Consumer<String> text) {
                requests.add(request);
                ModelTurn turn = request.step() <= 4
                        ? new ModelTurn("", List.of(new ToolCall("obs-" + request.step(), "desktop_observe", "{}")))
                        : answer();
                if (!turn.text().isEmpty()) text.accept(turn.text());
                return turn;
            }
        };
        try (var engine = engine(visualModel, observer, 8, 32000)) {
            Run run =
                    settled(submit(engine, store.createSession("visual-window").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.detail()).isEmpty();
            // 4 observe steps with identical call+text but distinct images must NOT trigger stalled repeat stop.
            assertThat(requests).hasSize(5);
            assertThat(requests).noneMatch(ModelRequest::finalAnswerOnly);

            // On step 5 (after 4 visual tool steps), only the latest K=2 steps keep raw images.
            var finalStepTools = requests.get(4).messages().stream()
                    .filter(msg -> msg.role().equals("tool"))
                    .toList();
            assertThat(finalStepTools).hasSize(4);
            assertThat(finalStepTools.get(0).images()).isEmpty();
            assertThat(finalStepTools.get(0).content()).contains("较早步骤的截图已省略");
            assertThat(finalStepTools.get(1).images()).isEmpty();
            assertThat(finalStepTools.get(1).content()).contains("较早步骤的截图已省略");
            assertThat(finalStepTools.get(2).images()).hasSize(1);
            assertThat(finalStepTools.get(2).images().getFirst().data()).isNotEmpty();
            assertThat(finalStepTools.get(3).images()).hasSize(1);
            assertThat(finalStepTools.get(3).images().getFirst().data()).isNotEmpty();

            // Persisted request snapshot strips raw image bytes on kept tool messages too.
            var persistedFinal = store.modelRequests(run.id()).get(4).messages().stream()
                    .filter(msg -> msg.role().equals("tool"))
                    .toList();
            assertThat(persistedFinal.get(2).images())
                    .singleElement()
                    .satisfies(img -> assertThat(img.data()).isEmpty());
            assertThat(persistedFinal.get(3).images())
                    .singleElement()
                    .satisfies(img -> assertThat(img.data()).isEmpty());

            // Completed conversation history carries zero raw images.
            assertThat(store.conversation(run.id()))
                    .allSatisfy(msg -> assertThat(msg.images()).isEmpty());
        }
    }

    @Test
    void identicalScreenshotsRepeatedThreeTimesStillTriggerStallGuard() {
        String sameBytes = java.util.Base64.getEncoder().encodeToString("unchanged-frame".getBytes());
        WorkspaceTools frozenObserver = new WorkspaceTools() {
            public String workspace() {
                return tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                return List.of(new ToolDefinition("desktop_observe", "observe", java.util.Map.of("type", "object")));
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancel) {
                return new Result(true, "same", List.of(new ModelImage("same.png", "image/png", sameBytes)));
            }
        };
        ModelProvider visualModel = new ModelProvider() {
            public ModelInfo info() {
                return INFO;
            }

            public void stream(ModelRequest request, Cancellation cancel, Consumer<String> text) {
                throw new AssertionError("Use complete");
            }

            public ModelTurn complete(ModelRequest request, Cancellation cancel, Consumer<String> text) {
                requests.add(request);
                ModelTurn turn = request.finalAnswerOnly()
                        ? answer()
                        : new ModelTurn("", List.of(new ToolCall("obs-" + request.step(), "desktop_observe", "{}")));
                if (!turn.text().isEmpty()) text.accept(turn.text());
                return turn;
            }
        };
        try (var engine = engine(visualModel, frozenObserver, 8, 32000)) {
            Run run = settled(submit(engine, store.createSession("visual-stall").id()));
            assertThat(run.status()).as(run.detail()).isEqualTo(RunStatus.COMPLETED);
            assertThat(run.detail()).contains("重复的工具调用");
            assertThat(requests).hasSize(4);
            assertThat(requests.getLast().finalAnswerOnly()).isTrue();
        }
    }
}
