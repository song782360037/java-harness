package dev.javaharness.core;

import dev.javaharness.spi.workspace.WorkspaceTools.Evidence;
import java.util.regex.Pattern;

/** Run-local facts come from host adapters, not model text or untrusted tool payloads. */
final class CompletionCheck {
    private static final Pattern DONE = Pattern.compile(
            "^(?:已全部完成|全部完成|所有(?:任务|步骤|待办)均?已完成|all (?:tasks |steps )?(?:done|completed))", Pattern.CASE_INSENSITIVE);
    private static final Pattern WRITTEN = Pattern.compile(
            "^(?:已(?:经)?(?:写入|修改|应用|落盘|删除文件)|(?:修改|文件|代码)已(?:经)?(?:写入|落盘|应用|修改)|changes (?:were |have been )?applied)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PASSED = Pattern.compile(
            "^(?:(?:所有|全部)?(?:构建|测试|编译|验证|单测|复测)(?:全部|均|已经|已|都|成功){0,4}通过(?!率|时|后|才|则|的条件)|(?:all )?(?:tests?|build) (?:have )?passed\\b)",
            Pattern.CASE_INSENSITIVE);
    private boolean open;
    private boolean pending;
    private boolean unverified;
    private boolean failed;
    private boolean applied;
    private boolean tested;
    private boolean testRequired;

    /** A later edit invalidates an earlier command result. */
    void observe(Evidence evidence) {
        switch (evidence) {
            case PLAN_OPEN -> open = true;
            case PLAN_DONE -> open = false;
            case PLAN_NEEDS_TEST -> {
                open = false;
                testRequired = true;
            }
            case PENDING -> pending = true;
            case APPLIED, MIXED -> {
                pending |= evidence == Evidence.MIXED;
                applied = unverified = true;
                tested = false;
            }
            case TEST_OK -> {
                failed = unverified = false;
                tested = true;
            }
            case TEST_FAILED -> {
                tested = false;
                testRequired = true;
                failed = true;
            }
            case COMMAND_OK -> failed = false;
            case COMMAND_FAILED -> failed = true;
            case NONE -> {}
        }
    }

    /** Only hold a candidate response while concrete contradictory facts exist. */
    boolean active() {
        return open || pending || failed || unverified || testRequired && !tested;
    }

    /** State the missing evidence without promoting any tool output to system instructions. */
    String guidance() {
        return (open ? "\n计划仍有未完成项，按验收结果更新或说明阻塞。" : "")
                + (pending ? "\n仍有待审核提案，不能声称已应用或通过验证。" : "")
                + (failed
                        ? "\n最近命令未成功，请核对原因；不得重试被拒操作。"
                        : unverified || testRequired && !tested ? "\n尚无有效的测试通过记录，请如实说明验证范围。" : "");
    }

    /** Reject direct unsupported status declarations, not explanations of unfinished work. */
    boolean contradicts(String text) {
        for (String part : text.split("[。！？；，：,;:!\\n]")) {
            String claim = part.replaceFirst("^[\\s*#>\\-`]+", "");
            if ((open || pending || failed || testRequired && !tested)
                            && DONE.matcher(claim).find()
                    || pending
                            && (!applied || !text.matches("(?s).*(待审核|尚未|未应用|pending).*"))
                            && WRITTEN.matcher(claim).find()
                    || (failed || unverified || pending || testRequired && !tested)
                            && PASSED.matcher(claim).find()) return true;
        }
        return false;
    }

    /** Don't publish a success announcement in advance of the tools on the same turn. */
    static boolean announcesSuccess(String text) {
        var guard = new CompletionCheck();
        guard.observe(Evidence.PENDING);
        return guard.contradicts(text);
    }
}
