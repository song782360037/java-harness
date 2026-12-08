package dev.javaharness.adapters.desktop;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 线程安全地跟踪当前正在执行本机桌面操控的活动状态，
 * 供 Electron 置顶浮层、Web 状态横幅和急停接口实时读取。
 */
public final class ActiveControlTracker {
    public record ActiveControlState(
            boolean active,
            String runId,
            String sessionId,
            String targetApp,
            String targetWindowTitle,
            String action,
            Instant startedAt) {
        public static final ActiveControlState IDLE = new ActiveControlState(false, "", "", "", "", "", null);
    }

    private final ConcurrentHashMap<String, ActiveControlState> active = new ConcurrentHashMap<>();

    public AutoCloseable begin(
            String runId, String sessionId, String targetApp, String targetWindowTitle, String action) {
        String token = UUID.randomUUID().toString();
        var state = new ActiveControlState(
                true,
                safe(runId),
                safe(sessionId),
                safe(targetApp),
                safe(targetWindowTitle),
                safe(action),
                Instant.now());
        active.put(token, state);
        return () -> active.remove(token);
    }

    public ActiveControlState current() {
        return active.values().stream()
                .max(Comparator.comparing(ActiveControlState::startedAt))
                .orElse(ActiveControlState.IDLE);
    }

    public List<String> activeRunIds() {
        var ids = new LinkedHashSet<String>();
        for (ActiveControlState state : active.values()) {
            if (!state.runId().isEmpty()) ids.add(state.runId());
        }
        return new ArrayList<>(ids);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
