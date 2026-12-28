package core.launcher.server.tasks;

import core.launcher.common.protocol.TaskOutputChunkMessage;
import core.launcher.server.files.FileTransferService;

/**
 * Listener notified about task lifecycle events on the coordinator server.
 * Used by OperatorConsole (Stage E6) and optional WAL/REST extensions (Stage E8).
 */
public interface TaskEventListener {

    default void onTaskSubmitted(TaskEntry entry) {
    }

    default void onTaskDispatched(TaskEntry entry) {
    }

    default void onFileTransferCompleted(TaskEntry entry, FileTransferService.TransferSummary summary) {
    }

    default void onTaskStarted(TaskEntry entry) {
    }

    default void onTaskFinished(TaskEntry entry) {
    }

    default void onTaskRejected(TaskEntry entry) {
    }

    default void onTaskLost(TaskEntry entry) {
    }

    default void onTaskOutputChunk(TaskEntry entry, TaskOutputChunkMessage chunk) {
    }
}
