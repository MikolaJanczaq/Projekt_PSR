package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Notification sent by an agent when the OS process for a task has started running.
 */
public record TaskStartedMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String taskId,
        long pid,
        long startedAtEpochMs
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static TaskStartedMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            long pid,
            long startedAtEpochMs,
            long logicalClock
    ) {
        return new TaskStartedMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskId,
                pid,
                startedAtEpochMs
        );
    }
}
