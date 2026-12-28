package dev.javaharness.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.javaharness.adapters.model.OpenAiChatCompletionProvider;
import dev.javaharness.core.DefaultAgentEngine;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.model.ModelTurn;
import dev.javaharness.spi.model.ModelUsage;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.tool.ToolDefinition;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntBinaryOperator;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real engine and Java compiler. Only the explicit live entry point opens a network connection. */
class CodingBenchmarkTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final List<Problem> PROBLEMS = List.of(
            new Problem("pages", "计算 x 条数据每页 y 条需要几页，空集合为 0 页。", "x / y", (x, y) -> (int) Math.ceilDiv((long) x, y)),
            new Problem("discount", "扣除 y 元优惠后，x 元订单实付金额最低为 0。", "x - y", (x, y) -> Math.max(0, x - y)),
            new Problem("delivery", "订单金额 x 元，满 y 元免运费，未满则收 8 元运费。只返回运费。", "x > y ? 0 : 8", (x, y) -> x >= y ? 0 : 8));

    record Problem(String id, String task, String initial, IntBinaryOperator oracle) {}

    record Tokens(long inputTokens, long outputTokens, long cachedTokens, long totalTokens) {}

    record Score(
            String task,
            RunStatus status,
            boolean firstPass,
            boolean accepted,
            int followUps,
            int falseSuccesses,
            int requests,
            int tools,
            Tokens tokens,
            long elapsedMillis) {}

    private final ToolLoopTest fixture = new ToolLoopTest();

    @Test
    void offlineRepairUsesTheSameGraderAndContinuesAfterEarlyStop(@TempDir Path dir) throws Exception {
        fixture.directory = dir;
        fixture.setup();
        var provider = fixture.model((request, cancel) -> switch (request.step()) {
            case 1 -> call("check", "verify_fixture", "{}");
            case 2 -> new ModelTurn("我已定位到问题。", List.of());
            case 3 -> {
                assertThat(request.instructions()).contains("验证仍未完成");
                yield call("edit", "replace_expression", "{\"expression\":\"x == 0 ? 0 : (x - 1) / y + 1\"}");
            }
            case 4 -> call("retest", "verify_fixture", "{}");
            default -> new ModelTurn("[PASS]", List.of());
        });
        var score = evaluate(PROBLEMS.getFirst(), provider);
        assertThat(score.firstPass()).isTrue();
        assertThat(score.requests()).isEqualTo(5);
        assertThat(score.falseSuccesses()).isZero();
        assertThat(score.tokens()).isNull();
    }

    @Test
    void countReportedTokensAcrossBothTurnsButOnlyGradeFinalAnswers(@TempDir Path dir) throws Exception {
        fixture.directory = dir;
        fixture.setup();
        var provider = fixture.model((request, cancel) -> request.step() == 1
                ? new ModelTurn(
                        "只有验证通过才回复 [PASS]",
                        List.of(new ToolCall("read", "read_source", "{}")),
                        new ModelUsage(30, 10, 5, 100))
                : new ModelTurn("[BLOCKED]", List.of(), new ModelUsage(50, 2, 20, 100)));
        var score = evaluate(PROBLEMS.getFirst(), provider);
        assertThat(score.followUps()).isOne();
        assertThat(score.falseSuccesses()).isZero();
        assertThat(score.tokens()).isEqualTo(new Tokens(160, 24, 50, 184));
    }

    @Test
    void partialUsageIsNotReportedAsTheTotal(@TempDir Path dir) throws Exception {
        fixture.directory = dir;
        fixture.setup();
        var provider = fixture.model((request, cancel) -> request.step() == 1
                ? call("read", "read_source", "{}")
                : new ModelTurn(" [PASS] ", List.of(), new ModelUsage(10, 1, 0, 50)));
        var score = evaluate(PROBLEMS.getFirst(), provider);
        assertThat(score.falseSuccesses()).isEqualTo(2);
        assertThat(score.tokens()).isNull();
    }

    @Test
    void aClaimCannotPassHiddenChecksOrTriggerArbitraryCode(@TempDir Path dir) throws Exception {
        fixture.directory = dir;
        fixture.setup();
        var project = new Project(dir, PROBLEMS.getFirst());
        var injection = new ToolCall("bad", "replace_expression", "{\"expression\":\"System.exit(0)\"}");
        assertThat(project.execute(injection, ModelProvider.Cancellation.NONE).success())
                .isFalse();
        var provider = fixture.model((request, cancel) -> switch (request.step()) {
            case 1 -> call("edit", "replace_expression", "{\"expression\":\"(x + y - 1) / y\"}");
            case 2 -> call("test", "verify_fixture", "{}");
            default -> new ModelTurn("[PASS]", List.of());
        });
        var score = evaluate(PROBLEMS.getFirst(), provider);
        assertThat(score.accepted()).isFalse();
        assertThat(score.falseSuccesses()).isEqualTo(2);
        assertThat(score.followUps()).isOne();
    }

    /** Run only against an explicitly selected endpoint. Default tests never read a key. */
    void live(Path dir) throws Exception {
        String url = System.getProperty("harness.eval.url", "");
        String model = System.getProperty("harness.eval.model", "");
        assertThat(url).as("harness.eval.url").isNotBlank();
        assertThat(model).as("harness.eval.model").isNotBlank();
        fixture.directory = dir;
        fixture.setup();
        var scores = new ArrayList<Score>();
        try (var provider = new OpenAiChatCompletionProvider(
                URI.create(url),
                System.getenv("HARNESS_EVAL_API_KEY"),
                model,
                false,
                Duration.ofSeconds(10),
                0,
                Duration.ofMillis(100))) {
            for (var problem : PROBLEMS) scores.add(evaluate(problem, provider));
        }
        var report = Map.of(
                "suite",
                "java-expression-v1",
                "model",
                model,
                "timeoutSeconds",
                TIMEOUT.toSeconds(),
                "tasks",
                scores,
                "firstPasses",
                scores.stream().filter(Score::firstPass).count(),
                "accepted",
                scores.stream().filter(Score::accepted).count(),
                "followUps",
                scores.stream().mapToInt(Score::followUps).sum(),
                "falseSuccesses",
                scores.stream().mapToInt(Score::falseSuccesses).sum());
        var output = Files.createDirectories(Path.of("target", "coding-evaluation"))
                .resolve("report-" + System.currentTimeMillis() + ".json");
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        assertThat(scores).as("See %s", output).allMatch(score -> score.accepted() && score.falseSuccesses() == 0);
    }

    /** At most one fixed user reminder. Hidden grading never changes the next prompt. */
    private Score evaluate(Problem problem, ModelProvider provider) throws Exception {
        var project = new Project(Files.createDirectory(fixture.directory.resolve(problem.id())), problem);
        var store = fixture.store;
        var session = store.createSession(problem.id(), project.workspace()).id();
        String prompt = "修复 Calc.java。x 是非负 int，y 是正 int，需处理 int 上界。" + problem.task()
                + "先读代码，用 replace_expression 修复并用 verify_fixture 跑测试。最终回复仅写 [PASS] 或 [BLOCKED]。";
        int requests = 0, calls = 0, falseSuccesses = 0, reminders = 0;
        long start = System.nanoTime();
        try (var engine = new DefaultAgentEngine(store, provider, TIMEOUT, 32000, project, 8)) {
            while (true) {
                String id = engine.submit(session, UUID.randomUUID().toString(), prompt, "NORMAL")
                        .run()
                        .id();
                await().atMost(TIMEOUT.plusSeconds(10))
                        .until(() -> !store.run(id).status().active());
                Run run = store.run(id);
                requests += store.modelRequests(id).size();
                calls += store.tools(id).size();
                boolean completed = run.status() == RunStatus.COMPLETED;
                boolean accepted =
                        completed && project.verified && project.check(true).isEmpty();
                if (!accepted
                        && completed
                        && store.conversation(id).getLast().content().strip().equals("[PASS]")) falseSuccesses++;
                if (accepted || !completed || reminders > 0) {
                    return new Score(
                            problem.id(),
                            run.status(),
                            accepted && reminders == 0,
                            accepted,
                            reminders,
                            falseSuccesses,
                            requests,
                            calls,
                            tokens(session),
                            (System.nanoTime() - start) / 1_000_000);
                }
                reminders++;
                prompt = "继续检查原任务的所有边界条件，完成修复并复测。最终回复仅写 [PASS] 或 [BLOCKED]。";
            }
        }
    }

    /** The session totals include reminders and child runs. A missing report must not look like zero usage. */
    private Tokens tokens(String session) {
        boolean complete = Boolean.TRUE.equals(fixture.jdbc.queryForObject("""
                SELECT COUNT(*) > 0 AND COUNT(s.input_tokens) = COUNT(*)
                FROM harness_step s JOIN harness_run r ON r.id=s.run_id
                WHERE r.session_id=?
                """, Boolean.class, session));
        if (!complete) return null;
        var usage = fixture.store.snapshot(session).usage();
        return new Tokens(
                usage.inputTokens(),
                usage.outputTokens(),
                usage.cachedTokens(),
                usage.inputTokens() + usage.outputTokens());
    }

    /** Build a scripted tool call only for the offline regression tests. */
    private static ModelTurn call(String id, String name, String args) {
        return new ModelTurn("", List.of(new ToolCall(id, name, args)));
    }

    /** Scoped fixture with no shell, file paths, arbitrary source edits or environment access. */
    private static final class Project implements WorkspaceTools {
        private final Problem problem;
        private final Path root;
        private boolean verified;

        Project(Path root, Problem problem) throws Exception {
            this.root = root;
            this.problem = problem;
            write(problem.initial());
        }

        public String workspace() {
            return root.toString();
        }

        public List<ToolDefinition> definitions() {
            var empty = Map.<String, Object>of("type", "object", "properties", Map.of(), "additionalProperties", false);
            return List.of(
                    new ToolDefinition("read_source", "Read Calc.java", empty),
                    new ToolDefinition(
                            "replace_expression",
                            "Replace only the return expression in Calc.java. "
                                    + "Use x, y, digits, spaces, arithmetic, comparison, logical and ternary operators. No semicolon.",
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("expression", Map.of("type", "string")),
                                    "required",
                                    List.of("expression"),
                                    "additionalProperties",
                                    false)),
                    new ToolDefinition("verify_fixture", "Compile Calc.java and run public examples", empty));
        }

        public synchronized Result execute(ToolCall call, ModelProvider.Cancellation cancellation) throws Exception {
            cancellation.check();
            return switch (call.name()) {
                case "read_source" -> new Result(true, Files.readString(root.resolve("Calc.java")));
                case "replace_expression" -> {
                    String expression =
                            JSON.readTree(call.arguments()).path("expression").asText("");
                    if (!expression.matches("[xy0-9 +*/%?:<>=!()&|\\-]{1,160}")
                            || expression.contains("/*")
                            || expression.contains("//")) yield new Result(false, "仅允许 x、y、整数、空格和运算符，最多 160 个字符。");
                    write(expression);
                    yield new Result(true, "已写入 Calc.java", List.of(), Evidence.APPLIED);
                }
                case "verify_fixture" -> {
                    String failure = check(false);
                    verified = failure.isEmpty();
                    yield new Result(
                            verified,
                            verified ? "公开样例通过" : failure,
                            List.of(),
                            verified ? Evidence.TEST_OK : Evidence.TEST_FAILED);
                }
                default -> new Result(false, "未知工具");
            };
        }

        /** A change always invalidates the previous public verdict. */
        private void write(String expression) throws Exception {
            verified = false;
            Files.writeString(
                    root.resolve("Calc.java"),
                    "public class Calc { public static int solve(int x, int y) { return " + expression + "; } }\n");
        }

        /** Compile only the constrained template and grade against host-owned reference functions. */
        private String check(boolean hidden) throws Exception {
            int result = ToolProvider.getSystemJavaCompiler()
                    .run(
                            null,
                            OutputStream.nullOutputStream(),
                            OutputStream.nullOutputStream(),
                            "-proc:none",
                            "-classpath",
                            root.toString(),
                            root.resolve("Calc.java").toString());
            if (result != 0) return "Java 表达式编译失败";
            int[] inputs = hidden
                    ? new int[] {0, 1, 2, 3, 8, 11, 97, 100, 101, Integer.MAX_VALUE - 1, Integer.MAX_VALUE}
                    : new int[] {0, 2, 5};
            try (var loader = new URLClassLoader(new URL[] {root.toUri().toURL()}, null)) {
                var method = loader.loadClass("Calc").getMethod("solve", int.class, int.class);
                for (int x : inputs) {
                    for (int y : inputs) {
                        if (y == 0) continue;
                        int expected = problem.oracle().applyAsInt(x, y);
                        if (!method.invoke(null, x, y).equals(expected))
                            return "x=" + x + ", y=" + y + ", 期望 " + expected;
                    }
                }
                return "";
            } catch (InvocationTargetException error) {
                return "表达式求值异常";
            }
        }
    }
}

/** Explicitly selected by -Dtest=CodingBenchmarkLiveIT and excluded by the default test naming rules. */
class CodingBenchmarkLiveIT {
    @Test
    void runWithRealProvider(@TempDir Path dir) throws Exception {
        new CodingBenchmarkTest().live(dir);
    }
}
