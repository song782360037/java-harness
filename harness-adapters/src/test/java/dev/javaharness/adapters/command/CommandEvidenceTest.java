package dev.javaharness.adapters.command;

import static org.junit.jupiter.api.Assertions.*;

import dev.javaharness.adapters.redaction.SecretRedactor;
import dev.javaharness.spi.workspace.CommandExecution;
import dev.javaharness.spi.workspace.WorkspaceTools;
import dev.javaharness.spi.workspace.WorkspaceTools.Evidence;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CommandEvidenceTest {
    @Test
    void keepArgumentsAndDirectoryThroughRedaction() {
        var result = classify("mvn test -Dtest=Order", "FAILED", 1);
        var redacted = new SecretRedactor().after(null, null, result);
        assertFalse(redacted.output().contains("abcdefghij"));
        assertEquals(Evidence.TEST_FAILED, redacted.evidence());
        assertEquals(new WorkspaceTools.TestTarget("/api", "mvn test -Dtest=Order"), redacted.testTarget());
        assertEquals(Evidence.TEST_OK, classify("npm test", "COMPLETED", 0).evidence());
        assertEquals(
                Evidence.COMMAND_OK,
                classify("mvn test -DskipTests", "COMPLETED", 0).evidence());
        assertEquals(
                Evidence.COMMAND_OK,
                classify("mvn test && echo ok", "COMPLETED", 0).evidence());
    }

    @Test
    void onlyAStartedTestFailureCanLeadToRepair() {
        for (String status : new String[] {"REJECTED", "CANCELLED", "INTERRUPTED", "TIMED_OUT", "OUTPUT_LIMIT"}) {
            assertEquals(
                    Evidence.COMMAND_BLOCKED, classify("mvn test", status, null).evidence());
        }
    }

    /** Simulate a settled command, without creating a shell process. */
    private WorkspaceTools.Result classify(String command, String status, Integer code) {
        return CommandService.result(new CommandExecution(
                "id",
                "run",
                command,
                "/api",
                "sh",
                "test",
                60,
                status,
                "Bearer abcdefghijklmnopq",
                "",
                code,
                "",
                Instant.EPOCH,
                "USER"));
    }
}
