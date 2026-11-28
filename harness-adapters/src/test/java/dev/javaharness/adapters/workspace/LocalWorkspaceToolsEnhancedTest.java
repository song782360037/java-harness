package dev.javaharness.adapters.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.javaharness.spi.tool.ToolCall;
import dev.javaharness.spi.workspace.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalWorkspaceToolsEnhancedTest {
    @TempDir
    Path tempDir;

    @Test
    void findFilesMatchesGlobPatternsAndExcludesSecrets() throws Exception {
        Path root = tempDir.toRealPath();
        Files.createDirectories(root.resolve("src/main"));
        Files.createDirectories(root.resolve("web/src"));
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve("Root.java"), "class Root {}");
        Files.writeString(root.resolve("src/main/AppController.java"), "class AppController {}");
        Files.writeString(root.resolve("web/src/App.vue"), "<template/>");
        Files.writeString(root.resolve(".env.local"), "SECRET=1");
        Files.writeString(root.resolve(".git/HEAD"), "ref: refs/heads/master");

        var tools = new LocalWorkspaceTools(root, Duration.ofSeconds(5));
        WorkspaceTools.Result javaFiles =
                tools.execute(new ToolCall("c1", "find_files", "{\"pattern\":\"**/*.java\"}"), () -> {});
        assertTrue(javaFiles.success());
        assertTrue(javaFiles.output().contains("Root.java"));
        assertTrue(javaFiles.output().contains("src/main/AppController.java"));
        assertFalse(javaFiles.output().contains("App.vue"));
        assertFalse(javaFiles.output().contains(".env"));

        WorkspaceTools.Result braceGlob =
                tools.execute(new ToolCall("c2", "find_files", "{\"pattern\":\"*.{vue,java}\",\"path\":\"web\"}"), () -> {});
        assertTrue(braceGlob.success());
        assertTrue(braceGlob.output().contains("web/src/App.vue"));
        assertFalse(braceGlob.output().contains("Root.java"));

        WorkspaceTools.Result badGlob =
                tools.execute(new ToolCall("c3", "find_files", "{\"pattern\":\"../secret\"}"), () -> {});
        assertFalse(badGlob.success());
    }

    @Test
    void searchFilesSupportsRegexCaseInsensitiveAndFileGlob() throws Exception {
        Path root = tempDir.toRealPath();
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/Alpha.java"), "public class Alpha {\n    int count = 42;\n}\n");
        Files.writeString(root.resolve("src/Notes.md"), "alpha COUNT = 42\n");

        var tools = new LocalWorkspaceTools(root, Duration.ofSeconds(5));
        WorkspaceTools.Result caseInsensitive = tools.execute(
                new ToolCall("s1", "search_files", "{\"query\":\"COUNT\",\"case_sensitive\":false}"), () -> {});
        assertTrue(caseInsensitive.success());
        assertTrue(caseInsensitive.output().contains("src/Alpha.java:2"));
        assertTrue(caseInsensitive.output().contains("src/Notes.md:1"));

        WorkspaceTools.Result regexFiltered = tools.execute(
                new ToolCall(
                        "s2",
                        "search_files",
                        "{\"query\":\"int\\\\s+\\\\w+\\\\s*=\\\\s*\\\\d+\",\"regex\":true,\"file_glob\":\"*.java\"}"),
                () -> {});
        assertTrue(regexFiltered.success());
        assertTrue(regexFiltered.output().contains("src/Alpha.java:2"));
        assertFalse(regexFiltered.output().contains("Notes.md"));

        WorkspaceTools.Result badRegex = tools.execute(
                new ToolCall("s3", "search_files", "{\"query\":\"[unclosed\",\"regex\":true}"), () -> {});
        assertFalse(badRegex.success());
        assertTrue(badRegex.output().contains("语法无效"));
    }

    @Test
    void workspaceFileEditorSupportsReplaceAllAndDelete() throws Exception {
        Path root = tempDir.toRealPath();
        Path file = Files.writeString(root.resolve("Demo.java"), "foo\nbar\nfoo\n");

        String replaced = WorkspaceFileEditor.replace("foo\nbar\nfoo\n", "foo", "baz", true);
        assertEquals("baz\nbar\nbaz\n", replaced);
        assertThrows(java.io.IOException.class, () -> WorkspaceFileEditor.replace("foo\nbar\nfoo\n", "foo", "baz", false));

        var editor = new WorkspaceFileEditor(root.toString());
        assertThrows(WorkspaceFileEditor.FileConflict.class, () -> editor.delete("Demo.java", "stale"));
        editor.delete("Demo.java", "foo\nbar\nfoo\n");
        assertFalse(Files.exists(file));
    }
}
