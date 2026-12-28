package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by the server after the last {@link FileTransferChunkMessage} to trigger SHA-256 verification
 * and atomic commit into the agent's local file cache.
 */
public record FileTransferCompleteMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String transferId
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static FileTransferCompleteMessage create(
            String nodeId,
            long sessionEpoch,
            String transferId,
            long logicalClock
    ) {
        return new FileTransferCompleteMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                transferId
        );
    }
}
