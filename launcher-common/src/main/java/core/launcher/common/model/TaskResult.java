package core.launcher.common.model;

import java.io.Serial;
import java.io.Serializable;

/**
 * Execution outcome of a remote task collected by an agent and reported back to the server.
 */
public record TaskResult(
        String taskId,
        String nodeId,
        TaskStatus status,
        Integer exitCode,
        String stdout,
        String stderr,
        boolean outputTruncated,
        long startedAtEpochMs,
        long finishedAtEpochMs,
        String errorMessage
) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public TaskResult {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        if (stdout == null) {
            stdout = "";
        }
        if (stderr == null) {
            stderr = "";
        }
    }

    public long durationMs() {
        if (startedAtEpochMs <= 0 || finishedAtEpochMs < startedAtEpochMs) {
            return 0L;
        }
        return finishedAtEpochMs - startedAtEpochMs;
    }
}
