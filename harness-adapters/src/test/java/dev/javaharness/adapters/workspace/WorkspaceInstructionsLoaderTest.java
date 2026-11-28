package dev.javaharness.adapters.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceInstructionsLoaderTest {
    @Test
    void loadsInstructionFilesInPriorityOrderAndWrapsPromptBlock(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve(".harness"));
        Files.writeString(
                root.resolve(".harness/instructions.md"), "构建命令：./mvnw test\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("AGENTS.md"), "请使用 Java 21 特性。\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("CLAUDE.md"), "提交前运行 Spotless。\n", StandardCharsets.UTF_8);

        var loaded = WorkspaceInstructionsLoader.load(List.of(root.toString()));
        assertEquals(3, loaded.files().size());
        assertEquals(".harness/instructions.md", loaded.files().get(0).path());
        assertEquals("AGENTS.md", loaded.files().get(1).path());
        assertEquals("CLAUDE.md", loaded.files().get(2).path());
        assertTrue(loaded.promptBlock().contains("<project_instructions path=\"AGENTS.md\">"));
        assertTrue(loaded.promptBlock().contains("请使用 Java 21 特性。"));
        assertFalse(loaded.files().get(0).truncated());
    }

    @Test
    void truncatesLargeInstructionFilesWithinBudgetAndReturnsEmptyForPlainDir(@TempDir Path root) throws Exception {
        Path empty = Files.createDirectory(root.resolve("empty"));
        assertTrue(WorkspaceInstructionsLoader.load(List.of(empty.toString())).files().isEmpty());
        assertEquals("", WorkspaceInstructionsLoader.load(List.of(empty.toString())).promptBlock());

        Path large = Files.createDirectory(root.resolve("large"));
        Files.writeString(large.resolve("AGENTS.md"), "R".repeat(20_000), StandardCharsets.UTF_8);
        var loaded = WorkspaceInstructionsLoader.load(List.of(large.toString()));
        assertEquals(1, loaded.files().size());
        assertTrue(loaded.files().getFirst().truncated());
        assertEquals(12_000, loaded.files().getFirst().characters());
        assertTrue(loaded.promptBlock().contains("已截断"));
    }
}
