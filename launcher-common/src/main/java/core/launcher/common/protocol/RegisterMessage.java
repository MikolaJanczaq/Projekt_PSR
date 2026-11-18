package core.launcher.common.protocol;

import core.launcher.common.model.NodeInfo;

import java.io.Serial;
import java.util.UUID;

/**
 * Sent by an agent to the server immediately after establishing a TCP connection.
 */
public record RegisterMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        NodeInfo nodeInfo,
        String authToken
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static RegisterMessage create(NodeInfo nodeInfo, String authToken, long logicalClock) {
        return new RegisterMessage(
                UUID.randomUUID(),
                nodeInfo.nodeId(),
                0L,
                System.currentTimeMillis(),
                logicalClock,
                nodeInfo,
                authToken == null ? "" : authToken
        );
    }
}
