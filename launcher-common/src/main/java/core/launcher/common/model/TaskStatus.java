package core.launcher.common.model;

/**
 * Lifecycle state of a remote application execution task.
 */
public enum TaskStatus {
    CREATED,
    QUEUED,
    DISPATCHED,
    RUNNING,
    COMPLETED,
    FAILED,
    TIMEOUT,
    CANCELLED,
    REJECTED,
    LOST;

    public boolean isTerminal() {
        return switch (this) {
            case COMPLETED, FAILED, TIMEOUT, CANCELLED, REJECTED, LOST -> true;
            case CREATED, QUEUED, DISPATCHED, RUNNING -> false;
        };
    }
}
