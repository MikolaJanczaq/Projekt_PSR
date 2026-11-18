package core.launcher.common.protocol;

import core.launcher.common.model.OutputStreamType;

import java.io.Serial;
import java.util.UUID;

/**
 * Optional incremental output chunk streamed by an agent while a task is running.
 */
public record TaskOutputChunkMessage(
        UUID messageId,
        String nodeId,
        long sessionEpoch,
        long timestampEpochMs,
        long logicalClock,
        String taskId,
        OutputStreamType streamType,
        String chunk
) implements Message {

    @Serial
    private static final long serialVersionUID = 1L;

    public static TaskOutputChunkMessage create(
            String nodeId,
            long sessionEpoch,
            String taskId,
            OutputStreamType streamType,
            String chunk,
            long logicalClock
    ) {
        return new TaskOutputChunkMessage(
                UUID.randomUUID(),
                nodeId,
                sessionEpoch,
                System.currentTimeMillis(),
                logicalClock,
                taskId,
                streamType,
                chunk
        );
    }
}
