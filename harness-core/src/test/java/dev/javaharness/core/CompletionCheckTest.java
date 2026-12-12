package dev.javaharness.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.spi.workspace.WorkspaceTools.Evidence;
import org.junit.jupiter.api.Test;

class CompletionCheckTest {
    @Test
    void unrelatedCommandsAndSelfReportedPlansDoNotSubstituteForTests() {
        var check = new CompletionCheck();
        check.observe(Evidence.PLAN_NEEDS_TEST);
        assertTrue(check.contradicts("全部完成"));
        check.observe(Evidence.TEST_FAILED);
        check.observe(Evidence.COMMAND_OK);
        check.observe(Evidence.PLAN_DONE);
        assertTrue(check.contradicts("所有测试均已通过"));
        assertTrue(check.contradicts("复测通过"));
        assertFalse(check.contradicts("测试通过率为 0%"));
        check.observe(Evidence.TEST_OK);
        assertFalse(check.active());
        check.observe(Evidence.APPLIED);
        assertTrue(check.contradicts("测试通过"));
    }

    @Test
    void partialSuccessCanBeReportedWithoutMisrepresentingPendingChanges() {
        var check = new CompletionCheck();
        check.observe(Evidence.MIXED);
        assertFalse(check.contradicts("已修改 A.java，B.java 待审核"));
        assertTrue(check.contradicts("已全部完成"));
        assertTrue(check.contradicts("已修改全部文件"));
    }
}
