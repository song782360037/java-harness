package dev.javaharness.adapters.im;

import java.util.List;
import java.util.Locale;

/** 可按渠道独立订阅的主动推送事件类型。 */
public enum ImEventKind {
    BOT_TASK_DONE("Bot 后台任务完成"),
    BOT_TASK_FAILED("Bot 后台任务失败"),
    BOT_ROUTINE("Bot 例行任务汇报"),
    AUTOMATION("定时自动化结果"),
    FLOW_HUMAN("流水线人工把关节点"),
    FLOW_DONE("流水线完成或失败"),
    APPROVAL_PENDING("命令待审批"),
    QUESTION_PENDING("AI 提问等待回复"),
    TOOL_NOTIFY("Bot / AI 主动发通知工具");

    private final String label;

    ImEventKind(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static List<String> defaultSubscribed() {
        return List.of(
                BOT_TASK_DONE.name(),
                BOT_TASK_FAILED.name(),
                BOT_ROUTINE.name(),
                AUTOMATION.name(),
                FLOW_HUMAN.name(),
                FLOW_DONE.name(),
                APPROVAL_PENDING.name(),
                QUESTION_PENDING.name(),
                TOOL_NOTIFY.name());
    }

    public static boolean isValid(String raw) {
        if (raw == null || raw.isBlank()) return false;
        try {
            ImEventKind.valueOf(raw.strip().toUpperCase(Locale.ROOT));
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }
}
