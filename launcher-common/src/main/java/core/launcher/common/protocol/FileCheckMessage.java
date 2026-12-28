package core.launcher.common.protocol;

import java.io.Serial;
import java.util.List;
import java.util.UUID;

/**
 * Sent by the server to query which SHA-256 file hashes are already present in the agent's local cache.
 */
public record FileCheckMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String requestId,
        List<String> sha256List
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public FileCheckMessage {
        sha256List = (sha256List == null) ? List.of() : List.copyOf(sha256List);
    }

    public static FileCheckMessage create(
            String nodeId,
            long sessionEpoch,
            String requestId,
            List<String> sha256List,
            long logicalClock
    ) {
        return new FileCheckMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                requestId,
                sha256List
        );
    }
}
