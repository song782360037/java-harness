package dev.javaharness.spi.run;

import dev.javaharness.spi.model.ModelSelection;
import dev.javaharness.spi.session.SessionStore;

/**
 * 把提示词作为会话中的一次运行接收并异步执行。
 * 以相同输入重复提交同一 request id 会返回已有运行；同一 request id 搭配不同的提示词、场景或模型选择会返回 {@code CONFLICT}。
 */
public interface AgentEngine extends AutoCloseable {
    SessionStore.Submission submit(String sessionId, String requestId, String prompt, String scenario);

    SessionStore.Submission submit(
            String sessionId, String requestId, String prompt, String scenario, ModelSelection selection);
    /** Null approval mode keeps the session's last choice; a retried request id keeps the original run's mode. */
    default SessionStore.Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelSelection selection,
            ApprovalMode approvalMode) {
        return submit(sessionId, requestId, prompt, scenario, selection);
    }

    /** 携带引用文件、附件或图片提交；不支持附带输入的实现只接受空输入。 */
    default SessionStore.Submission submit(
            String sessionId,
            String requestId,
            String prompt,
            String scenario,
            ModelSelection selection,
            ApprovalMode approvalMode,
            RunInput input) {
        if (!input.empty()) throw new UnsupportedOperationException("Attached input not supported");
        return submit(sessionId, requestId, prompt, scenario, selection, approvalMode);
    }

    /** Explicitly reconcile a stopped task in a fresh read-only run. */
    default SessionStore.Submission resume(String sessionId, String runId, String requestId) {
        throw new UnsupportedOperationException("Run recovery not supported");
    }

    Run cancel(String runId);

    @Override
    void close();
}
