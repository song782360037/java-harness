package dev.javaharness.adapters.browser;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 线程安全地跟踪当前 AI 在内置浏览器中的活动状态，供前端实时状态栏和急停接口读取。
 */
public final class ActiveBrowserTracker {
    public record ActiveBrowserState(
            boolean active,
            String runId,
            String sessionId,
            String tabId,
            String url,
            String action,
            String state,
            Instant startedAt) {
        public static final ActiveBrowserState IDLE = new ActiveBrowserState(false, "", "", "", "", "", "IDLE", null);
    }

    private final ConcurrentHashMap<String, ActiveBrowserState> active = new ConcurrentHashMap<>();

    public AutoCloseable begin(String runId, String sessionId, String tabId, String url, String action, String state) {
        String token = UUID.randomUUID().toString();
        var snapshot = new ActiveBrowserState(
                true,
                safe(runId),
                safe(sessionId),
                safe(tabId),
                safe(url),
                safe(action),
                state == null || state.isBlank() ? "AI_DRIVING" : state,
                Instant.now());
        active.put(token, snapshot);
        return () -> active.remove(token);
    }

    public ActiveBrowserState current() {
        return active.values().stream()
                .max(Comparator.comparing(ActiveBrowserState::startedAt))
                .orElse(ActiveBrowserState.IDLE);
    }

    public List<String> activeRunIds() {
        var ids = new LinkedHashSet<String>();
        for (ActiveBrowserState state : active.values()) {
            if (!state.runId().isEmpty()) ids.add(state.runId());
        }
        return new ArrayList<>(ids);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
