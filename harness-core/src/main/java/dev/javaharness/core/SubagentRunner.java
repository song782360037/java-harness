package dev.javaharness.core;

import dev.javaharness.spi.HarnessException;
import dev.javaharness.spi.ModelException;
import dev.javaharness.spi.memory.LongTermMemory;
import dev.javaharness.spi.model.ContextSummary;
import dev.javaharness.spi.model.ModelMessage;
import dev.javaharness.spi.model.ModelProvider;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.run.RunConfiguration;
import dev.javaharness.spi.run.RunConfigurationSource;
import dev.javaharness.spi.run.RunStatus;
import dev.javaharness.spi.session.SessionStore;
import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Package-private coordinator for delegating, executing, stopping, and reporting subagent runs. */
final class SubagentRunner {
    // A subagent needs room for a few model steps and its own final answer.
    private static final long MIN_SUBAGENT_NANOS = Duration.ofSeconds(15).toNanos();
    private static final int MAX_SUBAGENT_RESULT = 60_000;

    interface Control {
        void requestStop(String runId, DefaultAgentEngine.Task task, RunStatus reason);

        ModelProvider.Cancellation cancellation(DefaultAgentEngine.Task task);

        void settle(String runId, DefaultAgentEngine.Task task, String failure, AgentLoopRunner.Outcome outcome);
    }

    @FunctionalInterface
    interface LoopExecutor {
        AgentLoopRunner.Outcome run(AgentLoopRunner.Loop loop) throws Exception;
    }

    private final Object lock;
    private final SessionStore store;
    private final ExecutorService workers;
    private final ScheduledExecutorService timer;
    private final Map<String, DefaultAgentEngine.Task> tasks;
    private final Control control;
    private final RunConfigurationSource configurations;

    record Handle(String id, Future<WorkspaceTools.Result> result, RunConfiguration configuration) {}

    SubagentRunner(
            Object lock,
            SessionStore store,
            ExecutorService workers,
            ScheduledExecutorService timer,
            Map<String, DefaultAgentEngine.Task> tasks,
            RunConfigurationSource configurations,
            Control control) {
        this.configurations = configurations;
        this.lock = lock;
        this.store = store;
        this.workers = workers;
        this.timer = timer;
        this.tasks = tasks;
        this.control = control;
    }

    /**
     * Start one subagent run for a delegate_task call. Its deadline ends where the parent's final reserve begins;
     * invalid arguments, a short remaining budget or a stopped parent complete at once with a failed result.
     */
    Future<WorkspaceTools.Result> delegate(
            AgentLoopRunner.Loop parent, ToolCall call, long childDeadlineNanos, LoopExecutor executor)
            throws InterruptedException {
        Subagents.Request request;
        try {
            request = Subagents.parse(
                    call.arguments(),
                    Subagents.hasDesktopTools(parent.tools()),
                    Subagents.hasBrowserTools(parent.tools()));
            return start(parent, call, request, null, null, childDeadlineNanos, executor)
                    .result();
        } catch (IllegalArgumentException | HarnessException error) {
            return CompletableFuture.completedFuture(new WorkspaceTools.Result(false, error.getMessage()));
        }
    }

    /** Start one turn, retaining the same authorized configuration for follow-ups. */
    Handle start(
            AgentLoopRunner.Loop parent,
            ToolCall call,
            Subagents.Request request,
            String scope,
            RunConfiguration previous,
            long childDeadlineNanos,
            LoopExecutor executor)
            throws InterruptedException {
        RunConfiguration configuration =
                previous != null ? previous : configurations.forAgent(request.agent(), parent.configuration());
        if (!configuration.modelInfo().configured()) throw new IllegalArgumentException("子智能体模型配置不可用");
        long now = System.nanoTime();
        long remaining =
                Math.min(childDeadlineNanos - now, configuration.timeout().toNanos());
        if (remaining < MIN_SUBAGENT_NANOS)
            throw new IllegalArgumentException("剩余时间不足以启动子智能体，本调用未执行；请直接使用工具或基于已有证据回答。");
        var task = new DefaultAgentEngine.Task();
        String prompt = scope == null || scope.isEmpty()
                ? request.prompt()
                : "只可修改指定文件，省略 replace_all，路径：" + scope + "\n" + request.prompt();
        Run child;
        synchronized (lock) {
            parent.cancellation().check();
            int running = 0;
            for (String id : parent.task().children) if (tasks.containsKey(id)) running++;
            if (running >= Subagents.MAX_PARALLEL) throw new IllegalArgumentException("最多同时运行四个子智能体，请先等待已有任务");
            child = configuration == parent.configuration()
                    ? store.startSubagent(parent.run().id(), call.id(), request.agent(), prompt)
                    : store.startSubagent(
                            parent.run().id(),
                            call.id(),
                            request.agent(),
                            prompt,
                            configuration.modelInfo(),
                            configuration.selection());
            tasks.put(child.id(), task);
            parent.task().children.add(child.id());
        }
        final String childId = child.id();
        ScheduledFuture<?> deadline = null;
        try {
            // Both executors reject once close() has begun; the child then settles here instead of starting.
            deadline = timer.schedule(
                    () -> control.requestStop(childId, task, RunStatus.TIMED_OUT),
                    now + remaining - System.nanoTime(),
                    TimeUnit.NANOSECONDS);
            ScheduledFuture<?> timed = deadline;
            return new Handle(
                    childId,
                    workers.submit(() -> runSubagent(
                            parent,
                            child,
                            task,
                            request.agent(),
                            scope,
                            configuration,
                            remaining,
                            now + remaining,
                            timed,
                            executor)),
                    configuration);
        } catch (RejectedExecutionException error) {
            if (deadline != null) deadline.cancel(false);
            control.settle(childId, task, "执行器不可用", null);
            throw new IllegalArgumentException("执行器不可用，子智能体未启动");
        }
    }

