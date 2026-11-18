package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by either side before gracefully closing the TCP connection.
 */
public record DisconnectMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String reason
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static DisconnectMessage create(
            String nodeId,
            long sessionEpoch,
            String reason,
            long logicalClock
    ) {
        return new DisconnectMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                reason
        );
    }
}
