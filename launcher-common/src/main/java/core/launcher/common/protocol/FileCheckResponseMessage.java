package core.launcher.common.protocol;

import java.io.Serial;
import java.util.Set;
import java.util.UUID;

/**
 * Sent by an agent in response to {@link FileCheckMessage}, listing the subset of SHA-256 hashes
 * already stored and valid in its local cache.
 */
public record FileCheckResponseMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String requestId,
        Set<String> presentSha256
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public FileCheckResponseMessage {
        presentSha256 = (presentSha256 == null) ? Set.of() : Set.copyOf(presentSha256);
    }

    public static FileCheckResponseMessage create(
            String nodeId,
            long sessionEpoch,
            String requestId,
            Set<String> presentSha256,
            long logicalClock
    ) {
        return new FileCheckResponseMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                requestId,
                presentSha256
        );
    }
}