    /** Stop only the child referenced by a run-local handle. */
    void stop(Handle handle) {
        synchronized (lock) {
            var task = tasks.get(handle.id());
            if (task != null) control.requestStop(handle.id(), task, RunStatus.CANCELLED);
        }
        awaitQuietly(handle.result());
    }

    private WorkspaceTools.Result runSubagent(
            AgentLoopRunner.Loop parent,
            Run child,
            DefaultAgentEngine.Task task,
            String agent,
            String scope,
            RunConfiguration configuration,
            long timeoutNanos,
            long deadlineNanos,
            ScheduledFuture<?> deadline,
            LoopExecutor executor) {
        String failure = null;
        AgentLoopRunner.Outcome outcome = null;
        synchronized (lock) {
            task.thread = Thread.currentThread();
        }
        ModelProvider.Cancellation cancellation = control.cancellation(task);
        try (var routed = route(parent, configuration, cancellation)) {
            cancellation.check();
            WorkspaceTools tools = Subagents.tools(parent.tools(), agent, scope);
            String instructions = routed == null && scope == null ? parent.extensionInstructions() : "";
            outcome = executor.run(new AgentLoopRunner.Loop(
                    child,
                    parent.toolRunId(),
                    agent,
                    task,
                    cancellation,
                    routed == null ? parent.model() : routed.model(),
                    tools,
                    configuration,
                    instructions,
                    AgentLoopRunner.toolset(tools, instructions, agent),
                    List.of(new ModelMessage("user", child.prompt())),
                    new ContextSummary(0, 0, 0, 0, 0),
                    LongTermMemory.Context.EMPTY,
                    "",
                    timeoutNanos,
                    deadlineNanos,
                    parent.keepRecentToolImageSteps()));
        } catch (InterruptedException error) {
            failure = "执行被中断";
        } catch (ModelException error) {
            failure = error.getMessage();
        } catch (HarnessException error) {
            failure = error.getMessage();
        } catch (Exception error) {
            failure = "模型执行失败";
            System.getLogger(getClass().getName())
                    .log(System.Logger.Level.WARNING, "Subagent run " + child.id() + " failed", error);
        } finally {
            deadline.cancel(false);
            control.settle(child.id(), task, failure, outcome);
        }
        var result = report(store.run(child.id()), agent, outcome);
        return new WorkspaceTools.Result(result.success(), result.output(), result.images(), task.changes);
    }

    /** Don't allocate an alternate model for a cancelled turn or open its own workspace tools. */
    private static RunConfiguration.Resources route(
            AgentLoopRunner.Loop parent, RunConfiguration configuration, ModelProvider.Cancellation cancellation)
            throws Exception {
        cancellation.check();
        return configuration == parent.configuration()
                ? null
                : configuration.resources().open("");
    }

    /** The parent sees the child's final answer, or its status and partial output, marked as subagent output. */
    private static WorkspaceTools.Result report(Run child, String agent, AgentLoopRunner.Outcome outcome) {
        if (child.status() == RunStatus.COMPLETED) {
            String answer = outcome.completed().getLast().content();
            return new WorkspaceTools.Result(
                    true,
                    "[子智能体 " + agent + " 已完成；以下为其回答，按工具结果对待]\n" + (answer.isBlank() ? "（子智能体没有给出文字回答）" : cap(answer)));
        }
        String state = switch (child.status()) {
            case CANCELLED -> "已停止";
            case TIMED_OUT -> "超时";
            default -> "失败";
        };
        String partial = child.output().isBlank() ? "" : "\n以下为已生成的部分输出，可能不完整：\n" + cap(child.output());
        return new WorkspaceTools.Result(false, "[子智能体 " + agent + " " + state + "：" + child.detail() + "]" + partial);
    }

    private static String cap(String text) {
        if (text.length() <= MAX_SUBAGENT_RESULT) return text;
        int end = MAX_SUBAGENT_RESULT;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "\n[子智能体输出过长，其余部分已省略]";
    }

    int startedChildren(DefaultAgentEngine.Task task) {
        synchronized (lock) {
            return task.children.size();
        }
    }

    void stopChildren(DefaultAgentEngine.Task task) {
        synchronized (lock) {
            for (String child : task.children) {
                DefaultAgentEngine.Task value = tasks.get(child);
                if (value != null) control.requestStop(child, value, RunStatus.CANCELLED);
            }
        }
    }

    /** Wait for a child to settle even while the parent is being interrupted, so children settle before it. */
    static void awaitQuietly(Future<?> future) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    future.get();
                    return;
                } catch (InterruptedException error) {
                    interrupted = true;
                } catch (ExecutionException error) {
                    return;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
