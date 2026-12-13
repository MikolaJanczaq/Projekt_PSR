package core.launcher.server.tasks;

import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;

/**
 * Thread-safe server-side representation of a single task and its lifecycle state machine.
 * Allowed transitions:
 *   CREATED -> QUEUED | DISPATCHED
 *   QUEUED -> DISPATCHED | CANCELLED | LOST
 *   DISPATCHED -> RUNNING | REJECTED | COMPLETED | FAILED | TIMEOUT | CANCELLED | LOST
 *   RUNNING -> COMPLETED | FAILED | TIMEOUT | CANCELLED | LOST
 *   LOST -> COMPLETED | FAILED | TIMEOUT | CANCELLED (late buffered result recovery after reconnect)
 */
public final class TaskEntry {

    private final String taskId;
    private final String jobId;
    private final String nodeId;
    private final TaskSpec spec;
    private final long createdAtEpochMs;

    private TaskStatus status;
    private long dispatchedAtEpochMs;
    private long startedAtEpochMs;
    private long finishedAtEpochMs;
    private Long pid;
    private TaskResult result;
    private String statusReason;

    public TaskEntry(String taskId, String jobId, String nodeId, TaskSpec spec, long createdAtEpochMs) {
        this.taskId = taskId;
        this.jobId = jobId;
        this.nodeId = nodeId;
        this.spec = spec;
        this.createdAtEpochMs = createdAtEpochMs;
        this.status = TaskStatus.CREATED;
    }

    public synchronized boolean markQueued() {
        if (this.status != TaskStatus.CREATED) {
            return false;
        }
        this.status = TaskStatus.QUEUED;
        return true;
    }

    public synchronized boolean markDispatched(long nowMs) {
        if (this.status != TaskStatus.CREATED && this.status != TaskStatus.QUEUED) {
            return false;
        }
        this.status = TaskStatus.DISPATCHED;
        this.dispatchedAtEpochMs = nowMs;
        return true;
    }

    public synchronized boolean markStarted(long processPid, long agentStartedAtMs) {
        if (this.status != TaskStatus.DISPATCHED && this.status != TaskStatus.CREATED) {
            return false;
        }
        this.status = TaskStatus.RUNNING;
        this.pid = processPid;
        this.startedAtEpochMs = agentStartedAtMs > 0 ? agentStartedAtMs : System.currentTimeMillis();
        return true;
    }

    public synchronized boolean markRejected(String reason, long nowMs) {
        if (this.status != TaskStatus.DISPATCHED && this.status != TaskStatus.QUEUED && this.status != TaskStatus.CREATED) {
            return false;
        }
        this.status = TaskStatus.REJECTED;
        this.statusReason = reason;
        this.finishedAtEpochMs = nowMs;
        return true;
    }

    public synchronized boolean markCancelledLocally(String reason, long nowMs) {
        if (this.status != TaskStatus.QUEUED && this.status != TaskStatus.CREATED) {
            return false;
        }
        this.status = TaskStatus.CANCELLED;
        this.statusReason = reason;
        this.finishedAtEpochMs = nowMs;
        this.result = new TaskResult(
                taskId,
                nodeId,
                TaskStatus.CANCELLED,
                null,
                "",
                "",
                false,
                createdAtEpochMs,
                nowMs,
                reason
        );
        return true;
    }

    public synchronized boolean markFinished(TaskResult taskResult, long nowMs) {
        if (this.status == TaskStatus.COMPLETED
                || this.status == TaskStatus.FAILED
                || this.status == TaskStatus.TIMEOUT
                || this.status == TaskStatus.CANCELLED
                || this.status == TaskStatus.REJECTED) {
            return false;
        }
        this.result = taskResult;
        this.status = taskResult.status();
        this.statusReason = taskResult.errorMessage();
        if (this.startedAtEpochMs <= 0 && taskResult.startedAtEpochMs() > 0) {
            this.startedAtEpochMs = taskResult.startedAtEpochMs();
        }
        this.finishedAtEpochMs = taskResult.finishedAtEpochMs() > 0 ? taskResult.finishedAtEpochMs() : nowMs;
        return true;
    }

    public synchronized boolean markLost(String reason, long nowMs) {
        if (this.status != TaskStatus.QUEUED
                && this.status != TaskStatus.DISPATCHED
                && this.status != TaskStatus.RUNNING) {
            return false;
        }
        this.status = TaskStatus.LOST;
        this.statusReason = reason;
        this.finishedAtEpochMs = nowMs;
        return true;
    }

    public synchronized boolean isInFlight() {
        return this.status == TaskStatus.DISPATCHED || this.status == TaskStatus.RUNNING;
    }

    public synchronized long durationMs() {
        if (result != null) {
            return result.durationMs();
        }
        if (startedAtEpochMs > 0) {
            long end = finishedAtEpochMs > 0 ? finishedAtEpochMs : System.currentTimeMillis();
            return Math.max(0L, end - startedAtEpochMs);
        }
        return 0L;
    }

    public String taskId() {
        return taskId;
    }

    public String jobId() {
        return jobId;
    }

    public String nodeId() {
        return nodeId;
    }

    public TaskSpec spec() {
        return spec;
    }

    public long createdAtEpochMs() {
        return createdAtEpochMs;
    }

    public synchronized TaskStatus status() {
        return status;
    }

    public synchronized long dispatchedAtEpochMs() {
        return dispatchedAtEpochMs;
    }

    public synchronized long startedAtEpochMs() {
        return startedAtEpochMs;
    }

    public synchronized long finishedAtEpochMs() {
        return finishedAtEpochMs;
    }

    public synchronized Long pid() {
        return pid;
    }

    public synchronized TaskResult result() {
        return result;
    }

    public synchronized String statusReason() {
        return statusReason;
    }
}
