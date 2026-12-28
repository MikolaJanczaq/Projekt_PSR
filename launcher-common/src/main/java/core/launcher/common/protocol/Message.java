package core.launcher.common.protocol;

import java.io.Serializable;
import java.util.UUID;

/**
 * Base sealed interface for all TCP protocol messages exchanged between the server and agents.
 */
public sealed interface Message extends Serializable
        permits RegisterMessage,
                RegisterAckMessage,
                HeartbeatMessage,
                HeartbeatAckMessage,
                RunTaskMessage,
                TaskAcceptedMessage,
                TaskRejectedMessage,
                TaskStartedMessage,
                TaskOutputChunkMessage,
                TaskFinishedMessage,
                TaskResultAckMessage,
                CancelTaskMessage,
                DisconnectMessage,
                ErrorMessage,
                FileCheckMessage,
                FileCheckResponseMessage,
                FileTransferStartMessage,
                FileTransferChunkMessage,
                FileTransferCompleteMessage,
                FileTransferAckMessage {

    UUID messageId();

    String nodeId();

    /**
     * Monotonically increasing session generation counter.
     */
    long sessionEpoch();

    long timestampEpochMs();

    /**
     *  Logical timestamp carried on every message.
     */
    long logicalClock();
}
