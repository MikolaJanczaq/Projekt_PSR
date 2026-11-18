package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by an agent when a task cannot be accepted (e.g. no free execution slots or disallowed command).
 */
public record TaskRejectedMessage(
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

    public static TaskRejectedMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            String reason,
            long logicalClock
    ) {
        return new TaskRejectedMessage(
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
