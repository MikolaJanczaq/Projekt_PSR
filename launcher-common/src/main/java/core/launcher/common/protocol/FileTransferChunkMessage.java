package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Carries a single sequential chunk of bytes belonging to an active chunked file transfer.
 */
public record FileTransferChunkMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String transferId,
        int chunkIndex,
        byte[] data
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static FileTransferChunkMessage create(
            String nodeId,
            long sessionEpoch,
            String transferId,
            int chunkIndex,
            byte[] data,
            long logicalClock
    ) {
        return new FileTransferChunkMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                transferId,
                chunkIndex,
                data
        );
    }
}
