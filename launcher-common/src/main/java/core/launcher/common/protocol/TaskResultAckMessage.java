package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by the server to an agent acknowledging receipt of a TaskFinishedMessage,
 * allowing the agent to remove the result from its local retry buffer.
 */
public record TaskResultAckMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String taskId
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static TaskResultAckMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            long logicalClock
    ) {
        return new TaskResultAckMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskId
        );
    }
}
