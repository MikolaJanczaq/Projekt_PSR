package core.launcher.common.protocol;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by the server to initiate a chunked file upload to an agent's content-addressed cache.
 */
public record FileTransferStartMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String transferId,
        String sha256,
        String fileName,
        long totalSizeBytes,
        int totalChunks,
        boolean executable
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static FileTransferStartMessage create(
            String nodeId,
            long sessionEpoch,
            String transferId,
            String sha256,
            String fileName,
            long totalSizeBytes,
            int totalChunks,
            boolean executable,
            long logicalClock
    ) {
        return new FileTransferStartMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                transferId,
                sha256,
                fileName,
                totalSizeBytes,
                totalChunks,
                executable
        );
    }
}
