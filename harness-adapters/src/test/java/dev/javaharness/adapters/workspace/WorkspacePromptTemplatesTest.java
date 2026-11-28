package dev.javaharness.adapters.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspacePromptTemplatesTest {
    @Test
    void loadsHarnessAndClaudeTemplatesWithPrecedenceAndFrontmatter(@TempDir Path root) throws Exception {
        Path harnessDir = Files.createDirectories(root.resolve(".harness/prompts"));
        Files.writeString(
                harnessDir.resolve("review.md"),
                """
                ---
                title: 代码审阅
                description: 检查当前变更的边界条件与测试覆盖
                ---
                请审阅 git diff 中的全部改动，重点关注并发安全与测试覆盖。
                """,
                StandardCharsets.UTF_8);
        Files.writeString(
                harnessDir.resolve("test-fix.md"),
                "# 修复失败测试\n请运行测试并定位失败原因。\n",
                StandardCharsets.UTF_8);

        Path claudeDir = Files.createDirectories(root.resolve(".claude/commands"));
        // 同名模板优先保留 .harness/prompts
        Files.writeString(claudeDir.resolve("review.md"), "should be shadowed", StandardCharsets.UTF_8);
        Files.writeString(claudeDir.resolve("release.md"), "生成发布说明并检查版本号。", StandardCharsets.UTF_8);

        var templates = WorkspacePromptTemplates.load(List.of(root.toString()));
        assertEquals(3, templates.size());

        var review = templates.stream().filter(t -> t.id().equals("review")).findFirst().orElseThrow();
        assertEquals("代码审阅", review.title());
        assertEquals("检查当前变更的边界条件与测试覆盖", review.description());
        assertTrue(review.content().contains("请审阅 git diff"));
        assertEquals(".harness/prompts/review.md", review.sourcePath());

        var testFix = templates.stream().filter(t -> t.id().equals("test-fix")).findFirst().orElseThrow();
        assertEquals("修复失败测试", testFix.title());
        assertEquals("请运行测试并定位失败原因。", testFix.description());

        var release = templates.stream().filter(t -> t.id().equals("release")).findFirst().orElseThrow();
        assertEquals(".claude/commands/release.md", release.sourcePath());
    }

    @Test
    void skipsOversizedFiles(@TempDir Path root) throws Exception {
        Path harnessDir = Files.createDirectories(root.resolve(".harness/prompts"));
        Files.writeString(harnessDir.resolve("huge.md"), "x".repeat(20_000), StandardCharsets.UTF_8);
        Files.writeString(harnessDir.resolve("ok.md"), "简短模板", StandardCharsets.UTF_8);

        var templates = WorkspacePromptTemplates.load(List.of(root.toString()));
        assertEquals(1, templates.size());
        assertEquals("ok", templates.getFirst().id());
    }
}
