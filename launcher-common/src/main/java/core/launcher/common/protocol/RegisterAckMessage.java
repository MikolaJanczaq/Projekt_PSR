package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by the server to an agent confirming successful registration and assigning session parameters.
 */
public record RegisterAckMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        long heartbeatIntervalMs
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static RegisterAckMessage create(
            String assignedNodeId,
            long sessionEpoch,
            long heartbeatIntervalMs,
            long logicalClock
    ) {
        return new RegisterAckMessage(
                UUID.randomUUID(),
                assignedNodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                heartbeatIntervalMs
        );
    }
}
