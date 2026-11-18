package core.launcher.common.protocol;

import java.io.Serial;
import java.util.List;
import java.util.UUID;

/**
 * Periodic liveness and load report sent by an agent to the server (Heartbeat pattern).
 */
public record HeartbeatMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        List<String> runningTaskIds,
        int freeSlots,
        double systemCpuLoad,
        long freeMemoryBytes
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public HeartbeatMessage {
        runningTaskIds = (runningTaskIds == null) ? List.of() : List.copyOf(runningTaskIds);
    }

    public static HeartbeatMessage create(
            String nodeId,
            long sessionEpoch,
            List<String> runningTaskIds,
            int freeSlots,
            double systemCpuLoad,
            long freeMemoryBytes,
            long logicalClock
    ) {
        return new HeartbeatMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                runningTaskIds,
                freeSlots,
                systemCpuLoad,
                freeMemoryBytes
        );
    }
}
