package dev.javaharness.server.service;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 标记当前线程正在由自动化无人值守或局域网手机伴侣提交的会话，以及这次提交是否允许执行命令。
 * 引擎在提交线程内同步捕获扩展，线程标记只在提交调用期间有效；同时支持为异步任务/流水线会话
 * 绑定轻量来源标记，避免无人值守与局域网来源绕过本机桌面写保护。
 */
public final class UnattendedSubmissions {
    private record Marker(String sessionId, boolean commands, boolean unattended, boolean lanCompanion) {}

    private static final int MAX_TRACKED_SESSIONS = 512;

    private final ThreadLocal<Marker> marker = new ThreadLocal<>();
    private final ThreadLocal<Boolean> lanContext = new ThreadLocal<>();
    private final ThreadLocal<Boolean> unattendedContext = new ThreadLocal<>();
    private final Set<String> unattendedSessions = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<String> lanSessions = Collections.synchronizedSet(new LinkedHashSet<>());

    /** Run the submission while extension capture on this thread sees the session as unattended. */
    public <T> T submit(String sessionId, boolean allowCommands, Supplier<T> submit) {
        return submitWithOrigin(sessionId, allowCommands, true, isLanCompanionContext(), submit);
    }

    /** Run a submission with explicit unattended and LAN-companion origin flags. */
    public <T> T submitWithOrigin(
            String sessionId, boolean allowCommands, boolean unattended, boolean lanCompanion, Supplier<T> submit) {
        Marker previous = marker.get();
        marker.set(new Marker(sessionId, allowCommands, unattended, lanCompanion));
        try {
            return submit.get();
        } finally {
            if (previous == null) marker.remove();
            else marker.set(previous);
        }
    }

    /** Run an action inside a LAN phone companion request context. */
    public <T> T runAsLanCompanion(Supplier<T> action) {
        Boolean previous = lanContext.get();
        lanContext.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            if (previous == null) lanContext.remove();
            else lanContext.set(previous);
        }
    }

    /** Run an action inside an unattended scheduler context (e.g., scheduled Bot routine). */
    public <T> T runAsUnattended(Supplier<T> action) {
        Boolean previous = unattendedContext.get();
        unattendedContext.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            if (previous == null) unattendedContext.remove();
            else unattendedContext.set(previous);
        }
    }

    public boolean isLanCompanionContext() {
        return Boolean.TRUE.equals(lanContext.get());
    }

    public boolean isUnattendedContext() {
        return Boolean.TRUE.equals(unattendedContext.get());
    }

    public void markSessionUnattended(String sessionId) {
        addBounded(unattendedSessions, sessionId);
    }

    public void markSessionLanCompanion(String sessionId) {
        addBounded(lanSessions, sessionId);
    }

    public boolean commandsBlocked(String sessionId) {
        var value = marker.get();
        return value != null && value.sessionId().equals(sessionId) && !value.commands();
    }

    /** True while an automation or scheduled routine submits this session, so nobody is there to answer questions. */
    public boolean unattended(String sessionId) {
        var value = marker.get();
        if (value != null && value.sessionId().equals(sessionId) && value.unattended()) return true;
        return Boolean.TRUE.equals(unattendedContext.get())
                || (sessionId != null && unattendedSessions.contains(sessionId));
    }

    /** True when the run originated from the LAN phone companion (:4317). */
    public boolean lanCompanion(String sessionId) {
        var value = marker.get();
        if (value != null && value.sessionId().equals(sessionId) && value.lanCompanion()) return true;
        return Boolean.TRUE.equals(lanContext.get()) || (sessionId != null && lanSessions.contains(sessionId));
    }

    private static void addBounded(Set<String> set, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (set) {
            if (set.size() >= MAX_TRACKED_SESSIONS) {
                var it = set.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            set.add(sessionId);
        }
    }
}
