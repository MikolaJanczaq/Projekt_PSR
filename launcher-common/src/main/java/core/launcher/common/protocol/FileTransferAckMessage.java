package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by an agent after verifying and committing (or rejecting) a chunked file transfer.
 */
public record FileTransferAckMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String transferId,
        String sha256,
        boolean success,
        String errorMessage
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static FileTransferAckMessage ok(
            String nodeId,
            long sessionEpoch,
            String transferId,
            String sha256,
            long logicalClock
    ) {
        return new FileTransferAckMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                transferId,
                sha256,
                true,
                null
        );
    }

    public static FileTransferAckMessage failure(
            String nodeId,
            long sessionEpoch,
            String transferId,
            String sha256,
            String errorMessage,
            long logicalClock
    ) {
        return new FileTransferAckMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                transferId,
                sha256,
                false,
                errorMessage
        );
    }
}
