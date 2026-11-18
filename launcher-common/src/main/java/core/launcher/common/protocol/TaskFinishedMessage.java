package core.launcher.common.protocol;

import core.launcher.common.model.TaskResult;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by an agent when a task terminates (completed, failed, timed out, or cancelled),
 * carrying the exit code, stdout, stderr, and execution timestamps.
 */
public record TaskFinishedMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        TaskResult result
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static TaskFinishedMessage create(
            String nodeId,
            long sessionEpoch,
            TaskResult result,
            long logicalClock
    ) {
        return new TaskFinishedMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                result
        );
    }
}
