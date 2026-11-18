package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Protocol-level error notification (e.g. authentication failure, invalid session epoch).
 */
public record ErrorMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String errorCode,
        String details,
        UUID relatedMessageId
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static ErrorMessage create(
            String nodeId,
            long sessionEpoch,
            String errorCode,
            String details,
            UUID relatedMessageId,
            long logicalClock
    ) {
        return new ErrorMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                errorCode,
                details,
                relatedMessageId
        );
    }
}
