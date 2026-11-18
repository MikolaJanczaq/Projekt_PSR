package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Command sent by the server to an agent requesting termination of a running task.
 */
public record CancelTaskMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String taskId,
        String reason
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static CancelTaskMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            String reason,
            long logicalClock
    ) {
        return new CancelTaskMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskId,
                reason
        );
    }
}
