package core.launcher.common.protocol;

import core.launcher.common.model.TaskSpec;

import java.io.Serial;
import java.util.UUID;

/**
 * Command sent by the server to an agent instructing it to execute a remote application task.
 */
public record RunTaskMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        TaskSpec taskSpec
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static RunTaskMessage create(
            String nodeId,
            long sessionEpoch,
            TaskSpec taskSpec,
            long logicalClock
    ) {
        return new RunTaskMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskSpec
        );
    }
}
