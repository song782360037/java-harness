package dev.javaharness.adapters.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspacePathsTest {
    @TempDir
    Path tempDir;

    @Test
    void resolvesNormalFilesAndRejectsTraversalBackslashAndSecrets() throws Exception {
        Path root = tempDir.toRealPath();
        Files.createDirectories(root.resolve("src"));
        Path app = Files.writeString(root.resolve("src/App.java"), "class App {}");
        Files.writeString(root.resolve(".env.local"), "SECRET=1");
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "[core]");

        var paths = new WorkspacePaths(root);
        assertEquals(app, paths.resolve("src/App.java"));
        assertEquals("src/App.java", paths.relative(app));

        assertThrows(IllegalArgumentException.class, () -> paths.resolve("/abs/path"));
        assertThrows(IllegalArgumentException.class, () -> paths.resolve("src\\App.java"));
        assertThrows(IllegalArgumentException.class, () -> paths.resolve("C:foo"));
        assertThrows(IOException.class, () -> paths.resolve("../outside.txt"));
        assertThrows(IOException.class, () -> paths.resolve(".env.local"));
        assertThrows(IOException.class, () -> paths.resolve(".git/config"));
    }

    @Test
    void excludedNameMatchesSecretsAndBuildDirectories() {
        var paths = new WorkspacePaths(tempDir);
        assertTrue(paths.excludedName("certs/server.pem"));
        assertTrue(paths.excludedName("config/private.key"));
        assertTrue(paths.excludedName("sub/node_modules/pkg/index.js"));
        assertTrue(paths.excludedName(".env.production"));
        assertFalse(paths.excludedName("src/main/java/Main.java"));
    }

    @Test
    void resolveFileSpecAllowsDeletedFilesButRejectsDirectories() throws Exception {
        Path root = tempDir.toRealPath();
        Files.createDirectories(root.resolve("src"));
        var paths = new WorkspacePaths(root);

        Path deleted = paths.resolveFileSpec("src/Deleted.java");
        assertEquals(root.resolve("src/Deleted.java"), deleted);
        assertThrows(IOException.class, () -> paths.resolveFileSpec("src"));
    }
}
