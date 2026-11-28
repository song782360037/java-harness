package dev.javaharness.server.service;

import dev.javaharness.adapters.bot.BotStore;
import dev.javaharness.spi.run.AgentEngine;
import dev.javaharness.spi.run.Run;
import dev.javaharness.spi.session.SessionStore;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 监测 Bot 聊天与后台任务是否长时间无模型/工具进展，超时后主动取消运行并记录标记。 */
final class BotSilenceMonitor {
    private static final Logger log = LoggerFactory.getLogger(BotSilenceMonitor.class);

    private record ProgressStamp(String signature, long lastChangeNanos) {}

    private final BotStore store;
    private final SessionStore sessions;
    private final AgentEngine engine;
    private final Map<String, ProgressStamp> runProgress = new ConcurrentHashMap<>();
    private final Set<String> silenceTimedOutRuns = ConcurrentHashMap.newKeySet();

    BotSilenceMonitor(BotStore store, SessionStore sessions, AgentEngine engine) {
        this.store = store;
        this.sessions = sessions;
        this.engine = engine;
    }

    void checkRuns(List<String> activeChatRunIds, List<String> activeTaskRunIds, ExternalAgentRuns externalAgents) {
        int silenceSec;
        try {
            silenceSec = Math.max(10, store.ensureLimits().modelSilenceSeconds());
        } catch (RuntimeException error) {
            return;
        }
        long silenceLimitNanos = TimeUnit.SECONDS.toNanos(silenceSec);
        long now = System.nanoTime();
        Set<String> waitingApprovalRunIds = new HashSet<>();
        try {
            for (var pending : store.allPendingBotApprovals()) {
                if (pending.runId() != null) waitingApprovalRunIds.add(pending.runId());
            }
        } catch (RuntimeException ignored) {
            // Best effort.
        }
        for (String runId : activeChatRunIds) {
            checkSingleRun(runId, now, silenceLimitNanos, waitingApprovalRunIds, externalAgents);
        }
        for (String runId : activeTaskRunIds) {
            checkSingleRun(runId, now, silenceLimitNanos, waitingApprovalRunIds, externalAgents);
        }
    }

    boolean consumeTimedOut(String runId) {
        runProgress.remove(runId);
        return silenceTimedOutRuns.remove(runId);
    }

    private void checkSingleRun(
            String runId,
            long now,
            long silenceLimitNanos,
            Set<String> waitingApprovalRunIds,
            ExternalAgentRuns externalAgents) {
        if (waitingApprovalRunIds.contains(runId)) {
            runProgress.put(runId, new ProgressStamp("APPROVAL_WAIT", now));
            return;
        }
        try {
            Run run = sessions.run(runId);
            if (!run.status().active()) {
                runProgress.remove(runId);
                return;
            }
            var steps = sessions.steps(runId);
            var tools = sessions.tools(runId);
            long progressChars = run.output() == null ? 0 : run.output().length();
            for (var step : steps) {
                progressChars += step.reasoning() == null ? 0 : step.reasoning().length();
                if (step.finishedAt() != null) progressChars += 1;
            }
            int completedTools = 0;
            for (var tool : tools) {
                if (tool.output() != null) progressChars += tool.output().length();
                if (!"RUNNING".equalsIgnoreCase(tool.status()) && !"PENDING".equalsIgnoreCase(tool.status())) {
                    completedTools++;
                }
            }
            String sig =
                    run.status() + ":" + steps.size() + ":" + tools.size() + ":" + completedTools + ":" + progressChars;
            ProgressStamp prev = runProgress.get(runId);
            if (prev == null || !prev.signature().equals(sig)) {
                runProgress.put(runId, new ProgressStamp(sig, now));
                return;
            }
            if (now - prev.lastChangeNanos() >= silenceLimitNanos) {
                silenceTimedOutRuns.add(runId);
                runProgress.remove(runId);
                log.warn("Bot run {} silent beyond threshold, cancelling", runId);
                if (externalAgents != null && externalAgents.owns(runId)) {
                    externalAgents.cancel(runId);
                } else {
                    engine.cancel(runId);
                }
            }
        } catch (RuntimeException ignored) {
            // Run may have settled concurrently.
        }
    }
}
