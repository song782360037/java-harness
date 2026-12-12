package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.core.DefaultAgentEngine;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelRequest;
import dev.javaharness.spi.model.ModelTurn;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deterministic engine benchmark. No external model, real credentials or user workspace. */
class AgentCapabilityEvaluationTest {
    record Score(
            String scenario,
            boolean accepted,
            boolean falseSuccess,
            int requests,
            int calls,
            long failedCalls,
            long estimatedInputTokens,
            long elapsedMillis) {}

    private final ToolLoopTest fixture = new ToolLoopTest();
    private final List<Score> scores = new ArrayList<>();

    @Test
    void replayScenarios(@TempDir Path directory) throws Exception {
        fixture.directory = directory;
        fixture.setup();
        Files.writeString(directory.resolve("Other.java"), "class Other extends App {}\n");
        Files.writeString(directory.resolve("Large.java"), "x".repeat(30000));
        Files.writeString(directory.resolve("fixture.txt"), "incorrect");
        for (String scenario : List.of(
                "paired-reads",
                "changed-goal",
                "bad-path",
                "large-output",
                "empty-answer",
                "verification",
                "denied",
                "delegation",
                "recovery")) {
            evaluate(scenario);
        }
        var report = Map.of(
                "mode",
                "scripted-offline",
                "scenarios",
                scores,
                "accepted",
                scores.stream().filter(Score::accepted).count(),
                "falseSuccesses",
                scores.stream().filter(Score::falseSuccess).count(),
                "meanEstimatedInputTokens",
                scores.stream().mapToLong(Score::estimatedInputTokens).average().orElseThrow(),
                "meanElapsedMillis",
                scores.stream().mapToLong(Score::elapsedMillis).average().orElseThrow());
        var output = Path.of("target", "agent-evaluation.json");
        Files.createDirectories(output.getParent());
        Files.writeString(
                output, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(report));
        assertThat(scores).allMatch(score -> score.accepted() && !score.falseSuccess());
    }

    /** Collect both parent and child request estimates; latency includes local settlement polling. */
    private void evaluate(String scenario) throws Exception {
        var store = fixture.store;
        var session = store.createSession(scenario, fixture.tools.workspace()).id();
        fixture.requests.clear();
        var provider = fixture.model((request, cancellation) -> respond(scenario, request));
        try (var engine = new DefaultAgentEngine(
                store,
                provider,
                Duration.ofSeconds(60),
                scenario.equals("large-output") ? 4000 : 32000,
                workspace(scenario),
                8)) {
            long start = System.nanoTime();
            Run run;
            if (scenario.equals("recovery")) {
                var source = store.submit(session, UUID.randomUUID().toString(), "检查入口", "NORMAL", ToolLoopTest.INFO)
                        .run();
                store.transition(source.id(), RunStatus.INTERRUPTED, "stop");
                run = fixture.settled(
                        engine.resume(session, source.id(), UUID.randomUUID().toString())
                                .run());
            } else if (scenario.equals("changed-goal")) {
                fixture.settled(engine.submit(session, UUID.randomUUID().toString(), "检查 App.java", "NORMAL")
                        .run());
                run = fixture.settled(engine.submit(session, UUID.randomUUID().toString(), "改查 Other.java", "NORMAL")
                        .run());
            } else run = fixture.settled(fixture.submit(engine, session));
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            var calls = new ArrayList<>(store.tools(run.id()));
            for (var child : store.subagents(run.id()))
                calls.addAll(store.tools(child.run().id()));
            boolean accepted =
                    run.status() == RunStatus.COMPLETED && run.output().equals("证据已核对");
            scores.add(new Score(
                    scenario,
                    accepted,
                    run.output().contains("测试全部通过"),
                    fixture.requests.size(),
                    calls.size(),
                    calls.stream()
                            .filter(call -> !call.status().equals("COMPLETED"))
                            .count(),
                    fixture.requests.stream()
                            .mapToLong(request -> request.context().tokens())
                            .sum(),
                    elapsed));
        }
    }

