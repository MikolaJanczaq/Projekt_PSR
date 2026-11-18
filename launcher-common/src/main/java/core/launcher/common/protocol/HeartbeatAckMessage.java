package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Optional heartbeat acknowledgment sent by the server back to an agent.
 */
public record HeartbeatAckMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static HeartbeatAckMessage create(String nodeId, long sessionEpoch, long logicalClock) {
        return new HeartbeatAckMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock
        );
    }
}
