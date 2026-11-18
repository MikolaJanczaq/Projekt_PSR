package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by an agent confirming that a task has been accepted for execution.
 */
public record TaskAcceptedMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String taskId
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static TaskAcceptedMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            long logicalClock
    ) {
        return new TaskAcceptedMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskId
        );
    }
}