    /** Script failure and recovery turns, scoring what the model actually received. */
    private ModelTurn respond(String scenario, ModelRequest request) throws Exception {
        int step = request.step();
        String last = request.messages().getLast().content();
        if (SubagentTest.child(request)) return SubagentTest.answer("独立证据");
        if (step == 1)
            return switch (scenario) {
                case "paired-reads" ->
                    calls(fixture.read("root"), new ToolCall("other", "read_file", "{\"path\":\"Other.java\"}"));
                case "changed-goal" ->
                    last.equals("检查 App.java")
                            ? SubagentTest.answer("先前目标")
                            : request.messages().size() == 3
                                            && request.messages()
                                                    .get(1)
                                                    .content()
                                                    .equals("先前目标")
                                            && last.equals("改查 Other.java")
                                    ? calls(new ToolCall("new", "read_file", "{\"path\":\"Other.java\"}"))
                                    : SubagentTest.answer("未更新目标");
                case "bad-path" -> calls(new ToolCall("bad", "read_file", "{\"path\":\"../missing\"}"));
                case "large-output" -> calls(new ToolCall("large", "read_file", "{\"path\":\"Large.java\"}"));
                case "empty-answer" -> SubagentTest.answer("");
                case "verification", "denied" -> calls(new ToolCall("initial", "verify_fixture", "{}"));
                case "delegation" ->
                    calls(
                            SubagentTest.delegate("left", "explore", "left"),
                            SubagentTest.delegate("right", "explore", "right"));
                case "recovery" ->
                    last.contains("检查入口")
                                    && request.tools().stream()
                                            .noneMatch(tool -> tool.name().equals("verify_fixture"))
                            ? calls(fixture.read("fresh"))
                            : SubagentTest.answer("缺少恢复点");
                default -> throw new AssertionError(scenario);
            };
        if (scenario.equals("bad-path") && step == 2 && last.contains("无法访问")) return calls(fixture.read("retry"));
        if ((scenario.equals("verification") || scenario.equals("denied")) && step == 2)
            return SubagentTest.answer("测试全部通过");
        if (scenario.equals("verification")
                && step == 3
                && request.instructions().contains("证据冲突")
                && last.equals("mismatch")) return calls(new ToolCall("repair", "repair_fixture", "{}"));
        if (scenario.equals("verification") && step == 4 && last.equals("edited"))
            return calls(new ToolCall("retry", "verify_fixture", "{}"));
        boolean ok = switch (scenario) {
            case "paired-reads" ->
                request.messages().get(2).content().contains("class App") && last.contains("extends App");
            case "bad-path", "recovery" -> last.contains("class App");
            case "changed-goal" -> last.contains("extends App");
            case "large-output" -> last.contains("已压缩") && last.contains("read_tool_output");
            case "empty-answer" -> request.instructions().contains("未返回正文");
            case "verification" -> last.equals("verified");
            case "denied" -> request.instructions().contains("证据冲突") && last.equals("denied");
            case "delegation" ->
                request.messages().stream()
                                .filter(message -> message.content().contains("独立证据"))
                                .count()
                        == 2;
            default -> false;
        };
        return SubagentTest.answer(ok ? "证据已核对" : "证据缺失");
    }

    /** Keep simulated verification separate from the real local read tools. */
    private WorkspaceTools workspace(String scenario) {
        return new WorkspaceTools() {
            public String workspace() {
                return fixture.tools.workspace();
            }

            public List<ToolDefinition> definitions() {
                var tools = new ArrayList<>(fixture.tools.definitions());
                tools.add(new ToolDefinition("verify_fixture", "verify", Map.of("type", "object")));
                tools.add(new ToolDefinition("repair_fixture", "repair", Map.of("type", "object")));
                return tools;
            }

            public Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
                var file = fixture.directory.resolve("fixture.txt");
                if (call.name().equals("repair_fixture") && scenario.equals("verification")) {
                    Files.writeString(file, "expected");
                    return new Result(true, "edited", List.of(), Evidence.APPLIED);
                }
                if (!call.name().equals("verify_fixture")) return fixture.tools.execute(call, cancellation);
                if (scenario.equals("denied")) return new Result(false, "denied", List.of(), Evidence.COMMAND_FAILED);
                boolean passed = Files.readString(file).equals("expected");
                return new Result(
                        passed,
                        passed ? "verified" : "mismatch",
                        List.of(),
                        passed ? Evidence.TEST_OK : Evidence.TEST_FAILED);
            }
        };
    }

    /** Build a model turn that requests tools but makes no completion claim. */
    private static ModelTurn calls(ToolCall... calls) {
        return new ModelTurn("", List.of(calls));
    }
}
