package dev.javaharness.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.spi.workspace.WorkspaceTools.Evidence;
import dev.javaharness.spi.workspace.WorkspaceTools.TestTarget;
import org.junit.jupiter.api.Test;

class CompletionCheckTest {
    @Test
    void onlyTheOriginalTargetInTheOriginalDirectoryClearsAFailure() {
        var check = new CompletionCheck();
        var first = new TestTarget("/api", "mvn test -Dtest=A");
        check.observe(Evidence.TEST_FAILED, first);
        check.observe(Evidence.TEST_OK, new TestTarget("/api", "mvn test -Dtest=B"));
        check.observe(Evidence.TEST_OK, new TestTarget("/impl", "mvn test -Dtest=A"));
        check.observe(Evidence.TEST_OK);
        assertTrue(check.needsFollowUp());
        assertTrue(check.contradicts("测试全部通过"));
        assertFalse(check.guidance().contains("mvn"));
        assertTrue(check.notice().contains("1 项"));
        check.observe(Evidence.TEST_OK, first);
        assertFalse(check.active());
    }

    @Test
    void editingInvalidatesEarlierTestsAndARejectedCommandNeverPromptsForRetry() {
        var check = new CompletionCheck();
        var first = new TestTarget("/api", "mvn test");
        var second = new TestTarget("/web", "npm test");
        check.observe(Evidence.TEST_OK, first);
        check.observe(Evidence.TEST_OK, second);
        check.observe(Evidence.APPLIED);
        assertTrue(check.contradicts("全部完成"));
        check.observe(Evidence.TEST_OK, second);
        assertTrue(check.contradicts("all tests passed"));
        assertTrue(check.needsFollowUp());
        check.observe(Evidence.COMMAND_BLOCKED, first);
        check.observe(Evidence.COMMAND_OK);
        assertTrue(check.contradicts("复测通过"));
        assertFalse(check.needsFollowUp());
        assertFalse(check.contradicts("后端命令被拒绝，前端已通过"));
    }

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
